"""OPS-9: `npdev host deploy --ssh user@host` -- bundle contents, first .env, remote script, dry run.

No ssh is ever spawned: subprocess.run is patched to fail the test if anything reaches it.
"""

from __future__ import annotations

import base64
import contextlib
import gzip
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402
import npdev_vps  # noqa: E402

ENV_EXAMPLE = """# example
DB_NAME=npdev_app
DB_USER=npdev
DB_PASSWORD=change-me-to-a-real-secret
APP_PORT=8080
# NPDEV_PUBLIC_HOST=app.example.com
# NPDEV_ACME_EMAIL=you@example.com
NPDEV_AUTH_APIKEYS=
"""


def _remote_text(argument: str) -> str:
    """The script an ssh argument carries: unpacked when it travels compressed."""
    packed = re.match(r'npdev_script=\$\(echo ([A-Za-z0-9+/=]+) \| base64 -d \| gunzip\) ', argument)
    return gzip.decompress(base64.b64decode(packed.group(1))).decode("utf-8") if packed else argument


def _write(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def _fake_app(root: Path, engine: str = "Postgres") -> Path:
    _write(root / "Dockerfile", "FROM x\nCOPY build/libs/FinalExec-0.1.0.jar app.jar\nCOPY npdev-generated ./npdev-generated\n")
    _write(root / "docker-compose.yml", "services: {}\n")
    _write(root / "deploy" / "Caddyfile", ":443 {}\n")
    _write(root / "npdev-generated" / "x.json", "{}")
    _write(root / "build" / "libs" / "FinalExec-0.1.0.jar", "jar")
    _write(root / "build" / "libs" / "FinalExec-0.1.0-plain.jar", "plain")
    _write(root / "data" / "db.mv.db", "db")
    _write(root / "secrets" / "api-key.env", "SECRET")
    _write(root / ".env.example", ENV_EXAMPLE)
    _write(root / "_ops" / "resolved-db-plan.json", json.dumps({"appId": "shop", "engine": engine}))
    return root


class VpsModuleTest(unittest.TestCase):
    def test_missing_jar_message_names_the_build_script_for_the_os(self) -> None:
        for fake_os, expected, other in (("nt", "_ops/Build-FinalApp.ps1", "build-final-app.sh"),
                                         ("posix", "_ops/build-final-app.sh", "Build-FinalApp.ps1")):
            fake = mock.Mock()
            fake.name = fake_os
            with self.subTest(os=fake_os), tempfile.TemporaryDirectory() as tmp, \
                    mock.patch.object(npdev_vps, "os", fake):
                with self.assertRaises(ValueError) as ctx:
                    npdev_vps.build_bundle(Path(tmp), None)
                self.assertIn(f"run {expected} first", str(ctx.exception))
                self.assertNotIn(other, str(ctx.exception))

    def test_bundle_ships_what_the_dockerfile_needs_and_nothing_secret(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app = _fake_app(Path(tmp))
            blob = npdev_vps.build_bundle(app, None)
            with tarfile.open(fileobj=io.BytesIO(blob), mode="r:gz") as tar:
                names = tar.getnames()
            self.assertIn("build/libs/FinalExec-0.1.0.jar", names)
            self.assertIn("npdev-generated/x.json", names)
            self.assertIn("Dockerfile", names)
            self.assertIn("deploy/Caddyfile", names)
            self.assertNotIn("build/libs/FinalExec-0.1.0-plain.jar", names)
            self.assertFalse([n for n in names if n.startswith("data") or n.startswith("secrets")], names)
            self.assertNotIn(".env", names)
            self.assertEqual(sorted(npdev_vps.bundle_names(app)), sorted(n for n in names if not n.endswith("npdev-generated") and n not in ("deploy",)))

    def test_bundle_carries_env_only_when_given(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app = _fake_app(Path(tmp))
            blob = npdev_vps.build_bundle(app, "A=1\n")
            with tarfile.open(fileobj=io.BytesIO(blob), mode="r:gz") as tar:
                member = tar.getmember(".env")
                self.assertEqual(member.mode, 0o600)
                self.assertEqual(tar.extractfile(member).read(), b"A=1\n")

    def test_first_env_fills_secrets_and_proxy_variables(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app = _fake_app(Path(tmp))
            text = npdev_vps.first_env(app, public_host="app.example.com", acme_email="me@example.com")
            self.assertRegex(text, r"(?m)^NPDEV_AUTH_APIKEYS=[0-9a-f]{64}=prod:deploy:ADMIN$")
            self.assertNotIn("change-me", text)
            password = re.search(r"(?m)^DB_PASSWORD=(\S+)$", text).group(1)
            self.assertGreaterEqual(len(password), 24)
            self.assertIn("NPDEV_PUBLIC_HOST=app.example.com\n", text)
            self.assertIn("NPDEV_ACME_EMAIL=me@example.com\n", text)
            self.assertNotIn("# NPDEV_PUBLIC_HOST", text)
            # two calls never share a secret
            again = npdev_vps.first_env(app, public_host=None, acme_email=None)
            self.assertNotEqual(password, re.search(r"(?m)^DB_PASSWORD=(\S+)$", again).group(1))
            self.assertIn("# NPDEV_PUBLIC_HOST=app.example.com", again)

    def test_first_env_keeps_the_identity_an_example_line_already_names(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app = _fake_app(Path(tmp))
            _write(app / ".env.example", "NPDEV_AUTH_APIKEYS=old-value=acme:ops:ADMIN\n")
            text = npdev_vps.first_env(app, public_host=None, acme_email=None)
            self.assertRegex(text, r"(?m)^NPDEV_AUTH_APIKEYS=[0-9a-f]{64}=acme:ops:ADMIN$")
            self.assertNotIn("old-value", text)

    def test_first_env_makes_no_api_key_for_an_app_with_accounts(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app = _fake_app(Path(tmp))
            _write(app / ".env.example", "NPDEV_AUTH_MODE=jwt\n# NPDEV_AUTH_APIKEYS=<your key>=prod:deploy:ADMIN\n")
            text = npdev_vps.first_env(app, public_host=None, acme_email=None)
            self.assertNotRegex(text, r"(?m)^NPDEV_AUTH_APIKEYS=")
            self.assertIn("NPDEV_AUTH_MODE=jwt\n", text)

    def test_first_env_opens_an_app_without_sign_in_only_when_its_owner_accepted_that(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app = _fake_app(Path(tmp))
            _write(app / ".env.example", "NPDEV_OPEN_APP=\n")
            with self.assertRaisesRegex(ValueError, "app-has-no-sign-in"):
                npdev_vps.first_env(app, public_host=None, acme_email=None)
            _write(app / "host.definition.json",
                   '{"schemaVersion": "npdev-host-definition.v1", "rung": 4, "acknowledged": ["app-has-no-sign-in"]}')
            text = npdev_vps.first_env(app, public_host=None, acme_email=None)
            self.assertIn("NPDEV_OPEN_APP=yes\n", text)

    def test_remote_script_and_ssh_command(self) -> None:
        script = npdev_vps.remote_script("shop", ["proxy"], backup_service=True)
        self.assertIn("--profile proxy", script)
        self.assertIn("up -d --build", script)
        self.assertIn("docker compose --profile backup up -d backup", script)
        self.assertNotIn("backup-verify", script)
        self.assertNotIn("--profile backup up -d backup", npdev_vps.remote_script("shop", ["proxy"]))
        self.assertEqual(npdev_vps.ssh("u@h", script, dry_run=True), ["ssh", "-o", "BatchMode=yes", "u@h", script])

    def test_a_long_script_travels_compressed_and_fits_a_windows_ssh(self) -> None:
        script = npdev_vps.remote_script("a-rather-long-application-name-for-a-shop", ["proxy"], backup_service=True)
        wire = npdev_vps.wire_command(script)
        self.assertGreater(len(script), 8192)
        self.assertLess(len(wire), 8192)
        self.assertEqual(_remote_text(wire), script)
        self.assertEqual(npdev_vps.wire_command("echo ok"), "echo ok")

    def test_app_id_is_sanitised_for_the_remote_path(self) -> None:
        self.assertEqual(npdev_vps.safe_app_id("a b;rm -rf /"), "a-b-rm--rf")
        self.assertEqual(npdev_vps.safe_app_id(""), "app")

    def test_first_env_carries_one_mfa_key_the_runtime_accepts_and_never_repeats_it(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app = _fake_app(Path(tmp))
            text = npdev_vps.first_env(app, public_host=None, acme_email=None)
            keys = re.findall(r"(?m)^NPDEV_AUTH_MFA_SECRET_KEY=(\S+)$", text)
            self.assertEqual(len(keys), 1)
            self.assertTrue(npdev_vps.is_mfa_secret_key(keys[0]))
            self.assertEqual(len(base64.b64decode(keys[0], validate=True)), 32)
            again = npdev_vps.first_env(app, public_host=None, acme_email=None)
            self.assertNotEqual(keys[0], re.search(r"(?m)^NPDEV_AUTH_MFA_SECRET_KEY=(\S+)$", again).group(1))

    def test_first_env_fills_the_example_line_when_the_generator_lists_one(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app = _fake_app(Path(tmp))
            _write(app / ".env.example", ENV_EXAMPLE + "# NPDEV_AUTH_MFA_SECRET_KEY=\n")
            text = npdev_vps.first_env(app, public_host=None, acme_email=None)
            self.assertEqual(len(re.findall(r"(?m)^NPDEV_AUTH_MFA_SECRET_KEY=", text)), 1, "filled in place, not appended a second time")
            self.assertNotIn("# NPDEV_AUTH_MFA_SECRET_KEY", text)

    def test_the_key_checker_matches_what_the_runtime_requires(self) -> None:
        self.assertTrue(npdev_vps.is_mfa_secret_key(npdev_vps.fresh_mfa_secret_key()))
        self.assertFalse(npdev_vps.is_mfa_secret_key(""))
        self.assertFalse(npdev_vps.is_mfa_secret_key("not base64!"))
        self.assertFalse(npdev_vps.is_mfa_secret_key(base64.b64encode(b"x" * 31).decode()), "31 bytes")
        self.assertFalse(npdev_vps.is_mfa_secret_key(base64.b64encode(b"x" * 33).decode()), "33 bytes")

    def test_every_engine_with_a_backup_profile_gets_the_sidecar_and_the_h2_ones_do_not(self) -> None:
        self.assertEqual(set(npdev_vps.SERVER_ENGINES_WITH_BACKUP), {"Postgres", "MySQL", "SqlServer"})
        profiles = json.loads((Path(__file__).resolve().parents[2] / "NPDevGenerator" / "generator" / "src" / "main" / "resources"
                               / "npdev" / "engine-profiles.json").read_text(encoding="utf-8"))["engines"]
        with_backup = {name for name, profile in profiles.items() if profile.get("backupCommand") and profile.get("restoreCommand")}
        self.assertEqual(set(npdev_vps.SERVER_ENGINES_WITH_BACKUP), with_backup, "the list follows the generator's engine profiles")

    def test_the_script_dumps_before_it_replaces_and_a_h2_app_only_keeps_the_rollback_tag(self) -> None:
        guarded = npdev_vps.remote_script("shop", ["proxy"], backup_service=True)
        self.assertLess(guarded.index("bash deploy/backup.sh"), guarded.index("tar -xzf -"))
        self.assertLess(guarded.index("docker tag"), guarded.index("tar -xzf -"))
        self.assertLess(guarded.index("tar -xzf -"), guarded.index("NPDEV_AUTH_MFA_SECRET_KEY"))
        self.assertLess(guarded.index("NPDEV_AUTH_MFA_SECRET_KEY"), guarded.index("up -d --build"))
        self.assertIn("npdev-rollback-shop:previous", guarded)
        h2 = npdev_vps.remote_script("shop", ["proxy"])
        self.assertNotIn("backup.sh", h2)
        self.assertIn("docker tag", h2)
        self.assertIn("NPDEV_AUTH_MFA_SECRET_KEY", h2, "the MFA key is for every engine")
        self.assertIn("bash deploy/backup.sh", npdev_vps.remote_script("shop", ["proxy"], pre_deploy_backup=True))
        # ./backups must be writable by the SSH user: made before the sidecar can create it as root, and given back
        # before the dump on a server where Docker already did.
        self.assertLess(guarded.index("mkdir -p backups"), guarded.index("up -d --build"))
        self.assertLess(guarded.index("--entrypoint chown backup"), guarded.index("bash deploy/backup.sh"))
        self.assertNotIn("mkdir -p backups", h2)
        self.assertNotIn("backup.sh", npdev_vps.remote_script("shop", ["proxy"], backup_service=True, pre_deploy_backup=False))

    def test_every_docker_call_ahead_of_the_tar_leaves_the_bundle_stream_alone(self) -> None:
        script = npdev_vps.remote_script("shop", ["proxy"], backup_service=True)
        before_tar = script[:script.index("tar -xzf -")]
        calls = re.findall(r"(?:docker compose ps|docker (?:image )?inspect|docker tag (?:\"|npdev-rollback-shop:healthy)|bash deploy/backup\.sh)[^;]*", before_tar)
        # ps database, the dump, ps app, its health; unhealthy: the healthy image kept earlier, the app's image name, the
        # retag; otherwise: two inspects and the tag
        self.assertEqual(len(calls), 10, calls)
        for call in calls:
            self.assertIn("</dev/null", call, call)

    def test_the_rollback_tag_is_a_valid_docker_reference_for_any_app_id(self) -> None:
        for raw in ("Shop", "a b;rm -rf /", "My_App.v2", "", "..."):
            tag = npdev_vps._rollback_tag(raw)
            self.assertRegex(tag, r"^npdev-rollback-[a-z0-9]+(?:-[a-z0-9]+)*:previous$", raw)


_SH = shutil.which("sh")
_NEEDS_SH = unittest.skipUnless(_SH and shutil.which("tar") and shutil.which("base64") and shutil.which("sed"),
                                "the remote script is POSIX sh: needs sh, tar, base64 and sed on PATH")

_FAKE_DOCKER = """#!/bin/sh
# Records the call, and swallows stdin the way `docker compose exec -T` does: a call without </dev/null eats the bundle.
# $FAKE_STATE holds which version the app container runs: nothing (the one before the deploy), "new" or "old" again.
cat > /dev/null
echo "docker $*" >> "$FAKE_LOG"
version=$(cat "$FAKE_STATE/version" 2>/dev/null)
case "$*" in
  "compose ps -q database") [ -n "$FAKE_DB_UP" ] && echo db-container ;;
  "image inspect "*) [ -n "$FAKE_HAS_HEALTHY" ] && exit 0; exit 1 ;;
  "compose ps -aq app") if [ -n "$version" ]; then echo "app-$version"; elif [ -n "$FAKE_APP_UP" ]; then echo app-container; fi ;;
  "compose --profile proxy up -d --build")
    if [ -n "$FAKE_BUILD_FAIL" ]; then echo "build error" >&2; exit 1; fi
    echo new > "$FAKE_STATE/version"
    [ -z "$FAKE_UP_FAIL" ] || exit 1 ;;
  "compose up -d --no-build --no-deps --force-recreate app")
    [ -z "$FAKE_ROLLBACK_FAIL" ] || exit 1
    echo old > "$FAKE_STATE/version" ;;
  "compose logs --no-color app") echo "app log of the $version version: boom" ;;
esac
if [ "$1" = inspect ]; then
  case "$*" in
    *State.Health*)
      if [ -z "$version" ]; then echo "${FAKE_BEFORE_HEALTH:-healthy}"; exit 0; fi  # asked before anything is replaced
      if [ "$version" = old ]; then echo "${FAKE_OLD_HEALTH:-healthy}"; exit 0; fi
      asked=$(cat "$FAKE_STATE/asked" 2>/dev/null); asked=$((${asked:-0} + 1)); echo "$asked" > "$FAKE_STATE/asked"
      if [ -n "$FAKE_STARTING_TIMES" ] && [ "$asked" -le "$FAKE_STARTING_TIMES" ]; then echo starting; else echo "${FAKE_NEW_HEALTH:-healthy}"; fi ;;
    *State.Running*) [ -z "$version" ] && [ -n "$FAKE_APP_UP" ] && echo true ;;
    *Config.Image*) echo shop-app ;;
    *) echo sha256:0123abc ;;
  esac
fi
exit 0
"""
_FAKE_BACKUP = """#!/bin/sh
cat > /dev/null
[ -f Dockerfile ] && state=present || state=absent
echo "backup.sh ran; the new Dockerfile is $state" >> "$FAKE_LOG"
echo "umask $(umask)" >> "$FAKE_LOG"
# Like the emitted script: the file is open before the dump can fail, and "Done:" names it only on success.
mkdir -p backups
out=backups/npdev-new.sql
echo "Backing up npdev to ${out} ..."
echo dump > "$out"
[ -z "$FAKE_BACKUP_FAIL" ] || exit 1
[ -n "$FAKE_BACKUP_SILENT" ] || echo "Done: ${out}"
"""


class _RealShellCase(unittest.TestCase):
    """A fake server: a home folder and, first on PATH, a fake `docker`, a `bash` that hands deploy/backup.sh to sh and a
    `sleep` that does not sleep. It has no tests of its own."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)
        self.home = self.root / "home"
        self.fakebin = self.root / "fakebin"
        self.log = self.root / "docker.log"
        self.server = self.home / "npdev-apps" / "shop"
        self.state = self.root / "state"
        self.home.mkdir()
        self.fakebin.mkdir()
        self.state.mkdir()
        for name, text in (("docker", _FAKE_DOCKER), ("bash", '#!/bin/sh\nexec sh "$@"\n'), ("sleep", "#!/bin/sh\nexit 0\n")):
            self.put(self.fakebin / name, text)
            os.chmod(self.fakebin / name, 0o755)
        self.app = _fake_app(self.root / "app")

    @staticmethod
    def put(path: Path, text: str) -> None:
        """LF bytes on every OS: the files are read by sh (a CRLF would be part of the command) and compared as text."""
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(text.encode("utf-8"))

    def seed_server(self, *, env: str | None = "DB_PASSWORD=x\n", backup_script: bool = True, override: str | None = None) -> None:
        self.put(self.server / "docker-compose.yml", "services: {}\n")
        if backup_script:
            self.put(self.server / "deploy" / "backup.sh", _FAKE_BACKUP)
        if env is not None:
            self.put(self.server / ".env", env)
        if override is not None:
            self.put(self.server / "docker-compose.override.yml", override)

    def fake_environ(self, **fake: str) -> dict:
        """The fake docker's knobs are FAKE_* variables; anything inherited from the outer environment is dropped."""
        clean = {key: value for key, value in os.environ.items() if not key.startswith("FAKE_")}
        return {**clean, "HOME": str(self.home), "PATH": str(self.fakebin) + os.pathsep + os.environ["PATH"],
                "FAKE_LOG": self.log.as_posix(), "FAKE_STATE": self.state.as_posix(), **fake}

    def run_script(self, script: str, *, env_text: str | None = None, db_up: bool = False, app_up: bool = False, backup_fail: bool = False,
                   backup_silent: bool = False, shell: str | None = None, **fake: str):
        environ = self.fake_environ(FAKE_DB_UP="1" if db_up else "", FAKE_APP_UP="1" if app_up else "",
                                    FAKE_BACKUP_FAIL="1" if backup_fail else "", FAKE_BACKUP_SILENT="1" if backup_silent else "", **fake)
        self.log.write_text("", encoding="utf-8")
        for left_over in self.state.iterdir():
            left_over.unlink()
        # The way ssh sends it: the server's shell gets the packed form of a long script.
        done = subprocess.run([shell or _SH, "-c", npdev_vps.wire_command(script)], input=npdev_vps.build_bundle(self.app, env_text),
                              env=environ, capture_output=True, timeout=60)
        return done, done.stdout.decode("utf-8", "replace"), done.stderr.decode("utf-8", "replace"), self.log.read_text(encoding="utf-8").splitlines()

    def env_keys(self) -> list[str]:
        return re.findall(r"(?m)^NPDEV_AUTH_MFA_SECRET_KEY=(\S+)$", (self.server / ".env").read_text(encoding="utf-8"))


@_NEEDS_SH
class RemoteScriptOnARealShellTest(_RealShellCase):
    """Runs the generated script with a real sh and the fakes above: the order, the stdin guard and the key rules are
    proved by what the shell did, not by what the string contains."""

    def test_a_redeploy_dumps_first_keeps_the_running_image_then_replaces(self) -> None:
        self.seed_server()
        script = npdev_vps.remote_script("shop", ["proxy"], backup_service=True)
        done, out, err, log = self.run_script(script, db_up=True, app_up=True)
        self.assertEqual(done.returncode, 0, err)
        self.assertEqual(log[0], "docker compose ps -q database")
        self.assertIn("backup.sh ran; the new Dockerfile is absent", log, "the dump ran while the old version was still in place")
        self.assertIn("docker tag sha256:0123abc npdev-rollback-shop:previous", log)
        self.assertTrue((self.server / "Dockerfile").is_file(), "then the bundle was unpacked: the docker calls did not eat its stream")
        self.assertLess(log.index("backup.sh ran; the new Dockerfile is absent"), log.index("docker tag sha256:0123abc npdev-rollback-shop:previous"))
        self.assertLess(log.index("docker tag sha256:0123abc npdev-rollback-shop:previous"), log.index("docker compose --profile proxy up -d --build"))
        self.assertIn("docker compose --profile backup up -d backup", log)
        self.assertIn("Pre-deploy backup", out)
        self.assertIn("docker tag npdev-rollback-shop:previous shop-app", out, "the way back is printed with the image's own name")

    def test_a_failed_dump_stops_the_deploy_with_nothing_replaced(self) -> None:
        self.seed_server()
        done, out, err, log = self.run_script(npdev_vps.remote_script("shop", ["proxy"], backup_service=True), db_up=True, app_up=True, backup_fail=True)
        self.assertNotEqual(done.returncode, 0)
        self.assertIn("Pre-deploy backup FAILED", err)
        self.assertFalse((self.server / "Dockerfile").exists(), "the old version is untouched")
        self.assertFalse([line for line in log if "up -d" in line or "docker tag" in line], log)

    def dumps(self, folder: str) -> list[str]:
        return sorted(p.name for p in (self.server / folder).iterdir() if p.is_file())

    def redeploy(self, **kwargs):
        return self.run_script(npdev_vps.remote_script("shop", ["proxy"], backup_service=True), db_up=True, app_up=True, **kwargs)

    def test_the_pre_deploy_dump_is_kept_apart_from_the_nightly_ones_and_from_other_users(self) -> None:
        self.seed_server()
        self.put(self.server / "backups" / "npdev-nightly.sql", "n")
        done, out, err, log = self.redeploy()
        self.assertEqual(done.returncode, 0, err)
        self.assertEqual(self.dumps("backups"), ["npdev-nightly.sql"], "nothing new where the sidecar counts its 14")
        self.assertEqual(self.dumps("backups/pre-deploy"), ["npdev-new.sql"])
        self.assertIn("Pre-deploy dump moved to backups/pre-deploy/", out)
        self.assertIn("restore the dump in backups/pre-deploy/", out)
        self.assertTrue([line for line in log if re.fullmatch(r"umask 0?077", line)], log)
        if os.name == "posix":
            self.assertEqual((self.server / "backups" / "pre-deploy").stat().st_mode & 0o777, 0o700)
            self.assertEqual((self.server / "backups" / "pre-deploy" / "npdev-new.sql").stat().st_mode & 0o077, 0)

    def test_pre_deploy_dumps_have_their_own_retention_and_never_touch_the_nightly_ones(self) -> None:
        self.seed_server()
        nightly = [f"npdev-nightly-{n:02d}.sql" for n in range(14)]
        for name in nightly:
            self.put(self.server / "backups" / name, "n")
        for n in range(12):                                      # 00 is the oldest
            old = self.server / "backups" / "pre-deploy" / f"npdev-old-{n:02d}.sql"
            self.put(old, "o")
            os.utime(old, (1_000_000 + n * 100, 1_000_000 + n * 100))
        done, out, err, _ = self.redeploy()
        self.assertEqual(done.returncode, 0, err)
        self.assertEqual(self.dumps("backups"), nightly)
        self.assertEqual(npdev_vps.PRE_DEPLOY_KEEP, 10)
        self.assertEqual(self.dumps("backups/pre-deploy"),
                         sorted(["npdev-new.sql"] + [f"npdev-old-{n:02d}.sql" for n in range(3, 12)]))

    def test_a_failed_dump_leaves_no_file_that_counts_as_a_restore_point(self) -> None:
        self.seed_server()
        self.put(self.server / "backups" / "npdev-nightly.sql", "n")
        done, out, err, _ = self.redeploy(backup_fail=True)
        self.assertNotEqual(done.returncode, 0)
        self.assertEqual(self.dumps("backups"), ["npdev-new.sql.failed", "npdev-nightly.sql"])

    def test_a_backup_script_that_names_no_file_leaves_it_where_it_is_and_the_deploy_goes_on(self) -> None:
        self.seed_server()
        done, out, err, _ = self.redeploy(backup_silent=True)
        self.assertEqual(done.returncode, 0, err)
        self.assertIn("did not name the file it wrote", err)
        self.assertEqual(self.dumps("backups"), ["npdev-new.sql"])

    def test_a_first_deploy_has_nothing_to_dump_and_no_image_to_keep(self) -> None:
        env_text = npdev_vps.first_env(self.app, public_host=None, acme_email=None)
        done, out, err, log = self.run_script(npdev_vps.remote_script("shop", ["proxy"], backup_service=True), env_text=env_text)
        self.assertEqual(done.returncode, 0, err)
        self.assertFalse([line for line in log if "backup.sh" in line or line.endswith("npdev-rollback-shop:previous")])
        self.assertIn("docker compose --profile proxy up -d --build", log)
        self.assertEqual(len(self.env_keys()), 1, "the key first_env made is kept; the server adds no second one")
        self.assertNotIn("Generated NPDEV_AUTH_MFA_SECRET_KEY", out)

    def test_the_database_being_down_skips_the_dump_but_not_the_deploy(self) -> None:
        self.seed_server()
        done, out, err, log = self.run_script(npdev_vps.remote_script("shop", ["proxy"], backup_service=True), db_up=False, app_up=False)
        self.assertEqual(done.returncode, 0, err)
        self.assertFalse([line for line in log if "backup.sh" in line])

    def test_a_h2_app_is_not_dumped_but_keeps_its_image(self) -> None:
        self.seed_server()
        done, out, err, log = self.run_script(npdev_vps.remote_script("shop", ["proxy"]), db_up=True, app_up=True)
        self.assertEqual(done.returncode, 0, err)
        self.assertFalse([line for line in log if "backup.sh" in line])
        self.assertIn("docker tag sha256:0123abc npdev-rollback-shop:previous", log)

    def test_an_older_server_env_without_the_key_gets_one_made_on_the_server_and_it_stays_put(self) -> None:
        self.seed_server(env="DB_PASSWORD=x\nNPDEV_AUTH_APIKEYS=k=prod:deploy:ADMIN")      # no trailing newline, like a hand-edited file
        script = npdev_vps.remote_script("shop", ["proxy"])
        done, out, err, _ = self.run_script(script)
        self.assertEqual(done.returncode, 0, err)
        keys = self.env_keys()
        self.assertEqual(len(keys), 1)
        self.assertTrue(npdev_vps.is_mfa_secret_key(keys[0]), keys)
        self.assertIn("DB_PASSWORD=x\nNPDEV_AUTH_APIKEYS=k=prod:deploy:ADMIN\n", (self.server / ".env").read_text(encoding="utf-8"))
        self.assertIn("Generated NPDEV_AUTH_MFA_SECRET_KEY", out)
        self.assertNotIn(keys[0], out + err, "the value is never printed")
        for _ in range(2):                                    # redeploys: never regenerated
            done, out, err, _ = self.run_script(script)
            self.assertEqual(done.returncode, 0, err)
            self.assertEqual(self.env_keys(), keys)
            self.assertNotIn("Generated NPDEV_AUTH_MFA_SECRET_KEY", out)

    def test_an_empty_key_line_is_replaced_not_duplicated(self) -> None:
        self.seed_server(env="DB_PASSWORD=x\nNPDEV_AUTH_MFA_SECRET_KEY=\n")
        done, out, err, _ = self.run_script(npdev_vps.remote_script("shop", ["proxy"]))
        self.assertEqual(done.returncode, 0, err)
        self.assertEqual(len(re.findall(r"(?m)^NPDEV_AUTH_MFA_SECRET_KEY=", (self.server / ".env").read_text(encoding="utf-8"))), 1)
        self.assertTrue(npdev_vps.is_mfa_secret_key(self.env_keys()[0]))

    def test_the_compose_override_hands_the_key_to_the_app_and_is_kept_up_to_date(self) -> None:
        self.seed_server()
        done, out, err, _ = self.run_script(npdev_vps.remote_script("shop", ["proxy"]))
        self.assertEqual(done.returncode, 0, err)
        override = (self.server / "docker-compose.override.yml").read_text(encoding="utf-8")
        self.assertIn("managed by npdev host deploy", override)
        self.assertIn("services:\n  app:\n    environment:\n      NPDEV_AUTH_MFA_SECRET_KEY: ${NPDEV_AUTH_MFA_SECRET_KEY:-}\n", override)
        self.assertNotIn(self.env_keys()[0], override, "the file names the variable; the value stays in .env")

    def test_a_compose_override_the_person_wrote_is_never_overwritten(self) -> None:
        mine = "services:\n  app:\n    environment:\n      MY_FLAG: \"1\"\n"
        self.seed_server(override=mine)
        done, out, err, _ = self.run_script(npdev_vps.remote_script("shop", ["proxy"]))
        self.assertEqual(done.returncode, 0, err)
        self.assertEqual((self.server / "docker-compose.override.yml").read_text(encoding="utf-8"), mine)
        self.assertIn("WARNING: docker-compose.override.yml is yours", out)
        # once the person has added the variable, no warning
        mine2 = mine + "      NPDEV_AUTH_MFA_SECRET_KEY: ${NPDEV_AUTH_MFA_SECRET_KEY:-}\n"
        self.put(self.server / "docker-compose.override.yml", mine2)
        done, out, err, _ = self.run_script(npdev_vps.remote_script("shop", ["proxy"]))
        self.assertEqual(done.returncode, 0, err)
        self.assertEqual((self.server / "docker-compose.override.yml").read_text(encoding="utf-8"), mine2)
        self.assertNotIn("WARNING", out)


@_NEEDS_SH
class HealthGateOnARealShellTest(_RealShellCase):
    """A new version that never turns healthy is taken back out: the same real sh and fake docker, with the health
    answers scripted. `health_timeout=0` means one question and no waiting."""

    UP = "docker compose --profile proxy up -d --build"
    BACK = "docker compose up -d --no-build --no-deps --force-recreate app"
    TAG = "docker tag npdev-rollback-shop:previous shop-app"
    OLD_COMPOSE = "services: {}\n# the version that was running\n"

    def seed_running_app(self) -> None:
        self.seed_server()
        self.put(self.server / "docker-compose.yml", self.OLD_COMPOSE)

    def gated(self, *, backup_service: bool = True, timeout: int = 0, db_up: bool = True, app_up: bool = True, **fake: str):
        script = npdev_vps.remote_script("shop", ["proxy"], backup_service=backup_service, health_timeout=timeout)
        return self.run_script(script, db_up=db_up, app_up=app_up, **fake)

    def compose(self, name: str = "docker-compose.yml") -> str:
        return (self.server / name).read_text(encoding="utf-8")

    def kept_logs(self) -> list[Path]:
        folder = self.server / "deploy-failed"
        return sorted(folder.glob("*.log")) if folder.is_dir() else []

    def test_a_healthy_redeploy_changes_nothing_else(self) -> None:
        self.seed_running_app()
        done, out, err, log = self.gated()
        self.assertEqual(done.returncode, 0, err)
        self.assertIn("The new version is healthy.", out)
        self.assertNotIn(self.BACK, log)
        self.assertEqual(self.kept_logs(), [])
        self.assertEqual(self.compose(), "services: {}\n", "the new compose file stays")
        self.assertIn("docker compose --profile backup up -d backup", log)
        self.assertIn("docker tag sha256:0123abc npdev-rollback-shop:healthy", log, "remembered for a later deploy")
        self.assertEqual(self.compose("docker-compose.healthy.yml"), "services: {}\n")

    def test_a_slow_start_is_waited_for(self) -> None:
        self.seed_running_app()
        done, out, err, log = self.gated(timeout=30, FAKE_STARTING_TIMES="3")
        self.assertEqual(done.returncode, 0, err)
        # one question before anything is replaced, then the three "starting" answers and the healthy one
        self.assertEqual(len([line for line in log if "State.Health" in line]), 5, log)
        self.assertNotIn(self.BACK, log)

    def test_an_unhealthy_redeploy_puts_the_previous_image_back_and_leaves_the_database_alone(self) -> None:
        self.seed_running_app()
        done, out, err, log = self.gated(FAKE_NEW_HEALTH="unhealthy")
        self.assertNotEqual(done.returncode, 0)
        # the new version's log is taken before its container is replaced; then the image goes back, only the app
        saved = log.index("docker compose logs --no-color app")
        self.assertLess(log.index(self.UP), saved)
        self.assertLess(saved, log.index(self.TAG))
        self.assertLess(log.index(self.TAG), log.index(self.BACK))
        self.assertEqual(self.compose(), self.OLD_COMPOSE, "the previous compose file too")
        self.assertEqual(self.compose("docker-compose.failed.yml"), "services: {}\n")
        [kept] = self.kept_logs()
        self.assertIn("app log of the new version: boom", kept.read_text(encoding="utf-8"))
        for wanted in ("did not become healthy", "previous version was put back and is healthy again",
                       f"deploy-failed/{kept.name}", "did not touch the database", "backups/pre-deploy/npdev-new.sql",
                       "bash deploy/restore.sh backups/pre-deploy/npdev-new.sql --yes && docker compose restart app"):
            self.assertIn(wanted, err[-1200:], "inside the part of stderr the CLI shows")
        self.assertFalse([line for line in log if "restore" in line or (" database" in line and "ps -q" not in line)], log)
        self.assertNotIn("docker compose --profile backup up -d backup", log, "a failed deploy starts nothing else")
        self.assertNotIn("The new version is healthy", out)
        if os.name == "posix":
            self.assertEqual(kept.stat().st_mode & 0o077, 0, "logs may hold data: owner only")

    def test_a_previous_version_that_does_not_come_back_is_said_so(self) -> None:
        self.seed_running_app()
        done, out, err, log = self.gated(FAKE_NEW_HEALTH="unhealthy", FAKE_OLD_HEALTH="unhealthy")
        self.assertNotEqual(done.returncode, 0)
        self.assertIn("put back but is NOT healthy either", err)
        self.assertIn("bash deploy/restore.sh backups/pre-deploy/npdev-new.sql --yes", err)

    def test_a_rollback_that_fails_gives_the_commands_to_do_it_by_hand(self) -> None:
        self.seed_running_app()
        done, out, err, log = self.gated(FAKE_NEW_HEALTH="starting", FAKE_ROLLBACK_FAIL="1")
        self.assertNotEqual(done.returncode, 0)
        self.assertIn("putting the previous version back FAILED", err)
        self.assertIn("docker tag npdev-rollback-shop:previous shop-app && docker compose up -d --no-build app", err)

    def test_a_first_deploy_that_never_turns_healthy_says_there_is_nothing_to_go_back_to(self) -> None:
        env_text = npdev_vps.first_env(self.app, public_host=None, acme_email=None)
        script = npdev_vps.remote_script("shop", ["proxy"], backup_service=True, health_timeout=0)
        done, out, err, log = self.run_script(script, env_text=env_text, FAKE_NEW_HEALTH="unhealthy")
        self.assertNotEqual(done.returncode, 0)
        self.assertIn("first deploy, so there is no previous version to go back to", err)
        self.assertNotIn("restore", err, "there was no data before it")
        self.assertFalse([line for line in log if line.startswith("docker tag") or line == self.BACK], log)
        self.assertEqual(len(self.kept_logs()), 1)

    def test_a_server_with_files_but_no_app_container_has_nothing_to_go_back_to(self) -> None:
        self.seed_running_app()
        done, out, err, log = self.gated(db_up=False, app_up=False, FAKE_NEW_HEALTH="unhealthy")
        self.assertNotEqual(done.returncode, 0)
        self.assertIn("no previous app image was found", err)
        self.assertIn("no dump was taken before this deploy", err)
        self.assertNotIn(self.BACK, log)

    def test_a_build_that_fails_leaves_the_running_version_alone(self) -> None:
        self.seed_running_app()
        done, out, err, log = self.gated(FAKE_BUILD_FAIL="1")
        self.assertNotEqual(done.returncode, 0)
        self.assertIn("was not replaced and is still running", err)
        self.assertEqual(self.compose(), self.OLD_COMPOSE, "so the next deploy keeps the right file as the previous one")
        self.assertNotIn(self.BACK, log)
        self.assertFalse([line for line in log[log.index(self.UP):] if "State.Health" in line],
                         "after a failed build the old container's health proves nothing")

    def test_a_failed_up_that_replaced_the_container_is_health_checked_like_any_other(self) -> None:
        self.seed_running_app()
        done, out, err, log = self.gated(FAKE_UP_FAIL="1", FAKE_NEW_HEALTH="unhealthy")
        self.assertNotEqual(done.returncode, 0)
        self.assertIn(self.BACK, log)
        self.seed_running_app()
        done, out, err, log = self.gated(FAKE_UP_FAIL="1")
        self.assertNotEqual(done.returncode, 0, "compose reported an error even though the app answers")
        self.assertIn("another part of the stack did not start", err)
        self.assertNotIn(self.BACK, log)

    def test_an_app_without_its_own_dump_is_told_so(self) -> None:
        self.seed_running_app()
        done, out, err, log = self.gated(backup_service=False, FAKE_NEW_HEALTH="unhealthy")
        self.assertNotEqual(done.returncode, 0)
        self.assertIn(self.BACK, log)
        self.assertIn("There is no pre-deploy dump", err)
        self.assertNotIn("restore.sh", err)

    def test_a_container_without_a_healthcheck_is_not_rolled_back_but_is_said_so(self) -> None:
        self.seed_running_app()
        done, out, err, log = self.gated(FAKE_NEW_HEALTH="no-healthcheck-running")
        self.assertEqual(done.returncode, 0, err)
        self.assertIn("no healthcheck", err)
        self.assertNotIn(self.BACK, log)

    def test_a_second_bad_deploy_goes_back_to_the_last_version_that_came_up_healthy(self) -> None:
        self.seed_running_app()
        self.put(self.server / "docker-compose.healthy.yml", "services: {}\n# the last healthy one\n")
        done, out, err, log = self.gated(FAKE_BEFORE_HEALTH="unhealthy", FAKE_HAS_HEALTHY="1", FAKE_NEW_HEALTH="unhealthy")
        self.assertNotEqual(done.returncode, 0)
        self.assertNotIn("docker tag sha256:0123abc npdev-rollback-shop:previous", log, "the broken image is not tagged")
        self.assertIn("docker tag npdev-rollback-shop:healthy npdev-rollback-shop:previous", log)
        self.assertIn("a rollback goes to the last version that came up healthy", out)
        self.assertIn(self.TAG, log)
        self.assertNotIn("docker tag sha256:0123abc npdev-rollback-shop:healthy", log)
        self.assertEqual(self.compose(), "services: {}\n# the last healthy one\n")

    def test_an_unhealthy_app_with_no_healthy_version_recorded_goes_back_to_what_was_running(self) -> None:
        self.seed_running_app()
        done, out, err, log = self.gated(FAKE_BEFORE_HEALTH="unhealthy", FAKE_NEW_HEALTH="unhealthy")
        self.assertNotEqual(done.returncode, 0)
        self.assertIn("docker tag sha256:0123abc npdev-rollback-shop:previous", log)
        self.assertIn(self.BACK, log)
        self.assertEqual(self.compose(), self.OLD_COMPOSE)

    def test_a_script_that_does_not_unpack_fails_and_runs_nothing(self) -> None:
        wire = npdev_vps.wire_command(npdev_vps.remote_script("shop", ["proxy"], backup_service=True))
        start = wire.index("echo ") + len("echo ")
        broken = wire[:start] + wire[start + 40:]  # the start of the packed text is lost, so it is not gzip any more
        self.seed_running_app()
        self.log.write_text("", encoding="utf-8")
        done = subprocess.run([_SH, "-c", broken], input=b"", env=self.fake_environ(), capture_output=True, timeout=60)
        self.assertNotEqual(done.returncode, 0)
        self.assertIn(b"nothing was run", done.stderr)
        self.assertEqual(self.log.read_text(encoding="utf-8"), "")

    def test_only_the_newest_failed_logs_are_kept(self) -> None:
        self.seed_running_app()
        for n in range(12):
            old = self.server / "deploy-failed" / f"app-old-{n:02d}.log"
            self.put(old, "o")
            os.utime(old, (1_000_000 + n * 100, 1_000_000 + n * 100))
        done, out, err, _ = self.gated(FAKE_NEW_HEALTH="unhealthy")
        self.assertNotEqual(done.returncode, 0)
        names = [p.name for p in self.kept_logs()]
        self.assertEqual(len(names), npdev_vps.FAILED_LOGS_KEEP, names)
        self.assertNotIn("app-old-02.log", names)
        self.assertIn("app-old-03.log", names)

    @unittest.skipUnless(shutil.which("dash"), "no dash on PATH")
    def test_the_rollback_runs_the_same_under_dash(self) -> None:
        self.seed_running_app()
        script = npdev_vps.remote_script("shop", ["proxy"], backup_service=True, health_timeout=0)
        done, out, err, log = self.run_script(script, db_up=True, app_up=True, shell=shutil.which("dash"), FAKE_NEW_HEALTH="unhealthy")
        self.assertEqual(done.returncode, 1, err)
        self.assertIn("put back and is healthy again", err)

    def test_the_cli_exits_non_zero_and_shows_what_happened(self) -> None:
        self.seed_running_app()

        def fake_ssh(host, script, *, stdin=None, dry_run=False):
            if script.startswith("test -f"):
                return mock.Mock(returncode=0, stdout=b"yes", stderr=b"")
            return subprocess.run([_SH, "-c", npdev_vps.wire_command(script)], input=stdin,
                                  env=self.fake_environ(FAKE_DB_UP="1", FAKE_APP_UP="1", FAKE_NEW_HEALTH="unhealthy"),
                                  capture_output=True, timeout=60)
        self.log.write_text("", encoding="utf-8")
        out, err = io.StringIO(), io.StringIO()
        with mock.patch("shutil.which", return_value="ssh"), mock.patch.object(npdev_vps, "ssh", fake_ssh), \
                mock.patch.dict(os.environ, {npdev_vps.HEALTH_TIMEOUT_ENV: "1"}), \
                contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = npdev_cli.main(["host", "deploy", "--app", str(self.app), "--ssh", "u@h"])
        self.assertEqual(code, 1)
        self.assertIn("the previous version was put back and is healthy again", err.getvalue())
        self.assertIn("bash deploy/restore.sh backups/pre-deploy/npdev-new.sql", err.getvalue())


class HealthTimeoutTest(unittest.TestCase):
    def test_the_default_the_override_and_its_limits(self) -> None:
        self.assertEqual(npdev_vps.health_timeout_seconds({}), 300)
        self.assertEqual(npdev_vps.health_timeout_seconds({npdev_vps.HEALTH_TIMEOUT_ENV: " 90 "}), 90)
        self.assertEqual(npdev_vps.health_timeout_seconds({npdev_vps.HEALTH_TIMEOUT_ENV: "99999"}), 600)
        for bad in ("soon", "0", "-5", "1.5"):
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                self.assertEqual(npdev_vps.health_timeout_seconds({npdev_vps.HEALTH_TIMEOUT_ENV: bad}), 300, bad)
            self.assertIn("not a number of seconds", err.getvalue())

    def test_the_wait_is_bounded_in_the_script(self) -> None:
        self.assertIn("wait_s=45; ", npdev_vps.remote_script("shop", ["proxy"], health_timeout=45))
        script = npdev_vps.remote_script("shop", ["proxy"], backup_service=True)
        self.assertLess(script.index("up -d --build"), script.index("wait_s="))
        self.assertLess(script.index("wait_s="), script.index("--profile backup up -d backup"))
        # the fake docker does not read the templates: a brace lost to Python formatting would only show on a server
        for template in ("'{{.Image}}'", "'{{.Config.Image}}'", "'{{.State.Running}}'",
                         "'{{if .State.Health}}{{.State.Health.Status}}{{else}}no-healthcheck-{{.State.Status}}{{end}}'"):
            self.assertIn(template, script)


class HostDeployDryRunTest(unittest.TestCase):
    def _run(self, argv: list[str]) -> tuple[int, str, str]:
        out, err = io.StringIO(), io.StringIO()
        with mock.patch("subprocess.run", side_effect=AssertionError("ssh must not be spawned")), \
                contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = npdev_cli.main(argv)
        return code, out.getvalue(), err.getvalue()

    def test_dry_run_lists_files_and_ssh_command_and_touches_nothing(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app = _fake_app(Path(tmp))
            code, out, _ = self._run(["host", "deploy", "--app", str(app), "--ssh", "u@h", "--domain", "app.example.com",
                                      "--acme-email", "me@example.com", "--dry-run"])
            self.assertEqual(code, 0)
            self.assertIn("build/libs/FinalExec-0.1.0.jar", out)
            self.assertIn("npdev-generated/  (1 files)", out)
            self.assertIn("ssh -o BatchMode=yes u@h", out)
            self.assertIn("--profile backup up -d backup", out)  # Postgres gets the sidecar
            self.assertNotIn("data/db.mv.db", out)
            self.assertNotIn("secrets/", out)
            self.assertNotIn("api-key.env", out)
            self.assertFalse((app / "secrets" / "deploy-u_h.env").exists())

    def _fake_ssh(self, has_env: bool):
        calls = []

        def fake_run(command, input=None, capture_output=False, timeout=None):
            calls.append((command, input))
            if "test -f" in command[-1]:
                return mock.Mock(returncode=0, stdout=b"yes" if has_env else b"no", stderr=b"")
            return mock.Mock(returncode=0, stdout=b"app running", stderr=b"")
        return calls, fake_run

    def test_real_run_creates_env_once_and_never_prints_secrets(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app = _fake_app(Path(tmp))
            calls, fake_run = self._fake_ssh(has_env=False)
            out, err = io.StringIO(), io.StringIO()
            with mock.patch("shutil.which", return_value="ssh"), mock.patch("subprocess.run", side_effect=fake_run), \
                    mock.patch.object(npdev_cli.os, "chmod", wraps=os.chmod) as chmod, \
                    contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                code = npdev_cli.main(["host", "deploy", "--app", str(app), "--ssh", "u@h"])
            self.assertEqual(code, 0, err.getvalue())
            self.assertEqual(len(calls), 2)
            self.assertIn(mock.call(app.resolve() / "secrets" / "deploy-u_h.env", 0o600),
                          [mock.call(Path(c.args[0]).resolve(), c.args[1]) for c in chmod.call_args_list])
            with tarfile.open(fileobj=io.BytesIO(calls[1][1]), mode="r:gz") as tar:
                self.assertIn(".env", tar.getnames())
                env_text = tar.extractfile(".env").read().decode()
            local = app / "secrets" / "deploy-u_h.env"
            self.assertEqual(local.read_text(encoding="utf-8"), env_text)
            if os.name == "posix":
                self.assertEqual(local.stat().st_mode & 0o777, 0o600, "API key, database password and MFA key: owner only")
            password = re.search(r"(?m)^DB_PASSWORD=(\S+)$", env_text).group(1)
            self.assertNotIn(password, out.getvalue() + err.getvalue())
            self.assertIn(str(local), out.getvalue())
            mfa = re.search(r"(?m)^NPDEV_AUTH_MFA_SECRET_KEY=(\S+)$", env_text).group(1)
            self.assertTrue(npdev_vps.is_mfa_secret_key(mfa))
            self.assertNotIn(mfa, out.getvalue() + err.getvalue() + _remote_text(calls[1][0][-1]),
                             "the key is in the .env only, not on the ssh command line")

    def test_sqlserver_apps_get_the_backup_sidecar_and_the_pre_deploy_dump(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app = _fake_app(Path(tmp), engine="SqlServer")
            code, out, _ = self._run(["host", "deploy", "--app", str(app), "--ssh", "u@h", "--dry-run"])
            self.assertEqual(code, 0)
            self.assertIn("--profile backup up -d backup", out)
            self.assertIn("bash deploy/backup.sh", out)

    def test_a_real_run_sends_the_guarded_script_not_a_bare_up(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app = _fake_app(Path(tmp))
            calls, fake_run = self._fake_ssh(has_env=True)
            with mock.patch("shutil.which", return_value="ssh"), mock.patch("subprocess.run", side_effect=fake_run), \
                    contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                code = npdev_cli.main(["host", "deploy", "--app", str(app), "--ssh", "u@h"])
            self.assertEqual(code, 0)
            self.assertLess(len(calls[1][0][-1]), 8192, "Git for Windows' ssh cuts a longer command line")
            script = _remote_text(calls[1][0][-1])
            self.assertLess(script.index("bash deploy/backup.sh"), script.index("tar -xzf -"), "dump first, replace after")
            self.assertLess(script.index("tar -xzf -"), script.index("up -d --build"))

    def test_existing_server_env_is_never_overwritten(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app = _fake_app(Path(tmp))
            calls, fake_run = self._fake_ssh(has_env=True)
            out, err = io.StringIO(), io.StringIO()
            with mock.patch("shutil.which", return_value="ssh"), mock.patch("subprocess.run", side_effect=fake_run),                     contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                code = npdev_cli.main(["host", "deploy", "--app", str(app), "--ssh", "u@h"])
            self.assertEqual(code, 0, err.getvalue())
            with tarfile.open(fileobj=io.BytesIO(calls[1][1]), mode="r:gz") as tar:
                self.assertNotIn(".env", tar.getnames())
            self.assertFalse((app / "secrets" / "deploy-u_h.env").exists())

    def test_h2_apps_get_no_backup_sidecar(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app = _fake_app(Path(tmp), engine="H2Local")
            code, out, _ = self._run(["host", "deploy", "--app", str(app), "--ssh", "u@h", "--dry-run"])
            self.assertEqual(code, 0)
            self.assertNotIn("--profile backup", out)

    def test_domain_without_email_is_refused(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app = _fake_app(Path(tmp))
            code, _, err = self._run(["host", "deploy", "--app", str(app), "--ssh", "u@h", "--domain", "a.example.com", "--dry-run"])
            self.assertNotEqual(code, 0)
            self.assertIn("--acme-email", err)

    def test_unbuilt_app_is_refused(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            app = _fake_app(Path(tmp))
            for jar in (app / "build" / "libs").glob("*.jar"):
                jar.unlink()
            code, _, err = self._run(["host", "deploy", "--app", str(app), "--ssh", "u@h", "--dry-run"])
            self.assertNotEqual(code, 0)
            # The hint names the build script of the OS running the CLI (a .ps1 is useless on Linux).
            self.assertIn("Build-FinalApp.ps1" if os.name == "nt" else "build-final-app.sh", err)


if __name__ == "__main__":
    unittest.main()
