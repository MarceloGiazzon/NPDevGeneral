"""Users and profiles: whose keys pay for which AI work (npdev_users + its two seams in the AI client and CLI).

A PROFILE is a type of user (pack, app, check, ...) that owns AI roles; a USER is attached to one profile or to none."""
from __future__ import annotations

import argparse
import contextlib
import io
import json
import os
import sys
import tempfile
import unittest
import urllib.error
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import npdev_ai  # noqa: E402
import npdev_ai_client as client  # noqa: E402
import npdev_ai_config as aicfg  # noqa: E402
import npdev_providers  # noqa: E402
import npdev_users as users  # noqa: E402

SECRET = "test-key-0123456789abcdef"
OPENAI_OK = {"choices": [{"message": {"content": "OK"}}], "usage": {"prompt_tokens": 10, "completion_tokens": 2}}


def doc(profiles: dict | None = None, members: dict | None = None, **extra) -> dict:
    """`profiles`: {profile: [roles]}; `members`: {user: profile or None (generic)}."""
    return {"schemaVersion": users.SCHEMA_VERSION, "active": None,
            "profiles": {name: {"displayName": name, "aiRoles": roles} for name, roles in (profiles or {}).items()},
            "users": {name: ({"displayName": name, "profile": profile} if profile else {"displayName": name})
                      for name, profile in (members or {}).items()}, **extra}


class Isolated(unittest.TestCase):
    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())
        patcher = mock.patch.dict(os.environ, {users.PATH_ENV: str(self.dir / "users.json")})
        patcher.start()
        self.addCleanup(patcher.stop)
        os.environ.pop(users.ACTIVE_ENV, None)


class ResolutionTests(unittest.TestCase):
    def test_nobody_active_and_no_role_owner_means_the_main_key(self):
        document = doc({"pack": [], "check": ["review"]}, {"ana": "pack", "bia": "check"})
        self.assertEqual(users.resolve_accounts("bench", document, {}), ([], None))
        self.assertEqual(users.resolve_accounts(None, doc(), {}), ([], None))

    def test_a_role_uses_the_keys_of_the_users_of_its_profile(self):
        document = doc({"pack": ["bench"], "check": ["review"]}, {"ana": "pack", "bia": "check", "carl": None})
        self.assertEqual(users.resolve_accounts("bench", document, {})[0], ["ana"])
        self.assertEqual(users.resolve_accounts("review", document, {})[0], ["bia"])
        self.assertEqual(users.resolve_accounts("tester", document, {})[0], [])

    def test_several_users_in_one_profile_never_pay_by_themselves(self):
        # One task, one account: a profile with several users does not offer them "in turn" (that would hand a call
        # to the next account when one quota runs out). The person must pick the user BEFORE the run.
        document = doc({"pack": ["bench"]}, {"zed": "pack", "ana": "pack", "bia": "pack", "outsider": None})
        with self.assertRaises(users.UserError) as raised:
            users.resolve_accounts("bench", document, {})
        message = str(raised.exception)
        self.assertIn("ana, bia, zed", message)                 # the generic user is not a candidate
        self.assertNotIn("outsider", message)
        self.assertIn("NPDEV_AI_USER", message)                 # and the way out is named

    def test_choosing_the_user_up_front_settles_a_profile_with_several_users(self):
        document = doc({"pack": ["bench"]}, {"ana": "pack", "bia": "pack"})
        self.assertEqual(users.resolve_accounts("bench", document, {users.ACTIVE_ENV: "bia"})[0], ["bia"])
        self.assertEqual(users.resolve_accounts("bench", dict(document, active="ana"), {})[0], ["ana"])

    def test_a_role_whose_profile_has_no_user_fails_closed_with_the_fix(self):
        with self.assertRaises(users.UserError) as raised:   # silently using the main key would spend the wrong quota
            users.resolve_accounts("bench", doc({"pack": ["bench"]}, {"ana": None}), {})
        self.assertIn("npdev ai users add <id> --profile pack", str(raised.exception))

    def test_the_active_user_overrides_every_role(self):
        document = doc({"pack": ["bench"]}, {"ana": "pack", "bia": None}, active="bia")
        self.assertEqual(users.resolve_accounts("bench", document, {})[0], ["bia"])

    def test_the_environment_overrides_the_file(self):
        document = doc({}, {"ana": None, "bia": None}, active="ana")
        self.assertEqual(users.resolve_accounts("bench", document, {users.ACTIVE_ENV: "bia"})[0], ["bia"])

    def test_an_unknown_active_user_fails_closed(self):
        with self.assertRaises(users.UserError):
            users.resolve_accounts("bench", doc({}, {"ana": None}), {users.ACTIVE_ENV: "ghost"})

    def test_a_role_in_two_profiles_is_refused(self):
        with self.assertRaises(users.UserError):
            users.resolve_accounts("bench", doc({"a": ["bench"], "b": ["bench"]}), {})


class EditTests(Isolated):
    def test_profiles_users_roles_and_the_active_user(self):
        document = users.read()
        users.add_profile(document, "check", "Checker", "Reviews and tests what the others build")
        users.add_profile(document, "pack")
        users.add_user(document, "bia", "Bia", profile="check")
        users.add_user(document, "ana")                                  # generic
        users.assign_role(document, "check", "review")
        users.use(document, "bia")
        self.assertEqual((users.owner_of(document, "review"), users.users_of(document, "check")), ("check", ["bia"]))
        with self.assertRaises(users.UserError):                         # a role has one owner
            users.assign_role(document, "pack", "review")
        self.assertEqual(users.unassign_role(document, "review"), "check")
        users.assign_role(document, "pack", "review")
        users.remove_user(document, "bia")
        self.assertIsNone(document["active"])                            # removing the active user goes back to anonymous

    def test_ids_and_roles_are_checked(self):
        document = users.read()
        for bad in ("", "Marcelo", "a b", "x" * 33, "-x", "a:b"):
            with self.assertRaises(users.UserError, msg=bad):
                users.add_user(document, bad)
            with self.assertRaises(users.UserError, msg=bad):
                users.add_profile(document, bad)
        users.add_profile(document, "ok")
        with self.assertRaises(users.UserError):
            users.assign_role(document, "ok", "not-a-feature")
        with self.assertRaises(users.UserError):                         # a user cannot join a profile that does not exist
            users.add_user(document, "u", profile="ghost")
        self.assertNotIn("u", document["users"])

    def test_set_user_changes_only_what_is_given_and_checks_everything_first(self):
        document = users.read()
        users.add_profile(document, "pack")
        users.add_profile(document, "check")
        users.add_user(document, "ana", "Ana", "ana@example.com", "pack")
        users.set_user(document, "ana", display_name="Ana B.")
        self.assertEqual(document["users"]["ana"], {"displayName": "Ana B.", "email": "ana@example.com", "profile": "pack"})
        users.set_user(document, "ana", profile="check", mode="QA")
        self.assertEqual((document["users"]["ana"]["profile"], document["users"]["ana"]["mode"]), ("check", "qa"))
        with self.assertRaises(users.UserError):                         # the bad profile refuses the WHOLE change
            users.set_user(document, "ana", display_name="Changed", profile="ghost")
        self.assertEqual(document["users"]["ana"]["displayName"], "Ana B.")
        with self.assertRaises(users.UserError):
            users.set_user(document, "ana", profile="pack", generic=True)
        users.set_user(document, "ana", generic=True, clear_email=True, clear_mode=True)
        self.assertEqual(document["users"]["ana"], {"displayName": "Ana B."})

    def test_a_profile_with_users_is_not_removed_unless_they_are_detached(self):
        document = users.read()
        users.add_profile(document, "pack")
        users.assign_role(document, "pack", "bench")
        users.add_user(document, "ana", profile="pack")
        users.add_user(document, "bia", profile="pack")
        with self.assertRaises(users.UserError) as raised:
            users.remove_profile(document, "pack")
        self.assertIn("ana, bia", str(raised.exception))
        self.assertIn("pack", document["profiles"])                      # a refused removal changes nothing
        self.assertEqual(users.remove_profile(document, "pack", detach=True), ["ana", "bia"])
        self.assertEqual((document["profiles"], "profile" in document["users"]["ana"]), ({}, False))
        self.assertEqual(users.resolve_accounts("bench", document, {})[0], [])   # the role went with the profile

    def test_unknown_keys_of_a_user_and_a_profile_survive_a_write(self):
        file = self.dir / "users.json"
        file.write_text(json.dumps({"schemaVersion": users.SCHEMA_VERSION,
                                    "profiles": {"p": {"displayName": "P", "aiRoles": [], "color": "blue"}},
                                    "users": {"a": {"displayName": "A", "profile": "p", "theme": "dark", "paths": {"build": "/x"}}}}),
                        encoding="utf-8")
        document = users.read()
        users.assign_role(document, "p", "bench")
        users.write(document)
        saved = json.loads(file.read_text(encoding="utf-8"))
        self.assertEqual((saved["users"]["a"]["theme"], saved["users"]["a"]["paths"], saved["profiles"]["p"]["color"],
                          saved["profiles"]["p"]["aiRoles"]), ("dark", {"build": "/x"}, "blue", ["bench"]))

    def test_an_email_is_a_label_checked_for_shape_and_never_shared_between_users(self):
        document = users.read()
        users.add_user(document, "x", "X", "Marcelo.X@Example.com ")
        self.assertEqual(document["users"]["x"]["email"], "Marcelo.X@Example.com")   # stripped, case kept
        users.add_user(document, "y")
        users.set_user(document, "y", email="y@example.com")
        with self.assertRaises(users.UserError) as shared:               # one account is one free quota
            users.set_user(document, "y", email="MARCELO.x@example.com")
        self.assertIn("'x'", str(shared.exception))
        self.assertEqual(document["users"]["y"]["email"], "y@example.com")           # a refused change changes nothing
        users.set_user(document, "x", email="Marcelo.X@Example.com")                  # the same user may restate its own
        with self.assertRaises(users.UserError):
            users.add_user(document, "z", None, "marcelo.x@example.com")             # 'z' is not created either
        self.assertNotIn("z", document["users"])
        for bad in ("no-at-sign", "a@b", "a b@c.de", "@c.de", "a@@c.de", "x" * 250 + "@c.de"):
            with self.assertRaises(users.UserError, msg=bad):
                users.set_user(document, "y", email=bad)
        users.set_user(document, "y", clear_email=True)
        self.assertNotIn("email", document["users"]["y"])

    def test_a_foreign_file_is_refused_not_overwritten(self):
        file = self.dir / "users.json"
        file.write_text('{"hello": 1}', encoding="utf-8")
        with self.assertRaises(users.UserError):
            users.read()
        self.assertEqual(file.read_text(encoding="utf-8"), '{"hello": 1}')

    def test_a_user_attached_to_a_missing_profile_makes_the_file_unreadable(self):
        file = self.dir / "users.json"
        file.write_text(json.dumps({"schemaVersion": users.SCHEMA_VERSION, "profiles": {},
                                    "users": {"a": {"displayName": "A", "profile": "ghost"}}}), encoding="utf-8")
        with self.assertRaises(users.UserError) as raised:
            users.read()
        self.assertIn("ghost", str(raised.exception))


class CliTests(Isolated):
    def run_cli(self, *argv) -> tuple[int, str]:
        parser = argparse.ArgumentParser()
        npdev_ai.add_arguments(parser.add_subparsers(dest="ai_command"))
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
            code = npdev_ai.run(parser.parse_args([*argv, "--json"]))
        return code, out.getvalue()

    def listed(self, *argv):
        return json.loads(self.run_cli(*argv)[1])

    def test_the_whole_flow_through_the_cli(self):
        self.assertEqual(self.run_cli("profiles", "add", "check", "--name", "Checker", "--purpose", "reviews and tests")[0], 0)
        self.assertEqual(self.run_cli("profiles", "assign", "check", "review")[0], 0)
        self.assertEqual(self.run_cli("users", "add", "bia", "--profile", "check")[0], 0)
        code, text = self.run_cli("users", "use", "bia")
        self.assertEqual(code, 0, text)
        users_listed = self.listed("users")
        row = users_listed["users"][0]
        self.assertEqual((users_listed["active"], row["profile"], row["aiRoles"]), ("bia", "check", ["review"]))
        profile_row = self.listed("profiles")["profiles"][0]
        self.assertEqual((profile_row["purpose"], profile_row["aiRoles"], profile_row["users"]),
                         ("reviews and tests", ["review"], ["bia"]))
        self.assertEqual(self.run_cli("users", "anonymous")[0], 0)
        self.assertIsNone(self.listed("users")["active"])

    def test_users_set_moves_a_user_between_profiles_and_to_generic(self):
        self.run_cli("profiles", "add", "pack")
        self.run_cli("profiles", "add", "check")
        self.run_cli("users", "add", "ana", "--profile", "pack")
        self.assertEqual(self.run_cli("users", "set", "ana", "--profile", "check", "--name", "Ana")[0], 0)
        row = self.listed("users")["users"][0]
        self.assertEqual((row["profile"], row["displayName"]), ("check", "Ana"))
        self.assertEqual(self.run_cli("users", "set", "ana", "--generic")[0], 0)
        self.assertIsNone(self.listed("users")["users"][0]["profile"])
        for bad in (("users", "set", "ana"), ("users", "set", "ana", "--profile", "ghost"),
                    ("users", "set", "ana", "--email", "a@b.co", "--clear-email"),
                    ("users", "set", "ana", "--profile", "pack", "--generic")):
            self.assertEqual(self.run_cli(*bad)[0], 2, bad)

    def test_a_user_may_carry_a_theme_and_a_language_for_the_window(self):
        document = users.read()
        users.add_user(document, "ana", "Ana", theme="Midnight-Blue", language="PT")
        self.assertEqual(document["users"]["ana"], {"displayName": "Ana", "theme": "midnight-blue", "language": "pt"})
        users.add_user(document, "bia")
        self.assertEqual(document["users"]["bia"], {"displayName": "bia"})        # nothing is stored that was not given
        for bad in ("two words", "-lead", "x" * 49, "a/b"):
            with self.assertRaises(users.UserError):
                users.add_user(document, "bad", theme=bad)
        for bad in ("portuguese", "p", "1a"):
            with self.assertRaises(users.UserError):
                users.set_user(document, "ana", language=bad)
        self.assertNotIn("bad", document["users"])
        users.set_user(document, "ana", theme="dark")                              # only what is given changes
        self.assertEqual((document["users"]["ana"]["theme"], document["users"]["ana"]["language"]), ("dark", "pt"))
        with self.assertRaises(users.UserError):                                   # one bad value refuses the whole change
            users.set_user(document, "ana", display_name="Changed", language="zzz")
        self.assertEqual(document["users"]["ana"]["displayName"], "Ana")
        users.set_user(document, "ana", clear_theme=True, clear_language=True)
        self.assertEqual(document["users"]["ana"], {"displayName": "Ana"})

    def test_theme_and_language_flow_through_the_cli_the_list_and_the_report(self):
        self.assertEqual(self.run_cli("users", "add", "ana", "--theme", "dark", "--language", "pt")[0], 0)
        self.assertEqual(self.run_cli("users", "add", "bia")[0], 0)
        listed = {row["id"]: (row["theme"], row["language"]) for row in self.listed("users")["users"]}
        self.assertEqual(listed, {"ana": ("dark", "pt"), "bia": (None, None)})
        reported = {o["user"]: o for o in self.listed("users", "report")["users"]}
        self.assertEqual((reported["ana"]["theme"], reported["ana"]["language"]), ("dark", "pt"))
        self.assertEqual((reported["bia"]["theme"], reported["bia"]["language"]), (None, None))
        self.assertEqual(self.run_cli("users", "set", "bia", "--theme", "light")[0], 0)
        self.assertEqual(self.run_cli("users", "set", "ana", "--clear-theme", "--clear-language")[0], 0)
        listed = {row["id"]: (row["theme"], row["language"]) for row in self.listed("users")["users"]}
        self.assertEqual(listed, {"ana": (None, None), "bia": ("light", None)})
        for bad in (("users", "set", "ana", "--theme", "a", "--clear-theme"),
                    ("users", "set", "ana", "--language", "pt", "--clear-language"),
                    ("users", "set", "ana", "--language", "portuguese"), ("users", "add", "cy", "--theme", "no way")):
            self.assertEqual(self.run_cli(*bad)[0], 2, bad)
        self.assertNotIn("cy", {row["id"] for row in self.listed("users")["users"]})

    def test_the_email_flows_through_the_cli_and_shows_in_the_list_and_the_report(self):
        self.assertEqual(self.run_cli("users", "add", "a", "--email", "a@example.com")[0], 0)
        self.assertEqual(self.run_cli("users", "add", "b")[0], 0)
        code, text = self.run_cli("users", "set", "b", "--email", "b@example.com")
        self.assertEqual(code, 0, text)
        code, text = self.run_cli("users", "set", "b", "--email", "a@example.com")   # the other user's account
        self.assertEqual(code, 2)
        self.assertIn("already belongs to user 'a'", json.loads(text)["error"])
        listed = {row["id"]: row["email"] for row in self.listed("users")["users"]}
        self.assertEqual(listed, {"a": "a@example.com", "b": "b@example.com"})
        reported = {o["user"]: o for o in self.listed("users", "report")["users"]}
        self.assertEqual((reported["a"]["email"], reported["b"]["email"]), ("a@example.com", "b@example.com"))
        self.assertNotIn("email", reported["(main key)"])
        self.assertEqual(self.run_cli("users", "set", "b", "--clear-email")[0], 0)
        self.assertIsNone(self.listed("users")["users"][1]["email"])

    def test_the_report_carries_everything_a_window_needs_to_draw_users_and_profiles(self):
        self.run_cli("profiles", "add", "pack", "--name", "Pack builder", "--purpose", "writes packs")
        self.run_cli("profiles", "assign", "pack", "bench")
        self.run_cli("users", "add", "ana", "--profile", "pack", "--email", "ana@example.com")
        self.run_cli("users", "add", "carl")
        data = self.listed("users", "report")
        by_user = {o["user"]: o for o in data["users"]}
        self.assertEqual((by_user["ana"]["profile"], by_user["ana"]["profileName"], by_user["ana"]["aiRoles"]),
                         ("pack", "Pack builder", ["bench"]))
        self.assertEqual((by_user["carl"]["profile"], by_user["carl"]["profileName"], by_user["carl"]["aiRoles"]),
                         (None, None, []))
        self.assertEqual(data["profiles"], [{"id": "pack", "displayName": "Pack builder", "purpose": "writes packs",
                                             "aiRoles": ["bench"], "mode": None, "users": ["ana"]}])
        self.assertEqual(data["roles"], list(aicfg.FEATURES))
        self.assertIn(data["modes"]["default"], data["modes"]["ids"])

    def test_profiles_set_remove_and_detach(self):
        self.run_cli("profiles", "add", "pack")
        self.run_cli("users", "add", "ana", "--profile", "pack")
        self.assertEqual(self.run_cli("profiles", "set", "pack", "--purpose", "writes packs", "--mode", "technical")[0], 0)
        self.assertEqual(self.run_cli("profiles", "set", "pack")[0], 2)                        # nothing given
        row = self.listed("profiles")["profiles"][0]
        self.assertEqual((row["purpose"], row["mode"]), ("writes packs", "technical"))
        code, text = self.run_cli("profiles", "remove", "pack")
        self.assertEqual(code, 2)
        self.assertIn("ana", json.loads(text)["error"])
        self.assertEqual(self.run_cli("profiles", "remove", "pack", "--detach")[0], 0)
        self.assertEqual((self.listed("profiles")["profiles"], self.listed("users")["users"][0]["profile"]), ([], None))

    def fake_vault(self):
        stored = {}

        class Vault:
            store = type("S", (), {"name": "fake"})()

            def set(self, key_id, key):
                stored[key_id] = key

        return stored, Vault

    def test_add_stores_the_keys_under_the_user_through_a_hidden_prompt(self):
        stored, vault = self.fake_vault()
        with mock.patch("npdev_providers.Vault", vault), mock.patch("getpass.getpass", side_effect=[SECRET + "g", SECRET + "r"]) as ask:
            code, text = self.run_cli("users", "add", "irmao", "--key", "gemini", "--key", "groq")
        self.assertEqual(code, 0, text)
        self.assertEqual(stored, {"gemini:irmao": SECRET + "g", "groq:irmao": SECRET + "r"})
        self.assertNotIn(SECRET, text)   # the answer never echoes a key
        self.assertEqual(self.listed("users")["users"][0]["id"], "irmao")
        self.assertEqual(ask.call_count, 2)

    def test_add_takes_a_mode_and_checks_it_before_anything_is_created(self):
        self.assertEqual(self.run_cli("users", "add", "ana", "--mode", "QA")[0], 0)
        self.assertEqual(self.listed("users")["users"][0]["mode"], "qa")
        self.assertEqual(self.run_cli("users", "add", "bia", "--mode", "wizard")[0], 2)
        self.assertEqual([row["id"] for row in self.listed("users")["users"]], ["ana"])

    def test_removing_a_user_removes_its_stored_keys_unless_asked_to_keep_them(self):
        import npdev_providers as prov
        from tests.test_ai_report import ReversibleProtector

        vault = prov.Vault(self.dir / "v.json", ReversibleProtector())
        for key_id in ("gemini:ana", "groq:ana", "gemini:ana2", "gemini"):
            vault.set(key_id, SECRET)
        self.run_cli("users", "add", "ana")
        self.run_cli("users", "add", "bia")
        with mock.patch("npdev_providers.Vault", lambda: vault):
            code, text = self.run_cli("users", "remove", "ana")
            self.assertEqual(code, 0, text)
            self.assertEqual(sorted(vault.ids()), ["gemini", "gemini:ana2"])       # only ana's own keys went
            self.assertEqual(json.loads(text)["removedKeys"], ["gemini", "groq"])
            vault.set("gemini:bia", SECRET)
            self.assertEqual(self.run_cli("users", "remove", "bia", "--keep-keys")[0], 0)
            self.assertIn("gemini:bia", vault.ids())
        self.assertEqual(self.listed("users")["users"], [])
        self.assertEqual(self.run_cli("users", "remove", "ghost")[0], 2)

    def test_an_unknown_provider_or_profile_creates_nothing_and_asks_nothing(self):
        stored, vault = self.fake_vault()
        with mock.patch("npdev_providers.Vault", vault), mock.patch("getpass.getpass") as ask:
            code, text = self.run_cli("users", "add", "irmao", "--key", "no-such-provider")
            self.assertEqual(code, 2, text)
            code, text = self.run_cli("users", "add", "irmao", "--profile", "ghost", "--key", "gemini")
            self.assertEqual(code, 2, text)
        self.assertEqual(ask.call_count, 0)
        self.assertEqual((stored, self.listed("users")["users"]), ({}, []))

    def test_an_empty_key_is_refused_and_the_user_is_not_created(self):
        class Vault:
            def set(self, key_id, key):
                raise npdev_providers.ProviderError("the key is empty")

        with mock.patch("npdev_providers.Vault", Vault), mock.patch("getpass.getpass", return_value=""):
            code, _ = self.run_cli("users", "add", "irmao", "--key", "gemini")
        self.assertEqual(code, 2)
        self.assertEqual(self.listed("users")["users"], [])

    def test_key_replaces_one_key_of_an_existing_user_and_needs_the_user(self):
        stored, vault = self.fake_vault()
        with mock.patch("npdev_providers.Vault", vault), mock.patch("getpass.getpass", return_value=SECRET):
            self.assertEqual(self.run_cli("users", "key", "ghost", "gemini")[0], 2)
            self.run_cli("users", "add", "irmao")
            self.assertEqual(self.run_cli("users", "key", "irmao", "gemini")[0], 0)
        self.assertEqual(stored, {"gemini:irmao": SECRET})

    def test_an_error_exits_2_with_json(self):
        for argv in (("users", "use", "ghost"), ("profiles", "assign", "ghost", "review")):
            code, text = self.run_cli(*argv)
            self.assertEqual(code, 2)
            self.assertFalse(json.loads(text)["ok"])


class ClientTests(Isolated):
    """The AI client asks the users which account to use, and never falls back to somebody else's key."""

    def config(self):
        shipped = json.loads(aicfg.SHIPPED_PATH.read_text(encoding="utf-8"))
        return aicfg.merge(shipped, {"schemaVersion": aicfg.SCHEMA_VERSION})

    def complete(self, feature, keys, answers, **kwargs):
        seen, opener_calls = [], []

        def resolver(provider_id, account=None):
            seen.append((provider_id, account))
            return keys.get((provider_id, account))

        def opener(request, timeout=None):
            opener_calls.append(request)
            answer = answers.pop(0)
            if isinstance(answer, Exception):
                raise answer

            class _R:
                status = 200
                def __enter__(s): return s
                def __exit__(s, *a): return False
                def read(s): return json.dumps(answer).encode()

            return _R()

        usage = client.UsageLog(self.dir / "usage.jsonl")
        result = client.complete(self.config(), "hi", preset="fast", feature=feature, key_resolver=resolver,
                                 usage=usage, opener=opener, sleep=lambda s: None, backoff=(), **kwargs)
        return result, seen, usage

    def write(self, document):
        users.write(document)

    def test_a_role_pays_with_the_key_of_its_profiles_user_and_the_log_names_the_account(self):
        self.write(doc({"pack": ["bench"]}, {"irmao": "pack"}))
        keys = {("gemini", "irmao"): SECRET + "irmao", ("gemini", None): SECRET + "main"}
        result, seen, usage = self.complete("bench", keys, [OPENAI_OK])
        self.assertTrue(result["ok"], result)
        self.assertEqual(seen, [("gemini", "irmao")])
        self.assertEqual((result["account"], usage.records()[0]["account"]), ("irmao", "irmao"))
        self.assertNotIn(SECRET, json.dumps(result) + json.dumps(usage.records()))

    def test_no_key_for_the_user_never_uses_the_main_key(self):
        self.write(doc({"pack": ["bench"]}, {"irmao": "pack"}))
        keys = {("gemini", None): SECRET, ("groq", "irmao"): SECRET}   # the main gemini key exists, the user's does not
        result, seen, _ = self.complete("bench", keys, [OPENAI_OK])
        self.assertEqual(seen, [("gemini", "irmao"), ("groq", "irmao")])
        self.assertIn("--account irmao", result["attempts"][0]["error"])
        self.assertEqual((result["provider"], result["account"]), ("groq", "irmao"))

    def test_a_profile_with_several_users_stops_the_call_before_any_key_is_read(self):
        self.write(doc({"pack": ["bench"]}, {"ana": "pack", "bia": "pack"}))
        seen = []
        with self.assertRaises(client.AiCallError) as raised:
            client.complete(self.config(), "hi", preset="fast", feature="bench",
                            key_resolver=lambda p, account=None: seen.append((p, account)) or SECRET,
                            usage=client.UsageLog(self.dir / "usage.jsonl"), opener=lambda *a, **k: self.fail("sent"),
                            sleep=lambda s: None, backoff=())
        self.assertIn("ana, bia", str(raised.exception))
        self.assertEqual(seen, [])                                       # nobody's key was even looked up

    def test_a_quota_error_never_hands_the_call_to_another_users_account(self):
        # THE rule (owner, 2026-12-08 / 2026-12-21): ana's gemini quota ran out -> the call may fall back to another
        # MODEL or PROVIDER of ana's, never to bia's account, even though bia is in the same profile and has a key.
        self.write(doc({"pack": ["bench"]}, {"ana": "pack", "bia": "pack"}, active="ana"))
        keys = {("gemini", "ana"): SECRET, ("gemini", "bia"): SECRET, ("groq", "ana"): SECRET, ("groq", "bia"): SECRET}
        result, seen, _ = self.complete("bench", keys,
                                        [urllib.error.HTTPError("https://x", 429, "q", {}, io.BytesIO(b"")), OPENAI_OK])
        self.assertEqual(seen, [("gemini", "ana"), ("groq", "ana")])
        self.assertNotIn("bia", [account for _, account in seen])
        self.assertEqual(result["account"], "ana")

    def test_a_quota_error_stays_inside_the_users_accounts(self):
        self.write(doc({"pack": ["bench"]}, {"irmao": "pack"}))
        keys = {("gemini", "irmao"): SECRET, ("groq", "irmao"): SECRET}
        result, seen, _ = self.complete("bench", keys, [urllib.error.HTTPError("https://x", 429, "q", {}, io.BytesIO(b"")), OPENAI_OK])
        self.assertEqual([a for _, a in seen], ["irmao", "irmao"])   # the fallback is still his; the main key is untouched

    def test_without_users_nothing_changes(self):
        result, seen, _ = self.complete("bench", {("gemini", None): SECRET}, [OPENAI_OK])
        self.assertEqual(seen, [("gemini", None)])
        self.assertNotIn("account", result)

    def test_an_explicit_account_beats_the_users(self):
        self.write(doc({}, {"irmao": None}, active="irmao"))
        result, seen, _ = self.complete("bench", {("gemini", "other"): SECRET}, [OPENAI_OK], account="other")
        self.assertEqual(seen, [("gemini", "other")])

    def test_a_broken_users_file_stops_the_call(self):
        (self.dir / "users.json").write_text("{not json", encoding="utf-8")
        with self.assertRaises(client.AiCallError):
            self.complete("bench", {}, [])


class ModeTests(Isolated):
    """D-5 (owner 2026-11-21): a working mode lives on the user (or its profile); emphasis only."""

    run_cli = CliTests.run_cli
    listed = CliTests.listed

    def setUp(self):
        super().setUp()
        os.environ.pop(users.MODE_ENV, None)

    def test_the_default_mode_is_business_and_costs_nothing(self):
        self.assertEqual(users.active_mode(doc({}, {"ana": None}), {}), ("business", "default"))
        self.assertEqual(self.run_cli("users", "add", "ana")[0], 0)
        listed = self.listed("users")
        self.assertEqual((listed["activeMode"], listed["users"][0]["mode"]), ("business", "business"))

    def test_a_mode_is_stored_on_the_user_and_followed_when_that_user_is_active(self):
        self.assertEqual(self.run_cli("users", "add", "ana")[0], 0)
        self.assertEqual(self.run_cli("users", "set", "ana", "--mode", "QA")[0], 0)
        self.assertEqual(self.run_cli("users", "use", "ana")[0], 0)
        listed = self.listed("users")
        self.assertEqual((listed["activeMode"], listed["activeModeWhy"]), ("qa", "user ana"))
        self.assertEqual(self.run_cli("users", "set", "ana", "--clear-mode")[0], 0)
        self.assertEqual(self.listed("users")["activeMode"], "business")

    def test_a_users_mode_beats_its_profiles_which_beats_the_default(self):
        document = doc({"check": []}, {"ana": "check", "bia": "check"})
        document["profiles"]["check"]["mode"] = "qa"
        document["users"]["bia"]["mode"] = "technical"
        self.assertEqual(users.effective_mode(document, "ana"), ("qa", "profile check"))
        self.assertEqual(users.effective_mode(document, "bia"), ("technical", "user bia"))

    def test_the_environment_wins_and_a_typo_is_refused(self):
        document = doc({}, {"ana": None}, active="ana")
        document["users"]["ana"]["mode"] = "qa"
        self.assertEqual(users.active_mode(document, {users.MODE_ENV: "technical"}), ("technical", users.MODE_ENV))
        with self.assertRaises(users.UserError):
            users.active_mode(document, {users.MODE_ENV: "wizard"})
        self.run_cli("users", "add", "ana")
        code, text = self.run_cli("users", "set", "ana", "--mode", "wizard")
        self.assertEqual(code, 2, text)

    def test_every_mode_in_the_catalogue_has_a_label_emphasis_and_review_focus(self):
        catalogue = users.modes()
        self.assertIn(catalogue["default"], catalogue["modes"])
        for mode_id, mode in catalogue["modes"].items():
            self.assertTrue(mode["label"] and mode["emphasis"] and users.mode_focus(mode_id), mode_id)

    def test_ai_context_adds_the_review_focus_only_for_a_non_default_mode(self):
        import npdev_ai as ai
        self.assertEqual(ai._context_mode(), ("business", "default"))
        with mock.patch.dict(os.environ, {users.MODE_ENV: "commercial"}):
            self.assertEqual(ai._context_mode()[0], "commercial")


if __name__ == "__main__":
    unittest.main()
