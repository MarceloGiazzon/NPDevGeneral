"""OPS-12: `npdev upgrade --app <dir>` -- a guarded in-place upgrade of a generated app.

    PREFLIGHT  app is a generated app; model/config inferred like `npdev run app`; app stopped
               (and not supervised by an installed service that would restart the old JVM)
    VALIDATE   structural + semantic model validation -- refuse on errors (nothing is copied or
               touched yet), suggest `npdev migrate dsl-2`
    BACKUP     code (jar + npdev-generated + _ops) and data (H2: a copy of data/ while the app is
               stopped; Postgres/MySQL: deploy/backup.sh) into <app>/data/backups/pre-upgrade-<UTC>/
    BUILD      cli.run_app's GENERATE + BUILD phases (same code path, never a second copy)
    IMPACT     java -Dnpdev.schema.lifecycle.mode=REPORT_ONLY -jar <new jar>: 0 safe, 2 attention,
               3 destructive (refuse unless --allow-destructive); writes nothing
    BOOT/READY cli.run_app's BOOT/READY (applies the schema migration for real)
    ROLLBACK   on any failure after BACKUP: restore jar + generated code (+ embedded data), boot the
               old jar, health-check it -> ROLLED_BACK, or ROLLBACK_FAILED with the backup path

`cli` is the npdev_cli module, injected exactly the way dev_loop.py receives it (no circular import).
Server-engine (Postgres/MySQL) DATA is never auto-restored: the migration may be fine and the failure
elsewhere, so the exact restore command is printed instead.

Never put an API key or a DB password in the result: the diagnostics name files, not secrets.
"""
from __future__ import annotations

import argparse
import json
import re
import shutil
import subprocess
import tempfile
import time
from pathlib import Path

import npdev_monitor

PHASES = ("PREFLIGHT", "BACKUP", "VALIDATE", "BUILD", "IMPACT", "BOOT", "READY", "ROLLBACK")

UPGRADED = "UPGRADED"
REFUSED = "REFUSED"
ROLLED_BACK = "ROLLED_BACK"
ROLLBACK_FAILED = "ROLLBACK_FAILED"

_CODE_ITEMS = ("npdev-generated", "_ops")


# --------------------------------------------------------------------------------------------
# Backup / restore primitives
# --------------------------------------------------------------------------------------------
def backup_dir_for(app_root: Path) -> Path:
    stamp = time.strftime("%Y%m%dT%H%M%SZ", time.gmtime())
    return app_root / "data" / "backups" / f"pre-upgrade-{stamp}"


def backup_code(app_root: Path, dest: Path, find_jar) -> Path | None:
    jar = find_jar(app_root)
    (dest / "code").mkdir(parents=True, exist_ok=True)
    if jar is not None:
        shutil.copy2(jar, dest / "code" / jar.name)
    for name in _CODE_ITEMS:
        source = app_root / name
        if source.is_dir():
            shutil.copytree(source, dest / "code" / name)
    return jar


def backup_embedded_data(data_root: Path, dest: Path) -> None:
    """App is STOPPED here, so a file copy of data/ is consistent. backups/ itself is skipped."""
    if data_root.is_dir():
        shutil.copytree(data_root, dest / "data", ignore=shutil.ignore_patterns("backups"))
    else:
        (dest / "data").mkdir(parents=True, exist_ok=True)


def backup_server_data(app_root: Path) -> subprocess.CompletedProcess | None:
    script = app_root / "deploy" / "backup.sh"
    if not script.is_file() or shutil.which("bash") is None:
        return None
    return subprocess.run(["bash", str(script)], cwd=str(app_root), capture_output=True, text=True,
                          timeout=1800)


def _copy_server_dump(app_root: Path, dest: Path, completed: subprocess.CompletedProcess) -> Path | None:
    """backup.sh writes <app>/backups/<db>-<ts>.sql, and a regeneration wipes everything outside
    data/logs/secrets -- so the dump is copied INTO the backup dir before the build can delete it."""
    match = re.findall(r"Done:\s*(\S+)", completed.stdout or "")
    if not match:
        return None
    dump = Path(match[-1])
    if not dump.is_absolute():
        dump = app_root / dump
    if not dump.is_file():
        return None
    target = dest / "db-dump"
    target.mkdir(parents=True, exist_ok=True)
    shutil.copy2(dump, target / dump.name)
    return target / dump.name


def restore(app_root: Path, dest: Path, embedded: bool, data_root: Path | None = None) -> None:
    data_root = data_root or (app_root / "data")
    if embedded and (dest / "data").is_dir():
        if data_root.is_dir():
            for child in data_root.iterdir():
                if child.name != "backups":
                    shutil.rmtree(child) if child.is_dir() else child.unlink()
        shutil.copytree(dest / "data", data_root, dirs_exist_ok=True)
    libs = app_root / "build" / "libs"
    if libs.is_dir():
        for stale in libs.glob("FinalExec-*.jar"):
            stale.unlink()
    for jar in (dest / "code").glob("FinalExec-*.jar"):
        libs.mkdir(parents=True, exist_ok=True)
        shutil.copy2(jar, libs / jar.name)
    for name in _CODE_ITEMS:
        if (dest / "code" / name).is_dir():
            shutil.rmtree(app_root / name, ignore_errors=True)
            shutil.copytree(dest / "code" / name, app_root / name)


_ACK_TOKEN_LINE = re.compile(r"acknowledgment token:\s*([0-9A-Za-z]{16,})")


def impact_run(java: str, jar: Path, app_root: Path, profile: str, timeout: int = 600) -> tuple[int, str]:
    """REPORT_ONLY boot of the new jar: its exit code (0 clean, 2 attention, 3 destructive) and the
    report text it printed, which carries the `acknowledgment token: <hex>` line for a destructive one."""
    completed = subprocess.run(
        [java, "-Dnpdev.schema.lifecycle.mode=REPORT_ONLY", "-jar", str(jar),
         f"--spring.profiles.active={profile}"],
        cwd=str(app_root), capture_output=True, text=True, timeout=timeout)
    return completed.returncode, (completed.stdout or "") + "\n" + (completed.stderr or "")


def impact_exit_code(java: str, jar: Path, app_root: Path, profile: str, timeout: int = 600) -> int:
    return impact_run(java, jar, app_root, profile, timeout)[0]


def parse_ack_token(report_text: str) -> str | None:
    """REG-321: the itemized acknowledgment token the impact report printed, or None."""
    found = _ACK_TOKEN_LINE.findall(report_text or "")
    return found[-1] if found else None


_DESTRUCTIVE_ROW = re.compile(r"^\s*!!\s+(DESTRUCTIVE_[A-Z_]+)\s+(\S+)\s+(\S+)(?:\s|$)", re.MULTILINE)
_DESTRUCTIVE_SUMMARY = re.compile(r"summary:\s*\d+\s+safe\s*/\s*\d+\s+attention\s*/\s*(\d+)\s+destructive")


def parse_destructive_rows(report_text: str) -> tuple[list[tuple[str, str, str]], int | None]:
    """REG-321 (3): the destructive rows of the impact report as (safety class, table, column or ""),
    and the destructive count its summary line states (None when there is no summary)."""
    rows = [(m.group(1), m.group(2), "" if m.group(3) == "-" else m.group(3))
            for m in _DESTRUCTIVE_ROW.finditer(report_text or "")]
    summary = _DESTRUCTIVE_SUMMARY.findall(report_text or "")
    return rows, (int(summary[-1]) if summary else None)


def _snake(value: str) -> str:
    """SqlIdentifierSupport.toSnake: lower-case, an underscore before an upper-case letter that follows a
    lower-case letter or digit, every other non-alphanumeric to an underscore."""
    out, previous = [], ""
    for index, ch in enumerate((value or "").strip().replace("::", "_")):
        if ch.isupper() and index > 0 and (previous.islower() or previous.isdigit()):
            out.append("_")
        out.append(ch.lower() if ch.isalnum() else "_")
        previous = ch
    return re.sub(r"^_+|_+$", "", re.sub(r"_+", "_", "".join(out)))


def _table_of(concept: str) -> str:
    """SqlIdentifierSupport.toSnakePlural: snake-case plus "s" (kept as is when it already ends in s)."""
    base = _snake(concept)
    return base if not base or base.endswith("s") else base + "s"


def unacknowledged_destructive_items(report_text: str, ack_items: list[str]) -> list[str]:
    """REG-321 (3): the destructive rows of the impact report that NO ticked item covers. `ack_items` are
    `Concept` (its whole table) and `Concept.field` (one column) -- the removals the person ticked.
    Fails closed: when the rows cannot all be read, or their number is not the one the summary states, the
    report itself is returned as the one unacknowledged item, so a naming convention this does not know
    (an explicit tableName, a junction table) refuses rather than acknowledging blind."""
    rows, declared = parse_destructive_rows(report_text)
    if declared is None or declared != len(rows):
        return ["(the impact report's destructive rows could not be read)"]
    tables = {_table_of(item) for item in ack_items if "." not in item}
    columns = set()
    for item in ack_items:
        if "." in item:
            concept, _, field = item.partition(".")
            columns.add((_table_of(concept), _snake(field)))
    missing = []
    for safety, table, column in rows:
        if safety == "DESTRUCTIVE_DROP_TABLE" and not column:
            covered = table in tables
        elif safety == "DESTRUCTIVE_DROP_COLUMN":
            covered = (table, column) in columns or table in tables
        else:
            covered = False  # a narrowing or anything else is never in a removal preview
        if not covered:
            missing.append(f"{table}.{column}" if column else table)
    return missing


# --------------------------------------------------------------------------------------------
# Preflight helpers
# --------------------------------------------------------------------------------------------
def _service_slug(app_id: str) -> str:
    slug = re.sub(r"[^A-Za-z0-9_.-]", "-", app_id or "")
    return slug or "app"


def service_state(app_id: str, is_windows: bool) -> str:
    """Is the supervisor `Install-Service.ps1` / `install-service.sh` registers -- `npdev-<slug(appId)>`,
    a root-path Scheduled Task or the system unit /etc/systemd/system/<name>.service -- present? If it
    is, it would restart the OLD jar in the middle of the upgrade.

    Answers "yes", "no" or "unknown" (X0: a probe that cannot run is NOT evidence of absence; the
    caller refuses on "unknown" unless --force). Both probes are locale-independent: the task list is
    matched by name rather than by parsing an error message."""
    name = f"npdev-{_service_slug(app_id)}"
    try:
        if is_windows:
            listing = subprocess.run(["schtasks", "/Query", "/FO", "CSV", "/NH"],
                                     capture_output=True, text=True, timeout=30)
            if listing.returncode != 0:
                return "unknown"
            wanted = f'"\\{name}"'.lower()
            return "yes" if any(line.strip().lower().startswith(wanted + ",")
                                for line in listing.stdout.splitlines()) else "no"
        if Path(f"/etc/systemd/system/{name}.service").exists():
            return "yes"
        if shutil.which("systemctl") is None:
            # install-service.sh refuses without systemctl, so no unit can have been registered.
            return "no"
        shown = subprocess.run(["systemctl", "show", "-p", "LoadState", "--value", f"{name}.service"],
                               capture_output=True, text=True, timeout=20)
        state = shown.stdout.strip()
        if shown.returncode != 0 or not state:
            return "unknown"
        return "no" if state in ("not-found", "masked") else "yes"
    except (OSError, subprocess.SubprocessError):
        return "unknown"


def _stop_app(cli, app_root: Path, record: dict, wait_seconds: int = 60) -> bool:
    """Run the app's own _ops stop script, then wait until nothing listens on its port."""
    ops = app_root / "_ops"
    if cli._is_windows_platform():
        script = ops / "Stop-App.ps1"
        shell = cli._find_powershell()
        command = [shell, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(script)] if shell else None
    else:
        script = ops / "stop-app.sh"
        command = ["sh", str(script)]
    if command is None or not script.is_file():
        return False
    try:
        subprocess.run(command, cwd=str(app_root), capture_output=True, text=True, timeout=120)
    except (OSError, subprocess.SubprocessError):
        return False
    port = record.get("port")
    deadline = time.monotonic() + wait_seconds
    while time.monotonic() < deadline:
        if not port or not cli._is_port_in_use(int(port)):
            return True
        time.sleep(1)
    return False


# --------------------------------------------------------------------------------------------
# The orchestrator
# --------------------------------------------------------------------------------------------
def _run_app_args(args: argparse.Namespace, app_root: Path, port: int, remaining: int, **overrides):
    values = dict(vars(args))
    values.update(
        output=str(app_root), port=port, timeout=max(int(remaining), 30), baseline_model=None,
        keep_running=False, clean=False, require_db_definition=False,
        stop_after_build=False, skip_generate_and_build=False)
    values.update(overrides)
    return argparse.Namespace(**values)


def _first_errors(report: dict, limit: int = 5) -> list[dict]:
    errors = [d for d in report.get("diagnostics", [])
              if isinstance(d, dict) and str(d.get("severity", "error")).lower() == "error"]
    return errors[:limit]


def upgrade_app(args: argparse.Namespace, cli) -> dict:
    started = time.monotonic()
    timeout = int(getattr(args, "timeout", None) or 900)

    def remaining() -> int:
        return max(int(timeout - (time.monotonic() - started)), 30)

    result: dict = {"phase": "PREFLIGHT", "ok": False, "outcome": REFUSED, "backupDir": None,
                    "diagnostics": [], "baseUrl": None}

    def refuse(code: str, message: str, fix: str | None = None, phase: str | None = None) -> dict:
        result["phase"] = phase or result["phase"]
        result["diagnostics"].append(cli._diag(result["phase"], code, message, suggested_fix=fix))
        return result

    # ---- PREFLIGHT ---------------------------------------------------------------------------
    app_input = Path(args.app).expanduser().resolve()
    record = cli.npdev_monitor.probe_app(app_input, include_info=False)
    if not record.get("isAppRoot"):
        return refuse("NOT_AN_APP", record.get("detail") or f"not a generated NPDev app: {app_input}",
                      "Point --app at the generated app directory (the one holding _ops/).")
    app_root = Path(record.get("finalAppRoot") or app_input)
    port = getattr(args, "port", None) or record.get("port") or 8080
    engine = str(record.get("engine") or "")
    is_embedded = engine.upper().startswith("H2")
    is_memory = engine.lower() == "inmemory"
    data_root = Path(record["dataRoot"]) if (is_embedded and record.get("dataRoot")) else app_root / "data"

    listening = bool(record.get("listening")) or cli._is_port_in_use(int(port))
    if listening:
        if not getattr(args, "stop", False):
            return refuse("APP_RUNNING",
                          f"the app is running (something is listening on port {port}); a file copy of "
                          "its data is only consistent while it is stopped.",
                          f"Stop it first ({npdev_monitor.ops_script_hint('Stop-App.ps1')}), or pass --stop to let upgrade do it.")
        if not _stop_app(cli, app_root, record):
            return refuse("STOP_FAILED", f"could not stop the app on port {port} with its _ops stop script.",
                          "Stop it manually, then re-run.")
    service = service_state(str(record.get("name") or ""), cli._is_windows_platform())
    if service == "yes":
        return refuse("SERVICE_INSTALLED",
                      "an installed service/scheduled task supervises this app and would restart the old "
                      "jar in the middle of the upgrade.",
                      "Stop the service first (_ops/Uninstall-Service.ps1 or uninstall-service.sh), upgrade, "
                      "then install it again.")
    if service == "unknown" and not getattr(args, "force", False):
        return refuse("SERVICE_STATE_UNKNOWN",
                      "could not determine whether an installed service/scheduled task supervises this app "
                      "(the schtasks/systemctl probe did not answer); one would restart the old jar in the "
                      "middle of the upgrade.",
                      "Check by hand (schtasks /Query /TN npdev-<appId>, or systemctl status "
                      "npdev-<appId>.service); if none is installed, re-run with --force.")

    infer_args = _run_app_args(args, app_root, int(port), remaining())
    failure = cli._infer_run_app_paths(infer_args)
    if failure is not None:
        fallback = record.get("modelPath")
        if not getattr(args, "model", None) and fallback and Path(fallback).is_file() \
                and (Path(fallback).parent / "config.json").is_file():
            infer_args.model = fallback
            infer_args.config = getattr(args, "config", None) or str(Path(fallback).parent / "config.json")
            infer_args.output = str(app_root)
        else:
            result["diagnostics"].append(failure)
            return result
    infer_args.output = str(app_root)
    model_path = Path(infer_args.model).expanduser().resolve()

    # ---- VALIDATE ----------------------------------------------------------------------------
    result["phase"] = "VALIDATE"
    try:
        with tempfile.TemporaryDirectory(prefix="npdev-upgrade-validate-") as tmp:
            report_path = Path(tmp) / "report.json"
            cli.run_validate_semantic(model_path, report_path, quiet=True)
            report = json.loads(report_path.read_text(encoding="utf-8")) if report_path.is_file() else {}
    except Exception as exc:  # CliError or an unreadable report -- nothing was changed yet
        return refuse("VALIDATION_UNAVAILABLE", f"could not validate the model: {exc}", None)
    if report.get("status") == "failed":
        errors = _first_errors(report)
        retired = any(re.search(r"retired|alias|deprecated|legacy", f"{e.get('code', '')} {e.get('message', '')}", re.I)
                      for e in errors)
        for e in errors:
            result["diagnostics"].append(cli._diag(
                "VALIDATE", str(e.get("code") or "VALIDATION_ERROR"), str(e.get("message") or ""),
                suggested_fix=e.get("suggestedFix")))
        if retired:
            result["diagnostics"].append(cli._diag(
                "VALIDATE", "RETIRED_SYNTAX", "the model uses retired DSL syntax.",
                suggested_fix=f"npdev migrate dsl-2 --input {model_path} --write"))
        return result  # nothing was changed yet, so there is nothing to roll back

    # ---- BACKUP ------------------------------------------------------------------------------
    result["phase"] = "BACKUP"
    java = cli.java_launcher()
    if java is None:
        return refuse("JAVA_NOT_FOUND", "No Java runtime was found (JAVA_HOME / PATH).",
                      "Install a JDK 17+, or set JAVA_HOME. `npdev doctor` shows what is found.")
    if not is_embedded and not is_memory and not getattr(args, "skip_db_backup", False):
        # Fail BEFORE any build: a server database cannot be rolled back by this command.
        script = app_root / "deploy" / "backup.sh"
        if not script.is_file() or shutil.which("bash") is None:
            return refuse("NO_DB_BACKUP",
                          f"engine {engine or 'unknown'} is a server database and there is no deploy/backup.sh "
                          "(or no bash) to dump it with.",
                          "back up the database yourself, then pass --skip-db-backup")
    dest = backup_dir_for(app_root)
    dest.mkdir(parents=True, exist_ok=True)
    result["backupDir"] = str(dest)
    old_jar = backup_code(app_root, dest, cli._find_jar)
    server_dump: Path | None = None
    if is_embedded:
        backup_embedded_data(data_root, dest)
    elif not is_memory and not getattr(args, "skip_db_backup", False):
        completed = backup_server_data(app_root)
        if completed is None or completed.returncode != 0:
            return refuse("DB_BACKUP_FAILED",
                          "deploy/backup.sh failed: " + ((completed.stderr or "")[-300:] if completed else "not runnable"),
                          "Fix the backup (is the compose database up?), or pass --skip-db-backup after "
                          "backing the database up yourself.")
        server_dump = _copy_server_dump(app_root, dest, completed)
    if old_jar is None:
        result["diagnostics"].append(cli._diag(
            "BACKUP", "NO_PREVIOUS_JAR",
            "no previous build was found under build/libs, so there is nothing to roll back to.",
            suggested_fix="A failed upgrade will leave the app stopped (ROLLBACK_FAILED)."))

    # ---- helpers that need the backup ----------------------------------------------------------
    def rollback(reason_phase: str) -> dict:
        result["phase"] = "ROLLBACK"
        result["ok"] = False
        try:
            restore(app_root, dest, embedded=is_embedded, data_root=data_root)
        except OSError as exc:
            result["outcome"] = ROLLBACK_FAILED
            result["diagnostics"].append(cli._diag(
                "ROLLBACK", "RESTORE_FAILED", f"restoring the backup failed: {exc}. Backup kept at {dest}.",
                suggested_fix=f"Restore manually from {dest}."))
            return result
        if server_dump is not None:
            result["diagnostics"].append(cli._diag(
                "ROLLBACK", "DB_RESTORE_MANUAL",
                f"the database was NOT restored automatically (the migration may be fine and the failure "
                f"elsewhere). If you need the old data back: bash deploy/restore.sh \"{server_dump}\" --yes",
                suggested_fix=None))
        if old_jar is None:
            result["outcome"] = ROLLBACK_FAILED
            result["diagnostics"].append(cli._diag(
                "ROLLBACK", "NO_PREVIOUS_JAR", f"no previous jar to boot. Backup kept at {dest}."))
            return result
        old = cli.run_app(_run_app_args(args, app_root, int(port), 240, model=str(model_path),
                                        config=infer_args.config, skip_generate_and_build=True))
        if old.get("ok"):
            result["outcome"] = ROLLED_BACK
            result["baseUrl"] = old.get("baseUrl")
        else:
            result["outcome"] = ROLLBACK_FAILED
            result["diagnostics"].append(cli._diag(
                "ROLLBACK", "OLD_VERSION_DID_NOT_BOOT",
                f"the restored previous version did not become healthy. Backup kept at {dest}.",
                suggested_fix=f"See {app_root / 'npdev-run-app-boot.log'} and restore manually from {dest}."))
            if old.get("logExcerpt"):
                result["logExcerpt"] = old["logExcerpt"]
        return result

    def fail_and_rollback(code: str, message: str, fix: str | None, phase: str, extra: dict | None = None) -> dict:
        result["diagnostics"].append(cli._diag(phase, code, message, suggested_fix=fix))
        if extra and extra.get("logExcerpt"):
            result["logExcerpt"] = extra["logExcerpt"]
        return rollback(phase)

    # ---- BUILD (regenerate + build) -----------------------------------------------------------
    result["phase"] = "BUILD"
    built = cli.run_app(_run_app_args(args, app_root, int(port), remaining(),
                                      model=str(model_path), config=infer_args.config, stop_after_build=True))
    if not built.get("ok"):
        for d in built.get("diagnostics") or []:
            result["diagnostics"].append(d)
        return fail_and_rollback("UPGRADE_BUILD_FAILED", "regenerate/build failed; rolling back.",
                                 None, "BUILD", built)
    new_jar = Path(built["jarPath"]) if built.get("jarPath") else cli._find_jar(app_root)

    # ---- IMPACT --------------------------------------------------------------------------------
    result["phase"] = "IMPACT"
    cli.ensure_api_key(app_root)  # StartupValidator needs a key even in REPORT_ONLY
    try:
        code, impact_text = impact_run(java, new_jar, app_root, getattr(args, "profile", "dev") or "dev",
                                       timeout=remaining())
    except (OSError, subprocess.SubprocessError) as exc:
        return fail_and_rollback("IMPACT_CHECK_FAILED", f"the schema-impact check could not run: {exc}",
                                 None, "IMPACT")
    if code == 2:
        result["diagnostics"].append(cli._diag(
            "IMPACT", "NEEDS_ATTENTION",
            "the schema impact check reports changes that need attention (not destructive).",
            suggested_fix="Review the migration before relying on it."))
    elif code == 3:
        if not getattr(args, "allow_destructive", False):
            result["diagnostics"].append(cli._diag(
                "IMPACT", "DESTRUCTIVE_SCHEMA_CHANGE",
                "the schema impact check reports a DESTRUCTIVE change (data would be dropped).",
                suggested_fix="Re-run with --allow-destructive if that is intended."))
            rolled = rollback("IMPACT")
            # Refused, not failed: the old version is back and nothing was applied.
            rolled["outcome"] = REFUSED if rolled["outcome"] == ROLLED_BACK else rolled["outcome"]
            return rolled
        # REG-321: the boot guard accepts a destructive change only with the itemized token baked
        # into the generated manifest, so the confirmed removal needs one more generate+build.
        token = parse_ack_token(impact_text)
        if not token:
            return fail_and_rollback(
                "ACK_TOKEN_MISSING",
                "the impact report named no acknowledgment token, so the destructive change cannot be "
                "acknowledged; rolling back.", None, "IMPACT")
        ack_items = getattr(args, "ack_items", None)
        if ack_items is not None:
            # REG-321 (3): the acknowledgment stays itemized -- a destructive row nobody ticked stops it.
            unticked = unacknowledged_destructive_items(
                impact_text, [i.strip() for i in str(ack_items).split(",") if i.strip()])
            if unticked:
                result["diagnostics"].append(cli._diag(
                    "IMPACT", "UNACKNOWLEDGED_DESTRUCTIVE_ITEM",
                    "the upgrade would also drop data nobody confirmed: " + ", ".join(unticked) + ".",
                    suggested_fix="Nothing was applied. Confirm every removal the plan lists, or change the model."))
                rolled = rollback("IMPACT")
                rolled["outcome"] = REFUSED if rolled["outcome"] == ROLLED_BACK else rolled["outcome"]
                return rolled
        result["diagnostics"].append(cli._diag(
            "IMPACT", "DESTRUCTIVE_ALLOWED", "destructive schema change allowed by --allow-destructive."))
        acked = cli.run_app(_run_app_args(args, app_root, int(port), remaining(), model=str(model_path),
                                          config=infer_args.config, stop_after_build=True,
                                          destructive_ack=token))
        if not acked.get("ok"):
            for d in acked.get("diagnostics") or []:
                result["diagnostics"].append(d)
            return fail_and_rollback("UPGRADE_BUILD_FAILED",
                                     "rebuilding with the acknowledgment token failed; rolling back.",
                                     None, "IMPACT", acked)
    elif code != 0:
        return fail_and_rollback("IMPACT_CHECK_FAILED",
                                 f"the schema-impact check exited with {code}; rolling back.",
                                 None, "IMPACT")

    # ---- BOOT + READY --------------------------------------------------------------------------
    result["phase"] = "BOOT"
    booted = cli.run_app(_run_app_args(args, app_root, int(port), remaining(), model=str(model_path),
                                       config=infer_args.config, skip_generate_and_build=True))
    if not booted.get("ok"):
        for d in booted.get("diagnostics") or []:
            result["diagnostics"].append(d)
        return fail_and_rollback("UPGRADE_BOOT_FAILED", "the new version did not become healthy; rolling back.",
                                 None, "BOOT", booted)
    result.update(phase="READY", ok=True, outcome=UPGRADED, baseUrl=booted.get("baseUrl"))
    for key in ("openUrl", "apiKeyFile"):
        if booted.get(key):
            result[key] = booted[key]
    return result
