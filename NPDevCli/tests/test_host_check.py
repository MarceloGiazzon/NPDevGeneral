"""Tests for npdev_host.run_checks -- the 13-check catalogue (NPDEV_HOST plan, H5, plus secrets-not-in-git).

One case per check id: a fixture that is wrong must report `fix` (or `warn` for the two checks
that are not machine-fixable), and a fixture that is right must report `ok`. Reuses
npdev_monitor.probe_app for liveness -- a couple of checks (app-running, db-reachable,
schema-current) need a real listening socket to exercise their `ok` branch, so those spin up a
tiny local HTTP/TCP server for the duration of one test rather than mocking probe_app's internals.
"""

from __future__ import annotations

import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import unittest
from contextlib import closing
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402
import npdev_host  # noqa: E402


def _write_json(path: Path, data: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data), encoding="utf-8")


def _write_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def _free_tcp_port() -> int:
    with closing(socket.socket(socket.AF_INET, socket.SOCK_STREAM)) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class _HealthServer:
    """A real, minimal /actuator/health responder -- so app-running/schema-current's `ok` branch
    is exercised against genuine liveness, not a mocked probe."""

    def __enter__(self):
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):  # noqa: N802 -- BaseHTTPRequestHandler's own naming
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(b'{"status":"UP"}')

            def log_message(self, *a):
                pass

        self._server = HTTPServer(("127.0.0.1", 0), Handler)
        outer.port = self._server.server_address[1]
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()
        return self

    def __exit__(self, *exc):
        self._server.shutdown()
        self._server.server_close()
        return False


def _app(tmp: str, *, engine="H2Server", server_port=None, physical=True,
         db_host=None, db_port=None) -> Path:
    app_dir = Path(tmp)
    _write_json(app_dir / "_ops" / "resolved-db-plan.json", {
        "appId": "myapp",
        "engine": engine,
        "serverPort": server_port or _free_tcp_port(),
        "resolvedDatabaseName": "npdev_myapp",
        "physicalDatabase": physical,
        "host": db_host,
        "hostPort": db_port,
    })
    return app_dir


def _local_plan(*, target=None, reachable_kind="nobody", provider=None,
                survives_restart=True, engine="H2Server") -> dict:
    return {
        "schemaVersion": "npdev-host-plan.v1", "appId": "myapp", "rung": 0, "target": target,
        "runsOn": {"kind": "this-machine", "port": 8080},
        "dataLivesOn": {"kind": "this-machine", "engine": engine,
                        "survivesRestart": survives_restart, "survivesThisMachineDying": False},
        "reachableBy": {"kind": reachable_kind, "provider": provider},
        "authMode": "apikey",
    }


def _findings_by_id(findings: list[dict]) -> dict:
    return {f["id"]: f for f in findings}


class AppRunningTest(unittest.TestCase):

    def test_fix_when_nothing_is_listening(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)  # port 1: never listening in a test sandbox
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan()))
            self.assertEqual(findings["app-running"]["status"], "fix")

    def test_the_fix_names_the_start_script_of_the_os_running_the_cli(self):
        # The .ps1 on Windows, its .sh twin elsewhere (npdev_monitor.ops_script_hint); never the wrong one.
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            detail = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan()))["app-running"]["detail"]
        expected, wrong = (("_ops/Start-App.ps1", "start-app.sh") if os.name == "nt"
                           else ("_ops/start-app.sh", "Start-App.ps1"))
        self.assertIn(f"`{expected}`", detail)
        self.assertNotIn(wrong, detail)

    def test_ok_when_health_endpoint_answers_up(self):
        with _HealthServer() as server, tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=server.port)
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan()))
            self.assertEqual(findings["app-running"]["status"], "ok")


class AuthFailClosedTest(unittest.TestCase):

    def test_fix_when_no_key_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan()))
            self.assertEqual(findings["auth-fail-closed"]["status"], "fix")
            self.assertTrue(findings["auth-fail-closed"]["fixable"])

    def test_fix_when_only_the_known_default_key_is_present(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            _write_text(app_dir / "secrets" / "api-key.env", "NPDEV_AUTH_APIKEYS=key=t:a:dev-key\n")
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan()))
            self.assertEqual(findings["auth-fail-closed"]["status"], "fix")

    def test_fix_when_only_a_placeholder_key_is_present(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            _write_text(app_dir / "secrets" / "api-key.env", "NPDEV_AUTH_APIKEYS=change-me=prod:deploy:ADMIN\n")
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan()))
            self.assertEqual(findings["auth-fail-closed"]["status"], "fix")

    def test_ok_when_a_real_key_is_present(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            _write_text(app_dir / "secrets" / "api-key.env",
                        "NPDEV_AUTH_APIKEYS=key=tenant:actor:ADMIN\n")
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan()))
            self.assertEqual(findings["auth-fail-closed"]["status"], "ok")


class SignInModeCheckTest(unittest.TestCase):
    """The answer follows the app's own sign-in mode, not only the key file."""

    def _finding(self, tmp: str, mode: str, *, acknowledged=None, fix=False) -> dict:
        app_dir = _app(tmp, server_port=1)
        _write_text(app_dir / "secrets" / "api-key.env", "NPDEV_AUTH_APIKEYS=key=tenant:actor:ADMIN\n")
        _write_text(app_dir / "npdev-generated" / "src" / "main" / "resources" / "application-npdev-auth.properties",
                    "npdev.auth.enabled=false\n" if mode == "none" else f"npdev.auth.enabled=true\nnpdev.auth.mode={mode}\n")
        if acknowledged is not None:
            _write_json(app_dir / "host.definition.json", {
                "schemaVersion": "npdev-host-definition.v1", "rung": 0, "acknowledged": acknowledged})
        if mode == "jwt":
            (app_dir / "secrets" / "api-key.env").unlink()
        plan = {**_local_plan(), "authMode": mode}
        findings = npdev_host.apply_fixes(app_dir, plan=plan)[1] if fix else npdev_host.run_checks(app_dir, plan=plan)
        return _findings_by_id(findings)["auth-fail-closed"]

    def test_an_app_without_sign_in_is_not_ok_even_with_a_key_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            finding = self._finding(tmp, "none")
            self.assertEqual(finding["status"], "fix")
            self.assertFalse(finding["fixable"])
            self.assertIn("no sign-in", finding["detail"])

    def test_making_a_key_does_not_turn_it_ok(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(self._finding(tmp, "none", fix=True)["status"], "fix")

    def test_the_owner_can_accept_it_in_words(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(self._finding(tmp, "none", acknowledged=["app-has-no-sign-in"])["status"], "warn")

    def test_an_app_with_accounts_needs_no_api_key(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(self._finding(tmp, "jwt")["status"], "ok")


class DbReachableTest(unittest.TestCase):

    def test_ok_when_engine_has_no_physical_database(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, engine="InMemory", physical=False, server_port=1)
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(engine="InMemory")))
            self.assertEqual(findings["db-reachable"]["status"], "ok")

    def test_fix_when_the_database_port_is_unreachable(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, engine="Postgres", server_port=1, db_host="127.0.0.1", db_port=1)
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(engine="Postgres")))
            self.assertEqual(findings["db-reachable"]["status"], "fix")

    def test_ok_when_the_database_port_is_reachable(self):
        with closing(socket.socket(socket.AF_INET, socket.SOCK_STREAM)) as listener:
            listener.bind(("127.0.0.1", 0))
            listener.listen(1)
            db_port = listener.getsockname()[1]
            with tempfile.TemporaryDirectory() as tmp:
                app_dir = _app(tmp, engine="Postgres", server_port=1, db_host="127.0.0.1", db_port=db_port)
                findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(engine="Postgres")))
                self.assertEqual(findings["db-reachable"]["status"], "ok")


class SchemaCurrentTest(unittest.TestCase):

    def test_ok_when_engine_has_no_physical_schema(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, engine="InMemory", physical=False, server_port=1)
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(engine="InMemory")))
            self.assertEqual(findings["schema-current"]["status"], "ok")

    def test_warn_when_the_app_has_never_booted(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, engine="Postgres", server_port=1)
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(engine="Postgres")))
            self.assertEqual(findings["schema-current"]["status"], "warn")

    def test_ok_when_the_app_is_running(self):
        with _HealthServer() as server, tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, engine="Postgres", server_port=server.port)
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(engine="Postgres")))
            self.assertEqual(findings["schema-current"]["status"], "ok")


class ForwardedHeadersTest(unittest.TestCase):

    def test_ok_when_nobody_can_reach_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(reachable_kind="nobody")))
            self.assertEqual(findings["forwarded-headers"]["status"], "ok")

    def test_fix_when_reachable_and_property_missing(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(reachable_kind="tunnel")))
            self.assertEqual(findings["forwarded-headers"]["status"], "fix")

    def test_ok_when_reachable_and_property_present(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            _write_text(app_dir / "src" / "main" / "resources" / "application-prod.properties",
                        "server.forward-headers-strategy=framework\n")
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(reachable_kind="tunnel")))
            self.assertEqual(findings["forwarded-headers"]["status"], "ok")


class HealthDetailsTest(unittest.TestCase):

    def test_fix_when_reachable_and_details_always_shown(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(reachable_kind="tunnel")))
            self.assertEqual(findings["health-details"]["status"], "fix")

    def test_ok_when_reachable_and_when_authorized_set(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            _write_text(app_dir / "src" / "main" / "resources" / "application-prod.properties",
                        "management.endpoint.health.show-details=when-authorized\n")
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(reachable_kind="tunnel")))
            self.assertEqual(findings["health-details"]["status"], "ok")


class PortBindingTest(unittest.TestCase):

    def test_fix_when_port_is_hardcoded(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            _write_text(app_dir / "src" / "main" / "resources" / "application.properties", "server.port=8080\n")
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan()))
            self.assertEqual(findings["port-binding"]["status"], "fix")

    def test_ok_when_port_honours_env(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            _write_text(app_dir / "src" / "main" / "resources" / "application.properties",
                        "server.port=${PORT:${SERVER_PORT:8080}}\n")
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan()))
            self.assertEqual(findings["port-binding"]["status"], "ok")


class MemoryPostureTest(unittest.TestCase):

    def test_ok_when_target_has_no_tight_ceiling(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(target=None)))
            self.assertEqual(findings["memory-posture"]["status"], "ok")

    def test_fix_when_target_is_tight_and_dockerfile_lacks_the_setting(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1, engine="Postgres")
            _write_text(app_dir / "Dockerfile", "FROM eclipse-temurin:21-jre-alpine\n")
            findings = _findings_by_id(
                npdev_host.run_checks(app_dir, plan=_local_plan(target="render-neon", engine="Postgres")))
            self.assertEqual(findings["memory-posture"]["status"], "fix")

    def test_ok_when_target_is_tight_and_dockerfile_has_the_setting(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1, engine="Postgres")
            _write_text(app_dir / "Dockerfile",
                        'ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=65"\n')
            findings = _findings_by_id(
                npdev_host.run_checks(app_dir, plan=_local_plan(target="render-neon", engine="Postgres")))
            self.assertEqual(findings["memory-posture"]["status"], "ok")


class DataDurabilityTest(unittest.TestCase):

    def test_ok_when_data_survives_restart(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            findings = _findings_by_id(
                npdev_host.run_checks(app_dir, plan=_local_plan(survives_restart=True)))
            self.assertEqual(findings["data-durability"]["status"], "ok")

    def test_warn_when_ephemeral_and_unacknowledged(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            findings = _findings_by_id(
                npdev_host.run_checks(app_dir, plan=_local_plan(survives_restart=False)))
            self.assertEqual(findings["data-durability"]["status"], "warn")

    def test_ok_when_ephemeral_and_acknowledged(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            npdev_host.write_definition(app_dir, {
                "schemaVersion": "npdev-host-definition.v1", "rung": 3,
                "acknowledged": ["data-disappears-on-restart"],
            })
            findings = _findings_by_id(
                npdev_host.run_checks(app_dir, plan=_local_plan(survives_restart=False)))
            self.assertEqual(findings["data-durability"]["status"], "ok")


class KeyRetrievableTest(unittest.TestCase):

    def test_ok_when_target_has_persistent_disk(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(target="vps")))
            self.assertEqual(findings["key-retrievable"]["status"], "ok")

    def test_fix_when_no_persistent_disk_and_no_bootstrap_property(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(target="render-h2")))
            self.assertEqual(findings["key-retrievable"]["status"], "fix")

    def test_ok_when_no_persistent_disk_but_bootstrap_hash_set(self):
        import os

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            os.environ["NPDEV_SUPERUSER_BOOTSTRAPKEYHASH"] = "deadbeef"
            try:
                findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(target="render-h2")))
                self.assertEqual(findings["key-retrievable"]["status"], "ok")
            finally:
                del os.environ["NPDEV_SUPERUSER_BOOTSTRAPKEYHASH"]


class EngineMatchesTargetTest(unittest.TestCase):

    def test_ok_when_no_target(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(target=None)))
            self.assertEqual(findings["engine-matches-target"]["status"], "ok")

    def test_fix_when_engine_does_not_match(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1, engine="H2Server")
            findings = _findings_by_id(
                npdev_host.run_checks(app_dir, plan=_local_plan(target="render-neon", engine="H2Server")))
            self.assertEqual(findings["engine-matches-target"]["status"], "fix")

    def test_ok_when_engine_matches(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1, engine="Postgres")
            findings = _findings_by_id(
                npdev_host.run_checks(app_dir, plan=_local_plan(target="render-neon", engine="Postgres")))
            self.assertEqual(findings["engine-matches-target"]["status"], "ok")


class TunnelBinaryTest(unittest.TestCase):

    def test_ok_when_not_using_a_tunnel(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            findings = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan(reachable_kind="nobody")))
            self.assertEqual(findings["tunnel-binary"]["status"], "ok")

    def test_fix_when_tunnel_binary_is_missing(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            findings = _findings_by_id(npdev_host.run_checks(
                app_dir, plan=_local_plan(reachable_kind="tunnel", provider="a-binary-that-does-not-exist")))
            self.assertEqual(findings["tunnel-binary"]["status"], "fix")

    def test_ok_when_tunnel_binary_is_on_path(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            # python itself is always on PATH in this test environment -- stands in for a real
            # tunnel binary just to exercise the "found on PATH" branch.
            findings = _findings_by_id(npdev_host.run_checks(
                app_dir, plan=_local_plan(reachable_kind="tunnel", provider="python")))
            self.assertEqual(findings["tunnel-binary"]["status"], "ok")


# The 14 lines NPDevRuntimeHost/.gitignore had until 2026-12-13: nothing about secrets/, data/, logs/ or .env.
_GITIGNORE_BEFORE_H3 = (".gradle/\n.idea/\nbuild/\nlibs/\nout/\ntarget/\nnpdev-generated/\nnpdev-meta/\n"
                        "runtime-data/\n*.log\n*.tmp\n*.bak\n*.iml\nnpdev-build-info.properties\n")
_REPO_BASED_PLAN = dict(target="render-neon", engine="Postgres")  # rung 3: the host builds from a Git repository
_GIT = shutil.which("git")


def _git(cwd: Path, *args: str) -> str:
    done = subprocess.run(["git", "-C", str(cwd), *args], capture_output=True, check=True)
    return done.stdout.decode("utf-8", errors="replace")


def _add_all_would_take(repo: Path) -> set[str]:
    """What `git add -A` would put into the repository right now, as app-relative paths."""
    out = _git(repo, "ls-files", "-z", "--others", "--exclude-standard")
    return {p for p in out.split("\0") if p}


def _write_secret_files(app_dir: Path) -> None:
    _write_text(app_dir / "secrets" / "api-key.env", "NPDEV_API_KEY=not-a-real-key\n")
    _write_text(app_dir / ".env", "NPDEV_API_KEY=not-a-real-key\n")
    _write_text(app_dir / "SUPER_USER_KEY.txt", "not-a-real-key\n")
    _write_text(app_dir / "_ops" / "SUPER_USER_KEY.txt", "not-a-real-key\n")
    _write_text(app_dir / "data" / "app.mv.db", "db\n")
    _write_text(app_dir / "logs" / "app.log.1", "log\n")
    # templates and code: these must still be added
    _write_text(app_dir / ".env.example", "NPDEV_API_KEY=\n")
    _write_text(app_dir / ".env.render-neon.example", "NPDEV_API_KEY=\n")
    _write_text(app_dir / "README.md", "# app\n")
    _write_text(app_dir / "src" / "Main.java", "class Main {}\n")


_SECRETS = {"secrets/api-key.env", ".env", "SUPER_USER_KEY.txt", "_ops/SUPER_USER_KEY.txt",
            "data/app.mv.db", "logs/app.log.1"}
_KEPT = {".env.example", ".env.render-neon.example", "README.md", "src/Main.java"}


class SecretsNotInGitTest(unittest.TestCase):
    """H-3 (hosting analysis 2026-12-13): the Render and Koyeb manuals make the person turn the
    generated folder into a Git repository, and the .gitignore it carried said nothing about
    secrets/, .env files or the super-user key -- `git add -A` took secrets/api-key.env."""

    def test_runtimehost_gitignore_is_the_twin_of_the_lines_check_fix_writes(self):
        lines = (npdev_host._repo_root() / "NPDevRuntimeHost" / ".gitignore").read_text(encoding="utf-8").splitlines()
        for line in npdev_host._GITIGNORE_SECRET_LINES:
            self.assertIn(line, lines, f"NPDevRuntimeHost/.gitignore lacks {line!r}")
        # git applies the LAST matching pattern: each negation must come after the pattern it carves out
        self.assertLess(lines.index("/.env.*"), lines.index("!/.env.example"))
        self.assertLess(lines.index("/.env.*"), lines.index("!/.env.*.example"))

    @unittest.skipUnless(_GIT, "git is not on PATH")
    def test_runtimehost_gitignore_keeps_every_secret_out_and_every_template_in(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = Path(tmp)
            _git(app_dir, "init", "-q")
            (app_dir / ".gitignore").write_bytes(
                (npdev_host._repo_root() / "NPDevRuntimeHost" / ".gitignore").read_bytes())
            _write_secret_files(app_dir)
            taken = _add_all_would_take(app_dir)
            self.assertEqual(taken & _SECRETS, set(), f"git add -A would take secrets: {taken & _SECRETS}")
            self.assertTrue(_KEPT <= taken, f"templates/code the repository needs are ignored: {_KEPT - taken}")

    @unittest.skipUnless(_GIT, "git is not on PATH")
    def test_the_gitignore_before_h3_took_the_secrets(self):
        """The negative control: the old file really did let `git add -A` take them (red before, green after)."""
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = Path(tmp)
            _git(app_dir, "init", "-q")
            _write_text(app_dir / ".gitignore", _GITIGNORE_BEFORE_H3)
            _write_secret_files(app_dir)
            self.assertIn("secrets/api-key.env", _add_all_would_take(app_dir))

    def test_warns_when_gitignore_lacks_the_lines_and_there_is_no_repository_yet(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            _write_text(app_dir / ".gitignore", _GITIGNORE_BEFORE_H3)
            finding = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan()))["secrets-not-in-git"]
            self.assertEqual(finding["status"], "warn")
            self.assertTrue(finding["fixable"])
            self.assertIn("/secrets/", finding["fix"])

    def test_blocks_when_the_target_builds_from_a_repository(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            _write_text(app_dir / ".gitignore", _GITIGNORE_BEFORE_H3)
            plan = _local_plan(**_REPO_BASED_PLAN)
            finding = _findings_by_id(npdev_host.run_checks(app_dir, plan=plan))["secrets-not-in-git"]
            self.assertEqual(finding["status"], "fix")
            blocking = {f["id"] for f in npdev_host.preflight(app_dir, plan)}
            self.assertIn("secrets-not-in-git", blocking)

    def test_ok_when_the_lines_are_there_anchored_or_not(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            for text in ("\n".join(npdev_host._GITIGNORE_SECRET_LINES) + "\n",
                         "secrets/\ndata/\nlogs/\n.env\n.env.*\n!.env.example\n!.env.*.example\nSUPER_USER_KEY.txt\n"):
                _write_text(app_dir / ".gitignore", text)
                finding = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan()))["secrets-not-in-git"]
                self.assertEqual(finding["status"], "ok", text)

    @unittest.skipUnless(_GIT, "git is not on PATH")
    def test_fix_when_git_would_take_the_secrets_and_the_fix_closes_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            _git(app_dir, "init", "-q")
            _write_text(app_dir / ".gitignore", _GITIGNORE_BEFORE_H3)
            _write_secret_files(app_dir)
            plan = _local_plan()

            finding = _findings_by_id(npdev_host.run_checks(app_dir, plan=plan))["secrets-not-in-git"]
            self.assertEqual(finding["status"], "fix")
            self.assertTrue(finding["fixable"])
            self.assertIn("secrets/api-key.env", finding["detail"])
            self.assertNotIn("not-a-real-key", json.dumps(finding), "a finding names files, never their contents")

            changes, after = npdev_host.apply_fixes(app_dir, plan=plan)
            self.assertTrue(any(".gitignore" in change for change in changes), changes)
            self.assertEqual(_findings_by_id(after)["secrets-not-in-git"]["status"], "ok")
            taken = _add_all_would_take(app_dir)
            self.assertEqual(taken & _SECRETS, set())
            self.assertTrue(_KEPT <= taken)
            # the lines the user already had are untouched, and a second run writes nothing
            self.assertTrue((app_dir / ".gitignore").read_text(encoding="utf-8").startswith(_GITIGNORE_BEFORE_H3))
            before_bytes = (app_dir / ".gitignore").read_bytes()
            second, _ = npdev_host.apply_fixes(app_dir, plan=plan)
            self.assertFalse(any(".gitignore" in change for change in second), second)
            self.assertEqual((app_dir / ".gitignore").read_bytes(), before_bytes)

    def test_fix_keeps_a_crlf_gitignore_crlf(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            (app_dir / ".gitignore").write_bytes(_GITIGNORE_BEFORE_H3.replace("\n", "\r\n").encode("utf-8"))
            npdev_host.apply_fixes(app_dir, plan=_local_plan())
            raw = (app_dir / ".gitignore").read_bytes()
            self.assertEqual(raw.count(b"\n"), raw.count(b"\r\n"), "every line ending must stay CRLF")
            self.assertIn(b"/secrets/", raw)

    @unittest.skipUnless(_GIT, "git is not on PATH")
    def test_fix_and_not_fixable_when_git_already_tracks_a_secret(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            _git(app_dir, "init", "-q")
            _write_text(app_dir / ".gitignore", "\n".join(npdev_host._GITIGNORE_SECRET_LINES) + "\n")
            _write_secret_files(app_dir)
            _git(app_dir, "add", "-f", "secrets/api-key.env")   # what the old .gitignore let `git add -A` do

            finding = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan()))["secrets-not-in-git"]
            self.assertEqual(finding["status"], "fix")
            self.assertFalse(finding["fixable"], "removing a tracked secret is the person's `git rm --cached`, not ours")
            self.assertIn("already tracks", finding["detail"])
            self.assertIn("secrets/api-key.env", finding["detail"])
            self.assertIn("leaked", finding["fix"])

    @unittest.skipUnless(_GIT, "git is not on PATH")
    def test_templates_are_never_counted_as_exposed(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            _git(app_dir, "init", "-q")
            _write_text(app_dir / ".gitignore", "\n".join(npdev_host._GITIGNORE_SECRET_LINES) + "\n")
            _write_text(app_dir / ".env.example", "NPDEV_API_KEY=\n")
            _write_text(app_dir / ".env.render-neon.example", "NPDEV_API_KEY=\n")
            _git(app_dir, "add", "-f", ".env.example", ".env.render-neon.example")
            finding = _findings_by_id(npdev_host.run_checks(app_dir, plan=_local_plan()))["secrets-not-in-git"]
            self.assertEqual(finding["status"], "ok")


class ApplyFixesTest(unittest.TestCase):
    """H6: --fix must be idempotent and additive -- running it twice changes nothing the second
    time, and every repaired finding must actually flip to `ok` afterward."""

    def test_fixable_findings_are_repaired_and_become_ok(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            plan = _local_plan(reachable_kind="tunnel")

            before = _findings_by_id(npdev_host.run_checks(app_dir, plan=plan))
            self.assertEqual(before["forwarded-headers"]["status"], "fix")
            self.assertEqual(before["health-details"]["status"], "fix")
            self.assertEqual(before["auth-fail-closed"]["status"], "fix")

            changes, after_findings = npdev_host.apply_fixes(app_dir, plan=plan)
            after = _findings_by_id(after_findings)

            self.assertTrue(changes)
            self.assertEqual(after["forwarded-headers"]["status"], "ok")
            self.assertEqual(after["health-details"]["status"], "ok")
            self.assertEqual(after["auth-fail-closed"]["status"], "ok")

    def test_running_fix_twice_changes_nothing_the_second_time(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            plan = _local_plan(reachable_kind="tunnel")

            npdev_host.apply_fixes(app_dir, plan=plan)
            second_changes, second_findings = npdev_host.apply_fixes(app_dir, plan=plan)

            self.assertEqual(second_changes, [])
            self.assertTrue(all(f["status"] != "fix" or not f["fixable"] for f in second_findings))

    def test_port_binding_fix_replaces_the_hardcoded_line_not_appends_a_second_one(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            _write_text(app_dir / "src" / "main" / "resources" / "application.properties",
                        "server.port=8080\n")
            npdev_host.apply_fixes(app_dir, plan=_local_plan())
            text = (app_dir / "src" / "main" / "resources" / "application.properties").read_text(encoding="utf-8")
            self.assertEqual(text.count("server.port="), 1)
            self.assertIn("${PORT:${SERVER_PORT:8080}}", text)


class HostCheckCliTest(unittest.TestCase):

    def test_check_reports_exit_2_when_something_needs_fixing(self):
        import io
        from contextlib import redirect_stdout

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=1)
            npdev_host.write_definition(app_dir, {"schemaVersion": "npdev-host-definition.v1", "rung": 1,
                                                    "reachableBy": {"kind": "tunnel", "provider": "cloudflared"}})
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "check", "--app", str(app_dir), "--json"])
            self.assertEqual(code, 2)  # findings: 2; 1 stays for "could not check"
            result = json.loads(buffer.getvalue())
            self.assertFalse(result["ok"])
            self.assertGreater(result["counts"]["fix"], 0)

    def test_check_fix_reports_exit_0_once_repaired(self):
        import io
        from contextlib import redirect_stdout

        with _HealthServer() as server, tempfile.TemporaryDirectory() as tmp:
            app_dir = _app(tmp, server_port=server.port)
            npdev_host.write_definition(app_dir, {"schemaVersion": "npdev-host-definition.v1", "rung": 0})
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "check", "--app", str(app_dir), "--fix", "--json"])
            self.assertEqual(code, 0)
            result = json.loads(buffer.getvalue())
            self.assertTrue(result["ok"])


class _FakeRemoteApp:
    """A tiny real HTTP server standing in for a deployed app -- H15's remote checks are tested
    against genuine sockets/responses, never mocked HTTP internals."""

    def __enter__(self):
        state = {"health": {"status": "UP"}, "login_location": None, "login_body": "sign in",
                 "flows_status": 401, "flows_redirect": None}
        self.state = state

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):  # noqa: N802
                if self.path.startswith("/actuator/health"):
                    body = json.dumps(state["health"]).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.end_headers()
                    self.wfile.write(body)
                elif self.path.startswith("/api/flows"):
                    # OPS-3: an unkeyed call. Default 401 = fail-closed; tests flip it to 200.
                    if state["flows_redirect"]:
                        self.send_response(302)
                        self.send_header("Location", state["flows_redirect"])
                        self.end_headers()
                    else:
                        self.send_response(state["flows_status"])
                        self.send_header("Content-Type", "application/json")
                        self.end_headers()
                        self.wfile.write(b"{}")
                elif self.path.startswith("/signin"):
                    self.send_response(200)
                    self.send_header("Content-Type", "text/html")
                    self.end_headers()
                    self.wfile.write(b"sign in")
                elif self.path.startswith("/login"):
                    if state["login_location"]:
                        self.send_response(302)
                        self.send_header("Location", state["login_location"])
                        self.end_headers()
                    else:
                        self.send_response(200)
                        self.send_header("Content-Type", "text/html")
                        self.end_headers()
                        self.wfile.write(state["login_body"].encode("utf-8"))
                else:
                    self.send_response(200)
                    self.end_headers()
                    self.wfile.write(b"ok")

            def log_message(self, *a):
                pass

        self._server = HTTPServer(("127.0.0.1", 0), Handler)
        self.port = self._server.server_address[1]
        self.url = f"http://127.0.0.1:{self.port}"
        import threading

        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()
        return self

    def __exit__(self, *exc):
        self._server.shutdown()
        self._server.server_close()
        return False


class RemoteCheckTest(unittest.TestCase):
    """H15: `npdev host check --target <remote>` -- a remote check must never require credentials
    it cannot have; anything unknowable from outside reports `unknown`, never a false `ok`."""

    def test_reachable_ok_when_the_app_answers(self):
        with _FakeRemoteApp() as app:
            findings = _findings_by_id(npdev_host.run_remote_checks(app.url))
            self.assertEqual(findings["remote-reachable"]["status"], "ok")

    def test_reachable_fix_when_nothing_answers(self):
        findings = _findings_by_id(npdev_host.run_remote_checks("http://127.0.0.1:1/"))
        self.assertEqual(findings["remote-reachable"]["status"], "fix")

    def test_tls_fix_for_a_plain_http_url(self):
        with _FakeRemoteApp() as app:
            findings = _findings_by_id(npdev_host.run_remote_checks(app.url))
            self.assertEqual(findings["remote-tls"]["status"], "fix")

    def test_forwarded_headers_ok_when_no_internal_origin_leaks(self):
        with _FakeRemoteApp() as app:
            findings = _findings_by_id(npdev_host.run_remote_checks(app.url))
            self.assertEqual(findings["remote-forwarded-headers"]["status"], "ok")

    def test_forwarded_headers_fix_when_a_localhost_redirect_leaks(self):
        with _FakeRemoteApp() as app:
            app.state["login_location"] = "http://localhost:8080/dashboard"
            findings = _findings_by_id(npdev_host.run_remote_checks(app.url))
            self.assertEqual(findings["remote-forwarded-headers"]["status"], "fix")

    def test_health_details_ok_when_only_status_is_shown(self):
        with _FakeRemoteApp() as app:
            findings = _findings_by_id(npdev_host.run_remote_checks(app.url))
            self.assertEqual(findings["remote-health-details"]["status"], "ok")

    def test_health_details_ok_when_spring_adds_the_group_names(self):
        """What the real Render deploy answered with show-details=when-authorized: status plus the group NAMES."""
        with _FakeRemoteApp() as app:
            app.state["health"] = {"status": "UP", "groups": ["liveness", "readiness"]}
            findings = _findings_by_id(npdev_host.run_remote_checks(app.url))
            self.assertEqual(findings["remote-health-details"]["status"], "ok")

    def test_health_details_fix_when_an_unexpected_key_or_details_leak(self):
        for body in ({"status": "UP", "details": {"db": "x"}}, {"status": "UP", "groups": ["a"], "diskSpace": {"free": 1}}):
            with _FakeRemoteApp() as app:
                app.state["health"] = body
                findings = _findings_by_id(npdev_host.run_remote_checks(app.url))
                self.assertEqual(findings["remote-health-details"]["status"], "fix", body)

    def test_health_details_fix_when_components_leak(self):
        with _FakeRemoteApp() as app:
            app.state["health"] = {"status": "UP", "components": {"db": {"status": "UP"}}}
            findings = _findings_by_id(npdev_host.run_remote_checks(app.url))
            self.assertEqual(findings["remote-health-details"]["status"], "fix")

    def test_auth_fail_closed_ok_when_unkeyed_call_is_refused(self):
        with _FakeRemoteApp() as app:
            findings = _findings_by_id(npdev_host.run_remote_checks(app.url))
            self.assertEqual(findings["remote-auth-fail-closed"]["status"], "ok")
            self.assertIn("401", findings["remote-auth-fail-closed"]["detail"])

    def test_auth_fail_closed_ok_for_403_too(self):
        with _FakeRemoteApp() as app:
            app.state["flows_status"] = 403
            findings = _findings_by_id(npdev_host.run_remote_checks(app.url))
            self.assertEqual(findings["remote-auth-fail-closed"]["status"], "ok")

    def test_auth_fail_closed_fix_when_unkeyed_call_succeeds(self):
        with _FakeRemoteApp() as app:
            app.state["flows_status"] = 200
            findings = _findings_by_id(npdev_host.run_remote_checks(app.url))
            self.assertEqual(findings["remote-auth-fail-closed"]["status"], "fix")
            self.assertTrue(findings["remote-auth-fail-closed"]["fix"])

    def test_auth_fail_closed_ok_when_unkeyed_call_redirects_to_sign_in(self):
        with _FakeRemoteApp() as app:
            app.state["flows_redirect"] = "/signin"
            findings = _findings_by_id(npdev_host.run_remote_checks(app.url))
            self.assertEqual(findings["remote-auth-fail-closed"]["status"], "ok")

    def test_auth_fail_closed_unknown_on_an_unexpected_status(self):
        with _FakeRemoteApp() as app:
            app.state["flows_status"] = 500
            findings = _findings_by_id(npdev_host.run_remote_checks(app.url))
            self.assertEqual(findings["remote-auth-fail-closed"]["status"], "unknown")
            self.assertIn("500", findings["remote-auth-fail-closed"]["detail"])

    def test_auth_fail_closed_unknown_when_unreachable(self):
        findings = _findings_by_id(npdev_host.run_remote_checks("http://127.0.0.1:1/"))
        self.assertEqual(findings["remote-auth-fail-closed"]["status"], "unknown")

    def test_run_checks_dispatches_to_remote_when_remote_is_given(self):
        with _FakeRemoteApp() as app:
            findings = _findings_by_id(npdev_host.run_checks(Path("."), plan={}, remote=app.url))
            self.assertIn("remote-reachable", findings)
            self.assertNotIn("app-running", findings)


class HostCheckCliTargetTest(unittest.TestCase):
    """OPS-3: `npdev host check --target <url>` needs only a URL; --app is for the local check."""

    def test_target_without_app_runs_and_probes_auth(self):
        import io
        from contextlib import redirect_stdout

        with _FakeRemoteApp() as app:
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "check", "--target", app.url, "--json"])
            result = json.loads(buffer.getvalue())  # a report on stdout: not argparse's own exit 2
            self.assertEqual(code, 0 if result["ok"] else 2)
            by_id = _findings_by_id(result["findings"])
            self.assertEqual(by_id["remote-auth-fail-closed"]["status"], "ok")
            self.assertEqual(result["remote"], app.url)

    def test_neither_app_nor_target_is_a_clear_error_not_an_argparse_usage_dump(self):
        import io
        from contextlib import redirect_stderr

        err = io.StringIO()
        with redirect_stderr(err):
            code = npdev_cli.main(["host", "check"])
        self.assertEqual(code, 1)
        self.assertIn("needs --app <dir> (local check) or --target <url>", err.getvalue())

    def test_fix_with_target_is_refused(self):
        import io
        from contextlib import redirect_stderr

        err = io.StringIO()
        with redirect_stderr(err):
            code = npdev_cli.main(["host", "check", "--target", "http://127.0.0.1:1", "--fix"])
        self.assertEqual(code, 1)
        self.assertIn("--fix applies to a local app only", err.getvalue())


if __name__ == "__main__":
    unittest.main()
