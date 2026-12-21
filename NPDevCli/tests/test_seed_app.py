"""T2 of the seed plan: the L1 part of a meta-pack (npdev_seed_app) -- pins, core tables, rows, open references, excludes."""

from __future__ import annotations

import importlib.util
import json
import sys
import tempfile
import unittest
from pathlib import Path

CLI_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CLI_DIR))
import npdev_pack_solution_demo as sd  # noqa: E402
import npdev_seed_app as sa  # noqa: E402

HAS_YAML = importlib.util.find_spec("yaml") is not None
ADMIN = {"name": "admin", "role": "ADMIN", "keyEnv": "DEMO_ADMIN_KEY"}
REP = {"name": "rep", "role": "REP", "keyEnv": "DEMO_REP_KEY"}


def _schema(refs=(), required=()):
    props = {"id": {"type": "string"}}
    for col, target in refs:
        props[col] = {"type": "string", "x-npdev-ref": target}
    return {"properties": props, "required": list(required)}


def _docs(**schemas):
    return {"components": {"schemas": {k: _schema(*v) if isinstance(v, tuple) else _schema(v) for k, v in schemas.items()}}, "paths": {}}


def _member(pack, tables, mapped, excluded=(), identities=(ADMIN,)):
    api_tables = {t: {"path": path, "as": {"admin": tables[t].get("rows", 1)}} if isinstance(tables[t].get("rows"), int) else {"path": path, "as_parent": "x"}
                  for t, path in mapped.items()}
    cfg = {"schema_version": 2, "schema": {"openapi": "api-docs.json"}, "demand": f"demo of {pack}", "seed": 7, "locale": "pt_BR", "period": "2026-01-01/2026-11-15",
           "cache_dir": "cache", "openapi": {"exclude_paths": [sd.FLOWS_GLOB] + list(excluded)}, "tables": tables,
           "output": {"api": {"base_url_env": "TARGET_API_URL", "rps": 20,
                              "identities": {i["name"]: {"type": "header", "value_env": i["keyEnv"], "roles": [i["role"]]} for i in identities},
                              "tables": api_tables}}}
    return {"pack": pack, "version": "1.0.0", "cfg": cfg,
            "ident": {"schemaVersion": "npdev-pack-demo.v1", "targetUrlEnv": "TARGET_API_URL", "identities": list(identities)}, "providers": None}


BRIEF = {"app": "shop", "metaPack": "app-shop@1.0.0", "domain": "a shop", "scenario": "A small shop in Recife.", "demand": "This seed is a small slice of the business.",
         "corePacks": ["sales", "stock"], "chains": [["stock__Item", "sales__Order"]], "locale": "pt_BR", "period": "2026-06/2026-11"}


class PeriodTest(unittest.TestCase):
    def test_months_become_days(self):
        self.assertEqual(sa.period_range("2026-06/2026-11"), "2026-06-01/2026-11-30")
        self.assertEqual(sa.period_range("2026-02/2026-02"), "2026-02-01/2026-02-28")

    def test_a_value_with_days_is_kept(self):
        self.assertEqual(sa.period_range("2026-01-01/2026-11-15"), "2026-01-01/2026-11-15")


class RowsTest(unittest.TestCase):
    def test_more_rows_than_the_member_at_demo_scale(self):
        self.assertEqual(sa.scaled_rows(1), 4)
        self.assertEqual(sa.scaled_rows(8), 16)
        self.assertEqual(sa.scaled_rows(30), 40)
        self.assertEqual(sa.scaled_rows(40), 40)
        self.assertEqual(sa.scaled_rows(55), 55)   # never fewer than the member asked for

    def test_the_share_of_each_identity_survives_and_the_sum_is_exact(self):
        out = sa._rescale_as({"a": 6, "b": 2}, 16)
        self.assertEqual(sum(out.values()), 16)
        self.assertGreater(out["a"], out["b"])
        self.assertEqual(sa._rescale_as({"admin": 1}, 4), {"admin": 4})


class BriefTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)
        (self.root / sa.BRIEF_DIR).mkdir(parents=True)

    def put(self, name, doc):
        (self.root / sa.BRIEF_DIR / f"{name}.json").write_text(json.dumps(doc), encoding="utf-8")

    def test_an_app_meta_pack_reads_the_brief_without_the_prefix(self):
        self.put("shop", BRIEF)
        self.assertEqual(sa.load_brief(self.root, "app-shop")["app"], "shop")

    def test_chain_tables_cut_names_only_held_chain_tables_the_keep_drops(self):
        self.put("barbershop-sol", {**BRIEF, "app": "barbershop-sol", "chains": [["a__Root", "a__Mid", "x__Elsewhere"], ["a__Leaf"]]})
        part = self.root / "mockuper.yaml"
        part.write_text("tables:\n  a__Root: {rows: 2}\n  a__Mid: {rows: 2}\n  a__Leaf: {rows: 2}\n  b__Side: {rows: 2}\n", encoding="utf-8")
        self.assertEqual(sa.chain_tables_cut(self.root, "barbershop-sol", part, ["a__Root", "b__Side"]), ["a__Mid", "a__Leaf"])
        self.assertEqual(sa.chain_tables_cut(self.root, "barbershop-sol", part, ["a__Root", "a__Mid", "a__Leaf"]), [])

    def test_a_solution_reads_its_own_name(self):
        self.put("barbershop-sol", {**BRIEF, "app": "barbershop-sol"})
        self.assertEqual(sa.load_brief(self.root, "barbershop-sol")["app"], "barbershop-sol")

    def test_a_missing_brief_names_the_file_to_write(self):
        with self.assertRaises(sa.AppSeedError) as ctx:
            sa.load_brief(self.root, "app-nothing")
        self.assertIn("nothing.json", str(ctx.exception))

    def test_a_brief_without_a_key_or_core_packs_is_refused(self):
        self.put("a", {k: v for k, v in BRIEF.items() if k != "demand"})
        with self.assertRaises(sa.AppSeedError):
            sa.load_brief(self.root, "a")
        self.put("b", {**BRIEF, "corePacks": []})
        with self.assertRaises(sa.AppSeedError):
            sa.load_brief(self.root, "b")
        for bad in ({"t": 0}, {"t": "9"}, {"t": True}, ["t"]):
            self.put("c", {**BRIEF, "volumes": bad})
            with self.assertRaises(sa.AppSeedError):
                sa.load_brief(self.root, "c")
        self.put("d", {**BRIEF, "volumes": {"t": 5}})
        self.assertEqual(sa.load_brief(self.root, "d")["volumes"], {"t": 5})


class PinTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)

    def pack(self, pack, version, status=None, deps=()):
        folder = self.root / "packs" / "area" / pack / version
        folder.mkdir(parents=True)
        (folder / "pack.json").write_text(json.dumps({"pack": pack, "version": version, "dslVersion": "3.0.0",
                                                      "packs": [{"pack": d, "version": "^1.0"} for d in deps]}), encoding="utf-8")
        if status:
            run = self.root / "runs" / f"{pack}@{version}" / "20261201-000000"
            run.mkdir(parents=True)
            (run / "verdict.json").write_text(json.dumps({"status": status}), encoding="utf-8")

    def test_the_newest_version_that_was_not_rejected(self):
        self.pack("comments", "1.0.0", "browsed")
        self.pack("comments", "1.0.1", "rejected")
        self.pack("comments", "1.0.2", "rejected")
        self.assertEqual(sa.pick_version(self.root, "comments"), "1.0.0")

    def test_a_version_never_tried_counts(self):
        self.pack("a", "1.0.0", "browsed")
        self.pack("a", "1.1.0")
        self.assertEqual(sa.pick_version(self.root, "a"), "1.1.0")

    def test_versions_compare_as_numbers_not_text(self):
        self.pack("a", "1.9.0", "secure")
        self.pack("a", "1.10.0", "secure")
        self.assertEqual(sa.pick_version(self.root, "a"), "1.10.0")

    def test_a_pack_the_workshop_lacks_has_no_version(self):
        self.assertIsNone(sa.pick_version(self.root, "tracing"))

    def test_pin_gives_every_entry_and_every_dependency_an_exact_version(self):
        self.pack("sales", "1.2.0", "secure", deps=["contacts"])
        self.pack("contacts", "2.0.0", "secure")
        self.pack("contacts", "2.1.0", "rejected")
        meta = {"pack": "app-x", "version": "1.0.0", "packs": [{"pack": "sales", "version": "^1.0"}, {"pack": "tracing", "version": "^1.0"}]}
        pinned, notes = sa.pin_meta(self.root, meta)
        self.assertEqual([(e["pack"], e["version"]) for e in pinned["packs"]], [("sales", "1.2.0"), ("tracing", "^1.0"), ("contacts", "2.0.0")])
        self.assertTrue(any("tracing" in n for n in notes))

    def test_stage_writes_the_pinned_copy_and_leaves_a_demo_beside_it(self):
        self.pack("sales", "1.2.0", "secure")
        meta = self.root / "meta" / "x" / "pack.json"
        meta.parent.mkdir(parents=True)
        meta.write_text(json.dumps({"pack": "app-x", "version": "1.0.0", "packs": [{"pack": "sales", "version": "^1.0"}]}), encoding="utf-8")
        first, _ = sa.stage_app(self.root, meta)
        (first / "demo").mkdir()
        (first / "demo" / "keep.txt").write_text("l1", encoding="utf-8")
        second, _ = sa.stage_app(self.root, meta)
        self.assertEqual(first, second)
        self.assertTrue((second / "demo" / "keep.txt").is_file())
        self.assertEqual(json.loads((second / "pack.json").read_text(encoding="utf-8"))["packs"][0]["version"], "1.2.0")


class CoreTablesTest(unittest.TestCase):
    def test_all_the_tables_of_the_core_members_parents_first(self):
        stock = _member("stock", {"stock__Item": {"rows": 8}}, {"stock__Item": "/api/concepts/stock_items"})
        sales = _member("sales", {"sales__Order": {"rows": 5}, "stock__Item": {"rows": 1}},
                        {"sales__Order": "/api/concepts/sales_orders", "stock__Item": "/api/concepts/stock_items"})
        docs = _docs(**{"sales__Order": [("item", "stock__Item")], "stock__Item": []})
        self.assertEqual(sa.core_tables([sales, stock], docs, []), ["stock__Item", "sales__Order"])

    def test_over_the_cap_the_chains_come_first_and_keep_their_parents(self):
        tables = {f"p__T{i}": {"rows": 2} for i in range(sa.TABLE_CAP + 5)}
        tables["p__Child"] = {"rows": 2}
        member = _member("p", tables, {t: f"/api/concepts/{t}" for t in tables})
        docs = _docs(**{**{t: [] for t in tables}, "p__Child": [("parent", "p__T34")]})
        keep = sa.core_tables([member], docs, [["p__T34", "p__Child"]])
        self.assertLessEqual(len(keep), sa.TABLE_CAP)
        self.assertIn("p__Child", keep)
        self.assertLess(keep.index("p__T34"), keep.index("p__Child"))

    def test_the_briefs_own_cap_replaces_the_default_one(self):
        tables = {f"p__T{i}": {"rows": 2} for i in range(sa.TABLE_CAP + 8)}
        member = _member("p", tables, {t: f"/api/concepts/{t}" for t in tables})
        docs = _docs(**{t: [] for t in tables})
        self.assertEqual(len(sa.core_tables([member], docs, [])), sa.TABLE_CAP)
        self.assertEqual(len(sa.core_tables([member], docs, [], sa.TABLE_CAP + 8)), sa.TABLE_CAP + 8)

    def test_a_per_parent_table_comes_after_its_parent(self):
        m = _member("p", {"p__Child": {"per_parent": {"p__Parent": {"min": 1, "max": 2}}}, "p__Parent": {"rows": 3}},
                    {"p__Child": "/api/concepts/c", "p__Parent": "/api/concepts/p"})
        self.assertEqual(sa.core_tables([m], _docs(**{"p__Child": [], "p__Parent": []}), []), ["p__Parent", "p__Child"])


PLAN = """Plano - tier complexo
Estimativa: 40 chamada(s) LLM, ~24000 tokens, 5.0 min

a__Root: ~16 linha(s); 4 chamada(s)
  id  key

a__Mid: ~32 linha(s) (1-3 por a__Root); 10 chamada(s)

a__Leaf: ~64 linha(s) (1-3 por a__Mid); 0 chamada(s)

b__Side: ~4 linha(s); 20 chamada(s)

c__Cheap: ~4 linha(s); 6 chamada(s)
"""


class FitTest(unittest.TestCase):
    TABLES = {"a__Root": {"rows": 16}, "a__Mid": {"per_parent": {"a__Root": {}}}, "a__Leaf": {"per_parent": {"a__Mid": {}}},
              "b__Side": {"rows": 4}, "c__Cheap": {"rows": 4}}
    DOCS = _docs(**{k: [] for k in TABLES})

    def test_the_plan_is_read_per_table_with_both_line_formats(self):
        per_table, calls, tokens = sa.plan_calls(PLAN)
        self.assertEqual((calls, tokens), (40, 24000))
        self.assertEqual(per_table, {"a__Root": 4, "a__Mid": 10, "a__Leaf": 0, "b__Side": 20, "c__Cheap": 6})
        self.assertEqual(sa.plan_calls("no estimate here"), ({}, 0, 0))

    def test_under_the_budget_nothing_is_cut(self):
        self.assertIsNone(sa.choose_keep(self.TABLES, PLAN, [], self.DOCS, 30000, 0))

    def test_the_chain_tables_come_first_and_what_does_not_fit_is_left_out(self):
        keep = sa.choose_keep(self.TABLES, PLAN, [["a__Root", "a__Mid", "a__Leaf"]], self.DOCS, 12000, 0)   # 12000 * 0.85 / 600 = 17 calls
        self.assertEqual(keep, ["a__Root", "a__Mid", "a__Leaf"])   # 4 + 10 + 0 = 14; c__Cheap (6) would make 20, b__Side (20) never fits

    def test_a_table_never_goes_in_without_its_parents(self):
        keep = sa.choose_keep(self.TABLES, PLAN, [["a__Leaf"]], self.DOCS, 9000, 0)   # 9000 * 0.85 / 600 = 12 calls: Root 4 + Mid 10 does not fit
        self.assertNotIn("a__Leaf", keep or [])
        self.assertNotIn("a__Mid", keep or [])

    def test_a_cheaper_table_after_one_that_did_not_fit_still_goes_in(self):
        keep = sa.choose_keep(self.TABLES, PLAN, [["b__Side"]], self.DOCS, 9000, 0)   # 12 calls
        self.assertNotIn("b__Side", keep)            # 20 calls
        self.assertIn("c__Cheap", keep)              # 6 calls

    def test_the_classifier_reserve_comes_off_the_budget(self):
        self.assertIsNone(sa.choose_keep(self.TABLES, PLAN, [], self.DOCS, 30000))            # 24000 <= 30000 - 6000
        keep = sa.choose_keep(self.TABLES, PLAN, [["a__Root"]], self.DOCS, 24000)             # (24000 - 6000) * 0.85 / 600 = 25 calls
        self.assertEqual(keep, ["a__Root", "a__Mid", "a__Leaf", "c__Cheap"])                   # 4 + 10 + 0 + 6 = 20; b__Side (20) does not fit

    def test_nothing_that_fits_gives_no_cut(self):
        self.assertIsNone(sa.choose_keep({"b__Side": {"rows": 4}}, PLAN, [], _docs(**{"b__Side": []}), 3000, 0))


@unittest.skipUnless(HAS_YAML, "PyYAML is needed")
class BuildTest(unittest.TestCase):
    def setUp(self):
        self.stock = _member("stock", {"stock__Item": {"rows": 8, "unique": ["sku"], "columns": {"sku": {"strategy": "local", "faker": "ean8"}}}},
                             {"stock__Item": "/api/concepts/stock_items"}, excluded=["/api/concepts/sales_orders"])
        self.sales = _member("sales", {"sales__Order": {"rows": 5, "columns": {"item": {"null_rate": 1}, "note": {"strategy": "local"}}},
                                       "stock__Item": {"rows": 1}},
                             {"sales__Order": "/api/concepts/sales_orders", "stock__Item": "/api/concepts/stock_items"}, identities=(ADMIN, REP))
        self.other = _member("crm", {"crm__Lead": {"rows": 6}}, {"crm__Lead": "/api/concepts/crm_leads"})
        self.docs = _docs(**{"sales__Order": [("item", "stock__Item")], "stock__Item": [], "crm__Lead": []})
        self.docs["paths"] = {"/api/concepts/identity_users": {"post": {}}, "/api/concepts/probes": {"post": {}}}

    def build(self, brief=BRIEF):
        return sa.build_l1(brief, [self.stock, self.sales, self.other], self.docs, ["/api/concepts/identity_users", "/api/concepts/probes"])

    def test_a_volume_of_the_brief_wins_over_the_members_scale_and_is_not_clipped(self):
        cfg, _ident, _report = self.build({**BRIEF, "volumes": {"stock__Item": 60}})
        self.assertEqual(cfg["tables"]["stock__Item"]["rows"], 60)      # the scale would give 16, MAX_ROWS 40
        self.assertEqual(cfg["tables"]["sales__Order"]["rows"], 10)     # a table the brief does not name keeps the members' scale
        self.assertEqual(self.build()[0]["tables"]["stock__Item"]["rows"], 16)   # no `volumes`: as before

    def test_the_brief_sets_demand_period_locale_and_a_seed_of_its_own(self):
        cfg, _ident, _report = self.build()
        self.assertTrue(cfg["demand"].startswith("A small shop in Recife. This seed is a small slice"))
        self.assertEqual((cfg["locale"], cfg["period"]), ("pt_BR", "2026-06-01/2026-11-30"))
        self.assertEqual(cfg["local_text"], "pt")   # Portuguese free text, never the Latin lorem of the Faker fallback
        self.assertGreaterEqual(cfg["seed"], 100)
        self.assertEqual(cfg["seed"], self.build()[0]["seed"])   # the same app, the same seed

    def test_only_the_core_tables_with_more_rows_and_the_owners_spec(self):
        cfg, _i, report = self.build()
        self.assertEqual(sorted(cfg["tables"]), ["sales__Order", "stock__Item"])
        self.assertEqual(cfg["tables"]["stock__Item"]["rows"], 16)      # stock declares the most rows of Item (8 vs 1): its spec, doubled
        self.assertEqual(cfg["tables"]["stock__Item"]["unique"], ["sku"])   # the draft's own uniqueness is kept
        self.assertEqual(cfg["output"]["api"]["tables"]["stock__Item"]["as"], {"admin": 16})
        self.assertEqual(report["tables"], 2)

    def test_a_reference_between_core_packs_is_no_longer_left_empty(self):
        cfg, _i, _r = self.build()
        columns = cfg["tables"]["sales__Order"]["columns"]
        self.assertNotIn("item", columns)             # null_rate 1 was only there because stock was not part of sales' own draft
        self.assertIn("note", columns)                # every other column rule stays

    def test_a_chain_table_is_created_by_admin_and_a_table_off_the_chains_keeps_its_creators(self):
        self.sales["cfg"]["output"]["api"]["tables"]["sales__Order"]["as"] = {"rep": 5}
        self.stock["cfg"]["output"]["api"]["tables"]["stock__Item"]["as"] = {"rep": 8}
        cfg, _i, report = self.build()
        self.assertEqual(cfg["output"]["api"]["tables"]["sales__Order"]["as"], {"admin": 10})   # 5 rows doubled; rep could not read admin's items
        self.assertEqual(report["createdByAdmin"], ["sales__Order", "stock__Item"])
        off = self.build({**BRIEF, "chains": []})[0]   # nothing on a chain: nothing is forced, nothing opened
        self.assertEqual(off["output"]["api"]["tables"]["sales__Order"]["as"], {"rep": 10})
        self.assertEqual(off["tables"]["sales__Order"]["columns"]["item"], {"null_rate": 1})

    def test_a_per_parent_chain_table_pulls_the_parent_it_hangs_from(self):
        tables = {"p__Parent": {"rows": 3}, "p__Child": {"per_parent": {"p__Parent": {"min": 1, "max": 2}}, "columns": {"ref": {"null_rate": 1}}},
                  "p__Grand": {"per_parent": {"p__Child": {"min": 1, "max": 2}}}}
        member = _member("p", tables, {t: f"/api/concepts/{t}" for t in tables})
        api = member["cfg"]["output"]["api"]["tables"]
        api["p__Parent"]["as"] = {"rep": 3}
        api["p__Child"] = {"path": "/api/concepts/p__Child", "as_parent": "p__Parent"}
        api["p__Grand"] = {"path": "/api/concepts/p__Grand", "as_parent": "p__Child"}
        docs = _docs(**{"p__Parent": [], "p__Child": [("ref", "p__Parent")], "p__Grand": []})
        brief = {**BRIEF, "corePacks": ["p"], "chains": [["p__Parent", "p__Child"]]}
        cfg, _i, report = sa.build_l1(brief, [member], docs, [])
        self.assertEqual(cfg["output"]["api"]["tables"]["p__Parent"]["as"], {"admin": 6})
        self.assertEqual(cfg["output"]["api"]["tables"]["p__Child"], {"path": "/api/concepts/p__Child", "as_parent": "p__Parent"})
        self.assertEqual(report["createdByAdmin"], ["p__Child", "p__Grand", "p__Parent"])   # the grandchild inherits admin through as_parent
        self.assertNotIn("columns", cfg["tables"]["p__Child"])   # its reference to the parent is open now

    def test_a_reference_to_a_table_outside_the_part_stays_empty(self):
        self.docs["components"]["schemas"]["sales__Order"] = _schema([("item", "crm__Lead")])
        cfg, _i, _r = self.build()
        self.assertEqual(cfg["tables"]["sales__Order"]["columns"]["item"], {"null_rate": 1})

    def test_the_part_never_matches_columns_to_tables_by_prefix(self):
        # a member draft older than the rule has no `name_prefix: false`: the part must still switch the prefix match off (taxId -> TaxProfile UUID)
        self.assertNotIn("name_prefix", self.stock["cfg"].get("openapi", {}))
        cfg, _i, _r = self.build()
        self.assertIs(cfg["openapi"]["name_prefix"], False)

    def test_a_unique_column_with_a_fixed_list_never_gets_more_rows_than_values(self):
        self.stock["cfg"]["tables"]["stock__Item"].update({"unique": ["sku"], "columns": {"sku": {"values": ["A1"]}}})
        self.assertEqual(self.build({**BRIEF, "volumes": {"stock__Item": 60}})[0]["tables"]["stock__Item"]["rows"], 1)   # even the brief's volume
        self.assertEqual(self.build()[0]["tables"]["stock__Item"]["rows"], 1)                                          # and the members' scale
        self.stock["cfg"]["tables"]["stock__Item"]["columns"]["sku"] = {"values": ["A1", "A2", "A3"]}
        self.assertEqual(self.build()[0]["tables"]["stock__Item"]["rows"], 3)

    def test_the_part_gives_the_plausible_domains_a_member_draft_older_than_the_rule_lacks(self):
        props = self.docs["components"]["schemas"]["sales__Order"]["properties"]
        props.update({"currency": {"type": "string", "maxLength": 3}, "covers": {"type": "integer"}, "payerDocument": {"type": "string", "maxLength": 20}})
        self.sales["cfg"]["tables"]["sales__Order"]["columns"]["covers"] = {"values": [2, 4]}   # a rule the member already wrote stays
        columns = self.build()[0]["tables"]["sales__Order"]["columns"]
        self.assertEqual(columns["currency"], {"values": ["BRL"]})
        self.assertEqual(columns["covers"], {"values": [2, 4]})
        self.assertEqual(columns["payerDocument"], {"strategy": "local", "faker": "cpf"})

    def test_a_product_invariant_of_the_members_pack_json_rules_its_three_columns_when_the_draft_predates_it(self):
        # repair-shop-sol (2026-12-15): quotes 1.0.2 quantity * unitPrice >= discountAmount, quote lines refused 422 on the climb; the api-docs carry no
        # invariants, so the part reads the member's own pack.json
        fields = [{"name": n, "type": "decimal"} for n in ("quantity", "unitPrice", "discountAmount")]
        invariants = [{"name": "DiscountNotExceedSubtotal", "expr": "quantity * unitPrice >= discountAmount"}]
        with tempfile.TemporaryDirectory() as folder:
            (Path(folder) / "pack.json").write_text(json.dumps({"concepts": [{"name": "Order", "fields": fields, "invariants": invariants}]}), encoding="utf-8")
            self.sales["dir"] = folder
            columns = self.build()[0]["tables"]["sales__Order"]["columns"]
            self.assertEqual(columns["quantity"], {"values": [1, 2, 3, 4, 5]})
            self.assertEqual(columns["unitPrice"], {"values": [30, 45, 60, 90, 120, 180, 250]})
            self.assertEqual(columns["discountAmount"], {"values": [0, 5, 10, 15, 20]})
            self.sales["cfg"]["tables"]["sales__Order"]["columns"]["unitPrice"] = {"values": [10]}   # a rule the member wrote: none of the three is touched
            columns = self.build()[0]["tables"]["sales__Order"]["columns"]
            self.assertEqual(columns["unitPrice"], {"values": [10]})
            self.assertNotIn("quantity", columns)

    def test_two_references_that_must_differ_get_distinct_from_when_the_draft_predates_it(self):
        # accounting-firm (2026-12-15): debitAccount != creditAccount, DebitDiffersFromCredit 422 on the climb; the rule is read from the member's pack.json
        fields = [{"name": n, "type": "reference", "reference": {"target": "stock::Item"}} for n in ("debit", "credit")]
        invariants = [{"name": "DebitDiffersFromCredit", "expr": "debit != credit"}]
        with tempfile.TemporaryDirectory() as folder:
            (Path(folder) / "pack.json").write_text(json.dumps({"concepts": [{"name": "Order", "fields": fields, "invariants": invariants}]}), encoding="utf-8")
            self.sales["dir"] = folder
            cfg = self.build()[0]
            self.assertEqual(cfg["tables"]["sales__Order"]["columns"]["credit"], {"distinct_from": "debit"})
            self.assertNotIn("debit", cfg["tables"]["sales__Order"]["columns"])
        self.assertIs(self.build()[0]["pool_spread"], True)   # a small pool group never repeats a name (Mockuper v4.6)

    def test_a_parent_of_a_unique_reference_has_at_least_as_many_rows_as_the_child_even_outside_the_part(self):
        # app-clinic-suite (2026-12-15): sales__Customer (5 rows, unique organizationId) is a member outside the part, contacts__Organization was 4
        self.other["cfg"]["tables"]["crm__Lead"] = {"rows": 20, "unique": ["item"]}
        self.other["cfg"]["output"]["api"]["tables"]["crm__Lead"]["as"] = {"admin": 20}
        self.docs["components"]["schemas"]["crm__Lead"] = _schema([("item", "stock__Item")])
        cfg = self.build()[0]
        self.assertEqual(cfg["tables"]["stock__Item"]["rows"], 20)                       # the scale alone gave 16
        self.assertEqual(cfg["output"]["api"]["tables"]["stock__Item"]["as"], {"admin": 20})
        self.assertEqual(cfg["tables"]["sales__Order"]["rows"], 10)                      # nothing else moves
        del self.other["cfg"]["tables"]["crm__Lead"]["unique"]                           # without the UNIQUE the parent keeps the scale
        self.assertEqual(self.build()[0]["tables"]["stock__Item"]["rows"], 16)

    def test_a_column_kept_only_in_some_states_also_holds_in_the_states_reached_from_them(self):
        # repair-shop-sol (2026-12-15): approvedOn only_when status in [APPROVED, IN_REPAIR, READY, DELIVERED]; a row that ends ABANDONED went through APPROVED
        transitions = [{"from": a, "to": b} for a, b in [("RECEIVED", "QUOTED"), ("QUOTED", "APPROVED"), ("QUOTED", "REJECTED"), ("APPROVED", "IN_REPAIR"),
                                                         ("IN_REPAIR", "READY"), ("READY", "DELIVERED"), ("READY", "ABANDONED")]]
        self.docs["components"]["schemas"]["sales__Order"]["x-npdev-lifecycle"] = {"field": "status", "initial": "RECEIVED", "transitions": transitions}
        listed = ["APPROVED", "IN_REPAIR", "READY", "DELIVERED"]
        self.sales["cfg"]["tables"]["sales__Order"]["columns"]["approvedOn"] = {"only_when": {"column": "status", "in": listed}}
        self.sales["cfg"]["tables"]["sales__Order"]["columns"]["other"] = {"only_when": {"column": "kind", "in": ["X"]}}   # another column: left alone
        columns = self.build()[0]["tables"]["sales__Order"]["columns"]
        self.assertEqual(columns["approvedOn"]["only_when"], {"column": "status", "in": [*listed, "ABANDONED"]})   # REJECTED is not reached from them
        self.assertEqual(columns["other"]["only_when"], {"column": "kind", "in": ["X"]})
        self.assertEqual(self.sales["cfg"]["tables"]["sales__Order"]["columns"]["approvedOn"]["only_when"]["in"], listed, "the member's own spec is not touched")

    def test_the_other_members_routes_are_excluded_and_the_core_ones_are_not(self):
        cfg, _i, _r = self.build()
        excluded = cfg["openapi"]["exclude_paths"]
        self.assertIn("/api/concepts/crm_leads", excluded)
        self.assertIn("/api/concepts/identity_users", excluded)
        self.assertIn(sd.FLOWS_GLOB, excluded)
        self.assertNotIn("/api/concepts/stock_items", excluded)
        self.assertNotIn("/api/concepts/sales_orders", excluded)    # stock excluded it, the L1 part maps it itself

    def test_the_part_needs_no_extra_excludes_when_the_replay_adds_them_again(self):
        cfg, _i, _r = self.build()
        pseudo = {"pack": "app-shop", "cfg": cfg}
        extras = sd.extra_excludes([pseudo, self.stock, self.sales, self.other], ["/api/concepts/identity_users", "/api/concepts/probes"])
        self.assertEqual(extras["app-shop"], [])   # replay finds nothing to add: the prompt, hence the cache key, is the one authored

    def test_identities_are_the_union_of_the_core_members(self):
        cfg, ident, _r = self.build()
        self.assertEqual({i["name"] for i in ident["identities"]}, {"admin", "rep"})
        self.assertEqual(set(cfg["output"]["api"]["identities"]), {"admin", "rep"})

    def test_a_tax_id_is_made_locally_even_when_the_members_draft_predates_the_rule(self):
        tables = {"p__Company": {"rows": 3, "columns": {"taxId": {"strategy": "local", "faker": "ean8"}}},
                  "p__Person": {"rows": 3, "columns": {"taxId": {"strategy": "local", "faker": "cpf"}}},
                  "p__Client": {"rows": 3}}
        member = _member("p", tables, {t: f"/api/concepts/{t}" for t in tables})
        docs = _docs(**{t: [] for t in tables})
        for t in tables:
            docs["components"]["schemas"][t]["properties"]["taxId"] = {"type": "string"}
        docs["components"]["schemas"]["p__Client"]["properties"]["taxId"] = {"type": "string", "format": "email"}   # not a tax id by shape
        brief = {**BRIEF, "corePacks": ["p"], "chains": []}
        cfg, _i, _r = sa.build_l1(brief, [member], docs, [])
        self.assertEqual(cfg["tables"]["p__Company"]["columns"]["taxId"], {"strategy": "local", "faker": "cnpj"})   # ean8 was the old defect
        self.assertEqual(cfg["tables"]["p__Person"]["columns"]["taxId"], {"strategy": "local", "faker": "cpf"})
        self.assertNotIn("columns", cfg["tables"]["p__Client"])                                                      # left alone
        self.assertEqual(member["cfg"]["tables"]["p__Company"]["columns"]["taxId"]["faker"], "ean8")                 # the member is not touched

    def test_a_core_pack_that_is_not_a_member_with_a_demo_is_refused(self):
        with self.assertRaises(sa.AppSeedError):
            self.build({**BRIEF, "corePacks": ["sales", "ghost"]})

    def test_the_members_are_not_changed(self):
        before = json.dumps([self.stock, self.sales], sort_keys=True)
        self.build()
        self.assertEqual(json.dumps([self.stock, self.sales], sort_keys=True), before)


if __name__ == "__main__":
    unittest.main()
