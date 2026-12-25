"""OPS-9: `npdev host deploy --ssh user@host` for the `vps` target.

Ships ONLY what the emitted Dockerfile needs (it COPYs build/libs/<jar> and npdev-generated/, see
DockerDeploymentEmitter.dockerfile) plus the compose/proxy files, then runs `docker compose up -d
--build` on the server over plain OpenSSH. No registry, no agent on the server: Docker + Compose v2.

The server's .env is created once (random API key, database password and MFA encryption key) and
never overwritten: it holds the real database password the database volume was initialised with, and
the key the stored authenticator secrets are encrypted with (a new one would make them unreadable).

A redeploy is guarded on the server itself: before anything is replaced it dumps the database with the
app's own deploy/backup.sh (a failed dump stops the deploy, nothing replaced) and keeps the running app
image under a rollback tag. Those dumps are kept in backups/pre-deploy/, readable by the ssh user only.

It is also health-gated: the script waits (bounded) for the app container's healthcheck, which calls
/actuator/health. A version that never turns healthy has its log kept in deploy-failed/ and, when there was
a previous version, is replaced by the previous image again. The database is never restored automatically.
"""
from __future__ import annotations

import base64
import binascii
import gzip
import io
import os
import re
import secrets
import shlex
import subprocess
import sys
import tarfile
from pathlib import Path

import npdev_host

# Relative paths shipped to the server. Directories are added recursively.
SHIPPED = ("Dockerfile", "docker-compose.yml", ".dockerignore", ".env.example", "deploy", "npdev-generated")
REMOTE_BASE = "npdev-apps"  # under the ssh user's home
# Every container-backed engine whose profile declares a backup (engine-profiles.json): Postgres and MySQL stream a
# dump, SqlServer writes a .bak inside the container and the same sidecar moves it out (BKP-1). H2/InMemory run
# inside the app process and have no `backup` service.
SERVER_ENGINES_WITH_BACKUP = ("Postgres", "MySQL", "SqlServer")
# Authenticator-app (TOTP) secrets are encrypted at rest only when this is set: base64 of exactly 32 bytes
# (MfaConfig). Without it the runtime stores them in clear and logs a warning.
MFA_ENV = "NPDEV_AUTH_MFA_SECRET_KEY"

_DOCKERFILE_JAR = re.compile(r"^\s*COPY\s+build/libs/(\S+\.jar)\s", re.MULTILINE)
_APP_ID = re.compile(r"[^A-Za-z0-9._-]")


def find_jar(app_dir: Path) -> Path | None:
    """The jar the Dockerfile COPYs (by name) if built, else the newest non-plain FinalExec jar."""
    libs = app_dir / "build" / "libs"
    if not libs.is_dir():
        return None
    dockerfile = app_dir / "Dockerfile"
    if dockerfile.is_file():
        named = _DOCKERFILE_JAR.search(dockerfile.read_text(encoding="utf-8", errors="replace"))
        if named and (libs / named.group(1)).is_file():
            return libs / named.group(1)
    jars = [p for p in libs.glob("FinalExec-*.jar") if not p.name.endswith("-plain.jar")]
    return max(jars, key=lambda p: p.stat().st_mtime) if jars else None


def safe_app_id(raw: str) -> str:
    cleaned = _APP_ID.sub("-", raw or "").strip("-.")
    return cleaned or "app"


def bundle_names(app_dir: Path) -> list[str]:
    """The relative paths build_bundle would ship (files only), for --dry-run and tests."""
    jar = find_jar(app_dir)
    names: list[str] = []
    for rel in SHIPPED:
        path = app_dir / rel
        if path.is_file():
            names.append(rel)
        elif path.is_dir():
            names.extend(sorted(p.relative_to(app_dir).as_posix() for p in path.rglob("*") if p.is_file()))
    if jar is not None:
        names.append(f"build/libs/{jar.name}")
    return names


def build_bundle(app_dir: Path, env_text: str | None) -> bytes:
    """tar.gz in memory: SHIPPED + build/libs/<jar> (+ .env when the caller decided to send one)."""
    jar = find_jar(app_dir)
    if jar is None:
        build = "_ops/Build-FinalApp.ps1" if os.name == "nt" else "_ops/build-final-app.sh"
        raise ValueError(f"{app_dir} has no build/libs/FinalExec-*.jar -- run {build} first")
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as tar:
        for rel in SHIPPED:
            path = app_dir / rel
            if path.exists():
                tar.add(path, arcname=rel)
        tar.add(jar, arcname=f"build/libs/{jar.name}")
        if env_text is not None:
            data = env_text.encode("utf-8")
            info = tarfile.TarInfo(".env")
            info.size = len(data)
            info.mode = 0o600
            tar.addfile(info, io.BytesIO(data))
    return buf.getvalue()


def _random_password() -> str:
    # URL-safe alphabet (safe in .env and JDBC URLs); suffix satisfies engines that demand
    # upper + lower + digit (SQL Server) without weakening the 192 random bits in front.
    return secrets.token_urlsafe(24) + "Aa1"


def fresh_mfa_secret_key() -> str:
    """A new MFA encryption key: base64 of 32 random bytes, the shape MfaConfig accepts."""
    return base64.b64encode(secrets.token_bytes(32)).decode("ascii")


def is_mfa_secret_key(value: str) -> bool:
    """True when `value` is base64 that decodes to exactly 32 bytes (what the runtime requires at boot)."""
    try:
        return len(base64.b64decode(value.strip(), validate=True)) == 32
    except (binascii.Error, ValueError):
        return False


def first_env(app_dir: Path, *, public_host: str | None, acme_email: str | None) -> str:
    """A filled .env from .env.example: NPDEV_AUTH_APIKEYS gets a random 64-hex key (the
    tenant:actor:ROLE part of the example is kept), every *_PASSWORD gets a random value, the MFA
    encryption key is generated (set from the example line if there is one, appended otherwise), and
    the two OPS-8 proxy variables are set when given. Only ever sent when the server has no .env yet --
    the server's .env is never overwritten."""
    lines = []
    mfa_set = False
    for raw in (app_dir / ".env.example").read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        commented = line.startswith("#")
        key, _, value = line.lstrip("# ").partition("=") if "=" in line else ("", "", "")
        if key == "NPDEV_AUTH_APIKEYS" and not commented:
            # Example value: <key>=<tenant>:<actor>:<ROLES>; keep what follows the first '='.
            _, _, mapping = value.partition("=")
            lines.append(f"NPDEV_AUTH_APIKEYS={secrets.token_hex(32)}={mapping or 'prod:deploy:ADMIN'}")
        elif key == "NPDEV_OPEN_APP" and not commented:
            # An app without sign-in: only its owner says that anyone may use it.
            if not npdev_host.accepts_no_sign_in(app_dir):
                raise ValueError(
                    "this app has no sign-in, so anyone who reaches the server could read and change its data. Set "
                    "auth.mode to jwt or apiKey in its config.json and generate it again; or, if it is meant to be "
                    f"open, add \"{npdev_host.NO_SIGN_IN_ACKNOWLEDGED}\" to `acknowledged` in host.definition.json. "
                    "nothing was shipped.")
            lines.append("NPDEV_OPEN_APP=yes")
        elif key.endswith("_PASSWORD") and not commented:
            lines.append(f"{key}={_random_password()}")
        elif key == MFA_ENV and not mfa_set:
            lines.append(f"{MFA_ENV}={fresh_mfa_secret_key()}")
            mfa_set = True
        elif key == "NPDEV_PUBLIC_HOST" and commented and public_host:
            lines.append(f"NPDEV_PUBLIC_HOST={public_host}")
        elif key == "NPDEV_ACME_EMAIL" and commented and acme_email:
            lines.append(f"NPDEV_ACME_EMAIL={acme_email}")
        else:
            lines.append(raw)
    if not mfa_set:
        lines += ["", "# Encrypts the authenticator-app (two-step sign-in) secrets at rest. Keep it with this file and the",
                  "# database backups: a new key cannot read secrets stored under the old one.",
                  f"{MFA_ENV}={fresh_mfa_secret_key()}"]
    return "\n".join(lines) + "\n"


# ---- the remote script ------------------------------------------------------------------------------------------------
# Every docker call before the tar has read its stream takes `< /dev/null`: the script's own stdin IS the bundle, and a
# `docker compose exec -T` (what deploy/backup.sh runs) would otherwise swallow it.

def _rollback_tag(app_id: str) -> str:
    slug = re.sub(r"[^a-z0-9]+", "-", safe_app_id(app_id).lower()).strip("-") or "app"
    return f"npdev-rollback-{slug}:previous"


def _healthy_tag(app_id: str) -> str:
    """The image of the last deploy that came up healthy: what a rollback uses when the running app is not."""
    return _rollback_tag(app_id).rsplit(":", 1)[0] + ":healthy"


# Pre-deploy dumps are kept apart from the nightly ones: the sidecar prunes backups/*.sql (or *.bak) to its newest 14,
# so redeploys writing there would push out every nightly restore point. It never looks in a subfolder. The
# deploy/backup.sh that runs here is the OLD one of the deployed app (the new bundle is not unpacked yet), so it cannot
# be told where to write: the file it names ("Done: backups/...") is moved afterwards.
PRE_DEPLOY_DIR = "backups/pre-deploy"
PRE_DEPLOY_KEEP = 10

_PRE_DEPLOY_DUMP = (
    "if [ -f docker-compose.yml ] && [ -f deploy/backup.sh ] && [ -n \"$(docker compose ps -q database </dev/null 2>/dev/null)\" ]; then "
    "echo 'Pre-deploy backup: dumping the database before anything is replaced'; "
    # The backup sidecar's bind mount makes Docker create ./backups as root when it is missing, and the dump is written
    # by the SSH user: hand the directory back (only the directory, so new files can be created in it).
    "if [ -d backups ] && [ ! -w backups ]; then "
    "docker compose --profile backup run --rm --no-deps -T -u 0 --entrypoint chown backup \"$(id -u):$(id -g)\" /backups </dev/null || true; fi; "
    # Made with the normal umask; only what the dump itself writes is closed to other users (umask 077 in the subshell).
    "mkdir -p backups; "
    "before=\" $(ls -1 backups 2>/dev/null | tr '\\n' ' ') \"; "
    "if ! dump_out=$(umask 077; bash deploy/backup.sh </dev/null); then "
    # A half-written file must not count as a restore point (nightly pruning, backup-verify's "latest").
    # Listed through ls | grep, not globs: a login shell such as zsh refuses a glob that matches nothing.
    "ls -1 backups | grep -E '\\.(sql|bak)$' | while IFS= read -r f; do "
    "case \"$before\" in *\" $f \"*) ;; *) mv \"backups/$f\" \"backups/$f.failed\" || true ;; esac; done; "
    "printf '%s\\n' \"$dump_out\"; "
    "echo 'Pre-deploy backup FAILED: nothing was replaced and the running app is untouched. Fix deploy/backup.sh (or the database) and run again.' >&2; "
    "exit 1; fi; "
    "printf '%s\\n' \"$dump_out\"; "
    "made=$(printf '%s\\n' \"$dump_out\" | sed -n 's/^Done: //p' | tail -n 1); "
    # The directory is what hides the dumps (0700): a SQL Server .bak keeps its own mode, which restore.sh needs.
    "case \"$made\" in backups/*) "
    f"if mkdir -p {PRE_DEPLOY_DIR} && chmod 700 {PRE_DEPLOY_DIR} && mv \"$made\" {PRE_DEPLOY_DIR}/; then "
    f"dump_file={PRE_DEPLOY_DIR}/${{made##*/}}; "
    f"echo 'Pre-deploy dump moved to {PRE_DEPLOY_DIR}/ (the newest {PRE_DEPLOY_KEEP} are kept)'; "
    f"ls -1t {PRE_DEPLOY_DIR} | grep -E '\\.(sql|bak)$' | tail -n +{PRE_DEPLOY_KEEP + 1} "
    f"| while IFS= read -r stale; do rm -f \"{PRE_DEPLOY_DIR}/$stale\"; done; "
    f"else dump_file=$made; echo 'WARNING: could not move the dump to {PRE_DEPLOY_DIR}/; it stays in backups/' >&2; fi ;; "
    "*) echo 'NOTE: deploy/backup.sh did not name the file it wrote; it stays where the script put it' >&2 ;; "
    "esac; fi; "
)


def _pre_deploy_script(app_id: str, *, dump: bool) -> str:
    """Before anything is replaced: dump the database with the app's own deploy/backup.sh (`dump`: engines that have
    one), and keep the running app image under a rollback tag and the compose file it ran with. A first deploy (no
    files yet, nothing running) skips all of it. A dump that fails stops the deploy while the old version is still
    untouched. What it found is left in shell variables for the health gate (_health_gate_script)."""
    tag = _rollback_tag(app_id)
    healthy = _healthy_tag(app_id)
    return "first_deploy=1; app_cid=; app_health=; keep=; prev_name=; prev_tagged=; dump_file=; " + (_PRE_DEPLOY_DUMP if dump else "") + (
        "if [ -f docker-compose.yml ]; then first_deploy=; "
        "app_cid=$(docker compose ps -aq app </dev/null 2>/dev/null | head -n 1); "
        f"if [ -n \"$app_cid\" ]; then app_health=$({_HEALTH_QUESTION} \"$app_cid\" </dev/null 2>/dev/null || true); fi; "
        # A running app that is not healthy (a failed deploy left it, say) must not become what a failure goes back
        # to when a version that did come up healthy was recorded.
        "case \"$app_health\" in ''|healthy|no-healthcheck-running) ;; "
        f"*) if docker image inspect {healthy} </dev/null >/dev/null 2>&1; then keep=healthy; fi ;; esac; "
        "if [ \"$keep\" = healthy ]; then "
        f"if [ -f {HEALTHY_COMPOSE} ]; then cp {HEALTHY_COMPOSE} {PREVIOUS_COMPOSE}; "
        f"else cp docker-compose.yml {PREVIOUS_COMPOSE}; fi; "
        "prev_name=$(docker inspect --format '{{.Config.Image}}' \"$app_cid\" </dev/null 2>/dev/null || true); "
        f"if docker tag {healthy} {tag} </dev/null 2>/dev/null; then prev_tagged=1; "
        "echo \"The running app is not healthy ($app_health): a rollback goes to the last version that came up healthy.\"; fi; "
        "else "
        f"cp docker-compose.yml {PREVIOUS_COMPOSE}; "
        "if [ -n \"$app_cid\" ]; then "
        "prev_id=$(docker inspect --format '{{.Image}}' \"$app_cid\" </dev/null 2>/dev/null || true); "
        "prev_name=$(docker inspect --format '{{.Config.Image}}' \"$app_cid\" </dev/null 2>/dev/null || true); "
        f"if [ -n \"$prev_id\" ] && docker tag \"$prev_id\" {tag} </dev/null 2>/dev/null; then prev_tagged=1; "
        f"echo \"Previous app image kept as {tag}. To roll back: docker tag {tag} ${{prev_name:-<image name>}} && docker compose up -d --no-build app "
        f"(and restore the dump in {PRE_DEPLOY_DIR}/ if the new version changed the database)\"; "
        "fi; fi; fi; fi; "
    )


# ---- health gate and automatic rollback ------------------------------------------------------------------------------
# `docker compose up -d` returns as soon as the containers exist, so a version that cannot boot used to count as
# deployed. The wait below reads the status of the compose healthcheck (GET /actuator/health inside the container).

HEALTH_TIMEOUT_SECONDS = 300
HEALTH_TIMEOUT_ENV = "NPDEV_DEPLOY_HEALTH_TIMEOUT"
HEALTH_TIMEOUT_MAX_SECONDS = 600  # two waits (new version, then the previous one) plus the build stay inside ssh()'s limit
HEALTH_POLL_SECONDS = 5
FAILED_LOGS_DIR = "deploy-failed"
FAILED_LOGS_KEEP = 10
PREVIOUS_COMPOSE = "docker-compose.previous.yml"
HEALTHY_COMPOSE = "docker-compose.healthy.yml"
FAILED_COMPOSE = "docker-compose.failed.yml"

_HEALTH_QUESTION = ("docker inspect --format "
                    "'{{if .State.Health}}{{.State.Health.Status}}{{else}}no-healthcheck-{{.State.Status}}{{end}}'")

# Returns 0 healthy, 1 not healthy in time, 2 running but with no healthcheck to ask.
_WAIT_HEALTHY_FUNCTION = (
    "npdev_wait_healthy() { "
    "deadline=$(( $(date +%s) + $1 )); "
    "while :; do "
    "cid=$(docker compose ps -aq app </dev/null 2>/dev/null | head -n 1); health=; "
    f"if [ -n \"$cid\" ]; then health=$({_HEALTH_QUESTION} \"$cid\" </dev/null 2>/dev/null || true); fi; "
    "case \"$health\" in healthy) return 0 ;; no-healthcheck-running) return 2 ;; esac; "
    "[ \"$(date +%s)\" -lt \"$deadline\" ] || return 1; "
    f"sleep {HEALTH_POLL_SECONDS}; "
    "done; }; "
)


def health_timeout_seconds(environ=None) -> int:
    """How long a deploy waits for the app to turn healthy: NPDEV_DEPLOY_HEALTH_TIMEOUT (seconds, on the machine
    that runs the deploy) or the default; never more than HEALTH_TIMEOUT_MAX_SECONDS."""
    raw = (os.environ if environ is None else environ).get(HEALTH_TIMEOUT_ENV, "").strip()
    if not raw:
        return HEALTH_TIMEOUT_SECONDS
    try:
        seconds = int(raw)
    except ValueError:
        seconds = 0
    if seconds < 1:
        print(f"npdev: {HEALTH_TIMEOUT_ENV}={raw!r} is not a number of seconds; waiting {HEALTH_TIMEOUT_SECONDS}",
              file=sys.stderr)
        return HEALTH_TIMEOUT_SECONDS
    return min(seconds, HEALTH_TIMEOUT_MAX_SECONDS)


def _database_note(*, dump: bool) -> str:
    """What to say about the data after a failed version: it is never restored automatically."""
    lead = "npdev: NPDev did not touch the database, but the new version may have changed it while starting."
    if not dump:
        return (f"echo \"{lead} There is no pre-deploy dump for this app's database: "
                "see docs/reference/BACKUP_RESTORE.md.\" >&2; ")
    return (
        f"echo \"{lead}\" >&2; "
        "if [ -n \"$dump_file\" ]; then "
        "echo \"npdev: the dump taken before this deploy is $dump_file. To restore it (this REPLACES the current data): "
        "bash deploy/restore.sh $dump_file --yes && docker compose restart app\" >&2; "
        "else echo \"npdev: no dump was taken before this deploy; older dumps, if any, are in backups/.\" >&2; fi; "
    )


def _health_gate_script(app_id: str, *, dump: bool, timeout: int) -> str:
    """After `up` (its success is in $up_ok): wait for health; on failure keep the new version's log, put the
    previous image and compose file back, say what happened on stderr (short: the CLI shows its tail) and exit 1.
    Everything is done before anything is printed, so a dropped connection does not stop a rollback half way."""
    tag = _rollback_tag(app_id)
    restore_compose = (
        f"if [ -f {PREVIOUS_COMPOSE} ]; then cp docker-compose.yml {FAILED_COMPOSE} && "
        f"cp {PREVIOUS_COMPOSE} docker-compose.yml || true; fi; "
    )
    return (
        _WAIT_HEALTHY_FUNCTION
        # `up` failed and the container that was running before is still there: nothing to roll back.
        + "if [ \"$up_ok\" = 0 ] && [ -n \"$app_cid\" ] && "
        "[ \"$(docker inspect --format '{{.State.Running}}' \"$app_cid\" </dev/null 2>/dev/null)\" = true ]; then "
        + restore_compose
        + "echo 'npdev: docker compose could not build or start the new version (see above). The previous version "
        "was not replaced and is still running.' >&2; exit 1; fi; "
        f"wait_s={timeout}; "
        "if [ \"$up_ok\" = 0 ] && [ -z \"$(docker compose ps -aq app </dev/null 2>/dev/null)\" ]; then wait_s=0; fi; "
        "echo \"Waiting up to $wait_s s for the app to report healthy\"; "
        "gate=0; npdev_wait_healthy \"$wait_s\" || gate=$?; "
        "if [ \"$gate\" = 1 ]; then "
        # keep the new version's log first: recreating the container throws it away
        f"failed_log={FAILED_LOGS_DIR}/app-$(date -u +%Y%m%dT%H%M%SZ).log; "
        f"mkdir -p {FAILED_LOGS_DIR} && chmod 700 {FAILED_LOGS_DIR} || true; "
        "(umask 077; docker compose logs --no-color app </dev/null > \"$failed_log\" 2>&1) || true; "
        "[ -w \"$failed_log\" ] || failed_log=/dev/null; "
        f"ls -1t {FAILED_LOGS_DIR} 2>/dev/null | grep '\\.log$' | tail -n +{FAILED_LOGS_KEEP + 1} "
        f"| while IFS= read -r stale; do rm -f \"{FAILED_LOGS_DIR}/$stale\"; done; "
        "rolled=; "
        "if [ -n \"$prev_tagged\" ] && [ -n \"$prev_name\" ] && [ \"${prev_name#sha256:}\" = \"$prev_name\" ]; then "
        + restore_compose
        + "rolled=failed; "
        # --no-deps: the database container is not touched
        f"if docker tag {tag} \"$prev_name\" </dev/null >>\"$failed_log\" 2>&1 && "
        "docker compose up -d --no-build --no-deps --force-recreate app </dev/null >>\"$failed_log\" 2>&1; then "
        f"back=0; npdev_wait_healthy {timeout} || back=$?; "
        "if [ \"$back\" = 1 ]; then rolled=unhealthy; else rolled=ok; fi; fi; fi; "
        "echo \"npdev: the new version did not become healthy (waited $wait_s s).\" >&2; "
        "case \"$rolled\" in "
        "ok) echo 'npdev: the previous version was put back and is healthy again.' >&2 ;; "
        "unhealthy) echo 'npdev: the previous version was put back but is NOT healthy either: the app may be down.' >&2 ;; "
        f"failed) echo \"npdev: putting the previous version back FAILED: the app may be down. By hand: docker tag {tag} $prev_name "
        "&& docker compose up -d --no-build app\" >&2 ;; "
        "*) if [ -n \"$first_deploy\" ]; then "
        "echo 'npdev: this was the first deploy, so there is no previous version to go back to.' >&2; "
        f"elif [ -n \"$prev_tagged\" ]; then echo 'npdev: the previous image is kept as {tag}, but its name is unknown, "
        "so it was not put back automatically.' >&2; "
        "else echo 'npdev: no previous app image was found on the server, so there is nothing to go back to.' >&2; fi ;; "
        "esac; "
        "echo \"npdev: on the server, in $PWD, the log of the new version is $failed_log\" >&2; "
        "if [ -z \"$first_deploy\" ]; then "
        + _database_note(dump=dump)
        + "fi; "
        "echo 'npdev: the folder holds the files of the new version: fix the problem and deploy again.' >&2; "
        "exit 1; fi; "
        "if [ \"$gate\" = 2 ]; then echo 'WARNING: the app has no healthcheck, so NPDev could not tell whether the new "
        "version is healthy' >&2; else echo 'The new version is healthy.'; fi; "
        # remembered for a later deploy that finds the app unhealthy
        "up_cid=$(docker compose ps -aq app </dev/null 2>/dev/null | head -n 1); "
        "if [ -n \"$up_cid\" ]; then up_id=$(docker inspect --format '{{.Image}}' \"$up_cid\" </dev/null 2>/dev/null || true); "
        f"[ -z \"$up_id\" ] || docker tag \"$up_id\" {_healthy_tag(app_id)} </dev/null 2>/dev/null || true; "
        f"cp docker-compose.yml {HEALTHY_COMPOSE} || true; fi; "
        "if [ \"$up_ok\" = 0 ]; then echo 'npdev: the app is up, but docker compose reported an error (see above): "
        "another part of the stack did not start.' >&2; exit 1; fi; "
    )


# A compose generated before 2026-12-22 lists the app's environment one variable at a time without this key and has no
# env_file, so a key in .env would never
# reach the container. docker-compose.override.yml is read by every plain `docker compose` command on the server; it is
# written only when absent or when this script wrote it, never over a file the person made.
_OVERRIDE_MARK = "managed by npdev host deploy"
_MFA_SCRIPT = (
    "if [ -f .env ] && ! grep -Eq '^NPDEV_AUTH_MFA_SECRET_KEY=[^[:space:]]+' .env; then "
    "sed -i '/^NPDEV_AUTH_MFA_SECRET_KEY=[[:space:]]*$/d' .env; "
    "mfa_key=$(head -c 32 /dev/urandom | base64 | tr -d '\\n'); "
    "if [ \"${#mfa_key}\" -ne 44 ]; then echo 'could not generate the MFA encryption key (head, base64 and /dev/urandom are needed)' >&2; exit 1; fi; "
    "printf '\\nNPDEV_AUTH_MFA_SECRET_KEY=%s\\n' \"$mfa_key\" >> .env; "
    "echo 'Generated NPDEV_AUTH_MFA_SECRET_KEY in the server .env (kept on every redeploy; back it up with .env and the database dumps)'; "
    "fi; "
    "if [ -f docker-compose.yml ]; then "
    f"if [ ! -f docker-compose.override.yml ] || grep -q '{_OVERRIDE_MARK}' docker-compose.override.yml; then "
    f"printf '%s\\n' '# {_OVERRIDE_MARK}: hands the MFA encryption key in .env to the app' 'services:' '  app:' '    environment:' "
    "'      NPDEV_AUTH_MFA_SECRET_KEY: ${NPDEV_AUTH_MFA_SECRET_KEY:-}' > docker-compose.override.yml; "
    "elif ! grep -q 'NPDEV_AUTH_MFA_SECRET_KEY' docker-compose.override.yml docker-compose.yml; then "
    "echo 'WARNING: docker-compose.override.yml is yours and does not pass NPDEV_AUTH_MFA_SECRET_KEY to the app: add it under services.app.environment, or authenticator secrets stay unencrypted'; "
    "fi; fi; "
)


def remote_script(app_id: str, profiles: list[str], backup_service: bool = False, pre_deploy_backup: bool | None = None,
                  health_timeout: int | None = None) -> str:
    """Runs on the server: dump and tag what is running, unpack the bundle from stdin, make sure the MFA key is in
    .env, build, start and wait for health (rolling back to the previous image when it never comes). `backup_service`
    starts the nightly sidecar by name, so the one-shot `backup-verify` service of the same profile is NOT run;
    `pre_deploy_backup` (default: same as `backup_service`, since both need the engine's deploy/backup.sh) takes the
    dump of a redeploy; `health_timeout` is in seconds (default: health_timeout_seconds())."""
    target = f"$HOME/{REMOTE_BASE}/{shlex.quote(safe_app_id(app_id))}"
    profile_args = " ".join(f"--profile {shlex.quote(p)}" for p in profiles)
    dump = backup_service if pre_deploy_backup is None else pre_deploy_backup
    timeout = health_timeout_seconds() if health_timeout is None else health_timeout
    script = (
        "set -e; "
        f"mkdir -p {target}; cd {target}; "
        + _pre_deploy_script(app_id, dump=dump)
        + "tar -xzf -; "
        + ("mkdir -p backups; " if dump or backup_service else "")  # ours before Docker can create it as root
        + _MFA_SCRIPT
        + f"up_ok=1; docker compose {profile_args} up -d --build || up_ok=0; "
        + _health_gate_script(app_id, dump=dump, timeout=timeout)
    )
    if backup_service:
        script += "docker compose --profile backup up -d backup; "
    return script + "docker compose ps"


_PLAIN_COMMAND_MAX = 4000


def wire_command(script: str) -> str:
    """`script` as the one argument ssh sends. Git for Windows' ssh cuts its command line at 8192 characters and the
    deploy script is longer, so a long one travels compressed and is unpacked by the server's shell. The script's
    stdin stays the bundle: the unpacking reads from its own pipe."""
    if len(script) <= _PLAIN_COMMAND_MAX:
        return script
    packed = base64.b64encode(gzip.compress(script.encode("utf-8"), mtime=0)).decode("ascii")
    # A script that does not unpack must fail loudly: `eval ""` exits 0, and the deploy would read as done.
    return (f"npdev_script=$(echo {packed} | base64 -d | gunzip) && [ -n \"$npdev_script\" ] || "
            "{ echo 'could not unpack the deploy script; nothing was run' >&2; exit 1; }; eval \"$npdev_script\"")


def ssh(host: str, script: str, *, stdin: bytes | None = None, dry_run: bool = False):
    if dry_run:
        return ["ssh", "-o", "BatchMode=yes", host, script]  # shown to the person: the readable script
    command = ["ssh", "-o", "BatchMode=yes", host, wire_command(script)]
    return subprocess.run(command, input=stdin, capture_output=True, timeout=2700)  # build + up to two health waits


def remote_has_env(host: str, app_id: str) -> bool:
    probe = ssh(host, f"test -f $HOME/{REMOTE_BASE}/{shlex.quote(safe_app_id(app_id))}/.env && echo yes || echo no")
    if probe.returncode != 0:
        tail = (probe.stderr or b"").decode("utf-8", "replace").strip()[-400:]
        raise RuntimeError(f"ssh to {host} failed: {tail or 'no output'}")
    return b"yes" in probe.stdout
