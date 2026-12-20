"""Desire-path rewrites (npdev_desire_paths): each rule turns a shape AI authors were measured
guessing into canonical model.json, and reports it. The fixtures are the real wrong shapes from the
2026-10-31 Haiku/Gemini/Nemotron bench runs.

Run with: python -m unittest NPDevCli.tests.test_desire_paths -v
"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_desire_paths as dp  # noqa: E402

CLI = Path(__file__).resolve().parent.parent / "npdev_cli.py"


def _model(**extra) -> dict:
    return {"namespace": "t.shop", "concepts": [{"name": "WorkOrder"}, {"name": "Customer"}], **extra}


def _rules(fixes: list[dict]) -> list[str]:
    return [f["rule"] for f in fixes]


class FlowModeTests(unittest.TestCase):
    def test_list_and_read_become_query_and_canonical_modes_stay(self):
        model = _model(flows=[{"name": "A", "input": {"concept": "WorkOrder", "mode": "list"}},
                              {"name": "B", "input": {"concept": "WorkOrder", "mode": "read"}},
                              {"name": "C", "input": {"concept": "WorkOrder", "mode": "create"}}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual([f["input"]["mode"] for f in fixed["flows"]], ["query", "query", "create"])
        self.assertEqual(fixes[0], {"rule": "flow-input-mode", "path": "$.flows[0].input.mode",
                                    "wrote": "list", "now": "query"})
        self.assertEqual(len(fixes), 2)
        self.assertEqual(model["flows"][0]["input"]["mode"], "list", "the input model is not mutated")


class RoleTests(unittest.TestCase):
    def test_role_id_and_concept_colon_verb_permissions(self):
        fixed, fixes = dp.fix_model(_model(roles=[
            {"roleId": "mechanic", "permissions": ["workorder:create", "workorder:read", "workorder:resolve"]}]))
        self.assertEqual(fixed["roles"], [{"name": "mechanic", "concepts": {"WorkOrder": ["read", "create", "update"]}}])
        self.assertEqual(_rules(fixes), ["role-name", "role-permissions"])

    def test_concept_ops_written_as_grants_move_and_platform_grants_stay(self):
        fixed, _ = dp.fix_model(_model(roles=[
            {"name": "boss", "grants": ["EXECUTE_FLOW", "workorder:delete"]}]))
        self.assertEqual(fixed["roles"], [{"name": "boss", "grants": ["EXECUTE_FLOW"],
                                           "concepts": {"WorkOrder": ["delete"]}}])

    def test_permission_prefix_matches_the_one_concept_it_starts(self):
        model = {"namespace": "t", "concepts": [{"name": "LeaveRequest"}, {"name": "Employee"}],
                 "roles": [{"roleId": "employee", "permissions": ["leave:submit", "leave:read-own"]}]}
        fixed, _ = dp.fix_model(model)
        self.assertEqual(fixed["roles"][0]["concepts"], {"LeaveRequest": ["read", "create"]})

    def test_concepts_as_a_bare_op_list_applies_to_every_concept(self):
        fixed, fixes = dp.fix_model(_model(roles=[{"name": "staff", "concepts": ["read", "create"]}]))
        self.assertEqual(fixed["roles"][0]["concepts"],
                         {"WorkOrder": ["read", "create"], "Customer": ["read", "create"]})
        self.assertEqual(_rules(fixes), ["role-concepts-list"])

    def test_concepts_as_a_list_of_entries(self):
        fixed, _ = dp.fix_model(_model(roles=[{"name": "owner", "concepts": [
            {"concept": "WorkOrder", "permissions": ["read", "update"]}]}]))
        self.assertEqual(fixed["roles"][0]["concepts"], {"WorkOrder": ["read", "update"]})

    def test_canonical_role_is_untouched(self):
        role = {"name": "viewer", "concepts": {"WorkOrder": ["read"]}, "grants": ["READ_EXECUTIONS"]}
        fixed, fixes = dp.fix_model(_model(roles=[role]))
        self.assertEqual(fixes, [])
        self.assertEqual(fixed["roles"], [role])

    def test_wrong_case_concept_key_and_list_verb_are_normalized(self):
        fixed, fixes = dp.fix_model(_model(roles=[{"name": "v", "concepts": {"workorder": ["list"]}}]))
        self.assertEqual(fixed["roles"][0]["concepts"], {"WorkOrder": ["read"]})
        self.assertEqual(_rules(fixes), ["role-concept-name", "role-concept-ops"])


class LifecycleTests(unittest.TestCase):
    def test_flat_lifecycle_becomes_states_and_split_transitions(self):
        model = {"namespace": "t", "concepts": [{"name": "Booking", "lifecycle": {
            "field": "status", "initial": "enquiry", "final": ["paid", "cancelled"],
            "transitions": [{"name": "confirm", "from": "enquiry", "to": "confirmed"},
                            {"name": "pay", "from": "confirmed", "to": "paid"},
                            {"name": "cancel", "from": ["enquiry", "confirmed"], "to": "cancelled"}]}}]}
        fixed, fixes = dp.fix_model(model)
        lc = fixed["concepts"][0]["lifecycle"]
        self.assertEqual(lc["statusField"], "status")
        self.assertEqual(lc["states"], [{"value": "enquiry", "initial": True}, {"value": "confirmed"},
                                        {"value": "paid", "terminal": True}, {"value": "cancelled", "terminal": True}])
        self.assertEqual(lc["transitions"], [
            {"from": "enquiry", "to": "confirmed", "event": "confirm"},
            {"from": "confirmed", "to": "paid", "event": "pay"},
            {"from": "enquiry", "to": "cancelled", "event": "cancel"},
            {"from": "confirmed", "to": "cancelled", "event": "cancel"}])
        self.assertNotIn("field", lc)
        self.assertIn("lifecycle-transition-from-list", _rules(fixes))

    def test_existing_states_get_the_flags_and_strings_become_objects(self):
        model = {"namespace": "t", "concepts": [{"name": "T", "lifecycle": {
            "statusField": "status", "states": ["open", "closed"], "initial": "open", "terminal": "closed",
            "transitions": [{"from": "open", "to": "closed"}]}}]}
        fixed, _ = dp.fix_model(model)
        self.assertEqual(fixed["concepts"][0]["lifecycle"]["states"],
                         [{"value": "open", "initial": True}, {"value": "closed", "terminal": True}])


class DataSourceTests(unittest.TestCase):
    def test_kind_entity_becomes_concept(self):
        fixed, _ = dp.fix_model(_model(screens=[{"name": "p", "kind": "custom", "panel": {
            "dataSources": [{"kind": "entity", "name": "Customer"}]}}]))
        self.assertEqual(fixed["screens"][0]["panel"]["dataSources"], [{"name": "Customer", "concept": "Customer"}])


class CliTests(unittest.TestCase):
    def test_normalize_desire_paths_writes_model_and_report(self):
        with tempfile.TemporaryDirectory() as td:
            src = Path(td) / "model.json"
            src.write_text(json.dumps(_model(flows=[{"name": "A", "input": {"concept": "WorkOrder", "mode": "list"}}])),
                           encoding="utf-8")
            out, report = Path(td) / "fixed.json", Path(td) / "fixes.json"
            proc = subprocess.run([sys.executable, str(CLI), "normalize", "desire-paths", str(src),
                                   "--output", str(out), "--report", str(report)],
                                  capture_output=True, text=True)
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertIn("1 desire-path fix(es)", proc.stderr)
            self.assertEqual(json.loads(out.read_text(encoding="utf-8"))["flows"][0]["input"]["mode"], "query")
            self.assertEqual(json.loads(report.read_text(encoding="utf-8"))["fixes"][0]["rule"], "flow-input-mode")


class QueryShapeTests(unittest.TestCase):
    """Shapes from bench-023/025/030 (Haiku 5.5, 2026-11-01)."""

    def test_group_by_field_object_becomes_the_bare_name_but_bucketed_stays(self):
        model = _model(queries=[{"name": "Q", "groupBy": [{"field": "stylist"}, {"field": "day", "bucket": "month"}]}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual(fixed["queries"][0]["groupBy"], ["stylist", {"field": "day", "bucket": "month"}])
        self.assertEqual(_rules(fixes), ["query-groupby-object"])

    def test_order_by_objects_become_strings(self):
        model = _model(queries=[{"name": "Q", "orderBy": [{"field": "stock", "direction": "DESC"}, {"field": "name"}, "sku"]}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual(fixed["queries"][0]["orderBy"], ["stock desc", "name", "sku"])
        self.assertEqual(len(fixes), 2)

    def test_where_object_becomes_an_expression(self):
        model = _model(queries=[{"name": "Q", "where": {"field": "stock", "op": "lt", "value": 5}},
                                {"name": "R", "where": {"field": "status", "op": "eq", "value": "OPEN"}}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual([q["where"] for q in fixed["queries"]], ["stock < 5", "status == 'OPEN'"])
        self.assertEqual(fixes[0]["wrote"], {"field": "stock", "op": "lt", "value": 5})

    def test_ambiguous_shapes_are_left_for_the_validator(self):
        model = _model(queries=[{"name": "Q", "where": {"and": [{"field": "a", "op": "eq", "value": 1}]},
                                 "orderBy": [{"field": "a", "direction": "sideways"}]},
                                {"name": "R", "where": {"field": "a", "op": "like", "value": "x"}}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual(fixes, [])
        self.assertEqual(fixed["queries"], model["queries"])


def _project_model(rollups=None, child_fields=None, **extra) -> dict:
    child_fields = child_fields if child_fields is not None else [
        {"name": "project", "type": "reference", "reference": {"target": "Project"}}, {"name": "hours", "type": "int"}]
    return {"namespace": "t.pm", "concepts": [
        {"name": "Project", "rollups": rollups or [], "fields": [{"name": "taskCount", "type": "int"}]},
        {"name": "Task", "fields": child_fields}], **extra}


class RollupTests(unittest.TestCase):
    """Shapes from the bench failure miner (2026-11-02)."""

    def _fix(self, rollup, **kw):
        fixed, fixes = dp.fix_model(_project_model([rollup], **kw))
        return fixed["concepts"][0]["rollups"][0], fixes

    def test_missing_field_and_via_are_derived_for_count(self):
        item, fixes = self._fix({"fn": "count", "from": "Task"})
        self.assertEqual(item, {"fn": "count", "from": "Task", "via": "project", "field": "taskCount"})
        self.assertEqual(sorted(_rules(fixes)), ["rollup-field-derived", "rollup-via-inferred"])

    def test_sum_without_field_derives_fn_plus_of(self):
        item, _ = self._fix({"fn": "sum", "from": "Task", "of": "hours", "via": "project"})
        self.assertEqual(item["field"], "sumHours")

    def test_name_and_source_aliases(self):
        item, fixes = self._fix({"fn": "count", "name": "reviewCount", "source": "Task"})
        self.assertEqual(item, {"fn": "count", "field": "reviewCount", "from": "Task", "via": "project"})
        self.assertIn("rollup-key-alias", _rules(fixes))

    def test_concept_and_over_aliases_for_from(self):
        item, _ = self._fix({"concept": "Task", "fn": "count", "name": "taskCount", "via": "project"})
        self.assertEqual(item, {"from": "Task", "fn": "count", "field": "taskCount", "via": "project"})
        item, _ = self._fix({"fn": "count", "name": "n", "over": "Task", "via": "project"})
        self.assertEqual(item["from"], "Task")

    def test_field_plus_name_moves_field_to_of(self):
        item, _ = self._fix({"concept": "Task", "field": "hours", "fn": "sum", "name": "totalHours", "via": "project"})
        self.assertEqual(item, {"from": "Task", "of": "hours", "fn": "sum", "field": "totalHours", "via": "project"})
        item, _ = self._fix({"field": "rating", "fn": "avg", "name": "averageRating", "source": "Task"})
        self.assertEqual((item["field"], item["of"], item["from"]), ("averageRating", "rating", "Task"))

    def test_two_references_leave_via_untouched(self):
        fields = [{"name": "project", "type": "reference", "reference": "Project"},
                  {"name": "archivedIn", "type": "reference", "reference": {"target": "Project"}}]
        item, fixes = self._fix({"fn": "count", "from": "Task", "field": "taskCount"}, child_fields=fields)
        self.assertNotIn("via", item)
        self.assertEqual(fixes, [])

    def test_canonical_rollup_is_untouched(self):
        rollup = {"field": "taskCount", "from": "Task", "via": "project", "fn": "count"}
        item, fixes = self._fix(rollup)
        self.assertEqual((item, fixes), (rollup, []))


class FieldTypeTests(unittest.TestCase):
    def test_aliases_become_canonical_and_allowed_types_stay(self):
        model = {"concepts": [{"name": "A", "fields": [{"name": "a", "type": "text"}, {"name": "b", "type": "Bool"},
                                                       {"name": "c", "type": "string"}, {"name": "d", "type": "weird"}]}]}
        fixed, fixes = dp.fix_model(model)
        self.assertEqual([f["type"] for f in fixed["concepts"][0]["fields"]], ["string", "boolean", "string", "weird"])
        self.assertEqual(_rules(fixes), ["field-type-alias"] * 2)
        self.assertEqual(dp.summary_lines(fixes)[0], "- $.concepts[0].fields[0].type: text -> string")


class FieldDerivedTests(unittest.TestCase):
    def _fields(self, *fields):
        return _model(concepts=[{"name": "Order", "fields": list(fields)}])

    def test_computed_object_string_formula_and_calculated(self):
        model = self._fields(
            {"name": "a", "type": "decimal", "computed": {"expression": "x * y"}},
            {"name": "b", "type": "decimal", "formula": "x + y"},
            {"name": "c", "type": "decimal", "calculated": "x - y"})
        fixed, fixes = dp.fix_model(model)
        self.assertEqual([f.get("derivedExpression") for f in fixed["concepts"][0]["fields"]],
                         ["x * y", "x + y", "x - y"])
        self.assertEqual(_rules(fixes), ["field-derived-expression"] * 3)
        self.assertNotIn("computed", fixed["concepts"][0]["fields"][0])

    def test_ambiguous_shapes_left_alone(self):
        model = self._fields({"name": "a", "computed": {"expression": "x", "other": 1}},
                             {"name": "b", "computed": 5},
                             {"name": "c", "computed": "x", "derivedExpression": "y"})
        fixed, fixes = dp.fix_model(model)
        self.assertEqual(fixes, [])
        self.assertEqual(fixed, model)


class FlowStepTests(unittest.TestCase):
    def test_type_aliases_and_concept_to_scope_including_nested(self):
        model = _model(flows=[{"name": "F", "steps": [
            {"type": "saveConcept", "concept": "Order"},
            {"type": "conceptUpdate", "concept": "Order"},
            {"type": "branch", "then": [{"type": "patchConcept", "concept": "Order"}]},
            {"type": "capabilityCall", "concept": "Order"}]}])
        fixed, fixes = dp.fix_model(model)
        steps = fixed["flows"][0]["steps"]
        self.assertEqual(steps[0], {"type": "createConcept", "scope": "Order"})
        self.assertEqual(steps[1], {"type": "updateConcept", "scope": "Order"})
        self.assertEqual(steps[2]["then"][0], {"type": "updateConcept", "scope": "Order"})
        self.assertEqual(steps[3], {"type": "capabilityCall", "concept": "Order"})  # not a scoped step
        self.assertIn("flow-step-type-alias", _rules(fixes))
        self.assertIn("flow-step-scope-alias", _rules(fixes))

    def test_existing_scope_wins_and_canonical_untouched(self):
        model = _model(flows=[{"name": "F", "steps": [
            {"type": "createConcept", "scope": "A", "concept": "B"}]}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual(fixes, [])
        self.assertEqual(fixed, model)


class RemovedRootKeyTests(unittest.TestCase):
    """FORM P3-T9/T11/T12: root keys the DSL dropped are rewritten when there is one clear reading."""

    def test_model_becomes_namespace_and_contexts_becomes_modules(self):
        fixed, fixes = dp.fix_model({"model": "t.shop", "contexts": [{"name": "billing"}]})
        self.assertEqual(fixed, {"namespace": "t.shop", "modules": [{"name": "billing"}]})
        self.assertEqual(_rules(fixes), ["root-model-to-namespace", "root-contexts-to-modules"])

    def test_an_old_dsl_version_is_dropped_and_the_current_one_kept(self):
        fixed, fixes = dp.fix_model(_model(dslVersion="1.0.0"))
        self.assertNotIn("dslVersion", fixed)
        self.assertEqual(_rules(fixes), ["root-old-dsl-version-dropped"])
        fixed, fixes = dp.fix_model(_model(dslVersion="3.0.0"))
        self.assertEqual((fixed["dslVersion"], fixes), ("3.0.0", []))

    def test_rule_profiles_are_removed(self):
        fixed, fixes = dp.fix_model(_model(ruleProfiles=[{"name": "always"}]))
        self.assertNotIn("ruleProfiles", fixed)
        self.assertEqual(_rules(fixes), ["root-rule-profiles-removed"])

    def test_default_bindings_vanish_and_others_land_on_the_capability(self):
        fixed, fixes = dp.fix_model(_model(
            capabilities=[{"name": "persistence", "type": "PersistenceCapability"},
                          {"name": "notify", "type": "NotificationCapability"},
                          {"name": "mailer", "type": "EmailCapability"}],
            bindings=[{"capability": "persistence", "adapter": "repository"},
                      {"capability": "eventBus", "adapter": "inproc"},
                      {"capability": "notify", "adapter": "notification-inproc"},
                      {"capability": "mailer", "adapter": "mail-smtp"},
                      {"capability": "geo", "adapter": "geo-inproc"}]))
        self.assertNotIn("bindings", fixed)
        by_name = {c["name"]: c for c in fixed["capabilities"]}
        self.assertNotIn("adapter", by_name["persistence"])
        self.assertNotIn("adapter", by_name["notify"])
        self.assertEqual(by_name["mailer"]["adapter"], "mail-smtp")
        self.assertEqual(by_name["geo"], {"name": "geo", "adapter": "geo-inproc"})
        self.assertEqual(_rules(fixes).count("binding-default-dropped"), 3)
        self.assertEqual(_rules(fixes).count("binding-to-capability-adapter"), 2)

    def test_conflicting_adapters_are_left_for_the_parser_to_refuse(self):
        fixed, _ = dp.fix_model(_model(
            capabilities=[{"name": "mailer", "adapter": "mail-smtp"}],
            bindings=[{"capability": "mailer", "adapter": "mail-inproc"}]))
        self.assertEqual(fixed["bindings"], [{"capability": "mailer", "adapter": "mail-inproc"}])

    def test_call_procedure_becomes_call_flow(self):
        fixed, fixes = dp.fix_model(_model(flows=[{"name": "F", "steps": [
            {"type": "callProcedure", "procedure": "Price", "output": "$p"}]}]))
        self.assertEqual(fixed["flows"][0]["steps"][0], {"type": "callFlow", "flow": "Price", "output": "$p"})
        self.assertEqual(_rules(fixes), ["flow-step-type-alias", "flow-step-procedure-to-flow"])

    def test_notification_step_spellings_become_notify(self):
        fixed, _ = dp.fix_model(_model(flows=[{"name": "F", "steps": [
            {"type": "sendNotification", "to": "$input.email", "message": "hi"}]}]))
        self.assertEqual(fixed["flows"][0]["steps"][0]["type"], "notify")

    def test_emit_event_payload_object_becomes_data(self):
        # real answer (c5-1, n-approval-steer round 1): the payload written as `from: {...}`
        fixed, fixes = dp.fix_model(_model(flows=[{"name": "F", "steps": [
            {"type": "emitEvent", "event": "ExpenseApproved",
             "from": {"expenseRequestId": "$expense.id", "approvalId": "$approval.id"}}]}]))
        self.assertEqual(fixed["flows"][0]["steps"][0], {
            "type": "emitEvent", "event": "ExpenseApproved",
            "data": {"expenseRequestId": "$expense.id", "approvalId": "$approval.id"}})
        self.assertEqual(_rules(fixes), ["flow-step-emit-from-object"])

    def test_emit_event_payload_is_left_alone_when_it_is_not_all_text_or_data_exists(self):
        for step in ({"type": "emitEvent", "event": "E", "from": {"n": 1}},
                     {"type": "emitEvent", "event": "E", "from": {"a": "$x.a"}, "data": {"b": "$x.b"}},
                     {"type": "emitEvent", "event": "E", "from": {}},
                     {"type": "emitEvent", "event": "E", "from": "$saved"}):
            fixed, fixes = dp.fix_model(_model(flows=[{"name": "F", "steps": [dict(step)]}]))
            self.assertEqual(fixed["flows"][0]["steps"][0], step)
            self.assertEqual(fixes, [])

    def test_update_concept_record_object_becomes_id_and_set(self):
        # real answer (c5-1, n-approval-steer round 1), here inside a branch: `input` holds the id and the new fields
        fixed, fixes = dp.fix_model(_model(flows=[{"name": "F", "steps": [{"type": "branch", "condition": "$x", "then": [
            {"type": "updateConcept", "scope": "ExpenseRequest",
             "input": {"id": "$expense.id", "status": "APPROVED"}, "output": "$updated"}]}]}]))
        step = fixed["flows"][0]["steps"][0]["then"][0]
        self.assertEqual(step, {"type": "updateConcept", "scope": "ExpenseRequest", "id": "$expense.id",
                                "set": {"status": "APPROVED"}, "output": "$updated"})
        self.assertEqual(_rules(fixes), ["flow-step-update-input-to-id-set"])

    def test_update_concept_input_is_left_alone_unless_it_is_an_id_plus_fields(self):
        for step in ({"type": "updateConcept", "scope": "E", "input": "$updated"},
                     {"type": "updateConcept", "scope": "E", "input": {"id": "$e.id"}},
                     {"type": "updateConcept", "scope": "E", "input": {"status": "X"}},
                     {"type": "updateConcept", "scope": "E", "input": {"id": "$e.id", "status": "X"}, "id": "$o.id"},
                     {"type": "createConcept", "scope": "E", "input": {"id": "$e.id", "status": "X"}}):
            fixed, fixes = dp.fix_model(_model(flows=[{"name": "F", "steps": [json.loads(json.dumps(step))]}]))
            self.assertEqual(fixed["flows"][0]["steps"][0], step)
            self.assertEqual(fixes, [])


class ExperienceTests(unittest.TestCase):
    """The shapes nemotron wrote for experiences[] in the 2026-12-17 create-from-scratch run (Build/ai-bench/relay-f4/c4-1)."""

    def test_for_written_as_a_string_becomes_a_one_role_list(self):
        fixed, fixes = dp.fix_model(_model(experiences=[{"name": "owner-experience", "for": "Owner", "home": "MessageList"}]))
        self.assertEqual(fixed["experiences"][0]["for"], ["Owner"])
        self.assertEqual(fixes, [{"rule": "experience-for-string", "path": "$.experiences[0].for", "wrote": "Owner", "now": ["Owner"]}])

    def test_role_is_the_for_key_and_an_existing_for_wins(self):
        fixed, fixes = dp.fix_model(_model(experiences=[
            {"name": "visitor", "role": "Visitor"}, {"name": "owner", "role": "Owner", "for": ["Boss"]}]))
        self.assertEqual(fixed["experiences"][0], {"name": "visitor", "for": ["Visitor"]})
        self.assertEqual(fixed["experiences"][1], {"name": "owner", "role": "Owner", "for": ["Boss"]}, "two answers: left for the validator")
        self.assertEqual(_rules(fixes), ["experience-role-to-for"])

    def test_a_comma_separated_string_is_not_guessed(self):
        model = _model(experiences=[{"name": "staff", "for": "Visitor, Owner"}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual(fixed["experiences"], model["experiences"])
        self.assertEqual(fixes, [])

    def test_name_becomes_the_url_segment(self):
        names = ["VisitorExperience", "Factory Manager", "technician_view", "HRPortal", "already-fine"]
        fixed, fixes = dp.fix_model(_model(experiences=[{"name": n} for n in names]))
        self.assertEqual([e["name"] for e in fixed["experiences"]],
                         ["visitor-experience", "factory-manager", "technician-view", "hr-portal", "already-fine"])
        self.assertEqual(_rules(fixes), ["experience-name-kebab"] * 4)

    def test_a_name_that_collides_or_cannot_be_a_segment_is_left_alone(self):
        model = _model(experiences=[{"name": "owner"}, {"name": "Owner"}, {"name": "123"}, {"name": "!!"}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual([e["name"] for e in fixed["experiences"]], ["owner", "Owner", "123", "!!"])
        self.assertEqual(fixes, [])

    def test_navigation_strings_and_titles(self):
        fixed, fixes = dp.fix_model(_model(experiences=[{
            "name": "tech", "navigation": ["Dashboard", {"screen": "Late", "title": "Late orders"}, {"screen": "A", "label": "A", "title": "x"}],
            "admin": {"navigation": [{"title": "Orders", "target": "orders"}, {"label": "Keep", "title": "no"}]}}]))
        nav = fixed["experiences"][0]["navigation"]
        self.assertEqual(nav, [{"screen": "Dashboard"}, {"screen": "Late", "label": "Late orders"}, {"screen": "A", "label": "A", "title": "x"}])
        self.assertEqual(fixed["experiences"][0]["admin"]["navigation"],
                         [{"label": "Orders", "target": "orders"}, {"label": "Keep", "title": "no"}])
        self.assertEqual(_rules(fixes), ["experience-navigation-string", "experience-navigation-title-to-label",
                                         "experience-navigation-title-to-label"])

    def test_canonical_experience_is_untouched(self):
        model = _model(experiences=[{"name": "owner", "for": ["Owner"], "home": "M", "navigation": [{"screen": "M", "label": "Messages"}]}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual(fixed, model)
        self.assertEqual(fixes, [])


class FlowInputConceptTests(unittest.TestCase):
    def test_input_without_concept_takes_the_concept_of_its_flow(self):
        """n-approval-trim round 2: `concept: Expense` on the flow, `input: {mode: update}` with no concept."""
        fixed, fixes = dp.fix_model(_model(flows=[{"name": "ApproveExpense", "concept": "WorkOrder", "input": {"mode": "update"}}]))
        self.assertEqual(fixed["flows"][0]["input"], {"mode": "update", "concept": "WorkOrder"})
        self.assertEqual(fixes, [{"rule": "flow-input-concept", "path": "$.flows[0].input",
                                  "wrote": {"mode": "update"}, "now": {"mode": "update", "concept": "WorkOrder"}}])

    def test_nothing_to_infer_or_already_there_stays_untouched(self):
        flows = [{"name": "A", "input": {"mode": "update"}},                                         # the flow names no concept
                 {"name": "B", "concept": "WorkOrder", "input": {"concept": "Customer", "mode": "update"}},   # input already says
                 {"name": "C", "concept": "WorkOrder"}]                                              # no input at all
        fixed, fixes = dp.fix_model(_model(flows=flows))
        self.assertEqual(fixed["flows"], flows)
        self.assertEqual(fixes, [])


class ScreenTests(unittest.TestCase):
    def test_ui_title_moves_to_the_screen_and_an_empty_ui_goes(self):
        """The answer that reached READY wrote `title` on the screen; the round before had `ui: {title}`."""
        fixed, fixes = dp.fix_model(_model(screens=[
            {"name": "MessageList", "kind": "list", "concept": "WorkOrder", "ui": {"title": "Contact Messages"}}]))
        self.assertEqual(fixed["screens"][0], {"name": "MessageList", "kind": "list", "concept": "WorkOrder", "title": "Contact Messages"})
        self.assertEqual(_rules(fixes), ["screen-ui-title"])

    def test_ui_keys_without_a_home_stay_and_an_existing_title_wins(self):
        fixed, fixes = dp.fix_model(_model(screens=[
            {"name": "F", "kind": "form", "concept": "WorkOrder", "ui": {"title": "Send", "submitLabel": "Go"}},
            {"name": "G", "kind": "form", "concept": "WorkOrder", "title": "Mine", "ui": {"title": "Theirs"}}]))
        self.assertEqual(fixed["screens"][0], {"name": "F", "kind": "form", "concept": "WorkOrder", "title": "Send", "ui": {"submitLabel": "Go"}})
        self.assertEqual(fixed["screens"][1]["title"], "Mine")
        self.assertEqual(fixed["screens"][1]["ui"], {"title": "Theirs"})
        self.assertEqual(_rules(fixes), ["screen-ui-title"])

    def test_panel_data_sources_object_becomes_a_named_list(self):
        fixed, fixes = dp.fix_model(_model(screens=[{"name": "P", "kind": "custom", "panel": {"dataSources": {
            "report": {"query": "ApprovedByCategory"}, "orders": {"name": "orders", "concept": "WorkOrder"}}}}]))
        self.assertEqual(fixed["screens"][0]["panel"]["dataSources"],
                         [{"name": "report", "query": "ApprovedByCategory"}, {"name": "orders", "concept": "WorkOrder"}])
        self.assertEqual(_rules(fixes), ["panel-datasources-object"])

    def test_data_sources_that_do_not_read_one_way_are_left_alone(self):
        for sources in ({"a": {"name": "b", "query": "Q"}}, {"a": "Q"}, {}, [{"name": "a", "query": "Q"}]):
            model = _model(screens=[{"name": "P", "kind": "custom", "panel": {"dataSources": sources}}])
            fixed, fixes = dp.fix_model(model)
            self.assertEqual(fixed, model, sources)
            self.assertEqual(fixes, [], sources)


class LifecycleStateKeyTests(unittest.TestCase):
    def test_state_name_is_its_value(self):
        fixed, fixes = dp.fix_model(_model(concepts=[{"name": "WorkOrder", "lifecycle": {"statusField": "status", "states": [
            {"name": "open"}, {"name": "done", "terminal": True}], "transitions": [{"from": "open", "to": "done", "event": "Finished"}]}}]))
        self.assertEqual(fixed["concepts"][0]["lifecycle"]["states"], [{"value": "open"}, {"value": "done", "terminal": True}])
        self.assertEqual(_rules(fixes), ["lifecycle-state-name", "lifecycle-state-name"])

    def test_a_state_with_both_name_and_value_is_left_alone(self):
        lifecycle = {"statusField": "status", "states": [{"name": "Open", "value": "open"}], "transitions": []}
        fixed, fixes = dp.fix_model(_model(concepts=[{"name": "WorkOrder", "lifecycle": dict(lifecycle)}]))
        self.assertEqual(fixed["concepts"][0]["lifecycle"], lifecycle)
        self.assertEqual(fixes, [])

    def test_transitions_inside_a_state_are_dropped_only_when_they_repeat_the_top_level_ones(self):
        """The real answer of n-workorder-trim round 1: states carried `transitions: ["start"]` AND the lifecycle had the same events."""
        lifecycle = {"states": [{"name": "open", "transitions": ["start"]}, {"name": "inProgress", "transitions": ["complete"]}, {"name": "done"}],
                     "transitions": [{"from": "open", "to": "inProgress", "event": "start"},
                                     {"from": "inProgress", "to": "done", "event": "complete"}], "statusField": "status"}
        fixed, fixes = dp.fix_model(_model(concepts=[{"name": "WorkOrder", "lifecycle": lifecycle}]))
        self.assertEqual(fixed["concepts"][0]["lifecycle"]["states"], [{"value": "open"}, {"value": "inProgress"}, {"value": "done"}])
        self.assertEqual(_rules(fixes), ["lifecycle-state-name", "lifecycle-state-transitions-redundant"] * 2 + ["lifecycle-state-name"])

    def test_transitions_inside_a_state_that_say_something_new_stay_for_the_validator(self):
        lifecycle = {"statusField": "status", "states": [{"value": "open", "transitions": ["reopen"]}, {"value": "done"}],
                     "transitions": [{"from": "open", "to": "done", "event": "Finished"}]}
        fixed, fixes = dp.fix_model(_model(concepts=[{"name": "WorkOrder", "lifecycle": lifecycle}]))
        self.assertEqual(fixed["concepts"][0]["lifecycle"], lifecycle)
        self.assertEqual(fixes, [])


def _idempotent(test: unittest.TestCase, fixed: dict) -> None:
    again, fixes = dp.fix_model(fixed)
    test.assertEqual(fixes, [], "a fixed model fires nothing the second time")
    test.assertEqual(again, fixed)


WORK = {"name": "WorkOrder", "fields": [{"name": "status", "type": "string"}, {"name": "dueDate", "type": "date"},
                                        {"name": "assignedTechnician", "type": "string"}]}


class QueryAliasTests(unittest.TestCase):
    """c4-1 n-approval-trim round 2 / n-workorder-trim round 1 (nemotron): `filter` for `where`, `{field, desc: true}` for orderBy."""

    def test_filter_object_and_string_become_where_and_the_object_then_reads_as_text(self):
        model = _model(queries=[
            {"name": "ApprovedExpensesByCategory", "concept": "Expense", "filter": {"field": "status", "op": "eq", "value": "Approved"},
             "groupBy": ["category"], "orderBy": [{"field": "totalApproved", "desc": True}]},
            {"name": "Late", "concept": "WorkOrder", "filter": "status != 'done' && dueDate < today()"}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual(fixed["queries"][0]["where"], "status == 'Approved'")
        self.assertNotIn("filter", fixed["queries"][0])
        self.assertEqual(fixed["queries"][0]["orderBy"], ["totalApproved desc"])
        self.assertEqual(fixed["queries"][1]["where"], "status != 'done' && dueDate < today()")
        self.assertEqual(_rules(fixes), ["query-key-alias", "query-where-object", "query-orderby-object", "query-key-alias"])
        self.assertEqual(fixes[0], {"rule": "query-key-alias", "path": "$.queries[0].filter", "wrote": "filter", "now": "where"})
        _idempotent(self, fixed)

    def test_order_by_desc_flag_both_ways_and_the_unclear_shapes_stay(self):
        fixed, fixes = dp.fix_model(_model(queries=[{"name": "Q", "orderBy": [
            {"field": "a", "desc": True}, {"field": "b", "desc": False}]}]))
        self.assertEqual(fixed["queries"][0]["orderBy"], ["a desc", "b"])
        _idempotent(self, fixed)
        keep = _model(queries=[{"name": "Q", "orderBy": [{"field": "a", "desc": "yes"}, {"field": "b", "desc": True, "direction": "asc"},
                                                          {"field": "c", "desc": True, "nulls": "last"}]}])
        left, none = dp.fix_model(keep)
        self.assertEqual((left, none), (keep, []))

    def test_an_existing_where_wins_over_filter_and_an_odd_filter_stays(self):
        model = _model(queries=[{"name": "A", "where": "a == 1", "filter": "b == 2"},
                                {"name": "B", "filter": ["a", "b"]}, {"name": "C", "filter": 5}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual((fixed, fixes), (model, []))


class ScreenColumnTests(unittest.TestCase):
    """c5-1 rep2 n-approval-vocab round 1: eight columns written `{name, label}`."""

    def test_name_and_field_become_value_keeping_the_other_keys_and_their_order(self):
        model = _model(screens=[{"name": "EmployeeExpenseList", "kind": "list", "concept": "WorkOrder", "columns": [
            {"name": "category", "label": "Category"}, {"label": "Amount", "field": "amount", "format": "money"}, "status",
            {"value": "submittedAt", "label": "Date"}]}])
        fixed, fixes = dp.fix_model(model)
        columns = fixed["screens"][0]["columns"]
        self.assertEqual(columns, [{"value": "category", "label": "Category"}, {"label": "Amount", "value": "amount", "format": "money"},
                                   "status", {"value": "submittedAt", "label": "Date"}])
        self.assertEqual(list(columns[1]), ["label", "value", "format"])
        self.assertEqual(fixes, [
            {"rule": "screen-column-value-alias", "path": "$.screens[0].columns[0].name", "wrote": "name", "now": "value"},
            {"rule": "screen-column-value-alias", "path": "$.screens[0].columns[1].field", "wrote": "field", "now": "value"}])
        _idempotent(self, fixed)

    def test_value_already_there_or_two_candidates_or_no_text_stay_for_the_validator(self):
        columns = [{"value": "a", "name": "b"}, {"name": "a", "field": "b"}, {"name": 5}, {"name": ""}, {"label": "L"}]
        model = _model(screens=[{"name": "L", "kind": "list", "concept": "WorkOrder", "columns": columns}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual((fixed, fixes), (model, []))


class ConceptUiPluralTests(unittest.TestCase):
    """c4-1 n-intake-trim / n-sales-trim round 1 (nemotron): `ui: {label, pluralLabel}` on every concept."""

    def test_plural_label_is_dropped_when_label_names_the_concept(self):
        ui = {"label": "Contact Message", "pluralLabel": "Contact Messages", "list": {"columns": ["name", "email"]}}
        model = _model(concepts=[{"name": "ContactMessage", "ui": dict(ui)}, {"name": "Customer", "ui": {"label": "Customer", "pluralLabel": "Customers"}}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual(fixed["concepts"][0]["ui"], {"label": "Contact Message", "list": {"columns": ["name", "email"]}})
        self.assertEqual(fixed["concepts"][1]["ui"], {"label": "Customer"})
        self.assertEqual(_rules(fixes), ["concept-ui-plural-label"] * 2)
        self.assertEqual(fixes[1]["path"], "$.concepts[1].ui.pluralLabel")
        self.assertEqual(model["concepts"][0]["ui"], ui, "the input model is not mutated")
        _idempotent(self, fixed)

    def test_a_lone_plural_label_is_not_turned_into_the_singular_label(self):
        for ui in ({"pluralLabel": "Customers"}, {"label": "", "pluralLabel": "Customers"}, {"label": 3, "pluralLabel": "Customers"}):
            model = _model(concepts=[{"name": "Customer", "ui": ui}])
            fixed, fixes = dp.fix_model(model)
            self.assertEqual((fixed, fixes), (model, []), ui)


class WhereDialectTests(unittest.TestCase):
    """c4-1 n-workorder-with round 3, c5-1 rep1 n-workorder-vocab / n-workorder-with round 1: the failed `where` strings."""

    def _where(self, where, concept=WORK, query_concept="WorkOrder"):
        fixed, fixes = dp.fix_model(_model(concepts=[concept], queries=[{"name": "Q", "concept": query_concept, "where": where}]))
        return fixed["queries"][0]["where"], fixes

    def test_and_or_user_and_clock_spellings_become_the_grammars_own(self):
        now, fixes = self._where("status != 'Done' AND status != 'Cancelled' AND dueDate < now()")
        self.assertEqual(now, "status != 'Done' && status != 'Cancelled' && dueDate < now()")
        self.assertEqual(fixes, [{"rule": "query-where-dialect", "path": "$.queries[0].where",
                                  "wrote": "status != 'Done' AND status != 'Cancelled' AND dueDate < now()", "now": now}])
        self.assertEqual(self._where("assignedTechnician == $currentUser.id")[0], "assignedTechnician == $user.id")
        self.assertEqual(self._where("status != 'DONE' && status != 'CANCELLED' && dueDate < currentDate()")[0],
                         "status != 'DONE' && status != 'CANCELLED' && dueDate < today()")
        self.assertEqual(self._where("status != 'Done' && dueDate < today")[0], "status != 'Done' && dueDate < today()")
        self.assertEqual(self._where("status == 'A' or status == 'B'")[0], "status == 'A' || status == 'B'")
        self.assertEqual(self._where("(status == 'A')And(dueDate < Now)")[0], "(status == 'A')&&(dueDate < Now)", "Now is not the clock word")
        self.assertEqual(self._where("dueDate < now AND assignedTechnician == $currentUser.actorId")[0],
                         "dueDate < now() && assignedTechnician == $user.actorId")
        self.assertEqual(self._where("assignedTechnician == $currentUser")[0], "assignedTechnician == $user.id")
        self.assertEqual(self._where("dueDate < CURRENT_DATE")[0], "dueDate < today()")
        self.assertEqual(self._where("dueDate < current_date()")[0], "dueDate < today()")

    def test_text_inside_quotes_is_never_touched(self):
        where = "status == 'Done AND dispatched or today' && note != \"$currentUser.id and currentDate()\""
        self.assertEqual(self._where(where), (where, []))
        mixed = "status == 'a AND b' AND dueDate < today"
        self.assertEqual(self._where(mixed)[0], "status == 'a AND b' && dueDate < today()")

    def test_an_unterminated_quote_leaves_the_whole_where_alone(self):
        where = "status == 'Done AND dueDate < today"
        self.assertEqual(self._where(where), (where, []))

    def test_a_declared_field_named_like_a_clock_word_or_operator_is_a_field(self):
        concept = {"name": "WorkOrder", "fields": [{"name": "today", "type": "boolean"}, {"name": "or", "type": "boolean"}]}
        self.assertEqual(self._where("today == true AND now == false", concept)[0], "today == true && now() == false", "`now` is not a field here")
        self.assertEqual(self._where("today == true or status == 'x'", concept), ("today == true or status == 'x'", []))
        cased = {"name": "WorkOrder", "fields": [{"name": "Now", "type": "boolean"}]}
        self.assertEqual(self._where("now == true", cased), ("now == true", []), "a field spelled `Now` is close enough to keep hands off")

    def test_bare_clock_words_are_skipped_when_the_concept_cannot_be_read(self):
        self.assertEqual(self._where("dueDate < today", WORK, "Nowhere"), ("dueDate < today", []))
        self.assertEqual(self._where("a == 1 AND dueDate < now", WORK, "Nowhere")[0], "a == 1 && dueDate < now")

    def test_already_canonical_and_look_alike_text_stays(self):
        for where in ("status == 'Open' && dueDate < today()", "assignedTechnician == $user.id || x == $params.today",
                      "a == $currentUser.username", "andrew == 1 || orbit == 2", "x.or == 1 && y.and == 2 && todayTotal > 1",
                      "dueDate < now ()", "dueDate < addDays(today(), -7)", "dueDate < currentDate(7)"):
            self.assertEqual(self._where(where), (where, []), where)

    def test_the_fixed_where_is_stable(self):
        fixed, _ = dp.fix_model(_model(concepts=[WORK], queries=[
            {"name": "Q", "concept": "WorkOrder", "where": "status != 'Done' AND assignedTechnician == $currentUser.id AND dueDate < today"}]))
        self.assertEqual(fixed["queries"][0]["where"], "status != 'Done' && assignedTechnician == $user.id && dueDate < today()")
        _idempotent(self, fixed)


APPROVAL = {"name": "ExpenseRequest", "fields": [
    {"name": "category", "type": "string", "required": True, "enumValues": ["Travel", "Food", "Equipment"]},
    {"name": "status", "type": "string", "required": True, "enumValues": ["PENDING", "APPROVED", "REJECTED"]}]}


class EnumFieldTests(unittest.TestCase):
    """c5-1 rep2 n-approval-vocab round 2 (enumValues on string fields), c4-1 n-approval-with rounds 1-3 and c5-1 rep1
    n-approval-vocab round 1 (a lifecycle on a string `status`)."""

    def test_enum_values_on_a_text_field_make_it_an_enum(self):
        model = _model(concepts=[json.loads(json.dumps(APPROVAL))])
        model["concepts"][0]["fields"].append({"name": "note", "type": "text", "enumValues": ["a"]})
        fixed, fixes = dp.fix_model(model)
        self.assertEqual([f["type"] for f in fixed["concepts"][0]["fields"]], ["enum", "enum", "enum"])
        self.assertEqual(fixed["concepts"][0]["fields"][0]["enumValues"], ["Travel", "Food", "Equipment"])
        self.assertEqual(fixes[0], {"rule": "field-enum-values-type", "path": "$.concepts[0].fields[0].type", "wrote": "string", "now": "enum"})
        self.assertEqual(_rules(fixes), ["field-enum-values-type"] * 3)
        _idempotent(self, fixed)

    def test_enum_values_on_other_types_or_empty_stay_for_the_validator(self):
        fields = [{"name": "a", "type": "array", "enumValues": ["x"]}, {"name": "b", "type": "int", "enumValues": ["x"]},
                  {"name": "c", "type": "string", "enumValues": []}, {"name": "d", "enumValues": ["x"]},
                  {"name": "e", "type": "enum", "enumValues": ["x"]}, {"name": "f", "type": "string"}]
        model = _model(concepts=[{"name": "T", "fields": fields}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual((fixed, fixes), (model, []))

    def test_a_status_field_of_a_lifecycle_becomes_the_enum_of_its_states(self):
        concept = {"name": "ExpenseRequest", "fields": [{"name": "id", "type": "uuid"}, {"name": "status", "type": "string", "required": True}],
                   "lifecycle": {"statusField": "status", "states": [
                       {"value": "Submitted", "initial": True}, {"value": "Approved", "terminal": True}, {"value": "Rejected", "terminal": True}],
                       "transitions": [{"from": "Submitted", "to": "Approved", "event": "ExpenseApproved"}]}}
        fixed, fixes = dp.fix_model(_model(concepts=[concept]))
        self.assertEqual(fixed["concepts"][0]["fields"][1],
                         {"name": "status", "type": "enum", "required": True, "enumValues": ["Submitted", "Approved", "Rejected"]})
        self.assertEqual(fixes, [{"rule": "lifecycle-status-field-enum", "path": "$.concepts[0].fields[1]", "wrote": {"type": "string"},
                                  "now": {"type": "enum", "enumValues": ["Submitted", "Approved", "Rejected"]}}])
        _idempotent(self, fixed)

    def test_states_written_as_plain_strings_still_fill_the_enum_once_lifecycle_rules_made_them_objects(self):
        concept = {"name": "Expense", "fields": [{"name": "status", "type": "text", "default": "PENDING"}],
                   "lifecycle": {"statusField": "status", "states": ["PENDING", "APPROVED"], "transitions": []}}
        fixed, fixes = dp.fix_model(_model(concepts=[concept]))
        self.assertEqual(fixed["concepts"][0]["fields"][0],
                         {"name": "status", "type": "enum", "default": "PENDING", "enumValues": ["PENDING", "APPROVED"]})
        self.assertEqual(_rules(fixes), ["lifecycle-states-strings", "lifecycle-status-field-enum"])
        _idempotent(self, fixed)

    def test_lifecycle_cases_with_more_than_one_reading_stay(self):
        states = [{"value": "Open"}, {"value": "Done"}]
        cases = {
            "already enum-typed": ({"name": "status", "type": "enum"}, "status", states),
            "enum with its own values": ({"name": "status", "type": "enum", "enumValues": ["Open", "Done", "Late"]}, "status", states),
            "not text": ({"name": "status", "type": "int"}, "status", states),
            "derived": ({"name": "status", "type": "string", "derivedExpression": "x"}, "status", states),
            "default is not a state": ({"name": "status", "type": "string", "default": "Draft"}, "status", states),
            "no such field": ({"name": "state", "type": "string"}, "status", states),
            "duplicate state": ({"name": "status", "type": "string"}, "status", states + [{"value": "Open"}]),
            "no states": ({"name": "status", "type": "string"}, "status", []),
            "state without a value": ({"name": "status", "type": "string"}, "status", [{"value": "Open"}, {"label": "x"}]),
        }
        for label, (field, status_field, lc_states) in cases.items():
            model = _model(concepts=[{"name": "T", "fields": [field], "lifecycle": {"statusField": status_field, "states": lc_states}}])
            fixed, fixes = dp.fix_model(model)
            self.assertEqual((fixed, fixes), (model, []), label)
        twice = _model(concepts=[{"name": "T", "fields": [{"name": "status", "type": "string"}, {"name": "status", "type": "string"}],
                                  "lifecycle": {"statusField": "status", "states": states}}])
        self.assertEqual(dp.fix_model(twice), (twice, []), "two fields named like the status field")
        absent = _model(concepts=[{"name": "T", "fields": [{"name": "status", "type": "string"}], "lifecycle": {"states": states}}])
        self.assertEqual(dp.fix_model(absent), (absent, []), "no statusField written: the author decides")


class WhereResidualTests(unittest.TestCase):
    """c5-glm-1 first drafts, re-ingested with the rules of 2026-12-19: the `where` spellings still refused afterwards
    (`status IN (...)`, `$me.id`, `dueDate < new Date()`), plus a `groupBy` written as one string."""

    CONCEPT = {"name": "WorkOrder", "fields": [{"name": "status", "type": "string"}, {"name": "dueDate", "type": "date"},
                                               {"name": "openedAt", "type": "datetime"}, {"name": "note", "type": "string"}]}

    def _where(self, where):
        fixed, fixes = dp.fix_model(_model(concepts=[self.CONCEPT], queries=[{"name": "Q", "concept": "WorkOrder", "where": where}]))
        return fixed["queries"][0]["where"], fixes

    def test_a_sql_in_list_of_quoted_literals_becomes_the_grammars_in_list(self):
        self.assertEqual(self._where("status IN ('Open', 'InProgress') && dueDate < today()")[0],
                         "status in ['Open', 'InProgress'] && dueDate < today()")
        self.assertEqual(self._where("status in('Open')")[0], "status in ['Open']")
        self.assertEqual(self._where('status IN ("Open","Done")')[0], 'status in ["Open", "Done"]')
        now, fixes = self._where("status IN ('Open', 'Done')")
        self.assertEqual(_rules(fixes), ["query-where-dialect"])
        _idempotent(self, dp.fix_model(_model(concepts=[self.CONCEPT], queries=[{"name": "Q", "concept": "WorkOrder", "where": now}]))[0])

    def test_in_lists_with_more_than_one_reading_stay(self):
        for where in ("status NOT IN ('Open', 'Done')", "status IN (1, 2)", "status IN ('a', b)", "status IN (SELECT x FROM y)",
                      "status in ['Open', 'Done']", "note == 'x IN (\\'a\\')'"):
            self.assertEqual(self._where(where)[0], where, where)

    def test_text_inside_a_literal_is_never_read_as_an_in_list(self):
        where = "note == 'status IN (''a'')'"
        self.assertEqual(self._where(where)[0], where)

    def test_me_is_the_current_user(self):
        self.assertEqual(self._where("status == 'Open' && technicianId == $me.id")[0], "status == 'Open' && technicianId == $user.id")
        self.assertEqual(self._where("technicianId == $me")[0], "technicianId == $user.id")
        self.assertEqual(self._where("technicianId == $me.tenantId")[0], "technicianId == $user.tenantId")
        self.assertEqual(self._where("technicianId == $params.me")[0], "technicianId == $params.me")

    def test_new_date_follows_the_type_of_the_field_it_is_compared_with(self):
        self.assertEqual(self._where("status != 'DONE' && dueDate < new Date()")[0], "status != 'DONE' && dueDate < today()")
        self.assertEqual(self._where("openedAt >= new Date()")[0], "openedAt >= now()")
        for where in ("note < new Date()", "unknownField < new Date()", "status != 'x' && new Date() > dueDate"):
            self.assertEqual(self._where(where)[0], where, where)

    def test_new_date_stays_when_the_concept_is_unknown(self):
        model = _model(queries=[{"name": "Q", "concept": "Nope", "where": "dueDate < new Date()"}])
        self.assertEqual(dp.fix_model(model), (model, []))

    def test_a_group_by_written_as_one_name_becomes_a_list(self):
        model = _model(concepts=[self.CONCEPT], queries=[{"name": "Q", "concept": "WorkOrder", "groupBy": "status"}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual(fixed["queries"][0]["groupBy"], ["status"])
        self.assertEqual(fixes, [{"rule": "query-groupby-string", "path": "$.queries[0].groupBy", "wrote": "status", "now": ["status"]}])
        _idempotent(self, fixed)
        for stays in ("status, dueDate", "", "two words", 3):
            keep = _model(concepts=[self.CONCEPT], queries=[{"name": "Q", "concept": "WorkOrder", "groupBy": stays}])
            self.assertEqual(dp.fix_model(keep), (keep, []), repr(stays))


SALES = "git+https://github.com/MarceloGiazzon/NPR.git//packs/sales@sales-3.0.0"
CONTACTS = "git+https://github.com/MarceloGiazzon/NPR.git//packs/contacts@contacts-2.0.0"


class ProvidesNamedItemsTests(unittest.TestCase):
    """`provides.roles|capabilities|network` take plain names; an AI wrote `{"name": "sendMail", "type": "email"}` in three
    rounds in a row (c5-glm-2 n-intake/with) and the pack kept "requiring" a capability the app had in fact declared."""

    def test_objects_with_a_name_become_the_names(self):
        model = _model(provides={"capabilities": [{"name": "sendMail", "type": "email"}, "audit"],
                                 "network": [{"name": "smtp.example.com"}]}, packs=[{"from": CONTACTS}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual(fixed["provides"], {"capabilities": ["sendMail", "audit"], "network": ["smtp.example.com"]})
        self.assertEqual(_rules(fixes), ["provides-items-to-names", "provides-items-to-names"])
        self.assertEqual([f["path"] for f in fixes], ["$.provides.capabilities", "$.provides.network"])
        _idempotent(self, fixed)

    def test_a_name_written_twice_is_kept_once(self):
        model = _model(provides={"roles": [{"name": "Admin"}, "Admin", {"name": "Clerk", "x": 1}]})
        fixed, _ = dp.fix_model(model)
        self.assertEqual(fixed["provides"], {"roles": ["Admin", "Clerk"]})

    def test_cases_with_more_than_one_reading_stay_for_the_author(self):
        cases = {
            "an object without a name": _model(provides={"capabilities": [{"type": "email"}]}),
            "a name that is not text": _model(provides={"capabilities": [{"name": 1}]}),
            "an empty name": _model(provides={"capabilities": [{"name": ""}]}),
            "one item that is a number among objects": _model(provides={"roles": [{"name": "A"}, 1]}),
            "an item that is a list": _model(provides={"roles": [["A"]]}),
            "a list that is already plain names": _model(provides={"capabilities": ["sendMail"]}),
            "a list that is not a list": _model(provides={"capabilities": {"name": "sendMail"}}),
            "a provides that is not an object": _model(provides="sendMail"),
            "roleBindings is not a names list": _model(provides={"roleBindings": {"a": "B"}}),
        }
        for label, model in cases.items():
            self.assertEqual(dp.fix_model(model), (model, []), label)


class NestedRoleBindingsTests(unittest.TestCase):
    """`provides.roleBindings` is flat (pack role -> the app's own role). An AI wrote it grouped by pack in 3 rounds of 2 cells
    (c5-glm-1 rep2 n-sales-steer, c5-glm-3 rep1 n-sales-with) and the app then bound none of the pack roles."""

    def test_roles_grouped_by_pack_are_merged_into_one_flat_object(self):
        model = _model(provides={"roleBindings": {
            "sales": {"accountant": "ShopAccountant", "salesManager": "ShopManager"},
            "contacts": {"contactManager": "ShopContacts"}}}, packs=[{"from": SALES}, {"from": CONTACTS}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual(fixed["provides"]["roleBindings"],
                         {"accountant": "ShopAccountant", "salesManager": "ShopManager", "contactManager": "ShopContacts"})
        self.assertEqual(fixes, [{"rule": "role-bindings-flatten", "path": "$.provides.roleBindings",
                                  "wrote": "roleBindings{pack: {role: appRole}}", "now": "roleBindings{role: appRole}"}])
        _idempotent(self, fixed)

    def test_the_same_role_bound_to_the_same_app_role_under_two_packs_is_fine(self):
        model = _model(provides={"roleBindings": {"sales": {"admin": "Boss"}, "contacts": {"admin": "Boss", "clerk": "Staff"}}})
        fixed, _ = dp.fix_model(model)
        self.assertEqual(fixed["provides"]["roleBindings"], {"admin": "Boss", "clerk": "Staff"})

    def test_cases_with_more_than_one_reading_stay_for_the_author(self):
        cases = {
            "a role bound to two different app roles": {"sales": {"admin": "A"}, "contacts": {"admin": "B"}},
            "a flat object": {"admin": "Boss"},
            "flat and grouped entries mixed": {"admin": "Boss", "sales": {"clerk": "Staff"}},
            "an empty group": {"sales": {}},
            "a binding to a non-text role": {"sales": {"admin": 1}},
            "a binding to an empty role": {"sales": {"admin": ""}},
            "a group inside a group": {"sales": {"x": {"admin": "Boss"}}},
            "an empty roleBindings": {},
        }
        for label, bindings in cases.items():
            model = _model(provides={"roleBindings": bindings})
            self.assertEqual(dp.fix_model(model), (model, []), label)

    def test_a_provides_without_role_bindings_or_not_an_object_is_left_alone(self):
        for provides in ({"roles": ["A"]}, "x", ["a"], None):
            model = _model(provides=provides)
            self.assertEqual(dp.fix_model(model), (model, []), repr(provides))


class PackProvidesTests(unittest.TestCase):
    """`provides` is the APP's, so only the model root takes it; AIs write it inside the `packs[]` entry it serves
    (glm-4.7-flash c5 bench: 18 of 31 stored pack models), and the validator then says the app binds none of the pack's roles."""

    def test_provides_written_inside_a_pack_entry_moves_to_the_model_root(self):
        bindings = {"accountant": "Accountant", "salesManager": "Manager", "salesRep": "SalesRep"}
        model = _model(packs=[{"from": CONTACTS}, {"from": SALES, "provides": {"roleBindings": dict(bindings)}}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual(fixed["packs"], [{"from": CONTACTS}, {"from": SALES}])
        self.assertEqual(fixed["provides"], {"roleBindings": bindings})
        self.assertEqual(fixes, [{"rule": "pack-provides-to-root", "path": "$.packs[1].provides",
                                  "wrote": "packs[1].provides", "now": "$.provides (the app's own, at the model root)"}])
        _idempotent(self, fixed)

    def test_entries_merge_into_the_root_provides_and_into_each_other(self):
        model = _model(provides={"roles": ["Admin"], "roleBindings": {"approver": "Boss"}},
                       packs=[{"from": CONTACTS, "provides": {"roles": ["Admin", "Clerk"], "roleBindings": {"requester": "Staff"}}},
                              {"$ref": "./x.pack.json", "provides": {"capabilities": ["mail"], "roleBindings": {"approver": "Boss"}}}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual(fixed["provides"], {"roles": ["Admin", "Clerk"], "roleBindings": {"approver": "Boss", "requester": "Staff"},
                                             "capabilities": ["mail"]})
        self.assertEqual(fixed["packs"], [{"from": CONTACTS}, {"$ref": "./x.pack.json"}])
        self.assertEqual(_rules(fixes), ["pack-provides-to-root", "pack-provides-to-root"])
        _idempotent(self, fixed)

    def test_cases_with_more_than_one_reading_stay_for_the_author(self):
        cases = {
            "one role bound to two app roles": _model(provides={"roleBindings": {"a": "X"}},
                                                      packs=[{"from": SALES, "provides": {"roleBindings": {"a": "Y"}}}]),
            "a key the schema does not know": _model(packs=[{"from": SALES, "provides": {"roleBinding": {"a": "X"}}}]),
            "roleBindings that is a list": _model(packs=[{"from": SALES, "provides": {"roleBindings": ["a"]}}]),
            "a binding to a non-text role": _model(packs=[{"from": SALES, "provides": {"roleBindings": {"a": 1}}}]),
            "roles that are not texts": _model(packs=[{"from": SALES, "provides": {"roles": [1]}}]),
            "an empty provides": _model(packs=[{"from": SALES, "provides": {}}]),
            "a provides that is not an object": _model(packs=[{"from": SALES, "provides": ["a"]}]),
            "a root provides that is not an object": _model(provides="x", packs=[{"from": SALES, "provides": {"roles": ["A"]}}]),
            "root roles that are not a list": _model(provides={"roles": "A"}, packs=[{"from": SALES, "provides": {"roles": ["B"]}}]),
        }
        for label, model in cases.items():
            self.assertEqual(dp.fix_model(model), (model, []), label)

    def test_a_clear_entry_still_moves_when_another_one_has_more_than_one_reading(self):
        model = _model(packs=[{"from": CONTACTS, "provides": {"roleBindings": {"a": "X"}}},
                              {"from": SALES, "provides": {"roleBindings": {"a": "Y"}}}])
        fixed, fixes = dp.fix_model(model)
        self.assertEqual(fixed["provides"], {"roleBindings": {"a": "X"}})
        self.assertEqual(fixed["packs"][0], {"from": CONTACTS})
        self.assertEqual(fixed["packs"][1], {"from": SALES, "provides": {"roleBindings": {"a": "Y"}}})
        self.assertEqual([f["path"] for f in fixes], ["$.packs[0].provides"])

    def test_a_model_without_packs_or_with_a_root_provides_only_is_untouched(self):
        for model in (_model(), _model(packs=[{"from": SALES}], provides={"roleBindings": {"a": "X"}}), _model(packs="x")):
            self.assertEqual(dp.fix_model(model), (model, []))


if __name__ == "__main__":
    unittest.main()
