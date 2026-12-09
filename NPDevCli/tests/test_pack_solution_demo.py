"""A SOLUTION's demo is its members' demos replayed against one app (npdev_pack_solution_demo).

What is proved here, with fake member folders and no Mockuper: which members make a solution seedable, the order that keeps a UNIQUE
reference from pointing at too few rows (small-factory, 2026-12-06), the union of identities / providers / cache and every way it can
clash, and the yaml each member is replayed with (its own + the routes of the others excluded).
"""

from __future__ import annotations

import importlib.util
import json
import sys
import tempfile
import unittest
from pathlib import Path

CLI_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CLI_DIR))
import npdev_pack_solution_demo as sol  # noqa: E402

HAS_YAML = importlib.util.find_spec("yaml") is not None
ADMIN = {"name": "admin", "role": "ADMIN", "keyEnv": "DEMO_ADMIN_KEY"}
REP = {"name": "rep", "role": "REP", "keyEnv": "DEMO_REP_KEY"}


def _yaml_text(tables: dict[str, str], mapped: dict[str, str], excluded: list[str], identities=("admin",)) -> str:
    lines = ["schema_version: 2", "openapi:", "  exclude_paths: " + json.dumps([sol.FLOWS_GLOB] + excluded), "tables:"]
    for table, body in tables.items():
        lines.append(f"  {table}:")
        lines.append(f"    {body}")
    lines += ["output:", "  api:", "    base_url_env: TARGET_API_URL", "    identities:"]
    envs = {"admin": "DEMO_ADMIN_KEY", "rep": "DEMO_REP_KEY"}
    roles = {"admin": "ADMIN", "rep": "REP"}
    for name in identities:
        lines.append(f"      {name}: {{type: header, header_name: X-Api-Key, value_env: {envs[name]}, roles: [{roles[name]}]}}")
    lines.append("    tables:")
    for table, path in mapped.items():
        lines.append(f"      {table}: {{path: {path}, as: {{admin: 1}}}}")
    return "\n".join(lines) + "\n"


def _write_pack(root: Path, pack: str, *, version="1.0.0", concepts=True, demo=None, extra=None) -> Path:
    folder = root / "packs" / "area" / pack / version
    folder.mkdir(parents=True)
    doc = {"dslVersion": "3.0.0", "pack": pack, "version": version}
    if concepts:
        doc["concepts"] = [{"name": "Thing"}]
    doc.update(extra or {})
    (folder / "pack.json").write_text(json.dumps(doc), encoding="utf-8")
    if demo is not None:
        d = folder / "demo"
        (d / "cache").mkdir(parents=True)
        (d / "identities.json").write_text(json.dumps({"schemaVersion": "npdev-pack-demo.v1", "targetUrlEnv": demo.get("target", "TARGET_API_URL"),
                                                       "identities": demo.get("identities", [ADMIN])}), encoding="utf-8")
        (d / "mockuper.yaml").write_text(demo["yaml"], encoding="utf-8")
        for name, body in (demo.get("cache") or {"k-" + pack + ".json": "{}"}).items():
            (d / "cache" / name).write_text(body, encoding="utf-8")
        if demo.get("providers"):
            import yaml
            (d / "cache" / "providers.yaml").write_text(yaml.safe_dump(demo["providers"]), encoding="utf-8")
    return folder


def _finder(root: Path):
    def find(pack_id: str):
        hits = sorted((root / "packs").glob(f"*/{pack_id}/*/pack.json"))
        return hits[-1] if hits else None
    return find


def _member(pack: str, tables: dict, mapped=None, excluded=None, identities=None, providers=None) -> dict:
    cfg = {"tables": tables, "openapi": {"exclude_paths": excluded or []}, "output": {"api": {"tables": {k: {"path": v} for k, v in (mapped or {}).items()}}}}
    return {"pack": pack, "version": "1.0.0", "cfg": cfg, "ident": {"schemaVersion": "v1", "targetUrlEnv": "TARGET_API_URL", "identities": identities or [ADMIN]},
            "providers": providers}


class OrderTest(unittest.TestCase):
    def test_the_member_with_the_most_rows_of_a_shared_table_goes_first(self):
        mrp = _member("mrp", {"contacts__Organization": {"rows": 1}})
        sales = _member("sales", {"contacts__Organization": {"rows": 5}, "sales__Customer": {"rows": 5}})
        ordered, cycle = sol.owner_first_order([mrp, sales])
        self.assertEqual([m["pack"] for m in ordered], ["sales", "mrp"])
        self.assertFalse(cycle)

    def test_small_factory_shape_resolves_ties_and_per_parent_tables(self):
        production = _member("production", {"production__WorkCenter": {"rows": 8}, "production__ProductionOrder": {"per_parent": {"x": {}}}, "products__Product": {"rows": 1}})
        mrp = _member("mrp", {"production__WorkCenter": {"rows": 1}, "production__ProductionOrder": {"rows": 1}, "products__Product": {"rows": 5}, "contacts__Organization": {"rows": 1}})
        sales = _member("sales", {"contacts__Organization": {"rows": 5}, "products__Product": {"rows": 5}})
        ordered, cycle = sol.owner_first_order([production, mrp, sales])
        self.assertFalse(cycle)
        self.assertEqual([m["pack"] for m in ordered], ["sales", "production", "mrp"])

    def test_members_that_share_nothing_keep_their_order(self):
        a, b = _member("a", {"a__T": {"rows": 1}}), _member("b", {"b__T": {"rows": 9}})
        self.assertEqual([m["pack"] for m in sol.owner_first_order([a, b])[0]], ["a", "b"])

    def test_demands_that_cannot_all_be_met_keep_the_original_order_and_say_so(self):
        a = _member("a", {"x": {"rows": 9}, "y": {"rows": 1}})
        b = _member("b", {"x": {"rows": 1}, "y": {"rows": 9}})
        ordered, cycle = sol.owner_first_order([a, b])
        self.assertTrue(cycle)
        self.assertEqual([m["pack"] for m in ordered], ["a", "b"])


class MergeTest(unittest.TestCase):
    def test_identities_are_the_union_with_admin_first(self):
        doc = sol.merge_identities([_member("a", {}, identities=[REP]), _member("b", {}, identities=[ADMIN, REP])])
        self.assertEqual([i["name"] for i in doc["identities"]], ["admin", "rep"])
        self.assertEqual(doc["targetUrlEnv"], "TARGET_API_URL")

    def test_the_same_name_with_another_role_refuses(self):
        other = dict(REP, role="MANAGER")
        with self.assertRaises(sol.SolutionDemoUnavailable) as ctx:
            sol.merge_identities([_member("a", {}, identities=[REP]), _member("b", {}, identities=[other])])
        self.assertIn("REP", str(ctx.exception))

    def test_two_names_on_one_key_variable_refuse(self):
        clash = {"name": "boss", "role": "ADMIN", "keyEnv": "DEMO_REP_KEY"}
        with self.assertRaises(sol.SolutionDemoUnavailable):
            sol.merge_identities([_member("a", {}, identities=[REP]), _member("b", {}, identities=[clash])])

    def test_members_that_read_the_url_from_different_variables_refuse(self):
        b = _member("b", {})
        b["ident"]["targetUrlEnv"] = "OTHER_URL"
        with self.assertRaises(sol.SolutionDemoUnavailable):
            sol.merge_identities([_member("a", {}), b])

    def test_providers_are_the_union_of_models_and_roles(self):
        a = {"providers": [{"name": "p", "base_url": "u", "models": [{"id": "m1", "roles": ["pool"]}]}], "defaults": {"temperature": 0}}
        b = {"providers": [{"name": "p", "base_url": "u", "models": [{"id": "m1", "roles": ["rows"]}, {"id": "m2"}]}], "defaults": {"temperature": 0}}
        merged = sol.merge_providers([_member("a", {}, providers=a), _member("b", {}, providers=b)])
        models = {m["id"]: m for m in merged["providers"][0]["models"]}
        self.assertEqual(sorted(models), ["m1", "m2"])
        self.assertEqual(models["m1"]["roles"], ["pool", "rows"])

    def test_a_keyless_provider_keeps_its_flag_and_gets_no_key_variable(self):
        kilo = {"providers": [{"name": "kilo", "base_url": "u", "keyless": True, "models": [{"id": "kilo-auto/free"}]},
                              {"name": "p", "base_url": "u", "api_key_env": "P_KEY", "models": [{"id": "m"}]}], "defaults": {"temperature": 0}}
        merged = sol.merge_providers([_member("a", {}, providers=kilo), _member("b", {}, providers=kilo)])
        by = {p["name"]: p for p in merged["providers"]}
        self.assertIs(by["kilo"]["keyless"], True)
        self.assertNotIn("api_key_env", by["kilo"])   # Mockuper refuses `api_key_env: null` ("falta api_key_env ... ou keyless: true")
        self.assertEqual(by["p"]["api_key_env"], "P_KEY")

    def test_a_model_that_disagrees_on_what_enters_a_cache_key_refuses(self):
        a = {"providers": [{"name": "p", "models": [{"id": "m", "reasoning_effort": "low"}]}]}
        b = {"providers": [{"name": "p", "models": [{"id": "m", "reasoning_effort": "high"}]}]}
        with self.assertRaises(sol.SolutionDemoUnavailable):
            sol.merge_providers([_member("a", {}, providers=a), _member("b", {}, providers=b)])

    def test_no_member_with_providers_gives_none(self):
        self.assertIsNone(sol.merge_providers([_member("a", {})]))

    def test_extra_excludes_are_what_the_others_exclude_or_map_plus_the_builtin_routes(self):
        a = _member("a", {}, mapped={"a__T": "/api/concepts/a_ts"}, excluded=[sol.FLOWS_GLOB, "/api/concepts/c_cs"])
        b = _member("b", {}, mapped={"b__T": "/api/concepts/b_ts"}, excluded=[sol.FLOWS_GLOB, "/api/concepts/a_ts"])
        extra = sol.extra_excludes([a, b], ["/api/concepts/identity_users"])
        self.assertEqual(extra["a"], ["/api/concepts/b_ts", "/api/concepts/identity_users"])
        self.assertEqual(extra["b"], ["/api/concepts/c_cs", "/api/concepts/identity_users"])

    def test_every_part_excludes_the_flows_glob_even_a_demo_drafted_before_the_draft_wrote_it(self):
        """back-office 2026-12-07 (Mockuper RETORNO_M19): cost-centers and time-clock had no `/api/v1/flows/*`, so the approvals flow of
        ANOTHER member became a table of their filtered schema, the classification prompt changed and `--cache-only` missed."""
        old = _member("cost-centers", {}, mapped={"cost-centers__T": "/api/concepts/cost_centers_ts"})            # drafted without the glob
        new = _member("approvals", {}, mapped={"approvals__T": "/api/concepts/approvals_ts"}, excluded=[sol.FLOWS_GLOB])
        extra = sol.extra_excludes([old, new], [])
        self.assertIn(sol.FLOWS_GLOB, extra["cost-centers"])
        self.assertNotIn(sol.FLOWS_GLOB, extra["approvals"])   # already excluded: not listed twice
        lone = sol.extra_excludes([_member("solo", {})], [])
        self.assertEqual(lone["solo"], [sol.FLOWS_GLOB])       # even a member nobody else touches: the sum has flows of its own

    def test_a_part_that_seeds_a_flow_route_keeps_it(self):
        seeds_flow = _member("odd", {}, mapped={"odd__Run": "/api/v1/flows/odd::Run/execute"})
        other = _member("plain", {})
        extra = sol.extra_excludes([seeds_flow, other], [])
        self.assertNotIn(sol.FLOWS_GLOB, extra["odd"])
        self.assertIn(sol.FLOWS_GLOB, extra["plain"])
        self.assertNotIn("/api/v1/flows/odd::Run/execute", extra["odd"])   # its own mapped route is never excluded from itself


@unittest.skipUnless(HAS_YAML, "PyYAML is not installed")
class FolderTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)

    def _solution(self, packs: list[str], **extra) -> Path:
        return _write_pack(self.root, "the-sol", concepts=False, extra={"packs": [{"pack": p, "version": "^1.0"} for p in packs], **extra})

    def _two_members(self):
        _write_pack(self.root, "mrp", demo={"yaml": _yaml_text({"contacts__Organization": "rows: 1"}, {"contacts__Organization": "/api/concepts/contacts_organizations"}, [])})
        _write_pack(self.root, "sales", demo={"yaml": _yaml_text({"contacts__Organization": "rows: 5"}, {"contacts__Organization": "/api/concepts/contacts_organizations"}, ["/api/concepts/contacts_address"])})
        _write_pack(self.root, "identity")   # a built-in: found by id, never given a demo
        return self._solution(["mrp", "sales", "identity"])

    def test_a_normal_pack_is_not_a_solution(self):
        folder = _write_pack(self.root, "plain")
        self.assertIsNone(sol.load_solution_demo(folder, _finder(self.root)))

    def test_a_demo_of_its_own_is_the_first_part_whatever_the_row_counts(self):
        _write_pack(self.root, "mrp", demo={"yaml": _yaml_text({"contacts__Organization": "rows: 50"}, {"contacts__Organization": "/api/concepts/contacts_organizations"}, [])})
        folder = self._solution(["mrp"])
        d = folder / "demo"
        (d / "cache").mkdir(parents=True)
        (d / "identities.json").write_text(json.dumps({"schemaVersion": "npdev-pack-demo.v1", "targetUrlEnv": "TARGET_API_URL", "identities": [ADMIN]}), encoding="utf-8")
        (d / "mockuper.yaml").write_text(_yaml_text({"contacts__Organization": "rows: 2"}, {"contacts__Organization": "/api/concepts/contacts_organizations"}, []), encoding="utf-8")
        (d / "cache" / "k-own.json").write_text("{}", encoding="utf-8")
        demo = sol.load_solution_demo(folder, _finder(self.root))
        self.assertEqual([m["pack"] for m in demo["solution"]["members"]], ["the-sol", "mrp"])
        self.assertEqual(demo["solution"]["ownLayer"], "the-sol")

    def test_a_demo_of_its_own_that_is_unsound_makes_the_rung_unavailable(self):
        _write_pack(self.root, "mrp", demo={"yaml": _yaml_text({}, {}, [])})
        folder = self._solution(["mrp"])
        (folder / "demo").mkdir()
        with self.assertRaises(sol.SolutionDemoUnavailable) as ctx:
            sol.load_solution_demo(folder, _finder(self.root))
        self.assertIn("own demo/", str(ctx.exception))

    def test_a_solution_without_a_demo_of_its_own_has_no_layer(self):
        demo = sol.load_solution_demo(self._two_members(), _finder(self.root))
        self.assertIsNone(demo["solution"]["ownLayer"])

    def test_statuses_of_the_members(self):
        _write_pack(self.root, "has", demo={"yaml": _yaml_text({}, {}, [])})
        _write_pack(self.root, "free", concepts=False)
        _write_pack(self.root, "lacking")
        _write_pack(self.root, "identity")
        pack_json = self._solution(["has", "free", "lacking", "identity"]) / "pack.json"
        by = {e["pack"]: e["status"] for e in sol.resolve_members(json.loads(pack_json.read_text(encoding="utf-8")), _finder(self.root))}
        self.assertEqual(by, {"has": "has-demo", "free": "concept-free", "lacking": "needs-demo", "identity": "builtin"})

    def test_a_member_that_needs_a_demo_and_has_none_makes_the_rung_unavailable(self):
        _write_pack(self.root, "lacking")
        _write_pack(self.root, "has", demo={"yaml": _yaml_text({}, {}, [])})
        with self.assertRaises(sol.SolutionDemoUnavailable) as ctx:
            sol.load_solution_demo(self._solution(["has", "lacking"]), _finder(self.root))
        self.assertIn("lacking@1.0.0", str(ctx.exception))

    def test_a_member_nobody_can_find_makes_the_rung_unavailable(self):
        with self.assertRaises(sol.SolutionDemoUnavailable):
            sol.load_solution_demo(self._solution(["ghost"]), _finder(self.root))

    def test_two_members_with_one_cache_name_and_different_bytes_refuse(self):
        _write_pack(self.root, "a", demo={"yaml": _yaml_text({}, {}, []), "cache": {"same.json": '{"x": 1}'}})
        _write_pack(self.root, "b", demo={"yaml": _yaml_text({}, {}, []), "cache": {"same.json": '{"x": 2}'}})
        with self.assertRaises(sol.SolutionDemoUnavailable) as ctx:
            sol.load_solution_demo(self._solution(["a", "b"]), _finder(self.root))
        self.assertIn("same.json", str(ctx.exception))

    def test_load_gives_the_populate_demo_shape_with_the_members_in_owner_order(self):
        demo = sol.load_solution_demo(self._two_members(), _finder(self.root))
        self.assertEqual([m["pack"] for m in demo["solution"]["members"]], ["sales", "mrp"])
        self.assertEqual(demo["solution"]["builtin"], ["identity"])
        self.assertEqual(demo["targetUrlEnv"], "TARGET_API_URL")
        self.assertEqual([i["name"] for i in demo["identities"]], ["admin"])

    def test_prepare_writes_one_yaml_per_member_with_the_others_routes_excluded(self):
        import yaml
        demo = sol.load_solution_demo(self._two_members(), _finder(self.root))
        docs = {"paths": {"/api/concepts/identity_users": {"post": {}}, "/api/concepts/identity_users/{id}": {"post": {}},
                          "/api/concepts/identity_users/batch": {"post": {}}, "/api/concepts/other_things": {"post": {}}}}
        ran = sol.prepare(demo, docs, self.root / "run")
        self.assertEqual([p.name for p in ran["configs"]], ["01-sales.yaml", "02-mrp.yaml"])
        first = yaml.safe_load(ran["configs"][0].read_text(encoding="utf-8"))
        self.assertIn("/api/concepts/identity_users", first["openapi"]["exclude_paths"])
        self.assertNotIn("/api/concepts/identity_users/{id}", first["openapi"]["exclude_paths"])
        self.assertNotIn("/api/concepts/other_things", first["openapi"]["exclude_paths"])   # no member names it: the sum's doc is left alone
        self.assertIn(sol.FLOWS_GLOB, first["openapi"]["exclude_paths"])
        self.assertEqual(first["tables"]["contacts__Organization"]["rows"], 5)   # everything else of the member is untouched
        second = yaml.safe_load(ran["configs"][1].read_text(encoding="utf-8"))
        self.assertIn("/api/concepts/contacts_address", second["openapi"]["exclude_paths"])   # sales excluded it, mrp's own doc never had it

    def test_the_workshops_own_probe_route_is_excluded_from_every_member_only_when_the_app_has_it(self):
        import yaml
        demo = sol.load_solution_demo(self._two_members(), _finder(self.root))
        with_probe = sol.prepare(demo, {"paths": {"/api/concepts/probes": {"post": {}}}}, self.root / "with")
        without = sol.prepare(demo, {"paths": {}}, self.root / "without")
        for path in with_probe["configs"]:
            self.assertIn("/api/concepts/probes", yaml.safe_load(path.read_text(encoding="utf-8"))["openapi"]["exclude_paths"])
        for path in without["configs"]:
            self.assertNotIn("/api/concepts/probes", yaml.safe_load(path.read_text(encoding="utf-8"))["openapi"]["exclude_paths"])

    def test_prepare_merges_the_cache_and_returns_what_populate_needs(self):
        demo = sol.load_solution_demo(self._two_members(), _finder(self.root))
        ran = sol.prepare(demo, {"paths": {}}, self.root / "run")
        self.assertEqual(sorted(p.name for p in ran["cacheDir"].glob("*.json")), ["k-mrp.json", "k-sales.json"])
        self.assertIsNone(ran["providers"])
        summary = json.loads((self.root / "run" / sol.SUMMARY_FILE).read_text(encoding="utf-8"))
        self.assertEqual(summary["mergedCacheEntries"], 2)
        self.assertEqual([m["pack"] for m in summary["members"]], ["sales", "mrp"])

    def _populate(self, demo):
        import npdev_pack_populate as pop
        calls = []

        def runner(args, env, cwd, timeout):
            calls.append(args)
            return 0, "", ""   # a Mockuper that answers and leaves no run folder: the verdict is not what is under test, the command line is
        keys = {"workshop-reader": "r" * 12, "demo-admin": "a" * 12}
        result = pop.populate(demo, self.root / "run", "http://127.0.0.1:18080", keys, fetch=lambda base, key: b'{"paths": {}}',
                              count=lambda base, key, path: None, runner=runner, environ={"NPDEV_MOCKUPER_CMD": "mockuper"})
        return result, calls

    def test_populate_replays_every_member_with_one_c_each_in_owner_order(self):
        demo = sol.load_solution_demo(self._two_members(), _finder(self.root))
        result, calls = self._populate(demo)
        args = calls[0]
        self.assertEqual([Path(args[i + 1]).name for i, a in enumerate(args) if a == "-c"], ["01-sales.yaml", "02-mrp.yaml"])
        self.assertEqual(Path(args[args.index("--cache-dir") + 1]), self.root / "run" / "populate" / "solution" / "cache")
        self.assertNotIn("--providers", args)
        self.assertTrue((self.root / "run" / "populate" / "solution" / sol.SUMMARY_FILE).is_file())
        self.assertEqual(result["result"], "skipped")   # Mockuper left no run folder

    def test_populate_passes_the_merged_providers_when_the_members_exported_some(self):
        providers = {"providers": [{"name": "p", "models": [{"id": "m"}]}], "defaults": {"temperature": 0}}
        _write_pack(self.root, "a", demo={"yaml": _yaml_text({}, {}, []), "providers": providers})
        _result, calls = self._populate(sol.load_solution_demo(self._solution(["a"]), _finder(self.root)))
        args = calls[0]
        self.assertEqual(Path(args[args.index("--providers") + 1]).name, sol.MERGED_PROVIDERS)

    def test_populate_of_a_pack_with_one_demo_still_sends_exactly_one_c(self):
        import npdev_pack_populate as pop
        folder = _write_pack(self.root, "plain", demo={"yaml": _yaml_text({}, {}, [])})
        demo = pop.load_demo(folder)
        _result, calls = self._populate(demo)
        args = calls[0]
        self.assertEqual(args.count("-c"), 1)
        self.assertNotIn("--providers", args)
        self.assertEqual(Path(args[args.index("--cache-dir") + 1]), folder / "demo" / "cache")

    def test_prepare_writes_the_merged_providers_next_to_the_cache(self):
        providers = {"providers": [{"name": "p", "models": [{"id": "m"}]}], "defaults": {"temperature": 0}}
        _write_pack(self.root, "a", demo={"yaml": _yaml_text({}, {}, []), "providers": providers})
        ran = sol.prepare(sol.load_solution_demo(self._solution(["a"]), _finder(self.root)), {"paths": {}}, self.root / "run")
        self.assertTrue(ran["providers"].is_file())
        self.assertIn("m", ran["providers"].read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
