"""What the relay adds to an answer by itself (npdev_relay_complete): the packs the imported ones need, the pack roles the
app declares under the same name, and accounts for a new app whose records belong to a person.

No network and no Gradle: the pack catalog is a fixture and the CLI's pack update and validator are stubs."""
from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
sys.path.insert(0, str(HERE))

import npdev_cli  # noqa: E402
import npdev_relay_apply as apply_mod  # noqa: E402
import npdev_relay_complete as complete  # noqa: E402
import npdev_relay_engine as engine  # noqa: E402
import npdev_relay_files as files_mod  # noqa: E402
from test_relay_engine import SEED_MODEL, EngineCase, answer  # noqa: E402


def coord(pack: str) -> str:
    return f"git+https://github.com/MarceloGiazzon/NPR.git//packs/{pack}@{pack}-1.0.0"


def entry(pack: str, needs=(), roles=()) -> dict:
    return {"pack": pack, "version": "1.0.0", "description": pack, "from": coord(pack),
            **({"needs": list(needs)} if needs else {}), **({"roles": list(roles)} if roles else {})}


CATALOG = {"packs": [
    entry("leave", ["person"], ["employee", "manager"]),
    entry("person"),
    entry("sales", ["products"], ["salesRep"]),
    entry("products", ["contacts"]),
    entry("contacts"),
    entry("broken", ["nowhere"]),
]}


def model(*packs: str, roles=(), bindings=None) -> dict:
    out = {"schemaVersion": "1.0", "namespace": "t", "packs": [{"from": coord(p)} for p in packs]}
    if roles:
        out["roles"] = [{"name": r} for r in roles]
    if bindings:
        out["provides"] = {"roleBindings": dict(bindings)}
    return out


def ids(value: dict) -> list:
    return [p["from"].rsplit("/", 1)[-1].split("@")[0] for p in value["packs"] if "from" in p]


def codes(findings: list, code: str) -> list:
    return [f["detail"] for f in findings if f["code"] == code]


class CompletePacksTests(unittest.TestCase):
    def test_a_missing_need_is_added_with_the_catalog_address(self):
        before = model("leave")
        out, findings = complete.complete_packs(before, CATALOG)
        self.assertEqual(out["packs"], [{"from": coord("leave")}, {"from": coord("person")}])
        self.assertEqual(codes(findings, "pack-added"), [{"pack": "person", "neededBy": "leave"}])
        self.assertEqual(ids(before), ["leave"], "the answer's own model is not changed in place")

    def test_two_levels_of_need_come_dependencies_first(self):
        out, findings = complete.complete_packs(model("sales"), CATALOG)
        self.assertEqual(ids(out), ["sales", "contacts", "products"])
        self.assertEqual(codes(findings, "pack-added"),
                         [{"pack": "contacts", "neededBy": "products"}, {"pack": "products", "neededBy": "sales"}])

    def test_a_need_already_listed_is_not_repeated(self):
        before = model("person", "leave")
        out, findings = complete.complete_packs(before, CATALOG)
        self.assertEqual(ids(out), ["person", "leave"])
        self.assertEqual(codes(findings, "pack-added"), [])

    def test_a_pack_the_catalog_does_not_know_is_left_as_sent(self):
        for packs in (["ghost"], ["broken"]):
            with self.subTest(packs):
                before = model(*packs)
                out, findings = complete.complete_packs(before, CATALOG)
                self.assertIs(out, before)
                self.assertEqual(findings, [])

    def test_a_pack_role_takes_the_app_role_of_the_same_name(self):
        out, findings = complete.complete_packs(model("leave", "person", roles=["Employee", "Manager"]), CATALOG)
        self.assertEqual(out["provides"]["roleBindings"], {"employee": "Employee", "manager": "Manager"})
        self.assertEqual(codes(findings, "pack-role-bound")[0], {"pack": "leave", "role": "employee", "appRole": "Employee"})

    def test_a_role_with_no_namesake_stays_unbound_and_no_administrator_is_picked(self):
        before = model("leave", "person", roles=["ADMIN", "Boss"])
        out, findings = complete.complete_packs(before, CATALOG)
        self.assertIs(out, before)
        self.assertEqual(codes(findings, "pack-role-unbound"),
                         [{"pack": "leave", "role": "employee"}, {"pack": "leave", "role": "manager"}])
        self.assertNotIn("ADMIN", json.dumps(findings))

    def test_a_binding_the_answer_already_has_is_kept(self):
        before = model("leave", "person", roles=["Employee", "Chief"], bindings={"employee": "Chief", "manager": "Chief"})
        out, findings = complete.complete_packs(before, CATALOG)
        self.assertIs(out, before)
        self.assertEqual(findings, [])


class EngineCompletionTests(EngineCase):
    """The grooming answer of the external AI test, round 2 shape: only `leave` and `products`, roles by the same name."""

    def setUp(self):
        super().setUp()
        patcher = mock.patch.object(engine, "_catalog_for_completion", return_value=CATALOG)
        patcher.start()
        self.addCleanup(patcher.stop)

        def writes_lock(args):
            packs = {p: {"from": coord(p), "resolvedVersion": "1.0.0", "digest": "sha256:aa", "sourcePath": "x"}
                     for p in ("leave", "person", "products", "contacts")}
            (Path(args.model).parent / "npdev.lock").write_text(
                json.dumps({"schemaVersion": "npdev-lock.v1", "packs": packs}), encoding="utf-8")
            return 0

        update = mock.patch.object(npdev_cli, "run_pack_update", side_effect=writes_lock)
        update.start()
        self.addCleanup(update.stop)

    def send(self, packs, roles=("Employee", "Manager"), **start):
        value = json.loads(SEED_MODEL)
        value["roles"] = [{"name": r} for r in roles]
        value["packs"] = [{"from": coord(p)} for p in packs]
        code = self.start(**start)["code"]
        return code, engine.ingest(code, answer(code, 1, json.dumps(value)), source="paste")

    def answered_model(self, result: dict) -> dict:
        return json.loads(next(f["content"] for f in result["files"] if f["path"] == "model.json"))

    def test_the_answer_is_completed_and_the_person_sees_what_was_added(self):
        _, result = self.send(["leave", "products"])
        self.assertEqual(result["outcome"], "READY", result.get("errorLines"))
        self.assertEqual(ids(self.answered_model(result)), ["leave", "products", "person", "contacts"])
        sentences = result["preview"]["sentences"]
        self.assertIn("NPDev also added the pack person, because leave needs it.", sentences)
        self.assertIn("NPDev also added the pack contacts, because products needs it.", sentences)
        warning = next(w for w in result["preview"]["warnings"] if w["code"] == "PACK_ROLE_BOUND:leave:manager")
        self.assertEqual(warning["text"], "People with your role Manager get what the pack leave gives its role manager.")
        self.assertFalse(warning["needsConfirmation"])

    def test_the_additions_are_said_in_the_persons_language(self):
        _, result = self.send(["leave"], language="pt-BR")
        self.assertIn("O NPDev também incluiu o pacote person, porque leave precisa dele.", result["preview"]["sentences"])

    def test_an_error_about_an_added_packs_records_says_why_the_pack_is_there(self):
        self.validation_mock.return_value = {"status": "failed", "diagnostics": [{
            "severity": "error", "path": "concepts[contacts::Person]",
            "message": "Concept contacts::Person has no read/write rule and roles exist"}]}
        _, result = self.send(["products"])
        self.assertEqual(result["outcome"], "NEEDS_FIX")
        self.assertIn("NPDev added the pack(s) contacts (because products needs it)", result["errorLines"][-1])

    def test_a_refused_unbound_role_asks_which_of_the_persons_roles_it_is(self):
        self.validation_mock.return_value = {"status": "failed", "diagnostics": [{
            "severity": "error", "path": "packs", "message": "pack 'leave' uses role('manager') but the model "
            "does not declare in provides.roleBindings which role that is"}]}
        _, result = self.send(["leave"], roles=("ADMIN", "Boss"))
        self.assertEqual(result["outcome"], "NEEDS_FIX")
        question = result["errorLines"][-1]
        self.assertIn("leave: employee, manager", question)
        self.assertIn("NPDev does not pick an administrator", question)
        self.assertNotIn("roleBindings", self.answered_model(result).get("provides", {}))


class AccountsTests(EngineCase):
    def send(self, value: dict, **start):
        code = self.start(**start)["code"]
        return code, engine.ingest(code, answer(code, 1, json.dumps(value)), source="paste")

    @staticmethod
    def mine() -> dict:
        value = json.loads(SEED_MODEL)
        value["queries"] = [{"name": "MyCustomers", "concept": value["concepts"][0]["name"], "where": "name == $user.id"}]
        return value

    def test_a_new_app_whose_records_belong_to_a_person_signs_people_in_with_accounts(self):
        code, result = self.send(self.mine())
        self.assertEqual(result["outcome"], "READY", result.get("errorLines"))
        answered = json.loads(next(f["content"] for f in result["files"] if f["path"] == "model.json"))
        self.assertIn({"$ref": "packs/identity/pack.json", "as": "identity"}, answered["packs"])
        identity = (npdev_cli.repo_root() / "NPDevContract" / "packs" / "identity" / "pack.json").read_text(encoding="utf-8")
        self.assertEqual(files_mod.answer_files(result)[0], {complete.IDENTITY_FILE: identity})
        self.assertIn("People sign in to this app with a username and a password.", result["preview"]["sentences"])

        out = apply_mod.apply_round(engine.load_session(code), 1, [], parent_dir=self.dir / "apps")
        self.assertTrue(out["ok"], out)
        app = Path(out["appDir"])
        self.assertEqual(json.loads((app / "config.json").read_text(encoding="utf-8"))["defaults"]["auth.mode"], "jwt")
        self.assertEqual((app / "packs" / "identity" / "pack.json").read_text(encoding="utf-8"), identity)
        self.assertEqual(out["authMode"], "jwt")

    def test_a_pack_that_keeps_records_per_person_asks_for_accounts_too(self):
        value = json.loads(SEED_MODEL)
        value["packs"] = [{"from": coord("leave")}]
        out, identity, findings = complete.sign_in(value, [], CATALOG, npdev_cli.repo_root())
        self.assertIsNotNone(identity)
        self.assertEqual([f["code"] for f in findings], [complete.ACCOUNTS_CODE])

    def test_an_app_with_nothing_per_person_keeps_signing_in_as_before(self):
        code, result = self.send(json.loads(SEED_MODEL))
        self.assertEqual(result["outcome"], "READY", result.get("errorLines"))
        self.assertEqual(files_mod.answer_files(result)[0], {})
        self.assertNotIn(complete.ACCOUNTS_CODE, [f["code"] for f in result["findings"]])
        out = apply_mod.apply_round(engine.load_session(code), 1, [], parent_dir=self.dir / "apps")
        self.assertTrue(out["ok"], out)
        config = json.loads((Path(out["appDir"]) / "config.json").read_text(encoding="utf-8"))
        self.assertNotIn("auth.mode", config.get("defaults", {}))
        self.assertNotIn("authMode", out)

    def test_an_identity_pack_the_answer_already_imports_is_not_added_twice(self):
        value = self.mine()
        value["packs"] = [{"from": coord("identity")}]
        out, identity, findings = complete.sign_in(value, [], None, npdev_cli.repo_root())
        self.assertIs(out, value)
        self.assertIsNone(identity)
        self.assertEqual([f["code"] for f in findings], [complete.ACCOUNTS_CODE])


if __name__ == "__main__":
    unittest.main()
