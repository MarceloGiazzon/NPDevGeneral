"""`npdev pack workshop seed` (npdev_pack_seed): the plan/AI-line parsers, the cost gate, the ledger, the override and e-mail rules, and the
whole per-pack flow driven by a fake runner (no Mockuper, no app, no AI): the gate stops a pack BEFORE the AI run, a plan refusal or a crash is
a verdict and not a dead batch, a seed installs demo/ and a refresh replaces only the cache, spent tokens are measured from the cache (so a
timeout or a failure still counts against the day), and nothing here ever passes --apply."""

from __future__ import annotations

import contextlib
import io
import json
import os
import re
import shutil
import sys
import tempfile
import time
import unittest
from datetime import datetime, timezone
from pathlib import Path
from unittest import mock

CLI_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CLI_DIR))
import npdev_pack_seed as seed  # noqa: E402

PLAN_TEXT = """Plano - tier medio, seed 7, locale pt_BR
Estimativa: 5 chamada(s) LLM, ~4050 tokens, 0.5 min

surveys__Survey: ~8 linha(s); 4 chamada(s)
  id                       key       [schema]
  title                    llm_pool  [e2] Titulo curto
  status                   local     [schema] DRAFT 20%
surveys__SurveyResponse: ~16 linha(s) (1-3 por surveys__Survey); 1 chamada(s)
  comment                  llm_rows  [e2] Comentario do respondente
  ownerId                  server    [config]
aviso: cota diaria desconhecida em algum modelo
"""
RUN_TEXT = """linhas: surveys__Survey=8, surveys__SurveyResponse=16
IA: 2 chamada(s), 3594 tokens, 0 do cache
DRY-RUN: 24 requisicao(oes) em .mockuper\\runs\\20261204-034815-29/requests.jsonl; nada enviado (use --apply)
"""
ALLOWED = re.compile(r"(^|\.)(example\.(com|org|net)|test|localhost)$")
NOW = datetime(2026, 12, 4, 12, 0, tzinfo=timezone.utc)


class ParserTests(unittest.TestCase):
    def test_plan_estimate_tables_and_ai_columns(self):
        plan = seed.parse_plan(PLAN_TEXT)
        self.assertEqual((plan["calls"], plan["tokens"], plan["minutes"], plan["tables"]), (5, 4050, 0.5, 2))
        self.assertEqual([c[:4] for c in plan["ai_columns"]],
                         [["surveys__Survey", "title", "llm_pool", "e2"], ["surveys__SurveyResponse", "comment", "llm_rows", "e2"]])

    def test_ai_line_and_rows(self):
        self.assertEqual(seed.parse_ai_line(RUN_TEXT), (2, 3594, 0))
        self.assertEqual(seed.parse_ai_line("nothing here"), (0, 0, 0))
        self.assertEqual(seed.parse_rows(RUN_TEXT), {"surveys__Survey": 8, "surveys__SurveyResponse": 16})
        self.assertEqual(seed.parse_rows(""), {})

    def test_ladder_status_and_steps(self):
        out = "x@1.0.0: POPULATED\n  PASS    populate   12.3s  40 row(s) in 5 table(s)\n  SKIPPED screens   0.0s  not asked\n"
        status, steps = seed.parse_ladder(out)
        self.assertEqual(status, "POPULATED")
        self.assertEqual(steps["populate"], ("PASS", "40 row(s) in 5 table(s)"))
        self.assertEqual(seed.parse_ladder("garbage")[0], "?")

    def test_cache_tokens_reads_usage_and_ignores_the_rest(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            (folder / "a.json").write_text(json.dumps({"usage": {"prompt_tokens": 100, "completion_tokens": 50}}), encoding="utf-8")
            (folder / "b.json").write_text(json.dumps({"usage": "not a dict"}), encoding="utf-8")
            (folder / "c.json").write_text("{broken", encoding="utf-8")
            (folder / "providers.yaml").write_text("x", encoding="utf-8")
            self.assertEqual(seed.cache_tokens(folder), {"a.json": 150})
            self.assertEqual(seed.cache_tokens(folder / "missing"), {})

    def test_a_missing_command_is_a_verdict_not_a_crash(self):
        code, out, err = seed.default_runner(["a-command-that-does-not-exist-xyz"], {}, 5)
        self.assertEqual((code, out), (127, ""))
        self.assertIn("cannot start", err)


class GateAndLedgerTests(unittest.TestCase):
    def test_gate(self):
        def room(usable=3, tokens=None, calls=None):
            return {"user": "ana", "totals": {"usable_models": usable, "left_tokens": tokens, "left_requests": calls}}
        self.assertIsNone(seed.gate(4000, 12000, room()))                              # models without a declared day limit: they decide
        self.assertIn("over the 12000", seed.gate(15000, 12000, room()))
        self.assertIn("no token estimate", seed.gate(None, 12000, room()))
        self.assertIsNone(seed.gate(12000, 12000, room(tokens=12000)))                 # the limits themselves are allowed
        self.assertIn("ana has no model left today", seed.gate(4000, 12000, room(usable=0)))
        self.assertIn("5000 tokens left today", seed.gate(9000, 12000, room(tokens=5000)))
        self.assertIn("20 requests left today", seed.gate(4000, 12000, room(calls=20), calls=28))
        self.assertIn("could not read the user's quota", seed.gate(4000, 12000, None))   # an unread quota is not a pass
        self.assertIsNone(seed.gate(0, 12000, room(usable=0)))                       # an all-local pack spends nothing, even with no model left

    def test_day_spent_counts_only_that_utc_day(self):
        recs = [{"at": "2026-12-04T01:00:00Z", "tokens_spent": 100}, {"at": "2026-12-03T23:59:59Z", "tokens_spent": 999},
                {"at": "2026-12-04T09:00:00Z", "tokens_spent": 50}, {"pack": "x"}]
        self.assertEqual(seed.day_spent(recs, "2026-12-04"), 150)

    def test_finished_reads_every_line_of_the_pack_per_kind(self):
        planned = {"pack": "a", "version": "1.0.0", "plan_exit": 0}
        seeded = {"pack": "a", "version": "1.0.0", "mode": "seed", "exit": 0}
        authored = {"pack": "a", "version": "1.0.0", "mode": "author", "exit": 0}
        refreshed = {"pack": "a", "version": "1.0.0", "mode": "refresh", "exit": 0}
        failed = {"pack": "a", "version": "1.0.0", "mode": "seed", "exit": 4}
        refused = {"pack": "a", "version": "1.0.0", "mode": "seed", "exit": 2}
        self.assertTrue(seed.finished([planned], "plan"))       # a line of the old plan sweep has no mode and still counts
        self.assertFalse(seed.finished([planned], "seed"))
        self.assertTrue(seed.finished([seeded], "seed"))
        self.assertFalse(seed.finished([failed], "seed"))
        self.assertTrue(seed.finished([seeded, refused], "seed"))       # a refused re-run does not undo a finished pack
        self.assertFalse(seed.finished([seeded], "refresh"))            # a refresh is for packs that ARE seeded: a seed must not skip it
        self.assertTrue(seed.finished([seeded, refreshed], "refresh"))
        self.assertFalse(seed.finished([authored], "seed"))             # --author-only installs nothing: it is not a seed
        self.assertTrue(seed.finished([authored], "author"))
        self.assertTrue(seed.finished([seeded], "author"))
        self.assertTrue(seed.finished([seeded], "climb"))
        self.assertFalse(seed.finished([{"pack": "a", "version": "1.0.0", "plan_exit": None}], "plan"))
        self.assertFalse(seed.finished([], "plan"))

    def test_summary_lines(self):
        recs = [{"pack": "a", "version": "1.0.0", "category": "finance", "plan_exit": 0, "tokens": 5000, "ai_columns": [["t", "name", "llm_pool", "e2", ""]]},
                {"pack": "b", "version": "1.0.0", "category": "finance", "plan_exit": 0, "tokens": 25000, "ai_columns": []},
                {"pack": "c", "version": "1.0.0", "plan_exit": None, "note": "no api-docs"},
                {"pack": "a", "version": "1.0.0", "category": "finance", "plan_exit": 0, "tokens": 6000, "ai_columns": []},   # newest plan wins
                {"pack": "b", "version": "1.0.0", "mode": "seed", "plan_exit": None, "exit": 2, "tokens_spent": 700}]         # a refused re-run hides nothing
        text = "\n".join(seed.summary_lines(recs))
        self.assertIn("packs recorded 3; planned ok 2", text)
        self.assertIn("no plan at all (no api-docs, or it crashed) 1", text)
        self.assertIn("total 31000", text)
        self.assertIn("over the 21600 per-pack gate: 1 (b)", text)
        self.assertIn("tokens spent in all attempts 700", text)

    def test_a_corrupt_ledger_line_is_skipped_everywhere(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / seed.LEDGER_FILE
            good = json.dumps({"at": "2026-12-04T08:00:00Z", "pack": "a", "version": "1.0.0", "tokens_spent": 90})
            path.write_text(good + "\n" + '{"at": "2026-12-04T09:00:00Z", "pack": "b", "ver' + "\n" + "[1, 2]\n" + "\n" + good + "\n", encoding="utf-8")
            records = seed.read_ledger(path)
            self.assertEqual(len(records), 2)
            self.assertEqual(seed.day_spent(records, "2026-12-04"), 180)

    def test_batch_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            good, bad = Path(tmp) / "good.json", Path(tmp) / "bad.json"
            good.write_text(json.dumps({"packs": ["a@1.0.0", "b-c@2.1.0"]}), encoding="utf-8")
            bad.write_text(json.dumps(["a"]), encoding="utf-8")
            self.assertEqual(seed.read_batch_file(good), ["a@1.0.0", "b-c@2.1.0"])
            with self.assertRaises(seed.SeedRefused):
                seed.read_batch_file(bad)

    def test_dedupe_keeps_the_first_of_each_spec(self):
        specs = [{"pack": "a", "version": "1.0.0", "category": "x"}, {"pack": "b", "version": "1.0.0"}, {"pack": "a", "version": "1.0.0"}]
        self.assertEqual([s["pack"] for s in seed.dedupe(specs)], ["a", "b"])


class TextRuleTests(unittest.TestCase):
    YAML = "seed: 7\ntables:\n  a__Task:\n    rows: 3\n    columns:\n      x: {strategy: local}\n  a__User:\n    rows: 2\n"

    def test_override_replaces_and_adds(self):
        out = seed.apply_overrides(self.YAML, {"columns": {"a__Task": {"x": "{strategy: ai}", "y": "{strategy: local}"}, "a__User": {"z": "1"}}})
        self.assertIn("      x: {strategy: ai}   # author override", out)
        self.assertNotIn("{strategy: local}\n    columns", out)
        self.assertIn("      y: {strategy: local}   # author override", out)
        self.assertIn("    columns:\n      z: 1   # author override", out)   # a table with no columns block gets one
        with self.assertRaises(seed.SeedRefused):
            seed.apply_overrides(self.YAML, {"columns": {"a__Absent": {"x": "1"}}})

    BLOCKY = ("seed: 7\ntables:\n  a__Rule:\n    per_parent:\n      a__Org:\n        min: 1\n        max: 4\n    columns:\n"
              "      percent:\n        values:\n        - 1\n        - 34\n        - 100\n      kind:\n      - a\n      - b\n"
              "      code:\n        strategy: local\n        faker: ean8\n  a__Org:\n    rows: 2\n")

    def test_a_column_or_per_parent_the_draft_wrote_in_block_style_is_replaced_whole(self):    # barbershop-sol: orphan lines made the yaml invalid
        spec = {"columns": {"a__Rule": {"percent": "{values: [40, 45]}", "kind": "{values: [x]}"}},
                "per_parent": {"a__Rule": {"a__Org": {"min": 1, "max": 1}}}}
        out = seed.apply_overrides(self.BLOCKY, spec)
        for orphan in ("- 34", "- 100", "- a", "- b", "min: 1\n        max: 4", "values:\n"):
            self.assertNotIn(orphan, out)
        self.assertIn("      percent: {values: [40, 45]}   # author override\n      kind: {values: [x]}   # author override\n      code:\n        strategy: local\n", out)
        self.assertIn("    per_parent: {a__Org: {min: 1, max: 1}}   # author override\n    columns:\n", out)
        self.assertIn("      code:\n        strategy: local\n        faker: ean8\n", out)       # the NEXT column keeps its own nested lines
        self.assertEqual(seed.apply_overrides(out, spec), out)
        try:
            import yaml
        except ImportError:                                                   # the shape checks above hold without a parser
            return
        doc = yaml.safe_load(out)["tables"]["a__Rule"]
        self.assertEqual(doc["columns"]["percent"], {"values": [40, 45]})
        self.assertEqual(doc["per_parent"], {"a__Org": {"min": 1, "max": 1}})

    PARENTED = ("seed: 7\ntables:\n  a__Request:\n    rows: 8\n  a__Decision:\n    per_parent: {a__Request: {min: 1, max: 3}}\n"
                "    columns:\n      x: {strategy: local}\n  a__Note:\n    rows: 5\n")

    def test_override_per_parent_replaces_the_rows_or_per_parent_line(self):
        spec = {"per_parent": {"a__Decision": {"a__Request": {"min": 1, "max": 1}}, "a__Note": {"a__Request": {"min": 0, "max": 2}}}}
        out = seed.apply_overrides(self.PARENTED, spec)
        self.assertIn("  a__Decision:\n    per_parent: {a__Request: {min: 1, max: 1}}   # author override\n    columns:", out)
        self.assertNotIn("max: 3", out)
        self.assertIn("  a__Note:\n    per_parent: {a__Request: {min: 0, max: 2}}   # author override\n", out)
        self.assertNotIn("rows: 5", out, "a table's `rows:` is replaced: Mockuper takes rows OR per_parent")
        self.assertIn("  a__Request:\n    rows: 8\n", out, "control: the parent keeps its rows")
        self.assertEqual(seed.apply_overrides(out, spec), out, "applying the same override twice changes nothing")

    def test_override_per_parent_refuses_what_it_cannot_place(self):
        good = {"a__Request": {"min": 1, "max": 1}}
        seed.apply_overrides(self.PARENTED, {"per_parent": {"a__Decision": good}})      # positive control
        for bad in ({"a__Absent": good}, {"a__Decision": {"a__Gone": {"min": 1, "max": 1}}}, {"a__Decision": {"a__Request": {"min": 2, "max": 1}}},
                    {"a__Decision": {"a__Request": {"min": 1}}}, {"a__Decision": {"a__Request": {"min": 1.5, "max": 2}}},
                    {"a__Decision": {"a__Request": {"min": True, "max": 2}}}, {"a__Decision": {"a__Request": {"min": 1, "max": 1}, "a__Note": {"min": 1, "max": 1}}},
                    {"a__Decision": "a__Request"}):
            with self.subTest(bad=bad):
                with self.assertRaises(seed.SeedRefused):
                    seed.apply_overrides(self.PARENTED, {"per_parent": bad})

    def test_override_per_parent_by_keys_the_counts_to_a_parent_column(self):
        by = {"column": "status", "map": {"ACTIVE": {"min": 2, "max": 6}, "NOT_STARTED": {"min": 0, "max": 0}}}
        spec = {"per_parent": {"a__Decision": {"a__Request": {"min": 1, "max": 1, "by": by}}}}
        out = seed.apply_overrides(self.PARENTED, spec)
        self.assertIn('  a__Decision:\n    per_parent: {a__Request: {min: 1, max: 1, by: {"column": "status", "map": {"ACTIVE": {"min": 2, "max": 6}, '
                      '"NOT_STARTED": {"min": 0, "max": 0}}}}}   # author override\n    columns:', out)
        self.assertEqual(seed.apply_overrides(out, spec), out, "applying the same override twice changes nothing")
        try:
            import yaml
        except ImportError:
            return
        doc = yaml.safe_load(out)["tables"]["a__Decision"]["per_parent"]["a__Request"]
        self.assertEqual(doc, {"min": 1, "max": 1, "by": by})
        for bad in ({"column": "status"}, {"column": "", "map": by["map"]}, {"column": "status", "map": {}},
                    {"column": "status", "map": {"ACTIVE": {"min": 3, "max": 2}}}, {"column": "status", "map": {"ACTIVE": {"min": 1}}},
                    {"column": "status", "map": {"ACTIVE": {"min": 1.5, "max": 2}}}, {"column": "status", "map": by["map"], "x": 1}, "status"):
            with self.subTest(bad=bad):
                with self.assertRaises(seed.SeedRefused):
                    seed.apply_overrides(self.PARENTED, {"per_parent": {"a__Decision": {"a__Request": {"min": 1, "max": 1, "by": bad}}}})

    def test_override_unique_drop_takes_a_plain_column_out_of_the_draft_lock(self):    # online-school: the subscriptions demo locked PaymentMethod.kind
        locked = "seed: 7\ntables:\n  a__Method:\n    rows: 3\n    unique:\n    - code\n    - kind\n    columns:\n      x: 1\n  a__Plain:\n    rows: 2\n"
        one_line = "seed: 7\ntables:\n  a__Method:\n    rows: 3\n    unique: [\"code\", \"kind\", [\"a\", \"b\"]]\n"
        for text in (locked, one_line):
            with self.subTest(text=text[:40]):
                out = seed.apply_overrides(text, {"unique_drop": {"a__Method": ["kind"]}})
                self.assertIn('    unique: ["code"', out)
                self.assertNotIn("kind", out)
        out = seed.apply_overrides(locked, {"unique_drop": {"a__Method": ["kind"]}})
        self.assertIn('    unique: ["code"]   # author override\n    columns:\n      x: 1\n', out)
        both = seed.apply_overrides(locked, {"unique_drop": {"a__Method": ["kind"]}, "unique": {"a__Method": ["name"]}})
        self.assertIn('unique: ["code", "name"]', both)
        only = seed.apply_overrides("seed: 7\ntables:\n  a__Method:\n    rows: 3\n    unique: [\"kind\"]\n    columns:\n      x: 1\n", {"unique_drop": {"a__Method": ["kind"]}})
        self.assertNotIn("unique", only)
        for bad in ({"a__Method": ["name"]}, {"a__Plain": ["code"]}, {"a__Absent": ["code"]}, {"a__Method": []}, {"a__Method": "kind"}, {"a__Method": ["a"]}):
            with self.subTest(bad=bad):
                with self.assertRaises(seed.SeedRefused):
                    seed.apply_overrides(one_line, {"unique_drop": bad})

    def test_override_scope_depth_goes_under_the_table_name(self):
        out = seed.apply_overrides(self.PARENTED, {"scope_depth": {"a__Decision": 2}})
        self.assertIn("  a__Decision:\n    scope_depth: 2   # author override\n    per_parent: {a__Request: {min: 1, max: 3}}\n", out)
        self.assertEqual(seed.apply_overrides(out, {"scope_depth": {"a__Decision": 2}}), out, "twice changes nothing")
        self.assertIn("    scope_depth: 1   # author override\n", seed.apply_overrides(out, {"scope_depth": {"a__Decision": 1}}))
        self.assertNotIn("scope_depth: 2", seed.apply_overrides(out, {"scope_depth": {"a__Decision": 1}}), "the line is replaced, not stacked")
        for bad in ({"a__Absent": 2}, {"a__Decision": 3}, {"a__Decision": True}, {"a__Decision": "2"}):
            with self.subTest(bad=bad):
                with self.assertRaises(seed.SeedRefused):
                    seed.apply_overrides(self.PARENTED, {"scope_depth": bad})

    ROOTED = ("seed: 7\ntables:\n  a__Method:\n    rows: 1\n    unique: [\"code\"]\n    columns:\n      code: {strategy: local, faker: ean8}\n"
              "  a__Plan:\n    rows: 8\n    columns:\n      x: {strategy: local}\n  a__Cycle:\n    per_parent: {a__Plan: {min: 1, max: 1}}\n")

    def test_override_rows_gives_a_root_table_more_than_the_drafters_one_row(self):    # subscriptions: one PaymentMethod, one Organization
        spec = {"rows": {"a__Method": 3, "a__Cycle": 5}}
        out = seed.apply_overrides(self.ROOTED, spec)
        self.assertIn("  a__Method:\n    rows: 3   # author override\n    unique:", out)
        self.assertNotIn("rows: 1", out)
        self.assertIn("  a__Cycle:\n    rows: 5   # author override\n", out)
        self.assertNotIn("per_parent", out, "a table's `per_parent:` is replaced: Mockuper takes rows OR per_parent")
        self.assertIn("  a__Plan:\n    rows: 8\n", out, "control: a table the override does not name keeps its rows")
        self.assertEqual(seed.apply_overrides(out, spec), out, "applying the same override twice changes nothing")

    def test_override_rows_refuses_what_it_cannot_place(self):
        seed.apply_overrides(self.ROOTED, {"rows": {"a__Method": 2}})                  # positive control
        for bad in ({"a__Absent": 2}, {"a__Method": 0}, {"a__Method": -1}, {"a__Method": 2.5}, {"a__Method": True}, {"a__Method": "3"}):
            with self.subTest(bad=bad):
                with self.assertRaises(seed.SeedRefused):
                    seed.apply_overrides(self.ROOTED, {"rows": bad})
        with self.assertRaises(seed.SeedRefused):                                       # one table cannot have both
            seed.apply_overrides(self.ROOTED, {"rows": {"a__Cycle": 4}, "per_parent": {"a__Cycle": {"a__Plan": {"min": 1, "max": 2}}}})

    def test_override_unique_adds_groups_and_keeps_the_drafts(self):                    # subscriptions: no two plans with one name
        spec = {"unique": {"a__Method": ["name", ["kind", "code"]], "a__Plan": ["name"]}}
        out = seed.apply_overrides(self.ROOTED, spec)
        self.assertIn('    unique: ["code", "name", ["kind", "code"]]   # author override\n    columns:', out, "the draft's own unique stays, the new ones are added")
        self.assertIn('  a__Plan:\n    rows: 8\n    unique: ["name"]   # author override\n    columns:', out, "a table with none gets a line under its size")
        self.assertEqual(seed.apply_overrides(out, spec), out, "applying the same override twice changes nothing")
        self.assertEqual(seed.apply_overrides(self.ROOTED, {"unique": {"a__Method": ["code"]}}), self.ROOTED,
                         "asking for what the draft already has leaves the text untouched")

    def test_override_unique_goes_after_a_block_style_per_parent(self):
        out = seed.apply_overrides(self.BLOCKY, {"unique": {"a__Rule": ["code"]}})
        self.assertIn("        min: 1\n        max: 4\n    unique: [\"code\"]   # author override\n    columns:\n", out)
        self.assertNotIn("per_parent:\n    unique", out, "the nested lines of per_parent stay together")

    def test_override_unique_refuses_what_it_cannot_place(self):
        seed.apply_overrides(self.ROOTED, {"unique": {"a__Plan": ["name"]}})            # positive control
        for bad in ({"a__Absent": ["name"]}, {"a__Plan": []}, {"a__Plan": "name"}, {"a__Plan": [""]}, {"a__Plan": [[]]}, {"a__Plan": [1]},
                    {"a__Plan": [["a", ""]]}, {"a__Plan": {"name": 1}}):
            with self.subTest(bad=bad):
                with self.assertRaises(seed.SeedRefused):
                    seed.apply_overrides(self.ROOTED, {"unique": bad})
        nested = "seed: 7\ntables:\n  a__Plan:\n    rows: 8\n    unique:\n    - - kind\n      - code\n"
        with self.assertRaises(seed.SeedRefused):                                       # a draft this code cannot read is never rewritten blind
            seed.apply_overrides(nested, {"unique": {"a__Plan": ["name"]}})

    def test_override_unique_adds_to_a_block_list_of_plain_names(self):
        # a re-dumped draft writes `unique:` as a block list (construction Supplier: organizationId + code); the group is added, the names stay
        block = "seed: 7\ntables:\n  a__Plan:\n    rows: 8\n    unique:\n    - orgId\n    - code\n    columns:\n      code: {strategy: local, faker: ean8}\n"
        out = seed.apply_overrides(block, {"unique": {"a__Plan": ["days"]}})
        self.assertIn('    unique: ["orgId", "code", "days"]   # author override\n    columns:', out)
        self.assertNotIn("    - orgId", out, "the block lines are replaced, not left behind")
        self.assertEqual(seed.apply_overrides(block, {"unique": {"a__Plan": ["code"]}}), block, "asking for one already there changes nothing")

    def test_override_adds_a_sentence_to_the_demand_once(self):
        # delivery 1.0.3: the AI plan read "a proof exists only for delivered orders" while the pack's write rule refuses a proof on a delivered order
        yaml_text = 'schema_version: 2\ndemand: "Demo data for delivery: orders and proofs."\nseed: 7\ntables:\n  a__Task:\n    rows: 3\n'
        spec = {"demand": 'A proof is captured while the order is still "pending".'}
        once = seed.apply_overrides(yaml_text, spec)
        self.assertIn('demand: "Demo data for delivery: orders and proofs. A proof is captured while the order is still \\"pending\\"."\n', once)
        self.assertEqual(seed.apply_overrides(once, spec), once, "applying the same override twice adds the sentence once")
        self.assertEqual(seed.apply_overrides(yaml_text, {"columns": {}}), yaml_text, "control: no `demand` key, the text is untouched")
        with self.assertRaises(seed.SeedRefused):
            seed.apply_overrides("seed: 7\n", spec)      # a draft with no demand line

    def test_email_scrub(self):
        text, n = seed.scrub_emails('{"a": "ana@gmail.com", "b": "ok@example.com", "c": "x.y@corp.io"}', ALLOWED)
        self.assertEqual(n, 2)
        self.assertIn("ana@example.com", text)
        self.assertIn("x.y@example.com", text)
        json.loads(text)

    def test_mockuper_home(self):
        self.assertEqual(seed.mockuper_home(["x"], {"NPDEV_MOCKUPER_HOME": "."}), Path(".").resolve())
        home = seed.mockuper_home([str(Path("proj") / ".venv" / "Scripts" / "mockuper.exe")], {})
        self.assertEqual(home, Path("proj"))
        with self.assertRaises(seed.SeedRefused):
            seed.mockuper_home(["mockuper"], {})


class CreatorOverrideTests(unittest.TestCase):
    """`as` / `as_parent` overrides in the two layouts the drafter writes: a one-line entry and a BLOCK (a table with a lifecycle has `body:`)."""
    OUT = (
        "seed: 7\n"
        "tables:\n"
        "  a__Task:\n"
        "    rows: 3\n"
        "    columns:\n"
        "      x: {strategy: local}\n"
        "\n"
        "output:\n"
        "  api:\n"
        "    base_url_env: TARGET_API_URL\n"
        "    tables:\n"
        "      a__Plain: {path: /api/concepts/a_plain, as: {admin: 8}, omit: [\"ownerId\"]}\n"
        "      a__Child: {path: /api/concepts/a_child, as_parent: a__Plain, omit: [\"ownerId\"]}\n"
        "      a__Task:\n"
        "        path: /api/concepts/a_task\n"
        "        as: {clerk: 5, clerk2: 5}\n"
        "        # `body` sends only the business fields (REG-371).\n"
        "        body:\n"
        "          name: \"{name}\"\n"
        "          status: \"{status}\"\n"
        "      a__Line:\n"
        "        path: /api/concepts/a_line\n"
        "        as_parent: a__Task\n"
        "        body:\n"
        "          note: \"{note}\"\n"
        "\n"
        "export: {}\n"
    )

    def test_a_one_line_entry_takes_a_new_as(self):
        out = seed.apply_overrides(self.OUT, {"as": {"a__Plain": {"manager": 4}}})
        self.assertIn('      a__Plain: {path: /api/concepts/a_plain, as: {manager: 4}, omit: ["ownerId"]}   # author override\n', out)
        self.assertNotIn("as: {admin: 8}", out)

    def test_a_block_entry_takes_a_new_as_and_keeps_its_body(self):      # the accounting-office / clinic case: this used to need a hand edit
        out = seed.apply_overrides(self.OUT, {"as": {"a__Task": {"manager": 5}}})
        self.assertIn("        as: {manager: 5}   # author override\n", out)
        self.assertNotIn("clerk2: 5", out)
        self.assertIn('        body:\n          name: "{name}"\n          status: "{status}"\n', out)

    NESTED = (
        "output:\n"
        "  api:\n"
        "    tables:\n"
        "      a__Booking:\n"
        "        path: /api/concepts/a_booking\n"
        "        omit:\n"
        "        - ownerId\n"
        "        as:\n"
        "          admin: 10\n"
        "          clerk: 2\n"
        "      a__Visit:\n"
        "        path: /api/concepts/a_visit\n"
        "        as:\n"
        "          admin: 10\n"
        "        omit:\n"
        "        - ownerId\n"
        "      a__Plain:\n"
        "        path: /api/concepts/a_plain\n"
        "        as: {admin: 3}\n"
        "\n"
        "export: {}\n"
    )

    def test_an_as_written_as_nested_lines_next_to_an_omit_list_is_replaced_whole(self):    # barbershop-sol: the draft refused with "nothing to override"
        out = seed.apply_overrides(self.NESTED, {"as_parent": {"a__Booking": "a__Plain", "a__Visit": "a__Booking"}})
        self.assertIn("      a__Booking:\n        path: /api/concepts/a_booking\n        omit:\n        - ownerId\n        as_parent: a__Plain   # author override\n"
                      "      a__Visit:\n", out)
        self.assertIn("      a__Visit:\n        path: /api/concepts/a_visit\n        as_parent: a__Booking   # author override\n        omit:\n        - ownerId\n", out)
        self.assertNotIn("admin: 10", out)                                  # no orphan lines of the old map
        self.assertNotIn("clerk: 2", out)
        again = seed.apply_overrides(out, {"as_parent": {"a__Booking": "a__Plain", "a__Visit": "a__Booking"}})
        self.assertEqual(again, out)                                        # twice is the same as once
        out2 = seed.apply_overrides(self.NESTED, {"as": {"a__Booking": {"manager": 4}}})
        self.assertIn("        as: {manager: 4}   # author override\n      a__Visit:", out2)

    def test_as_parent_replaces_an_as_in_both_layouts(self):
        out = seed.apply_overrides(self.OUT, {"as_parent": {"a__Task": "a__Plain", "a__Plain": "a__Task"}})
        self.assertIn("        as_parent: a__Plain   # author override\n", out)
        self.assertIn('{path: /api/concepts/a_plain, as_parent: a__Task, omit: ["ownerId"]}   # author override', out)
        self.assertNotIn("as: {clerk", out)
        self.assertNotIn("as: {admin", out)

    def test_as_replaces_an_as_parent_the_draft_wrote(self):
        out = seed.apply_overrides(self.OUT, {"as": {"a__Line": {"admin": 6}, "a__Child": {"admin": 2}}})
        self.assertIn("        as: {admin: 6}   # author override\n", out)
        self.assertNotIn("        as_parent: a__Task", out)
        self.assertIn('{path: /api/concepts/a_child, as: {admin: 2}, omit: ["ownerId"]}   # author override', out)

    def test_the_generation_section_is_never_touched(self):            # a__Task is a table of BOTH sections
        out = seed.apply_overrides(self.OUT, {"as": {"a__Task": {"manager": 5}}})
        self.assertIn("  a__Task:\n    rows: 3\n    columns:\n      x: {strategy: local}\n", out)
        self.assertTrue(out.endswith("\nexport: {}\n"))

    def test_columns_and_creators_apply_together_and_twice_is_the_same_as_once(self):
        spec = {"columns": {"a__Task": {"y": "{strategy: local}"}}, "as": {"a__Task": {"manager": 5}}, "as_parent": {"a__Child": "a__Task"}}
        once = seed.apply_overrides(self.OUT, spec)
        self.assertIn("      y: {strategy: local}   # author override", once)
        self.assertIn("        as: {manager: 5}   # author override", once)
        self.assertIn("as_parent: a__Task, omit", once)
        again = seed.apply_overrides(once, {"as": {"a__Task": {"manager": 5}}, "as_parent": {"a__Child": "a__Task"}})
        self.assertEqual(again, once)                              # the marker is not stacked on a redraft that already carries it

    def test_what_cannot_be_placed_is_refused(self):
        for bad in ({"as": {"a__Absent": {"x": 1}}},                              # no such table
                    {"as_parent": {"a__Task": "a__Absent"}},                      # no such parent
                    {"as": {"a__Task": {}}},                                      # nobody creates
                    {"as": {"a__Task": {"x": 1}}, "as_parent": {"a__Task": "a__Plain"}},   # both for one table
                    {"surprise": {}}):                                            # a key the tool does not know would be dropped silently
            with self.subTest(bad=bad):
                with self.assertRaises(seed.SeedRefused):
                    seed.apply_overrides(self.OUT, bad)
        with self.assertRaises(seed.SeedRefused):
            seed.apply_overrides("seed: 7\n", {"as": {"a__Task": {"x": 1}}})        # a draft with no output block
        seed.apply_overrides(self.OUT, {"why": "a comment key is allowed", "columns": {}})      # positive control: the 'why' key is not an error

    def test_crlf_in_crlf_out(self):                                       # the installed demo yaml files of the workshop are CRLF
        crlf = self.OUT.replace("\n", "\r\n")
        out = seed.apply_overrides(crlf, {"as_parent": {"a__Task": "a__Plain"}, "columns": {"a__Task": {"y": "1"}}})
        self.assertNotIn("\n", out.replace("\r\n", ""))                    # every line break is still CRLF
        self.assertIn("        as_parent: a__Plain   # author override\r\n", out)
        self.assertIn("      y: 1   # author override\r\n", out)


class FakeWorld:
    """A workshop folder plus a runner that plays the ladder, Mockuper's plan / run / cache export."""

    def __init__(self, tmp: Path, plan: str = PLAN_TEXT, run: str = RUN_TEXT, plan_code: int = 0, run_code: int = 0, ladder_status: str = "POPULATED"):
        self.root, self.home = tmp / "workshop", tmp / "mockuper"
        self.home.mkdir()
        self.plan, self.run_text, self.plan_code, self.run_code, self.ladder_status = plan, run, plan_code, run_code, ladder_status
        self.ladder_code, self.ladder_makes_docs, self.ladders = 0, True, 0
        self.on_run = None           # a callback(args) -> (code, out, err) that replaces the AI run
        self.plan_cache_seen: list[str] = []
        self.calls: list[list[str]] = []
        self.spent_users: set[str] = set()   # Mockuper users (MOCKUPER_USER; "default" without it) with no model left today
        self.spend_after_run = False         # every AI run spends its user's whole day (each model's own limit)
        self.pack_dir = self.add_pack("surveys", "ops")

    def add_pack(self, name: str, area: str, version: str = "1.0.0") -> Path:
        folder = self.root / "packs" / area / name / version
        folder.mkdir(parents=True)
        (folder / "pack.json").write_text(json.dumps({"pack": name, "version": version, "concepts": [{"name": "Thing"}]}), encoding="utf-8")
        docs = self.root / "runs" / f"{name}@{version}" / "20261204-0900" / "populate"
        docs.mkdir(parents=True)
        (docs / "api-docs.json").write_text("{}", encoding="utf-8")
        return folder

    def runner(self, args, env, limit, cwd=None, stop=None):
        self.calls.append(list(args))
        if "workshop" in args and "test" in args:
            self.ladders += 1
            spec = args[args.index("test") + 1]
            if self.ladder_makes_docs:      # the real ladder saves a new api-docs.json in a new run folder
                docs = self.root / "runs" / spec / f"20261205-{self.ladders:04d}" / "populate"
                docs.mkdir(parents=True)
                (docs / "api-docs.json").write_text("{}", encoding="utf-8")
            return self.ladder_code, f"{spec}: {self.ladder_status}\n  PASS    populate   9.0s  16 row(s) in 2 table(s)\n", ""
        verb = args[1]
        user = env.get("MOCKUPER_USER") or "default"
        if verb == "users" and args[2] == "quota":
            usable = 0 if user in self.spent_users else 3
            return 0, json.dumps({"user": user, "day": "2026-12-04", "totals": {"usable_models": usable, "left_requests": None,
                                                                                 "left_tokens": None}, "models": []}), ""
        if verb == "run" and self.spend_after_run:
            self.spent_users.add(user)
        if verb == "plan":
            cache_dir = Path(args[args.index("--cache-dir") + 1])
            self.plan_cache_seen = sorted(p.name for p in cache_dir.glob("*.json")) if cache_dir.is_dir() else []
            return self.plan_code, self.plan, ("erro: coluna UNIQUE" if self.plan_code else "")
        if verb == "run":
            code, out, err = self.on_run(args) if self.on_run else (self.run_code, self.run_text, "")
            why = stop() if stop is not None else None   # play default_runner's spend watch: the run goes, then the watch looks once
            return (seed.STOPPED, out, f"{err}\nstopped: {why}") if why else (code, out, err)
        if verb == "cache":
            # `cache export` copies what the run used out of the cache folder; the run itself puts a new answer there
            export = Path(args[4])
            export.mkdir(parents=True)
            cache_dir = Path(args[args.index("--cache-dir") + 1])
            held = cache_dir / "abc.json"
            if not held.exists():
                cache_dir.mkdir(parents=True, exist_ok=True)
                held.write_text(json.dumps({"provider": "groq", "model": "openai/gpt-oss-120b", "response": "mail ana@gmail.com"}), encoding="utf-8")
            shutil.copy2(held, export / "abc.json")
            return 0, "", ""
        raise AssertionError(f"unexpected call {args}")

    def ctx(self) -> seed.Ctx:
        return seed.Ctx(root=self.root, command=["mockuper"], home=self.home, env={}, run=self.runner, lock=lambda root: contextlib.nullcontext(),
                        now=lambda: NOW, say=lambda text: None, allowed_email=ALLOWED)

    def verbs(self) -> list[str]:
        return [c[1] for c in self.calls if c[0] == "mockuper" and c[1] != "users"]

    def ladder_calls(self) -> int:
        return sum(1 for c in self.calls if "workshop" in c and "test" in c)

    def ledger(self) -> list[dict]:
        return seed.read_ledger(self.root / seed.LEDGER_FILE)


DRAFTS: list[str] = []


def fake_draft(ctx, pack_dir, docs_run, work):
    DRAFTS.append(pack_dir.parent.name)
    (work / "mockuper.yaml").write_text("seed: 7\ntables:\n  surveys__Survey:\n    rows: 8\n", encoding="utf-8")
    (work / "identities.json").write_text('{"identities": []}', encoding="utf-8")


def spec(name: str = "surveys") -> dict:
    return {"pack": name, "version": "1.0.0"}


class SeedCase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.world = FakeWorld(Path(self.tmp.name))
        DRAFTS.clear()
        self.original = seed.make_draft
        seed.make_draft = fake_draft
        self.addCleanup(setattr, seed, "make_draft", self.original)


class FlowTests(SeedCase):
    def test_plan_only_spends_nothing_and_skips_the_ladder_when_docs_are_saved(self):
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(mode="plan"))
        self.assertEqual((rec["exit"], rec["plan_exit"], rec["tokens"], rec["ladder"]), (0, 0, 4050, "reused-docs"))
        self.assertEqual(self.world.verbs(), ["plan"])                       # no `run`: the AI was not asked for anything
        self.assertEqual(rec["tokens_spent"], 0)
        self.assertFalse((self.world.pack_dir / "demo").exists())
        self.assertEqual([r["pack"] for r in self.world.ledger()], ["surveys"])
        self.assertEqual(rec["category"], "ops")

    def test_over_budget_stops_at_the_gate_before_any_ai_call(self):
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(budget_tokens=3000))
        self.assertEqual(rec["exit"], 6)
        self.assertIn("over the 3000", rec["note"])
        self.assertNotIn("run", self.world.verbs())

    def test_a_user_with_no_model_left_stops_at_the_gate_whatever_the_ledger_says(self):
        self.world.spent_users.add("default")
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        self.assertEqual(rec["exit"], 6)
        self.assertIn("default has no model left today", rec["note"])
        self.assertNotIn("run", self.world.verbs())

    def test_no_day_cap_per_account_the_ledger_total_does_not_stop_a_pack(self):
        (self.world.root / seed.LEDGER_FILE).write_text(
            json.dumps({"at": "2026-12-04T08:00:00Z", "pack": "z", "version": "1.0.0", "tokens_spent": 10_000_000}) + "\n", encoding="utf-8")
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        self.assertEqual(rec["exit"], 0)                                            # only the user's models decide

    def test_plan_refusal_is_a_verdict(self):
        two = Path(self.tmp.name) / "two"
        two.mkdir()
        world = FakeWorld(two, plan_code=3)
        rec = seed.seed_pack(world.ctx(), "surveys@1.0.0", seed.Options())
        self.assertEqual((rec["exit"], rec["plan_exit"]), (3, 3))
        self.assertIn("coluna UNIQUE", rec["note"])
        self.assertNotIn("run", world.verbs())

    def test_seed_installs_demo_scrubs_emails_and_climbs(self):
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        self.assertEqual((rec["exit"], rec["status"], rec["tokens_spent"], rec["mode"]), (0, "POPULATED", 3594, "seed"))
        self.assertEqual(rec["rows"], {"surveys__Survey": 8, "surveys__SurveyResponse": 16})
        demo = self.world.pack_dir / "demo"
        self.assertTrue((demo / "mockuper.yaml").is_file() and (demo / "identities.json").is_file())
        self.assertEqual(sorted(p.name for p in (demo / "cache").iterdir()), ["abc.json", "providers.yaml"])
        cached = (demo / "cache" / "abc.json").read_text(encoding="utf-8")
        self.assertIn("ana@example.com", cached)
        self.assertNotIn("gmail", cached)
        # the scrub moved an e-mail that a later prompt would quote: the scrubbed answer goes back into the work cache and the run is
        # repeated until a run needs no scrub, so the exported cache is what a replay looks up
        self.assertEqual(self.world.verbs(), ["plan", "run", "cache", "run", "cache"])
        self.assertEqual(rec["tokens_spent"], 3594)                # the repeat finds its answers in the cache: nothing is added
        self.assertTrue(all("--apply" not in c for c in self.world.calls))

    def test_an_email_scrub_that_never_settles_is_a_verdict_not_a_false_green(self):
        def always_invents(args):                    # every run asks the AI anew and it invents another outside address
            target = Path(args[args.index("--cache-dir") + 1])
            target.mkdir(parents=True, exist_ok=True)
            (target / "abc.json").write_text(json.dumps({"provider": "groq", "model": "m", "response": "bo@gmail.com"}), encoding="utf-8")
            return 0, RUN_TEXT, ""
        self.world.on_run = always_invents
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        self.assertEqual(rec["exit"], 4)
        self.assertIn("did not settle", rec["note"])
        self.assertEqual(self.world.verbs().count("run"), 1 + seed.MAX_SCRUB_ROUNDS)
        self.assertFalse((self.world.pack_dir / "demo").exists())   # nothing is installed from a cache that would not replay

    def test_a_second_seed_is_refused_and_a_refresh_replaces_only_the_cache(self):
        seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        demo = self.world.pack_dir / "demo"
        (demo / "mockuper.yaml").write_text("seed: 99\n# hand tuned\n", encoding="utf-8")
        (demo / "cache" / "stale.json").write_text("{}", encoding="utf-8")
        refused = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        self.assertEqual(refused["exit"], 2)
        self.world.calls.clear()
        DRAFTS.clear()
        done = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(mode="refresh"))
        self.assertEqual(done["exit"], 0)
        self.assertEqual(DRAFTS, [])                           # the refresh drafts nothing: it works from the demo's own yaml
        self.assertEqual((demo / "mockuper.yaml").read_text(encoding="utf-8"), "seed: 99\n# hand tuned\n")
        self.assertFalse((demo / "cache" / "stale.json").exists())
        self.assertTrue((demo / "cache" / "abc.json").is_file())

    def test_a_refresh_starts_from_the_demos_own_answers(self):
        seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(mode="refresh"))
        self.assertEqual(self.world.plan_cache_seen, ["abc.json"])   # seeded into the fresh work cache, so a matching key costs nothing

    def test_a_redraft_drafts_again_starts_from_the_old_answers_and_keeps_the_old_demo_in_a_backup(self):
        seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        demo = self.world.pack_dir / "demo"
        (demo / "mockuper.yaml").write_text("seed: 99\n# old draft\n", encoding="utf-8")
        DRAFTS.clear()
        refused = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        self.assertEqual(refused["exit"], 2)
        self.assertIn("--redraft", refused["note"])                         # the refusal names the way out
        shutil.rmtree(self.world.root / seed.WORK_DIR / "surveys" / "cache-work")   # only the old demo's own cache can seed the new run now
        done = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(redraft=True))
        self.assertEqual(done["exit"], 0)
        self.assertTrue(DRAFTS)                                             # a redraft drafts again: the current drafter's output
        self.assertNotIn("old draft", (demo / "mockuper.yaml").read_text(encoding="utf-8"))
        self.assertEqual(self.world.plan_cache_seen, ["abc.json"])          # the old demo's answers seeded the work cache: a matching key is free
        backup = Path(done["demo_backup"])
        self.assertEqual(backup.parent, self.world.root / seed.WORK_DIR / "_demo-backups")
        self.assertIn("old draft", (backup / "mockuper.yaml").read_text(encoding="utf-8"))   # nothing of the old demo is lost
        self.assertTrue((backup / "cache" / "abc.json").is_file())
        self.assertTrue((demo / "cache" / "abc.json").is_file())

    def test_a_redraft_of_a_pack_without_demo_is_a_plain_seed_and_makes_no_backup(self):
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(redraft=True))
        self.assertEqual(rec["exit"], 0)
        self.assertNotIn("demo_backup", rec)
        self.assertFalse((self.world.root / seed.WORK_DIR / "_demo-backups").exists())

    def test_a_redraft_that_fails_before_the_install_leaves_the_old_demo_in_place(self):
        seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        demo = self.world.pack_dir / "demo"
        (demo / "mockuper.yaml").write_text("# old draft\n", encoding="utf-8")
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(redraft=True, budget_tokens=10))   # the cost gate refuses
        self.assertNotEqual(rec["exit"], 0)
        self.assertEqual((demo / "mockuper.yaml").read_text(encoding="utf-8"), "# old draft\n")
        self.assertFalse((self.world.root / seed.WORK_DIR / "_demo-backups").exists())

    def test_author_only_installs_nothing_and_is_its_own_kind(self):
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(author_only=True))
        self.assertEqual((rec["exit"], rec["mode"]), (0, "author"))
        self.assertFalse((self.world.pack_dir / "demo").exists())
        self.assertTrue((self.world.root / seed.WORK_DIR / "surveys" / "cache-export" / "abc.json").is_file())

    def test_unknown_pack_and_missing_docs_are_verdicts(self):
        self.assertEqual(seed.seed_pack(self.world.ctx(), "nope@1.0.0", seed.Options())["exit"], 2)
        for p in (self.world.root / "runs").rglob("api-docs.json"):
            p.unlink()
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(ladder=False))
        self.assertEqual((rec["exit"], rec["ladder"]), (2, "skipped"))

    def test_the_runner_never_applies(self):
        with self.assertRaises(seed.SeedRefused):
            self.world.ctx().mockuper(["run", "--apply"], 10)
        with self.assertRaises(seed.SeedRefused):
            self.world.ctx().mockuper(["rollback"], 10)

    def test_the_draft_is_made_again_every_time_unless_kept(self):
        seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(mode="plan"))
        seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(mode="plan"))
        self.assertEqual(len(DRAFTS), 2)
        seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(mode="plan", keep_draft=True))
        self.assertEqual(len(DRAFTS), 2)


class SpentTokenTests(SeedCase):
    """A run that timed out or failed prints no `IA:` line, but its answers are in the cache: they still count against the day."""

    def writing_run(self, code: int, out: str = "", err: str = ""):
        def on_run(args):
            cache_dir = Path(args[args.index("--cache-dir") + 1])
            cache_dir.mkdir(parents=True, exist_ok=True)
            for name, p, c in (("one.json", 1000, 500), ("two.json", 300, 200)):
                (cache_dir / name).write_text(json.dumps({"usage": {"prompt_tokens": p, "completion_tokens": c}}), encoding="utf-8")
            return code, out, err
        return on_run

    def test_a_failed_run_still_counts_what_it_spent(self):
        self.world.on_run = self.writing_run(4, "", "erro: coluna UNIQUE: a IA gerou só 1 valores")
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        self.assertEqual((rec["exit"], rec["tokens_spent"]), (4, 2000))
        self.assertEqual(seed.day_spent(self.world.ledger(), "2026-12-04"), 2000)
        self.assertFalse((self.world.pack_dir / "demo").exists())

    def test_a_run_that_timed_out_for_good_still_counts_and_resumes_three_times(self):
        self.world.on_run = self.writing_run(124, "partial output", "timed out")
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        self.assertEqual((rec["exit"], rec["tokens_spent"]), (7, 2000))
        self.assertEqual(self.world.verbs().count("run"), seed.AUTHOR_ATTEMPTS)

    def test_the_answers_that_were_already_cached_are_not_spent_again(self):
        cache_work = self.world.root / seed.WORK_DIR / "surveys" / "cache-work"
        cache_work.mkdir(parents=True)
        (cache_work / "one.json").write_text(json.dumps({"usage": {"prompt_tokens": 1000, "completion_tokens": 500}}), encoding="utf-8")
        self.world.on_run = self.writing_run(4, "", "erro")
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        self.assertEqual(rec["tokens_spent"], 500)       # only two.json is new


class SpendWatchTests(SeedCase):
    """The plan's estimate is only an estimate (accounting-firm 2026-12-13: ~20150 planned, 43373 spent): the REAL spend stops the run.
    The fake plan estimates 4050 tokens; the fake run writes 10000 tokens of answers."""

    def big_run(self, code: int, out: str = "", err: str = ""):
        def on_run(args):
            cache_dir = Path(args[args.index("--cache-dir") + 1])
            cache_dir.mkdir(parents=True, exist_ok=True)
            (cache_dir / "big.json").write_text(json.dumps({"usage": {"prompt_tokens": 8000, "completion_tokens": 2000}}), encoding="utf-8")
            return code, out, err
        return on_run

    def test_a_run_that_spends_past_the_budget_is_stopped_and_nothing_is_installed(self):
        self.world.on_run = self.big_run(0, RUN_TEXT)
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(budget_tokens=6000))
        self.assertEqual((rec["exit"], rec["tokens_spent"]), (6, 10000))
        self.assertIn("spend watch", rec["note"])
        self.assertEqual(self.world.verbs().count("run"), 1)
        self.assertNotIn("cache", self.world.verbs())                 # no export, no install
        self.assertFalse((self.world.pack_dir / "demo").exists())

    def test_a_timed_out_attempt_over_the_budget_is_not_retried(self):
        self.world.on_run = self.big_run(124, "partial", "timed out")
        orig = self.world.runner

        def runner(args, env, limit, cwd=None, stop=None):
            return orig(args, env, limit, cwd)                         # the watch never fires inside the run: it times out
        ctx = self.world.ctx()
        ctx.run = runner
        rec = seed.seed_pack(ctx, "surveys@1.0.0", seed.Options(budget_tokens=6000))
        self.assertEqual((rec["exit"], rec["tokens_spent"]), (6, 10000))
        self.assertIn("spend watch", rec["note"])
        self.assertEqual(self.world.verbs().count("run"), 1)          # the spent budget forbids attempt 2

    def test_a_run_under_the_budget_is_not_touched(self):
        self.world.on_run = self.big_run(0, RUN_TEXT)
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(budget_tokens=12000))
        self.assertNotIn("spend watch", rec["note"])
        self.assertNotEqual(rec["exit"], 6)

    def test_a_run_a_little_over_the_budget_is_not_killed(self):     # the watch brakes at 1.5x: 10000 spent on a 8000 budget goes on
        self.world.on_run = self.big_run(0, RUN_TEXT)
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(budget_tokens=8000))
        self.assertNotIn("spend watch", rec["note"])
        self.assertNotEqual(rec["exit"], 6)

    def test_the_real_runner_kills_a_process_the_watch_stops(self):
        looks = []

        def stop():
            looks.append(1)
            return "over" if len(looks) >= 1 else None
        started = time.time()
        code, _, err = seed.default_runner([sys.executable, "-c", "import time; time.sleep(60)"], dict(os.environ), 120, stop=stop)
        self.assertEqual(code, seed.STOPPED)
        self.assertIn("stopped: over", err)
        self.assertLess(time.time() - started, 30)

    def test_the_real_runner_without_a_reason_lets_the_process_finish(self):
        code, out, _ = seed.default_runner([sys.executable, "-c", "print('done')"], dict(os.environ), 60, stop=lambda: None)
        self.assertEqual((code, out.strip()), (0, "done"))


class RobustnessTests(SeedCase):
    def test_a_malformed_pack_is_a_ledgered_crash_and_the_batch_goes_on(self):
        self.world.add_pack("polls", "ops")
        (self.world.pack_dir / "pack.json").write_text("{not json", encoding="utf-8")
        code = seed.run_batch(self.world.ctx(), [spec("surveys"), spec("polls")], seed.Options(mode="plan"), False)
        self.assertEqual(code, 1)
        by_pack = {r["pack"]: r for r in self.world.ledger()}
        self.assertEqual(by_pack["surveys"]["exit"], 8)
        self.assertIn("crashed: JSONDecodeError", by_pack["surveys"]["note"])
        self.assertEqual(by_pack["polls"]["exit"], 0)

    def test_a_refresh_whose_demo_is_incomplete_is_a_verdict(self):
        demo = self.world.pack_dir / "demo"
        demo.mkdir()
        (demo / "mockuper.yaml").write_text("seed: 1\n", encoding="utf-8")     # no identities.json, no cache/
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(mode="refresh"))
        self.assertEqual(rec["exit"], 8)
        self.assertEqual(self.world.ledger()[-1]["exit"], 8)

    def test_a_forced_retake_that_makes_no_new_docs_stops_before_the_plan(self):
        seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        self.world.calls.clear()
        self.world.ladder_makes_docs = False
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(mode="refresh"))
        self.assertEqual(rec["exit"], 2)
        self.assertIn("no new api-docs", rec["note"])
        self.assertEqual(self.world.verbs(), [])
        self.world.ladder_code = 75
        self.assertEqual(seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(fresh=True))["exit"], 2)   # a demo/ exists: refused first
        self.assertEqual(seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(mode="refresh"))["exit"], 75)

    def test_unreadable_pack_json_does_not_hide_the_other_packs(self):
        self.world.add_pack("polls", "ops")
        (self.world.pack_dir / "pack.json").write_text("{not json", encoding="utf-8")
        unreadable: list[str] = []
        found = seed.unseeded_packs(self.world.root, unreadable)
        self.assertEqual([p["pack"] for p in found], ["polls"])
        self.assertEqual(unreadable, ["surveys@1.0.0"])


class ClimbOnlyTests(SeedCase):
    def test_climb_only_runs_just_the_ladder_on_an_installed_demo(self):
        seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        self.world.calls.clear()
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(mode="climb"))
        self.assertEqual((rec["exit"], rec["mode"], rec["status"]), (0, "climb", "POPULATED"))
        self.assertEqual((self.world.verbs(), self.world.ladder_calls()), ([], 1))

    def test_the_climb_hands_the_ladder_whether_the_target_is_a_meta_pack(self):
        seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        seen: list[bool] = []
        real = seed.Ctx.ladder

        def spy(ctx, spec, flags, meta=False):
            seen.append(meta)
            return real(ctx, spec, flags, meta)

        pack_json = next(self.world.root.rglob("surveys/1.0.0/pack.json"))
        original = pack_json.read_text(encoding="utf-8")
        with mock.patch.object(seed.Ctx, "ladder", spy):
            seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(mode="climb"))
            doc = json.loads(original)
            doc.pop("concepts", None)
            doc["packs"] = ["a@1.0.0", "b@1.0.0"]
            pack_json.write_text(json.dumps(doc), encoding="utf-8")
            seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(mode="climb"))
        self.assertEqual(seen, [False, True])

    def test_a_climb_that_finds_the_lock_busy_says_so(self):
        seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options())
        self.world.ladder_code = 75
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(mode="climb"))
        self.assertEqual((rec["exit"], rec["status"]), (5, "LOCK-BUSY"))
        self.assertIn("--climb-only", rec["note"])

    def test_climb_only_needs_a_demo(self):
        rec = seed.seed_pack(self.world.ctx(), "surveys@1.0.0", seed.Options(mode="climb"))
        self.assertEqual(rec["exit"], 2)
        self.assertIn("no demo/ to climb", rec["note"])


class BatchTests(SeedCase):
    def test_batch_skips_what_the_ledger_shows_done_and_stops_when_the_users_models_are_spent(self):
        ctx = self.world.ctx()
        self.assertEqual(seed.run_batch(ctx, [spec()], seed.Options(mode="plan"), False), 0)
        self.assertEqual(len(self.world.ledger()), 1)
        self.world.calls.clear()
        self.assertEqual(seed.run_batch(ctx, [spec()], seed.Options(mode="plan"), False), 0)   # resumable: already planned
        self.assertEqual(self.world.calls, [])
        self.world.spent_users.add("default")
        self.assertEqual(seed.run_batch(ctx, [spec()], seed.Options(), False), 0)   # stops with nothing run, not a failure
        self.assertEqual(self.world.calls, [["mockuper", "users", "quota", "--json"]])   # only the question: what does the user have left

    def test_a_refresh_is_not_skipped_because_the_pack_was_seeded(self):
        ctx = self.world.ctx()
        self.assertEqual(seed.run_batch(ctx, [spec()], seed.Options(), False), 0)
        self.world.calls.clear()
        self.assertEqual(seed.run_batch(ctx, [spec()], seed.Options(mode="refresh"), False), 0)
        self.assertIn("run", self.world.verbs())
        self.world.calls.clear()
        self.assertEqual(seed.run_batch(ctx, [spec()], seed.Options(mode="refresh"), False), 0)   # a refresh that finished is done
        self.assertEqual(self.world.calls, [])

    def test_an_author_only_run_does_not_stand_in_for_the_seed(self):
        ctx = self.world.ctx()
        self.assertEqual(seed.run_batch(ctx, [spec()], seed.Options(author_only=True), False), 0)
        self.assertFalse((self.world.pack_dir / "demo").exists())
        self.assertEqual(seed.run_batch(ctx, [spec()], seed.Options(), False), 0)               # the real seed still runs
        self.assertTrue((self.world.pack_dir / "demo" / "mockuper.yaml").is_file())

    def test_limit_takes_the_next_packs_not_the_ones_already_done(self):
        self.world.add_pack("polls", "ops")
        self.world.add_pack("quotes", "ops")
        ctx = self.world.ctx()
        specs = [spec("polls"), spec("quotes"), spec("surveys")]
        seed.run_batch(ctx, specs, seed.Options(mode="plan"), False, limit=1)
        seed.run_batch(ctx, specs, seed.Options(mode="plan"), False, limit=1)
        seed.run_batch(ctx, specs, seed.Options(mode="plan"), False, limit=1)
        self.assertEqual(sorted(r["pack"] for r in self.world.ledger()), ["polls", "quotes", "surveys"])   # three chunks, three different packs

    def test_packs_that_failed_before_go_last(self):
        self.world.add_pack("polls", "ops")
        (self.world.root / seed.LEDGER_FILE).write_text(
            json.dumps({"at": "2026-12-03T08:00:00Z", "pack": "surveys", "version": "1.0.0", "mode": "seed", "exit": 4, "tokens_spent": 0}) + "\n", encoding="utf-8")
        seed.run_batch(self.world.ctx(), [spec("surveys"), spec("polls")], seed.Options(), False, limit=1)
        self.assertEqual(self.world.ledger()[-1]["pack"], "polls")      # never tried before the one that already failed

    # ---- the division of tasks over accounts: distributed beforehand, never rotated (owner rule 2026-12-08) ----

    def _two_accounts(self, said: list[str]):
        import dataclasses
        base = dataclasses.replace(self.world.ctx(), say=said.append)
        return base, [dataclasses.replace(base, account=a, env={"MOCKUPER_USER": a}) for a in ("ana", "bia")]

    def test_an_account_without_day_left_makes_its_task_wait_and_nobody_takes_it_over(self):
        self.world.add_pack("polls", "ops")
        self.world.spent_users.add("ana")
        said: list[str] = []
        base, pool = self._two_accounts(said)
        code = seed.run_batch(base, [spec("surveys"), spec("polls")], seed.Options(), False, accounts=pool)
        self.assertEqual(code, 0)
        done = [r for r in self.world.ledger() if r["pack"] in ("surveys", "polls")]
        self.assertEqual([(r["pack"], r["account"], r["division"]) for r in done], [("polls", "bia", "round-robin")])   # surveys is ana's, ana is out
        self.assertTrue(any("WAIT surveys@1.0.0" in line and "not given to another" in line for line in said))
        self.assertFalse((self.world.pack_dir / "demo").exists())   # nothing seeded surveys behind ana's back

    def test_a_task_that_failed_stays_with_its_account_on_the_rerun(self):
        (self.world.root / seed.LEDGER_FILE).write_text(
            json.dumps({"at": "2026-12-03T08:00:00Z", "pack": "surveys", "version": "1.0.0", "mode": "seed", "exit": 4, "account": "bia"}) + "\n",
            encoding="utf-8")
        said: list[str] = []
        base, pool = self._two_accounts(said)
        seed.run_batch(base, [spec("surveys")], seed.Options(), False, accounts=pool)   # round-robin alone would give it to ana
        last = self.world.ledger()[-1]
        self.assertEqual((last["pack"], last["account"], last["division"]), ("surveys", "bia", "kept"))

    def test_a_task_that_failed_under_an_account_outside_the_run_is_refused_not_moved(self):
        (self.world.root / seed.LEDGER_FILE).write_text(
            json.dumps({"at": "2026-12-03T08:00:00Z", "pack": "surveys", "version": "1.0.0", "mode": "seed", "exit": 4, "account": "cid"}) + "\n",
            encoding="utf-8")
        said: list[str] = []
        base, pool = self._two_accounts(said)
        self.world.calls.clear()
        code = seed.run_batch(base, [spec("surveys")], seed.Options(), False, accounts=pool)
        self.assertEqual(code, 1)
        self.assertEqual(self.world.calls, [])                       # nothing ran under ana or bia
        self.assertTrue(any("REFUSED surveys@1.0.0" in line and "not retried under another account" in line for line in said))

    def test_divide_tasks_is_round_robin_by_order_whatever_the_spending(self):
        names = ["a@1", "b@1", "c@1", "d@1", "e@1"]
        division, refused = seed.divide_tasks(names, ["ana", "bia"], {})
        self.assertEqual(refused, {})
        self.assertEqual([division[n]["account"] for n in names], ["ana", "bia", "ana", "bia", "ana"])
        self.assertEqual({d["how"] for d in division.values()}, {"round-robin"})

    def test_a_kept_task_does_not_use_up_a_turn_and_a_finished_one_is_a_new_task(self):
        history = {"a@1": [{"exit": 4, "account": "bia"}], "b@1": [{"exit": 0, "account": "bia"}]}
        division, _ = seed.divide_tasks(["a@1", "b@1", "c@1"], ["ana", "bia"], history)
        self.assertEqual([(division[n]["account"], division[n]["how"]) for n in ("a@1", "b@1", "c@1")],
                         [("bia", "kept"), ("ana", "round-robin"), ("bia", "round-robin")])

    def test_the_master_is_an_account_too_and_a_failure_under_it_stays_there(self):
        division, refused = seed.divide_tasks(["a@1"], [None, "ana"], {"a@1": [{"exit": 2}]})   # a line without `account` = the master
        self.assertEqual((refused, division["a@1"]["account"], division["a@1"]["how"]), ({}, None, "kept"))
        _, refused = seed.divide_tasks(["a@1"], ["ana"], {"a@1": [{"exit": 2}]})
        self.assertIn("a@1", refused)

    def test_an_assignment_needs_a_reason_and_an_account_of_the_run_and_is_recorded(self):
        _, refused = seed.divide_tasks(["a@1"], ["ana", "bia"], {}, {"a@1": "bia"}, "")
        self.assertIn("written reason", refused["a@1"])
        _, refused = seed.divide_tasks(["a@1"], ["ana", "bia"], {}, {"a@1": "cid"}, "because")
        self.assertIn("not in this run", refused["a@1"])
        division, refused = seed.divide_tasks(["a@1"], ["ana", "bia"], {"a@1": [{"exit": 4, "account": "ana"}]}, {"a@1": "bia"},
                                              "ana's key was revoked; Marcelo ordered bia to take it")
        self.assertEqual(refused, {})
        self.assertEqual(division["a@1"], {"account": "bia", "how": "assigned", "why": "ana's key was revoked; Marcelo ordered bia to take it"})

    def test_assign_arguments_are_parsed_and_refused_without_a_reason(self):
        self.assertEqual(seed.parse_assignments(["a@1.0.0=bia", "b@2.0.0=seeder"], "why"), {"a@1.0.0": "bia", "b@2.0.0": None})
        with self.assertRaises(seed.SeedRefused):
            seed.parse_assignments(["a@1.0.0=bia"], " ")
        with self.assertRaises(seed.SeedRefused):
            seed.parse_assignments(["a=bia"], "why")
        self.assertEqual(seed.parse_assignments([], ""), {})

    def test_unseeded_packs_lists_the_newest_version_with_concepts_and_no_demo(self):
        newer = self.world.add_pack("surveys", "ops", "1.2.0")
        noconcept = self.world.root / "packs" / "ops" / "types" / "1.0.0"
        noconcept.mkdir(parents=True)
        (noconcept / "pack.json").write_text(json.dumps({"pack": "types", "version": "1.0.0", "concepts": []}), encoding="utf-8")
        self.assertEqual(seed.unseeded_packs(self.world.root), [{"pack": "surveys", "version": "1.2.0", "category": "ops", "concepts": 1}])
        (newer / "demo").mkdir()
        self.assertEqual(seed.unseeded_packs(self.world.root), [])


class TemplateTests(unittest.TestCase):
    """The providers.yaml that ships next to every exported cache is read by the user's Mockuper and by this module's own check."""

    def setUp(self):
        try:
            import yaml
        except ImportError:
            self.skipTest("PyYAML is not installed")
        self.doc = yaml.safe_load(seed.TEMPLATE.read_text(encoding="utf-8"))

    def test_kilo_is_listed_as_the_keyless_alias_the_catalogue_names_and_only_where_synthetic_prompts_go(self):
        """Mockuper M20 (2026-12-07): a keyless provider, the alias never a concrete ':free' id (those rotate), a 1024-token floor because
        the alias may route to a reasoning model, and never the classifier or the complex tier. If it answered a seed run and the template
        did not name it, the run would stop with exit 4."""
        catalogue = json.loads((CLI_DIR / "ai-providers.json").read_text(encoding="utf-8"))
        alias = [m["id"] for m in catalogue["models"] if m["provider"] == "kilo"]
        self.assertEqual(alias, ["kilo-auto/free"])
        kilo = next(p for p in self.doc["providers"] if p["name"] == "kilo")
        self.assertIs(kilo.get("keyless"), True)
        self.assertNotIn("api_key_env", kilo)
        self.assertEqual([m["id"] for m in kilo["models"]], alias)
        model = kilo["models"][0]
        self.assertGreaterEqual(model["min_max_tokens"], 1024)
        self.assertEqual(sorted(model["roles"]), ["medio", "simples"])
        self.assertIs(model["trains_on_prompts"], True)
        others = [v for p in self.doc["providers"] if p["name"] != "kilo" for m in p["models"] for v in m["priority"].values()]
        self.assertGreater(min(model["priority"].values()), max(others))   # last resort: a lower number is tried first
        text = seed.TEMPLATE.read_text(encoding="utf-8")
        self.assertIn("name: kilo", text)       # the exact strings the export check looks for
        self.assertIn("id: kilo-auto/free", text)
        self.assertNotIn("round_robin", text)


class CommandTests(unittest.TestCase):
    """The argparse surface and `main` (the registration in npdev_pack_workshop only forwards to these two)."""

    @staticmethod
    def parse(*argv):
        import argparse
        parser = argparse.ArgumentParser()
        seed.add_arguments(parser.add_subparsers(dest="workshop_command"))
        return parser.parse_args(["seed", *argv])

    def test_defaults_carry_the_owner_budgets(self):
        args = self.parse("a@1.0.0")
        self.assertEqual((seed.effective_budget(args), args.packs), (21600, ["a@1.0.0"]))
        self.assertFalse(hasattr(args, "day_budget_tokens"))                           # no cap per account: limits are per user and model
        self.assertEqual(seed.effective_budget(self.parse("--app", "clinic-suite")), 36000)   # a meta-pack's L1 part: the pilot's GO/NO-GO figure
        self.assertEqual(seed.effective_budget(self.parse("--app", "clinic-suite", "--budget-tokens", "9000")), 9000)
        self.assertEqual(self.parse("--app", "a", "--app", "b").app, ["a", "b"])
        args = self.parse("--unseeded", "--plan-only", "--limit", "3", "--only", "a,b", "--budget-tokens", "9000", "--climb-only", "--keep-draft")
        self.assertEqual((args.unseeded, args.plan_only, args.limit, args.only, args.budget_tokens), (True, True, 3, "a,b", 9000))
        self.assertEqual((args.climb_only, args.keep_draft), (True, True))

    def run_main(self, root: Path, *argv) -> tuple[int, str]:
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = seed.main(None, self.parse(*argv, "--root", str(root)), "seed")
        return code, out.getvalue()

    def test_summary_reads_the_ledger_and_needs_no_mockuper(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / seed.LEDGER_FILE).write_text(json.dumps({"pack": "a", "version": "1.0.0", "category": "ops", "plan_exit": 0, "tokens": 5000,
                                                              "ai_columns": []}) + "\n", encoding="utf-8")
            code, text = self.run_main(root, "--summary")
            self.assertEqual(code, 0)
            self.assertIn("planned ok 1", text)

    def test_refusals_are_exit_2_with_a_sentence(self):
        with tempfile.TemporaryDirectory() as tmp:
            code, text = self.run_main(Path(tmp))
            self.assertEqual(code, 2)
            self.assertIn("nothing to do", text)
            code, text = self.run_main(Path(tmp), "Not-A-Spec")
            self.assertEqual(code, 2)
            self.assertIn("is not <packId>@<version>", text)
            code, text = self.run_main(Path(tmp), "a@1.0.0", "--plan-only", "--refresh")
            self.assertEqual(code, 2)
            self.assertIn("stand alone", text)
            code, text = self.run_main(Path(tmp), "a@1.0.0", "--redraft", "--refresh")
            self.assertEqual(code, 2)
            self.assertIn("does not combine", text)


class LadderLimitTest(unittest.TestCase):
    """Owner decision 2026-12-16: a meta-pack ladder (sample app, solution) may run 1800 s; a single pack keeps 700 s (720 with screens)."""

    def limits(self, **kwargs) -> list[int]:
        seen: list[int] = []

        def run(args, env, limit, cwd=None, stop=None):
            seen.append(limit)
            return 0, "x: POPULATED\n", ""

        with tempfile.TemporaryDirectory() as tmp:
            ctx = seed.Ctx(root=Path(tmp), command=["mockuper"], home=Path(tmp), env={}, run=run, lock=lambda root: contextlib.nullcontext(),
                           now=lambda: NOW, say=lambda text: None, allowed_email=ALLOWED)
            ctx.ladder("x@1.0.0", ["--populate"], **kwargs)
            ctx.ladder("x@1.0.0", ["--populate", "--screens"], **kwargs)
        return seen

    def test_a_single_pack_keeps_its_limits(self):
        self.assertEqual(self.limits(), [seed.LADDER_LIMIT, seed.CLIMB_LIMIT + 120])
        self.assertEqual((seed.LADDER_LIMIT, seed.CLIMB_LIMIT + 120), (700, 720))

    def test_a_meta_pack_gets_the_longer_limit_with_and_without_screens(self):
        self.assertEqual(self.limits(meta=True), [seed.LADDER_LIMIT_META, seed.LADDER_LIMIT_META])
        self.assertEqual(seed.LADDER_LIMIT_META, 1800)


if __name__ == "__main__":
    unittest.main()
