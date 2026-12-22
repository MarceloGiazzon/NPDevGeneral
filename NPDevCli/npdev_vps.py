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
"""
from __future__ import annotations

import base64
import binascii
import io
import os
import re
import secrets
import shlex
import subprocess
import tarfile
from pathlib import Path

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
    f"echo 'Pre-deploy dump moved to {PRE_DEPLOY_DIR}/ (the newest {PRE_DEPLOY_KEEP} are kept)'; "
    f"ls -1t {PRE_DEPLOY_DIR} | grep -E '\\.(sql|bak)$' | tail -n +{PRE_DEPLOY_KEEP + 1} "
    f"| while IFS= read -r stale; do rm -f \"{PRE_DEPLOY_DIR}/$stale\"; done; "
    f"else echo 'WARNING: could not move the dump to {PRE_DEPLOY_DIR}/; it stays in backups/' >&2; fi ;; "
    "*) echo 'NOTE: deploy/backup.sh did not name the file it wrote; it stays where the script put it' >&2 ;; "
    "esac; fi; "
)


def _pre_deploy_script(app_id: str, *, dump: bool) -> str:
    """Before anything is replaced: dump the database with the app's own deploy/backup.sh (`dump`: engines that have
    one), and keep the running app image under a rollback tag. A first deploy (no files yet, nothing running) skips
    both. A dump that fails stops the deploy while the old version is still untouched."""
    tag = _rollback_tag(app_id)
    return (_PRE_DEPLOY_DUMP if dump else "") + (
        "if [ -f docker-compose.yml ]; then "
        "app_cid=$(docker compose ps -q app </dev/null 2>/dev/null | head -n 1); "
        "if [ -n \"$app_cid\" ]; then "
        "prev_id=$(docker inspect --format '{{.Image}}' \"$app_cid\" </dev/null 2>/dev/null || true); "
        "prev_name=$(docker inspect --format '{{.Config.Image}}' \"$app_cid\" </dev/null 2>/dev/null || true); "
        f"if [ -n \"$prev_id\" ] && docker tag \"$prev_id\" {tag} </dev/null 2>/dev/null; then "
        f"echo \"Previous app image kept as {tag}. To roll back: docker tag {tag} ${{prev_name:-<image name>}} && docker compose up -d --no-build app "
        f"(and restore the dump in {PRE_DEPLOY_DIR}/ if the new version changed the database)\"; "
        "fi; fi; fi; "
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


def remote_script(app_id: str, profiles: list[str], backup_service: bool = False, pre_deploy_backup: bool | None = None) -> str:
    """Runs on the server: dump and tag what is running, unpack the bundle from stdin, make sure the MFA key is in
    .env, build and start. `backup_service` starts the nightly sidecar by name, so the one-shot `backup-verify`
    service of the same profile is NOT run; `pre_deploy_backup` (default: same as `backup_service`, since both need
    the engine's deploy/backup.sh) takes the dump of a redeploy."""
    target = f"$HOME/{REMOTE_BASE}/{shlex.quote(safe_app_id(app_id))}"
    profile_args = " ".join(f"--profile {shlex.quote(p)}" for p in profiles)
    dump = backup_service if pre_deploy_backup is None else pre_deploy_backup
    script = (
        "set -e; "
        f"mkdir -p {target}; cd {target}; "
        + _pre_deploy_script(app_id, dump=dump)
        + "tar -xzf -; "
        + ("mkdir -p backups; " if dump or backup_service else "")  # ours before Docker can create it as root
        + _MFA_SCRIPT
        + f"docker compose {profile_args} up -d --build; "
    )
    if backup_service:
        script += "docker compose --profile backup up -d backup; "
    return script + "docker compose ps"


def ssh(host: str, script: str, *, stdin: bytes | None = None, dry_run: bool = False):
    command = ["ssh", "-o", "BatchMode=yes", host, script]
    if dry_run:
        return command
    return subprocess.run(command, input=stdin, capture_output=True, timeout=1800)


def remote_has_env(host: str, app_id: str) -> bool:
    probe = ssh(host, f"test -f $HOME/{REMOTE_BASE}/{shlex.quote(safe_app_id(app_id))}/.env && echo yes || echo no")
    if probe.returncode != 0:
        tail = (probe.stderr or b"").decode("utf-8", "replace").strip()[-400:]
        raise RuntimeError(f"ssh to {host} failed: {tail or 'no output'}")
    return b"yes" in probe.stdout
