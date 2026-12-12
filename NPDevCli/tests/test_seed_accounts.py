"""Seed accounts (npdev_seed_accounts + `seed --accounts`): the day's quota is per ACCOUNT. Each account runs under its own provider keys
and in its own Mockuper working folder (its own quota counter); packs are divided over the accounts beforehand and never move to another one; a key never
reaches the ledger, a message or another account. A fake runner records the folder and the environment of every Mockuper call."""

from __future__ import annotations

import io
import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

CLI_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CLI_DIR))
sys.path.insert(0, str(CLI_DIR / "tests"))
import npdev_ai_keys as keys  # noqa: E402
import npdev_pack_seed as seed  # noqa: E402
import npdev_providers as prov  # noqa: E402
import npdev_seed_accounts as accounts  # noqa: E402
import test_pack_seed as base  # noqa: E402

USERS = {"users": {"sam": {"profile": "seed"}, "ana": {"profile": "pack"}, "bia": {"profile": "app"}, "cy": {"profile": "checker"}}}
KEY_ANA, KEY_BIA = "ana-groq-0123456789abcdef", "bia-gemini-0123456789abcdef"
VAULT = {prov.account_key_id("groq", "ana"): KEY_ANA, prov.account_key_id("zai", "ana"): "ana-zai-0123456789abcdef",
         prov.account_key_id("gemini", "bia"): KEY_BIA, prov.account_key_id("cohere", "cy"): "cy-cohere-0123456789abcdef"}   # cohere: patched out below
# cohere stands for a provider Mockuper does not read (it reads every catalogue provider since 2026-12-12)
_UNREAD = mock.patch.dict(keys.MOCKUPER_ENV_VARS, {k: v for k, v in keys.MOCKUPER_ENV_VARS.items() if k != "cohere"}, clear=True)


def setUpModule():
    _UNREAD.start()


def tearDownModule():
    _UNREAD.stop()


class ResolveTests(unittest.TestCase):
    def test_names_in_order_with_the_seed_profile_as_the_master(self):
        self.assertEqual(accounts.resolve("ana,sam,bia", USERS, VAULT), ["ana", None, "bia"])

    def test_all_is_the_master_then_every_user_with_a_key_mockuper_reads(self):
        self.assertEqual(accounts.resolve("all", USERS, VAULT), [None, "ana", "bia"])     # cy has only a cohere key: not usable

    def test_a_bad_account_is_refused_with_the_way_out(self):
        for spec, needle in (("ghost", "no such user"), ("cy", "has no key Mockuper can read"), ("", "no seed account"),
                             ("ana,ana", "listed twice"), ("sam,sam", "listed twice")):
            with self.assertRaises(accounts.AccountError) as ctx:
                accounts.resolve(spec, USERS, VAULT)
            self.assertIn(needle, str(ctx.exception), spec)

    def test_keys_of_lists_provider_names_only_and_skips_what_mockuper_cannot_read(self):
        self.assertEqual(sorted(accounts.keys_of("ana", VAULT)), ["groq", "zai"])
        self.assertEqual(accounts.keys_of("cy", VAULT), [])
        self.assertTrue(set(keys.MOCKUPER_ENV_VARS) >= set(accounts.keys_of("ana", VAULT)))


class HomeAndEnvTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root, self.master = Path(self.tmp.name) / "workshop", Path(self.tmp.name) / "mockuper"
        self.master.mkdir()
        (self.master / "providers.yaml").write_text("schema_version: 2\n", encoding="utf-8")

    def test_an_account_gets_its_own_folder_with_the_masters_providers_kept_current(self):
        home = accounts.home_for(self.root, self.master, "ana")
        self.assertEqual(home, self.root / accounts.HOMES_DIR / "ana")
        self.assertEqual((home / "providers.yaml").read_text(), "schema_version: 2\n")
        self.assertFalse((home / ".env").exists())                                  # no key is ever written to a file
        (self.master / "providers.yaml").write_text("schema_version: 2\n# changed\n", encoding="utf-8")
        self.assertEqual((accounts.home_for(self.root, self.master, "ana") / "providers.yaml").read_text(), "schema_version: 2\n# changed\n")
        self.assertNotEqual(accounts.home_for(self.root, self.master, "bia"), home)      # one folder per account: one quota counter each

    def test_the_environment_holds_the_accounts_keys_and_none_of_the_masters(self):
        shell = {"PATH": "x", "GROQ_API_KEY": "the-masters-key", "GEMINI_API_KEY": "the-masters-other", "UNRELATED": "1"}
        env = accounts.env_for(shell, "ana", VAULT.get)
        self.assertEqual(env["GROQ_API_KEY"], KEY_ANA)
        self.assertEqual(env["ZAI_API_KEY"], "ana-zai-0123456789abcdef")
        self.assertNotIn("GEMINI_API_KEY", env)                                     # ana has no gemini key and must not borrow the master's
        self.assertEqual((env["PATH"], env["UNRELATED"]), ("x", "1"))
        self.assertEqual(shell["GROQ_API_KEY"], "the-masters-key")                  # the input is not touched


class DayBudgetTests(unittest.TestCase):
    def test_a_day_is_counted_per_account_and_old_lines_belong_to_the_master(self):
        records = [{"at": "2026-12-07T08:00:00Z", "tokens_spent": 1000},
                   {"at": "2026-12-07T09:00:00Z", "tokens_spent": 200, "account": "ana"},
                   {"at": "2026-12-07T10:00:00Z", "tokens_spent": 30, "account": "ana"},
                   {"at": "2026-12-06T10:00:00Z", "tokens_spent": 9999, "account": "ana"}]
        self.assertEqual(seed.day_spent(records, "2026-12-07"), 1000)                # the master: no `account` field
        self.assertEqual(seed.day_spent(records, "2026-12-07", "ana"), 230)
        self.assertEqual(seed.day_spent(records, "2026-12-07", "bia"), 0)


class BatchOverAccountsTests(base.SeedCase):
    """Two accounts through a real batch with the fake Mockuper of test_pack_seed."""

    def setUp(self):
        super().setUp()
        self.mockuper_calls: list[dict] = []
        self.says: list[str] = []
        world = self.world
        for name in ("polls", "quotes"):
            world.add_pack(name, "ops")
        original = world.runner

        def recording(args, env, limit, cwd=None):
            if args[0] == "mockuper":
                self.mockuper_calls.append({"verb": args[1], "cwd": cwd, "env": dict(env)})
            return original(args, env, limit, cwd)

        self.ctx_base = world.ctx()
        self.ctx_base.run = recording
        self.ctx_base.say = self.says.append
        self.ctx_base.env = {"PATH": "x"}
        self.pool = seed.make_account_ctxs(self.ctx_base, [None, "ana"], VAULT.get)

    def test_each_pack_goes_to_its_account_by_the_division_under_its_own_keys_and_folder(self):
        specs = [base.spec("polls"), base.spec("quotes")]
        self.assertEqual(seed.run_batch(self.ctx_base, specs, seed.Options(), False, accounts=self.pool), 0)
        records = {r["pack"]: r for r in self.world.ledger()}
        self.assertNotIn("account", records["polls"])                               # first task: the first named account (the master)
        self.assertEqual(records["quotes"]["account"], "ana")                       # second task: the next account, in order
        self.assertEqual((records["polls"]["division"], records["quotes"]["division"]), ("round-robin", "round-robin"))
        by_account = {("ana" if c["cwd"] != self.world.home else "master"): c for c in self.mockuper_calls}
        self.assertEqual(by_account["ana"]["cwd"], self.world.root / accounts.HOMES_DIR / "ana")
        self.assertEqual(by_account["ana"]["env"]["GROQ_API_KEY"], KEY_ANA)
        self.assertNotIn("GROQ_API_KEY", by_account["master"]["env"])               # the master's keys stay in its .env: nothing is injected
        self.assertTrue(any("(account ana, round-robin, 0 spent today)" in line for line in self.says))

    def test_no_key_reaches_the_ledger_the_messages_or_the_dry_run_log(self):
        seed.run_batch(self.ctx_base, [base.spec("polls"), base.spec("quotes")], seed.Options(), False, accounts=self.pool)
        haystack = (self.world.root / seed.LEDGER_FILE).read_text(encoding="utf-8") + "\n".join(self.says)
        for path in self.world.root.rglob("*"):
            if path.is_file():
                haystack += path.read_text(encoding="utf-8", errors="replace")
        for secret in VAULT.values():
            self.assertNotIn(secret, haystack)

    def test_a_task_whose_account_has_spent_its_day_waits_for_that_account_and_is_never_given_to_another(self):
        specs = [base.spec("polls"), base.spec("quotes"), base.spec("surveys")]
        self.world.plan = base.PLAN_TEXT.replace("~4050 tokens", "~1000 tokens")      # a cheap estimate that passes the gate, but the run spends 3594
        self.assertEqual(seed.run_batch(self.ctx_base, specs, seed.Options(day_budget_tokens=3000), False, accounts=self.pool), 0)
        ledger = self.world.ledger()
        self.assertEqual(sorted((r.get("account") or "seeder") for r in ledger), ["ana", "seeder"])   # one pack each, then both are over 3000
        self.assertTrue(any("WAIT surveys@1.0.0" in line for line in self.says))   # the third task is the master's: it waits for the master
        self.assertTrue(any("tasks waiting for their own account's next day: seeder 1" in line for line in self.says))
        self.assertEqual(len(self.world.ledger()), 2)                               # nobody took it over: the master has no day, ana has no day either

    def test_the_cost_gate_counts_the_accounts_own_day(self):
        (self.world.root / seed.LEDGER_FILE).write_text(
            json.dumps({"at": "2026-12-04T08:00:00Z", "pack": "z", "version": "1.0.0", "tokens_spent": seed.DAY_BUDGET_TOKENS - 1000}) + "\n", encoding="utf-8")   # the master is nearly out
        rec = seed.seed_pack(self.pool[0], "polls@1.0.0", seed.Options())
        self.assertEqual(rec["exit"], 6)                                            # the master: (day - 1000) + 4050 is over its day
        rec = seed.seed_pack(self.pool[1], "quotes@1.0.0", seed.Options())
        self.assertEqual(rec["exit"], 0)                                            # ana's own day is empty
        self.assertEqual(rec["account"], "ana")

    def test_without_accounts_the_batch_behaves_as_before(self):
        self.assertEqual(seed.run_batch(self.ctx_base, [base.spec("polls")], seed.Options(), False), 0)
        self.assertNotIn("account", self.world.ledger()[0])
        self.assertFalse(any("account" in line for line in self.says if line.startswith("[")))


class CommandTests(unittest.TestCase):
    def test_the_option_parses_and_defaults_to_no_accounts(self):
        import argparse
        parser = argparse.ArgumentParser()
        seed.add_arguments(parser.add_subparsers(dest="workshop_command"))
        self.assertEqual(parser.parse_args(["seed", "a@1.0.0", "--accounts", "all"]).accounts, "all")
        self.assertIsNone(parser.parse_args(["seed", "a@1.0.0"]).accounts)

    def test_a_bad_account_is_a_refusal_with_exit_2(self):
        import argparse
        import contextlib
        from unittest import mock
        parser = argparse.ArgumentParser()
        seed.add_arguments(parser.add_subparsers(dest="workshop_command"))
        with tempfile.TemporaryDirectory() as tmp:
            args = parser.parse_args(["seed", "a@1.0.0", "--accounts", "ghost", "--root", tmp])
            fake_vault = mock.Mock(ids=lambda: {}, get=lambda key_id: None)
            out = io.StringIO()
            with mock.patch.object(seed, "make_ctx", return_value=mock.Mock()), mock.patch.object(prov, "Vault", return_value=fake_vault), \
                    mock.patch("npdev_users.read", return_value=USERS), contextlib.redirect_stdout(out):
                code = seed.main(None, args, "seed")
            self.assertEqual(code, 2)
            self.assertIn("ghost: no such user", out.getvalue())


if __name__ == "__main__":
    unittest.main()
