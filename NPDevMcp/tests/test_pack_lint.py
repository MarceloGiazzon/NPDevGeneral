"""Tests for NPDevMcp/pack_lint.py -- the static lint the validation service appends to every report.

Each case is a defect that really shipped in a browser-AI pack (wave 1, 2026-11-12).
Run with:  python -m unittest NPDevMcp.tests.test_pack_lint -v
Portable-tooling note: no drive-letter-looking literal in this file.
"""

from __future__ import annotations

import copy
import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import pack_lint  # noqa: E402
import validation_service as vs  # noqa: E402
from test_validation_service import FakeValidator, _Served, _model, _service  # noqa: E402

REP = "$user.roles.contains('ADMIN') || $user.roles.contains(role('salesManager'))"


def _field(name, type_="string", **extra):
    return {"name": name, "type": type_, **extra}


def _codes(model):
    return [d["code"] for d in pack_lint.lint_model(model)]


class DeleteRuleTest(unittest.TestCase):
    """REG-364: access.delete is judged on the stored row, so the own-record 'owner == null' rule does not apply to it."""

    def test_delete_rule_needs_no_blank_owner_alternative(self):
        model = {"concepts": [{"name": "Lead", "fields": [_field("ownerId")],
                               "access": {"write": "true", "delete": "ownerId == $user.id && status != 'POSTED'"}}]}
        self.assertEqual([], _codes(model))

    def _model(self, on_delete, child_access):
        return {"concepts": [
            {"name": "Entry", "fields": [_field("status")]},
            {"name": "Line", "access": child_access,
             "fields": [_field("entryId", "reference", reference={"target": "Entry", "onDelete": on_delete})]}]}

    def test_cascade_under_a_delete_rule_warns_naming_both_concepts(self):
        found = pack_lint.lint_model(self._model("cascade", {"delete": "$user.roles.contains('ADMIN')"}))
        cascade = [d for d in found if d["code"] == "LINT_CASCADE_BYPASSES_RULE"]
        self.assertEqual(1, len(cascade), found)
        self.assertEqual("warning", cascade[0]["severity"])
        self.assertIn("Line", cascade[0]["message"])
        self.assertIn("Entry", cascade[0]["message"])

    def test_cascade_under_a_parent_field_write_rule_warns_too(self):
        found = pack_lint.lint_model(self._model("cascade", {"write": "parentField('entryId', 'status') == 'DRAFT'"}))
        self.assertIn("LINT_CASCADE_BYPASSES_RULE", [d["code"] for d in found])

    def test_restrict_and_unruled_children_stay_quiet(self):
        self.assertNotIn("LINT_CASCADE_BYPASSES_RULE",
                         _codes(self._model("restrict", {"delete": "$user.roles.contains('ADMIN')"})))
        self.assertNotIn("LINT_CASCADE_BYPASSES_RULE", _codes(self._model("cascade", {"write": "true"})))

    def test_a_parent_with_its_own_delete_rule_stays_quiet(self):
        model = self._model("cascade", {"write": "parentField('entryId', 'status') == 'DRAFT'"})
        model["concepts"][0]["access"] = {"delete": "$user.roles.contains('ADMIN') || status == 'DRAFT'"}
        self.assertNotIn("LINT_CASCADE_BYPASSES_RULE", _codes(model))


class OwnerWriteTest(unittest.TestCase):
    OWN = REP + " || $user.roles.contains(role('salesRep')) && ownerId == $user.id"

    def _lead(self, write, *fields, **concept):
        return {"concepts": [{"name": "Lead", "fields": list(fields) or [_field("ownerId")],
                              "access": {"read": REP, "write": write}, **concept}]}

    def test_an_owner_that_nothing_fills_is_a_warning(self):
        found = pack_lint.lint_model(self._lead(self.OWN))
        self.assertEqual(["LINT_OWNER_WRITE_NO_BLANK"], [d["code"] for d in found])
        self.assertEqual("warning", found[0]["severity"])
        self.assertEqual("/concepts/Lead/access/write", found[0]["path"])
        self.assertIn("ownerId defaultExpression $user.id", found[0]["suggestedFix"])

    def test_a_default_that_is_the_caller_or_the_parents_is_clean(self):
        for default in ("$user.id", "$user.actorId", "coalesce($user.id, 'x')", "parentField('dealId', 'ownerId')"):
            self.assertEqual([], _codes(self._lead(self.OWN, _field("ownerId", defaultExpression=default))), default)

    def test_a_default_that_is_somebody_else_still_warns(self):
        for extra in ({"default": "system"}, {"defaultExpression": "'system'"}, {"defaultExpression": "$user.tenantId"},
                      {"default": "system", "defaultExpression": "$user.id"}, {"defaultExpression": 5}):
            self.assertEqual(["LINT_OWNER_WRITE_NO_BLANK"], _codes(self._lead(self.OWN, _field("ownerId", **extra))), extra)

    def test_write_rule_admitting_a_blank_owner_is_clean(self):
        write = REP + " || role('r') && ownerId == $user.id || role('r') && ownerId == null"
        self.assertEqual([], _codes(self._lead(write)))

    def test_an_assignee_beside_an_owner_a_create_can_leave_blank_is_clean(self):
        write = "role('courier') && courierId == $user.id || role('customer') && customerId == $user.id"
        customer = _field("customerId", defaultExpression="$user.id")
        self.assertEqual([], _codes(self._lead(write, _field("courierId"), customer)))
        self.assertEqual([], _codes(self._lead(write + " || role('customer') && customerId == null",
                                               _field("courierId"), _field("customerId"))))

    def test_one_diagnostic_per_owner_field(self):
        write = "role('a') && ownerId == $user.id || role('b') && ownerId == $user.id || role('c') && agentId == $user.id"
        self.assertEqual(2, _codes(self._lead(write)).count("LINT_OWNER_WRITE_NO_BLANK"))

    def test_an_inherited_owner_is_not_guessed_at(self):
        self.assertEqual([], _codes(self._lead(self.OWN, _field("title"), specializes="base::Lead")))
        self.assertEqual(["LINT_OWNER_WRITE_NO_BLANK"],
                         _codes(self._lead(self.OWN, _field("ownerId"), specializes="base::Lead")))


class ChildTest(unittest.TestCase):
    def _model(self, child_read):
        return {"concepts": [
            {"name": "Document", "fields": [_field("confidential", "boolean")],
             "access": {"read": REP + " || role('viewer') && confidential == false"}},
            {"name": "Version", "fields": [_field("documentId", "reference", reference={"target": "Document"})],
             "access": {"read": child_read}}]}

    def test_child_without_row_restriction_is_flagged(self):
        found = pack_lint.lint_model(self._model(REP + " || role('viewer')"))
        self.assertEqual(["LINT_CHILD_LESS_RESTRICTED"], [d["code"] for d in found])
        self.assertEqual("warning", found[0]["severity"])
        self.assertEqual("/concepts/Version/access/read", found[0]["path"])

    def test_child_with_its_own_row_restriction_is_clean(self):
        self.assertEqual([], _codes(self._model(REP + " || role('viewer') && confidential == false")))

    def test_unrestricted_parent_does_not_demand_anything_of_children(self):
        model = self._model("x")
        model["concepts"][0]["access"]["read"] = REP
        self.assertEqual([], _codes(model))


class ChildReadersTest(unittest.TestCase):
    STAFF = "$user.roles.contains('agent')"

    def _codes_for(self, child_read):
        parent = "$user.roles.contains('ADMIN') || " + self.STAFF + " || $user.roles.contains('client') && ownerId == $user.id"
        return _codes({"concepts": [
            {"name": "Ticket", "access": {"read": parent}},
            {"name": "Comment", "access": {"read": child_read},
             "fields": [_field("ticketId", "reference", reference={"target": "Ticket"})]}]})

    def test_a_child_read_only_by_roles_that_read_every_parent_row_is_clean(self):
        self.assertEqual([], self._codes_for(self.STAFF + " || $user.roles.contains(\"ADMIN\")"))
        self.assertEqual([], self._codes_for(self.STAFF + " && hidden != true"))

    def test_a_child_open_to_the_restricted_role_or_to_anyone_is_still_flagged(self):
        for read in (self.STAFF + " || $user.roles.contains('client')", self.STAFF + " || true",
                     "$user.roles.contains('other')", "!" + self.STAFF, "true"):
            self.assertEqual(["LINT_CHILD_LESS_RESTRICTED"], self._codes_for(read), read)


class DerivedTest(unittest.TestCase):
    def _line(self, discount):
        return {"concepts": [{"name": "Line", "fields": [
            _field("quantity", "decimal", required=True), _field("unitPrice", "decimal", required=True), discount,
            _field("lineTotal", "decimal", derivedExpression="quantity * unitPrice - discountAmount")]}]}

    def test_optional_number_in_a_derived_expression_is_flagged(self):
        found = pack_lint.lint_model(self._line(_field("discountAmount", "decimal")))
        self.assertEqual(["LINT_DERIVED_OPTIONAL"], [d["code"] for d in found])
        self.assertIn("discountAmount", found[0]["message"])

    def test_required_or_defaulted_inputs_are_clean(self):
        self.assertEqual([], _codes(self._line(_field("discountAmount", "decimal", required=True))))
        self.assertEqual([], _codes(self._line(_field("discountAmount", "decimal", default=0))))


class PromiseAndLanguageTest(unittest.TestCase):
    def test_summary_promising_isolation_is_flagged_once(self):
        model = {"metadata": {"summary": "Several companies. Data kept separate per company. Audit is append-only."}}
        self.assertEqual(["LINT_UNENFORCED_PROMISE"], _codes(model))

    def test_plain_summary_is_clean(self):
        self.assertEqual([], _codes({"metadata": {"summary": "Companies, branches and who belongs to which."}}))

    def test_non_ascii_text_is_flagged_with_its_path(self):
        model = {"metadata": {"reviewNotes": ["fine", "Carta de Correção"]}}
        found = pack_lint.lint_model(model)
        self.assertEqual(["LINT_NON_ENGLISH"], [d["code"] for d in found])
        self.assertEqual("/metadata/reviewNotes/1", found[0]["path"])


class TranslatedLabelTest(unittest.TestCase):
    """The DSL's localizableLabel: {"default": ..., "<locale>": ...} at label, shortLabel and actionLabel."""

    LABEL = {"default": "Refund", "pt-BR": "Devolu\u00e7\u00e3o"}

    def _codes_at(self, key, value):
        return _codes({"concepts": [{"name": "A", "fields": [_field("s", ui={key: value})]}]})

    def test_the_translations_of_a_label_are_not_flagged(self):
        for key in ("label", "shortLabel", "actionLabel"):
            self.assertEqual([], self._codes_at(key, self.LABEL), key)

    def test_every_other_non_english_text_still_is(self):
        accented = self.LABEL["pt-BR"]
        for key, value in (("label", accented), ("help", self.LABEL), ("label", {"pt-BR": accented}),
                           ("label", {**self.LABEL, "default": accented}), ("label", {**self.LABEL, "en-GB": accented}),
                           ("label", {**self.LABEL, "note": accented})):
            self.assertEqual(["LINT_NON_ENGLISH"], self._codes_at(key, value), (key, value))


class OwnFilesTest(unittest.TestCase):
    """A model in several files: the author's own $ref files are linted, packs and modules are not."""

    LEAD = {"name": "Lead", "fields": [_field("ownerId")], "access": {"write": "role('r') && ownerId == $user.id"}}

    def _lint(self, model, **files):
        texts = {name.replace("__", "/") + ".json": json.dumps(value) for name, value in files.items()}
        return pack_lint.lint_model(model, texts, "model.json")

    def test_a_concept_in_its_own_file_is_linted_and_the_file_is_named(self):
        model = {"concepts": [{"$ref": "parts/all.json"}]}
        before = copy.deepcopy(model)
        found = self._lint(model, parts__all={"concepts": [{"$ref": "lead.json"}]}, parts__lead=self.LEAD)
        self.assertEqual(["LINT_OWNER_WRITE_NO_BLANK"], [d["code"] for d in found])
        self.assertEqual("/concepts/Lead/access/write", found[0]["path"])
        self.assertTrue(found[0]["message"].endswith("(in parts/lead.json)"), found[0]["message"])
        self.assertEqual(before, model)

    def test_packs_and_modules_are_never_read(self):
        model = {"packs": [{"$ref": "c.json"}], "modules": [{"$ref": "c.json"}], "concepts": [{"$ref": "p.json"}]}
        self.assertEqual([], self._lint(model, c={"concepts": [self.LEAD]}, p={"pack": "x", "concepts": [self.LEAD]}))

    def test_cycles_missing_files_wrong_types_and_outside_names_are_passed_over(self):
        model = {"concepts": [{"$ref": "a.json"}, {"$ref": "absent.json"}, {"$ref": "../out.json"}, {"$ref": 5},
                              {"$ref": "bad.json"}]}
        texts = {"a.json": json.dumps({"concepts": [{"$ref": "a.json"}, self.LEAD]}), "bad.json": "{",
                 "out.json": json.dumps(self.LEAD)}
        found = pack_lint.lint_model(model, texts, "model.json")
        self.assertEqual(["LINT_OWNER_WRITE_NO_BLANK"], [d["code"] for d in found])
        self.assertEqual([], pack_lint.lint_model(model, "not a map", "model.json"))


class BuiltInPacksTest(unittest.TestCase):
    def test_the_built_in_packs_show_none_of_these_mistakes(self):
        packs = sorted((Path(__file__).resolve().parents[2] / "NPDevContract" / "packs").glob("*/pack.json"))
        self.assertTrue(packs)
        for pack in packs:
            self.assertEqual([], _codes(json.loads(pack.read_text(encoding="utf-8"))), pack.parent.name)


class RobustnessAndMergeTest(unittest.TestCase):
    def test_odd_shapes_never_raise(self):
        for odd in (None, [], "x", {"concepts": "no"}, {"concepts": [1, {"name": 3}, {"name": "A", "fields": "x", "access": 5}]},
                    {"metadata": "x"}):
            self.assertEqual([], pack_lint.lint_model(odd))

    def test_merge_recomputes_summary_and_status(self):
        report = {"status": "passed", "summary": {"errors": 0, "warnings": 0}, "diagnostics": []}
        err = pack_lint._diag("error", "E", "/", "m", "f")
        warn = pack_lint._diag("warning", "W", "/", "m", "f")
        self.assertEqual("failed", pack_lint.merge_into_report(report, [warn, err])["status"])
        merged = pack_lint.merge_into_report(report, [warn])
        self.assertEqual(("warning", {"errors": 0, "warnings": 1}), (merged["status"], merged["summary"]))
        self.assertEqual(0, len(report["diagnostics"]))  # input untouched
        self.assertIs(report, pack_lint.merge_into_report(report, []))


class ServiceIntegrationTest(unittest.TestCase):
    def test_service_reports_lint_even_when_the_validator_says_passed(self):
        model = _model()
        model["concepts"] = [{"name": "Lead", "fields": [_field("ownerId")],
                              "access": {"write": "role('r') && ownerId == $user.id"}}]
        with _Served(_service(FakeValidator([]))) as srv:
            status, _, body = srv.post_model(model)
        self.assertEqual(200, status)
        self.assertEqual("warning", body["status"])
        self.assertEqual((0, 1), (body["summary"]["errors"], body["summary"]["warnings"]))
        self.assertEqual("LINT_OWNER_WRITE_NO_BLANK", body["diagnostics"][0]["code"])

    def test_service_lints_the_files_sent_with_the_model(self):
        model = {**_model(), "concepts": [{"$ref": "lead.json"}]}
        body = {"model": model, "files": {"lead.json": OwnFilesTest.LEAD}}
        status, report = vs.ValidationService(validate_fn=FakeValidator([])).validate_raw(json.dumps(body))
        self.assertEqual((200, "warning"), (status, report["status"]))
        self.assertEqual(["LINT_OWNER_WRITE_NO_BLANK"], [d["code"] for d in report["diagnostics"]])

    def test_clean_model_is_untouched(self):
        with _Served(_service(FakeValidator([]))) as srv:
            _, _, body = srv.post_model(_model())
        self.assertEqual("passed", body["status"])
        self.assertEqual([], body["diagnostics"])


if __name__ == "__main__":
    unittest.main()
