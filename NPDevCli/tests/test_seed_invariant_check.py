"""scripts/ai/seed_invariant_check.py: the offline check that finds a seed's HTTP 422s (invariant_failed, schema_validation,
bond_target_not_found) from the request bodies a replay WOULD send. Every finding has a positive control (a body that must be flagged) beside the
negative one (a body that must not), the pack loader keeps the highest version and the inheritance through `specializes`, and `main` runs end to end
over a fake dry run (no Mockuper, no workshop of the owner's)."""
import importlib.util
import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

SCRIPT = Path(__file__).resolve().parents[2] / "scripts" / "ai" / "seed_invariant_check.py"
spec = importlib.util.spec_from_file_location("seed_invariant_check", SCRIPT)
check = importlib.util.module_from_spec(spec)
sys.modules["seed_invariant_check"] = check
spec.loader.exec_module(check)


def pack(name, concepts):
    return {"pack": name, "concepts": concepts}


PACKS = {
    "delivery": pack("delivery", [{
        "name": "DeliveryOrder",
        "fields": [{"name": "courierId", "type": "reference", "reference": {"target": "people::Courier"}}],
        "invariants": [{"name": "CourierRequiredOnceAssigned", "expr": "status != 'ASSIGNED' || courierId != null"}],
    }]),
    "food-delivery": pack("food-delivery", [{
        "name": "FoodOrder", "specializes": "delivery::DeliveryOrder",
        "fields": [{"name": "merchantId", "type": "reference", "reference": {"target": "FoodOrder"}}],
        "invariants": [{"name": "TotalCoversItems", "expr": "orderTotal >= itemsTotal"}],
    }]),
}
INVARIANTS = check.load_invariants(PACKS)
REFS = check.load_refs(PACKS)
SCHEMAS = {"food-delivery__FoodOrder": {"properties": {
    "orderDate": {"type": "string", "format": "date-time"},
    "dueOn": {"type": "string", "format": "date"},
    "status": {"type": "string", "enum": ["PENDING", "ASSIGNED"]},
    "note": {"type": "string", "maxLength": 5},
    "orderTotal": {"type": "number", "minimum": 0.0}}}}
TABLE = "food-delivery__FoodOrder"


def request(body, method="POST", who=None):
    return {"table": TABLE, "method": method, "body": body, "as": who}


class Translate(unittest.TestCase):
    def test_the_pack_expression_language_becomes_python(self):
        self.assertEqual(check.translate("a != null && b == true || !c"), "a != None  and  b == True  or   not c")
        self.assertEqual(check.translate("x != 'A'"), "x != 'A'")
        self.assertIn("!=", check.translate("a != b"), "`!=` is not a negation")


class Packs(unittest.TestCase):
    def test_a_specialised_concept_inherits_the_parent_invariants_and_references(self):
        names = [n for n, _ in INVARIANTS[TABLE]]
        self.assertEqual(names, ["TotalCoversItems", "CourierRequiredOnceAssigned"], "own first, then the parent's")
        self.assertEqual(REFS[TABLE], {"merchantId": "food-delivery", "courierId": "people"}, "a bare target is the pack's own concept")
        self.assertEqual([n for n, _ in INVARIANTS["delivery__DeliveryOrder"]], ["CourierRequiredOnceAssigned"], "the parent stays as it was")

    def test_the_highest_version_of_a_pack_wins_by_number_not_by_text(self):
        with tempfile.TemporaryDirectory() as tmp:
            for version, marker in (("1.0.2", "old"), ("1.0.10", "new")):
                folder = Path(tmp) / "packs" / "ops" / "p" / version
                folder.mkdir(parents=True)
                (folder / "pack.json").write_text(json.dumps({"pack": "p", "marker": marker, "concepts": []}), encoding="utf-8")
            self.assertEqual(check.load_packs(Path(tmp))["p"]["marker"], "new")


class Analyse(unittest.TestCase):
    def run_check(self, *requests):
        return check.analyse(list(requests), INVARIANTS, REFS, SCHEMAS)

    def test_a_violated_invariant_is_found_and_a_good_body_is_not(self):
        good = {"status": "ASSIGNED", "courierId": "c1", "itemsTotal": 10, "orderTotal": 12}
        bad = {"status": "ASSIGNED", "courierId": None, "itemsTotal": 10, "orderTotal": 5}
        self.assertFalse(self.run_check(request(good))["bad"], "negative control")
        found = self.run_check(request(good), request(bad), request(bad, "PUT"))
        self.assertEqual(sorted(name for _, name in found["bad"]), ["CourierRequiredOnceAssigned", "TotalCoversItems"])
        self.assertEqual(found["bad"][(TABLE, "TotalCoversItems")], 2)
        self.assertEqual(found["seen"][(TABLE, "TotalCoversItems")], 3)

    def test_an_expression_that_cannot_be_evaluated_is_counted_not_called_a_violation(self):
        packs = {"p": pack("p", [{"name": "C", "invariants": [{"name": "Calls", "expr": "name.isEmpty()"}]}])}
        found = check.analyse([{"table": "p__C", "method": "POST", "body": {"name": "x"}}], check.load_invariants(packs), {}, {})
        self.assertEqual(dict(found["skipped"]), {("p__C", "Calls"): 1})
        self.assertFalse(found["bad"])

    def test_the_schema_problems_the_server_would_answer_422_to(self):
        ok = {"orderDate": "2026-09-21T10:30:00", "dueOn": "2026-09-21", "status": "PENDING", "note": "short", "orderTotal": 1.5}
        self.assertFalse(self.run_check(request(ok))["shape"], "negative control")
        for field, value, words in (("orderDate", "2026-09-21", "ISO datetime"), ("dueOn", "21/09/2026", "ISO date"), ("status", "LOST", "enum"),
                                    ("note", "far too long", "maxLength"), ("orderTotal", -1, "minimum")):
            with self.subTest(field=field):
                found = self.run_check(request({**ok, field: value}))["shape"]
                self.assertEqual(len(found), 1)
                (table, name, why), = found
                self.assertEqual((table, name), (TABLE, field))
                self.assertIn(words, why)

    def test_a_non_admin_post_that_fills_another_packs_reference_is_a_bond_scope_suspect(self):
        body = {"courierId": "c1", "merchantId": "m1"}
        self.assertFalse(self.run_check(request(body, who="admin"))["bond"], "admin reads every bond")
        self.assertFalse(self.run_check(request(body, "PUT", who="customer-3"))["bond"], "only the POST creates the link")
        self.assertFalse(self.run_check(request({"merchantId": "m1"}, who="customer-3"))["bond"], "a reference inside the pack is not cross-pack")
        found = self.run_check(request(body, who="customer-3"))["bond"]
        self.assertEqual(dict(found), {(TABLE, "courierId", "people", "customer-3"): 1})

    def test_a_non_object_body_is_ignored(self):
        self.assertFalse(self.run_check({"table": TABLE, "method": "DELETE", "body": None})["seen"])


class Main(unittest.TestCase):
    def workshop(self, bodies):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        folder = root / "packs" / "ops" / "food-delivery" / "1.0.0"
        folder.mkdir(parents=True)
        (folder / "pack.json").write_text(json.dumps(PACKS["food-delivery"]), encoding="utf-8")
        parent = root / "packs" / "ops" / "delivery" / "1.0.0"
        parent.mkdir(parents=True)
        (parent / "pack.json").write_text(json.dumps(PACKS["delivery"]), encoding="utf-8")
        work = root / "seed-work" / "app-x"
        work.mkdir(parents=True)
        (work / "api-docs.json").write_text(json.dumps({"components": {"schemas": SCHEMAS}}), encoding="utf-8")
        requests = root / "requests.jsonl"
        requests.write_text("\n".join(json.dumps(request(b)) for b in bodies), encoding="utf-8")
        scratch = root / "scratch"
        scratch.mkdir()
        fake = mock.Mock(returncode=0, stderr="", stdout="")
        return root, mock.patch.object(check, "dry_run", return_value=(requests, scratch, fake))

    def run_main(self, bodies, capture):
        root, patched = self.workshop(bodies)
        with patched, mock.patch("sys.stdout", capture):
            return check.main(["app-x", "--root", str(root)])

    def test_exit_0_when_nothing_is_wrong_and_1_when_something_is(self):
        import io
        clean = io.StringIO()
        self.assertEqual(self.run_main([{"status": "PENDING", "itemsTotal": 1, "orderTotal": 2}], clean), 0)
        self.assertIn("0 violated, 0 bond-scope suspect(s), 0 schema problem(s)", clean.getvalue())
        broken = io.StringIO()
        self.assertEqual(self.run_main([{"status": "PENDING", "itemsTotal": 5, "orderTotal": 2, "orderDate": "2026-09-21"}], broken), 1)
        self.assertIn("VIOLATED food-delivery__FoodOrder.TotalCoversItems", broken.getvalue())
        self.assertIn("SCHEMA food-delivery__FoodOrder.orderDate", broken.getvalue())

    def test_exit_2_when_the_dry_run_left_no_requests(self):
        import io
        with tempfile.TemporaryDirectory() as tmp:
            fake = mock.Mock(returncode=4, stderr="resposta nao esta no cache", stdout="")
            capture = io.StringIO()
            with mock.patch.object(check, "dry_run", return_value=(None, Path(tmp) / "none", fake)), mock.patch("sys.stdout", capture):
                self.assertEqual(check.main(["app-x", "--root", tmp]), 2)
            self.assertIn("DRY RUN FAILED exit 4", capture.getvalue())


if __name__ == "__main__":
    unittest.main()
