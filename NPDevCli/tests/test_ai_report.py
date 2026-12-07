"""npdev ai users report / npdev ai usage --by user: who has which keys, how each person's AI work performs."""
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import npdev_ai_client as client  # noqa: E402
import npdev_ai_config as aicfg  # noqa: E402
import npdev_ai_report as rep  # noqa: E402
import npdev_providers as providers  # noqa: E402
import npdev_users as users  # noqa: E402

GEMINI_KEY = "AIzaSyFAKE0123456789abcdefghijklmnQ9zT"          # 39 characters, like the real shape
GROQ_KEY = "gsk_FAKEFAKEFAKEFAKEFAKEFAKEFAKEFAKEFAKEFAKEFAKEwXyZ"


class ReversibleProtector:
    def protect(self, data: bytes) -> bytes:
        return data[::-1] + b"#"

    def unprotect(self, data: bytes) -> bytes:
        return data[:-1][::-1]


class KeyHintTests(unittest.TestCase):
    def test_a_long_key_shows_only_its_first_and_last_four_characters(self):
        hint = rep.key_hint(GEMINI_KEY)
        self.assertEqual(hint, "AIza ..... Q9zT")
        self.assertNotIn(GEMINI_KEY[4:-4], hint)

    def test_a_key_below_the_minimum_length_is_never_hinted(self):
        self.assertEqual(rep.key_hint("x" * (rep.KEY_HINT_MIN_LENGTH - 1)), "(too short to hint)")
        self.assertEqual(rep.key_hint("abcd" + "x" * 16 + "wxyz"), "abcd ..... wxyz")   # exactly 24
        self.assertEqual(rep.key_hint(None), "")
        self.assertEqual(rep.key_hint("  "), "")

    def test_the_hint_never_reveals_more_than_a_third_of_the_shortest_hinted_key(self):
        self.assertLessEqual(2 * rep.KEY_HINT_SIDE * 3, rep.KEY_HINT_MIN_LENGTH)


class ReportTests(unittest.TestCase):
    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())
        self.vault = providers.Vault(self.dir / "v.json", ReversibleProtector())
        self.vault.set("gemini:checker", GEMINI_KEY)
        self.vault.set("gemini", "AIzaMAINKEY0123456789abcdefghijkl1234")
        self.document = users.empty()
        users.add_profile(self.document, "check", "Checker", "reviews and tests")
        users.add_profile(self.document, "seed", "Seeder")
        users.add_user(self.document, "checker", "Checker", profile="check")
        users.add_user(self.document, "seeder", "Seeder", profile="seed")
        users.assign_role(self.document, "check", "review")
        self.config = aicfg.load(use_mine=False)

    def run_report(self, **kw):
        return rep.report(self.config, self.document, vault=self.vault, environ={}, **kw)

    def service(self, data, user, provider):
        owner = next(o for o in data["users"] if o["user"] == user)
        return next(s for s in owner["services"] if s["provider"] == provider)

    def test_services_models_and_key_source_per_user_without_any_hint_by_default(self):
        data = self.run_report()
        checker_gemini = self.service(data, "checker", "gemini")
        self.assertEqual(checker_gemini["keySource"], "vault")
        self.assertIn("gemini-3.6-flash", checker_gemini["models"])
        self.assertNotIn("keyHint", checker_gemini)
        self.assertEqual(self.service(data, "checker", "groq")["keySource"], "missing")
        self.assertEqual(self.service(data, "checker", "groq")["models"], [])
        self.assertEqual(self.service(data, "seeder", "gemini")["keySource"], "missing")   # users never share a key
        self.assertEqual(self.service(data, rep.MAIN_KEY, "gemini")["keySource"], "vault")
        self.assertEqual(next(o for o in data["users"] if o["user"] == "checker")["aiRoles"], ["review"])
        text = json.dumps(data) + rep.format_report(data)
        self.assertNotIn(GEMINI_KEY, text)
        self.assertNotIn("Q9zT", text)

    def test_the_key_hint_flag_adds_the_masked_hint_of_each_stored_key_and_nothing_else(self):
        data = self.run_report(show_hint=True)
        self.assertEqual(self.service(data, "checker", "gemini")["keyHint"], "AIza ..... Q9zT")
        self.assertEqual(self.service(data, rep.MAIN_KEY, "gemini")["keyHint"], "AIza ..... 1234")
        self.assertNotIn("keyHint", self.service(data, "checker", "groq"))          # no key, no hint
        everything = json.dumps(data) + rep.format_report(data)
        self.assertNotIn(GEMINI_KEY, everything)
        self.assertNotIn(GEMINI_KEY[4:-4], everything)
        self.assertNotIn("add --key-hint", rep.format_report(data))

    def test_an_environment_key_of_the_account_counts_and_is_hinted(self):
        environ = {"NPDEV_EXTERNALAI_GROQ_SEEDER_API_KEY": GROQ_KEY}
        data = rep.report(self.config, self.document, vault=self.vault, environ=environ, show_hint=True)
        groq = self.service(data, "seeder", "groq")
        self.assertEqual((groq["keySource"], groq["keyHint"]), ("env", "gsk_ ..... wXyZ"))

    def test_each_service_names_the_environment_variable_that_overrides_its_key(self):
        data = self.run_report()
        self.assertEqual(self.service(data, "checker", "gemini")["keyEnvVar"], "NPDEV_EXTERNALAI_GEMINI_CHECKER_API_KEY")
        self.assertEqual(self.service(data, rep.MAIN_KEY, "gemini")["keyEnvVar"], "NPDEV_EXTERNALAI_GEMINI_API_KEY")
        self.assertEqual(self.service(data, "seeder", "groq")["keyEnvVar"], "NPDEV_EXTERNALAI_GROQ_SEEDER_API_KEY")

    def test_the_email_and_profile_of_each_user_are_listed_and_the_main_key_has_none(self):
        users.set_user(self.document, "checker", email="checker@example.com")
        data = self.run_report()
        owners = {o["user"]: o for o in data["users"]}
        self.assertEqual((owners["checker"]["email"], owners["seeder"]["email"]), ("checker@example.com", None))
        self.assertNotIn("email", owners[rep.MAIN_KEY])
        self.assertTrue(owners[rep.MAIN_KEY]["main"])                       # the Manager tells the main key by this flag
        self.assertNotIn("main", owners["checker"])
        text = rep.format_report(data)
        self.assertIn("checker  (Checker)  profile: check  e-mail: checker@example.com  roles: review", text)
        self.assertIn("seeder  (Seeder)  profile: seed  e-mail: (none set)  roles: no role", text)
        self.assertIn("(main key)  (used when no user applies)  roles: no role", text)
        self.assertEqual((owners["checker"]["profile"], owners["checker"]["profileName"]), ("check", "Checker"))

    def test_keyless_providers_are_listed_once_not_per_user(self):
        data = self.run_report()
        self.assertIn("kilo", data["noKeyNeeded"])
        for owner in data["users"]:
            self.assertNotIn("kilo", [s["provider"] for s in owner["services"]])


def record(account, provider, model, ok, seconds, retries=0, waited=0.0, in_tok=10, out_tok=20):
    return {"account": account, "provider": provider, "model": model, "ok": ok, "seconds": seconds,
            "retries": retries, "waited": waited, "inTok": in_tok if ok else None, "outTok": out_tok if ok else None,
            "estUsd": 0.0 if ok else None}


class UsageByUserTests(unittest.TestCase):
    def test_performance_per_user_then_per_model(self):
        data = client.summarize_by_user([
            record("checker", "gemini", "g1", True, 2.0),
            record("checker", "gemini", "g1", True, 4.0, retries=1, waited=15.0),
            record("checker", "groq", "r1", False, 60.0, retries=2, waited=45.0),
            record("seeder", "groq", "r1", True, 1.0),
            record(None, "nvidia", "n1", True, 3.0),
        ])
        by_user = {u["user"]: u for u in data["users"]}
        checker = by_user["checker"]
        self.assertEqual((checker["calls"], checker["ok"], checker["okPercent"]), (3, 2, 66.7))
        self.assertEqual((checker["retries"], checker["waited"]), (3, 60.0))
        self.assertEqual(checker["avgSeconds"], 22.0)
        self.assertEqual(checker["p95Seconds"], 60.0)
        self.assertEqual([r["model"] for r in checker["rows"]], ["g1", "r1"])
        self.assertEqual(checker["rows"][0]["avgSeconds"], 3.0)
        self.assertIn(client.NO_USER, by_user)                                   # calls made without a user
        self.assertEqual(by_user["seeder"]["calls"], 1)                          # users never merge
        self.assertEqual(sorted(by_user), sorted(["checker", "seeder", client.NO_USER]))
        text = rep.format_usage_by_user(data, "2026-12-01T00:00:00Z")
        self.assertIn("checker", text)
        self.assertIn("66.7", text)

    def test_nothing_recorded_gives_an_empty_report(self):
        self.assertEqual(client.summarize_by_user([]), {"users": []})


class CompleteRecordsWaitsTests(unittest.TestCase):
    """The client counts the retries and the seconds it slept, and a missing key is a skip, not a failed call."""

    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())
        self.log = client.UsageLog(self.dir / "usage.jsonl")
        self.config = aicfg.load(use_mine=False)

    def test_a_missing_key_is_skipped_and_leaves_no_usage_record(self):
        result = client.complete(self.config, "hi", provider="zai", usage=self.log, key_resolver=lambda p, a=None: None)
        self.assertFalse(result["ok"])
        self.assertTrue(result["attempts"][0]["skipped"])
        self.assertEqual(self.log.records(), [])

    def test_retries_and_waited_seconds_land_in_the_usage_record(self):
        import urllib.error

        calls = {"n": 0}

        class Reply:
            status = 200

            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

            def read(self):
                return json.dumps({"choices": [{"message": {"content": "ok"}}],
                                   "usage": {"prompt_tokens": 3, "completion_tokens": 1}}).encode()

        def opener(request, timeout=None):
            calls["n"] += 1
            if calls["n"] < 3:
                raise urllib.error.HTTPError(request.full_url, 429, "slow down", {}, None)
            return Reply()

        slept = []
        result = client.complete(self.config, "hi", provider="groq", usage=self.log, opener=opener, sleep=slept.append,
                                 key_resolver=lambda p, a=None: "k" * 30, backoff=(7, 11), account="checker")
        self.assertTrue(result["ok"])
        (entry,) = self.log.records()
        self.assertEqual((entry["retries"], entry["waited"]), (2, 18.0))
        self.assertEqual(slept, [7, 11])
        self.assertEqual(entry["account"], "checker")


if __name__ == "__main__":
    unittest.main()
