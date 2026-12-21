"""`npdev ai users import`: many provider keys from one JSON file (npdev_ai_keys), into the key store or Mockuper's .env."""
from __future__ import annotations

import argparse
import contextlib
import io
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import npdev_ai  # noqa: E402
import npdev_ai_keys as keys  # noqa: E402
import npdev_providers as prov  # noqa: E402
import npdev_users as users  # noqa: E402

CLI_DIR = Path(keys.__file__).resolve().parent
SHIPPED = prov.load_catalogue(CLI_DIR / "ai-providers.json")   # the shipped catalogue alone: no overlay from the machine
DOCUMENT = {"users": {"ana": {"profile": "pack"}, "bia": {"profile": "app"}, "sam": {"profile": "seed"}}}


def key(name: str) -> str:
    return f"key-{name}-0123456789abcdef"


def get(provider_id: str) -> dict:
    return prov.get_provider(provider_id, SHIPPED)


class FakeVault:
    """The vault's surface that the importer uses; `corrupt` makes the read-back differ from what was stored."""

    def __init__(self, preset: dict | None = None, corrupt: bool = False):
        self.keys = dict(preset or {})
        self.corrupt = corrupt

    def ids(self) -> dict:
        return {k: "" for k in self.keys}

    def set(self, key_id: str, value: str) -> None:
        self.keys[key_id] = value + "!" if self.corrupt else value

    def get(self, key_id: str):
        return self.keys.get(key_id)


class Workspace(unittest.TestCase):
    def setUp(self):
        self.dir = Path(tempfile.mkdtemp(prefix="keys-import-"))
        self.env_file = self.dir / "mockuper" / ".env"

    def spec_file(self, users_block: dict, name: str = "keys-import.json", **extra) -> Path:
        path = self.dir / name
        path.write_text(json.dumps({"schema": keys.SCHEMA, "users": users_block, **extra}, indent=2), encoding="utf-8")
        return path

    def plan(self, users_block: dict, env: Path | None = None):
        return keys.plan({"schema": keys.SCHEMA, "users": users_block}, DOCUMENT, get, env if env is not None else self.env_file)


class PlanTests(Workspace):
    def test_a_clean_file_gives_one_entry_per_filled_value(self):
        entries, errors, skipped = self.plan({"ana": {"gemini": key("a1"), "groq": "", "zai": None}, "bia": {"groq": key("b1")}})
        self.assertEqual(errors, [])
        self.assertEqual([(e["user"], e["provider"], e["store"]) for e in entries], [("ana", "gemini", "vault"), ("bia", "groq", "vault")])
        self.assertEqual(skipped, 2)

    def test_a_retired_providers_empty_slot_is_skipped_and_a_filled_one_is_refused_with_the_reason(self):
        """Inception left the catalogue on 2026-12-21: an old import file with its slot must keep working while empty."""
        entries, errors, skipped = self.plan({"ana": {"inception": "", "gemini": key("a1")}, "sam": {"_store": "mockuper-env", "inception": None}})
        self.assertEqual((errors, skipped), ([], 2))
        self.assertEqual([(e["user"], e["provider"]) for e in entries], [("ana", "gemini")])
        entries, errors, skipped = self.plan({"ana": {"inception": key("old")}})
        self.assertEqual((entries, skipped), ([], 0))
        self.assertEqual(len(errors), 1)
        self.assertIn("ana/inception: inception is retired", errors[0])
        self.assertIn("2026-12-28", errors[0])
        self.assertNotIn(key("old"), errors[0])   # an error never carries a key

    def test_placeholders_and_blank_values_are_skipped_not_stored(self):
        entries, errors, skipped = self.plan({"ana": {"gemini": "PASTE_KEY_HERE", "groq": "<your key>", "zai": "  ", "nvidia": "your-key"}})
        self.assertEqual((entries, errors, skipped), ([], [], 4))

    def test_everything_wrong_is_reported_together_and_nothing_is_planned_as_ok(self):
        entries, errors, _ = self.plan({"ghost": {"gemini": key("g")}, "ana": {"nosuch": key("n"), "kilo": key("k"), "groq": "short",
                                                                              "zai": "has a space inside"}})
        self.assertEqual(entries, [])
        text = "\n".join(errors)
        for needle in ("ghost: no such user", "ana/nosuch", "ana/kilo: kilo needs no key", "ana/groq: not a key", "ana/zai: not a key"):
            self.assertIn(needle, text)

    def test_the_same_key_for_two_users_of_one_provider_is_refused(self):
        shared = key("same")
        _, errors, _ = self.plan({"ana": {"gemini": shared}, "bia": {"gemini": shared}})
        self.assertEqual(len(errors), 1)
        self.assertIn("OWN account", errors[0])
        _, ok, _ = self.plan({"ana": {"gemini": shared}, "bia": {"groq": shared}})   # control: another provider is another account
        self.assertEqual(ok, [])

    def test_the_error_messages_never_carry_a_key(self):
        secret = key("topsecret")
        _, errors, _ = self.plan({"ghost": {"gemini": secret}, "ana": {"kilo": secret, "nosuch": secret}})
        self.assertTrue(errors)
        self.assertNotIn(secret, json.dumps(errors))

    def test_settings_must_be_known_and_the_store_valid(self):
        _, errors, _ = self.plan({"ana": {"_store": "paper", "gemini": key("a")}, "bia": {"_color": "red"}})
        self.assertEqual(len(errors), 2)
        self.assertIn("_store must be", errors[0])
        self.assertIn("unknown setting _color", errors[1])
        _, ok, _ = self.plan({"ana": {"_note": "free text", "_comment1": "more", "gemini": ""}})
        self.assertEqual(ok, [])

    def test_the_mockuper_store_needs_a_known_provider_a_found_env_and_a_safe_value(self):
        block = {"_store": "mockuper-env", "groq": key("s1")}
        entries, errors, _ = self.plan({"sam": block})
        self.assertEqual((errors, entries[0]["store"]), ([], "mockuper-env"))
        unread = {k: v for k, v in keys.MOCKUPER_ENV_VARS.items() if k != "cohere"}   # cohere stands for one Mockuper lacks
        with mock.patch.dict(keys.MOCKUPER_ENV_VARS, unread, clear=True):
            _, errors, _ = self.plan({"sam": {"_store": "mockuper-env", "cohere": key("c")}})
        self.assertIn("Mockuper has no cohere provider", errors[0])
        _, errors, _ = keys.plan({"schema": keys.SCHEMA, "users": {"sam": block}}, DOCUMENT, get, None)
        self.assertIn("Mockuper's .env was not found", errors[0])
        _, errors, _ = self.plan({"sam": {"_store": "mockuper-env", "groq": "abc#defghijkl"}})
        self.assertIn("a .env line cannot hold safely", errors[0])


    def test_a_mockuper_only_provider_is_accepted_in_the_mockuper_store_and_in_the_vault(self):
        self.assertNotIn("sambanova", {p["id"] for p in SHIPPED})   # the premise: the catalogue does not know it
        entries, errors, _ = self.plan({"sam": {"_store": "mockuper-env", "sambanova": key("s1")}})
        self.assertEqual((errors, [(e["provider"], e["store"]) for e in entries]), ([], [("sambanova", "mockuper-env")]))
        entries, errors, _ = self.plan({"ana": {"sambanova": key("a1")}})   # a seed account lends its own key from the vault
        self.assertEqual((errors, [(e["provider"], e["store"]) for e in entries]), ([], [("sambanova", "vault")]))
        _, errors, _ = self.plan({"ana": {"sambanova": key("a1")}, "bia": {"sambanova": key("a1")}})
        self.assertIn("each user needs the key of its OWN account", errors[0])   # the one-key-per-account rule still holds
        _, errors, _ = self.plan({"ana": {"sambanova": "short"}})
        self.assertIn("ana/sambanova: not a key", errors[0])
        _, errors, _ = self.plan({"sam": {"_store": "mockuper-env", "sambanova": "short"}})   # the key checks still apply
        self.assertIn("sam/sambanova: not a key", errors[0])
        _, errors, _ = self.plan({"sam": {"_store": "mockuper-env", "nosuch": key("n")}})   # and an unknown name is still unknown
        self.assertNotIn("read only by Mockuper", errors[0])


class StoreTests(Workspace):
    def test_a_mockuper_only_key_lands_in_its_own_env_variable(self):
        entries, _, _ = self.plan({"sam": {"_store": "mockuper-env", "sambanova": key("s1")}})
        stored, _, errors = keys.store(entries, FakeVault(), prov.account_key_id, self.env_file, False)
        self.assertEqual((errors, len(stored)), ([], 1))
        self.assertEqual(self.env_file.read_text(), f"SAMBANOVA_API_KEY={key('s1')}\n")

    def test_vault_keys_are_stored_under_provider_and_user_and_read_back(self):
        entries, _, _ = self.plan({"ana": {"gemini": key("a1"), "groq": key("a2")}, "bia": {"gemini": key("b1")}})
        vault = FakeVault()
        stored, kept, errors = keys.store(entries, vault, prov.account_key_id, self.env_file, False)
        self.assertEqual((errors, kept, len(stored)), ([], [], 3))
        self.assertEqual(vault.keys, {"gemini:ana": key("a1"), "groq:ana": key("a2"), "gemini:bia": key("b1")})
        self.assertFalse(any(r["replaced"] for r in stored))

    def test_an_existing_key_is_replaced_and_flagged_or_kept_on_request(self):
        entries, _, _ = self.plan({"ana": {"gemini": key("new")}})
        vault = FakeVault({"gemini:ana": key("old")})
        stored, _, _ = keys.store(entries, vault, prov.account_key_id, self.env_file, False)
        self.assertTrue(stored[0]["replaced"])
        self.assertEqual(vault.keys["gemini:ana"], key("new"))
        vault = FakeVault({"gemini:ana": key("old")})
        stored, kept, _ = keys.store(entries, vault, prov.account_key_id, self.env_file, True)
        self.assertEqual((stored, len(kept), vault.keys["gemini:ana"]), ([], 1, key("old")))

    def test_a_store_that_returns_another_value_is_an_error_without_the_key(self):
        entries, _, _ = self.plan({"ana": {"gemini": key("a1")}})
        stored, _, errors = keys.store(entries, FakeVault(corrupt=True), prov.account_key_id, self.env_file, False)
        self.assertEqual(stored, [])
        self.assertIn("ana/gemini: not stored", errors[0])
        self.assertNotIn(key("a1"), errors[0])

    def test_the_env_file_gets_lines_replaced_added_and_nothing_else_touched(self):
        self.env_file.parent.mkdir(parents=True)
        self.env_file.write_bytes(b"# my keys\r\nGROQ_API_KEY=oldoldoldold\r\nTARGET_API_URL=http://localhost:8080\r\n")
        entries, _, _ = self.plan({"sam": {"_store": "mockuper-env", "groq": key("s1"), "zai": key("s2")}})
        stored, _, errors = keys.store(entries, FakeVault(), prov.account_key_id, self.env_file, False)
        self.assertEqual(errors, [])
        self.assertEqual({(r["provider"], r["replaced"]) for r in stored}, {("groq", True), ("zai", False)})
        text = self.env_file.read_bytes().decode()
        self.assertEqual(text, f"# my keys\r\nGROQ_API_KEY={key('s1')}\r\nTARGET_API_URL=http://localhost:8080\r\nZAI_API_KEY={key('s2')}\r\n")

    def test_the_env_file_is_created_when_missing_and_skip_existing_keeps_a_filled_line(self):
        entries, _, _ = self.plan({"sam": {"_store": "mockuper-env", "groq": key("s1")}})
        stored, _, _ = keys.store(entries, FakeVault(), prov.account_key_id, self.env_file, False)
        self.assertEqual((len(stored), self.env_file.read_text()), (1, f"GROQ_API_KEY={key('s1')}\n"))
        entries, _, _ = self.plan({"sam": {"_store": "mockuper-env", "groq": key("other")}})
        stored, kept, _ = keys.store(entries, FakeVault(), prov.account_key_id, self.env_file, True)
        self.assertEqual((stored, len(kept), key("s1") in self.env_file.read_text()), ([], 1, True))
        self.env_file.write_text("GROQ_API_KEY=\n")   # an empty line is not a key: it is filled even with skip_existing
        stored, _, _ = keys.store(entries, FakeVault(), prov.account_key_id, self.env_file, True)
        self.assertEqual((len(stored), self.env_file.read_text()), (1, f"GROQ_API_KEY={key('other')}\n"))


class WipeAndTemplateTests(Workspace):
    def test_blank_file_empties_only_the_imported_keys_and_keeps_the_notes(self):
        path = self.spec_file({"ana": {"gemini": key("a"), "groq": key("g")}, "bia": {"gemini": key("b")}}, _readme=["keep me"])
        keys.blank_file(path, [{"user": "ana", "provider": "gemini"}, {"user": "bia", "provider": "gemini"}])
        data = json.loads(path.read_text(encoding="utf-8"))
        self.assertEqual(data["users"], {"ana": {"gemini": "", "groq": key("g")}, "bia": {"gemini": ""}})
        self.assertEqual(data["_readme"], ["keep me"])

    def test_the_template_covers_every_user_free_providers_first_and_the_seed_profile_goes_to_mockuper(self):
        template = keys.build_template(DOCUMENT, SHIPPED)
        self.assertEqual(sorted(template["users"]), ["ana", "bia", "sam"])
        ana = list(template["users"]["ana"])
        self.assertLess(ana.index("gemini"), ana.index("cerebras"))   # free before paid
        self.assertNotIn("kilo", ana)                                  # a keyless provider has no slot
        self.assertEqual(template["users"]["sam"]["_store"], "mockuper-env")
        self.assertEqual(sorted(p for p in template["users"]["sam"] if not p.startswith("_")), sorted(keys.MOCKUPER_ENV_VARS))
        self.assertTrue(all(v == "" for p, v in template["users"]["ana"].items()))
        self.assertIn("sambanova", template["users"]["sam"])                 # the seed profile gets the Mockuper-only slot
        self.assertNotIn("sambanova", template["users"]["ana"])              # a vault user does not
        self.assertEqual(template["_signup"]["sambanova"], keys.MOCKUPER_ONLY["sambanova"])
        no_seed = keys.build_template({"users": {"ana": {"profile": "pack"}}}, SHIPPED)
        self.assertNotIn("sambanova", no_seed["_signup"])                    # no seed user, no reason to mention it

    def test_add_missing_adds_only_new_slots_and_never_touches_a_key_a_note_or_a_store(self):
        path = self.spec_file({"ana": {"gemini": key("a1")}, "sam": {"_store": "mockuper-env", "_note": "mine", "groq": key("s1")}},
                              _readme=["keep me"], _signup={"gemini": "https://mine"})
        template = keys.build_template(DOCUMENT, SHIPPED)
        added = keys.add_missing_slots(path, template)
        after = json.loads(path.read_text())
        self.assertEqual(after["users"]["ana"]["gemini"], key("a1"))           # the key stays
        self.assertEqual((after["users"]["sam"]["groq"], after["users"]["sam"]["_note"]), (key("s1"), "mine"))
        self.assertEqual(after["_readme"], ["keep me"])
        self.assertEqual(after["_signup"]["gemini"], "https://mine")            # a signup link already there is not replaced
        self.assertIn("ana/groq", added)
        self.assertIn("sam/sambanova", added)
        self.assertIn("bia/gemini", added)                                      # a user the file lacked gets its slots too
        self.assertNotIn("ana/gemini", added)
        self.assertEqual(set(after["users"]["ana"]), {p for p in template["users"]["ana"]})
        path.write_text(json.dumps(after), encoding="utf-8")                    # compact on purpose: a rewrite would re-indent it
        before = path.read_bytes()
        self.assertEqual(keys.add_missing_slots(path, template), [])           # idempotent, and it does not rewrite the file
        self.assertEqual(path.read_bytes(), before)

    def test_the_shipped_sample_is_a_valid_file_for_the_four_owner_users(self):
        sample = json.loads((CLI_DIR / "ai-keys-import.sample.json").read_text(encoding="utf-8"))
        document = {"users": {name: {} for name in ("pack-builder", "app-builder", "checker", "seeder")}}
        entries, errors, skipped = keys.plan(sample, document, get, self.env_file)
        self.assertEqual((entries, errors), ([], []))
        self.assertEqual(skipped, 3 * 11 + 8)   # three vault users x eleven providers, the seeder x the eight free ones Mockuper reads
        self.assertIn("sambanova", sample["users"]["seeder"])
        self.assertNotIn("sambanova", sample["users"]["checker"])   # only Mockuper reads it: no vault slot
        wanted = {"gemini", "groq", "openrouter", "zai", "mistral", "nvidia", "cohere"}
        for name in ("pack-builder", "app-builder", "checker"):
            self.assertTrue(wanted <= set(sample["users"][name]), name)
        self.assertTrue(all(v == "" for block in sample["users"].values() for p, v in block.items() if not p.startswith("_")))

    def test_the_environment_finds_the_mockuper_env_by_contents_not_by_name(self):
        root = self.dir / "anything-at-all"
        (root / "src" / "mockuper").mkdir(parents=True)
        (root / "pyproject.toml").write_text("[project]\n", encoding="utf-8")
        exe = root / ".venv" / "Scripts" / "mockuper.exe"
        exe.parent.mkdir(parents=True)
        exe.write_text("", encoding="utf-8")
        self.assertEqual(keys.mockuper_env_path({keys.MOCKUPER_CMD_VAR: str(exe)}, which=lambda _: None), root.resolve() / ".env")
        self.assertEqual(keys.mockuper_env_path({keys.ENV_PATH_VAR: str(self.dir / "x.env")}), self.dir / "x.env")
        self.assertIsNone(keys.mockuper_env_path({}, which=lambda _: None, start=self.dir / "deep" / "a" / "b" / "c" / "x.py"))   # four empty levels above

    def test_without_any_setting_a_checkout_beside_the_repository_is_found_by_contents(self):
        workspace = self.dir / "ws"
        repo_file = workspace / "group" / "repo" / "NPDevCli" / "npdev_ai_keys.py"
        repo_file.parent.mkdir(parents=True)
        decoy = workspace / "Mockuper-lookalike"                      # a folder with the right NAME but not the contents is ignored
        decoy.mkdir()
        project = workspace / "whatever-it-is-called"
        (project / "src" / "mockuper").mkdir(parents=True)
        (project / "pyproject.toml").write_text("[project]\n", encoding="utf-8")
        self.assertEqual(keys.mockuper_env_path({}, which=lambda _: None, start=repo_file), project / ".env")


class CommandTests(Workspace):
    """`npdev ai users import` end to end: the argument parser, the users file, the catalogue, a fake vault."""

    def setUp(self):
        super().setUp()
        self.users_file = self.dir / "users.json"
        self.users_file.write_text(json.dumps({"schemaVersion": users.SCHEMA_VERSION, "active": None, "profiles": {"seed": {"displayName": "seed", "aiRoles": []}},
                                               "users": {"ana": {"displayName": "ana"}, "sam": {"displayName": "sam", "profile": "seed"}}}),
                                   encoding="utf-8")
        patcher = mock.patch.dict(os.environ, {users.PATH_ENV: str(self.users_file)})
        patcher.start()
        self.addCleanup(patcher.stop)
        self.vault = FakeVault()
        for target in (mock.patch.object(prov, "Vault", return_value=self.vault), mock.patch.object(prov, "load_catalogue", return_value=SHIPPED)):
            target.start()
            self.addCleanup(target.stop)

    def cli(self, *argv) -> tuple[int, str]:
        parser = argparse.ArgumentParser()
        npdev_ai.add_arguments(parser.add_subparsers(dest="ai_command"))
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
            code = npdev_ai.run(parser.parse_args(["users", "import", *argv, "--json"]))
        return code, out.getvalue()

    def test_import_stores_everything_blanks_the_file_and_prints_no_key(self):
        path = self.spec_file({"ana": {"gemini": key("a1"), "groq": ""}, "sam": {"_store": "mockuper-env", "groq": key("s1")}})
        code, out = self.cli(str(path), "--mockuper-env", str(self.env_file))
        report = json.loads(out)
        self.assertEqual((code, report["ok"], report["wiped"], report["skipped"]), (0, True, True, 1))
        self.assertEqual(self.vault.keys, {"gemini:ana": key("a1")})
        self.assertEqual(self.env_file.read_text(), f"GROQ_API_KEY={key('s1')}\n")
        self.assertEqual(json.loads(path.read_text())["users"]["ana"], {"gemini": "", "groq": ""})
        self.assertNotIn(key("a1"), out)
        self.assertNotIn(key("s1"), out)

    def test_check_and_no_wipe_and_errors_leave_everything_as_it_was(self):
        path = self.spec_file({"ana": {"gemini": key("a1")}})
        before = path.read_text()
        code, out = self.cli(str(path), "--check")
        self.assertEqual((code, json.loads(out)["check"], self.vault.keys, path.read_text()), (0, True, {}, before))
        code, _ = self.cli(str(path), "--no-wipe")
        self.assertEqual((code, path.read_text()), (0, before))
        self.assertEqual(self.vault.keys, {"gemini:ana": key("a1")})
        bad = self.spec_file({"ana": {"gemini": key("a2")}, "ghost": {"groq": key("g")}}, name="bad.json")
        self.vault.keys.clear()
        code, out = self.cli(str(bad))
        self.assertEqual((code, json.loads(out)["ok"], self.vault.keys), (2, False, {}))   # one bad entry: nothing stored at all
        self.assertIn(key("a2"), bad.read_text())                                            # and nothing blanked

    def test_a_failed_store_leaves_the_file_with_its_keys(self):
        path = self.spec_file({"ana": {"gemini": key("a1")}})
        self.vault.corrupt = True
        code, out = self.cli(str(path))
        self.assertEqual((code, json.loads(out)["wiped"]), (2, False))
        self.assertIn(key("a1"), path.read_text())

    def test_template_writes_the_default_file_once_and_never_overwrites(self):
        code, out = self.cli("--template")
        target = self.users_file.parent / keys.FILE_NAME
        self.assertEqual((code, Path(json.loads(out)["template"])), (0, target))
        self.assertEqual(sorted(json.loads(target.read_text())["users"]), ["ana", "sam"])
        code, out = self.cli("--template")
        self.assertEqual(code, 2)
        self.assertIn("already exists", out)

    def test_add_missing_command_fills_the_gaps_of_the_default_file_and_refuses_a_missing_or_foreign_one(self):
        code, out = self.cli("--add-missing")
        self.assertEqual(code, 2)                                               # no file yet: --template is the way
        self.assertIn("does not exist", out)
        target = self.spec_file({"ana": {"gemini": key("a1")}}, name=keys.FILE_NAME)
        target = self.users_file.parent / keys.FILE_NAME
        self.assertEqual(target.parent, self.dir)
        code, out = self.cli("--add-missing")
        report = json.loads(out)
        self.assertEqual((code, report["ok"]), (0, True))
        self.assertIn("ana/groq", report["added"])
        self.assertIn("sam/sambanova", report["added"])
        after = json.loads(target.read_text())
        self.assertEqual(after["users"]["ana"]["gemini"], key("a1"))
        self.assertNotIn(key("a1"), out)                                        # a key is never printed
        code, out = self.cli("--add-missing")
        self.assertEqual((code, json.loads(out)["added"]), (0, []))             # second run: nothing missing
        other = self.dir / "other.json"
        other.write_text('{"hello": 1}', encoding="utf-8")
        code, out = self.cli("--add-missing", str(other))
        self.assertEqual(code, 2)
        self.assertIn(keys.SCHEMA, out)

    def test_a_missing_or_foreign_file_is_a_clear_error(self):
        code, out = self.cli(str(self.dir / "nope.json"))
        self.assertEqual(code, 2)
        self.assertIn("does not exist", out)
        other = self.dir / "other.json"
        other.write_text('{"hello": 1}', encoding="utf-8")
        code, out = self.cli(str(other))
        self.assertEqual(code, 2)
        self.assertIn(keys.SCHEMA, out)


if __name__ == "__main__":
    unittest.main()
