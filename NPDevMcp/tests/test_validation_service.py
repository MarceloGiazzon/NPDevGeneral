"""Tests for NPDevMcp/validation_service.py -- the local validation service (Path A REST + Path B MCP).

Stdlib unittest, no new dependency. The service runs in a thread on port 0; the validator is an
injected fake (fast, deterministic) except ONE test that uses the real warm jar and is skipped when
the jar or Java is absent. Run with:
    python -m unittest NPDevMcp.tests.test_validation_service -v
or  python -m unittest discover -s NPDevMcp/tests -p "test_validation_service.py" -v

Portable-tooling note: no literal in this file may look like a drive-letter path; every path comes
from tempfile/Path at run time.
"""

from __future__ import annotations

import copy
import hashlib
import http.client
import json
import os
import shutil
import tempfile
import threading
import subprocess
import sys
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import server  # noqa: E402
import validation_service as vs  # noqa: E402

_FIXTURE = Path(__file__).resolve().parent / "fixtures" / "validator" / "valid-minimal.json"
_MCP_DIR = Path(__file__).resolve().parent.parent
_RESPONSE_SCHEMA = Path(__file__).resolve().parents[2] / "schemas" / "ai" / "npdev-validation-service-response.schema.json"


def _diag(severity: str, code: str, path: str = "$", message: str = "m", **extra) -> dict:
    return {"layer": "semantic", "severity": severity, "code": code, "message": message, "path": path, **extra}


def _report(diags: list, model: str = "model.json") -> dict:
    errors = sum(1 for d in diags if d["severity"] == "error")
    warnings = sum(1 for d in diags if d["severity"] == "warning")
    status = "failed" if errors else ("warning" if warnings else "passed")
    return {"contractVersion": "npdev-validation-report.v2", "status": status, "model": model,
            "summary": {"errors": errors, "warnings": warnings}, "diagnostics": diags}


class FakeValidator:
    """A validate_fn that records what it was handed and answers from a canned report."""

    def __init__(self, diags=None, exit_code=None, report="auto", raises=None, gate=None, entered=None,
                 message_with_dir=False):
        self.diags = diags or []
        self.exit_code = exit_code
        self.report = report
        self.raises = raises
        self.gate = gate
        self.entered = entered
        self.message_with_dir = message_with_dir
        self.calls: list = []

    def __call__(self, model_path: Path):
        self.calls.append({"path": model_path, "content": json.loads(model_path.read_text(encoding="utf-8"))})
        if self.entered is not None:
            self.entered.set()
        if self.gate is not None:
            self.gate.wait(10)
        if self.raises is not None:
            raise self.raises
        if self.report is None:
            return 1, None, "boom in " + str(model_path.parent)
        diags = list(self.diags)
        if self.message_with_dir:
            diags.append(_diag("error", "leak", message="see " + str(model_path.parent) + " for details"))
        report = _report(diags, model=str(model_path)) if self.report == "auto" else self.report
        code = self.exit_code if self.exit_code is not None else (2 if report.get("status") == "failed" else 0)
        return code, report, ""


class _Served:
    """Context manager: a service on 127.0.0.1:<free port> in a thread."""

    def __init__(self, service: vs.ValidationService):
        self.service = service
        self.httpd = vs.make_server(service, "127.0.0.1", 0)
        self.port = self.httpd.server_address[1]
        self._thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)

    def __enter__(self) -> "_Served":
        self._thread.start()
        return self

    def __exit__(self, *exc) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()
        self._thread.join(5)

    def call(self, method: str, path: str, body=None, headers=None):
        data = body.encode("utf-8") if isinstance(body, str) else body
        request = urllib.request.Request(f"http://127.0.0.1:{self.port}{path}", data=data, method=method,
                                         headers=headers or {})
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                return response.status, dict(response.headers), response.read()
        except urllib.error.HTTPError as error:
            return error.code, dict(error.headers), error.read()

    def post_model(self, model, query="", content_type="application/json"):
        body = model if isinstance(model, (str, bytes)) else json.dumps(model)
        status, headers, raw = self.call("POST", "/api/validate" + query, body, {"Content-Type": content_type})
        return status, headers, json.loads(raw.decode("utf-8"))

    def rpc(self, token: str, message, headers=None):
        body = message if isinstance(message, (str, bytes)) else json.dumps(message)
        merged = {"Content-Type": "application/json"}
        merged.update(headers or {})
        status, hdrs, raw = self.call("POST", f"/mcp/{token}", body, merged)
        return status, hdrs, (json.loads(raw.decode("utf-8")) if raw else None)


def _service(validator=None, **kwargs) -> vs.ValidationService:
    kwargs.setdefault("validator_name", "fake")
    return vs.ValidationService(validate_fn=validator or FakeValidator(), **kwargs)


def _model() -> dict:
    return json.loads(_FIXTURE.read_text(encoding="utf-8"))


# ---------------------------------------------------------------------------
# Pure helpers
# ---------------------------------------------------------------------------

class PureHelpersTest(unittest.TestCase):
    def test_sanitize_replaces_the_scratch_dir_in_both_slash_spellings_and_any_case(self):
        scratch = Path(tempfile.mkdtemp(prefix="npdev-validator-"))
        self.addCleanup(shutil.rmtree, str(scratch), True)
        text = str(scratch)
        variants = [text, text.replace("\\", "/"), text.upper(), text.lower(), text.replace("\\", "\\\\")]
        for variant in variants:
            cleaned = vs.sanitize(f"error in {variant}{os.sep}model.json line 3", scratch)
            self.assertIn("<model-dir>", cleaned, variant)
            self.assertNotIn(scratch.name.lower(), cleaned.lower(), variant)

    def test_sanitize_hides_a_user_home_directory_even_without_a_root(self):
        home_like = "/home/someone/projects/x"
        self.assertEqual("see <user-dir>/projects/x", vs.sanitize("see " + home_like))

    def test_next_step_sentences(self):
        self.assertEqual("The model is valid. You can stop.", vs.next_step("passed"))
        self.assertIn("5 warnings", vs.next_step("warning", {"warnings": 5}))
        self.assertIn("Fix the 2 errors", vs.next_step("failed", {"errors": 2}))
        self.assertIn("1 error below", vs.next_step("failed", {"errors": 1}))
        self.assertIn("line 12, column 5", vs.next_step("rejected", None, "invalid_json", line=12, column=5))
        for code in ("too_large", "busy", "validator_unavailable", "internal_error", "unsupported_media_type"):
            self.assertTrue(vs.next_step("rejected", None, code))

    def test_build_response_orders_errors_first_cuts_and_omits_empty_fields(self):
        diags = [_diag("warning", "w1"), _diag("error", "e1", hint="did you mean X"), _diag("warning", "w2"),
                 _diag("error", "e2", suggestedFix="")]
        payload = vs.build_service_response(_report(diags), max_diagnostics=3)
        self.assertEqual(["e1", "e2", "w1"], [d["code"] for d in payload["diagnostics"]])
        self.assertEqual({"shown": 3, "omitted": 1}, payload["truncated"])
        self.assertNotIn("suggestedFix", payload["diagnostics"][1])
        self.assertEqual("did you mean X", payload["diagnostics"][0]["hint"])
        self.assertEqual({"errors": 2, "warnings": 2}, payload["summary"])

    def test_build_response_severity_error_hides_warnings_without_marking_them_truncated(self):
        payload = vs.build_service_response(_report([_diag("error", "e"), _diag("warning", "w")]), severity="error")
        self.assertEqual(["e"], [d["code"] for d in payload["diagnostics"]])
        self.assertIsNone(payload["truncated"])

    def test_build_response_never_carries_the_model_path(self):
        scratch = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, str(scratch), True)
        report = _report([_diag("error", "e", message=f"bad file {scratch}")], model=str(scratch / "model.json"))
        payload = vs.build_service_response(report, temp_dir=scratch, full=True)
        self.assertEqual("model.json", payload["report"]["model"])
        self.assertNotIn(scratch.name, json.dumps(payload))

    def test_build_response_keeps_auto_fixable_a_list_when_the_cli_reports_an_object(self):
        auto = {"count": 1, "rules": ["r"], "command": "npdev normalize desire-paths model.json --output model.json"}
        self.assertEqual([auto], vs.build_service_response({**_report([]), "autoFixable": auto})["autoFixable"])
        self.assertEqual([], vs.build_service_response(_report([]))["autoFixable"])

    def test_parse_model_text_variants(self):
        self.assertEqual({"a": 1}, vs.parse_model_text(b'\xef\xbb\xbf{"a": 1}'))  # BOM tolerated
        self.assertEqual({"a": 1}, vs.parse_model_text('{"model": {"a": 1}}'))  # envelope
        self.assertEqual({"model": 1, "x": 2}, vs.parse_model_text('{"model": 1, "x": 2}'))  # not an envelope
        for bad, code in ((b"[1]", "not_an_object"), (b'{"model": 3}', "not_an_object"),
                          (b'{"a": NaN}', "invalid_json"), (b"\xff\xfe", "invalid_json"),
                          (b"{" * 100000, "invalid_json")):
            with self.assertRaises(vs.Rejection) as caught:
                vs.parse_model_text(bad)
            self.assertEqual(code, caught.exception.code, bad[:20])
            self.assertEqual(422, caught.exception.http_status)

    def test_media_type_and_origin_rules(self):
        for ok in (None, "", "application/json", "application/json; charset=utf-8", "text/plain", "application/vnd.x+json"):
            self.assertTrue(vs.media_type_ok(ok), ok)
        for bad in ("application/x-www-form-urlencoded", "application/octet-stream", "image/png"):
            self.assertFalse(vs.media_type_ok(bad), bad)
        for ok in (None, "", "https://claude.ai", "https://chatgpt.com", "https://chat.mistral.ai",
                   "http://localhost:3000", "http://127.0.0.1:8780", "https://www.claude.ai"):
            self.assertTrue(vs.origin_allowed(ok), ok)
        for bad in ("https://evil.example", "null", "http://claude.ai", "https://claude.ai.evil.example", "garbage"):
            self.assertFalse(vs.origin_allowed(bad), bad)

    def test_rate_limiter_minute_and_hour_windows_with_an_injected_clock(self):
        now = [1000.0]
        limiter = vs.RateLimiter(per_minute=3, per_hour=5, clock=lambda: now[0])
        self.assertEqual([0, 0, 0], [limiter.check("a") for _ in range(3)])
        self.assertGreater(limiter.check("a"), 0)  # 4th inside the minute
        self.assertEqual(0, limiter.check("b"))  # other keys are independent
        now[0] += 61
        self.assertEqual(0, limiter.check("a"))
        self.assertEqual(0, limiter.check("a"))
        self.assertGreater(limiter.check("a"), 0)  # the hourly cap (5) is hit

    def test_token_store_picks_up_a_rotated_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "token.txt"
            first = vs.load_or_create_token(path)
            store = vs.TokenStore(path=path)
            self.assertTrue(store.matches(first))
            self.assertFalse(store.matches(first + "x"))
            self.assertEqual(first, vs.load_or_create_token(path))  # stable
            second = vs.load_or_create_token(path, rotate=True)
            os.utime(path, (os.path.getmtime(path) + 5, os.path.getmtime(path) + 5))
            self.assertNotEqual(first, second)
            self.assertTrue(store.matches(second))
            self.assertFalse(store.matches(first))

    def test_access_log_rotates_and_never_holds_a_body(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "logs" / "access.log"
            service = _service(log_path=log)
            service.log_access("POST", "/api/validate", 200, 12, 345, "passed", "https://x.example", "10.0.0.1")
            line = log.read_text(encoding="utf-8").strip()
            self.assertIn("POST /api/validate 200 12ms 345b passed", line)
            with patch.object(vs, "ACCESS_LOG_MAX_BYTES", 10):
                service.log_access("GET", "/", 200, 1, 0, "-", "", "")
                service.log_access("GET", "/", 200, 1, 0, "-", "", "")
            self.assertTrue((Path(tmp) / "logs" / "access.log.1").exists())


# ---------------------------------------------------------------------------
# Path A: REST
# ---------------------------------------------------------------------------

class RestApiTest(unittest.TestCase):
    def test_health(self):
        with _Served(_service(max_concurrent=2)) as srv:
            status, headers, raw = srv.call("GET", "/api/health")
        body = json.loads(raw)
        self.assertEqual(200, status)
        self.assertEqual({"status": "ok", "validator": "fake", "version": vs.SERVICE_VERSION, "busy": 0,
                          "maxConcurrent": 2, "mcp": False}, body)
        self.assertEqual("*", headers["Access-Control-Allow-Origin"])

    def test_passed_warning_and_failed(self):
        cases = (([], "passed", 0), ([_diag("warning", "w")], "warning", 0),
                 ([_diag("warning", "w"), _diag("error", "e")], "failed", 2))
        for diags, expected, _ in cases:
            with _Served(_service(FakeValidator(diags))) as srv:
                status, _, body = srv.post_model(_model())
            self.assertEqual(200, status)
            self.assertEqual(expected, body["status"])
            self.assertEqual(vs.CONTRACT, body["contractVersion"])
        self.assertEqual("error", body["diagnostics"][0]["severity"])  # errors before warnings

    def test_truncation_severity_filter_and_clamping_via_query(self):
        diags = [_diag("error", f"e{i}") for i in range(3)] + [_diag("warning", f"w{i}") for i in range(4)]
        with _Served(_service(FakeValidator(diags))) as srv:
            _, _, body = srv.post_model(_model(), "?maxDiagnostics=5")
            self.assertEqual({"shown": 5, "omitted": 2}, body["truncated"])
            _, _, body = srv.post_model(_model(), "?severity=error")
            self.assertEqual(3, len(body["diagnostics"]))
            self.assertIsNone(body["truncated"])
            _, _, body = srv.post_model(_model(), "?maxDiagnostics=0")
            self.assertEqual(1, len(body["diagnostics"]))
            _, _, body = srv.post_model(_model(), "?maxDiagnostics=banana")
            self.assertEqual(7, len(body["diagnostics"]))

    def test_invalid_json_gets_line_and_column_and_an_array_is_not_an_object(self):
        with _Served(_service()) as srv:
            status, _, body = srv.post_model('{\n  "a": 1,\n  oops\n}')
            self.assertEqual((422, "rejected", "invalid_json"), (status, body["status"], body["code"]))
            self.assertEqual((3, 3), (body["line"], body["column"]))
            self.assertIn("line 3, column 3", body["nextStep"])
            status, _, body = srv.post_model("[1, 2]")
            self.assertEqual((422, "not_an_object"), (status, body["code"]))

    def test_envelope_is_accepted_and_text_plain_too(self):
        validator = FakeValidator()
        with _Served(_service(validator)) as srv:
            status, _, body = srv.post_model({"model": _model()}, content_type="text/plain")
        self.assertEqual((200, "passed"), (status, body["status"]))
        self.assertEqual(_model(), validator.calls[0]["content"])

    def test_the_validator_sees_the_reserialised_model_in_a_scratch_dir_that_is_removed(self):
        validator = FakeValidator()
        with _Served(_service(validator)) as srv:
            srv.post_model(_model())
        path = validator.calls[0]["path"]
        self.assertEqual("model.json", path.name)
        self.assertFalse(path.parent.exists())

    def test_too_large_unsupported_media_and_missing_length(self):
        with _Served(_service(max_body_bytes=1000)) as srv:
            status, _, body = srv.post_model("x" * 5000)
            self.assertEqual((413, "too_large"), (status, body["code"]))
            status, _, body = srv.post_model("{}", content_type="application/x-www-form-urlencoded")
            self.assertEqual((415, "unsupported_media_type"), (status, body["code"]))
            conn = http.client.HTTPConnection("127.0.0.1", srv.port, timeout=10)
            conn.putrequest("POST", "/api/validate")
            conn.putheader("Content-Type", "application/json")
            conn.endheaders()
            reply = conn.getresponse()
            self.assertEqual(411, reply.status)
            self.assertEqual("length_required", json.loads(reply.read())["code"])
            conn.close()

    def test_a_three_megabyte_body_is_413_at_the_default_limit(self):
        with _Served(_service()) as srv:
            status, _, body = srv.post_model('{"a": "' + "x" * (3 * 1024 * 1024) + '"}')
        self.assertEqual((413, "too_large"), (status, body["code"]))

    def test_chunked_bodies_are_read_and_bounded(self):
        with _Served(_service(FakeValidator(), max_body_bytes=4000)) as srv:
            conn = http.client.HTTPConnection("127.0.0.1", srv.port, timeout=10)
            conn.request("POST", "/api/validate", body=iter([b'{"a":', b' 1}']), encode_chunked=True,
                         headers={"Content-Type": "application/json"})
            reply = conn.getresponse()
            self.assertEqual(200, reply.status)
            conn.close()
            conn = http.client.HTTPConnection("127.0.0.1", srv.port, timeout=10)
            conn.request("POST", "/api/validate", body=iter([b"x" * 3000, b"x" * 3000]), encode_chunked=True,
                         headers={"Content-Type": "application/json"})
            self.assertEqual(413, conn.getresponse().status)
            conn.close()

    def test_busy_validator_answers_429_with_retry_after_after_the_queue_timeout(self):
        gate, entered = threading.Event(), threading.Event()
        validator = FakeValidator(gate=gate, entered=entered)
        with _Served(_service(validator, max_concurrent=1, queue_timeout=0.3)) as srv:
            first = {}
            worker = threading.Thread(target=lambda: first.update(r=srv.post_model(_model())))
            worker.start()
            self.assertTrue(entered.wait(10))
            self.assertEqual(1, json.loads(srv.call("GET", "/api/health")[2])["busy"])
            status, headers, body = srv.post_model(_model())
            gate.set()
            worker.join(10)
        self.assertEqual((429, "busy"), (status, body["code"]))
        self.assertEqual(str(vs.RETRY_AFTER_SECONDS), headers["Retry-After"])
        self.assertEqual(200, first["r"][0])
        self.assertEqual(1, len(validator.calls))  # the second never reached the validator

    def test_failures_are_503_or_500_and_never_carry_a_stack_trace_or_a_path(self):
        cases = (
            (FakeValidator(report=None), 503, "validator_unavailable"),
            (FakeValidator(exit_code=1), 503, "validator_unavailable"),
            (FakeValidator(raises=vs.ValidatorUnavailable("validation took too long")), 503, "validator_unavailable"),
            (FakeValidator(raises=RuntimeError("secret detail")), 500, "internal_error"),
        )
        for validator, http_status, code in cases:
            with _Served(_service(validator)) as srv:
                status, _, raw = srv.call("POST", "/api/validate", json.dumps(_model()),
                                          {"Content-Type": "application/json"})
            text = raw.decode("utf-8")
            self.assertEqual((http_status, code), (status, json.loads(text)["code"]), code)
            for forbidden in ("Traceback", "RuntimeError", "secret detail", "npdev-validator-"):
                self.assertNotIn(forbidden, text)

    def test_sanitising_the_scratch_dir_in_model_and_messages(self):
        validator = FakeValidator(diags=[_diag("error", "x")], message_with_dir=True)
        with _Served(_service(validator)) as srv:
            _, _, plain = srv.post_model(_model())
            _, _, full = srv.post_model(_model(), "?full=1")
        for body, call in zip((plain, full), validator.calls):
            self.assertNotIn(call["path"].parent.name, json.dumps(body))
        self.assertIn("<model-dir>", json.dumps(plain))
        self.assertEqual("model.json", full["report"]["model"])
        self.assertNotIn("model", {k for k in plain})  # the v2 `model` key is never passed through

    def test_cors_preflight_and_post(self):
        with _Served(_service()) as srv:
            status, headers, _ = srv.call("OPTIONS", "/api/validate", None, {
                "Origin": "https://some.page", "Access-Control-Request-Method": "POST"})
            self.assertEqual(204, status)
            for name, value in (("Access-Control-Allow-Origin", "*"), ("Access-Control-Allow-Methods", "GET, POST, OPTIONS"),
                                ("Access-Control-Allow-Headers", "Content-Type"), ("Access-Control-Max-Age", "600"),
                                ("Access-Control-Allow-Private-Network", "true")):
                self.assertEqual(value, headers.get(name), name)
            status, headers, _ = srv.call("POST", "/api/validate", "{}", {"Content-Type": "text/plain"})
            self.assertEqual("*", headers["Access-Control-Allow-Origin"])

    def test_page_schema_and_unknown_routes(self):
        with _Served(_service()) as srv:
            status, headers, raw = srv.call("GET", "/")
            self.assertEqual(200, status)
            self.assertIn("text/html", headers["Content-Type"])
            self.assertIn(b"NPDEV_VALIDATION_RESULT", raw)
            status, _, raw = srv.call("GET", "/api/schema/model")
            self.assertEqual(200, status)
            self.assertIn("$schema", json.loads(raw))
            status, _, raw = srv.call("GET", "/nope")
            self.assertEqual((404, "not_found"), (status, json.loads(raw)["code"]))
            status, headers, _ = srv.call("GET", "/api/validate")
            self.assertEqual((405, "POST, OPTIONS"), (status, headers["Allow"]))

    def test_mcp_routes_do_not_exist_without_the_flag(self):
        with _Served(_service(tokens=vs.TokenStore("tok"))) as srv:
            self.assertEqual(404, srv.call("POST", "/mcp/tok", "{}")[0])

    def test_run_cli_without_env_is_unchanged_and_with_env_passes_it(self):
        class _Done:
            returncode = 0
            stdout = ""
            stderr = ""

        with patch.object(server.subprocess, "run", return_value=_Done()) as run:
            server.run_cli(["x"])
            self.assertNotIn("env", run.call_args.kwargs)
            server.run_cli(["x"], env={"A": "1"})
            self.assertEqual({"A": "1"}, run.call_args.kwargs["env"])

    def test_the_cli_validator_switches_the_journal_off_unless_asked(self):
        seen = {}

        def fake_run_cli(args, timeout=600, env=None):
            seen["env"] = env
            seen["args"] = args
            report = Path(args[args.index("--report") + 1])
            report.write_text(json.dumps(_report([])), encoding="utf-8")
            return {"ok": True, "exitCode": 0, "stdout": "", "stderr": ""}

        with tempfile.TemporaryDirectory() as tmp, patch.object(server, "run_cli", fake_run_cli):
            model = Path(tmp) / "model.json"
            model.write_text("{}", encoding="utf-8")
            code, report, _ = vs.make_cli_validator()(model)
            self.assertEqual((0, "passed"), (code, report["status"]))
            self.assertEqual("0", seen["env"]["NPDEV_AI_CAPTURE"])
            vs.make_cli_validator(capture=True)(model)
            self.assertNotEqual("0", seen["env"].get("NPDEV_AI_CAPTURE"))

    def test_a_cli_timeout_is_validator_unavailable(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(
                server, "run_cli", lambda *a, **k: {"ok": False, "error": "cli timed out after 60s"}):
            model = Path(tmp) / "model.json"
            model.write_text("{}", encoding="utf-8")
            with self.assertRaises(vs.ValidatorUnavailable):
                vs.make_cli_validator()(model)

    def test_responses_match_the_published_json_schema(self):
        from jsonschema import Draft202012Validator

        validator = Draft202012Validator(json.loads(_RESPONSE_SCHEMA.read_text(encoding="utf-8")))
        diags = [_diag("error", "e", hint="h"), _diag("warning", "w")]
        bodies = []
        with _Served(_service(FakeValidator(diags))) as srv:
            bodies.append(srv.post_model(_model())[2])
            bodies.append(srv.post_model(_model(), "?maxDiagnostics=1&full=1")[2])
            bodies.append(srv.post_model("{ nope")[2])
            bodies.append(srv.post_model("[]")[2])
        with _Served(_service(FakeValidator(report=None))) as srv:
            bodies.append(srv.post_model(_model())[2])
        for body in bodies:
            self.assertEqual([], [e.message for e in validator.iter_errors(body)], body)


def _have_toolchain() -> bool:
    try:
        jar, java = vs.find_toolchain()
        return bool(jar and java)
    except Exception:  # noqa: BLE001 -- no CLI import / no jar: the real test is skipped, nothing else
        return False


@unittest.skipUnless(_have_toolchain(), "needs the staged npdev-ai-tools.jar and Java")
class PackValidationTest(unittest.TestCase):
    """REG-352: a body with a top-level string `pack` is a pack.json: the relay's static checks, then a probe application."""

    @staticmethod
    def _pack(**changes) -> dict:
        pack = {"dslVersion": "3.0.0", "pack": "ratings", "version": "1.0.0", "namespace": "com.example.ratings",
                "description": "Star ratings with a comment.", "category": "other",
                "concepts": [{"name": "Rating", "ui": {"label": "Rating"},
                              "fields": [{"name": "id", "type": "uuid", "id": True, "required": True},
                                         {"name": "stars", "type": "integer", "required": True, "ui": {"label": "Stars"}}],
                              "access": {"read": "authorAccount == $user.id || $user.roles.contains('Manager')",
                                         "write": "authorAccount == $user.id"}}]}
        pack.update(changes)
        return pack

    def test_a_pack_checked_alone_gets_the_lint_findings_a_model_gets(self):
        pack = self._pack()
        pack["concepts"][0]["access"]["write"] = "$user.roles.contains('Writer') && authorAccount == $user.id"
        with _Served(_service(FakeValidator())) as srv:
            bad = srv.post_model(pack)[2]
            good = srv.post_model(self._pack())[2]
        self.assertEqual(("warning", "pack", ["LINT_OWNER_WRITE_NO_BLANK"]),
                         (bad["status"], bad["kind"], [d["code"] for d in bad["diagnostics"]]))
        self.assertEqual("/concepts/Rating/access/write", bad["diagnostics"][0]["path"])
        self.assertEqual(("passed", []), (good["status"], good["diagnostics"]))

    def test_a_dash_inside_the_quoted_text_does_not_cut_the_message(self):
        with _Served(_service(FakeValidator())) as srv:
            body = srv.post_model(self._pack(description="Anotações - só da pessoa"))[2]
        said = body["diagnostics"][0]
        self.assertIn('"Anotações - só da pessoa" is not English', said["message"])
        self.assertEqual("write it in English", said["hint"])

    def test_a_good_pack_is_checked_through_a_probe_application_that_imports_it(self):
        seen = {}

        def validator(path: Path):
            seen["model"] = json.loads(path.read_text(encoding="utf-8"))
            seen["pack_file"] = (path.parent / "packs" / "ratings" / "pack.json").is_file()
            return 0, _report([]), ""

        with _Served(_service(validator)) as srv:
            status, _, body = srv.post_model(self._pack())
        self.assertEqual((200, "passed", "pack"), (status, body["status"], body["kind"]))
        self.assertEqual("packs/ratings/pack.json", seen["model"]["packs"][0]["$ref"])
        self.assertTrue(seen["pack_file"])
        self.assertIn("The pack is valid", body["nextStep"])
        self.assertNotIn("model", body["nextStep"].lower())

    def test_a_pack_that_uses_roles_gets_them_bound_in_the_probe_application(self):
        seen = {}

        def validate(path):
            seen["model"] = json.loads(path.read_text(encoding="utf-8"))
            return 0, _report([]), ""
        pack = self._pack()
        pack["concepts"][0]["access"] = {"read": "true", "write": "role('raterManager')"}
        with _Served(_service(validate)) as srv:
            status, _, body = srv.post_model(pack)
        self.assertEqual((200, "passed"), (status, body["status"]))
        self.assertIn("raterManager", json.dumps(seen["model"]["provides"]["roleBindings"]))

    def test_the_packs_it_needs_come_from_files_and_only_those_reach_the_probe(self):
        seen = {}

        def validator(path: Path):
            seen["packs"] = sorted(one.parent.name for one in path.parent.glob("packs/*/pack.json"))
            seen["lock"] = (path.parent / "npdev.lock").is_file()
            return 0, _report([]), ""

        needs = lambda name: [{"pack": name, "version": "^1.0"}]  # noqa: E731
        files = {"packs/base/pack.json": self._pack(pack="base", packs=needs("deeper")),
                 "packs/deeper/pack.json": self._pack(pack="deeper"), "packs/unrelated/pack.json": self._pack(pack="unrelated")}
        status, payload = _service(validator).validate_raw(json.dumps({"model": self._pack(packs=needs("base")), "files": files}))
        self.assertEqual((200, "passed", "pack"), (status, payload["status"], payload["kind"]))
        self.assertEqual({"packs": ["base", "deeper", "ratings"], "lock": True}, seen)

    def test_a_pack_with_a_wrong_type_gets_an_answer(self):
        for change in ({"concepts": 5}, {"requires": "x"}):
            with _Served(_service(lambda path: (0, _report([]), ""))) as srv:
                status, _, body = srv.post_model(self._pack(**change))
            self.assertEqual((200, "failed", "pack"), (status, body["status"], body["kind"]), change)
            self.assertIn("wrong JSON type", body["diagnostics"][0]["message"])

    def test_a_role_naming_the_packs_own_concept_is_refused_with_the_way_out_before_the_validator_runs(self):
        fake = FakeValidator()
        pack = self._pack(roles=[{"name": "Rater", "concepts": {"Rating": ["read", "create"]}}])
        with _Served(_service(fake)) as srv:
            status, _, body = srv.post_model(pack)
        self.assertEqual((200, "failed", "pack"), (status, body["status"], body["kind"]))
        self.assertEqual([], fake.calls)
        first = body["diagnostics"][0]
        self.assertEqual(("error", "roles"), (first["severity"], first["path"]))
        self.assertIn('"Rating"', first["message"])
        self.assertIn("$user.roles.contains('Manager')", first["hint"])
        self.assertIn("pack.json", body["nextStep"])

    def test_a_label_that_is_not_english_is_refused_and_named(self):
        pack = self._pack()
        pack["concepts"][0]["ui"]["label"] = "Avaliação"
        with _Served(_service(FakeValidator())) as srv:
            _, _, body = srv.post_model(pack)
        self.assertEqual("failed", body["status"])
        self.assertTrue(any("Avaliação" in d["message"] for d in body["diagnostics"]), body["diagnostics"])

    def test_a_pack_id_that_could_walk_out_of_the_scratch_folder_is_refused(self):
        fake = FakeValidator()
        with _Served(_service(fake)) as srv:
            _, _, body = srv.post_model(self._pack(pack="../evil"))
        self.assertEqual("failed", body["status"])
        self.assertEqual([], fake.calls)

    def test_a_model_is_unchanged_and_has_no_kind(self):
        with _Served(_service(FakeValidator())) as srv:
            _, _, body = srv.post_model(_model())
        self.assertNotIn("kind", body)

    def test_the_pack_schema_is_served_and_the_tool_names_the_pack_route(self):
        with _Served(_service()) as srv:
            status, _, raw = srv.call("GET", "/api/schema/pack")
        self.assertEqual(200, status)
        self.assertIn("pack", json.loads(raw)["properties"])
        self.assertIn("PACK", vs.REMOTE_TOOL_INDEX["npdev_validate"]["description"])
        result = vs._remote_get_schema({"schema_name": "pack"})
        self.assertFalse(result.get("isError"))
        self.assertIn('"pack"', result["content"][0]["text"])


class RealValidatorTest(unittest.TestCase):
    """The one end-to-end test: the real warm jar through the real CLI."""

    def test_valid_model_passes_and_a_broken_reference_fails(self):
        service = vs.ValidationService(validate_fn=vs.make_cli_validator(), validator_name="warm-jar")
        with _Served(service) as srv:
            status, _, body = srv.post_model(_model())
            self.assertEqual(200, status)
            self.assertIn(body["status"], ("passed", "warning"), body)
            broken = copy.deepcopy(_model())
            broken["bogusKey"] = 1
            status, _, body = srv.post_model(broken)
            self.assertEqual((200, "failed"), (status, body["status"]))
            self.assertGreaterEqual(body["summary"]["errors"], 1)
            self.assertNotIn(str(Path(tempfile.gettempdir())).lower(), json.dumps(body).lower())


# ---------------------------------------------------------------------------
# Path B: MCP
# ---------------------------------------------------------------------------

TOKEN = "test-token-123"


def _mcp_service(validator=None, **kwargs) -> vs.ValidationService:
    kwargs.setdefault("mcp", True)
    kwargs.setdefault("tokens", vs.TokenStore(TOKEN))
    return _service(validator, **kwargs)


def _call(msg_id, name, arguments=None):
    return {"jsonrpc": "2.0", "id": msg_id, "method": "tools/call", "params": {"name": name, "arguments": arguments or {}}}


class SeveralFilesTest(unittest.TestCase):
    MODEL = {"namespace": "a.b", "dslVersion": "3.0.0", "version": "1.0", "concepts": [{"$ref": "fragments/thing.json"}]}
    THING = {"concepts": [{"name": "Thing", "fields": [{"name": "code", "type": "string"}]}]}

    def ask(self, body, validator=None):
        fake = validator or FakeValidator()
        service = vs.ValidationService(validate_fn=fake)
        return (*service.validate_raw(json.dumps(body)), fake)

    def test_every_file_is_laid_out_beside_the_model(self):
        seen = {}

        def validator(path):
            seen.update({str(one.relative_to(path.parent)).replace(os.sep, "/"): json.loads(one.read_text(encoding="utf-8"))
                         for one in path.parent.rglob("*.json")})
            return 0, _report([]), ""

        code, payload, _ = self.ask({"model": self.MODEL, "files": {"./fragments/thing.json": json.dumps(self.THING)}}, validator)
        self.assertEqual((200, "passed"), (code, payload["status"]))
        self.assertEqual({"model.json": self.MODEL, "fragments/thing.json": self.THING}, seen)

    def test_a_chosen_folder_keeps_its_own_name(self):
        _, payload, fake = self.ask({"files": {"Shop/model.json": self.MODEL, "Shop/fragments/thing.json": self.THING}})
        self.assertEqual("passed", payload["status"])
        self.assertEqual("Shop", fake.calls[0]["path"].parent.name)

    def test_no_name_leaves_the_folder(self):
        for name in ("../x.json", "a/../../x.json", "..\\x.json", "C" + ":/x.json", ".. /x.json", "a:b.json", ""):
            code, payload, fake = self.ask({"model": self.MODEL, "files": {name: {}}})
            self.assertEqual((422, "bad_request", []), (code, payload["code"], fake.calls), name)
        # An absolute name is taken as relative to the model's folder.
        _, _, fake = self.ask({"model": self.MODEL, "files": {"/x.json": {}}})
        self.assertEqual(1, len(fake.calls))

    def test_one_name_for_a_file_and_a_folder_is_refused(self):
        code, payload, _ = self.ask({"model": self.MODEL, "files": {"a.json": {}, "a.json/b.json": {}}})
        self.assertEqual((422, "bad_request"), (code, payload["code"]))

    def test_every_missing_file_is_named_at_once(self):
        model = {**self.MODEL, "packs": [{"$ref": "packs/p/pack.json"}]}
        fake = FakeValidator([_diag("error", "x", message="Referenced model fragment not found: fragments/thing.json")], exit_code=2)
        _, payload, _ = self.ask({"model": model, "files": {"packs/p/pack.json": {"concepts": [{"$ref": "c.json"}]}}}, fake)
        self.assertIn("2 files that did not arrive: fragments/thing.json, packs/p/c.json.", payload["nextStep"])
        _, payload, _ = self.ask(self.MODEL, fake)
        self.assertIn("1 file that did not arrive: fragments/thing.json.", payload["nextStep"])

    def test_a_pack_needed_by_a_pack_is_named_unless_the_model_imports_it(self):
        files = {"model.json": json.dumps({"packs": [{"$ref": "a.json"}, {"$ref": "b.json"}]}), "b.json": json.dumps({"pack": "b"}),
                 "a.json": json.dumps({"pack": "a", "packs": [{"pack": "b"}, {"pack": "c"}, {"pack": "d", "from": "npr:d@1"}]})}
        self.assertEqual(["packs/c/pack.json"], vs.missing_files(files, "model.json"))
        self.assertEqual(["Shop/packs/c/pack.json"], vs.missing_files({f"Shop/{k}": v for k, v in files.items()}, "Shop/model.json"))

    def test_the_lock_follows_the_packs_that_arrived(self):
        pack, seen = {"pack": "b", "version": "1.0.0"}, {}
        lock = {"packs": {"b": {"resolvedVersion": "1.0.0", "digest": "sha256:0", "sourcePath": "packs/b/pack.json"},
                          "out": {"digest": "sha256:0", "sourcePath": "../../x"}}}

        def validator(path):
            seen["lock"] = json.loads((path.parent / "npdev.lock").read_text(encoding="utf-8"))
            return 0, _report([]), ""

        text = json.dumps(pack, indent=3) + "\n"
        _, payload, _ = self.ask({"model": self.MODEL, "files": {"packs/b/pack.json": text, "npdev.lock": lock}}, validator)
        self.assertEqual("sha256:" + hashlib.sha256(text.encode()).hexdigest(), seen["lock"]["packs"]["b"]["digest"])
        self.assertEqual("sha256:0", seen["lock"]["packs"]["out"]["digest"])
        self.assertIn("npdev pack update", payload["nextStep"])


class McpTransportTest(unittest.TestCase):
    def test_an_unsupported_protocol_header_is_400_and_initialize_still_negotiates(self):
        listing = {"jsonrpc": "2.0", "id": 1, "method": "tools/list"}
        with _Served(_mcp_service()) as srv:
            for version in vs.MCP_SUPPORTED_VERSIONS:
                status, _, reply = srv.rpc(TOKEN, listing, {"MCP-Protocol-Version": version})
                self.assertEqual((200, True), (status, "result" in reply), version)
            for message in (listing, {"jsonrpc": "2.0", "method": "notifications/initialized"}):
                status, _, reply = srv.rpc(TOKEN, message, {"MCP-Protocol-Version": "2026-07-28"})
                self.assertEqual((400, -32000), (status, reply["error"]["code"]))
            status, _, reply = srv.rpc(TOKEN, {"jsonrpc": "2.0", "id": 1, "method": "initialize",
                                              "params": {"protocolVersion": "2026-07-28"}},
                                       {"MCP-Protocol-Version": "2026-07-28"})
            self.assertEqual((200, vs.MCP_LATEST_VERSION), (status, reply["result"]["protocolVersion"]))

    def test_initialize_negotiates_the_four_versions_and_falls_back_to_the_newest(self):
        self.assertEqual(("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05"), vs.MCP_SUPPORTED_VERSIONS)
        self.assertEqual("2025-11-25", vs.MCP_LATEST_VERSION)
        # server.py (stdio) and this service answer `initialize` from the same pair.
        self.assertEqual(server.MCP_SUPPORTED_VERSIONS, vs.MCP_SUPPORTED_VERSIONS)
        self.assertEqual(server.MCP_LATEST_VERSION, vs.MCP_LATEST_VERSION)
        with _Served(_mcp_service()) as srv:
            for asked in vs.MCP_SUPPORTED_VERSIONS:
                _, _, reply = srv.rpc(TOKEN, {"jsonrpc": "2.0", "id": 1, "method": "initialize",
                                              "params": {"protocolVersion": asked}})
                self.assertEqual(asked, reply["result"]["protocolVersion"])
            _, _, reply = srv.rpc(TOKEN, {"jsonrpc": "2.0", "id": 1, "method": "initialize",
                                          "params": {"protocolVersion": "1999-01-01"}})
            result = reply["result"]
            self.assertEqual("2025-11-25", result["protocolVersion"])
            self.assertEqual({"tools": {"listChanged": False}}, result["capabilities"])
            self.assertEqual("npdev-validator", result["serverInfo"]["name"])
            self.assertIn("npdev_validate", result["instructions"])
            self.assertNotIn("Mcp-Session-Id", srv.call("POST", f"/mcp/{TOKEN}", json.dumps(
                {"jsonrpc": "2.0", "id": 1, "method": "ping"}), {"Content-Type": "application/json"})[1])

    def test_notification_batch_and_garbage(self):
        with _Served(_mcp_service()) as srv:
            status, _, raw = srv.call("POST", f"/mcp/{TOKEN}", json.dumps(
                {"jsonrpc": "2.0", "method": "notifications/initialized"}), {"Content-Type": "application/json"})
            self.assertEqual((202, b""), (status, raw))
            _, _, reply = srv.rpc(TOKEN, [{"jsonrpc": "2.0", "id": 1, "method": "ping"}])
            self.assertEqual(-32600, reply["error"]["code"])
            _, _, reply = srv.rpc(TOKEN, "{ not json")
            self.assertEqual(-32700, reply["error"]["code"])
            _, _, reply = srv.rpc(TOKEN, {"jsonrpc": "2.0", "id": 9, "method": "resources/list"})
            self.assertEqual(-32601, reply["error"]["code"])

    def test_tools_list_is_exactly_the_allowlist_and_no_schema_asks_for_a_file(self):
        with _Served(_mcp_service()) as srv:
            _, _, reply = srv.rpc(TOKEN, {"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
        tools = reply["result"]["tools"]
        self.assertEqual({"npdev_validate", "npdev_core_context", "npdev_search_examples", "npdev_search_fix",
                          "npdev_check_support", "npdev_get_schema"}, {t["name"] for t in tools})
        # The stdio server's writing/building/file-reading tools must never appear remotely.
        self.assertFalse({t["name"] for t in tools} & {"npdev_generate", "npdev_build_and_run", "npdev_close_loop",
                                                       "npdev_author_submit", "npdev_graph_explain"})
        for tool in tools:
            for prop in tool["inputSchema"].get("properties", {}):
                if tool["name"] == "npdev_search_fix" and prop == "path":
                    continue  # the diagnostic's own JSON location, documented as such -- not a file
                if tool["name"] == "npdev_validate" and prop == "files":
                    continue  # the CONTENT of the model's other files, by relative name -- nothing is read from this computer
                self.assertNotRegex(prop, r"(?i)(path|file|dir|config|output|baseline|previous|repo)", tool["name"])
            self.assertEqual(sorted(tool["inputSchema"].get("properties", {})),
                             sorted(vs.REMOTE_TOOL_INDEX[tool["name"]]["args"]))

    def test_every_remote_tool_exists_in_the_stdio_server_so_names_cannot_drift(self):
        for name in vs.REMOTE_TOOL_INDEX:
            self.assertIn(name, server.TOOL_HANDLERS)

    def _tools_list(self) -> "list[dict]":
        with _Served(_mcp_service()) as srv:
            _, _, reply = srv.rpc(TOKEN, {"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
        return reply["result"]["tools"]

    def test_every_listed_tool_has_a_title_and_is_annotated_read_only(self):
        tools = self._tools_list()
        self.assertEqual(len(vs.REMOTE_TOOL_SPECS), len(tools))
        for tool in tools:
            self.assertTrue(tool["title"].strip(), tool["name"])
            # Only readers are served here, so the write-side hints are absent rather than guessed.
            self.assertEqual({"title": tool["title"], "readOnlyHint": True, "openWorldHint": False},
                             tool["annotations"], tool["name"])

    def test_the_stdio_servers_hints_for_the_shared_tools_agree_with_this_services(self):
        stdio = {t["name"]: t for t in server.TOOLS}
        for tool in self._tools_list():
            self.assertTrue(stdio[tool["name"]]["annotations"]["readOnlyHint"], tool["name"])

    def test_only_npdev_validate_declares_an_output_schema_and_it_is_the_published_one(self):
        tools = {t["name"]: t for t in self._tools_list()}
        self.assertEqual({"npdev_validate"}, {name for name, tool in tools.items() if "outputSchema" in tool})
        self.assertEqual(json.loads(_RESPONSE_SCHEMA.read_text(encoding="utf-8")), tools["npdev_validate"]["outputSchema"])

    def test_without_the_published_schema_file_the_tool_is_listed_with_no_output_schema(self):
        with patch.object(vs, "VALIDATE_OUTPUT_SCHEMA_FILE", "no-such-schema.json"):
            tools = {t["name"]: t for t in self._tools_list()}
        self.assertNotIn("outputSchema", tools["npdev_validate"])
        self.assertIn("annotations", tools["npdev_validate"])

    def test_validate_returns_structured_content_equal_to_its_text_and_inside_the_output_schema(self):
        from jsonschema import Draft202012Validator

        schema = Draft202012Validator(json.loads(_RESPONSE_SCHEMA.read_text(encoding="utf-8")))
        many = [_diag("error", f"e{i}") for i in range(30)]
        cases = [
            ("passed", FakeValidator([]), {"model": _model()}),
            ("failed", FakeValidator([_diag("error", "e", hint="h"), _diag("warning", "w")]), {"model": _model()}),
            ("warning", FakeValidator([_diag("warning", "w")]), {"model": json.dumps(_model())}),
            ("truncated", FakeValidator(many), {"model": _model(), "maxDiagnostics": 5}),
            ("rejected-json", FakeValidator(), {"model": "{ nope"}),
            ("rejected-type", FakeValidator(), {"model": 5}),
            ("rejected-missing", FakeValidator(), {}),
        ]
        for label, validator, arguments in cases:
            with _Served(_mcp_service(validator)) as srv:
                _, _, reply = srv.rpc(TOKEN, _call(1, "npdev_validate", arguments))
            result = reply["result"]
            payload = json.loads(result["content"][0]["text"])
            self.assertEqual(payload, result["structuredContent"], label)
            self.assertEqual([], [e.message for e in schema.iter_errors(result["structuredContent"])], label)
            # `failed` is a verdict (a normal result); only a refusal is a tool error.
            self.assertEqual(payload["status"] == "rejected", result["isError"], label)
            self.assertEqual(["content", "structuredContent", "isError"], list(result), label)

    def test_a_validator_crash_is_a_structured_refusal_but_a_crashing_tool_has_no_structured_content(self):
        from jsonschema import Draft202012Validator

        schema = Draft202012Validator(json.loads(_RESPONSE_SCHEMA.read_text(encoding="utf-8")))
        with _Served(_mcp_service(FakeValidator(raises=RuntimeError("boom")))) as srv:
            _, _, reply = srv.rpc(TOKEN, _call(1, "npdev_validate", {"model": _model()}))
        result = reply["result"]
        self.assertTrue(result["isError"])
        self.assertEqual("internal_error", result["structuredContent"]["code"])
        self.assertEqual([], [e.message for e in schema.iter_errors(result["structuredContent"])])

        def crash(_args):
            raise RuntimeError("boom")

        with _Served(_mcp_service(remote_handlers={"npdev_validate": crash})) as srv:
            _, _, reply = srv.rpc(TOKEN, _call(2, "npdev_validate", {"model": _model()}))
        result = reply["result"]
        self.assertTrue(result["isError"])
        self.assertNotIn("structuredContent", result)

    def test_validate_with_an_object_and_with_a_string_gives_the_same_result(self):
        diags = [_diag("error", "e1"), _diag("warning", "w1")]
        with _Served(_mcp_service(FakeValidator(diags))) as srv:
            _, _, as_object = srv.rpc(TOKEN, _call(1, "npdev_validate", {"model": _model()}))
            _, _, as_string = srv.rpc(TOKEN, _call(2, "npdev_validate", {"model": json.dumps(_model())}))
        first, second = as_object["result"], as_string["result"]
        self.assertFalse(first["isError"])  # `failed` is the model's fault, not the tool's
        parsed = [json.loads(r["content"][0]["text"]) for r in (first, second)]
        for payload in parsed:
            payload.pop("service")
        self.assertEqual(parsed[0], parsed[1])
        self.assertEqual("failed", parsed[0]["status"])

    def test_validate_rejections_are_tool_errors(self):
        with _Served(_mcp_service()) as srv:
            for arguments in ({"model": "{ nope"}, {"model": 5}, {}):
                _, _, reply = srv.rpc(TOKEN, _call(1, "npdev_validate", arguments))
                self.assertTrue(reply["result"]["isError"], arguments)
                self.assertEqual("rejected", json.loads(reply["result"]["content"][0]["text"])["status"])

    def test_default_diagnostic_count_is_the_smaller_mcp_default(self):
        diags = [_diag("error", f"e{i}") for i in range(30)]
        with _Served(_mcp_service(FakeValidator(diags))) as srv:
            _, _, reply = srv.rpc(TOKEN, _call(1, "npdev_validate", {"model": _model()}))
            payload = json.loads(reply["result"]["content"][0]["text"])
            self.assertEqual(vs.MCP_DEFAULT_MAX_DIAGNOSTICS, len(payload["diagnostics"]))
            self.assertEqual(10, payload["truncated"]["omitted"])

    def test_a_tool_outside_the_list_is_32602_and_extra_arguments_are_dropped(self):
        received = []
        handlers = {"npdev_core_context": lambda a: (received.append(dict(a)) or server._text("ok"))}
        with _Served(_mcp_service(remote_handlers=handlers)) as srv:
            for name in ("npdev_generate", "npdev_build_and_run", "does_not_exist"):
                _, _, reply = srv.rpc(TOKEN, _call(1, name, {"model_path": "x"}))
                self.assertEqual(-32602, reply["error"]["code"], name)
            _, _, reply = srv.rpc(TOKEN, _call(2, "npdev_core_context", {"variant": "compact", "refresh": True, "model_path": "x"}))
            self.assertFalse(reply["result"]["isError"])
            _, _, reply = srv.rpc(TOKEN, _call(3, "npdev_validate"))  # listed, but this service has no handler for it
            self.assertEqual(-32602, reply["error"]["code"])
        self.assertEqual([{"variant": "compact"}], received)

    def test_a_crashing_tool_reports_without_trace(self):
        def boom(_args):
            raise RuntimeError("secret detail")

        with _Served(_mcp_service(remote_handlers={"npdev_check_support": boom})) as srv:
            _, _, reply = srv.rpc(TOKEN, _call(1, "npdev_check_support", {"feature": "x"}))
        self.assertTrue(reply["result"]["isError"])
        self.assertNotIn("secret", json.dumps(reply))

    def test_tool_output_is_capped(self):
        with patch.object(vs, "TOOL_TEXT_CAP", 50), _Served(_mcp_service(remote_handlers={
                "npdev_check_support": lambda a: server._text("x" * 500)})) as srv:
            _, _, reply = srv.rpc(TOKEN, _call(1, "npdev_check_support", {"feature": "x"}))
        text = reply["result"]["content"][0]["text"]
        self.assertTrue(text.endswith("[truncated]"))
        self.assertLess(len(text), 100)

    def test_wrong_token_is_404_and_get_is_405(self):
        with _Served(_mcp_service()) as srv:
            self.assertEqual(404, srv.call("POST", "/mcp/wrong", "{}", {"Content-Type": "application/json"})[0])
            self.assertEqual(404, srv.call("POST", "/mcp/", "{}")[0])
            self.assertEqual(405, srv.call("GET", f"/mcp/{TOKEN}")[0])
            self.assertEqual(405, srv.call("DELETE", f"/mcp/{TOKEN}")[0])
            self.assertEqual(404, srv.call("GET", "/mcp/wrong")[0])  # nothing confirms the route exists

    def test_a_refusal_before_the_body_is_read_still_reaches_the_client(self):
        # 2026-11-20: a refusal sent before the body was read closed the socket with unread bytes -- a reset on
        # Windows, so the client saw WinError 10053 instead of the answer (a different test failed each gate run).
        # A body this size cannot fit in the socket buffers, so without the drain the reset is near-certain.
        big = "x" * (512 * 1024)
        with _Served(_mcp_service()) as srv:
            for _ in range(3):
                self.assertEqual(404, srv.call("POST", "/mcp/wrong", big, {"Content-Type": "application/json"})[0])
                status, _, _ = srv.rpc(TOKEN, big, {"Origin": "https://evil.example"})
                self.assertEqual(403, status)

    def test_origin_guard_and_no_open_cors_on_the_mcp_route(self):
        with _Served(_mcp_service()) as srv:
            ping = {"jsonrpc": "2.0", "id": 1, "method": "ping"}
            self.assertEqual(403, srv.rpc(TOKEN, ping, {"Origin": "https://evil.example"})[0])
            self.assertEqual(200, srv.rpc(TOKEN, ping)[0])
            status, headers, _ = srv.rpc(TOKEN, ping, {"Origin": "https://claude.ai"})
            self.assertEqual(200, status)
            self.assertNotIn("Access-Control-Allow-Origin", headers)

    def test_rate_limit_is_the_31st_call_in_a_minute_with_an_injected_clock(self):
        now = [5000.0]
        limiter = vs.RateLimiter(clock=lambda: now[0])
        handlers = {"npdev_check_support": lambda a: server._text("ok")}
        with _Served(_mcp_service(remote_handlers=handlers, rate_limiter=limiter)) as srv:
            codes = [srv.rpc(TOKEN, _call(i, "npdev_check_support", {"feature": "x"}))[0] for i in range(30)]
            self.assertEqual({200}, set(codes))
            status, headers, reply = srv.rpc(TOKEN, _call(99, "npdev_check_support", {"feature": "x"}))
            self.assertEqual(429, status)
            self.assertIn("Retry-After", headers)
            self.assertEqual(-32000, reply["error"]["code"])
            self.assertEqual(200, srv.rpc(TOKEN, {"jsonrpc": "2.0", "id": 1, "method": "tools/list"})[0])  # only tools/call counts
            now[0] += 61
            self.assertEqual(200, srv.rpc(TOKEN, _call(100, "npdev_check_support", {"feature": "x"}))[0])

    def test_the_token_never_reaches_the_log(self):
        lines = []
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "access.log"
            service = _mcp_service(quiet=False, echo=lines.append, log_path=log)
            with _Served(service) as srv:
                srv.rpc(TOKEN, {"jsonrpc": "2.0", "id": 1, "method": "ping"})
                srv.call("POST", "/mcp/" + "wrong-token-value", "{}")
            on_disk = log.read_text(encoding="utf-8")
        for text in ("\n".join(lines), on_disk):
            self.assertNotIn(TOKEN, text)
            self.assertNotIn("wrong-token-value", text)
            self.assertIn("/mcp/***", text)

    def test_core_context_is_served_prebuilt_and_never_triggers_a_build(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "npdev-ai" / "core-context"
            out.mkdir(parents=True)
            (out / "bundle-compact.json").write_text(json.dumps({"markdown": "COMPACT"}), encoding="utf-8")
            with patch.dict(os.environ, {"NPDEV_BUILD_ROOT": tmp}), patch.object(
                    server, "run_ai_script", side_effect=AssertionError("must not build per call")):
                ok = vs._remote_core_context({})
                missing = vs._remote_core_context({"variant": "full"})
        self.assertEqual("COMPACT", ok["content"][0]["text"])
        self.assertTrue(missing["isError"])

    def test_search_limits_are_clamped(self):
        captured = []
        with patch.object(server, "tool_search_examples", lambda a: captured.append(a) or server._text("{}")):
            vs.default_remote_handlers(_service())["npdev_search_examples"]({"query": "q", "limit": 9999})
            vs.default_remote_handlers(_service())["npdev_search_examples"]({"query": "q", "limit": "abc"})
        self.assertEqual(10, captured[0]["limit"])
        self.assertNotIn("limit", captured[1])

    def test_get_schema_only_serves_the_model_schema(self):
        handlers = vs.default_remote_handlers(_service())
        self.assertTrue(handlers["npdev_get_schema"]({"schema_name": "ai-config"})["isError"])
        self.assertFalse(handlers["npdev_get_schema"]({})["isError"])


class McpHeaderAuthTest(unittest.TestCase):
    """WP-01 part B: the connector may send `Authorization: Bearer <token>` to POST /mcp, so the secret
    does not have to sit in the URL. The path form /mcp/<token> keeps working (back-compat)."""

    _LIST = {"jsonrpc": "2.0", "id": 1, "method": "tools/list"}

    def _post(self, srv, path, headers=None, body=None):
        merged = {"Content-Type": "application/json"}
        merged.update(headers or {})
        return srv.call("POST", path, json.dumps(body or self._LIST), merged)

    def test_header_with_the_right_token_lists_the_six_tools(self):
        with _Served(_mcp_service()) as srv:
            status, _, raw = self._post(srv, "/mcp", {"Authorization": f"Bearer {TOKEN}"})
            self.assertEqual(200, status)
            names = {tool["name"] for tool in json.loads(raw.decode("utf-8"))["result"]["tools"]}
            self.assertEqual(6, len(names))
            self.assertIn("npdev_validate", names)

    def test_the_scheme_is_case_insensitive_and_spaces_are_trimmed(self):
        with _Served(_mcp_service()) as srv:
            status, _, _ = self._post(srv, "/mcp", {"Authorization": f"  bearer   {TOKEN}  "})
            self.assertEqual(200, status)

    def test_a_wrong_bearer_is_401_json_and_no_tool_list(self):
        with _Served(_mcp_service()) as srv:
            status, _, raw = self._post(srv, "/mcp", {"Authorization": "Bearer wrong-token-value"})
            self.assertEqual(401, status)
            self.assertEqual({"error": "unauthorized"}, json.loads(raw.decode("utf-8")))
            self.assertNotIn(b"tools", raw)

    def test_no_header_is_401_with_a_bearer_challenge(self):
        with _Served(_mcp_service()) as srv:
            status, headers, _ = self._post(srv, "/mcp")
            self.assertEqual(401, status)
            self.assertEqual('Bearer realm="npdev-validator"', headers.get("WWW-Authenticate"))

    def test_the_path_form_still_works_back_compat(self):
        with _Served(_mcp_service()) as srv:
            status, _, _ = self._post(srv, f"/mcp/{TOKEN}")
            self.assertEqual(200, status)

    def test_a_trailing_slash_on_the_connector_address_still_takes_the_header(self):
        with _Served(_mcp_service()) as srv:
            self.assertEqual(200, self._post(srv, "/mcp/", {"Authorization": f"Bearer {TOKEN}"})[0])
            self.assertEqual(401, self._post(srv, "/mcp/", {"Authorization": "Bearer wrong-token-value"})[0])
            self.assertEqual(404, self._post(srv, "/mcp/")[0])  # without a header nothing is confirmed

    def test_a_header_and_a_path_that_differ_are_refused_either_way(self):
        with _Served(_mcp_service()) as srv:
            status, _, _ = self._post(srv, f"/mcp/{TOKEN}", {"Authorization": "Bearer wrong-token-value"})
            self.assertEqual(401, status)
            status, _, _ = self._post(srv, "/mcp/wrong-token-value", {"Authorization": f"Bearer {TOKEN}"})
            self.assertEqual(401, status)

    def test_a_header_request_never_logs_the_token_or_the_header(self):
        lines = []
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "access.log"
            service = _mcp_service(quiet=False, echo=lines.append, log_path=log)
            with _Served(service) as srv:
                self._post(srv, "/mcp", {"Authorization": f"Bearer {TOKEN}"})
                self._post(srv, "/mcp", {"Authorization": "Bearer wrong-token-value"})
                self._post(srv, "/mcp")
            on_disk = log.read_text(encoding="utf-8")
        for text in ("\n".join(lines), on_disk):
            self.assertNotIn(TOKEN, text)
            self.assertNotIn("wrong-token-value", text)
            self.assertNotIn("Bearer", text)
            self.assertIn("/mcp/***", text)


class StartupTest(unittest.TestCase):
    def test_refuses_a_public_bind_without_the_flag(self):
        with patch.object(vs, "find_toolchain", return_value=("jar", "java")):
            self.assertEqual(1, vs.main(["--host", "0.0.0.0", "--port", "0"]))

    def test_refuses_to_start_without_the_jar(self):
        with patch.object(vs, "find_toolchain", return_value=(None, "java")):
            self.assertEqual(1, vs.main(["--port", "0"]))

    def test_doctor_reports_the_problems(self):
        with patch.object(vs, "find_toolchain", return_value=(None, None)):
            report = vs.doctor_report("127.0.0.1", 0)
        self.assertFalse(report["ok"])
        self.assertEqual(2, len([p for p in report["problems"] if "jar" in p or "Java" in p]))

    def test_importing_the_module_prints_nothing(self):
        # A fresh interpreter: stdout is the JSON-RPC channel of the stdio server, so a stray print on
        # import would corrupt it. (The path comes in as an argument, never as a literal.)
        done = subprocess.run(
            [sys.executable, "-c", "import sys; sys.path.insert(0, sys.argv[1]); import validation_service",
             str(_MCP_DIR)], capture_output=True, text=True, timeout=60)
        self.assertEqual((0, ""), (done.returncode, done.stdout))


if __name__ == "__main__":
    unittest.main()
