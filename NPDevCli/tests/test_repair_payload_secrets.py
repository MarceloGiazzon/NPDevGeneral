"""REG-390: the repair payload is sent whole to the AI provider, so nothing in it may be a credential."""
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import npdev_explore  # noqa: E402

REPO = Path(__file__).resolve().parents[2]


def sign_in(password_step: dict, **extra) -> dict:
    return {"scenarioName": "sign in", **extra, "steps": [
        {"action": "goto", "url": "/login.html"},
        {"action": "fill", "selector": "#username", "value": "maria"},
        password_step,
        {"action": "click", "selector": "#signin"}]}


class RepairPayloadSecretsTest(unittest.TestCase):
    def compose(self, routine: dict, *, failed: int | None = 2, error="Timeout 30000ms", **record) -> dict:
        app = Path(tempfile.mkdtemp())
        (app / "routine.json").write_text(json.dumps(routine), encoding="utf-8")
        run = {"status": "failed", "failedStepIndex": failed, "steps": routine["steps"], "error": error,
               "definition": {"path": "routine.json"}, **record}
        context = {"app": {"name": "x"}, "concepts": [], "routes": [], "routineSchema": {}, "gotchas": [],
                   "exemplars": [{"name": "e", "routine": routine}]}
        with mock.patch.object(npdev_explore, "read_run", return_value=run), \
                mock.patch.object(npdev_explore, "build_context_pack", return_value=context):
            return npdev_explore.build_repair_payload(REPO, app, "repair it", run_id="r1")

    def test_a_password_typed_as_a_literal_does_not_leave(self):
        for step in ({"action": "fill", "selector": "#password", "value": "Tr0ub4dor"},
                     {"action": "type", "selector": "input[name=apiKey]", "value": "Tr0ub4dor"},
                     {"action": "fill", "selector": "#p1", "label": "Password", "value": "Tr0ub4dor"}):
            with self.subTest(step):
                payload = self.compose(sign_in(step))
                self.assertNotIn("Tr0ub4dor", json.dumps(payload))
                self.assertIn("maria", json.dumps(payload), "an ordinary typed value is what the assistant needs")
                self.assertEqual(payload["failure"]["routine"]["steps"][2]["value"], "<redacted>")

    def test_a_password_typed_from_a_variable_does_not_leave(self):
        routine = sign_in({"action": "fill", "selector": "#password", "valueFromVariable": "pw"},
                          variables={"pw": "Tr0ub4dor", "city": "Recife"})
        text = json.dumps(self.compose(routine))
        self.assertNotIn("Tr0ub4dor", text)
        self.assertIn("Recife", text)

    def test_an_error_that_repeats_the_typed_password_is_masked(self):
        payload = self.compose(sign_in({"action": "fill", "selector": "#password", "value": "Tr0ub4dor"}),
                               error='waiting for locator("#password") - fill("Tr0ub4dor")',
                               evidence={"consoleErrors": ["bad login maria/Tr0ub4dor"]})
        self.assertNotIn("Tr0ub4dor", json.dumps(payload))
        self.assertIn("#password", payload["failure"]["error"])

    def test_a_typed_value_that_is_an_ordinary_word_does_not_blank_the_selectors(self):
        payload = self.compose(sign_in({"action": "fill", "selector": "#password", "value": "password"}))
        self.assertEqual(payload["failure"]["failedStep"], {"action": "fill", "selector": "#password", "value": "<redacted>"})

    def test_credentials_and_tokens_are_masked_as_before(self):
        routine = sign_in({"action": "fill", "selector": "#password", "valueFromCredential": "password"},
                          credentials={"password": "Tr0ub4dor"})
        payload = self.compose(routine, error="GET /x?token=abcdef123456 401")
        self.assertNotIn("Tr0ub4dor", json.dumps(payload))
        self.assertNotIn("abcdef123456", json.dumps(payload))


if __name__ == "__main__":
    unittest.main()
