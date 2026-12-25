"""Validation hints (npdev_validation_hints): a 'did you mean' line beside raw JSON-Schema diagnostics,
driven only by NPDevCli/desire-path-aliases.json. Fixtures are the real diagnostics from bench runs.

Run with: python -m unittest NPDevCli.tests.test_validation_hints -v
"""

from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_validation_hints as vh  # noqa: E402


def _diag(code: str, path: str, message: str) -> dict:
    return {"code": code, "path": path, "message": f"{path}: {message}"}


EXTRA = "property 'source' is not defined in the schema and the schema does not allow additional properties"


class HintTests(unittest.TestCase):
    def test_aliased_extra_key(self):
        hint = vh.hint_for(_diag("json_schema_additionalproperties", "$.concepts[0].rollups[0]", EXTRA))
        self.assertIn("'source' is not a rollup key -- use 'from'", hint)
        self.assertIn('"fn": "sum"', hint)
        self.assertIn("via = the child's reference field", hint)

    def test_unknown_extra_key_suggests_closest_or_lists_keys(self):
        near = vh.hint_for(_diag("json_schema_additionalproperties", "$.concepts[0].rollups[0]",
                                 "property 'vias' is not defined in the schema"))
        self.assertIn("did you mean 'via'", near)
        far = vh.hint_for(_diag("json_schema_additionalproperties", "$.concepts[0].rollups[0]",
                                "property 'zzzzzz' is not defined in the schema"))
        self.assertIn("Keys: field, from, via, fn, of", far)

    def test_required_missing_names_key_and_renames_alias_from_model(self):
        diag = _diag("json_schema_required", "$.flows[0].steps[0]", "required property 'scope' not found")
        model = {"flows": [{"steps": [{"type": "createConcept", "concept": "Order"}]}]}
        self.assertIn("rename 'concept' to 'scope'", vh.hint_for(diag, model))
        plain = vh.hint_for(diag)
        self.assertIn("required 'scope' is missing", plain)
        self.assertNotIn("rename", plain)

    def test_enum_value_from_model_and_from_message(self):
        diag = _diag("json_schema_enum", "$.concepts[0].fields[0].type", "does not have a value in the enumeration [a, b]")
        model = {"concepts": [{"fields": [{"name": "t", "type": "text"}]}]}
        self.assertIn("'text' is not a field type -- use 'string'", vh.hint_for(diag, model))
        diag2 = dict(diag, message="value 'bool' does not have a value in the enumeration [a]")
        self.assertIn("use 'boolean'", vh.hint_for(diag2))
        self.assertIsNone(vh.hint_for(diag))  # no model, nothing in the message: nothing to say

    def test_no_match_gives_no_hint(self):
        self.assertIsNone(vh.hint_for(_diag("json_schema_required", "$.concepts[0]", "required property 'name' not found")))
        self.assertIsNone(vh.hint_for(_diag("some_semantic_code", "$.concepts[0].rollups[0]", "bad")))
        self.assertIsNone(vh.hint_for({}))

    def test_add_hints_dedupes_the_example_per_path(self):
        report = {"diagnostics": [
            _diag("json_schema_additionalproperties", "$.concepts[0].rollups[0]", EXTRA),
            _diag("json_schema_required", "$.concepts[0].rollups[0]", "required property 'from' not found"),
            _diag("json_schema_required", "$.concepts[0].rollups[0]", "required property 'from' not found"),
            _diag("json_schema_required", "$.concepts[1].rollups[0]", "required property 'from' not found"),
            _diag("other", "$.x", "m"),
        ]}
        vh.add_hints(report)
        d = report["diagnostics"]
        self.assertIn("Example:", d[0]["hint"])
        self.assertNotIn("Example:", d[1]["hint"])
        self.assertNotIn("hint", d[2])  # exact duplicate collapsed
        self.assertIn("Example:", d[3]["hint"])  # a different object shows its own example
        self.assertNotIn("hint", d[4])

    def test_aliases_come_only_from_the_json_table(self):
        table = {"objects": [{"id": "widget", "path": "$.widgets[]", "canonicalKeys": ["size"],
                              "keyAliases": {"big": "size"}}]}
        with mock.patch.object(vh, "_table", table["objects"]):
            hint = vh.hint_for(_diag("json_schema_additionalproperties", "$.widgets[2]", "property 'big' is not defined"))
            self.assertIn("'big' is not a widget key -- use 'size'", hint)
            # the real table's rollup alias is gone with the table: only the generic schema hint is left
            gone = vh.hint_for(_diag("json_schema_additionalproperties", "$.concepts[0].rollups[0]", EXTRA))
            self.assertNotIn("use 'from'", gone)
        source = Path(vh.__file__).read_text(encoding="utf-8")
        for alias in ("'source'", "'varchar'", "'data'"):
            self.assertNotIn(alias, source)
        self.assertTrue(json.loads(vh.ALIASES_FILE.read_text(encoding="utf-8"))["objects"])


class GenericHintTests(unittest.TestCase):
    def test_unaliased_key_lists_allowed_keys_and_nearest(self):
        hint = vh.hint_for(_diag("json_schema_additionalproperties", "$.concepts[0].lifecycle",
                                 "property 'statusFeld' is not defined in the schema"))
        self.assertIn("did you mean 'statusField'?", hint)
        self.assertIn("Allowed here: statusField, states, transitions", hint)

    def test_allowed_list_is_capped(self):
        hint = vh.hint_for(_diag("json_schema_additionalproperties", "$.concepts[0].fields[2]",
                                 "property 'zzzz' is not defined in the schema"))
        self.assertNotIn("did you mean", hint)
        self.assertTrue(hint.endswith(", ...."), hint[-40:])
        self.assertLessEqual(hint.count(","), vh.ALLOWED_CAP + 1)

    def test_table_entry_keeps_priority(self):
        hint = vh.hint_for(_diag("json_schema_additionalproperties", "$.concepts[0].fields[2]",
                                 "property 'computed' is not defined in the schema"))
        self.assertIn("use 'derivedExpression'", hint)
        self.assertNotIn("Allowed here", hint)

    def test_flow_step_shapes_come_from_the_table(self):
        hint = vh.hint_for(_diag("json_schema_additionalproperties", "$.flows[0].steps[0]",
                                 "property 'concept' is not defined in the schema"))
        self.assertIn("use 'scope'", hint)
        model = {"flows": [{"steps": [{"type": "saveConcept"}]}]}
        enum = _diag("json_schema_enum", "$.flows[0].steps[0].type", "does not have a value in the enumeration []")
        self.assertIn("use 'createConcept'", vh.hint_for(enum, model))

    def test_flow_step_hint_follows_the_step_type(self):
        # real diagnostics of the expense-approval ask (c5-1): a `set` step written as if it edited a record, and an
        # inline `expr` on invariantCheck. The createConcept example of the generic flowStep entry was wrong for both.
        model = {"flows": [{"steps": [
            {"type": "readConcept"},
            {"type": "invariantCheck", "expr": "$existing.status == 'Submitted'"},
            {"type": "set", "set": {"status": "Approved"}, "output": "$updated"}]}]}
        expr = vh.hint_for(_diag("json_schema_additionalproperties", "$.flows[0].steps[1]",
                                 "property 'expr' is not defined in the schema"), model)
        self.assertIn("'expr' is not an invariantCheck step key. Keys: name, type, scope, invariants, checkpoint", expr)
        self.assertIn("concepts[].invariants", expr)
        self.assertNotIn("createConcept", expr)
        missing = vh.hint_for(_diag("json_schema_required", "$.flows[0].steps[2]", "required property 'value' not found"), model)
        self.assertIn("required 'value' is missing", missing)
        self.assertIn('"type": "set", "value"', missing)
        self.assertIn("updateConcept", missing)  # the note says where a record edit belongs
        self.assertNotIn("createConcept", missing)
        extra = vh.hint_for(_diag("json_schema_additionalproperties", "$.flows[0].steps[2]",
                                  "property 'set' is not defined in the schema"), model)
        self.assertIn("'set' is not a set step key. Keys: name, type, value, output", extra)

    def test_flow_step_hint_reaches_steps_nested_in_a_branch_and_keeps_the_default(self):
        model = {"flows": [{"steps": [{"type": "branch", "then": [{"type": "set", "set": {"a": "b"}}]},
                                      {"type": "createConcept", "concept": "Order"}]}]}
        nested = vh.hint_for(_diag("json_schema_required", "$.flows[0].steps[0].then[0]", "required property 'value' not found"), model)
        self.assertIn("required 'value' is missing", nested)
        self.assertIn('"type": "set", "value"', nested)
        plain = vh.hint_for(_diag("json_schema_additionalproperties", "$.flows[0].steps[1]",
                                  "property 'concept' is not defined in the schema"), model)
        self.assertIn("use 'scope'", plain)  # a type with no byType entry still gets the whole-table behaviour
        self.assertIn("createConcept", plain)
        self.assertIn("use 'createConcept'", vh.hint_for(_diag(
            "json_schema_enum", "$.flows[0].steps[0].then[0].type", "does not have a value in the enumeration []"),
            {"flows": [{"steps": [{"type": "branch", "then": [{"type": "saveConcept"}]}]}]}))

    def test_query_filter_and_screen_column_name_come_from_the_table(self):
        # real diagnostics of c4-1 n-approval-trim round 2 and c5-1 rep2 n-approval-vocab round 1
        filt = vh.hint_for(_diag("json_schema_additionalproperties", "$.queries[0]",
                                 "property 'filter' is not defined in the schema and the schema does not allow additional properties"))
        self.assertIn("queries[0]: 'filter' is not a query key -- use 'where'.", filt)
        self.assertIn("&&", filt)
        select = vh.hint_for(_diag("json_schema_additionalproperties", "$.queries[0]", "property 'select' is not defined in the schema"))
        self.assertNotIn("is not a query key", select)  # no alias, no canonical list: the schema's own allowed keys speak
        self.assertIn("Allowed here:", select)
        model = {"screens": [{"columns": [{"name": "category", "label": "Category"}]}]}
        extra = vh.hint_for(_diag("json_schema_additionalproperties", "$.screens[0].columns[0]",
                                  "property 'name' is not defined in the schema and the schema does not allow additional properties"), model)
        self.assertIn("'name' is not a screen column key -- use 'value'", extra)
        missing = vh.hint_for(_diag("json_schema_required", "$.screens[0].columns[0]", "required property 'value' not found"), model)
        self.assertIn("rename 'name' to 'value'", missing)
        self.assertIn('"value": "amount"', missing)

    def test_a_plural_label_is_not_a_misspelled_label(self):
        # real diagnostic of c4-1 n-sales-trim round 1: the generic hint said "did you mean 'label'?"
        plural = vh.hint_for(_diag("json_schema_additionalproperties", "$.concepts[1].ui",
                                   "property 'pluralLabel' is not defined in the schema and the schema does not allow additional properties"))
        self.assertIn("'pluralLabel' is not a concept ui key and has no equivalent -- remove it.", plural)
        self.assertIn("There is no plural slot", plural)
        self.assertNotIn("did you mean", plural)
        other = vh.hint_for(_diag("json_schema_additionalproperties", "$.concepts[1].ui", "property 'listFeilds' is not defined in the schema"))
        self.assertNotIn("has no equivalent", other)
        self.assertIn("Allowed here:", other)

    def test_roles_on_a_transition_points_to_guard(self):
        # AI rehearsal R17: "Allowed here: ... guard ..." named the key but not that a role goes there,
        # so the author deleted roles and lost the rule.
        path = "$.concepts[0].lifecycle.transitions[1]"
        for key in ("roles", "allowedRoles"):
            hint = vh.hint_for(_diag("json_schema_additionalproperties", path, f"property '{key}' is not defined in the schema"))
            self.assertIn(f"'{key}' is not a lifecycle transition key -- use 'guard'", hint)
            self.assertIn("$user.roles.contains('Manager')", hint)
        other = vh.hint_for(_diag("json_schema_additionalproperties", path, "property 'evnt' is not defined in the schema"))
        self.assertIn("did you mean 'event'", other)

    def test_unknown_path_has_no_generic_hint(self):
        self.assertIsNone(vh.hint_for(_diag("json_schema_additionalproperties", "$.nope[0]", "property 'x' is not defined")))

    def test_enum_hint_and_message_are_capped(self):
        values = [f"value{i}" for i in range(30)]
        message = "does not have a value in the enumeration " + json.dumps(values)
        model = {"x": "value3x"}
        hint = vh.hint_for(_diag("json_schema_enum", "$.x", message), model)
        self.assertIn("did you mean", hint)
        self.assertTrue(hint.endswith("value11, ...."))
        short = vh.shorten_enum_message(message)
        self.assertIn("(30 values)", short)
        self.assertNotIn("value12", short)
        small = 'in the enumeration ["a", "b"]'
        self.assertEqual(vh.shorten_enum_message(small), small)


if __name__ == "__main__":
    unittest.main()


class OneOfNoiseTests(unittest.TestCase):
    """The step | compact-string `oneOf` adds two lines with no fix (real shapes, expense-approval run c5-1)."""

    ONEOF = "must be valid to one and only one schema, but 0 are valid"

    def _d(self, code, path, message, severity="error"):
        return {"code": code, "path": path, "severity": severity, "message": f"{path}: {message}"}

    def _wrapped(self, path):
        return [self._d("json_schema_oneof", path, self.ONEOF), self._d("json_schema_type", path, "object found, string expected")]

    def test_wrapper_lines_go_when_the_object_alternative_has_its_own_error(self):
        path = "$.flows[1].steps[1]"
        report = {"summary": {"errors": 4, "warnings": 0}, "diagnostics": self._wrapped(path) + [
            self._d("json_schema_additionalproperties", path, "property 'expr' is not defined"),
            self._d("json_schema_required", path, "required property 'scope' not found")]}
        self.assertEqual(vh.drop_oneof_noise(report), 2)
        self.assertEqual([d["code"] for d in report["diagnostics"]], ["json_schema_additionalproperties", "json_schema_required"])
        self.assertEqual(report["summary"], {"errors": 2, "warnings": 0})

    def test_an_error_below_the_step_counts_as_specific(self):
        path = "$.flows[0].steps[2]"
        report = {"summary": {"errors": 3}, "diagnostics": self._wrapped(path) + [
            self._d("json_schema_type", path + ".from", "object found, string expected")]}
        self.assertEqual(vh.drop_oneof_noise(report), 2)
        self.assertEqual([d["path"] for d in report["diagnostics"]], [path + ".from"])
        self.assertEqual(report["summary"]["errors"], 1)

    def test_nothing_is_dropped_when_the_wrapper_is_all_there_is(self):
        report = {"summary": {"errors": 2}, "diagnostics": self._wrapped("$.flows[0].steps[0]")}
        self.assertEqual(vh.drop_oneof_noise(report), 0)
        self.assertEqual(len(report["diagnostics"]), 2)
        self.assertEqual(report["summary"]["errors"], 2)

    def test_errors_of_other_steps_do_not_justify_dropping(self):
        report = {"summary": {"errors": 3}, "diagnostics": self._wrapped("$.flows[0].steps[1]") + [
            self._d("json_schema_required", "$.flows[0].steps[10]", "required property 'value' not found")]}
        self.assertEqual(vh.drop_oneof_noise(report), 0)  # steps[10] is not below steps[1]
        self.assertEqual(len(report["diagnostics"]), 3)

    def test_other_oneof_messages_and_type_errors_are_untouched(self):
        path = "$.concepts[0].ui"
        report = {"summary": {"errors": 3}, "diagnostics": [
            self._d("json_schema_oneof", path, "must be valid to one and only one schema, but 2 are valid"),
            self._d("json_schema_type", path + ".listColumn", "array found, boolean expected"),
            self._d("json_schema_required", path, "required property 'x' not found")]}
        self.assertEqual(vh.drop_oneof_noise(report), 0)
        self.assertEqual(len(report["diagnostics"]), 3)

    def test_a_report_without_diagnostics_is_fine(self):
        self.assertEqual(vh.drop_oneof_noise({}), 0)
        self.assertEqual(vh.drop_oneof_noise({"diagnostics": None}), 0)
