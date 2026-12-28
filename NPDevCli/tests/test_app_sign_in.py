"""An app with accounts (``auth.mode`` = ``jwt``) on the command line: no API key is made or shown, the person is
told where the first administrator is, and a command that calls the app signs in for a bearer token. Proved
against a fake app server. The password never appears in output, in a URL or in an error message.
"""

from __future__ import annotations

import argparse
import contextlib
import io
import json
import os
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest import mock

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / "NPDevCli"))

import dev_loop  # noqa: E402
import npdev_app_auth  # noqa: E402
import npdev_cli  # noqa: E402
import npdev_host_cloud_cli  # noqa: E402
import npdev_monitor  # noqa: E402

PASSWORD = "Zx9!first-admin-Pw-7q"
TOKEN = "header.payload.signature"
STARTERS = ("starter-shop", "starter-appointments", "starter-field-service")


class FakeApp:
    """The sign-in endpoint and a few protected GETs, as the generated app serves them."""

    def __init__(self, *, login_status: int = 200, login_body: dict | None = None):
        fake = self
        self.logins: list[dict] = []
        self.paths: list[str] = []
        self.authorization: list[str | None] = []

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *_args):  # quiet
                pass

            def _answer(self, status: int, body) -> None:
                raw = json.dumps(body).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def do_POST(self):  # noqa: N802
                fake.paths.append(self.path)
                sent = json.loads(self.rfile.read(int(self.headers.get("Content-Length") or 0)) or b"{}")
                if self.path != "/api/auth/login":
                    self._answer(404, {})
                    return
                fake.logins.append(sent)
                if login_status != 200:
                    self._answer(login_status, login_body or {"error": "invalid_credentials"})
                elif sent.get("password") != PASSWORD:
                    self._answer(401, {"error": "invalid_credentials"})
                else:
                    self._answer(200, login_body or {"token": TOKEN, "tokenType": "Bearer"})

            def do_GET(self):  # noqa: N802
                fake.paths.append(self.path)
                if self.path.startswith("/actuator/health"):
                    self._answer(200, {"status": "UP"})
                    return
                fake.authorization.append(self.headers.get("Authorization"))
                if self.headers.get("Authorization") != f"Bearer {TOKEN}":
                    self._answer(401, {"error": "unauthorized"})
                    return
                self._answer(200, [])

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.server.server_address[1]
        self.url = f"http://127.0.0.1:{self.port}"

    def __enter__(self):
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        return self

    def __exit__(self, *_exc):
        self.server.shutdown()
        self.server.server_close()


def make_app(root: Path, *, mode: str | None = "jwt", admin: bool = True, port: int = 0,
             password: str = PASSWORD) -> Path:
    """A generated app's folder, as far as the command line reads it."""
    app = root / "shop-app"
    resources = app / "npdev-generated" / "src" / "main" / "resources"
    resources.mkdir(parents=True)
    if mode:
        (resources / "application-npdev-auth.properties").write_text(f"npdev.auth.mode={mode}\n", encoding="utf-8")
    (app / "_ops").mkdir()
    (app / ".npdev-root").write_text("marker", encoding="utf-8")
    (app / "_ops" / "resolved-db-plan.json").write_text(json.dumps({
        "appId": "shop", "engine": "H2Local", "serverPort": port, "finalAppPath": ".",
        "resolvedDataRoot": "data", "resolvedDatabaseName": "shop"}), encoding="utf-8")
    if admin:
        (app / "secrets").mkdir()
        (app / "secrets" / "FIRST_ADMIN.txt").write_text(
            f"# The first administrator of this app.\nusername=admin\npassword={password}\n", encoding="utf-8")
    return app


class _Case(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="npdev-sign-in-")
        self.addCleanup(self._tmp.cleanup)
        self.tmp = Path(self._tmp.name).resolve()
        npdev_app_auth._answers.clear()
        env = mock.patch.dict(os.environ, {}, clear=False)
        env.start()
        self.addCleanup(env.stop)
        for name in (npdev_app_auth.USERNAME_ENV, npdev_app_auth.PASSWORD_ENV, "NPDEV_AUTH_APIKEYS"):
            os.environ.pop(name, None)


class SigningIn(_Case):
    def test_the_first_administrator_file_signs_in_and_the_password_only_goes_in_the_body(self):
        with FakeApp() as fake:
            headers = npdev_app_auth.bearer_headers(make_app(self.tmp), fake.url)
        self.assertEqual({"Authorization": f"Bearer {TOKEN}"}, headers)
        self.assertEqual([{"username": "admin", "password": PASSWORD}], fake.logins)
        self.assertEqual(["/api/auth/login"], fake.paths)

    def test_a_changed_password_is_said_plainly_once_and_names_the_variables(self):
        app = make_app(self.tmp, password="old-one-that-was-changed")
        messages = []
        with FakeApp() as fake:
            for _ in range(3):
                with self.assertRaises(npdev_app_auth.AppSignInError) as caught:
                    npdev_app_auth.bearer_headers(app, fake.url)
                messages.append(str(caught.exception))
        self.assertEqual(1, len(fake.logins), "the app throttles: a refused password is not tried again")
        self.assertIn("NPDEV_APP_PASSWORD", messages[0])
        self.assertNotIn("old-one-that-was-changed", messages[0])

    def test_the_environment_wins_over_the_file(self):
        os.environ["NPDEV_APP_USERNAME"], os.environ["NPDEV_APP_PASSWORD"] = "someone", PASSWORD
        with FakeApp() as fake:
            npdev_app_auth.bearer_headers(make_app(self.tmp, password="stale"), fake.url)
        self.assertEqual("someone", fake.logins[0]["username"])

    def test_the_file_is_never_sent_to_another_machine(self):
        with self.assertRaises(npdev_app_auth.AppSignInError) as caught:
            npdev_app_auth.bearer_headers(make_app(self.tmp), "http://example.invalid:8080")
        self.assertIn("not this machine", str(caught.exception))
        self.assertNotIn(PASSWORD, str(caught.exception))

    def test_too_many_attempts_and_two_step_sign_in_are_explained(self):
        app = make_app(self.tmp)
        with FakeApp(login_status=429) as fake:
            with self.assertRaisesRegex(npdev_app_auth.AppSignInError, "too many failures"):
                npdev_app_auth.bearer_headers(app, fake.url)
        with FakeApp(login_body={"mfaRequired": True, "challenge": "c"}) as fake:
            with self.assertRaisesRegex(npdev_app_auth.AppSignInError, "two-step"):
                npdev_app_auth.bearer_headers(app, fake.url)


class TheCommandsDoNotOfferAKey(_Case):
    def test_no_api_key_is_made_for_an_app_with_accounts(self):
        app = make_app(self.tmp, admin=False)
        self.assertIsNone(npdev_cli.ensure_api_key(app))
        self.assertFalse((app / "secrets" / "api-key.env").exists())
        self.assertNotIn("NPDEV_AUTH_APIKEYS", os.environ)

    def test_run_app_says_where_the_password_is(self):
        hint = npdev_cli._run_app_human_hint(
            {"ok": True, "openUrl": "http://localhost:8080/", "signInFile": "/x/secrets/FIRST_ADMIN.txt"})
        self.assertIn("sign in with the username and password in /x/secrets/FIRST_ADMIN.txt", hint)
        self.assertNotIn("X-Api-Key", hint)

    def test_generate_app_closing_steps(self):
        steps = npdev_cli._generated_app_sign_in_steps(make_app(self.tmp))
        self.assertIn("FIRST_ADMIN.txt", steps)
        self.assertNotIn("api-key.env", steps)
        self.assertNotIn("NPDEV_AUTH_APIKEYS", steps)
        other = npdev_cli._generated_app_sign_in_steps(make_app(self.tmp / "keyed", mode=None, admin=False))
        self.assertIn("paste the API key printed on first boot", other)

    def test_host_keys_refuses_to_mint_one(self):
        app = make_app(self.tmp)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = npdev_cli.run_host_keys(argparse.Namespace(app=str(app), json=False, superuser=False, new=True,
                                                              tenant=None, actor=None, role=None))
        self.assertEqual(1, code)
        self.assertIn("FIRST_ADMIN.txt", out.getvalue())
        self.assertNotIn(PASSWORD, out.getvalue())
        self.assertFalse((app / "secrets" / "api-key.env").exists())

    def test_a_cloud_copy_is_sent_no_api_key(self):
        keys = {"login": "l" * 64, "superuser": "s" * 64, "mfa": "m", "file": "keys.env"}
        with_accounts = npdev_host_cloud_cli.app_env(make_app(self.tmp), {"authMode": "jwt", "requiredEnv": {}}, keys)
        self.assertNotIn("NPDEV_AUTH_APIKEYS", with_accounts)
        keyed = npdev_host_cloud_cli.app_env(
            make_app(self.tmp / "keyed", mode=None, admin=False), {"authMode": "apikey", "requiredEnv": {}}, keys)
        self.assertIn("NPDEV_AUTH_APIKEYS", keyed)


class CommandsThatCallTheApp(_Case):
    def test_the_probe_reports_accounts_instead_of_a_key(self):
        record = npdev_monitor.probe_app(make_app(self.tmp))
        self.assertEqual("jwt", record["authMode"])
        self.assertEqual("Authorization", record["authHeader"])
        self.assertIsNone(record["apiKey"])
        self.assertTrue(record["signInFile"].endswith("FIRST_ADMIN.txt"))
        self.assertNotIn(PASSWORD, json.dumps(record, default=str))

    def test_the_probe_of_an_api_key_app_is_unchanged(self):
        record = npdev_monitor.probe_app(make_app(self.tmp, mode=None, admin=False))
        self.assertEqual("X-Api-Key", record["authHeader"])
        self.assertNotIn("authMode", record)

    def test_seed_list_and_the_rest_smoke_layer_send_the_token(self):
        with FakeApp() as fake:
            app = make_app(self.tmp, port=fake.port)
            result = npdev_cli.run_seed(argparse.Namespace(seed_command="list", app_dir=str(app)))
            record = npdev_monitor.probe_app(app)
            record.update(hasInfoJson=True, info={"concepts": [{"name": "Product", "route": "products"}]})
            layer = npdev_cli._rest_smoke_layer(record)
        self.assertTrue(result["ok"])
        self.assertEqual("green", layer["status"], layer)
        self.assertEqual([f"Bearer {TOKEN}"] * 2, fake.authorization)
        self.assertEqual(1, len(fake.logins), "one sign-in serves the whole command run")

    def test_a_refused_sign_in_is_not_reported_as_a_test_result(self):
        with FakeApp() as fake:
            app = make_app(self.tmp, port=fake.port, password="changed-since")
            record = npdev_monitor.probe_app(app)
            record.update(hasInfoJson=True, info={"concepts": [{"name": "Product", "route": "products"}]})
            layer = npdev_cli._rest_smoke_layer(record)
            with self.assertRaisesRegex(npdev_cli.CliError, "did not accept the password"):
                npdev_cli.run_seed(argparse.Namespace(seed_command="list", app_dir=str(app)))
        self.assertEqual("refused", layer["status"])
        self.assertEqual([], layer["checks"])

    def _scenarios(self) -> Path:
        folder = self.tmp / "acceptance"
        folder.mkdir()
        (folder / "list.scenario.json").write_text(json.dumps({
            "name": "list products", "approved": True, "when": {"method": "GET", "path": "/api/products"},
            "then": [{"path": "$status", "equals": 200}]}), encoding="utf-8")
        return folder

    def test_acceptance_against_a_running_app_signs_in_with_its_folder(self):
        scenarios = self._scenarios()
        with FakeApp() as fake:
            report = npdev_cli.run_acceptance(argparse.Namespace(
                base_url=fake.url, scenarios=str(scenarios), api_key=None, app_dir=str(make_app(self.tmp))))
        self.assertTrue(report["ok"], report)
        self.assertEqual([f"Bearer {TOKEN}"], fake.authorization)
        self.assertNotIn(PASSWORD, json.dumps(report))

    def test_acceptance_without_any_credential_says_the_three_ways(self):
        with self.assertRaises(npdev_cli.CliError) as caught:
            npdev_cli.run_acceptance(argparse.Namespace(
                base_url="http://127.0.0.1:9", scenarios=str(self._scenarios()), api_key=None, app_dir=None))
        for word in ("--api-key", "--app-dir", "NPDEV_APP_PASSWORD"):
            self.assertIn(word, str(caught.exception))


class DevSaysWhereToSignIn(_Case):
    def _options(self) -> dev_loop.DevOptions:
        model, config = self.tmp / "model.json", self.tmp / "config.json"
        model.write_text("{}", encoding="utf-8")
        config.write_text("{}", encoding="utf-8")
        output = make_app(self.tmp)
        options = dev_loop.DevOptions(model=model, config=config, output=output, port=18098)
        options.state_dir.mkdir(parents=True, exist_ok=True)
        options.baseline.write_bytes(model.read_bytes())
        return options

    def test_first_run_names_the_file_and_shows_no_key_link_or_password(self):
        options = self._options()
        stale = options.output / "secrets" / "api-key.env"
        stale.write_text("NPDEV_AUTH_APIKEYS=left-over-key=dev:developer:admin\n", encoding="utf-8")
        err, out = io.StringIO(), io.StringIO()
        with contextlib.redirect_stderr(err), mock.patch.object(sys, "stdout", out):
            dev_loop.Output(json_events=True).first_run(options, "left-over-key", stale, ["/api/concepts/products"])
        text = err.getvalue() + out.getvalue()
        self.assertIn("FIRST_ADMIN.txt", text)
        self.assertIn("/api/auth/login", text)
        for secret in (PASSWORD, "left-over-key", "npdev-key", "X-Api-Key"):
            self.assertNotIn(secret, text)

    def test_the_generators_own_message_is_shown_without_the_stack(self):
        output = ("> Task :generator:run FAILED\n"
                  "Exception in thread \"main\" java.lang.IllegalStateException: config.json does not satisfy "
                  "config.schema.json (1 violation(s)):\n  $.generator.bogusKey: not allowed\n\n"
                  "File: /x/config.json\n\tat com.npdev.generator.GeneratorMain.main(GeneratorMain.java:59)\n\n"
                  "FAILURE: Build failed with an exception.\n\n* Try:\n> Run with --stacktrace\n" * 1
                  + "> Get more help\n" * 10 + "BUILD FAILED in 9s\n")
        options = self._options()
        cli = mock.MagicMock()
        cli.run_validate_semantic.return_value = 0
        cli._generate_phase_captured.return_value = (False, output)
        err = io.StringIO()
        with contextlib.redirect_stderr(err):
            result, _ = dev_loop.run_cycle(options, None, dev_loop.Output(json_events=False), cli)
        self.assertEqual("GENERATE", result.phase)
        self.assertIn("$.generator.bogusKey: not allowed", err.getvalue())
        self.assertIn("config.schema.json (1 violation(s))", err.getvalue())
        self.assertNotIn("GeneratorMain.java", err.getvalue())

    def test_a_saved_config_is_regenerated_not_swapped_into_the_running_app(self):
        options = self._options()
        current = mock.MagicMock()
        current.alive.return_value = True
        cli = mock.MagicMock()
        cli.run_validate_semantic.return_value = 0
        cli._generate_phase_captured.return_value = (False, "stub")
        cli._log_excerpt.return_value = "stub"
        with contextlib.redirect_stderr(io.StringIO()), \
                mock.patch.object(dev_loop, "_stops_before_build", return_value=False), \
                mock.patch.object(dev_loop, "_super_user_key", return_value="k"), \
                mock.patch.object(dev_loop, "_stash_previous_build", return_value=None):
            result, app = dev_loop.run_cycle(options, current, dev_loop.Output(json_events=False), cli,
                                             [options.config])
        cli._live_apply.assert_not_called()
        cli._generate_phase_captured.assert_called_once()
        self.assertEqual("GENERATE", result.phase)
        self.assertIs(current, app, "the running app keeps serving")


class TheStarters(unittest.TestCase):
    def _input(self, starter: str) -> Path:
        return REPO / "NPDevSamples" / starter / "Input"

    def test_each_has_accounts_and_no_api_key(self):
        for starter in STARTERS:
            config = json.loads((self._input(starter) / "config.json").read_text(encoding="utf-8"))
            self.assertEqual("jwt", config["defaults"]["auth.mode"], starter)
            self.assertNotIn("apiKey", config["trialDefaults"], starter)
            model = json.loads((self._input(starter) / "model.json").read_text(encoding="utf-8"))
            self.assertEqual([{"$ref": "packs/identity/pack.json", "as": "identity"}], model["packs"], starter)

    def test_each_carries_the_built_in_identity_pack_unchanged(self):
        built_in = (REPO / "NPDevContract" / "packs" / "identity" / "pack.json").read_text(encoding="utf-8")
        for starter in STARTERS:
            own = (self._input(starter) / "packs" / "identity" / "pack.json").read_text(encoding="utf-8")
            self.assertEqual(built_in, own, f"{starter}: copy the built-in identity pack again")

    def test_the_plain_staff_role_cannot_delete_or_change_prices(self):
        plain = {"starter-shop": ("Clerk", "Product"), "starter-appointments": ("Receptionist", "Treatment"),
                 "starter-field-service": ("Technician", None)}
        for starter, (role_name, priced) in plain.items():
            model = json.loads((self._input(starter) / "model.json").read_text(encoding="utf-8"))
            role = next(r for r in model["roles"] if r["name"] == role_name)
            for concept, operations in role["concepts"].items():
                self.assertNotIn("delete", operations, f"{starter} {role_name} {concept}")
            if priced:
                self.assertEqual(["read"], role["concepts"][priced], f"{starter} {role_name} {priced}")


if __name__ == "__main__":
    unittest.main()
