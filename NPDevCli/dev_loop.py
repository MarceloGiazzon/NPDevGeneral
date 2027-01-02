#!/usr/bin/env python3
"""`npdev dev` -- watch the model, rebuild and restart the app on every save.

WHY THIS IS A SEPARATE MODULE FROM run_app
------------------------------------------
`run_app` deliberately DISOWNS the JVM it boots:

    npdev_cli.py   _RUN_APP_CHILD_PROCESS = None
                   # READY: intentionally leave it running, not this run's to kill

That is correct for a one-shot command, but it means a loop built on `run_app` alone would
leak a JVM per cycle and could never stop the previous app -- there is no stop-by-port helper
anywhere in the CLI (`_is_port_in_use` only checks). So this module:

    REUSES  validate -> classify -> generate -> build    (stateless, already correct)
    OWNS    boot + stop                                   (it must hold the process handle)

THE TRUST INVARIANT
-------------------
The old app is stopped as LATE as possible. GENERATE and BUILD do not need the port; only the
boot does. So every failure before the swap leaves the previous app untouched and serving. A
dev loop that leaves a dead port after a typo is one people stop using.

Two things keep that promise honest (S-1, owner decision 2026-12-22):

  * A DESTRUCTIVE edit -- a field or concept removed or renamed without `renamedFrom`, which the
    classifier calls MANUAL_REVIEW -- is REFUSED before generate, build or any database work. The
    running app is not stopped; the loop prints what it found, the `renamedFrom` line to add and
    the `npdev migrate rename` command. It never writes `renamedFrom` itself: a diff cannot tell a
    rename from drop + add, and a wrong guess deletes a column of data (docs/ACCEPTED_BOUNDARIES.md B1).
    The same holds at start-up (nothing serving yet) when the database keeps data: the edit is refused
    before the build, instead of the new build refusing to boot two minutes later.
  * Once the swap has started the old app IS gone (Windows stops it before GENERATE; everywhere the
    new build is written over the old jar), so a refused boot is reported as what it is: the refusal
    block from the boot log, the first failed boot's log kept on disk, a restore attempted only when
    a previous build really exists and the database was not already touched, and a plain
    "the app is DOWN" line whenever nothing is serving.

Stdlib only -- the portable CLI has no third-party dependencies, so the watcher is mtime
polling rather than an OS notification API.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass
from pathlib import Path

import npdev_app_auth

DEBOUNCE_SECONDS = 0.4
POLL_SECONDS = 0.25
BOOT_READY_TIMEOUT = 180
STATE_DIR_NAME = ".npdev-dev"
# `ModelChangeClassifier.levelOf`: DROP_COLUMN / DROP_TABLE / NARROW_TYPE / UNKNOWN items. These are the
# edits the app's own boot refuses without an itemized acknowledgment token (docs/SCHEMA_EVOLUTION.md).
DESTRUCTIVE_CLASSIFICATION = "MANUAL_REVIEW"
FAILED_BOOT_LOG_NAME = "app.failed-boot.log"
PREVIOUS_BUILD_DIR_NAME = "previous"
REFUSAL_BLOCK_MAX_LINES = 40
# The generated app's own list of concepts, each with the REAL route its REST API is served at.
UI_MANIFEST_RELATIVE = Path("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json")
MAX_WARNINGS_SHOWN = 5
# The three stages of a full (non-hot-swap) cycle, numbered for the person watching a first run:
# phase name -> (stage number, what it is doing). Validate and hot swap stay one-line phases.
STAGES = {"generate": (1, "Generating the app"), "build": (2, "Building"), "restart": (3, "Starting")}
STAGE_COUNT = len(STAGES)
# While a stage runs on an interactive terminal, a "still working" line every this many seconds.
STILL_WORKING_SECONDS = 20


# =====================================================================================
# Options
# =====================================================================================

@dataclass
class DevOptions:
    model: Path
    config: Path
    output: Path
    port: int = 8080
    profile: str = "dev"
    timeout: int = 420
    json_events: bool = False
    force_clean: bool = False

    @property
    def state_dir(self) -> Path:
        return self.model.parent / STATE_DIR_NAME

    @property
    def baseline(self) -> Path:
        return self.state_dir / "baseline-model.json"

    @property
    def app_log(self) -> Path:
        return self.state_dir / "app.log"

    @property
    def failed_boot_log(self) -> Path:
        """The FIRST failed boot's log, copied aside before a restore attempt overwrites `app_log`."""
        return self.state_dir / FAILED_BOOT_LOG_NAME

    @property
    def previous_build_dir(self) -> Path:
        """Where the serving jar is copied before a rebuild overwrites `build/libs/<jar>` (the restore source)."""
        return self.state_dir / PREVIOUS_BUILD_DIR_NAME

    @property
    def lockfile(self) -> Path:
        return self.state_dir / f"dev-{self.port}.lock"


# =====================================================================================
# Watch set
# =====================================================================================

def watch_set(options: DevOptions, cli) -> dict[Path, float]:
    """Every file whose change should trigger a cycle -> its mtime.

    Watches the RESOLVED model set (root + every $ref fragment), not one file, plus the
    config and db definition. Deliberately not a directory watch: editors write .swp/.tmp
    files, and a swap file triggering a full rebuild is how a dev loop becomes hated.
    """
    files: set[Path] = {options.model, options.config}
    db_def = options.config.parent / "db.definition.json"
    if db_def.exists():
        files.add(db_def)
    try:
        sources: set[Path] = set()
        cli.resolve_split_model(options.model, collect_sources=sources)
        files.update(sources)
    except Exception:  # noqa: BLE001
        # A model too broken to resolve is exactly when we still need to watch it, so the
        # next save can fix it. Fall back to the base set.
        pass
    return {f: _mtime(f) for f in files if f.exists()}


def _mtime(path: Path) -> float:
    try:
        return path.stat().st_mtime
    except OSError:
        return -1.0


def wait_for_change(watch: dict[Path, float], stop: "Stopper") -> list[Path]:
    """Block until a watched file changes, then let the burst settle.

    Editors write in bursts (truncate-then-write; some write twice). Coalescing a burst into
    one cycle is the difference between one rebuild and three.
    """
    while not stop.requested:
        time.sleep(POLL_SECONDS)
        changed = [p for p, was in watch.items() if _mtime(p) != was]
        if not changed:
            continue
        settled_at = time.monotonic()
        snapshot = {p: _mtime(p) for p in watch}
        while time.monotonic() - settled_at < DEBOUNCE_SECONDS:
            time.sleep(POLL_SECONDS / 2)
            now = {p: _mtime(p) for p in watch}
            if now != snapshot:
                snapshot, settled_at = now, time.monotonic()
        return changed
    return []


# =====================================================================================
# The app process -- owned here
# =====================================================================================

class AppProcess:
    def __init__(self, proc: subprocess.Popen, jar: Path, log_handle):
        self.proc = proc
        self.jar = jar
        self._log = log_handle

    def alive(self) -> bool:
        return self.proc.poll() is None

    def stop(self, timeout: float = 20.0) -> None:
        if self.alive():
            # SIGTERM first so Spring shuts down cleanly and releases the H2 file lock. A
            # hard kill can leave a lock behind and break the NEXT boot, which would look
            # like a dev-loop bug rather than a teardown bug.
            try:
                self.proc.terminate()
                self.proc.wait(timeout=timeout)
            except (subprocess.TimeoutExpired, OSError):
                try:
                    self.proc.kill()
                    self.proc.wait(timeout=10)
                except OSError:
                    pass
        try:
            self._log.close()
        except OSError:
            pass


def _health_ok(port: int) -> bool:
    """The same readiness definition run_app uses: /actuator/health reporting UP.

    Deliberately not a port check -- a socket accepts before the app serves.
    """
    try:
        request = urllib.request.Request(f"http://127.0.0.1:{port}/actuator/health")
        with urllib.request.urlopen(request, timeout=3) as response:
            return (json.loads(response.read().decode("utf-8", "replace")) or {}).get("status") == "UP"
    except (urllib.error.URLError, OSError, json.JSONDecodeError, ValueError):
        return False


def _reclaim_orphan(options: DevOptions, out: "Output") -> None:
    """Stop an app left behind by a dev loop that did not exit cleanly.

    Teardown cannot be guaranteed: a force-kill (or, on Windows, a SIGINT that never gets
    delivered -- MSYS `kill -INT` does not reach a native python process) runs no finally
    block, and the JVM keeps serving. Rather than leave the user to discover a stale app
    holding their port, record its pid and reclaim it on the next start. Self-healing beats
    a teardown path that cannot cover every exit.
    """
    pidfile = options.state_dir / "app.pid"
    try:
        pid = int(pidfile.read_text(encoding="utf-8").strip())
    except (OSError, ValueError):
        return
    if not _health_ok(options.port):
        pidfile.unlink(missing_ok=True)
        return
    out.note(f"an app from a previous dev session is still on :{options.port} -- stopping it")
    try:
        if os.name == "nt":
            subprocess.run(["taskkill", "/PID", str(pid), "/T", "/F"],
                           capture_output=True, timeout=20)
        else:
            os.kill(pid, signal.SIGTERM)
    except (OSError, subprocess.SubprocessError):
        pass
    for _ in range(20):
        if not _health_ok(options.port):
            break
        time.sleep(1)
    pidfile.unlink(missing_ok=True)


def _forget_ops_pid(options: DevOptions) -> None:
    """Drop `_ops/app.pid` when it still names the app this loop started (RUN-38), so Stop-App.ps1
    never acts on a pid the OS may since have handed to another process. A pid Start-App.ps1 wrote
    for a different launch is not ours and stays."""
    ops_pid = options.output / "_ops" / "app.pid"
    try:
        if ops_pid.read_text(encoding="utf-8").strip() == \
                (options.state_dir / "app.pid").read_text(encoding="utf-8").strip():
            ops_pid.unlink(missing_ok=True)
            ops_pid.with_name("app.port").unlink(missing_ok=True)
    except OSError:
        pass


def boot(options: DevOptions, jar: Path, cli) -> AppProcess | None:
    options.state_dir.mkdir(parents=True, exist_ok=True)
    # W1.3: `cli.java_launcher()`, never a bare `["java", ...]`. The generate and build phases above
    # ran under whatever JAVA_HOME this process was given -- the Manager hands its private JDK to
    # child processes that way and touches nothing else (`NPDevManager/src/npdev.rs`) -- so a launch
    # that resolves java through PATH is the one step of the loop that cannot see it. `cli` is the
    # npdev_cli module this loop is already injected with, which keeps the resolution in ONE place
    # instead of growing a second copy here.
    java = cli.java_launcher()
    if java is None:
        # Written into the app log rather than raised: run_cycle's failure path says "boot failed --
        # see <log>", and before this the log was EMPTY because Popen raised FileNotFoundError past
        # it. A pointer to an empty file is how this defect stayed unreported.
        log = open(options.app_log, "w", encoding="utf-8")  # noqa: SIM115
        log.write("npdev dev: no Java runtime found -- JAVA_HOME is unset or has no bin/java, and\n"
                  "there is no `java` on PATH, so the built app cannot be started.\n"
                  "Install a JDK 17+ or set JAVA_HOME; `npdev doctor` shows what NPDev can find.\n")
        log.close()
        return None
    # T1/C2: `dev` no longer seeds a known key -- StartupValidator refuses to boot without one
    # supplied externally. Same injected-`cli` reasoning as `java_launcher()` two lines above: one
    # implementation in npdev_cli.py, called from both of this platform's raw-`java -jar` boot sites.
    cli.ensure_api_key(options.output)
    # Another program on the port would answer the health check below, and "ready" would point at ITS app.
    if cli._is_port_in_use(options.port):
        with open(options.app_log, "w", encoding="utf-8") as failed_log:
            failed_log.write(f"npdev dev: port {options.port} is already in use by another program, so the app was "
                             "not started. Stop that program, or run `npdev dev --port <another>`.\n")
        return None
    # The database first, as Start-App.ps1 does: an H2Server or Docker app otherwise dies on
    # "Connection refused" after a full build. Failure goes into the log "boot failed" points at.
    environment_error = cli.ensure_environment(options.output)
    if environment_error:
        with open(options.app_log, "w", encoding="utf-8") as failed_log:
            failed_log.write(f"npdev dev: the app's database environment did not start, so the app was "
                             f"not booted.\n{environment_error}\n")
        return None
    log = open(options.app_log, "w", encoding="utf-8")  # noqa: SIM115  (owned by AppProcess)
    proc = subprocess.Popen(
        [java, "-jar", str(jar),
         f"--server.port={options.port}",
         f"--spring.profiles.active={options.profile}",
         # ENG-5: dev-loop-only opt-in to REG-244 live table creation, so a brand-new concept saved
         # while `npdev dev` runs is provisioned by /model-reload with no restart. Apps started any
         # other way (Start-App.ps1, the Manager) keep the default-off posture.
         "--npdev.runtime.hotswap.new-concept-provisioning-enabled=true"],
        cwd=str(options.output), stdout=log, stderr=subprocess.STDOUT,
    )
    app = AppProcess(proc, jar, log)
    (options.state_dir / "app.pid").write_text(str(proc.pid), encoding="utf-8")
    cli.record_app_pid(options.output, proc.pid, options.port)  # for _ops/Stop-App.ps1 and monitor probe
    deadline = time.monotonic() + BOOT_READY_TIMEOUT
    while time.monotonic() < deadline:
        if not app.alive():
            app.stop()
            return None
        if _health_ok(options.port):
            return app
        time.sleep(1.0)
    app.stop()
    return None


# =====================================================================================
# RUN-24 gap 1: METADATA_ONLY -> hot swap the ALREADY-RUNNING app instead of restarting it
# =====================================================================================

def _super_user_key(app_root: Path) -> str | None:
    """`SuperUserBootstrapper` writes `secrets/SUPER_USER_KEY.txt` under the app's working directory,
    one of the directories regeneration keeps, so the rebuild this loop does never loses it. The app
    root and `_ops/` are checked after it: where an app built by an earlier version has it.

    Returns `None` (never raises) when no key file exists -- the ordinary case for the default
    in-memory dev database: `SuperUserBootstrapper` itself skips issuing any SUPERUSER credential
    when `npdev.superuser`'s `CredentialRegistryService.issue` has no physical database to persist it
    in ("no physical database configured"), so an in-memory `npdev dev` session never gets a key at
    all. That is an existing, documented precondition of R1.7's whole mechanism, not a bug this item
    introduces -- `_try_hot_swap` below reports it as an ordinary, named fallback reason."""
    for candidate in (app_root / "secrets" / "SUPER_USER_KEY.txt", app_root / "SUPER_USER_KEY.txt",
                      app_root / "_ops" / "SUPER_USER_KEY.txt"):
        try:
            key = candidate.read_text(encoding="utf-8").strip()
        except OSError:
            continue
        if key:
            return key
    return None


def _try_hot_swap(options: DevOptions, current: AppProcess, out: "Output", cli, deadline: float) -> tuple[bool, str, dict]:
    """Apply the saved model to the ALREADY-RUNNING app instead of the stop/generate/build/boot cycle
    `run_cycle` falls back to below. ENG-5: this is the SAME router Manager Studio uses
    (`cli._live_apply`): it classifies the change and, when it is live-able, swaps the compiled model
    through `/model-reload` (B28) -- so a new flow, invariant, role grant, query or enum value really
    takes effect, and (with the opt-in `boot()` passes) a brand-new concept is provisioned live too.
    Only for a METADATA_ONLY diff does it additionally refresh the descriptive catalogs and patch
    `generated-ui-manifest.json` so the SERVED business-ui grid follows (RUN-24 gap 2). A change the
    router cannot take live comes back as NEEDS_REBUILD: a removed concept, a removed/renamed/retyped
    field, a required/unique/reference/JSON field on an existing concept. LIVE-1: a new OPTIONAL
    SCALAR field on an existing concept IS live -- the app ALTERs the column in (inside the migration
    lock) before swapping the model, and appends the field to the served UI manifest. The generic
    `/api/concepts/<table>` endpoints (what the business UI uses) serve it at once; the typed
    per-concept `/api/<route>` controllers still bind their baked DTOs and do not see it until a
    rebuild -- `npdev dev` says so rather than claiming otherwise.

    Same safe-fallback-never-silent contract `npdev monitor hotswap` follows: ANY refusal -- no key
    issued (the default in-memory dev DB never issues one), the endpoint missing (an app generated
    before R1.7), a rebuild-only change, or any I/O failure -- returns `(False, reason)` and NEVER
    raises, so the caller falls back to a full restart. Success returns `(True, route, live)`.

    The third element is the router's own result dict (`{}` when it never ran): the caller reads its
    `classification` to refuse a destructive edit instead of rebuilding for it (`_destructive_verdict`)."""
    key = _super_user_key(options.output)
    if key is None:
        return False, ("no secrets/SUPER_USER_KEY.txt found. An in-memory dev database never issues one (set "
                        "database.engine to H2Local in db.definition.json); an app that already has a key but lost the "
                        "file issues a new one when started once with NPDEV_SUPERUSER_FORCEREISSUE=true"), {}
    try:
        live = cli._live_apply(
            f"http://127.0.0.1:{options.port}", key, options.baseline, options.model, options.output,
            deadline, max(1.0, min(15.0, deadline - time.monotonic())))
    except Exception as exc:  # noqa: BLE001  (the contract above: never raises)
        return False, f"live apply failed: {exc}", {}
    if not isinstance(live, dict):
        return False, f"live apply returned no result: {live!r}", {}
    if live.get("code") != "APPLIED_LIVE":
        return False, f"{live.get('code')}: {live.get('message')}", live
    patch = (live.get("metadataHotswap") or {}).get("uiManifestPatch") or {}
    if patch.get("patched"):
        out.note(f"served UI manifest patched: {', '.join(patch.get('fieldsChanged') or [])}")
    reload_info = live.get("modelReload") or {}
    if reload_info.get("fieldsProvisioned"):
        out.note("new field(s) live via /api/concepts/<table> (column added, no restart): "
                 f"{', '.join(reload_info['fieldsProvisioned'])}; the typed /api/<route> controllers "
                 "keep their baked DTOs until the next rebuild")
    if reload_info.get("uiManifestFieldsFailed"):
        out.note("served UI manifest NOT updated for: "
                 f"{', '.join(sorted(reload_info['uiManifestFieldsFailed']))}")
    return True, str(live.get("route") or "model-reload"), live


# =====================================================================================
# S-1: a destructive edit is REFUSED before anything is rebuilt
# =====================================================================================
#
# Observed live (swarm review 2026-12-21, journey rows 9-10): renaming `phone` to `mobile` with no
# `renamedFrom` made the loop run GENERATE + BUILD (~2 min), stop the app, boot a jar the schema
# lifecycle then refused, and leave the port dead -- while the hot-swap step had ALREADY said
# "[MANUAL_REVIEW] Field removed: column 'customers.phone' will be dropped, deleting its data".
# That verdict is the stop sign. It is acted on here, before the app is touched.

_DESTRUCTIVE_KINDS = ("DROP_COLUMN", "DROP_TABLE", "NARROW_TYPE", "UNKNOWN")
# The kinds that really lose data. UNKNOWN is the rest (e.g. a new REQUIRED column with no literal default:
# the boot refuses it, but nothing is deleted).
_DATA_LOSS_KINDS = ("DROP_COLUMN", "DROP_TABLE", "NARROW_TYPE")


def _classify_for_guard(options: DevOptions, cli, deadline: float) -> dict | None:
    """The classifier's FULL report (`items[]` + `renameCandidates[]`) for baseline -> model, or None.

    `cli._live_apply` hands back only the verdict and its reasons; the rename hint needs the scored
    candidates. Never raises: a classifier that cannot run must not turn a save into a crash."""
    try:
        with tempfile.TemporaryDirectory(prefix="npdev-dev-guard-") as emit_dir:
            report = cli._studio_classify_and_route(
                cli.repo_root(), options.baseline, options.model, deadline, Path(emit_dir))
    except Exception:  # noqa: BLE001
        return None
    return report if isinstance(report, dict) else None


def _database_may_hold_data(options: DevOptions) -> bool:
    """False only when that can be SEEN: an embedded H2 app with no database file under `<output>/data`
    (never started there, or deleted as the refusal advises) cannot refuse to boot over data. A server
    database cannot be looked into from here, so it counts as holding data."""
    if _database_engine(options.config).lower() in ("h2local", "h2server"):
        return any((options.output / "data").glob("*.mv.db"))
    return True


def _startup_check_needed(options: DevOptions) -> bool:
    """With nothing serving, is there an edit that could cost data? Only when the model changed since the last
    one that served AND the database keeps what it was given."""
    return (options.baseline.exists() and _is_persistent(options.config)
            and options.baseline.read_bytes() != options.model.read_bytes() and _database_may_hold_data(options))


def _destructive_verdict(options: DevOptions, current: AppProcess | None, live: dict, cli,
                         deadline: float) -> dict | None:
    """None to carry on; otherwise `{"report": <classifier report or None>, "reasons": [...]}` -- refuse.

    Only while an app is serving the previous model (`run_cycle` covers the rest itself) and a baseline
    exists to diff against. The verdict comes from the hot-swap attempt when it ran. When it could not
    (no SUPER_USER_KEY) a PERSISTENT database is classified here: that is the one case where a boot
    can be refused over data. An in-memory database has no data to lose and nothing to refuse, so it
    keeps the plain regenerate-and-restart path.

    Only MANUAL_REVIEW stops the cycle. BACKFILL_REQUIRED does not: a required field with a literal
    default is backfilled and boots, and the classifier cannot tell that from an expression default.
    If that one is refused anyway, `_handle_failed_boot` reports the refusal."""
    if current is None or not current.alive() or not options.baseline.exists():
        return None
    classification = live.get("classification")
    report: dict | None = None
    if classification is None:
        if not _is_persistent(options.config):
            return None
        report = _classify_for_guard(options, cli, deadline)
        classification = (report or {}).get("classification")
    if classification != DESTRUCTIVE_CLASSIFICATION:
        return None
    if report is None:
        report = _classify_for_guard(options, cli, deadline)
    reasons = list(live.get("classificationReasons") or (report or {}).get("classificationReasons") or [])
    return {"report": report, "reasons": reasons}


def _snake_case(name: str) -> str:
    return re.sub(r"(?<=[a-z0-9])([A-Z])", r"_\1", name).lower()


def _read_json_quietly(path: Path) -> dict:
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}
    return data if isinstance(data, dict) else {}


def _baseline_field_for_column(baseline: dict, concept: str | None, column: str | None) -> str | None:
    """The DSL field of the BASELINE model that lives in `column` (a field's column is its snake_case
    name), else the column itself. The classifier only knows the dropped field by its SQL column --
    that field no longer exists in the current model it resolves names against."""
    if not column:
        return None
    for candidate in baseline.get("concepts") or []:
        if not isinstance(candidate, dict) or (concept and candidate.get("name") != concept):
            continue
        for field in candidate.get("fields") or []:
            name = field.get("name") if isinstance(field, dict) else None
            if isinstance(name, str) and column in (name, _snake_case(name)):
                return name
    return column


def _shell_path(path: Path) -> str:
    text = str(path)
    return f'"{text}"' if " " in text else text


def describe_destructive_edit(options: DevOptions, verdict: dict, npdev: str = "npdev") -> dict:
    """What the refusal tells the person, as data: `{"removed": [text...], "renames": [...]}`.

    A rename entry exists only for a pair the classifier scored at least half of the maximum -- the
    same noise floor the app's own boot-refusal text uses -- and carries the exact
    `npdev migrate rename` command when the concept is known, with `npdev` spelled as it can be typed
    (`cli._cli_command_for_next_steps`: it is usually not on PATH). This never writes `renamedFrom`: a
    diff cannot tell a rename from drop + add, and a wrong guess deletes the column's data (S-1)."""
    report = verdict.get("report") or {}
    removed: list[str] = []
    drops_data = False
    for item in report.get("items") or []:
        if isinstance(item, dict) and (item.get("destructive") or item.get("kind") in _DESTRUCTIVE_KINDS):
            removed.append(str(item.get("description")
                               or f"{item.get('kind')} {item.get('table')}.{item.get('column')}"))
            drops_data = drops_data or item.get("kind") in _DATA_LOSS_KINDS
    if not removed:
        prefix = f"[{DESTRUCTIVE_CLASSIFICATION}]"
        removed = [str(r)[len(prefix):].strip() for r in verdict.get("reasons") or []
                   if str(r).startswith(prefix)]
        drops_data = any("deleting" in text or "dropped" in text for text in removed)
    baseline = _read_json_quietly(options.baseline)
    renames: list[dict] = []
    for candidate in report.get("renameCandidates") or []:
        if not isinstance(candidate, dict):
            continue
        score, top = candidate.get("score"), candidate.get("maxScore")
        if not isinstance(score, (int, float)) or not isinstance(top, (int, float)) or top <= 0 \
                or score * 2 < top:
            continue
        concept = candidate.get("concept")
        old = candidate.get("droppedField") or _baseline_field_for_column(
            baseline, concept, candidate.get("droppedColumn"))
        new = candidate.get("addedField") or candidate.get("addedColumn")
        if not old or not new:
            continue
        rename = {"concept": concept, "table": candidate.get("table"), "old": old, "new": new,
                  "score": score, "maxScore": top}
        if concept:
            rename["command"] = (f"{npdev} migrate rename --model {_shell_path(options.model)} "
                                 f"{concept}.{old} {new} --write")
        renames.append(rename)
    return {"removed": removed, "renames": renames, "dropsData": drops_data}


# =====================================================================================
# A refused boot: what the person is told, and what is kept
# =====================================================================================

_REFUSAL_START_MARKERS = (
    "NPDev schema impact report",                          # ImpactReportText: the itemized report
    "requiring an explicit, itemized acknowledgment",      # BeforeMigrateDecisionPass: unacknowledged destructive change
    "the live database is missing column(s) this build requires",  # schema-ahead-of-build refusal
    "B7:refusal_residue",
)


def refusal_block(log_text: str, max_lines: int = REFUSAL_BLOCK_MAX_LINES) -> list[str]:
    """The schema refusal inside a boot log -- from its first marker line up to the first stack frame
    (or `max_lines`). `[]` when the log holds no schema refusal (a crash, a missing JDK, a busy port)."""
    lines = log_text.splitlines()
    start = next((i for i, line in enumerate(lines) if any(m in line for m in _REFUSAL_START_MARKERS)), None)
    if start is None:
        return []
    block: list[str] = []
    for line in lines[start:start + max_lines]:
        if block and (re.match(r"\s+at \S", line) or line.startswith("Caused by:")):
            break
        block.append(line.rstrip())
    while block and not block[-1].strip():
        block.pop()
    return block


def _read_text_quietly(path: Path) -> str:
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return ""


def _keep_failed_boot_log(options: DevOptions) -> Path | None:
    """Copy the failed boot's log aside BEFORE a restore attempt: `boot()` truncates `app.log`, and the
    first failure's log is the only one that explains the failure."""
    try:
        shutil.copyfile(options.app_log, options.failed_boot_log)
    except OSError:
        return None
    return options.failed_boot_log


@dataclass
class PreviousBuild:
    """The jar that was serving when a rebuild began, copied to `.npdev-dev/previous/<name>` BEFORE the build
    wrote over `build/libs/<name>` -- the only thing a restore can honestly boot. `jar` is None when there is
    no such copy; `why_missing` then says why (it becomes part of the DOWN message)."""
    jar: Path | None = None
    why_missing: str = ("no app was serving when the rebuild started, so there is no previous build to "
                        "restart")


_SIGNER = "com.npdev.adapters.runtime.validation.GeneratedFolderSignatureMain"


def _resign_generated(app_root: Path, cli) -> str:
    """A live apply can rewrite files under `npdev-generated/`, which the app hashes at start-up: unsigned, the
    next start (a restore, `_ops/Start-App.ps1`) refuses them. `""` when signed or there is nothing to sign."""
    generated = app_root / "npdev-generated"
    if not generated.is_dir():
        return ""
    jars = sorted(cli._jars_dir_in_use().glob("runtime-validation*.jar"))
    java = cli.java_launcher()
    problem = "no Java or no staged runtime-validation jar"
    if jars and java is not None:
        try:
            done = subprocess.run([java, "-cp", str(jars[-1]), _SIGNER, "--generatedRoot", str(generated)],
                                  capture_output=True, text=True, errors="replace", timeout=60)
            problem = "" if done.returncode == 0 else (done.stderr or done.stdout).strip()[-400:]
        except (OSError, subprocess.TimeoutExpired) as exc:
            problem = str(exc)
    if not problem:
        return ""
    return (f"the change is live, but the app's files could not be signed again ({problem}); save the model once "
            "more or rebuild before starting the app by itself")


def _save_baseline(options: DevOptions, cli) -> None:
    """Remember the model that last ran, with every file it $refs (packs, fragments) at the same relative
    place: the classifier COMPILES this copy, and `packs/identity/pack.json` must resolve from it."""
    options.state_dir.mkdir(parents=True, exist_ok=True)
    options.baseline.write_bytes(options.model.read_bytes())
    sources: set[Path] = set()
    try:
        cli.resolve_split_model(options.model, collect_sources=sources)
    except Exception:  # noqa: BLE001 -- it just ran, so this is not expected; the root copy is still kept
        return
    root = options.model.resolve().parent
    for source in sources:
        if source == options.model.resolve() or not source.is_relative_to(root):
            continue
        target = options.state_dir / source.relative_to(root)
        if target == options.baseline:
            continue
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)


def _clear_previous_build(options: DevOptions) -> None:
    shutil.rmtree(options.previous_build_dir, ignore_errors=True)


# The screens and metadata the running app reads from DISK, not from its jar. GENERATE rewrites them, so a
# restored jar would show the new model's screens over the old server unless they are put back with it.
_SERVED_FROM_DISK = Path("npdev-generated") / "src" / "main" / "resources"


def _put_back_served_files(options: DevOptions) -> str:
    """Copy the stashed screens/metadata back into the app. `""` when done (or nothing was stashed)."""
    stash = options.previous_build_dir / "resources"
    if not stash.is_dir():
        return ""
    served = options.output / _SERVED_FROM_DISK
    try:
        shutil.rmtree(served, ignore_errors=True)
        shutil.copytree(stash, served, dirs_exist_ok=True)
    except OSError as exc:
        return f"the previous screens could not be put back ({exc})"
    return ""


def _stash_previous_build(options: DevOptions, current: AppProcess | None) -> PreviousBuild:
    """Copy the SERVING jar aside, before GENERATE/BUILD (and before Windows stops the app) overwrite it.

    The build always writes `build/libs/FinalExec-<version>.jar` -- the same path every cycle -- so
    without this copy the "previous build" is gone by the time the new jar fails to boot. Only an app
    that is serving counts; any copy left from an earlier cycle is deleted first, because a stale one
    would restore a build that is older than whatever the database has since been through.

    An app that is itself running from the copy (a restored one) is left alone: it IS the previous build.
    A failed copy is not an error of the cycle -- the rebuild goes on, and the DOWN message, if it comes,
    says there was nothing to restore."""
    directory = options.previous_build_dir
    if current is None or not current.alive():
        _clear_previous_build(options)
        return PreviousBuild()
    source = Path(current.jar)
    try:
        if source.resolve().parent == directory.resolve():
            return PreviousBuild(source)
    except OSError:
        pass
    _clear_previous_build(options)
    if not source.is_file():
        return PreviousBuild(None, f"the serving build {source} is not on disk, so it could not be copied aside")
    try:
        directory.mkdir(parents=True, exist_ok=True)
        target = directory / source.name
        shutil.copy2(source, target)
        served = options.output / _SERVED_FROM_DISK
        if served.is_dir():
            shutil.copytree(served, directory / "resources")
    except OSError as exc:
        _clear_previous_build(options)
        return PreviousBuild(None, f"the serving build could not be copied aside before the rebuild ({exc})")
    return PreviousBuild(target)


def _restore_previous_build(options: DevOptions, out: "Output", cli, previous: PreviousBuild,
                            residue: bool) -> tuple[AppProcess | None, str]:
    """`(app, "")` when the previous build is serving again, else `(None, why it was not / could not be)`.

    The restore boots the copy `_stash_previous_build` made, and only then. Two honest refusals:
      * no copy (nothing was serving when the rebuild began, or the copy failed);
      * a refused boot that committed steps (`B7:refusal_residue`) moved the schema toward the new model,
        and an older build is not to be started against it (docs/SCHEMA_EVOLUTION.md#refusals-and-rollback).
    The restored boot is CHECKED: it can fail too (the output folder now holds the NEW generation), and
    then the caller says DOWN."""
    if previous.jar is None:
        return None, previous.why_missing
    if residue:
        return None, ("the refused boot had already committed schema-lifecycle steps on the database "
                      "(B7:refusal_residue above), so the previous build is not restarted against it -- "
                      "docs/SCHEMA_EVOLUTION.md#refusals-and-rollback")
    if not previous.jar.is_file():
        return None, f"the copy of the previous build ({previous.jar}) is gone"
    out.note("restoring the previous build (the copy made before the rebuild)")
    problem = _put_back_served_files(options)
    if problem:
        out.note(problem)
    app = boot(options, previous.jar, cli)
    if app is None:
        return None, f"the previous build did not start either -- its log is {options.app_log}"
    return app, ""


def _handle_failed_boot(options: DevOptions, out: "Output", cli, previous: PreviousBuild) -> AppProcess | None:
    """The new build would not start. Keep its log, say why, restore the previous build when that can work,
    and say plainly when the app is DOWN. Returns the app now serving (the restored one) or None."""
    kept = _keep_failed_boot_log(options)
    log_text = _read_text_quietly(kept or options.app_log)
    block = refusal_block(log_text)
    if block:
        out.note("the app refused to start. Its boot log says:")
        out.block(block)
    else:
        out.note("the app did not start. The end of its boot log:")
        out.detail(log_text)
    classify = getattr(cli, "_classify_boot_failure", None)
    diagnosis = classify(log_text) if callable(classify) else None
    if isinstance(diagnosis, dict) and diagnosis.get("suggestedFix"):
        out.note(f"what to do: {diagnosis['suggestedFix']}")
    app, why_not = _restore_previous_build(
        options, out, cli, previous, residue="B7:refusal_residue" in log_text)
    if app is not None:
        out.note("restored: the previous build is serving again on the PREVIOUS model -- this edit is NOT live.")
        out.note(f"the failed boot's log is kept at {kept or options.app_log}")
        return app
    # `down` names the log; when the copy failed, say where the only copy is (a restore attempt overwrote it).
    out.down(options, why_not, kept or options.app_log)
    return None


def _report_app_state_after_failure(out: "Output", options: DevOptions, cli, current: AppProcess | None,
                                    stopped_for_rebuild: bool, previous: PreviousBuild) -> AppProcess | None:
    """The closing step of a failed GENERATE/BUILD; returns the app that is serving afterwards, if any.

    It used to print "app left running on the previous build" unconditionally -- false on Windows, where
    the app was stopped before GENERATE. Now: still serving -> say so; stopped for the rebuild -> restore
    the previous build from its copy (no boot has run, so there is no residue to worry about) and say
    DOWN if that does not bring it back; never started -> say that."""
    if current is not None:
        problem = _put_back_served_files(options)
        if problem:
            out.note(problem)
        out.note("app left running on the previous build.")
        return current
    if stopped_for_rebuild:
        app, why_not = _restore_previous_build(options, out, cli, previous, residue=False)
        if app is not None:
            out.note("restored: the previous build is serving again on the PREVIOUS model -- this edit is "
                     "NOT live (the rebuild failed).")
            return app
        out.down(options, f"the rebuild failed, and {why_not}")
        return None
    out.note("no app is running. fix the problem above and save again.")
    return None


def _stops_before_build() -> bool:
    """Windows refuses to delete a jar a running process holds, so the loop stops the app before GENERATE
    there. A function rather than an inline `os.name` so tests can drive both platforms' paths."""
    return os.name == "nt"


# =====================================================================================
# One cycle
# =====================================================================================

@dataclass
class CycleResult:
    ok: bool
    phase: str
    fast: bool = False
    elapsed: float = 0.0
    build_seconds: float = 0.0


def generator_failure(output: str) -> list[str]:
    """What the generator itself said when it stopped (`Exception in thread ...` up to Gradle's `FAILURE:`), without
    the stack frames. `npdev generate app` prints the whole Gradle output, so the reason is on screen there; this
    loop prints only the last lines, which are Gradle's own advice. `[]` when the output has no such block."""
    lines = (output or "").splitlines()
    start = next((i for i, line in enumerate(lines) if line.startswith('Exception in thread "')), None)
    if start is None:
        return []
    found: list[str] = []
    for line in lines[start:]:
        if line.startswith("FAILURE:") or len(found) >= REFUSAL_BLOCK_MAX_LINES:
            break
        if not re.match(r"\s+(at |\.\.\. \d+ more)", line):
            found.append(line)
    while found and not found[-1].strip():
        found.pop()
    return found


# The stable text of the generator's warning that extension Java runs here without an operating-system block (B30).
# Twin of ExtensionContainmentWarning.MARKER in the generator; the Manager reads the event this loop makes of it.
EXTENSION_JAVA_WARNING_MARKER = "B30:extension_java_without_os_sandbox"


def extension_java_warning(output: str) -> str | None:
    """The generator's warning line when it printed one, for a caller that captured its output and would drop it."""
    for line in (output or "").splitlines():
        if EXTENSION_JAVA_WARNING_MARKER in line:
            return line.strip()
    return None


def run_cycle(options: DevOptions, current: AppProcess | None, out: "Output", cli,
              changed: list[Path] | None = None) -> tuple[CycleResult, AppProcess | None]:
    """`changed` is what the person saved (None on the first cycle)."""
    started = time.monotonic()
    root = cli.repo_root()
    deadline = time.monotonic() + options.timeout

    # --- validate first: a bad model must never reach GENERATE -----------------------
    out.phase("validate")
    report = options.state_dir / "validation.json"
    try:
        # quiet=True: without it the CLI echoes the whole report as JSON on STDOUT every cycle -- on a
        # terminal that is noise between the phase lines, and with stdout redirected (block-buffered) it
        # surfaced as one copy per save when the loop ended, warnings included, never at startup. The report
        # FILE is the channel read here; `out.warnings_once` / `out.diagnostics` narrate it.
        rc = cli.run_validate_semantic(options.model, report, quiet=True)
    except Exception as exc:  # noqa: BLE001
        out.result("FAILED")
        out.detail(str(exc))
        return CycleResult(False, "VALIDATE", elapsed=time.monotonic() - started), current
    if rc != 0:
        out.result("FAILED")
        out.diagnostics(report)
        _print_boundary_limits(cli, report)
        out.note("app left running on the previous model. fix and save again." if current is not None
                 else "no app is running. fix and save again.")
        return CycleResult(False, "VALIDATE", elapsed=time.monotonic() - started), current
    out.result("ok")
    out.warnings_once(report)

    # --- ENG-5: an app already running -> apply live through the shared router, no restart -
    # `cli._live_apply` classifies (one classifier JVM per save) and routes exactly like Manager
    # Studio: model-reload for anything the runtime can take live, NEEDS_REBUILD otherwise. Tried
    # FIRST, before GENERATE/BUILD (which this path skips entirely) and before the Windows
    # stop-first special case just below -- a failed live apply must not already have killed the
    # app. Any refusal falls through to the unchanged generate+build+restart path beneath it, with
    # the reason printed, never silent.
    #
    # S-1: ... EXCEPT a destructive verdict (MANUAL_REVIEW). That one stops the cycle HERE, before
    # the Windows stop-first branch, GENERATE, BUILD or any database work: the app keeps serving the
    # previous model, and the person is told what was detected and how to declare a rename.
    # The swap carries the model only. A saved config.json or db.definition.json needs the generator, which is
    # also the only thing that can say what is wrong with that file, so such a save always takes the full path.
    settings_changed = bool({options.config, options.config.parent / "db.definition.json"}.intersection(changed or []))
    fast = False
    if settings_changed and current is not None and current.alive() and options.baseline.exists() \
            and options.baseline.read_bytes() != options.model.read_bytes():
        # The model was saved with the settings: the same refusal as below, before anything is stopped.
        out.phase("data-check")
        verdict = _destructive_verdict(options, current, {}, cli, deadline)
        if verdict is not None:
            out.result("REFUSED")
            out.destructive_refusal(options, describe_destructive_edit(
                options, verdict, cli._cli_command_for_next_steps()))
            return CycleResult(False, "REFUSED", fast, time.monotonic() - started), current
        out.result("ok")
    if current is not None and current.alive() and options.baseline.exists() and not settings_changed:
        out.phase("hotswap")
        swapped, swap_detail, live = _try_hot_swap(options, current, out, cli, deadline)
        verdict = None if swapped else _destructive_verdict(options, current, live, cli, deadline)
        if verdict is not None:
            out.result("REFUSED")
            out.destructive_refusal(options, describe_destructive_edit(
                options, verdict, cli._cli_command_for_next_steps()))
            return CycleResult(False, "REFUSED", fast, time.monotonic() - started), current
        out.classification(swapped, swap_detail)
        if swapped:
            out.result("ok")
            unsigned = _resign_generated(options.output, cli)
            if unsigned:
                out.note(unsigned)
            _save_baseline(options, cli)
            return CycleResult(True, "READY", True, time.monotonic() - started), current
        out.result("skipped")
        out.note("falling back to a full regenerate + build + restart")

    # --- S-1 at start-up: nothing is serving, but the database may still hold data -------
    # There is no live router to ask, so the classifier runs here, before anything is built.
    if (current is None or not current.alive()) and _startup_check_needed(options):
        out.phase("data-check")
        report = _classify_for_guard(options, cli, deadline)
        if (report or {}).get("classification") == DESTRUCTIVE_CLASSIFICATION:
            out.result("REFUSED")
            verdict = {"report": report, "reasons": list(report.get("classificationReasons") or [])}
            out.destructive_refusal(options, describe_destructive_edit(
                options, verdict, cli._cli_command_for_next_steps()), serving=False)
            return CycleResult(False, "REFUSED", fast, time.monotonic() - started), current
        out.result("ok")
        if report is None:
            out.note("could not compare with the last model that ran; the app's own start-up check will decide")

    # --- generate + build ------------------------------------------------------------
    # On POSIX the old app keeps serving through GENERATE and BUILD, and only dies at the
    # swap below. On Windows it cannot: config.json's cleanOutputBeforeGenerate deletes the
    # output tree, and Windows refuses to delete a file another process holds open --
    # confirmed live:
    #     FileSystemException: ...\build\libs\FinalExec-0.1.0.jar:
    #     O arquivo ja esta sendo usado por outro processo   (at Files.deleteIfExists)
    # So on Windows we stop first and say so. The cheap 90% of the trust invariant survives
    # either way, because VALIDATE runs before this and a typo -- the common case by far --
    # never reaches GENERATE at all.
    #
    # The copy comes FIRST, while the app is still serving: the build writes to the same
    # `build/libs/<jar>` path every cycle, so a restore after a failed boot has nothing to boot unless the
    # serving jar was copied aside here (`.npdev-dev/previous/`).
    previous = _stash_previous_build(options, current)
    stopped_for_rebuild = False
    if current is not None and _stops_before_build():
        out.note("stopping the app first (Windows cannot replace files a running app holds)")
        current.stop()
        current = None
        stopped_for_rebuild = True

    gen_args = argparse.Namespace(
        model=str(options.model), config=str(options.config), output=str(options.output),
        require_db_definition=False, port=options.port, profile=options.profile,
        timeout=options.timeout, baseline_model=None, keep_running=True,
    )
    out.phase("generate")
    try:
        gen_ok, gen_output = cli._generate_phase_captured(root, gen_args, options.output, deadline)
    except Exception as exc:  # noqa: BLE001
        gen_ok, gen_output = False, str(exc)
    if not gen_ok:
        out.result("FAILED")
        reason = generator_failure(gen_output)
        if reason:
            out.block(reason)
        else:
            out.detail(cli._log_excerpt(gen_output) if hasattr(cli, "_log_excerpt") else gen_output[-800:])
        current = _report_app_state_after_failure(out, options, cli, current, stopped_for_rebuild, previous)
        return CycleResult(False, "GENERATE", fast, time.monotonic() - started), current
    out.result("ok")
    out.extension_java_once(extension_java_warning(gen_output))

    out.phase("build")
    build_started = time.monotonic()
    try:
        # R1.2: incremental (`build -x test` on a warm daemon) by default, falling back to `clean`
        # automatically on failure -- `_build_phase` owns that fallback so this loop never has to.
        # `--clean-build` forces every cycle to skip straight to a clean build.
        build_ok, build_output, jar, fell_back = cli._build_phase(
            options.output, deadline, clean=options.force_clean)
    except Exception as exc:  # noqa: BLE001
        build_ok, build_output, jar, fell_back = False, str(exc), None, False
    build_seconds = time.monotonic() - build_started
    if not build_ok or jar is None:
        out.result("FAILED")
        if fell_back:
            out.note("an incremental build failed and the automatic `clean build` retry failed too")
        classified = cli._classify_build_failure(build_output) if build_output else None
        out.detail((classified or {}).get("message") or (build_output or "")[-800:])
        current = _report_app_state_after_failure(out, options, cli, current, stopped_for_rebuild, previous)
        return CycleResult(False, "BUILD", fast, time.monotonic() - started, build_seconds), current
    out.result("ok")
    if fell_back:
        out.note("incremental build failed -- automatically retried with `clean build` (fell back)")

    # --- the swap: only now does the old app die -------------------------------------
    out.phase("restart")
    if current:
        current.stop()
    app = boot(options, Path(jar), cli)
    if app is None:
        out.result("FAILED")
        # The old app is already gone here, so this is the one place a failure can leave nothing
        # serving. `_handle_failed_boot` keeps the first failure's log, prints the refusal block, restores
        # the previous build from its copy when that can work (and checks it), and says "DOWN" when
        # nothing is serving.
        app = _handle_failed_boot(options, out, cli, previous)
        return CycleResult(False, "BOOT", fast, time.monotonic() - started, build_seconds), app
    out.result("ok")
    # The new build is serving: the copy of the old one has no use left (and would only go stale).
    _clear_previous_build(options)

    _save_baseline(options, cli)
    return CycleResult(True, "READY", fast, time.monotonic() - started, build_seconds), app


# =====================================================================================
# First-run lines: how to sign in, where the API is, what the model's author should know
# =====================================================================================

def api_key_from(key_file: Path) -> str | None:
    """The app's first API key, from `secrets/api-key.env` (`NPDEV_AUTH_API_KEYS=<key>=<user>:<role>:...`,
    several comma-separated) -- None when the file or the line is absent. The Manager reads it the same way."""
    prefix = "NPDEV_AUTH_API_KEYS="
    try:
        lines = key_file.read_text(encoding="utf-8").splitlines()
    except OSError:
        return None
    for raw_line in lines:
        line = raw_line.strip()
        if line.startswith(prefix):
            first = line[len(prefix):].split(",")[0].strip()
            key = first.split("=", 1)[0].strip()
            return key or None
    return None


def sign_in_url(port: int, key: str) -> str:
    """`http://localhost:<port>/#npdev-key=<key>`: the business UI takes the key from the URL FRAGMENT (so it never
    reaches the server or its logs), stores it where the API Key field does, and wipes it from the address bar
    (business-ui-app.mustache `takeKeyFromManager`). Percent-encoded exactly as the Manager's `signed_in_url`."""
    return f"http://localhost:{port}/#npdev-key={urllib.parse.quote(key, safe='')}"


def api_routes(output: Path) -> list[str]:
    """The REST route of every concept, as the generated app really serves it (`endpointBase` in its UI manifest,
    e.g. `/api/concepts/customers` -- the plural table name, not `/api/Customer`). Platform (admin) concepts come
    last. `[]` when the manifest is not there."""
    manifest = _read_json_quietly(output / UI_MANIFEST_RELATIVE)
    own: list[str] = []
    platform: list[str] = []
    for concept in manifest.get("concepts") or []:
        route = concept.get("endpointBase") if isinstance(concept, dict) else None
        if isinstance(route, str) and route:
            (platform if concept.get("admin") else own).append(route)
    return own + platform


def _print_boundary_limits(cli, report_path: Path) -> None:
    """`run_validate_semantic(quiet=True)` also skips its "LIMIT ... run: npdev why <id>" narration, which a failing
    validation needs: an error that is a designed limit reads as "unsupported", not "broken". Re-run that part."""
    narrate = getattr(cli, "_print_boundary_limits", None)
    data = _read_json_quietly(report_path)
    if callable(narrate) and data:
        try:
            narrate(data)
        except Exception:  # noqa: BLE001  (narration only: never fails a cycle)
            pass


# =====================================================================================
# Output -- narration to stderr, events to stdout
# =====================================================================================

def _interactive_terminal() -> bool:
    """Is narration going to a person's terminal (not a pipe, file or test buffer)?"""
    try:
        return bool(sys.stderr.isatty())
    except (AttributeError, ValueError):
        return False


class Output:
    def __init__(self, json_events: bool):
        self.json_events = json_events
        self._open = False
        self._phase = ""
        self._phase_started = 0.0
        self._ticker: tuple[threading.Event, threading.Thread] | None = None
        self._warned: set[str] = set()
        self._said_extension_java = False

    def _w(self, text: str = "") -> None:
        print(text, file=sys.stderr, flush=True)

    def event(self, **kw) -> None:
        if self.json_events:
            print(json.dumps({"ts": time.time(), **kw}), flush=True)

    def banner(self, o: DevOptions, persistent: bool) -> None:
        self._w()
        self._w(f"  model    {o.model}")
        self._w(f"  app      http://localhost:{o.port}")
        if persistent:
            self._w("  data     persists across restarts (db.definition.json)")
        else:
            self._w("  data     IN-MEMORY -- rows are lost on every restart.")
            self._w("           Set database.engine to H2Local in db.definition.json to keep them")
            self._w("           (that is what `npdev init` scaffolds).")
        self._w()
        self._w("  watching. edit the model and save. Ctrl+C to stop.")
        self._w()

    def changed(self, paths: list[Path]) -> None:
        self._w("  " + "-" * 61)
        self._w(f"  {time.strftime('%H:%M:%S')}  changed: {', '.join(p.name for p in paths)}")
        self.event(kind="changed", files=[str(p) for p in paths])

    def phase(self, name: str) -> None:
        self._open = True
        self._phase = name
        self._phase_started = time.monotonic()
        self.event(kind="phase", phase=name)
        stage = STAGES.get(name)
        if stage is None:
            print(f"  {time.strftime('%H:%M:%S')}  {name} ".ljust(52, "."), end=" ", file=sys.stderr, flush=True)
            return
        number, what = stage
        self._w(f"  {time.strftime('%H:%M:%S')}  [{number}/{STAGE_COUNT}] {what}...")
        self._start_ticker()

    def result(self, text: str) -> None:
        if self._open:
            self._stop_ticker()
            if self._phase in STAGES:
                number, _ = STAGES[self._phase]
                took = time.monotonic() - self._phase_started
                verdict = "done in" if text == "ok" else f"{text} after"
                self._w(f"  {time.strftime('%H:%M:%S')}  [{number}/{STAGE_COUNT}] {verdict} {took:.1f}s")
            else:
                print(text, file=sys.stderr, flush=True)
            self._open = False
        self.event(kind="result", result=text)

    def _start_ticker(self) -> None:
        """A "still working (NN s)" line every STILL_WORKING_SECONDS while a stage runs -- only on an
        interactive terminal, so a redirected log or a CI run gets no extra lines."""
        if not _interactive_terminal():
            return
        stop = threading.Event()
        started = self._phase_started

        def tick() -> None:
            while not stop.wait(STILL_WORKING_SECONDS):
                self._w(f"  {time.strftime('%H:%M:%S')}  still working ({int(time.monotonic() - started)} s)")

        thread = threading.Thread(target=tick, name="npdev-dev-ticker", daemon=True)
        self._ticker = (stop, thread)
        thread.start()

    def _stop_ticker(self) -> None:
        if self._ticker is None:
            return
        stop, thread = self._ticker
        self._ticker = None
        stop.set()
        thread.join(timeout=2)

    def close(self) -> None:
        """Stop the still-working ticker, if a stage was interrupted before it ended."""
        self._stop_ticker()

    def classification(self, applied_live: bool, detail: str = "") -> None:
        self.note("change applied live (model-reload)" if applied_live
                  else f"needs a rebuild -- {detail}")
        self.event(kind="classification", appliedLive=applied_live, detail=detail)

    def diagnostics(self, report: Path) -> None:
        try:
            data = json.loads(report.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            self.note(f"see {report}")
            return
        errors = [d for d in (data.get("diagnostics") or []) if d.get("severity") == "error"]
        self._w()
        for d in errors[:8]:
            self._w(f"     {d.get('path') or d.get('section') or ''}")
            self._w(f"       {d.get('message', '')}")
            if d.get("suggestedFix"):
                self._w(f"       -> {d['suggestedFix']}")
            self._w()
        if len(errors) > 8:
            self._w(f"     ... and {len(errors) - 8} more")
            self._w()
        self.event(kind="diagnostics", errorCount=len(errors))

    def detail(self, text: str) -> None:
        for line in (text or "").strip().splitlines()[-8:]:
            self._w(f"       | {line}")

    def note(self, text: str) -> None:
        self._w(f"  {time.strftime('%H:%M:%S')}  {text}")

    def extension_java_once(self, warning: str | None) -> None:
        """The generator's line about extension Java (see EXTENSION_JAVA_WARNING_MARKER), shown once per session, with
        an event for the Manager, which says it in the person's language."""
        if warning and not self._said_extension_java:
            self._said_extension_java = True
            self.note(warning)
            self.event(kind="extensionJavaWithoutSandbox")

    def warnings_once(self, report: Path) -> None:
        """Show each validation WARNING once per session -- at startup, where it can still shape the model --
        instead of re-printing the whole report every save (or, with stdout redirected, in one burst at
        shutdown). A warning already shown is not shown again; a new one is."""
        fresh: list[str] = []
        for diagnostic in _read_json_quietly(report).get("diagnostics") or []:
            if not isinstance(diagnostic, dict) or diagnostic.get("severity") != "warning":
                continue
            message = str(diagnostic.get("message") or "").strip()
            if message and message not in self._warned:
                self._warned.add(message)
                fresh.append(message)
        for message in fresh[:MAX_WARNINGS_SHOWN]:
            self.note(f"warning: {message}")
        if len(fresh) > MAX_WARNINGS_SHOWN:
            self.note(f"... and {len(fresh) - MAX_WARNINGS_SHOWN} more warning(s): see {report}")
        if fresh:
            self.event(kind="warnings", count=len(fresh), messages=fresh)

    def first_run(self, o: DevOptions, key: str | None, key_file: Path, routes: list[str]) -> None:
        """Printed once, when the app is first up: the key, the address that signs the business UI in with it, and
        a REAL API route. The key goes to this console only -- never into a JSON event (the `firstRun` event
        carries the address WITHOUT the fragment) and never into a log file."""
        if npdev_app_auth.uses_accounts(o.output):
            self._first_run_with_accounts(o, routes)
            return
        if key:
            # Same once-only "X-Api-Key: <key>" courtesy every other launcher on this platform gives
            # (OperationalRunbookEmitter's Ensure-NpdevApiKey); the REST API takes the key in that header.
            self.note(f"X-Api-Key: {key}  (saved to {key_file})")
            self.note(f"Open {sign_in_url(o.port, key)}   (signs the business screen in; the key stays in the "
                      "address fragment)")
        else:
            self.note(f"Open http://localhost:{o.port}   (sign in with the API key in {key_file})")
        if routes:
            also = f"; also {', '.join(routes[1:3])}" if len(routes) > 1 else ""
            self.note(f"API  GET http://localhost:{o.port}{routes[0]}   (one route per concept{also}; "
                      "send the key as the X-Api-Key header)")
        self.event(kind="firstRun", url=f"http://localhost:{o.port}", apiRoutes=routes, keyFile=str(key_file))

    def _first_run_with_accounts(self, o: DevOptions, routes: list[str]) -> None:
        """An app with accounts has no key and no key link: say where the first administrator's username and
        password are (the path only, never what is in the file)."""
        admin_file = npdev_app_auth.first_admin_file(o.output)
        self.note(f"Open http://localhost:{o.port}   ({npdev_app_auth.sign_in_hint(o.output)})")
        if not admin_file.is_file():
            self.note("that file is written on the app's first start, when nobody exists yet; if this database "
                      "already had people, sign in as one of them")
        if routes:
            also = f"; also {', '.join(routes[1:3])}" if len(routes) > 1 else ""
            self.note(f"API  GET http://localhost:{o.port}{routes[0]}   (one route per concept{also}; "
                      f"POST {npdev_app_auth.LOGIN_PATH} first, then send Authorization: Bearer <token>)")
        self.event(kind="firstRun", url=f"http://localhost:{o.port}", apiRoutes=routes,
                   signInFile=str(admin_file))

    # Continuation lines of a multi-line message line up under the text after the time stamp.
    _INDENT = " " * 12

    def block(self, lines: list[str]) -> None:
        """A quoted excerpt (the boot log's refusal block), every line, `| `-prefixed like `detail`."""
        for line in lines:
            self._w(f"       | {line}")

    def destructive_refusal(self, o: DevOptions, finding: dict, serving: bool = True) -> None:
        """S-1: the edit was REFUSED before anything was generated or built; the app was not touched.
        `serving=False`: refused at start-up, so there is no running app to reassure anyone about."""
        pad = self._INDENT
        self.note("REFUSED: this edit is destructive or needs a manual review. Nothing was generated or built"
                  + (", and your app was NOT stopped." if serving
                     else ". The app was not started and its data was not touched."))
        for text in finding["removed"]:
            self._w(f"{pad}  - {text}")
        for rename in finding["renames"]:
            old = f"{rename['concept']}.{rename['old']}" if rename.get("concept") else rename["old"]
            self._w(f"{pad}Looks like a RENAME: {old} -> {rename['new']} "
                    f"(score {rename['score']}/{rename['maxScore']}). NPDev never guesses a rename: a wrong "
                    "guess deletes the column's data.")
            self._w(f"{pad}To keep the data, declare it, either:")
            self._w(f"{pad}  1. in model.json, on the new field:   "
                    f"\"{rename['new']}\": {{ ..., \"renamedFrom\": \"{rename['old']}\" }}")
            if rename.get("command"):
                self._w(f"{pad}  2. or put the old name back first (the command renames the field it finds), then run:")
                self._w(f"{pad}       {rename['command']}")
        if not finding["renames"] and finding.get("dropsData"):
            self._w(f"{pad}No rename candidate was found. If one of these is really a rename, declare it with "
                    "\"renamedFrom\": \"<old name>\" on the new field.")
        if finding.get("dropsData"):
            self._w(f"{pad}To really drop it and start from an empty database (ALL the app's data is lost, not only "
                    f"this): stop `npdev dev`, delete the app's database ({o.output / 'data'} for H2Local) and start "
                    "it again.")
            self._w(f"{pad}To keep the rest of the data, acknowledge only this change, as described here:")
        self._w(f"{pad}See docs/SCHEMA_EVOLUTION.md#acknowledging-destructive-changes.")
        if serving:
            self._w(f"{pad}Your app is still serving the previous model on http://localhost:{o.port}. "
                    "Fix model.json and save: this loop is still watching.")
        else:
            self._w(f"{pad}The app is NOT running. Fix model.json and save: this loop is still watching and "
                    "will start it.")
            # What this check cannot see (an acknowledgment already given, a server database already emptied).
            self._w(f"{pad}Already acknowledged this change, or emptied the database? Delete {o.baseline} and "
                    "start `npdev dev` again: the app's own start-up check then decides.")
        self.event(kind="refused", reason="destructive-edit", removed=finding["removed"],
                   renames=finding["renames"], appRunning=serving)

    def down(self, o: DevOptions, why: str, failed_boot_log: Path | None = None) -> None:
        """Nothing is serving. Said plainly, with why it was not restored and how to get the app back."""
        pad = self._INDENT
        self.note(f"the app is DOWN: nothing is serving http://localhost:{o.port} right now.")
        if why:
            self._w(f"{pad}why it is not back: {why}")
        if failed_boot_log is not None:
            self._w(f"{pad}the failed boot's log: {failed_boot_log}")
        self._w(f"{pad}to get it back: fix the cause above and save. This loop is still watching and will "
                "rebuild and start the app again.")
        self.event(kind="down", reason=why,
                   failedBootLog=str(failed_boot_log) if failed_boot_log is not None else None)

    def ready(self, r: CycleResult, port: int, key_file: Path | None = None,
              sign_in_file: Path | None = None) -> None:
        # OPS-1: say where to log in -- the key file's PATH, never the key itself.
        key_hint = f"   (API key: {key_file})" if key_file else ""
        if sign_in_file:
            key_hint = f"   (sign in: {sign_in_file})"
        self.note(f"ready in {r.elapsed:.1f}s   http://localhost:{port}{key_hint}")
        self.event(kind="ready", seconds=round(r.elapsed, 1), metadataOnly=r.fast)

    def build_timing(self, seconds: float, previous: float | None) -> None:
        """R1.2's own done-when: a before/after pair, so the incremental speedup is observable
        rather than asserted. `previous is None` on the very first cycle -- there is no "before" yet,
        so it says so instead of printing a lone number that looks like the whole feature."""
        if previous is None:
            self.note(f"build: {seconds:.1f}s (first build this session -- later saves reuse a warm daemon)")
        else:
            speedup = f", {previous / seconds:.1f}x faster" if seconds > 0 else ""
            self.note(f"build: {seconds:.1f}s   (previous: {previous:.1f}s{speedup})")
        self.event(kind="buildTiming", seconds=round(seconds, 1),
                   previousSeconds=round(previous, 1) if previous is not None else None)


# =====================================================================================
# Lifecycle
# =====================================================================================

class Stopper:
    """Ctrl+C must stop the loop AND the app it started, promptly.

    A flag alone is not enough: a cycle spends most of its time inside GENERATE/BUILD
    subprocesses, so a flag checked between phases can leave Ctrl+C looking ignored for
    45 seconds (observed live: "STILL RUNNING" 12s after SIGINT). The second interrupt is
    therefore escalated -- the first asks politely, the second stops waiting.
    """

    def __init__(self) -> None:
        self.requested = False
        self._on_stop = None

    def bind(self, on_stop) -> None:
        self._on_stop = on_stop

    def install(self) -> None:
        def handler(_signum, _frame):  # noqa: ANN001
            if self.requested:
                # Second Ctrl+C: tear the app down now and leave, mid-phase.
                if self._on_stop is not None:
                    try:
                        self._on_stop()
                    except Exception:  # noqa: BLE001
                        pass
                raise KeyboardInterrupt
            self.requested = True
            print("\n  stopping after this step -- press Ctrl+C again to stop now",
                  file=sys.stderr, flush=True)
        signal.signal(signal.SIGINT, handler)
        if hasattr(signal, "SIGTERM"):
            signal.signal(signal.SIGTERM, handler)


def _lock_holder(lockfile: Path) -> int | None:
    """The pid currently holding this port's dev lock, or None if free/stale."""
    try:
        pid = int(lockfile.read_text(encoding="utf-8").strip())
    except (OSError, ValueError):
        return None
    if pid == os.getpid():
        return None
    # Liveness alone is not enough: operating systems recycle PIDs, so a dead dev loop's pid
    # can come back as something unrelated and block this port forever (observed live -- a
    # recycled pid held the lock after a force-kill). Require the holder to actually BE a
    # python process before believing it is us.
    try:
        if os.name == "nt":
            # tasklist answers in the console's code page (cp850 on a Portuguese Windows), and under PYTHONUTF8=1
            # its accented "no task" reply is not UTF-8: only the ASCII pid and image name are read, so replace.
            out = subprocess.run(["tasklist", "/FI", f"PID eq {pid}", "/NH"],
                                 capture_output=True, text=True, errors="replace", timeout=10).stdout or ""
            alive = str(pid) in out and "python" in out.lower()
        else:
            os.kill(pid, 0)
            cmdline = Path(f"/proc/{pid}/cmdline").read_bytes().decode("utf-8", "replace")
            alive = "python" in cmdline.lower() or not Path("/proc").exists()
    except (OSError, subprocess.SubprocessError):
        alive = False
    if alive:
        return pid
    lockfile.unlink(missing_ok=True)
    return None


def _is_persistent(config: Path) -> bool:
    """Does this app keep its data across restarts?

    Read, never rewritten: the engine is a generation-time input the user owns. `npdev init`
    already scaffolds H2Local + KeepExistingIfCompatible, so this is a warning path, not a
    default to override.
    """
    engine = _database_engine(config)
    return bool(engine) and engine.lower() != "inmemory"


def _database_engine(config: Path) -> str:
    """`database.engine` of the db.definition.json beside `config`; "" when there is none to read."""
    db_def = config.parent / "db.definition.json"
    try:
        engine = (json.loads(db_def.read_text(encoding="utf-8")).get("database") or {}).get("engine")
    except (OSError, json.JSONDecodeError, AttributeError):
        return ""
    return engine if isinstance(engine, str) else ""


def dev(args: argparse.Namespace, cli) -> int:
    options = DevOptions(
        model=Path(args.model).expanduser().resolve(),
        config=Path(args.config).expanduser().resolve(),
        output=Path(args.output).expanduser().resolve(),
        port=args.port, profile=args.profile, timeout=args.timeout,
        json_events=getattr(args, "json", False),
        force_clean=getattr(args, "clean_build", False),
    )
    if not options.model.exists():
        print(f"npdev dev: model not found: {options.model}", file=sys.stderr)
        return 2
    options.state_dir.mkdir(parents=True, exist_ok=True)

    holder_pid = _lock_holder(options.lockfile)
    if holder_pid is not None:
        print(f"npdev dev is already running on port {options.port} (pid {holder_pid}).",
              file=sys.stderr)
        return 2
    # A lockfile whose owner is gone is stale, not a conflict: if we only checked existence,
    # one crash or force-kill would block this port forever and the user would have no idea
    # why (observed live after a Stop-Process during development).
    options.lockfile.write_text(str(os.getpid()), encoding="utf-8")

    stop = Stopper()
    out = Output(options.json_events)
    app: AppProcess | None = None
    # A mutable cell so the signal handler can reach whatever app is current right now --
    # `app` is rebound every cycle, so closing over the name is not enough.
    holder: dict[str, AppProcess | None] = {"app": None}
    stop.bind(lambda: holder["app"].stop() if holder["app"] else None)
    stop.install()
    # R1.2's own done-when: `npdev dev` prints a before/after timing pair, so the incremental
    # speedup is observable rather than just asserted. `None` on cycle 1 -- there is no "before" yet.
    previous_build_seconds: float | None = None
    first_run_shown = False
    key_file = options.output / "secrets" / "api-key.env"

    def settle(result: CycleResult, running: AppProcess | None) -> None:
        """What every cycle ends with: remember the app, print timing and, when the app is up, `ready`."""
        nonlocal previous_build_seconds, first_run_shown
        holder["app"] = running
        if result.build_seconds > 0:
            out.build_timing(result.build_seconds, previous_build_seconds)
            previous_build_seconds = result.build_seconds
        if not result.ok:
            return
        if npdev_app_auth.uses_accounts(options.output):
            out.ready(result, options.port, sign_in_file=npdev_app_auth.first_admin_file(options.output))
        else:
            out.ready(result, options.port, key_file)
        if not first_run_shown:
            # Once, at the FIRST cycle that brings the app up (not only a first cycle that succeeds): the key,
            # the address that signs in, a real API route. Every later cycle reuses the same
            # secrets/api-key.env, so repeating it on every save would just be noise.
            first_run_shown = True
            out.first_run(options, api_key_from(key_file), key_file, api_routes(options.output))

    try:
        out.banner(options, _is_persistent(options.config))
        _reclaim_orphan(options, out)
        result, app = run_cycle(options, None, out, cli)
        settle(result, app)
        while not stop.requested:
            changed = wait_for_change(watch_set(options, cli), stop)
            if stop.requested or not changed:
                break
            out.changed(changed)
            result, app = run_cycle(options, app, out, cli, changed)
            settle(result, app)
        return 0
    except KeyboardInterrupt:
        return 0
    finally:
        # Never orphan a JVM, on any exit path including an exception.
        out.close()
        if app is not None:
            out.note("stopping the app")
            app.stop()
        _clear_previous_build(options)
        _forget_ops_pid(options)
        (options.state_dir / "app.pid").unlink(missing_ok=True)
        options.lockfile.unlink(missing_ok=True)


def add_arguments(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--model", help="Path to model.json (default: ./model.json).")
    parser.add_argument("--config", help="Path to config.json (default: beside the model).")
    parser.add_argument("--output", help="Where to generate the app (default: ../<dir>-app).")
    parser.add_argument("--port", type=int, default=8080, help="Server port (default 8080).")
    parser.add_argument("--profile", default="dev", help="Spring profile (default 'dev').")
    parser.add_argument("--timeout", type=int, default=420,
                        help="Wall-clock budget per GENERATE+BUILD cycle, in seconds.")
    parser.add_argument(
        "--clean-build", action="store_true",
        help="R1.2: force a full `clean build` every cycle instead of the default incremental "
             "`build` on a warm daemon. The default already falls back to `clean` automatically "
             "when an incremental build fails -- this flag is for when you want every cycle clean, "
             "not for recovering from a failure.",
    )
    parser.add_argument("--json", action="store_true",
                        help="Emit one JSON event per phase transition on stdout.")
