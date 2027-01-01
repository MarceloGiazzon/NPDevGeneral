"""Tests for npdev_tunnel.py -- the provider abstraction (NPDEV_HOST plan, H9).

Every test injects a FAKE provider via `register_provider` -- none require a real cloudflared/
ngrok binary (H9 warning). A fake provider is a real subprocess (a tiny Python script) so
is_alive/stop are exercised against a genuine PID, not a mocked one.
"""

from __future__ import annotations

import io
import json
import os
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from contextlib import redirect_stderr, redirect_stdout
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402
import npdev_host  # noqa: E402
import npdev_tunnel  # noqa: E402

_SLEEPER_SCRIPT = "import time\ntime.sleep(60)\n"
_REAL_INGRESS = (npdev_tunnel.INGRESS_SCHEME, npdev_tunnel.INGRESS_PORT)  # read before any test patches them


def _free_port() -> int:
    """A port nothing listens on (bound, read and released)."""
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


def _fake_provider_factory(scratch: Path, spawned: list, targets: list | None = None):
    """Returns a starter that spawns a real, short-lived-but-controllable child process (a Python
    sleep loop) so is_alive/stop exercise genuine PID semantics rather than a mock. `spawned`
    collects every Popen handle so the test can reap it in tearDown even if `stop()` did the OS-level
    kill by PID -- avoids both a leaked process and a ResourceWarning from an un-waited Popen."""

    script_path = scratch / "sleeper.py"
    script_path.write_text(_SLEEPER_SCRIPT, encoding="utf-8")

    def _starter(port: int, *, timeout: float = 30.0, **kwargs) -> dict:
        if targets is not None:
            targets.append((port, kwargs.get("scheme")))  # what the tunnel was pointed at
        proc = subprocess.Popen([sys.executable, str(script_path)])
        spawned.append(proc)
        return {"url": f"https://fake-{port}.example.test", "pid": proc.pid,
                "provider": "fake", "startedAt": "2026-01-01T00:00:00+00:00"}

    return _starter


class ProviderAbstractionTest(unittest.TestCase):

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="npdev-tunnel-")
        self.scratch = Path(self._tmp.name)
        self._spawned: list = []
        npdev_tunnel.register_provider("fake", _fake_provider_factory(self.scratch, self._spawned))

    def tearDown(self):
        for proc in self._spawned:
            if proc.poll() is None:
                proc.kill()
            proc.wait(timeout=5)
        self._tmp.cleanup()

    def test_start_returns_the_documented_shape(self):
        state = npdev_tunnel.start("fake", 8080)
        try:
            self.assertIn("url", state)
            self.assertIn("pid", state)
            self.assertEqual(state["provider"], "fake")
            self.assertIn("startedAt", state)
        finally:
            npdev_tunnel.stop(state)

    def test_is_alive_true_while_running_false_after_stop(self):
        state = npdev_tunnel.start("fake", 8081)
        self.assertTrue(npdev_tunnel.is_alive(state))

        stopped = npdev_tunnel.stop(state)
        self.assertTrue(stopped)
        time.sleep(0.2)
        self.assertFalse(npdev_tunnel.is_alive(state))

    def test_stop_is_a_safe_no_op_when_nothing_is_up(self):
        self.assertTrue(npdev_tunnel.stop({}))
        self.assertTrue(npdev_tunnel.stop({"pid": None}))
        self.assertTrue(npdev_tunnel.stop({"pid": 999999999}))

    def test_is_alive_false_for_a_pid_that_does_not_exist(self):
        self.assertFalse(npdev_tunnel.is_alive({"pid": 999999999}))

    def test_unknown_provider_raises(self):
        with self.assertRaises(ValueError):
            npdev_tunnel.start("not-a-real-provider", 8080)

    def test_available_providers_returns_only_binaries_actually_on_path(self):
        # Does not assert emptiness or membership (cloudflared/ngrok may or may not be installed
        # on the machine running this suite) -- only that it never raises and always returns a
        # subset of the two real provider names.
        result = npdev_tunnel.available_providers()
        self.assertTrue(set(result) <= {"cloudflared", "ngrok"})


class _HealthServer:
    """A real, minimal /actuator/health responder -- self-contained copy of test_host_check.py's
    own helper (unittest discovery does not guarantee tests/ itself is on sys.path, so a
    cross-test-file import is one more thing to keep working as either file's path setup churns)."""

    def __enter__(self):
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):  # noqa: N802
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(b'{"status":"UP"}')

            def log_message(self, *a):
                pass

        self._server = HTTPServer(("127.0.0.1", 0), Handler)
        outer.port = self._server.server_address[1]
        import threading as _threading
        self._thread = _threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()
        return self

    def __exit__(self, *exc):
        self._server.shutdown()
        self._server.server_close()
        return False


def _app_and_plan(app_dir: Path, *, reachable_kind="tunnel", ephemeral=False, acknowledged=None,
                   server_port=1):
    import json as _json

    (app_dir / "_ops").mkdir(parents=True, exist_ok=True)
    (app_dir / "_ops" / "resolved-db-plan.json").write_text(_json.dumps({
        "appId": "myapp", "engine": "H2Server", "serverPort": server_port,
        "resolvedDatabaseName": "npdev_myapp", "physicalDatabase": True,
    }), encoding="utf-8")
    if acknowledged is not None:
        npdev_host.write_definition(app_dir, {
            "schemaVersion": "npdev-host-definition.v1", "rung": 1, "acknowledged": acknowledged,
        })
    plan = {
        "schemaVersion": "npdev-host-plan.v1", "appId": "myapp", "rung": 1, "target": None,
        "runsOn": {"kind": "this-machine", "port": server_port},
        "dataLivesOn": {"kind": "this-machine", "engine": "H2Server",
                        "survivesRestart": not ephemeral, "survivesThisMachineDying": False},
        "reachableBy": {"kind": reachable_kind, "provider": "cloudflared"},
        "authMode": "apikey",
    }
    return plan


class PreflightTest(unittest.TestCase):
    """H10: the publish gate -- fix-status findings block; an unacknowledged ephemeral-data
    condition blocks too, even though run_checks itself reports it as `warn`."""

    def test_blocks_and_names_the_fact_and_fix_when_forwarded_headers_is_unset(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = Path(tmp)
            plan = _app_and_plan(app_dir, reachable_kind="tunnel")

            blocking = npdev_host.preflight(app_dir, plan)

            ids = {f["id"] for f in blocking}
            self.assertIn("forwarded-headers", ids)
            forwarded = next(f for f in blocking if f["id"] == "forwarded-headers")
            self.assertTrue(forwarded["detail"])
            self.assertTrue(forwarded["fix"])

    def test_proceeds_once_check_fix_has_repaired_everything(self):
        with _HealthServer() as server, tempfile.TemporaryDirectory() as tmp:
            app_dir = Path(tmp)
            plan = _app_and_plan(app_dir, reachable_kind="nobody", server_port=server.port)
            npdev_host.apply_fixes(app_dir, plan=plan)

            blocking = npdev_host.preflight(app_dir, plan)

            self.assertEqual(blocking, [])

    def test_unacknowledged_ephemeral_data_blocks_even_though_it_is_not_machine_fixable(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = Path(tmp)
            plan = _app_and_plan(app_dir, reachable_kind="nobody", ephemeral=True)
            npdev_host.apply_fixes(app_dir, plan=plan)  # repair everything ELSE that is fixable

            blocking = npdev_host.preflight(app_dir, plan)

            ids = {f["id"] for f in blocking}
            self.assertIn("data-durability", ids)

    def test_acknowledged_ephemeral_data_does_not_block(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = Path(tmp)
            plan = _app_and_plan(app_dir, reachable_kind="nobody", ephemeral=True,
                                  acknowledged=["data-disappears-on-restart"])
            npdev_host.apply_fixes(app_dir, plan=plan)

            blocking = npdev_host.preflight(app_dir, plan)

            ids = {f["id"] for f in blocking}
            self.assertNotIn("data-durability", ids)


class HostShareCliTest(unittest.TestCase):
    """H11: `npdev host share`/`down`/`status`, end to end against a fake provider (registered
    under a name the CLI is told to use via --provider) -- no real tunnel binary required."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="npdev-host-share-cli-")
        self.scratch = Path(self._tmp.name)
        self._spawned: list = []
        npdev_tunnel.register_provider("fake", _fake_provider_factory(self.scratch, self._spawned))
        # Never look at this machine's real port 443, nor write its real shared-ingress Caddyfile.
        for patcher in (mock.patch.object(npdev_tunnel, "INGRESS_PORT", _free_port()),
                        mock.patch.dict(os.environ, {"NPDEV_LOCAL_CACHE_ROOT": str(self.scratch / "cache")})):
            patcher.start()
            self.addCleanup(patcher.stop)

    def tearDown(self):
        for proc in self._spawned:
            if proc.poll() is None:
                proc.kill()
            proc.wait(timeout=5)
        self._tmp.cleanup()

    def test_share_then_status_then_down_round_trips(self):
        import io
        from contextlib import redirect_stdout

        # preflight re-probes liveness at SHARE time (not just once during setup), so the health
        # server must stay up through the whole share call, not just while apply_fixes runs.
        with _HealthServer() as server:
            app_dir = self.scratch / "app"
            plan = _app_and_plan(app_dir, reachable_kind="nobody", server_port=server.port)
            npdev_host.write_definition(app_dir, {"schemaVersion": "npdev-host-definition.v1", "rung": 1})
            npdev_host.apply_fixes(app_dir, plan=plan)

            empty_scan_root = self.scratch / "empty-scan-root"
            empty_scan_root.mkdir()

            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "share", "--app", str(app_dir), "--provider", "fake",
                                        "--paths", str(empty_scan_root), "--json"])
            self.assertEqual(code, 0)
            share_result = json.loads(buffer.getvalue())
            self.assertTrue(share_result["ok"])
            self.assertIn("url", share_result["state"])

        buffer = io.StringIO()
        with redirect_stdout(buffer):
            code = npdev_cli.main(["host", "status", "--app", str(app_dir), "--json"])
        self.assertEqual(code, 0)
        status_result = json.loads(buffer.getvalue())
        self.assertTrue(status_result["up"])

        buffer = io.StringIO()
        with redirect_stdout(buffer):
            code = npdev_cli.main(["host", "down", "--app", str(app_dir), "--json"])
        self.assertEqual(code, 0)

        buffer = io.StringIO()
        with redirect_stdout(buffer):
            code = npdev_cli.main(["host", "status", "--app", str(app_dir), "--json"])
        self.assertEqual(code, 0)
        status_after_down = json.loads(buffer.getvalue())
        self.assertFalse(status_after_down["up"])

    def test_down_is_safe_when_nothing_is_up(self):
        import io
        from contextlib import redirect_stdout

        app_dir = self.scratch / "never-shared"
        app_dir.mkdir()
        buffer = io.StringIO()
        with redirect_stdout(buffer):
            code = npdev_cli.main(["host", "down", "--app", str(app_dir), "--json"])
        self.assertEqual(code, 0)
        result = json.loads(buffer.getvalue())
        self.assertTrue(result["ok"])

    def test_share_blocks_and_writes_no_state_when_preflight_fails(self):
        import io
        import json as _json
        from contextlib import redirect_stdout

        app_dir = self.scratch / "unfixed-app"
        (app_dir / "_ops").mkdir(parents=True)
        (app_dir / "_ops" / "resolved-db-plan.json").write_text(_json.dumps({
            "appId": "myapp", "engine": "H2Server", "serverPort": 1,
            "resolvedDatabaseName": "npdev_myapp", "physicalDatabase": True,
        }), encoding="utf-8")
        npdev_host.write_definition(app_dir, {
            "schemaVersion": "npdev-host-definition.v1", "rung": 1,
            "reachableBy": {"kind": "tunnel", "provider": "cloudflared"},
        })

        buffer = io.StringIO()
        with redirect_stdout(buffer):
            code = npdev_cli.main(["host", "share", "--app", str(app_dir), "--provider", "fake", "--json"])

        self.assertEqual(code, 1)
        self.assertEqual(npdev_host.read_state(app_dir), {})


class _FakeServer:
    """A local HTTP server answering with `handle(path, headers) -> (status, body)`."""

    def __init__(self, handle):
        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):  # noqa: N802
                status, body = handle(self.path, self.headers)
                self.send_response(status)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *a):
                pass

        self._server = HTTPServer(("127.0.0.1", 0), Handler)
        self.port = self._server.server_address[1]
        threading.Thread(target=self._server.serve_forever, daemon=True).start()

    def close(self):
        self._server.shutdown()
        self._server.server_close()


def _app_handler(*, reads_forwarded_headers: bool):
    """A generated app: healthy, and -- when it does not read X-Forwarded-Proto -- refusing a browser
    on a public https address, which is what the `dev` profile does."""
    def handle(path, headers):
        origin = headers.get("Origin") or ""
        if (not reads_forwarded_headers and origin.startswith("https://")
                and headers.get("X-Forwarded-Proto") == "https"):
            return 403, b"Invalid CORS request"
        return 200, b'{"status":"UP"}'
    return handle


def _ingress_handler(*served_slugs: str):
    """The shared ingress's path routing: `/<slug>/...` for a loaded app, else its 404 text."""
    def handle(path, headers):
        if any(path.startswith(f"/{slug}/") for slug in served_slugs):
            return 200, b'{"status":"UP"}'
        return 404, b"npdev shared ingress: no app matched this path"
    return handle


class HostShareTargetTest(unittest.TestCase):
    """REG-407: what `host share` points the tunnel at -- the app's own port unless the shared ingress
    really answers on its port and serves this app. NPDev starts no Caddy, so 443 is usually empty."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="npdev-host-share-target-")
        self.scratch = Path(self._tmp.name)
        self._spawned: list = []
        self.targets: list = []
        npdev_tunnel.register_provider(
            "fake", _fake_provider_factory(self.scratch, self._spawned, self.targets))
        self.ingress_port = _free_port()
        for patcher in (mock.patch.object(npdev_tunnel, "INGRESS_PORT", self.ingress_port),
                        mock.patch.object(npdev_tunnel, "INGRESS_SCHEME", "http"),
                        mock.patch.dict(os.environ, {"NPDEV_LOCAL_CACHE_ROOT": str(self.scratch / "cache")})):
            patcher.start()
            self.addCleanup(patcher.stop)
        self.app_dir = self.scratch / "apps" / "app"

    def tearDown(self):
        for proc in self._spawned:
            if proc.poll() is None:
                proc.kill()
            proc.wait(timeout=5)
        self._tmp.cleanup()

    def _serve(self, handle) -> _FakeServer:
        server = _FakeServer(handle)
        self.addCleanup(server.close)
        return server

    def _ingress(self, handle) -> None:
        server = self._serve(handle)
        patcher = mock.patch.object(npdev_tunnel, "INGRESS_PORT", server.port)
        patcher.start()
        self.addCleanup(patcher.stop)
        self.ingress_port = server.port

    def _app(self, *, running: bool = True, reads_forwarded_headers: bool = True) -> int:
        if running:
            port = self._serve(_app_handler(reads_forwarded_headers=reads_forwarded_headers)).port
        else:
            port = _free_port()
        plan = _app_and_plan(self.app_dir, reachable_kind="nobody", server_port=port)
        npdev_host.write_definition(self.app_dir, {"schemaVersion": "npdev-host-definition.v1", "rung": 1})
        npdev_host.apply_fixes(self.app_dir, plan=plan)
        return port

    def _share(self, *extra: str) -> tuple[int, str, str]:
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = npdev_cli.main(["host", "share", "--app", str(self.app_dir), "--provider", "fake", *extra])
        return code, out.getvalue(), err.getvalue()

    def _state(self, *extra: str) -> dict:
        code, out, err = self._share("--json", *extra)
        self.assertEqual(code, 0, out + err)
        return json.loads(out)["state"]

    def test_no_ingress_points_the_tunnel_at_the_app_itself(self):
        app_port = self._app()

        state = self._state()

        self.assertEqual(self.targets, [(app_port, "http")])
        self.assertEqual((state["via"], state["port"], state["routedApps"]), ("app", app_port, []))
        self.assertEqual(state["link"], state["url"])
        self.assertFalse(state["savesRefused"])
        self.assertNotIn("restartCommands", state)

    def test_text_output_says_which_way_was_taken(self):
        app_port = self._app()

        code, out, _err = self._share()

        self.assertEqual(code, 0)
        self.assertIn(f"points straight at this app (http://127.0.0.1:{app_port}): no shared ingress", out)
        self.assertNotIn("WARNING", out)

    def test_ingress_serving_this_app_keeps_the_tunnel_on_the_ingress(self):
        app_port = self._app()
        self._ingress(_ingress_handler("myapp"))

        state = self._state()

        self.assertEqual(self.targets, [(self.ingress_port, "http")])  # "http" is the patched test scheme
        self.assertEqual(state["via"], "ingress")
        self.assertEqual(state["link"], state["url"] + "/myapp/")
        self.assertEqual([a["port"] for a in state["routedApps"]], [app_port])
        self.assertTrue(Path(state["ingressCaddyfile"]).is_file())

    def test_ingress_that_has_not_loaded_this_app_is_not_used(self):
        app_port = self._app()
        self._ingress(_ingress_handler())

        code, out, _err = self._share()

        self.assertEqual(code, 0)
        self.assertEqual(self.targets, [(app_port, "http")])
        self.assertIn("does not serve this app", out)

    def test_another_program_on_the_ingress_port_is_never_published(self):
        app_port = self._app()
        self._ingress(lambda path, headers: (200, b"<h1>some other web server</h1>"))

        code, out, _err = self._share()

        self.assertEqual(code, 0)
        self.assertEqual(self.targets, [(app_port, "http")])
        self.assertIn("is not the NPDev shared ingress", out)

    def test_app_not_running_opens_nothing_and_names_the_next_step(self):
        self._app(running=False)

        code, out, err = self._share("--json")

        self.assertEqual(code, 1)
        self.assertEqual(self.targets, [])
        self.assertEqual(npdev_host.read_state(self.app_dir), {})
        result = json.loads(out)
        self.assertIn("app-running", [f["id"] for f in result["blocking"]])
        script = "Start-App.ps1" if os.name == "nt" else "start-app.sh"
        self.assertIn(str(self.app_dir.resolve() / "_ops" / script), result["nextStep"])

    def test_app_that_would_refuse_saves_is_reported_with_the_restart_commands(self):
        self._app(reads_forwarded_headers=False)

        code, out, _err = self._share()

        self.assertEqual(code, 0)
        self.assertIn("WARNING", out)
        self.assertIn("Invalid CORS request", out)
        self.assertIn("SERVER_FORWARD_HEADERS_STRATEGY", out)
        state = npdev_host.read_state(self.app_dir)
        self.assertTrue(state["savesRefused"])
        self.assertEqual(len(state["restartCommands"]), 3 if os.name == "nt" else 2)

    def test_a_second_share_does_not_orphan_the_first_tunnel(self):
        self._app()
        first = self._state()

        code, out, err = self._share("--json")

        self.assertEqual(code, 1)
        self.assertEqual(len(self.targets), 1)
        self.assertIn("already shared", json.loads(out)["error"]["message"])
        self.assertEqual(npdev_host.read_state(self.app_dir)["pid"], first["pid"])

    def test_the_real_ingress_is_https_on_443(self):
        self.assertEqual(_REAL_INGRESS, ("https", 443))


# A tunnel installed as a wrapper: this program starts the one that really holds the link open.
_WRAPPER_SCRIPT = (
    "import pathlib, subprocess, sys, time\n"
    "child = subprocess.Popen([sys.executable, sys.argv[1]])\n"
    "pathlib.Path(sys.argv[2]).write_text(str(child.pid))\n"
    "time.sleep(60)\n"
)


class HostDownTest(unittest.TestCase):
    """`host down` forgets a tunnel only when it is really gone, and never ends another program."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="npdev-host-down-")
        self.scratch = Path(self._tmp.name)
        self.app_dir = self.scratch / "app"
        self.app_dir.mkdir()
        self.sleeper = self.scratch / "sleeper.py"
        self.sleeper.write_text(_SLEEPER_SCRIPT, encoding="utf-8")
        self._spawned: list = []

    def tearDown(self):
        for proc in self._spawned:
            if proc.poll() is None:
                proc.kill()
            proc.wait(timeout=5)
        self._tmp.cleanup()

    def _spawn(self, *args: str) -> subprocess.Popen:
        proc = subprocess.Popen([sys.executable, *(args or (str(self.sleeper),))])
        self._spawned.append(proc)
        return proc

    def _state_for(self, pid: int, **more) -> dict:
        return {"url": "https://x.example.test", "link": "https://x.example.test", "pid": pid,
                "provider": "cloudflared", "startedAt": "2026-01-01T00:00:00+00:00", **more}

    def _down(self, *extra: str) -> tuple[int, str, str]:
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = npdev_cli.main(["host", "down", "--app", str(self.app_dir), *extra])
        return code, out.getvalue(), err.getvalue()

    def test_a_tunnel_that_would_not_stop_keeps_its_record_and_says_what_to_do(self):
        npdev_host.write_state(self.app_dir, self._state_for(4321))

        with mock.patch.object(npdev_tunnel, "stop", return_value=False):
            code, out, err = self._down()
            code_json, out_json, _err = self._down("--json")

        self.assertEqual(code, 1)
        self.assertEqual(npdev_host.read_state(self.app_dir)["pid"], 4321)
        stop_script = "Stop-App" if os.name == "nt" else "stop-app.sh"
        for needed in ("NOT be stopped", "https://x.example.test", "4321", stop_script, "npdev host down"):
            self.assertIn(needed, err)
        result = json.loads(out_json)
        self.assertEqual((code_json, result["ok"], result["pid"]), (1, False, 4321))
        self.assertIn("4321", result["detail"])

    def test_a_process_number_taken_by_another_program_is_left_alone(self):
        for label, more in (("recorded token", {"processToken": "not-that-run"}), ("older state", {})):
            with self.subTest(label):
                other = self._spawn()
                npdev_host.write_state(self.app_dir, self._state_for(other.pid, **more))

                code, out, _err = self._down()

                self.assertIsNone(other.poll(), "another program was ended")
                self.assertEqual(code, 0, out)
                self.assertEqual(npdev_host.read_state(self.app_dir), {})

    def test_a_process_that_cannot_be_identified_is_neither_ended_nor_forgotten(self):
        other = self._spawn()
        npdev_host.write_state(self.app_dir, self._state_for(other.pid, processToken="x"))

        with mock.patch.object(npdev_tunnel, "process_token", return_value=None), \
                mock.patch.object(npdev_tunnel, "_process_name", return_value=None):
            code, _out, _err = self._down()

        self.assertIsNone(other.poll())
        self.assertEqual(code, 1)
        self.assertEqual(npdev_host.read_state(self.app_dir)["pid"], other.pid)

    def test_a_stop_that_leaves_the_process_running_is_not_success(self):
        tunnel = self._spawn()
        state = self._state_for(tunnel.pid, processToken=npdev_tunnel.process_token(tunnel.pid))

        with mock.patch.object(npdev_tunnel, "_end_process_tree", return_value=True):
            self.assertFalse(npdev_tunnel.stop(state))
        self.assertTrue(npdev_tunnel.is_alive(state))
        self.assertTrue(npdev_tunnel.stop(state))
        tunnel.wait(timeout=5)

    def test_start_records_which_run_of_the_process_it_started(self):
        spawned: list = []
        npdev_tunnel.register_provider("fake", _fake_provider_factory(self.scratch, spawned))
        state = npdev_tunnel.start("fake", 8099)
        self._spawned.extend(spawned)

        self.assertTrue(state.get("processToken"))
        self.assertEqual(state["processToken"], npdev_tunnel.process_token(state["pid"]))

    def test_what_a_wrapper_started_is_ended_with_it(self):
        try:
            import psutil  # noqa: F401
        except ImportError:
            if os.name != "nt":
                self.skipTest("ending a whole process tree needs psutil outside Windows")
        wrapper_script = self.scratch / "wrapper.py"
        wrapper_script.write_text(_WRAPPER_SCRIPT, encoding="utf-8")
        pid_file = self.scratch / "child.pid"
        wrapper = self._spawn(str(wrapper_script), str(self.sleeper), str(pid_file))
        deadline = time.monotonic() + 20
        while not (pid_file.exists() and pid_file.read_text()):
            self.assertLess(time.monotonic(), deadline, "the wrapper never started its child")
            time.sleep(0.05)
        child = {"pid": int(pid_file.read_text())}
        child["processToken"] = npdev_tunnel.process_token(child["pid"])
        self.addCleanup(npdev_tunnel.stop, child)

        stopped = npdev_tunnel.stop(self._state_for(wrapper.pid,
                                                    processToken=npdev_tunnel.process_token(wrapper.pid)))

        self.assertTrue(stopped)
        wrapper.wait(timeout=5)
        self.assertFalse(npdev_tunnel.is_alive(child), "the program that holds the link open survived")


if __name__ == "__main__":
    unittest.main()
