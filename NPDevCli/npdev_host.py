"""npdev host -- plan model (H3 of NPDEV_HOST_IMPLEMENTATION_PLAN.md).

Pure functions: no argparse, no printing, so every piece of this is testable with no subprocess.
`npdev_cli.py` is the only caller that prints or parses arguments (`host` subcommands, H4+).

The three-file split this module implements (see the plan's section 1 for the full rationale):

  host.definition.json   AUTHORED by the user (`npdev host plan`). Lives beside db.definition.json
                          in the app DEFINITION directory -- NOT inside the generated app, because
                          regeneration deletes and re-emits `_ops/` wholesale. Analogue of
                          db.definition.json.
  _ops/host-plan.json    GENERATED, every run, by HostPlanEmitter (Java, H13). The authored
                          definition merged with resolved facts from the compiled model and
                          `_ops/resolved-db-plan.json`. Never hand-edited. `resolve_plan` below is
                          the Python-side twin of that merge, used for a plan preview before/without
                          a build. Analogue of `_ops/resolved-db-plan.json`.
  data/host-state.json   Live state (tunnel URL/PID) written by `npdev host share`/`down`. `data/`
                          is one of the three directories regeneration spares, which is exactly why
                          this lives there and not in `_ops/`.

Every write goes through `Path.write_bytes`, never the encoding-translating text-write helper on
`pathlib.Path` -- that one emits CRLF on Windows and has silently corrupted generated artifacts in
this repo before (LANDMINES #3).
"""

from __future__ import annotations

import json
import os
import shutil
import socket
import subprocess
from datetime import date
from pathlib import Path
from typing import Any

from npdev_jsonschema import describe as _describe_schema_errors
from npdev_jsonschema import validate as _validate_schema
from npdev_static_pages import _detect_definition_dir

HOST_DEFINITION_FILENAME = "host.definition.json"
HOST_PLAN_FILENAME = "host-plan.json"
HOST_STATE_FILENAME = "host-state.json"

# Baked-in-at-generation-time engine -> the Spring profile / npdev.runtime.mode pair it needs
# (LANDMINES #5, #6). No environment variable changes which engine an app was generated with.
_ENGINE_RUNTIME_PROFILES: dict[str, dict[str, str]] = {
    "Postgres": {"profile": "postgres", "mode": "postgres"},
    "MySQL": {"profile": "mysql", "mode": "mysql"},
    "SqlServer": {"profile": "sqlserver", "mode": "sqlserver"},
}


def _repo_root() -> Path:
    """By CONTENTS, never by directory name (REG-144) -- matches
    helpers/check_task.py's own predicate rather than inventing another."""
    for candidate in Path(__file__).resolve().parents:
        if all((candidate / marker).is_dir() for marker in ("NPDevContract", "NPDevGenerator", "NPDevKernel")):
            return candidate
    raise RuntimeError("could not identify the NPDev repo root by contents from " + __file__)


def _schema_path(name: str) -> Path:
    return _repo_root() / "schemas" / "ai" / name


def _hosting_targets_path() -> Path:
    return _repo_root() / "scripts" / "policy" / "hosting-targets.json"


def _read_json_bytes(path: Path) -> dict | None:
    if not path.is_file():
        return None
    return json.loads(path.read_bytes().decode("utf-8"))


def _write_json_bytes(path: Path, data: dict) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    text = json.dumps(data, indent=2, sort_keys=True) + "\n"
    path.write_bytes(text.encode("utf-8"))
    return path


def _validate_or_raise(schema_name: str, instance: dict, what: str) -> None:
    schema = _read_json_bytes(_schema_path(schema_name))
    if schema is None:
        raise FileNotFoundError(f"schema not found: {_schema_path(schema_name)}")
    errors = _validate_schema(schema, instance)
    if errors:
        raise ValueError(f"{what} does not satisfy {schema_name}: {_describe_schema_errors(errors)}")


def definition_path(app_dir: Path) -> Path:
    """The app DEFINITION directory -- where host.definition.json lives, beside
    db.definition.json. Reuses the platform's own detection rather than inventing a second
    heuristic (H3 warning).

    `--app` may be the GENERATED app (`<build>\\App`) instead of the AppGen app folder. The generator reads
    host.definition.json from the definition it was built from, so a file written into `App` was never seen
    (hosting proof 2026-12-14: it had to be copied by hand). The build report beside `App` names the folder
    the app was built from; follow it, so plan, deploy, export and the guides all use the generator's file."""
    app_dir = Path(app_dir)
    detected = _detect_definition_dir(app_dir)
    if detected != app_dir:
        return detected
    return _built_from_definition_dir(app_dir) or detected


def _built_from_definition_dir(app_dir: Path) -> Path | None:
    """The definition directory a generated app was built from, read from `build-app-report.json` next to the
    `App` folder (written by Build-NpdevApp.ps1). None when `app_dir` is not that build's `App` folder, the
    report does not name an existing folder, or there is no report (an app made by `npdev init`/`npdev dev`)."""
    try:
        report = _read_json_bytes(app_dir.parent / "build-app-report.json")
    except (ValueError, OSError):  # a report that cannot be read is no reason to stop a host command
        return None
    if not isinstance(report, dict):
        return None
    generated, source = report.get("generatedAppRoot"), report.get("appFolder")
    if not generated or not source:
        return None
    if os.path.normcase(os.path.abspath(generated)) != os.path.normcase(os.path.abspath(app_dir)):
        return None
    source_dir = Path(source)
    return _detect_definition_dir(source_dir) if source_dir.is_dir() else None


def read_definition(app_dir: Path) -> dict | None:
    return _read_json_bytes(definition_path(app_dir) / HOST_DEFINITION_FILENAME)


def write_definition(app_dir: Path, definition: dict) -> Path:
    _validate_or_raise("host-definition.schema.json", definition, "host.definition.json")
    return _write_json_bytes(definition_path(app_dir) / HOST_DEFINITION_FILENAME, definition)


def read_plan(app_dir: Path) -> dict | None:
    """`_ops/host-plan.json` -- written by HostPlanEmitter (Java, H13) on every generation.
    Never hand-edited; read it, never merge into it."""
    return _read_json_bytes(Path(app_dir) / "_ops" / HOST_PLAN_FILENAME)


def read_state(app_dir: Path) -> dict:
    """`data/host-state.json` -- live tunnel state. `{}` when absent (nothing is up)."""
    return _read_json_bytes(Path(app_dir) / "data" / HOST_STATE_FILENAME) or {}


def write_state(app_dir: Path, state: dict) -> Path:
    return _write_json_bytes(Path(app_dir) / "data" / HOST_STATE_FILENAME, state)


def load_targets() -> dict:
    return _read_json_bytes(_hosting_targets_path()) or {"targets": []}


def _target_by_id(target_id: str | None) -> dict | None:
    if not target_id:
        return None
    for target in load_targets().get("targets", []):
        if target.get("id") == target_id:
            return target
    return None


# Hosting analysis 2026-12-13, plan step 4: every fact in hosting-targets.json about a provider is a
# claim about the world, and the world moves (Fly launched a free plan on 2026-11-23; Koyeb's sleep is
# 1 hour, not the 15 minutes this file said). Each target carries `verification`: when someone last read
# the provider's own pages, which pages, and which of the target's fields that covered. This is the
# reader: it never decides anything, it says how far to trust what the CLI is about to show.
FACTS_STALE_AFTER_DAYS = 60


def facts_status(target: dict, today: date | None = None) -> dict:
    """How much to trust the provider facts of `target`, as data the CLI prints and the Manager shows:
    `factsCheckedAt` (ISO date or None), `factsAgeDays`, `factsStale` (never checked, or older than
    FACTS_STALE_AFTER_DAYS), `unverifiedFacts` (field names nobody confirmed against the world) and
    `factsNote`, one sentence for a person."""
    verification = target.get("verification") or {}
    checked_at = verification.get("checkedAt") or None
    unverified = [str(name) for name in verification.get("unverified") or []]
    today = today or date.today()

    age_days: int | None = None
    if checked_at:
        try:
            age_days = (today - date.fromisoformat(str(checked_at))).days
        except ValueError:
            checked_at = None  # a date we cannot read is as good as no date

    if not checked_at:
        note = "Nobody has checked these facts against the provider's own pages."
        stale = True
    elif age_days is not None and age_days > FACTS_STALE_AFTER_DAYS:
        note = (f"Checked on {checked_at}, {age_days} days ago (more than {FACTS_STALE_AFTER_DAYS}): "
                "read the provider's pages again before you rely on it.")
        stale = True
    else:
        note = f"Checked on {checked_at} against the provider's own pages."
        stale = False
    if unverified:
        note += f" Not confirmed: {', '.join(unverified)}."
    if verification.get("note"):
        note += f" {verification['note']}"
    return {"factsCheckedAt": checked_at, "factsAgeDays": age_days, "factsStale": stale,
            "unverifiedFacts": unverified, "factsNote": note}


def demo_status(target: dict) -> dict:
    """Owner decision D20 (2026-12-13): a target that goes to sleep is a DEMONSTRATION, not production --
    the first visit after a sleep waits for the whole boot, and at 0.1 CPU that boot was measured at
    about four minutes. Returns `demo` (the target sleeps), `demoSleepsAfterMin`, `wakeSecondsMeasured`
    (what `wakeMeasurement` in hosting-targets.json recorded, or None when nobody measured) and
    `demoNote`, one sentence for a person. This is the ONE place that decides which targets are labelled
    demonstration (the rule is "it sleeps", read from `sleepsAfterMin`); the CLI prints the note and the
    Manager words the structured fields, neither recomputes it."""
    sleeps = target.get("sleepsAfterMin")
    if not sleeps:
        return {"demo": False, "demoSleepsAfterMin": None, "wakeSecondsMeasured": None,
                "wakeProviderSecondsMin": None, "wakeProviderSecondsMax": None, "wakeProviderRuns": None,
                "wakeProviderMeasuredAt": None, "demoNote": None}
    wake = (target.get("wakeMeasurement") or {}).get("seconds")
    provider = target.get("providerWakeMeasurement") or {}
    low, high = provider.get("minSeconds"), provider.get("maxSeconds")
    measured = bool(low and high)
    return {"demo": True, "demoSleepsAfterMin": sleeps, "wakeSecondsMeasured": wake or None,
            "wakeProviderSecondsMin": low if measured else None,
            "wakeProviderSecondsMax": high if measured else None,
            "wakeProviderRuns": (provider.get("runs") or 1) if measured else None,
            "wakeProviderMeasuredAt": provider.get("measuredAt") if measured else None,
            "demoNote": " ".join(demo_lines(target))}


def wake_minutes(seconds: int) -> int:
    """Whole minutes for a wake-up time, half a minute rounds UP and never below one. Integer arithmetic on
    purpose: Python's round() is banker's rounding and Java's Math.round is not, so 150 s would be 2 min in
    one twin and 3 in the other. HostDeploymentEmitter.wakeMinutes and hosting.js (Math.round) agree."""
    return max(1, (int(seconds) + 30) // 60)


def demo_lines(target: dict) -> list[str]:
    """The sentences that say a target is a demonstration (D20), empty for a target that never sleeps. The
    CLI's `demoNote` joins them; the `render.yaml` and `koyeb.yaml` headers print them one per comment line.
    HostDeploymentEmitter.demoLines is the Java twin and writes the SAME words, so a manifest says the same
    whichever side wrote it (twin-pair rule `host-demo-wake-measurement`)."""
    sleeps = target.get("sleepsAfterMin")
    if not sleeps:
        return []
    lines = [f"Demonstration, not production: this host puts the app to sleep after {sleeps} minutes without traffic."]
    measurement = target.get("wakeMeasurement") or {}
    seconds = measurement.get("seconds")
    provider = target.get("providerWakeMeasurement") or {}
    low, high = provider.get("minSeconds"), provider.get("maxSeconds")
    if seconds and low and high:
        # Measured on the provider itself (2026-12-16 owner decision: show both numbers). The provider's range
        # leads because it is what a person will meet; the slower local test stays as the cautious bound.
        spread = f"{low} seconds" if low == high else f"{low} to {high} seconds"
        lines.append(f"The first visit after that waited {spread} for the app to start, measured "
                     f"{_times(provider.get('runs'))} on {provider.get('measuredAt')} {provider.get('conditions')}.")
        lines.append(f"A slower test measured about {wake_minutes(seconds)} minutes ({seconds} seconds), "
                     f"{_times(measurement.get('runs'))} on {measurement.get('measuredAt')} "
                     f"{measurement.get('conditions')}.")
    elif seconds:
        lines.append(f"The first visit after that waits about {wake_minutes(seconds)} minutes ({seconds} seconds) "
                     "for the app to start.")
        lines.append(f"Measured {_times(measurement.get('runs'))} on {measurement.get('measuredAt')} "
                     f"{measurement.get('conditions')}.")
    else:
        lines.append("Nobody has measured how long the first visit after that waits for the app to start.")
    return lines


def _times(runs) -> str:
    """\"once\" or \"N times\" (HostDeploymentEmitter.times is the Java twin)."""
    runs = runs or 1
    return "once" if runs == 1 else f"{runs} times"


def _demo_header(target: dict) -> list[str]:
    """`demo_lines` as YAML comment lines, for the top of a generated manifest."""
    return [f"# {line}" for line in demo_lines(target)]


def app_auth_mode(app_dir: Path) -> str:
    """The sign-in mode the generated app was configured with: ``jwt``, ``apikey`` or ``none`` (no sign-in).

    Read from ``application-npdev-auth.properties``, which the generator writes when the app's
    ``auth.mode`` is set. No file means the app was never generated or kept the default: ``apikey``.
    Twin: AppAuthMode.of (Java). An ``authMode`` left in an older ``host.definition.json`` is ignored.
    """
    text = _read_text(Path(app_dir) / "npdev-generated" / "src" / "main" / "resources"
                      / "application-npdev-auth.properties")
    settings = {name.strip(): value.strip().lower() for name, _, value in
                (line.partition("=") for line in text.splitlines())}
    if settings.get("npdev.auth.enabled") == "false":
        return "none"
    return "jwt" if settings.get("npdev.auth.mode") == "jwt" else "apikey"


def resolve_plan(app_dir: Path, definition: dict) -> dict:
    """Merges the authored `host.definition.json` with resolved facts from
    `_ops/resolved-db-plan.json` into the full host plan -- the Python-side twin of what
    HostPlanEmitter (Java, H13) writes to `_ops/host-plan.json` on every generation. Raises
    `FileNotFoundError` when the app has not been generated yet: never guess the engine or port
    (H4 warning).
    """
    app_dir = Path(app_dir)
    db_plan = _read_json_bytes(app_dir / "_ops" / "resolved-db-plan.json")
    if db_plan is None:
        raise FileNotFoundError(
            f"no _ops/resolved-db-plan.json under {app_dir} -- this app has not been generated "
            "yet. Generate it first, then run `npdev host plan` again."
        )

    rung = int(definition.get("rung", 0))
    target_id = definition.get("target")
    target = _target_by_id(target_id)
    engine = db_plan.get("engine")
    physical = bool(db_plan.get("physicalDatabase", False))

    reachable_by = dict(definition.get("reachableBy") or {"kind": "nobody"})
    reachable_kind = reachable_by.get("kind", "nobody")

    data_kind = target.get("databaseKind") if target is not None else "this-machine"
    if data_kind == "ephemeral":
        survives_restart, survives_machine_dying = False, False
    elif data_kind == "managed":
        survives_restart, survives_machine_dying = True, True
    else:
        survives_restart, survives_machine_dying = physical, False

    plan: dict[str, Any] = {
        "schemaVersion": "npdev-host-plan.v1",
        "appId": db_plan.get("appId") or app_dir.name,
        "rung": rung,
        "target": target_id,
        "runsOn": {
            "kind": "container" if (target is not None and target.get("needsBinary") == "docker")
                    else ("platform" if target is not None else "this-machine"),
            "port": int(db_plan.get("serverPort", 8080)),
            "portFromEnv": (target.get("injectsPortVar") if target is not None and target.get("injectsPortVar")
                             else "SERVER_PORT"),
            "memoryMb": target.get("appMemoryMb") if target is not None else None,
        },
        "dataLivesOn": {
            "kind": data_kind,
            "engine": engine,
            "databaseName": db_plan.get("resolvedDatabaseName"),
            "survivesRestart": survives_restart,
            "survivesThisMachineDying": survives_machine_dying,
        },
        "reachableBy": {
            "kind": reachable_kind,
            "provider": reachable_by.get("provider"),
            "through": reachable_by.get("through", "shared-ingress"),
            "domain": reachable_by.get("domain"),
            "terminatesTlsElsewhere": reachable_kind != "nobody",
        },
        "authMode": app_auth_mode(app_dir),
        "acknowledged": list(definition.get("acknowledged", [])),
    }

    # Never db_plan's `defaultSpringProfiles`: that is the `dev` profile of a start on this machine.
    plan["requiredEnv"] = required_env(plan)
    _validate_or_raise("host-plan.schema.json", plan, "resolved host plan")
    return plan


MFA_SECRET_KEY_ENV = "NPDEV_AUTH_MFA_SECRET_KEY"
# The text is the Java twin's too (HostPlanEmitter.MFA_SECRET_KEY_WHY): the same words in host-plan.json,
# `host explain`, the manifests' .env example and docs/HOSTING.md. It says "ONCE" and "never change it on a
# later deploy" on purpose: a new key cannot read what the old one encrypted.
MFA_SECRET_KEY_WHY = (
    "Recommended, not required: without it the app boots, but authenticator-app (two-step sign-in) secrets are "
    "stored unencrypted and the log warns. Make it ONCE, with `openssl rand -base64 32` (Base64 of exactly 32 "
    "random bytes; any other length stops the app from starting), and keep it with your database backups. Never "
    "change it on a later deploy: a new value cannot read the secrets stored under the old one, so those users "
    "would have to enrol again. `npdev host deploy --ssh` and `--api` make and keep it for you."
)


#: Twin: HostPlanEmitter.TRUSTED_HOPS_WHY (the same words).
TRUSTED_HOPS_WHY = (
    "This host puts one proxy of its own in front of the app. The app reads the visitor's address from it, so "
    "the sign-in attempt limits count each visitor apart. Without it every visitor shares one limit."
)


#: What a jwt app starts with when the operator sets nothing. Twins: AppAuthMode.JWT_* and
#: HostPlanEmitter.JWT_*_WHY (Java) -- same keys, same order, same values, same words.
JWT_ENV = (
    ("NPDEV_AUTH_JWT_ISSUER", "npdev-app",
     "Written into every sign-in token and checked on every request. Any name works; changing it signs "
     "everyone out."),
    ("NPDEV_AUTH_JWT_AUDIENCE", "npdev-runtime",
     "Checked together with the issuer on every sign-in token. Any name works; changing it signs everyone out."),
    ("NPDEV_AUTH_JWT_PUBLICKEYPATH", "/app/data/jwt/jwt-public.pem",
     "Where the app keeps the public half of its token signing key. With no file at this path nor at the private "
     "one, the app makes the pair on its first start."),
    ("NPDEV_AUTH_JWT_PRIVATEKEYPATH", "/app/data/jwt/jwt-private-pkcs8.pem",
     "Where the app keeps the private half of its token signing key. It lasts as long as this path is on a disk "
     "that survives restarts; on a host without one, every restart makes a new pair and signs everyone out."),
)


def required_env(plan: dict) -> dict[str, dict]:
    """The complete environment contract for `plan`: which variables this deployment shape needs,
    and for each, whether NPDev already resolved it (`source: npdev`, a concrete `value`) or an
    operator must supply it (`source: you`, `value: null`) -- never a secret's actual value, only
    the fact that one is required and why (H14 depends on this list being exhaustive, not a
    hardcoded per-command copy).
    """
    env: dict[str, dict] = {}
    data_lives_on = plan.get("dataLivesOn") or {}
    reachable_by = plan.get("reachableBy") or {}
    engine = data_lives_on.get("engine")
    data_kind = data_lives_on.get("kind", "this-machine")
    reachable_kind = reachable_by.get("kind", "nobody")
    target = _target_by_id(plan.get("target"))

    # An app without sign-in has no key and no accounts: nothing here to ask for (`auth-fail-closed` says it).
    if reachable_kind != "nobody" and plan.get("authMode") != "none":
        if plan.get("authMode") == "jwt":
            # People sign in with accounts: no API key, and the values that let the app boot and sign tokens.
            for name, value, why in JWT_ENV:
                env[name] = {"value": value, "source": "npdev", "why": why}
        else:
            env["NPDEV_AUTH_APIKEYS"] = {
                "value": None,
                "source": "you",
                "why": "An app with no key refuses to boot (fail-closed by design) -- anyone with the "
                       "link reaches your data without one. Mint with `npdev host keys --new`.",
            }
        # SEC-10: optional but recommended (docs/CONFIGURATION.md) -- the app boots without it, so it is a
        # `you` secret whose `why` says "recommended" and, above all, "make it ONCE". Same words as
        # HostPlanEmitter.requiredEnv; `npdev host deploy --ssh|--api` already make and keep it (npdev_vps).
        env[MFA_SECRET_KEY_ENV] = {
            "value": None,
            "source": "you",
            "why": MFA_SECRET_KEY_WHY,
        }

    profile = _ENGINE_RUNTIME_PROFILES.get(engine)
    if profile is not None:
        env["SPRING_PROFILES_ACTIVE"] = {
            "value": f"prod,{profile['profile']}",
            "source": "npdev",
            "why": "Selects which properties file loads. Must agree with NPDEV_RUNTIME_MODE or "
                   "StartupValidator refuses to boot, naming the missing side.",
        }
        env["NPDEV_RUNTIME_MODE"] = {
            "value": profile["mode"],
            "source": "npdev",
            "why": "Selects which adapter beans wire. Baked to the engine this app was generated "
                   "with -- no environment variable changes the engine itself.",
        }
        env["NPDEV_STORAGE_MODE"] = {
            "value": "jdbc",
            "source": "npdev",
            "why": "Required alongside NPDEV_RUNTIME_MODE for any real (non-InMemory) engine.",
        }

    if data_kind == "managed":
        for var in ("SPRING_DATASOURCE_URL", "SPRING_DATASOURCE_USERNAME", "SPRING_DATASOURCE_PASSWORD"):
            env[var] = {
                "value": None,
                "source": "you",
                "why": "The managed database's own connection details -- this app's local "
                       "resolved-db-plan.json only describes its LOCAL database, not the one "
                       "your hosting target provisions.",
            }

    if target is not None and not target.get("persistentDisk", True):
        env["NPDEV_SUPERUSER_BOOTSTRAPKEYHASH"] = {
            "value": None,
            "source": "you",
            "why": "No persistent disk on this target -- SUPER_USER_KEY.txt does not survive a "
                   "restart. Without this you are locked out of ControlPanel after the first one. "
                   "Mint the hash with `npdev admin hash-key`.",
        }

    # Hosting analysis 2026-12-13: a free host gives 0.1 CPU and the JVM's start-up is CPU-bound there.
    # The host plan carries this target's own JAVA_TOOL_OPTIONS (Dockerfile's options + C1 only) so the
    # platform's environment, not an edit of the image, decides it. Twin: HostPlanEmitter.requiredEnv.
    if target is not None and target.get("jvmOptions"):
        env["JAVA_TOOL_OPTIONS"] = {
            "value": target["jvmOptions"],
            "source": "npdev",
            "why": "A free host gives this app 0.1 CPU and starting the JVM is CPU-bound there. The "
                   "Dockerfile's own JVM options plus -XX:TieredStopAtLevel=1 cut start-up CPU by "
                   "about 45% in NPDev's measurement (native, 9 boots); in a container limited to "
                   "0.1 CPU and 512 MB the app answered after about 4 minutes. Peak throughput once "
                   "warm is lower; that was not measured.",
        }

    # The app trusts no proxy unless told. A platform host puts its own in front. Twin: HostPlanEmitter.requiredEnv.
    if target is not None and not target.get("needsBinary"):
        env["NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS"] = {"value": "1", "source": "npdev", "why": TRUSTED_HOPS_WHY}

    return env


# ---------------------------------------------------------------------------------------------
# H5: the check engine (Appendix A: 12 checks, then secrets-not-in-git). Design rule, not negotiable: no finding without a
# consequence -- every non-`ok` finding's `detail` states what happens to a real user, in plain
# language, BEFORE it names a property.
# ---------------------------------------------------------------------------------------------

Finding = dict  # {"id", "status" (ok|warn|fix), "title", "detail", "fix", "fixable"}

_PROD_PROPERTIES_REL = Path("src", "main", "resources", "application-prod.properties")
_MAIN_PROPERTIES_REL = Path("src", "main", "resources", "application.properties")
_KNOWN_DEFAULT_KEY_FRAGMENTS = ("dev-key", "change-me")


def _finding(check_id: str, status: str, title: str, detail: str, *,
             fix: str | None = None, fixable: bool = False) -> Finding:
    return {"id": check_id, "status": status, "title": title, "detail": detail, "fix": fix, "fixable": fixable}


def _final_app_root(app_dir: Path, probe: dict) -> Path:
    final_app_root = probe.get("finalAppRoot")
    return Path(final_app_root) if final_app_root else Path(app_dir)


def _read_text(path: Path) -> str:
    try:
        return path.read_bytes().decode("utf-8", errors="replace")
    except OSError:
        return ""


def _check_app_running(probe: dict) -> Finding:
    if probe.get("health") == "running":
        return _finding("app-running", "ok", "App is running",
                         "The app is up and answering health checks.")
    if probe.get("health") in ("port-conflict", "starting", "error"):
        return _finding("app-running", "fix", "App is running", probe.get("healthDetail") or "The app is not healthy.")
    port = probe.get("port")
    where = f":{port}" if port else "its configured port"
    import npdev_monitor  # local import: npdev_monitor is large and nothing else in this module needs it

    return _finding(
        "app-running", "fix", "App is running",
        f"Nothing is listening on {where}. Start it with `{npdev_monitor.ops_script_hint('Start-App.ps1')}`.",
    )


NO_SIGN_IN_ACKNOWLEDGED = "app-has-no-sign-in"


def accepts_no_sign_in(app_dir: Path) -> bool:
    """Whether the owner wrote, in host.definition.json, that this app may be open to anyone who reaches it."""
    return NO_SIGN_IN_ACKNOWLEDGED in set((read_definition(app_dir) or {}).get("acknowledged") or [])


def _check_auth_fail_closed(app_dir: Path, final_app_root: Path) -> Finding:
    mode = app_auth_mode(final_app_root)
    if mode == "none":
        accepted = accepts_no_sign_in(app_dir)
        return _finding(
            "auth-fail-closed", "warn" if accepted else "fix", "Auth is fail-closed",
            "This app has no sign-in: anyone who reaches it can read and change all of its data."
            + (" Accepted in host.definition.json." if accepted else ""),
            fix=None if accepted else
            "Set `auth.mode` to jwt or apiKey in the app's config.json and generate it again; or, for an app that is "
            f"meant to be open, add \"{NO_SIGN_IN_ACKNOWLEDGED}\" to `acknowledged` in host.definition.json",
        )
    if mode == "jwt":
        return _finding("auth-fail-closed", "ok", "Auth is fail-closed", "People sign in with accounts.")
    text = _read_text(final_app_root / "secrets" / "api-key.env")
    keys: list[str] = []
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        _, _, value = line.partition("=")
        keys.extend(k for k in value.split(";") if k)
    live_keys = [k for k in keys if not any(default in k for default in _KNOWN_DEFAULT_KEY_FRAGMENTS)]
    if live_keys:
        return _finding("auth-fail-closed", "ok", "Auth is fail-closed",
                         f"{len(live_keys)} API key(s) configured, none a known default.")
    return _finding(
        "auth-fail-closed", "fix", "Auth is fail-closed",
        "Anyone with the link reaches your data without a credential.",
        fix="Mint a key with `npdev host keys --new`", fixable=True,
    )


def _check_db_reachable(plan: dict, probe: dict) -> Finding:
    engine = (plan.get("dataLivesOn") or {}).get("engine")
    if not probe.get("physicalDatabase") or engine in (None, "InMemory"):
        return _finding("db-reachable", "ok", "Database reachable",
                         "No physical database is used (InMemory storage).")
    connection = probe.get("connection") or {}
    host, port = connection.get("host"), connection.get("port")
    if not host or not port:
        return _finding("db-reachable", "ok", "Database reachable",
                         "No physical database is used (InMemory storage).")
    try:
        with socket.create_connection((host, int(port)), timeout=1.5):
            pass
        return _finding("db-reachable", "ok", "Database reachable", f"Connected to {host}:{port}.")
    except OSError as exc:
        return _finding(
            "db-reachable", "fix", "Database reachable",
            f"The app will boot and then fail every request. Could not reach {host}:{port} ({exc}).",
        )


def _check_schema_current(probe: dict) -> Finding:
    if not probe.get("physicalDatabase"):
        return _finding("schema-current", "ok", "Schema is current",
                         "No physical schema to drift (InMemory storage).")
    if probe.get("health") == "running":
        return _finding("schema-current", "ok", "Schema is current",
                         "The app booted successfully against this schema, already running its "
                         "configured schema-lifecycle guard.")
    return _finding(
        "schema-current", "warn", "Schema is current",
        "The app has not booted since its last change -- schema drift cannot be confirmed until "
        "it does. Requests could hit columns that do not exist yet.",
    )


def _check_forwarded_headers(final_app_root: Path, plan: dict) -> Finding:
    if (plan.get("reachableBy") or {}).get("kind", "nobody") == "nobody":
        return _finding("forwarded-headers", "ok", "Forwarded headers handled",
                         "Not reachable by anyone else yet -- nothing terminates TLS in front of this app.")
    text = _read_text(final_app_root / _PROD_PROPERTIES_REL)
    if "server.forward-headers-strategy=framework" in text:
        return _finding("forwarded-headers", "ok", "Forwarded headers handled",
                         "server.forward-headers-strategy=framework is set in the prod profile.")
    return _finding(
        "forwarded-headers", "fix", "Forwarded headers handled",
        "Behind a tunnel this app thinks it lives at http://localhost:8080 and will send your "
        "users there. Sign-in redirects break for everyone but you.",
        fix="Add server.forward-headers-strategy=framework to application-prod.properties", fixable=True,
    )


def _check_health_details(final_app_root: Path, plan: dict) -> Finding:
    if (plan.get("reachableBy") or {}).get("kind", "nobody") == "nobody":
        return _finding("health-details", "ok", "Health endpoint is detailed",
                         "Not reachable by anyone else yet -- no one can see the detail.")
    text = _read_text(final_app_root / _PROD_PROPERTIES_REL)
    if "management.endpoint.health.show-details=when-authorized" in text:
        return _finding("health-details", "ok", "Health endpoint is detailed",
                         'show-details=when-authorized -- an anonymous caller sees only {"status":"UP"}.')
    return _finding(
        "health-details", "fix", "Health endpoint is detailed",
        "/actuator/health returns your JDBC URL and disk figures to anyone holding the link, with no key.",
        fix="Set management.endpoint.health.show-details=when-authorized in application-prod.properties",
        fixable=True,
    )


def _check_port_binding(final_app_root: Path) -> Finding:
    text = _read_text(final_app_root / _MAIN_PROPERTIES_REL)
    if "${PORT:" in text:
        return _finding("port-binding", "ok", "Port binding",
                         "server.port honours $PORT, so a PaaS-injected port is routable.")
    return _finding(
        "port-binding", "fix", "Port binding",
        "The host cannot route to you. Users get 502 and there is no log line.",
        fix="Set server.port=${PORT:${SERVER_PORT:8080}} in application.properties", fixable=True,
    )


def _check_memory_posture(final_app_root: Path, plan: dict) -> Finding:
    target = _target_by_id(plan.get("target"))
    memory_mb = target.get("appMemoryMb") if target else None
    if not memory_mb or memory_mb > 512:
        return _finding("memory-posture", "ok", "Memory posture set", "No tight memory ceiling on this target.")
    text = _read_text(final_app_root / "Dockerfile")
    if "JAVA_TOOL_OPTIONS" in text:
        return _finding("memory-posture", "ok", "Memory posture set",
                         "JAVA_TOOL_OPTIONS caps heap for this target's memory ceiling.")
    return _finding(
        "memory-posture", "fix", "Memory posture set",
        "The JVM will be killed under load with no stack trace.",
        fix="Regenerate this app -- the emitted Dockerfile now sets JAVA_TOOL_OPTIONS (P3)", fixable=True,
    )


def _check_data_durability(plan: dict, definition: dict) -> Finding:
    if (plan.get("dataLivesOn") or {}).get("survivesRestart", True):
        return _finding("data-durability", "ok", "Data survives a restart",
                         "This deployment's data survives an app restart.")
    if "data-disappears-on-restart" in set(definition.get("acknowledged") or []):
        return _finding("data-durability", "ok", "Data survives a restart",
                         "Acknowledged: this deployment's data does not survive a restart.")
    return _finding(
        "data-durability", "warn", "Data survives a restart",
        "This app's data disappears when it restarts.",
    )


def _check_key_retrievable(plan: dict) -> Finding:
    target = _target_by_id(plan.get("target"))
    persistent = target.get("persistentDisk", True) if target is not None else True
    if persistent:
        return _finding("key-retrievable", "ok", "Super-user key retrievable",
                         "This target has a persistent disk -- SUPER_USER_KEY.txt survives a restart.")
    if os.environ.get("NPDEV_SUPERUSER_BOOTSTRAPKEYHASH") or os.environ.get("NPDEV_SUPERUSER_BOOTSTRAPKEYRAW"):
        return _finding("key-retrievable", "ok", "Super-user key retrievable",
                         "A bootstrap key property is set -- the super-user key does not depend on a "
                         "file surviving.")
    return _finding(
        "key-retrievable", "fix", "Super-user key retrievable",
        "The credential exists in the database and the file does not. Nobody can sign in, ever.",
        fix="Mint one with `npdev admin hash-key` and set NPDEV_SUPERUSER_BOOTSTRAPKEYHASH", fixable=True,
    )


def _check_engine_matches_target(plan: dict) -> Finding:
    target = _target_by_id(plan.get("target"))
    if target is None:
        return _finding("engine-matches-target", "ok", "Engine matches target", "No external target selected.")
    requires = target.get("requiresEngine")
    engine = (plan.get("dataLivesOn") or {}).get("engine")
    if not requires or requires == engine:
        return _finding("engine-matches-target", "ok", "Engine matches target",
                         f"This app's engine ({engine}) matches {target['id']}'s requirement.")
    return _finding(
        "engine-matches-target", "fix", "Engine matches target",
        "The engine is chosen when the app is generated, not by an environment variable at boot.",
        fix=f"Set database.engine to {requires!r} in db.definition.json and regenerate",
    )


def _check_tunnel_binary(plan: dict) -> Finding:
    reachable_by = plan.get("reachableBy") or {}
    if reachable_by.get("kind") != "tunnel":
        return _finding("tunnel-binary", "ok", "Tunnel provider present", "This plan does not use a tunnel.")
    provider = reachable_by.get("provider") or "cloudflared"
    if shutil.which(provider):
        return _finding("tunnel-binary", "ok", "Tunnel provider present", f"{provider} is on PATH.")
    return _finding(
        "tunnel-binary", "fix", "Tunnel provider present",
        f"Install {provider}, or pass --provider ngrok.",
    )


# H-3 (analysis 2026-12-13): a generated app carries secrets/ (api-key.env, ...), .env files and
# SUPER_USER_KEY.txt, and the repository-based targets (Render, Koyeb) make the person turn that very
# folder into a Git repository. These are the lines its .gitignore must carry. The SAME lines are in
# NPDevRuntimeHost/.gitignore, the file every generated app is copied from -- twin-pair rule
# `app-gitignore-keeps-secrets-out`, plus a test that compares the two line by line. The negations
# come last on purpose: git applies the LAST matching pattern, and the *.example files are templates.
_GITIGNORE_SECRET_LINES = (
    "/secrets/",
    "/data/",
    "/logs/",
    "/.env",
    "/.env.*",
    "!/.env.example",
    "!/.env.*.example",
    "SUPER_USER_KEY.txt",
)
_GITIGNORE_HEADER = "# Secrets and per-app state never go to Git (npdev host check --fix keeps these lines)"
# What `git add -A` must never take, as pathspecs relative to the app root. Templates (*.example) are fine.
_SECRET_PATHSPECS = ("secrets", ".env", ".env.*", "SUPER_USER_KEY.txt", "_ops/SUPER_USER_KEY.txt")
_REPO_BASED_RUNG = 3  # rung 3 = the free-tier hosts that build from a Git repository (render-*, koyeb-*)


def _git_paths(root: Path, *args: str) -> list[str] | None:
    """NUL-separated `git` output as a list of paths; None when Git is missing or `root` is not in a
    work tree (so a missing Git can never make a finding fail -- it just cannot be asked)."""
    try:
        done = subprocess.run(["git", "-C", str(root), *args], capture_output=True, timeout=15, check=False)
    except (OSError, subprocess.SubprocessError):
        return None
    if done.returncode != 0:
        return None
    return [p for p in done.stdout.decode("utf-8", errors="replace").split("\0") if p]


def _norm_ignore_line(line: str) -> str:
    """`secrets/`, `/secrets` and `/secrets/` ignore the same folder at the app root: compare them as one."""
    line = line.strip()
    negation = line.startswith("!")
    return ("!" if negation else "") + (line[1:] if negation else line).strip("/")


def _gitignore_lines(final_app_root: Path) -> set[str]:
    return {_norm_ignore_line(line) for line in _read_text(final_app_root / ".gitignore").splitlines()}


def _missing_secret_lines(have: set[str]) -> list[str]:
    return [line for line in _GITIGNORE_SECRET_LINES if _norm_ignore_line(line) not in have]


def _secrets_exposed_to_git(final_app_root: Path) -> tuple[list[str], list[str]]:
    """(tracked, would-be-added) secret files of the app, never their contents. `would-be-added` is
    what `git add -A` takes right now: untracked and not ignored."""
    specs = ("--", *_SECRET_PATHSPECS)
    tracked = _git_paths(final_app_root, "ls-files", "-z", *specs) or []
    untracked = _git_paths(final_app_root, "ls-files", "-z", "--others", "--exclude-standard", *specs) or []
    return ([p for p in tracked if not p.endswith(".example")],
            [p for p in untracked if not p.endswith(".example")])


def _few(paths: list[str]) -> str:
    shown = ", ".join(paths[:5])
    return shown + (f" (+{len(paths) - 5} more)" if len(paths) > 5 else "")


def _check_secrets_not_in_git(final_app_root: Path, plan: dict) -> Finding:
    title = "Secrets stay out of Git"
    tracked, would_add = _secrets_exposed_to_git(final_app_root)
    if tracked:
        return _finding(
            "secrets-not-in-git", "fix", title,
            "Anyone who can read this repository can read the secret files Git already tracks: "
            f"{_few(tracked)}.",
            fix="Run `git rm -r --cached` on them and commit, treat every key in them as leaked "
                "(mint new ones with `npdev host keys --new`), then add the missing .gitignore lines",
        )
    missing = _missing_secret_lines(_gitignore_lines(final_app_root))
    if would_add:
        return _finding(
            "secrets-not-in-git", "fix", title,
            "`git add -A` would put secret files into this repository, where anyone who can read it "
            f"can read them: {_few(would_add)}.",
            fix=("Add to .gitignore: " + " ".join(missing)) if missing
                else "Move these files out of the folder, or ignore them in .gitignore by hand",
            fixable=bool(missing),
        )
    if missing:
        target = _target_by_id(plan.get("target"))
        repo_based = target is not None and target.get("rung") == _REPO_BASED_RUNG
        return _finding(
            "secrets-not-in-git", "fix" if repo_based else "warn", title,
            "A repository made from this folder would publish your keys (secrets/, .env files and "
            f"SUPER_USER_KEY.txt), because .gitignore lacks {' '.join(missing)}.",
            fix=f"Add to .gitignore: {' '.join(missing)}", fixable=True,
        )
    return _finding("secrets-not-in-git", "ok", title,
                     "No secret file is tracked or about to be added to Git, and .gitignore keeps them out.")


def _fix_secrets_not_in_git(final_app_root: Path) -> str:
    path = Path(final_app_root) / ".gitignore"
    raw = path.read_bytes() if path.is_file() else b""
    have = {_norm_ignore_line(line) for line in raw.decode("utf-8", errors="replace").splitlines()}
    add = _missing_secret_lines(have)
    if "/.env.*" in add:  # a negation written before its pattern is ignored by git: write them again after it
        add = [line for line in _GITIGNORE_SECRET_LINES if line in add or line.startswith("!")]
    if not add:
        return f"{path} already keeps secrets out of Git"
    eol = b"\r\n" if b"\r\n" in raw else b"\n"  # keep the file's own line ending: never rewrite what the user wrote
    prefix = raw if not raw or raw.endswith(b"\n") else raw + eol
    block = (eol if raw else b"") + eol.join(line.encode("utf-8") for line in (_GITIGNORE_HEADER, *add)) + eol
    path.write_bytes(prefix + block)
    return f"Added {' '.join(add)} to {path}"


def run_checks(app_dir: Path, *, plan: dict, remote: str | None = None) -> list[Finding]:
    """The 13-check catalogue (Appendix A, plus secrets-not-in-git) against the LOCAL app, in a stable order -- unless
    `remote` names a deployed URL (H15's `npdev host check --target <remote>`), in which case this
    runs the entirely separate remote-URL catalogue instead (`run_remote_checks`): most of the 12
    local checks read files on this machine, which is meaningless for a URL the CLI has no
    filesystem access to.

    Reuses `npdev_monitor.probe_app` for health/port/ops-location/db-plan resolution rather than
    writing a second health prober (H5 warning).
    """
    if remote:
        return run_remote_checks(remote)

    import npdev_monitor

    app_dir = Path(app_dir)
    probe = npdev_monitor.probe_app(app_dir)
    final_app_root = _final_app_root(app_dir, probe)
    definition = read_definition(app_dir) or {}

    return [
        _check_app_running(probe),
        _check_auth_fail_closed(app_dir, final_app_root),
        _check_db_reachable(plan, probe),
        _check_schema_current(probe),
        _check_forwarded_headers(final_app_root, plan),
        _check_health_details(final_app_root, plan),
        _check_port_binding(final_app_root),
        _check_memory_posture(final_app_root, plan),
        _check_data_durability(plan, definition),
        _check_key_retrievable(plan),
        _check_engine_matches_target(plan),
        _check_tunnel_binary(plan),
        _check_secrets_not_in_git(final_app_root, plan),
    ]


# ---------------------------------------------------------------------------------------------
# H6: --fix. Idempotent and additive -- each fixer only acts on a finding whose status is not
# already `ok`, and every write is read-check-then-write so appending a property that is already
# present is impossible, not just avoided by convention.
# ---------------------------------------------------------------------------------------------


def _upsert_property_line(path: Path, line: str, *, replace_prefix: str | None = None) -> bool:
    """Appends `line` unless it is already present verbatim; when `replace_prefix` names an
    existing line's exact text, that line is replaced in place instead of appending a second,
    conflicting one. Returns whether the file changed."""
    text = _read_text(path)
    lines = text.splitlines()
    if line in lines:
        return False
    if replace_prefix is not None:
        for i, existing in enumerate(lines):
            if existing.strip() == replace_prefix:
                lines[i] = line
                path.write_bytes(("\n".join(lines) + "\n").encode("utf-8"))
                return True
    new_text = (text if (not text or text.endswith("\n")) else text + "\n") + line + "\n"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(new_text.encode("utf-8"))
    return True


def _fix_forwarded_headers(final_app_root: Path) -> str:
    path = final_app_root / _PROD_PROPERTIES_REL
    _upsert_property_line(path, "server.forward-headers-strategy=framework")
    return f"Set server.forward-headers-strategy=framework in {path}"


def _fix_health_details(final_app_root: Path) -> str:
    path = final_app_root / _PROD_PROPERTIES_REL
    _upsert_property_line(path, "management.endpoint.health.show-details=when-authorized")
    return f"Set management.endpoint.health.show-details=when-authorized in {path}"


def _fix_port_binding(final_app_root: Path) -> str:
    path = final_app_root / _MAIN_PROPERTIES_REL
    _upsert_property_line(path, "server.port=${PORT:${SERVER_PORT:8080}}", replace_prefix="server.port=8080")
    return f"Set server.port=${{PORT:${{SERVER_PORT:8080}}}} in {path}"


def _fix_memory_posture(final_app_root: Path) -> str:
    path = final_app_root / "Dockerfile"
    text = _read_text(path)
    marker = "ENV SERVER_PORT="
    lines = text.splitlines()
    for i, existing in enumerate(lines):
        if existing.strip().startswith(marker):
            lines.insert(i + 1, 'ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=65 '
                                 '-XX:+ExitOnOutOfMemoryError -Xss256k"')
            path.write_bytes(("\n".join(lines) + "\n").encode("utf-8"))
            return f"Set JAVA_TOOL_OPTIONS in {path}"
    return f"Could not find an anchor to insert JAVA_TOOL_OPTIONS in {path} -- regenerate this app instead"


def mint_api_key(final_app_root: Path, *, tenant: str = "dev", actor: str = "developer",
                  role: str = "admin") -> tuple[str, Path]:
    """Mints a fresh API key into `secrets/api-key.env`, in the SAME format
    OperationalRunbookEmitter's `Ensure-NpdevApiKey`/`ensure_npdev_api_key` already use --
    `NPDEV_AUTH_APIKEYS=<key>=<tenant>:<actor>:<role>` (do not invent a second key store, H12
    warning). Returns `(raw_key, path)`. Overwrites any existing content -- the caller decides
    when that is wanted: `npdev host keys --new` is an explicit request; the `auth-fail-closed`
    `--fix` only calls this when no usable key exists yet.
    """
    import secrets as _secrets

    # 64 hex characters: always longer than the 24 the prod profile asks for, and no separator of the key grammar.
    key = _secrets.token_hex(32)
    path = Path(final_app_root) / "secrets" / "api-key.env"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(f"NPDEV_AUTH_APIKEYS={key}={tenant}:{actor}:{role}\n".encode("utf-8"))
    return key, path


def list_api_keys(final_app_root: Path) -> list[dict]:
    """Every key currently in `secrets/api-key.env`, MASKED -- never the raw value."""
    text = _read_text(Path(final_app_root) / "secrets" / "api-key.env")
    entries: list[dict] = []
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        _, _, value = line.partition("=")
        for item in value.split(";"):
            if not item or "=" not in item:
                continue
            key, _, rest = item.partition("=")
            parts = rest.split(":")
            masked = (key[:4] + "…" + key[-4:]) if len(key) > 10 else "…"
            entries.append({
                "masked": masked,
                "tenant": parts[0] if len(parts) > 0 else None,
                "actor": parts[1] if len(parts) > 1 else None,
                "role": parts[2] if len(parts) > 2 else None,
            })
    return entries


def _fix_auth_fail_closed(final_app_root: Path) -> str:
    key, path = mint_api_key(final_app_root)
    return f"Minted a new API key into {path} (X-Api-Key: {key})"


def _fix_key_retrievable(app_dir: Path) -> str:
    import hashlib
    import secrets as _secrets

    raw = _secrets.token_urlsafe(32)
    digest = hashlib.sha256(raw.encode("utf-8")).hexdigest()
    path = Path(app_dir) / "secrets" / "superuser-bootstrap.env"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(f"NPDEV_SUPERUSER_BOOTSTRAPKEYHASH={digest}\n".encode("utf-8"))
    return (f"Minted a super-user bootstrap key, saved its hash to {path}. "
            f"THE RAW KEY IS SHOWN ONCE, SAVE IT NOW: {raw}")


_FIXERS = {
    "auth-fail-closed": lambda app_dir, final_app_root: _fix_auth_fail_closed(final_app_root),
    "forwarded-headers": lambda app_dir, final_app_root: _fix_forwarded_headers(final_app_root),
    "health-details": lambda app_dir, final_app_root: _fix_health_details(final_app_root),
    "port-binding": lambda app_dir, final_app_root: _fix_port_binding(final_app_root),
    "memory-posture": lambda app_dir, final_app_root: _fix_memory_posture(final_app_root),
    "key-retrievable": lambda app_dir, final_app_root: _fix_key_retrievable(app_dir),
    "secrets-not-in-git": lambda app_dir, final_app_root: _fix_secrets_not_in_git(final_app_root),
}


def apply_fixes(app_dir: Path, *, plan: dict) -> tuple[list[str], list[Finding]]:
    """Applies every currently-fixable finding for `app_dir`, then re-runs the checks so the
    caller sees the NEW state, never the old one (H6 rule). Idempotent by construction: a finding
    already `ok` is skipped, so running this twice in a row changes nothing the second time.
    """
    import npdev_monitor

    app_dir = Path(app_dir)
    probe = npdev_monitor.probe_app(app_dir)
    final_app_root = _final_app_root(app_dir, probe)

    changes: list[str] = []
    for finding in run_checks(app_dir, plan=plan):
        if finding["status"] == "ok" or not finding["fixable"]:
            continue
        fixer = _FIXERS.get(finding["id"])
        if fixer is None:
            continue
        changes.append(fixer(app_dir, final_app_root))

    return changes, run_checks(app_dir, plan=plan)


# ---------------------------------------------------------------------------------------------
# H10: the publish gate. `share`/`deploy` call this before doing anything irreversible.
# ---------------------------------------------------------------------------------------------


def preflight(app_dir: Path, plan: dict) -> list[Finding]:
    """Findings that BLOCK a publish action (`share`/`deploy`) -- every `fix`-status finding, plus
    `data-durability` specifically when its status is `warn` (ephemeral data, not yet acknowledged
    in `host.definition.json`'s `acknowledged` list). That one escalation is deliberate: run_checks
    reports an unacknowledged ephemeral-data condition as a `warn` because nothing can fix it
    automatically, but publishing before the user has acknowledged it in words is exactly the
    mistake this gate exists to catch.

    An empty return means clear to proceed. The caller must print each blocking finding's own
    `title` + `detail` + `fix` -- "preflight failed" with no more detail is not an acceptable
    message (H10 warning).
    """
    blocking: list[Finding] = []
    for finding in run_checks(app_dir, plan=plan):
        if finding["status"] == "fix":
            blocking.append(finding)
        elif finding["id"] == "data-durability" and finding["status"] == "warn":
            blocking.append(finding)
    return blocking


# ---------------------------------------------------------------------------------------------
# H14: `npdev host deploy`. Mirrors HostDeploymentEmitter.java's own manifest content (H13) so
# `deploy` works right after `npdev host plan --target ...`, without forcing a regeneration first
# -- the Java emitter writes the SAME files at generation time; this is the CLI-side twin for the
# common case where the user has not regenerated yet. Writes NOTHING for a local-machine target
# (cloudflared/ngrok/shared-ingress) or "vps" (docker-compose.yml already IS that deployment).
# ---------------------------------------------------------------------------------------------

_NO_MANIFEST_TARGETS = frozenset({"cloudflared", "ngrok", "shared-ingress", "vps"})


def _render_plan(target: dict) -> str:
    """The Render plan a `render.yaml` asks for, from the target's `renderPlan` in
    `hosting-targets.json` (hosting analysis H-1; HostDeploymentEmitter.renderPlan is the Java twin).
    Render's own default is `starter`, which is PAID, so a target that says nothing gets `free`: a
    deploy button on a "free tier" target must never open a bill the person did not choose."""
    return str(target.get("renderPlan") or "free")


def _render_yaml(app_id: str, target: dict, env: dict) -> str:
    lines = [
        f"# Hosting (H14): generated for target '{target['id']}' by `npdev host deploy`.",
        *_demo_header(target),
        "# Connect this repository at https://dashboard.render.com/ -- Render builds",
        "# Dockerfile.build (P6's self-building variant) and deploys the result. The engine this",
        "# app was generated with is BAKED IN; changing it here does nothing (see the",
        "# 'engine-matches-target' check in `npdev host check`).",
        "services:",
        "  - type: web",
        f"    name: {app_id}",
        "    runtime: docker",
        "    dockerfilePath: ./Dockerfile.build",
        f"    plan: {_render_plan(target)}",
        "    envVars:",
    ]
    for name, info in env.items():
        lines.append(f"        - key: {name}")
        if info.get("value") is not None:
            lines.append(f'          value: "{info["value"]}"')
        else:
            lines.append("          sync: false")
    return "\n".join(lines) + "\n"


def _koyeb_yaml(app_id: str, port: int, target: dict, env: dict) -> str:
    lines = [
        f"# Hosting (H14): generated for target '{target['id']}' by `npdev host deploy`.",
        *_demo_header(target),
        "# This is NPDev's reference sheet: the service name, the port and every environment",
        "# variable the app needs. Koyeb's documentation names no koyeb.yaml that it reads from a",
        "# repository, so Koyeb does not pick this file up: type these values into",
        "# https://app.koyeb.com/ (Create service -> GitHub -> your repository, Dockerfile builder,",
        "# Dockerfile.build -- P6's self-building variant) or pass them to `koyeb app init` as flags.",
        "# Entries with an empty value must be filled in there before the first deploy -- they are",
        "# never baked in here.",
        f"name: {app_id}",
        "services:",
        "  - name: web",
        "    type: web",
        "    ports:",
        f"      - port: {port}",
        "        protocol: http",
        "    env:",
    ]
    for name, info in env.items():
        value = info.get("value") if info.get("value") is not None else ""
        lines.append(f"      - name: {name}")
        lines.append(f'        value: "{value}"')
    return "\n".join(lines) + "\n"


def _env_example(target_id: str, env: dict) -> str:
    lines = [
        f"# Hosting (H14): the complete environment contract for target '{target_id}'.",
        f"# Copy this file to .env.{target_id} and fill in every line NOT already given a value below.",
        "",
    ]
    for name, info in env.items():
        lines.append(f"# {info.get('why', '')}")
        value = info.get("value")
        lines.append(f"{name}={value if value is not None else ''}")
        lines.append("")
    return "\n".join(lines) + "\n"


def write_deployment_manifests(app_dir: Path, plan: dict) -> list[Path]:
    """Writes the target's deployment manifest(s) -- render.yaml/koyeb.yaml + .env.<target>.example
    -- for a target that needs one. Returns the paths written (empty list for a local-machine
    target or "vps", which need none). Raises `ValueError` when the plan names no target or an
    unknown one -- the caller (`npdev host deploy`) is expected to have already refused on an
    engine mismatch before calling this.
    """
    target_id = plan.get("target")
    if not target_id:
        raise ValueError("plan names no target -- nothing to deploy")
    target = _target_by_id(target_id)
    if target is None:
        raise ValueError(f"unknown target {target_id!r}")
    if target_id in _NO_MANIFEST_TARGETS:
        return []

    app_dir = Path(app_dir)
    env = plan.get("requiredEnv") or required_env(plan)
    app_id = plan.get("appId") or app_dir.name
    port = (plan.get("runsOn") or {}).get("port", 8080)

    written: list[Path] = []
    if target_id in ("render-neon", "render-h2"):
        path = app_dir / "render.yaml"
        path.write_bytes(_render_yaml(app_id, target, env).encode("utf-8"))
        written.append(path)
    elif target_id == "koyeb-tidb":
        path = app_dir / "koyeb.yaml"
        path.write_bytes(_koyeb_yaml(app_id, port, target, env).encode("utf-8"))
        written.append(path)
    else:
        return []

    env_path = app_dir / f".env.{target_id}.example"
    env_path.write_bytes(_env_example(target_id, env).encode("utf-8"))
    written.append(env_path)
    return written


# ---------------------------------------------------------------------------------------------
# H-2 (analysis 2026-12-13): `npdev host export`. The .gitignore every generated app ships ignores
# libs/ and npdev-generated/ -- right for a working folder (both come back with the generator),
# wrong for a repository a host BUILDS from: Dockerfile.build runs `gradlew bootJar` (which reads
# libs/npdev-runtime) and copies /src/npdev-generated into the image. A repository made "the
# obvious way" from the app folder therefore lacks both and cannot build on Render or Koyeb. The
# export is the idea npdev_vps.SHIPPED already uses: an ALLOWLIST of what the build needs, copied
# into a clean folder that carries its OWN .gitignore -- never a denylist over the app folder, so a
# file nobody thought of stays out by default instead of going out by default.
# ---------------------------------------------------------------------------------------------

EXPORT_MARKER_FILENAME = ".npdev-export.json"
_EXPORT_FILES = ("build.gradle", "settings.gradle", "gradle.properties", "gradlew", "gradlew.bat",
                 "npdev-dependencies.gradle", "Dockerfile.build")
_EXPORT_REQUIRED_FILES = ("build.gradle", "settings.gradle", "gradle.properties", "gradlew", "Dockerfile.build")
_EXPORT_DIRS = ("gradle", "src", "npdev-generated", "libs/npdev-runtime", "libs/sealed-packs")
_EXPORT_REQUIRED_DIRS = ("gradle", "src", "npdev-generated", "libs/npdev-runtime")
_EXPORT_SKIP_DIRS = frozenset({".git", ".gradle", "__pycache__"})
# The export's own .gitignore. Note what it does NOT say: no `libs/`, no `npdev-generated/` -- the
# build needs both in the repository (that is H-2). The secret lines are the app's own (H-3).
_EXPORT_GITIGNORE_HEAD = (
    "# Written by `npdev host export`. Unlike the app folder's own .gitignore, this one KEEPS",
    "# libs/ and npdev-generated/: the host builds the app from this repository and needs both.",
    ".gradle/",
    ".idea/",
    "build/",
    "out/",
    "target/",
    "*.log",
    "*.tmp",
    "*.bak",
    "*.iml",
)
_EXPORT_DOCKERIGNORE = (
    ".git",
    ".gradle/",
    "build/",
    ".env",
    ".env.*",
    "secrets/",
    "data/",
    "logs/",
    "SUPER_USER_KEY.txt",
)
# `npdev-generated/**` is the tree StrictExecutionValidator hashes at boot against the signature the generator
# wrote. Some generated files carry CRLF; `core.autocrlf=true` (the Git for Windows default) turns that into LF
# in the commit, the host checks out different bytes, and the app refuses to boot ("Strict execution signature
# mismatch", Render, 2026-12-14). `-text` makes Git store and return those bytes untouched.
_EXPORT_GITATTRIBUTES = ("gradlew text eol=lf", "*.sh text eol=lf", "npdev-generated/** -text")


class ExportError(ValueError):
    """A refusal of `export_deploy_tree` -- the message says what to do; nothing was written."""


def _is_secret_file_name(name: str) -> bool:
    """A file the export never copies, wherever it sits inside an allowlisted folder: the .env files
    (the *.example templates are fine), the super-user key and `*.env` such as secrets/api-key.env."""
    if name.endswith(".example"):
        return False
    return name == ".env" or name.startswith(".env.") or name.endswith(".env") or name == "SUPER_USER_KEY.txt"


def _copy_filtered(src: Path, dst: Path, root: Path, skipped: list[str]) -> tuple[int, int]:
    """Copies `src` into `dst` (files only, sorted, no links, no secret-named file). Returns
    (files, bytes). What was left out is appended to `skipped`, as paths relative to `root`."""
    files = size = 0
    for current, dirs, names in os.walk(src):
        here = Path(current)
        kept: list[str] = []
        for name in sorted(dirs):
            if name in _EXPORT_SKIP_DIRS:
                continue
            if (here / name).is_symlink():
                skipped.append((here / name).relative_to(root).as_posix() + "/")
                continue
            kept.append(name)
        dirs[:] = kept
        (dst / here.relative_to(src)).mkdir(parents=True, exist_ok=True)
        for name in sorted(names):
            source = here / name
            if source.is_symlink() or _is_secret_file_name(name):
                skipped.append(source.relative_to(root).as_posix())
                continue
            target = dst / here.relative_to(src) / name
            shutil.copy2(source, target)
            files += 1
            size += target.stat().st_size
    return files, size


def _remove_path(path: Path) -> None:
    if path.is_dir() and not path.is_symlink():
        shutil.rmtree(path)
    elif path.exists() or path.is_symlink():
        path.unlink()


def _write_text_lf(path: Path, lines) -> None:
    path.write_bytes(("\n".join(lines) + "\n").encode("utf-8"))


def export_deploy_tree(app_dir: Path, out_dir: Path, plan: dict) -> dict:
    """Builds the clean deploy tree of `app_dir` in `out_dir` -- what a Git-based host (Render,
    Koyeb) needs to BUILD the app, and nothing secret. Returns a report; raises `ExportError`
    (writing nothing) when the app lacks something the build needs or `out_dir` is not a safe place.

    `out_dir` may be new, empty, hold only a `.git` folder (the person ran `git init` first), or be
    the result of an earlier export: running it again after a regeneration refreshes the tree and
    never touches `.git`. Anything else is refused -- the export never deletes what it did not write.
    """
    app_dir = Path(app_dir).resolve()
    out_dir = Path(out_dir).expanduser().resolve()

    missing = [name for name in _EXPORT_REQUIRED_FILES if not (app_dir / name).is_file()]
    missing += [name + "/" for name in _EXPORT_REQUIRED_DIRS if not (app_dir / name).is_dir()]
    if missing:
        raise ExportError(
            f"{app_dir} is not ready to export: missing {', '.join(missing)}. Generate the app "
            "first (npdev generate app); if only libs/npdev-runtime is missing, stage the runtime "
            "jars (scripts/runtimehost/sync-runtimehost-libs.ps1) and generate again. Nothing was written.")
    if out_dir == app_dir or app_dir in out_dir.parents or out_dir in app_dir.parents:
        raise ExportError(f"--out {out_dir} must be a folder of its own, not the app folder or a folder "
                          f"inside or around it ({app_dir}). Nothing was written.")

    old_entries: list[str] = []
    marker_path = out_dir / EXPORT_MARKER_FILENAME
    if out_dir.exists():
        if not out_dir.is_dir():
            raise ExportError(f"--out {out_dir} exists and is not a folder. Nothing was written.")
        present = sorted(entry.name for entry in out_dir.iterdir())
        if marker_path.is_file():
            try:
                old_entries = [str(e) for e in json.loads(marker_path.read_bytes().decode("utf-8")).get("entries", [])]
            except (ValueError, AttributeError):
                old_entries = []
        elif present and present != [".git"]:
            raise ExportError(
                f"--out {out_dir} already holds files that `npdev host export` did not write "
                f"({', '.join(present[:5])}{'...' if len(present) > 5 else ''}). Pick a new or empty folder, "
                "or one a previous export wrote. Nothing was written.")

    out_dir.mkdir(parents=True, exist_ok=True)
    skipped: list[str] = []
    entries: list[str] = []
    files = size = 0

    for name in _EXPORT_FILES:
        source = app_dir / name
        if source.is_file() and not source.is_symlink():
            shutil.copy2(source, out_dir / name)
            entries.append(name)
            files += 1
            size += source.stat().st_size
    for name in _EXPORT_DIRS:
        source = app_dir / name
        if not source.is_dir():
            continue
        _remove_path(out_dir / name)  # a regeneration may have dropped files: copy the folder afresh
        (out_dir / name).parent.mkdir(parents=True, exist_ok=True)
        added_files, added_bytes = _copy_filtered(source, out_dir / name, app_dir, skipped)
        entries.append(name)
        files += added_files
        size += added_bytes

    _write_text_lf(out_dir / ".gitignore", (
        *_EXPORT_GITIGNORE_HEAD, "", _GITIGNORE_HEADER, *_GITIGNORE_SECRET_LINES))
    _write_text_lf(out_dir / ".dockerignore", _EXPORT_DOCKERIGNORE)
    _write_text_lf(out_dir / ".gitattributes", _EXPORT_GITATTRIBUTES)
    entries += [".gitignore", ".dockerignore", ".gitattributes"]

    manifests: list[str] = []
    target_id = plan.get("target")
    if target_id and target_id not in _NO_MANIFEST_TARGETS:
        manifest_plan = dict(plan)
        manifest_plan["appId"] = plan.get("appId") or app_dir.name  # out_dir's own name is not the app's
        for path in write_deployment_manifests(out_dir, manifest_plan):
            manifests.append(path.name)
            entries.append(path.name)

    for stale in old_entries:  # an earlier export wrote it and this one does not (target changed, file gone)
        if stale not in entries and ".." not in Path(stale).parts and not Path(stale).is_absolute():
            _remove_path(out_dir / stale)
    entries = sorted(set(entries))
    _write_json_bytes(marker_path, {"schemaVersion": "npdev-host-export.v1", "target": target_id, "entries": entries})

    warnings: list[str] = []
    if any(line.strip().startswith("RUN ./gradlew") for line in _read_text(out_dir / "Dockerfile.build").splitlines()):
        # Not rewritten here: DockerDeploymentEmitter is the one writer of that file. A repository made on
        # Windows stores gradlew without its executable bit, so the Linux build host would refuse the call.
        warnings.append("Dockerfile.build calls ./gradlew directly, which a repository made on Windows cannot "
                        "execute on the host (no executable bit). Regenerate the app (its generator now writes "
                        "`sh ./gradlew`) and run `npdev host export` again.")

    return {
        "out": str(out_dir),
        "target": target_id,
        "entries": entries,
        "files": files,
        "bytes": size,
        "manifests": manifests,
        "skipped": sorted(skipped),
        "warnings": warnings,
        "secretsCheck": _check_secrets_not_in_git(out_dir, plan),
    }


# ---------------------------------------------------------------------------------------------
# H15: `npdev host check --target <remote>` -- the same finding shape (Finding), a wholly separate
# catalogue: a remote check must never require credentials it cannot have. Anything unknowable
# from outside reports `unknown` with the reason, never a false `ok` (H15 warning).
# ---------------------------------------------------------------------------------------------


def _http_get(url: str, *, timeout: float = 5.0, headers: dict | None = None):
    """Returns (status, body_bytes, headers_dict, final_url); status is None when the request
    could not even reach the server (DNS/connect/timeout failure) -- distinct from a real HTTP
    error status, which DOES mean the server was reached."""
    import urllib.error
    import urllib.request

    req = urllib.request.Request(url, headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.getcode(), resp.read(), dict(resp.getheaders()), resp.geturl()
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read(), dict(exc.headers or {}), exc.geturl()
    except (urllib.error.URLError, OSError, TimeoutError) as exc:
        return None, str(exc).encode("utf-8"), {}, None


def _check_remote_reachable(url: str) -> Finding:
    status, body, _headers, _final = _http_get(url)
    if status is None:
        return _finding("remote-reachable", "fix", "App is reachable",
                         f"Could not reach {url}: {body.decode('utf-8', 'replace')}. Users get a "
                         "connection error, not your app.")
    return _finding("remote-reachable", "ok", "App is reachable", f"{url} answered with HTTP {status}.")


def _check_remote_tls(url: str) -> Finding:
    if not url.startswith("https://"):
        return _finding("remote-tls", "fix", "TLS terminated",
                         f"{url} is not HTTPS -- browsers warn, and some clients refuse to send "
                         "credentials over a plain connection at all.")
    status, _body, _headers, _final = _http_get(url)
    if status is None:
        return _finding("remote-tls", "unknown", "TLS terminated",
                         "Could not connect to verify -- see the reachability check.")
    return _finding("remote-tls", "ok", "TLS terminated", f"{url} answered over HTTPS.")


def _http_get_no_redirect(url: str, *, timeout: float = 5.0):
    """Like `_http_get`, but does not follow a 3xx -- inspecting the redirect's OWN Location
    header is the whole point of the forwarded-headers check; urllib's default redirect handling
    would silently chase it (and fail to connect wherever it leaked to) before this ever saw it."""
    import urllib.error
    import urllib.request

    class _NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, req, fp, code, msg, hdrs, newurl):
            return None

    opener = urllib.request.build_opener(_NoRedirect)
    try:
        with opener.open(url, timeout=timeout) as resp:
            return resp.getcode(), resp.read(), dict(resp.getheaders())
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read(), dict(exc.headers or {})
    except (urllib.error.URLError, OSError, TimeoutError) as exc:
        return None, str(exc).encode("utf-8"), {}


def _check_remote_forwarded_headers(url: str) -> Finding:
    # No app-specific endpoint is known from outside, so this probes a login-style path (present
    # on every NPDev app) and inspects any redirect/body for a leaked internal origin.
    status, body, headers = _http_get_no_redirect(url.rstrip("/") + "/login")
    if status is None:
        return _finding("remote-forwarded-headers", "unknown", "Forwarded headers honoured end to end",
                         "Could not reach the app to check -- see the reachability check.")
    location = headers.get("Location") or headers.get("location") or ""
    text = body.decode("utf-8", "replace")[:2000]
    if "localhost" in location or "127.0.0.1" in location or "localhost" in text:
        return _finding("remote-forwarded-headers", "fix", "Forwarded headers honoured end to end",
                         "A URL this app generated points at localhost/127.0.0.1 -- sign-in "
                         "redirects and any absolute link send real users to the wrong place. Set "
                         "server.forward-headers-strategy=framework (see the local check).")
    return _finding("remote-forwarded-headers", "ok", "Forwarded headers honoured end to end",
                     "No localhost/127.0.0.1 URL found in the probed response.")


def _check_remote_health_details(url: str) -> Finding:
    status, body, _headers, _final = _http_get(url.rstrip("/") + "/actuator/health")
    if status is None:
        return _finding("remote-health-details", "unknown", "Health endpoint is not detailed",
                         "Could not reach /actuator/health -- see the reachability check.")
    try:
        data = json.loads(body.decode("utf-8", "replace"))
    except ValueError:
        return _finding("remote-health-details", "unknown", "Health endpoint is not detailed",
                         "/actuator/health did not return JSON -- cannot determine.")
    # `groups` is only the NAMES of Spring's health groups (liveness, readiness) -- Spring Boot adds it next to
    # `status` even with show-details=when-authorized. The real Render deploy (2026-12-14) answered
    # {"status": "UP", "groups": [...]} and this check called it a leak. Anything else is detail.
    if isinstance(data, dict) and (data.get("components") or set(data.keys()) - {"status", "groups"}):
        return _finding("remote-health-details", "fix", "Health endpoint is not detailed",
                         "/actuator/health returns component/detail data to an anonymous caller -- "
                         "set management.endpoint.health.show-details=when-authorized.")
    return _finding("remote-health-details", "ok", "Health endpoint is not detailed",
                     "An anonymous caller sees only the top-level status.")


def _check_remote_auth_fail_closed(url: str) -> Finding:
    # OPS-3: every generated app serves GET /api/flows behind the API-key filter (it is also the
    # default smoke check), so an unkeyed call to it is a real probe. 401/403 (apikey or JWT mode)
    # is fail-closed; a 200 means anyone can read and run the app's flows. urllib follows
    # redirects, so a final 200 on a DIFFERENT url is a redirect to a sign-in page -- also a refusal.
    probe = url.rstrip("/") + "/api/flows"
    title = "Auth rejects an unkeyed call"
    status, _body, _headers, final_url = _http_get(probe)
    if status is None:
        return _finding("remote-auth-fail-closed", "unknown", title,
                         f"Could not reach {probe} -- see the reachability check.")
    if status in (401, 403):
        return _finding("remote-auth-fail-closed", "ok", title,
                         f"GET /api/flows with no key was refused with HTTP {status}.")
    if status == 200 and final_url and final_url.rstrip("/") != probe:
        return _finding("remote-auth-fail-closed", "ok", title,
                         f"GET /api/flows with no key was redirected to {final_url} (sign-in).")
    if status == 200:
        return _finding("remote-auth-fail-closed", "fix", title,
                         "GET /api/flows answered 200 with NO credential -- anyone can read and run "
                         "this app's flows.",
                         fix="Set NPDEV_AUTH_APIKEYS / npdev.auth.enabled=true and redeploy")
    return _finding("remote-auth-fail-closed", "unknown", title,
                     f"GET /api/flows with no key answered HTTP {status} -- cannot tell whether "
                     "auth is fail-closed; call a known endpoint by hand with no key and confirm "
                     "it is rejected.")


def run_remote_checks(url: str) -> list[Finding]:
    return [
        _check_remote_reachable(url),
        _check_remote_tls(url),
        _check_remote_forwarded_headers(url),
        _check_remote_health_details(url),
        _check_remote_auth_fail_closed(url),
    ]
