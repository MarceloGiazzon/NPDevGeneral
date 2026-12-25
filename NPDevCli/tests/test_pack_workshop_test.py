"""FORM P6-T3: `npdev pack workshop test` -- the status ladder (valid, composes, secure) and its verdict + feedback."""

from __future__ import annotations

import importlib.util
import json
import sys
import tempfile
import unittest
from unittest import mock
from pathlib import Path

CLI_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CLI_DIR))
import npdev_model_map  # noqa: E402
import npdev_pack_workshop as ws  # noqa: E402


def _pack(pack="leads", version="1.0.0", **extra):
    doc = {"dslVersion": "3.0.0", "pack": pack, "version": version,
           "concepts": [{"name": "Lead", "access": {"read": "true", "write": "true"},
                         "fields": [{"name": "id", "type": "uuid", "id": True, "required": True}]}]}
    doc.update(extra)
    return doc


def _put(root: Path, doc: dict, area="crm", handoff=None) -> Path:
    folder = root / "packs" / area / doc["pack"] / doc["version"]
    folder.mkdir(parents=True)
    (folder / "pack.json").write_text(json.dumps(doc), encoding="utf-8")
    if handoff is not None:
        (folder / "handoff.json").write_text(json.dumps(handoff), encoding="utf-8")
    return folder


def _ok_report(model, report_path):
    return {"status": "passed", "diagnostics": []}


def _update_ok(model):
    return True, ""


def _no_boot(cli, consumer, env):
    raise ws.BootUnavailable("test: no boot here")


class _FakeCli:
    """Just enough of the CLI module for assemble_consumer: the Build root."""

    def __init__(self, root: Path):
        self._build = root / "Build"

    def _ai_build_root(self):
        return self._build


class LadderTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)

    def run_ladder(self, pack="leads", version=None, validate=_ok_report, update=_update_ok):
        return ws.test_pack(None, self.root, pack, version, stamp="20261114-100000", validate=validate, update=update,
                            derive_probes=False)

    def steps(self, verdict):
        return {s["step"]: s["result"] for s in verdict["steps"]}

    def test_clean_pack_reaches_secure_and_says_rung_four_was_not_run(self):
        _put(self.root, _pack())
        verdict = self.run_ladder()
        self.assertEqual(verdict["status"], "secure")
        self.assertEqual(self.steps(verdict), {"static": "pass", "compose": "pass", "access-lint": "pass", "behavior-probes": "skipped"})
        written = json.loads((Path(verdict["_run"]) / "verdict.json").read_text(encoding="utf-8"))
        self.assertEqual(written["status"], "secure")
        self.assertNotIn("_run", written)

    def test_static_failure_rejects_and_writes_feedback_lines(self):
        _put(self.root, _pack(signature="x"))
        verdict = self.run_ladder()
        self.assertEqual(verdict["status"], "rejected")
        self.assertEqual(self.steps(verdict), {"static": "fail"})
        self.assertTrue(any("signature" in line for line in verdict["feedbackForAi"]))

    def test_secret_in_pack_is_rejected(self):
        _put(self.root, _pack(description="password = hunter2hunter2hunter2 token=AKIAABCDEFGHIJKLMNOP"))
        verdict = self.run_ladder()
        self.assertEqual(verdict["status"], "rejected")

    def test_field_named_access_key_holding_an_object_is_not_a_secret(self):
        doc = _pack()
        doc["concepts"][0]["fields"].append({"name": "accessKey", "type": "string"})
        doc["domainTypes"] = [{"name": "Chave", "accessKey": {"digits": 44}}]
        _put(self.root, doc)
        self.assertEqual(self.run_ladder()["status"], "secure")

    def test_scalar_secret_assignment_is_still_caught_next_to_object_properties(self):
        _put(self.root, _pack(description='config {"accessKey": {"a": 1}} then api_key = "sk_live_abcdefghijklmnop1234"'))
        self.assertEqual(self.run_ladder()["status"], "rejected")

    def test_handoff_checklist_answered_no_is_rejected(self):
        handoff = {"schemaVersion": "npdev-pack-handoff.v1", "pack": "leads", "version": "1.0.0",
                   "checklist": [{"id": "own-record-write-null-owner", "answer": "no"}], "limits": ["x"]}
        _put(self.root, _pack(), handoff=handoff)
        verdict = self.run_ladder()
        self.assertEqual(verdict["status"], "rejected")
        self.assertIn("own-record-write-null-owner", verdict["feedbackForAi"][0])

    def test_requires_of_the_wrong_shape_is_a_compose_rejection_not_a_crash(self):
        # 2026-11-26 bench: an AI wrote `requires` as a list of pack ids and test_pack died with AttributeError
        _put(self.root, _pack(requires=["identity"]))
        verdict = self.run_ladder()
        self.assertEqual(verdict["status"], "rejected")
        self.assertEqual(self.steps(verdict), {"static": "pass", "compose": "fail"})
        self.assertIn("go in `packs`", verdict["feedbackForAi"][0])

    def test_validator_error_rejects_at_compose_with_the_diagnostic(self):
        _put(self.root, _pack())

        def failing(model, report_path):
            return {"status": "failed", "diagnostics": [{"severity": "error", "path": "concepts[0]", "message": "bad thing",
                                                          "suggestedFix": "do this"}]}
        verdict = self.run_ladder(validate=failing)
        self.assertEqual(verdict["status"], "rejected")
        self.assertEqual(self.steps(verdict), {"static": "pass", "compose": "fail"})
        self.assertEqual(verdict["feedbackForAi"], ["concepts[0] - bad thing - do this"])

    def test_compose_failure_also_carries_the_lint_fix(self):
        doc = _pack()
        doc["concepts"][0]["rollups"] = [{"field": "total", "from": "LeadLine"}]
        _put(self.root, doc)

        def failing(model, report_path):
            return {"status": "failed", "diagnostics": [{"severity": "error", "path": "x", "message": "unknown concept 'LeadLine'"}]}
        verdict = self.run_ladder(validate=failing)
        self.assertEqual(self.steps(verdict)["compose"], "fail")
        self.assertEqual(len(verdict["feedbackForAi"]), 2)
        self.assertIn("leads::LeadLine", verdict["feedbackForAi"][1])

    def test_no_validator_on_this_machine_is_not_a_rejection(self):
        _put(self.root, _pack())
        verdict = self.run_ladder(validate=lambda model, report: None)
        self.assertEqual(verdict["status"], "valid")
        self.assertEqual(self.steps(verdict)["compose"], "skipped")

    def test_missing_dependency_is_rejected_naming_it(self):
        _put(self.root, _pack(packs=[{"pack": "ghost-pack", "version": "1.0.0"}]))
        verdict = self.run_ladder()
        self.assertEqual(verdict["status"], "rejected")
        self.assertIn("ghost-pack", verdict["feedbackForAi"][0])

    def test_dependency_in_workshop_is_composed_and_lock_updated(self):
        _put(self.root, _pack("base-thing"))
        _put(self.root, _pack("leads", packs=[{"pack": "base-thing", "version": "1.0.0"}]))
        seen = []
        verdict = self.run_ladder(update=lambda model: (seen.append(model.name) or True, ""))
        self.assertEqual(verdict["status"], "secure")
        self.assertEqual(seen, ["model.json"])
        model = json.loads((Path(verdict["_run"]) / "compose" / "model.json").read_text(encoding="utf-8"))
        self.assertEqual([p["as"] for p in model["packs"]], ["base-thing", "leads"])

    def test_roles_in_the_scratch_model_grant_every_composed_packs_concepts(self):
        base = _pack("base-thing")
        base["concepts"][0]["name"] = "Address"
        _put(self.root, base)
        _put(self.root, _pack("leads", packs=[{"pack": "base-thing", "version": "1.0.0"}],
                              requires={"roles": ["salesRep"]}))
        verdict = self.run_ladder()
        model = json.loads((Path(verdict["_run"]) / "compose" / "model.json").read_text(encoding="utf-8"))
        self.assertEqual(sorted(model["roles"][0]["concepts"]), ["base-thing::Address", "leads::Lead"])

    def test_a_scope_the_properties_name_but_no_pack_declares_is_declared_by_the_consumer(self):
        # tracing@2.0.0 sets its properties at `tenant` and declares no propertyScopes: the host application declares the scope, so
        # the scratch consumer does (the push gate's probe already did); a scope the pack declares itself is not declared twice
        props = [{"name": "t.on", "type": "boolean", "default": True, "settableAt": ["tenant", "desk"]}]
        _put(self.root, _pack("tracer", properties=props, propertyScopes=[{"name": "desk", "from": "$user.desk"}]))
        verdict = self.run_ladder("tracer")
        model = json.loads((Path(verdict["_run"]) / "compose" / "model.json").read_text(encoding="utf-8"))
        self.assertEqual(model["propertyScopes"], [{"name": "tenant"}])

    def test_no_scope_is_added_when_no_property_names_one(self):
        _put(self.root, _pack("plain-thing"))
        verdict = self.run_ladder("plain-thing")
        model = json.loads((Path(verdict["_run"]) / "compose" / "model.json").read_text(encoding="utf-8"))
        self.assertNotIn("propertyScopes", model)

    def test_unresolvable_composition_is_rejected(self):
        _put(self.root, _pack("base-thing"))
        _put(self.root, _pack("leads", packs=[{"pack": "base-thing", "version": "1.0.0"}]))
        verdict = self.run_ladder(update=lambda model: (False, "line one\nversion conflict on base-thing"))
        self.assertEqual(verdict["status"], "rejected")
        self.assertIn("version conflict", verdict["feedbackForAi"][0])

    def test_a_schema_refusal_reaches_the_authoring_ai_with_its_real_problems(self):
        # REG-361: `npdev pack update` answers with a JSON document; the workshop used to keep its last line ("}")
        # and tell the AI only "the dependencies could not be resolved together". (The wave-1 packs themselves are
        # not yet re-authored: REG-361 stays open for that; this pins only the feedback text.)
        refusal = json.dumps({
            "status": "failed",
            "error": "Model schema validation failed for the composed pack model\r\n"
                     " - $.concepts[1]: $.concepts[1]: property 'truthLevel' is not defined in the schema and the schema "
                     "does not allow additional properties Suggested fix: Adjust the 'truthLevel' property so it matches the canonical schema.\r\n"
                     " - $.dslVersion: $.dslVersion: must be the constant value '3.0.0' Suggested fix: Update the model so it satisfies the schema.\r\n"
                     " - $: $: property 'autoPanels' is not defined in the schema",
        }, indent=2)
        _put(self.root, _pack("base-thing"))
        _put(self.root, _pack("leads", packs=[{"pack": "base-thing", "version": "1.0.0"}]))
        verdict = self.run_ladder(update=lambda model: (False, refusal))
        self.assertEqual(verdict["status"], "rejected")
        feedback = verdict["feedbackForAi"]
        self.assertEqual(len(feedback), 3, feedback)
        self.assertTrue(feedback[0].startswith("$.concepts[1] - property 'truthLevel' is not defined"), feedback[0])
        self.assertIn("Adjust the 'truthLevel' property", feedback[0])
        self.assertIn("must be the constant value '3.0.0'", feedback[1])
        self.assertIn("'autoPanels'", feedback[2])
        self.assertFalse(any("could not be resolved together" in line for line in feedback),
                         "a schema refusal must not be reported as an unresolvable dependency")

    def test_a_one_sentence_version_refusal_reaches_the_ai_as_it_is(self):
        # 2026-11-26 bench: a version constraint the composition cannot meet is ONE sentence, not a list of schema
        # problems; the workshop again said "could not be resolved together - }" and the AI could not act on it
        refusal = json.dumps({"status": "failed", "error": (
            "build/runs/messaging@1.0.1/compose/model.json /packs: Pack 'notification' requires at least 1.0.0 (highest "
            "of: messaging needs ^1.0 via app -> messaging); the local copy declares 2.0.0 -- run 'npdev pack update' after "
            "replacing the local pack.json, or relax a constraint")}, indent=2)
        _put(self.root, _pack("base-thing"))
        _put(self.root, _pack("leads", packs=[{"pack": "base-thing", "version": "1.0.0"}]))
        feedback = self.run_ladder(update=lambda model: (False, refusal))["feedbackForAi"]
        self.assertEqual(len(feedback), 1, feedback)
        self.assertTrue(feedback[0].startswith("pack.json packs - /packs: Pack 'notification' requires"), feedback[0])
        self.assertIn("the local copy declares 2.0.0", feedback[0])
        self.assertNotIn("model.json", feedback[0])
        self.assertNotIn("could not be resolved together", feedback[0])

    def test_unqualified_rollup_is_a_lint_error(self):
        doc = _pack()
        doc["concepts"][0]["rollups"] = [{"field": "total", "from": "LeadLine"}]
        _put(self.root, doc)
        verdict = self.run_ladder()
        self.assertEqual(verdict["status"], "rejected")
        self.assertEqual(self.steps(verdict)["access-lint"], "fail")
        self.assertIn("leads::LeadLine", verdict["feedbackForAi"][0])

    def test_own_record_write_without_null_alternative_is_a_lint_error(self):
        doc = _pack()
        doc["concepts"][0]["access"] = {"read": "true", "write": "role('rep') && owner == $user.id"}
        _put(self.root, doc)
        verdict = self.run_ladder()
        self.assertEqual(verdict["status"], "rejected")
        self.assertIn("owner == null", verdict["feedbackForAi"][0])

    def test_an_owner_field_that_defaults_to_the_caller_needs_no_null_alternative(self):
        # helpdesk Ticket.requesterId (defaultExpression $user.id): the real runtime fills the default before the row check, so a
        # requester who leaves it blank is accepted (201, their own id) -- measured 2026-12-03; it was reported as a lint ERROR
        doc = _pack()
        doc["concepts"][0]["fields"].append({"name": "owner", "type": "string", "defaultExpression": "$user.id"})
        doc["concepts"][0]["access"] = {"read": "true", "write": "role('rep') && owner == $user.id"}
        _put(self.root, doc)
        verdict = self.run_ladder()
        self.assertEqual(self.steps(verdict)["access-lint"], "pass", verdict.get("feedbackForAi"))

    def test_an_owner_field_with_any_other_default_still_needs_the_null_alternative(self):
        doc = _pack()
        doc["concepts"][0]["fields"].append({"name": "owner", "type": "string", "default": "nobody"})
        doc["concepts"][0]["access"] = {"read": "true", "write": "role('rep') && owner == $user.id"}
        _put(self.root, doc)
        verdict = self.run_ladder()
        self.assertEqual(self.steps(verdict)["access-lint"], "fail")
        self.assertIn("owner == null", verdict["feedbackForAi"][0])

    def test_delete_rule_is_not_held_to_the_own_record_null_rule(self):
        """REG-364: a delete never sees a null owner, so access.delete needs no '== null' alternative."""
        doc = _pack()
        doc["concepts"][0]["access"] = {"read": "true", "write": "true",
                                        "delete": "role('rep') && owner == $user.id && status != 'POSTED'"}
        _put(self.root, doc)
        verdict = self.run_ladder()
        self.assertEqual(verdict["status"], "secure")
        self.assertFalse([line for line in verdict.get("feedbackForAi", []) if "owner == null" in line])

    def test_cascade_under_a_delete_rule_is_a_warning_naming_the_parent(self):
        """REG-364: onDelete cascade removes children without their own rules, so the child's delete rule is bypassed."""
        doc = _pack()
        doc["concepts"].append({
            "name": "LeadLine", "access": {"read": "true", "write": "true", "delete": "role('rep')"},
            "fields": [{"name": "id", "type": "uuid", "id": True, "required": True},
                       {"name": "leadId", "type": "reference", "reference": {"target": "leads::Lead", "onDelete": "cascade"}}]})
        _put(self.root, doc)
        verdict = self.run_ladder()
        self.assertEqual(verdict["status"], "secure")
        text = " ".join(verdict["feedbackForAi"])
        self.assertIn("LeadLine.access.delete", text)
        self.assertIn("onDelete cascade", text)

    def test_concept_without_access_is_a_warning_not_a_failure(self):
        doc = _pack()
        del doc["concepts"][0]["access"]
        _put(self.root, doc)
        verdict = self.run_ladder()
        self.assertEqual(verdict["status"], "secure")
        self.assertTrue(verdict["feedbackForAi"][0].startswith("(warning) Lead.access"))

    def test_highest_version_is_tested_by_default_and_a_named_one_on_request(self):
        _put(self.root, _pack(version="1.2.0"))
        _put(self.root, _pack(version="1.10.0"))
        self.assertEqual(self.run_ladder()["version"], "1.10.0")
        self.assertEqual(self.run_ladder(version="1.2.0")["version"], "1.2.0")

    # ---- rung 4: probes ------------------------------------------------------------------------------------------

    def _probe(self, **over):
        doc = {"schemaVersion": "npdev-pack-probe.v1", "pack": "leads",
               "users": [{"name": "rep", "role": "REP"}, {"name": "plain"}],
               "steps": [{"name": "rep creates", "as": "rep", "method": "POST", "path": "/api/leads",
                          "body": {"code": "L-${rand}"}, "expect": {"status": 201}, "save": {"leadId": "id"}},
                         {"name": "plain denied", "as": "plain", "method": "GET", "path": "/api/leads/${leadId}",
                          "expect": {"status": 403}}]}
        doc.update(over)
        return doc

    def _put_probe(self, folder: Path, doc, name="basic.json"):
        (folder / "probes").mkdir(exist_ok=True)
        (folder / "probes" / name).write_text(json.dumps(doc), encoding="utf-8")

    def _boot(self, record):
        def boot(cli, consumer, env):
            record["consumer"], record["env"], record["stopped"] = consumer, env, False

            def stop():
                record["stopped"] = True
            return "http://probe.invalid", stop
        return boot

    def ladder4(self, boot, call, version=None, exposure=None):
        return ws.test_pack(_FakeCli(self.root), self.root, "leads", version, stamp="20261114-100000", validate=_ok_report,
                            update=_update_ok, boot=boot, probe_call=call, exposure=exposure)

    def test_no_probes_means_skipped_and_never_probed(self):
        _put(self.root, _pack())
        verdict = self.run_ladder()
        self.assertEqual(verdict["status"], "secure")
        self.assertIn("no probes", [s for s in verdict["steps"] if s["step"] == "behavior-probes"][0]["detail"])

    def test_probes_pass_reaches_probed_and_stops_the_app(self):
        folder = _put(self.root, _pack())
        self._put_probe(folder, self._probe())
        record = {}
        answers = iter([(201, {"id": "n1"}), (403, {"error": "no"})])
        verdict = self.ladder4(self._boot(record), lambda key, method, path, body: next(answers))
        self.assertEqual(verdict["status"], "probed")
        self.assertTrue(record["stopped"])
        self.assertEqual(self.steps(verdict)["behavior-probes"], "pass")
        self.assertEqual(self.steps(verdict)["exposure-matrix"], "skipped")
        self.assertIn("=dev:rep:REP;", record["env"]["NPDEV_AUTH_API_KEYS"])
        self.assertEqual(record["env"]["NPDEV_AUTH_API_KEYS"], record["env"]["NPDEV_AUTH_APIKEYS"])

    # ---- the pack's model map (REG-368): evidence from the consumer the run generated, never a verdict ------------------

    def _boot_with_graph(self, record):
        def boot(cli, consumer, env):
            meta = Path(consumer["outputRoot"]) / "App" / "npdev-generated" / "src" / "main" / "resources" / "npdev"
            meta.mkdir(parents=True)
            (meta / "model-graph.json").write_text("{}", encoding="utf-8")
            record["stopped"] = False

            def stop():
                record["stopped"] = True
            return "http://probe.invalid", stop
        return boot

    def _model_map_run(self, bake, boot=None):
        folder = _put(self.root, _pack())
        self._put_probe(folder, self._probe())
        record = {}
        answers = iter([(201, {"id": "n1"}), (403, {"error": "no"})])
        with mock.patch.object(npdev_model_map, "bake", bake):
            verdict = self.ladder4(boot or self._boot_with_graph(record), lambda key, method, path, body: next(answers))
        return verdict, record

    def test_a_consumer_generated_with_the_model_map_records_a_model_map_step_the_verdict_schema_accepts(self):
        def bake(app, out, pack=None, view_path=None):
            out.parent.mkdir(parents=True, exist_ok=True)
            out.write_text("<html></html>", encoding="utf-8")
            return {"concepts": 3}
        verdict, record = self._model_map_run(bake)
        step = [s for s in verdict["steps"] if s["step"] == "model-map"][0]
        self.assertEqual((step["result"], step["evidence"], step["detail"]), ("pass", "model-map/model-map.html", "3 concept(s) drawn"))
        map_dir = self.root / "runs" / "leads@1.0.0" / "20261114-100000" / "model-map"
        self.assertTrue((map_dir / "model-map.html").is_file())
        self.assertEqual((map_dir / "model-graph.json").read_text(encoding="utf-8"), "{}")   # the consumer's graph, byte for byte
        self.assertEqual(verdict["status"], "probed")
        self.assertTrue(record["stopped"])

    def test_a_model_map_that_cannot_be_baked_is_a_skipped_step_and_changes_no_verdict(self):
        def bake(app, out, pack=None, view_path=None):
            raise RuntimeError("no page template")
        verdict, record = self._model_map_run(bake)
        step = [s for s in verdict["steps"] if s["step"] == "model-map"][0]
        self.assertEqual(step["result"], "skipped")
        self.assertIn("no page template", step["detail"])
        self.assertEqual(verdict["status"], "probed")

    def test_a_consumer_without_a_model_graph_records_no_model_map_step(self):
        def bake(app, out, pack=None, view_path=None):
            raise AssertionError("must not be called: there is no graph")
        record = {}
        verdict, _ = self._model_map_run(bake, boot=self._boot(record))
        self.assertNotIn("model-map", self.steps(verdict))
        self.assertEqual(verdict["status"], "probed")

    # ---- rung 4b: the exposure matrix, run with the probe identities' static API keys while the consumer is still up ----

    def _probed_with(self, exposure):
        folder = _put(self.root, _pack())
        self._put_probe(folder, self._probe())
        record = {}
        answers = iter([(201, {"id": "n1"}), (403, {"error": "no"})])
        seen = {}

        def matrix(base_url, app_dir, users, keys):
            seen.update(base_url=base_url, app_dir=app_dir, users=users, keys=keys, stopped=record.get("stopped"))
            return exposure if isinstance(exposure, dict) else exposure()
        verdict = self.ladder4(self._boot(record), lambda key, method, path, body: next(answers), exposure=matrix)
        return verdict, record, seen

    def test_a_clean_matrix_passes_the_rung_and_runs_while_the_app_is_up(self):
        verdict, record, seen = self._probed_with({"routes": 2, "matrix": {"leads_leads": {"rep": {"read": 200, "rows": 1}}},
                                                   "violations": [], "warnings": []})
        self.assertEqual(verdict["status"], "probed")
        self.assertEqual(self.steps(verdict)["exposure-matrix"], "pass")
        self.assertFalse(seen["stopped"], "the matrix must read the app BEFORE it is stopped")
        self.assertTrue(record["stopped"])
        self.assertEqual(seen["base_url"], "http://probe.invalid")
        self.assertEqual(Path(seen["app_dir"]).name, "App")
        self.assertEqual({u["name"] for u in seen["users"]}, set(seen["keys"]))
        evidence = json.loads((Path(verdict["_run"]) / "exposure-matrix.json").read_text(encoding="utf-8"))
        self.assertEqual(evidence["violations"], [])

    def test_a_violation_rejects_the_pack_with_feedback_and_still_stops_the_app(self):
        verdict, record, _ = self._probed_with({"routes": 1, "matrix": {}, "warnings": [],
                                                "violations": ["plain reads 3 row(s) of SYSTEM concept credentials (must be closed to everyone)"]})
        self.assertEqual(verdict["status"], "rejected")
        self.assertEqual(self.steps(verdict)["behavior-probes"], "pass")
        self.assertEqual(self.steps(verdict)["exposure-matrix"], "fail")
        self.assertTrue(record["stopped"])
        self.assertTrue(any("exposure matrix - plain reads 3 row(s) of SYSTEM concept credentials" in line and "access.read" in line
                            for line in verdict["feedbackForAi"]), verdict["feedbackForAi"])

    def test_a_sensitive_looking_name_is_a_warning_not_a_rejection(self):
        verdict, _, _ = self._probed_with({"routes": 1, "matrix": {}, "violations": [],
                                           "warnings": ["rep reads 2 row(s) of sensitive therapy_sessions"]})
        self.assertEqual(verdict["status"], "probed")
        self.assertEqual(self.steps(verdict)["exposure-matrix"], "pass")
        self.assertTrue(any(line.startswith("(warning) exposure matrix - rep reads 2 row(s) of sensitive therapy_sessions")
                            for line in verdict["feedbackForAi"]))

    def test_a_matrix_that_cannot_run_is_a_skipped_rung_never_a_crash(self):
        def boom():
            raise RuntimeError("connection refused")
        verdict, record, _ = self._probed_with(boom)
        self.assertEqual(verdict["status"], "probed")
        step = [s for s in verdict["steps"] if s["step"] == "exposure-matrix"][0]
        self.assertEqual(step["result"], "skipped")
        self.assertIn("RuntimeError: connection refused", step["detail"])
        self.assertTrue(record["stopped"])

    def test_a_locked_consumer_data_folder_skips_the_rung_and_says_why(self):
        """A previous test's java process still holds the H2 file: the delete fails on Windows. That must not boot on the stale schema."""
        import shutil
        folder = _put(self.root, _pack())
        self._put_probe(folder, self._probe())
        real = shutil.rmtree

        def flaky(path, *args, **kwargs):
            if Path(path).name == "data":
                raise PermissionError("sharing violation")
            return real(path, *args, **kwargs)
        record = {}
        with mock.patch.object(ws.shutil, "rmtree", flaky):
            verdict = self.ladder4(self._boot(record), lambda key, method, path, body: (200, {}))
        step = [s for s in verdict["steps"] if s["step"] == "behavior-probes"][0]
        self.assertEqual(step["result"], "skipped")
        self.assertIn("sharing violation", step["detail"])
        self.assertNotIn("consumer", record, "the app must not boot when its old data could not be removed")

    def test_the_default_matrix_authenticates_every_identity_with_its_own_static_key(self):
        import http.server
        import threading
        keys = {"admin1": "probe-aaa", "rep": "probe-bbb"}
        rows_by_key = {"probe-aaa": 3, "probe-bbb": 1}
        asked = []

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                key = self.headers.get("X-Api-Key")
                asked.append((self.path, key, self.headers.get("Authorization")))
                if self.path.startswith("/api/concepts/leads_leads") and key in rows_by_key:
                    body = json.dumps({"content": [{"id": "x"}], "totalElements": rows_by_key[key]}).encode("utf-8")
                    self.send_response(200)
                else:
                    body = b"{}"
                    self.send_response(404)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            app = Path(tempfile.mkdtemp(dir=self.root)) / "App"
            generated = app / "npdev-generated"
            generated.mkdir(parents=True)
            (generated / "meta.json").write_text('{"paths": ["/api/concepts/leads_leads", "/api/concepts/leads_leads/{id}"]}', encoding="utf-8")
            result = ws._default_exposure(f"http://127.0.0.1:{server.server_address[1]}", app,
                                          [{"name": "admin1", "role": "ADMIN"}, {"name": "rep", "role": "REP"}], keys)
        finally:
            server.shutdown()
            server.server_close()
        self.assertEqual(result["violations"], [], result)
        self.assertEqual(result["warnings"], [])
        self.assertEqual(result["matrix"]["leads_leads"]["admin1"]["rows"], 3)
        self.assertEqual(result["matrix"]["leads_leads"]["rep"]["rows"], 1)
        self.assertTrue(asked and all(auth is None and key in keys.values() for _, key, auth in asked), asked)

    # ---- rung 4 without the authoring AI: probes derived from the pack's own declarations ---------------------------

    def _derivable_pack(self):
        doc = _pack()
        doc["concepts"][0]["access"] = {"read": "$user.roles.contains(role('rep')) || $user.roles.contains('ADMIN')",
                                        "write": "$user.roles.contains(role('rep'))"}
        doc["concepts"][0]["fields"].append({"name": "code", "type": "string", "required": True, "maxLength": 40})
        return _put(self.root, doc)

    def _boot_with_metadata(self, record):
        def boot(cli, consumer, env):
            meta = Path(consumer["outputRoot"]) / "App" / "npdev-generated" / "src" / "main" / "resources" / "npdev"
            meta.mkdir(parents=True)
            (meta / "compiled-metadata.json").write_text(json.dumps({"catalogs": {"invocations": [
                {"kind": "createDirect", "concept": "leads::Lead", "path": "/api/concepts/leads_leads"},
                {"kind": "read", "concept": "leads::Lead", "path": "/api/concepts/leads_leads/{id}"}]}}), encoding="utf-8")
            record["env"] = env
            return "http://probe.invalid", lambda: None
        return boot

    @staticmethod
    def _app(admit_decoy=False, refuse_everything=False):
        """A fake app that follows the pack's rule: only REP may create, REP and ADMIN may read; the decoy is refused."""
        def call(key, method, path, body):
            who = "rep" if key.startswith("probe-") and call.rep_key == key else "decoy"
            if refuse_everything:
                return 422, {"code": "invariant_failed"}
            if who == "rep":
                return (201, {"id": "row1"}) if method == "POST" else (200, {"id": "row1"})
            return (201, {"id": "row2"}) if (admit_decoy and method == "POST") else (403, {"error": "no"})
        call.rep_key = None
        return call

    def _derived_run(self, call):
        record = {}
        boot = self._boot_with_metadata(record)

        def spy(cli, consumer, env):
            # the keys are 'probe-<hex>=dev:<name>:<ROLE>' pairs; remember which key is the rep's
            for pair in env["NPDEV_AUTH_API_KEYS"].split(";"):
                key, ident = pair.split("=", 1)
                if ident.startswith("dev:rep:"):
                    call.rep_key = key
            return boot(cli, consumer, env)
        verdict = ws.test_pack(_FakeCli(self.root), self.root, "leads", None, stamp="20261114-100000", validate=_ok_report,
                               update=_update_ok, boot=spy, probe_call=call)
        return verdict, record

    def test_a_pack_with_no_probes_gets_derived_ones_and_reaches_probed(self):
        self._derivable_pack()
        verdict, record = self._derived_run(self._app())
        self.assertEqual(verdict["status"], "probed")
        detail = [s for s in verdict["steps"] if s["step"] == "behavior-probes"][0]["detail"]
        self.assertIn("DERIVED", detail)
        self.assertIn("=dev:rep:REP", record["env"]["NPDEV_AUTH_API_KEYS"])
        self.assertIn("=dev:decoy:PROBEDECOY", record["env"]["NPDEV_AUTH_API_KEYS"])
        written = list((self.root / "runs" / "leads@1.0.0" / "20261114-100000" / "derived-probes").glob("*.json"))
        self.assertEqual([p.name for p in written], ["derived-Lead.json"])
        self.assertEqual(json.loads(written[0].read_text(encoding="utf-8"))["steps"][0]["path"], "/api/concepts/leads_leads")

    def test_a_pack_that_admits_the_decoy_role_is_rejected_with_the_rule_named(self):
        self._derivable_pack()
        verdict, _ = self._derived_run(self._app(admit_decoy=True))
        self.assertEqual(verdict["status"], "rejected")
        self.assertTrue(verdict["feedbackForAi"][0].startswith("derived probe derived-Lead.json"))
        self.assertIn("access rules", verdict["feedbackForAi"][0])

    def test_a_derived_probe_that_cannot_build_a_row_is_inconclusive_not_a_rejection(self):
        self._derivable_pack()
        verdict, _ = self._derived_run(self._app(refuse_everything=True))
        self.assertEqual(verdict["status"], "secure")
        detail = [s for s in verdict["steps"] if s["step"] == "behavior-probes"][0]
        self.assertEqual(detail["result"], "skipped")
        self.assertIn("inconclusive", detail["detail"])

    # ---- rung 5: screens (opt-in) ----------------------------------------------------------------------------------

    def _shoot(self, record, fail=None):
        import npdev_pack_screens as screens

        def shoot(base_url, out_dir, users, keys):
            record["shot"] = {"base": base_url, "users": [u["name"] for u in users], "keys": dict(keys)}
            if fail:
                raise screens.ScreensUnavailable(fail)
            rows = []
            for u in users:
                (out_dir / f"{u['name']}-home.png").write_bytes(b"png")
                rows.append({"user": u["name"], "role": u.get("role"), "screen": "home", "file": f"{u['name']}-home.png"})
                rows.append({"user": u["name"], "role": u.get("role"), "navLinks": 1, "consoleErrors": []})
            (out_dir / "manifest.json").write_text(json.dumps(rows), encoding="utf-8")
        return shoot

    def ladder5(self, boot, call, shoot, version=None):
        return ws.test_pack(_FakeCli(self.root), self.root, "leads", version, stamp="20261114-100000", validate=_ok_report,
                            update=_update_ok, boot=boot, probe_call=call, screens=True, shoot=shoot)

    def test_screens_after_passing_probes_reach_browsed_and_write_a_gallery_without_keys(self):
        folder = _put(self.root, _pack())
        self._put_probe(folder, self._probe())
        record, shot = {}, {}
        answers = iter([(201, {"id": "n1"}), (403, {"error": "no"})])
        verdict = self.ladder5(self._boot(record), lambda key, method, path, body: next(answers), self._shoot(shot))
        self.assertEqual(verdict["status"], "browsed")
        self.assertTrue(record["stopped"])
        self.assertEqual(shot["shot"]["users"], ["rep", "plain"])
        step = [s for s in verdict["steps"] if s["step"] == "screens"][0]
        self.assertEqual((step["result"], step["evidence"]), ("pass", "screens/gallery.html"))
        run = Path(verdict["_run"])
        self.assertIn("rep", (run / "screens" / "gallery.html").read_text(encoding="utf-8"))
        for file in run.rglob("*"):   # the identities' keys must never be written into the run folder
            if file.is_file() and file.suffix in (".json", ".html", ".txt"):
                text = file.read_text(encoding="utf-8", errors="ignore")
                self.assertFalse(any(k in text for k in shot["shot"]["keys"].values()), file.name)

    def test_screens_without_probes_photograph_one_identity_per_role_and_do_not_claim_probed(self):
        _put(self.root, _pack())
        record, shot = {}, {}
        verdict = self.ladder5(self._boot(record), None, self._shoot(shot))
        self.assertEqual(verdict["status"], "secure")
        steps = self.steps(verdict)
        self.assertEqual((steps["behavior-probes"], steps["screens"]), ("skipped", "pass"))
        self.assertTrue(record["stopped"])
        self.assertTrue(shot["shot"]["users"])
        self.assertIn("not claimed", [s for s in verdict["steps"] if s["step"] == "screens"][0]["detail"])

    def test_no_engine_means_skipped_never_rejected(self):
        folder = _put(self.root, _pack())
        self._put_probe(folder, self._probe())
        answers = iter([(201, {"id": "n1"}), (403, {"error": "no"})])
        verdict = self.ladder5(self._boot({}), lambda key, method, path, body: next(answers),
                               self._shoot({}, fail="the ScrapForAI engine is not installed on this machine"))
        self.assertEqual(verdict["status"], "probed")
        step = [s for s in verdict["steps"] if s["step"] == "screens"][0]
        self.assertEqual(step["result"], "skipped")
        self.assertIn("engine is not installed", step["detail"])

    def test_failed_probe_means_no_screens_and_the_app_is_still_stopped(self):
        folder = _put(self.root, _pack())
        self._put_probe(folder, self._probe())
        record, shot = {}, {}
        answers = iter([(201, {"id": "n1"}), (200, {"leak": True})])
        verdict = self.ladder5(self._boot(record), lambda key, method, path, body: next(answers), self._shoot(shot))
        self.assertEqual(verdict["status"], "rejected")
        self.assertTrue(record["stopped"])
        self.assertNotIn("shot", shot)

    def test_not_booted_skips_the_screens_step_too(self):
        _put(self.root, _pack())
        verdict = ws.test_pack(_FakeCli(self.root), self.root, "leads", None, stamp="20261114-100000", validate=_ok_report,
                               update=_update_ok, boot=_no_boot, screens=True, shoot=self._shoot({}))
        self.assertEqual(verdict["status"], "secure")
        self.assertEqual(self.steps(verdict)["screens"], "skipped")

    # ---- rung 4c: populated (opt-in; the pack's demo/ loaded into the booted app by Mockuper) --------------------------------

    def _demo(self, folder: Path, identities=None, config=None):
        demo = folder / "demo"
        (demo / "cache").mkdir(parents=True)
        (demo / "cache" / "answers.json").write_text("{}", encoding="utf-8")
        doc = {"schemaVersion": "npdev-pack-demo.v1", "targetUrlEnv": "TARGET_API_URL",
               "identities": identities or [{"name": "rep1", "role": "REP", "keyEnv": "DEMO_REP1_KEY"}]}
        (demo / "identities.json").write_text(json.dumps(doc), encoding="utf-8")
        (demo / "mockuper.yaml").write_text(config or "output:\n  api:\n    base_url_env: TARGET_API_URL\n    identities:\n"
                                            "      rep1: {type: header, header_name: X-Api-Key, value_env: DEMO_REP1_KEY}\n", encoding="utf-8")

    def _populated_ladder(self, populator, *, demo=True, screens=False, shoot=None, populate=True):
        folder = _put(self.root, _pack())
        self._put_probe(folder, self._probe())
        if demo:
            self._demo(folder)
        record = {}
        answers = iter([(201, {"id": "n1"}), (403, {"error": "no"})])
        verdict = ws.test_pack(_FakeCli(self.root), self.root, "leads", None, stamp="20261114-100000", validate=_ok_report,
                               update=_update_ok, boot=self._boot(record), probe_call=lambda key, method, path, body: next(answers),
                               populate=populate, populator=populator, screens=screens, shoot=shoot)
        return verdict, record

    def _populator(self, seen, result="pass", detail="3 row(s) in 1 table(s) by 1 identity, 0 refusals", feedback=None):
        def populator(demo, run, base_url, keys):
            seen.update(demo=demo, base_url=base_url, keys=dict(keys), run=run)
            return {"result": result, "detail": detail, "feedback": feedback or [], "evidence": "populate/summary.json"}
        return populator

    def test_a_loaded_demo_reaches_populated_and_the_app_is_up_while_it_loads(self):
        seen = {}
        record_stopped = []

        def populator(demo, run, base_url, keys):
            record_stopped.append(record["stopped"])
            return self._populator(seen)(demo, run, base_url, keys)
        record = {}
        folder = _put(self.root, _pack())
        self._put_probe(folder, self._probe())
        self._demo(folder)
        answers = iter([(201, {"id": "n1"}), (403, {"error": "no"})])
        verdict = ws.test_pack(_FakeCli(self.root), self.root, "leads", None, stamp="20261114-100000", validate=_ok_report,
                               update=_update_ok, boot=self._boot(record), probe_call=lambda key, method, path, body: next(answers),
                               populate=True, populator=populator)
        self.assertEqual(verdict["status"], "populated")
        self.assertEqual(record_stopped, [False])
        self.assertTrue(record["stopped"])
        self.assertEqual([s["step"] for s in verdict["steps"]], ["static", "compose", "access-lint", "behavior-probes", "populate", "exposure-matrix"])
        step = [s for s in verdict["steps"] if s["step"] == "populate"][0]
        self.assertEqual((step["result"], step["evidence"]), ("pass", "populate/summary.json"))
        env = record["env"]["NPDEV_AUTH_API_KEYS"]
        self.assertIn("=dev:demo-rep1:REP", env)
        self.assertIn("=dev:workshop-reader:ADMIN", env)
        self.assertEqual({"rep", "plain", "demo-rep1", "workshop-reader"}, set(seen["keys"]))
        self.assertEqual(seen["demo"]["targetUrlEnv"], "TARGET_API_URL")

    def _solution_ladder(self, populator, member_has_demo=True):
        member = _put(self.root, _pack())
        if member_has_demo:
            self._demo(member)
        _put(self.root, {"dslVersion": "3.0.0", "pack": "leads-sol", "version": "1.0.0", "description": "leads, ready to use",
                         "packs": [{"pack": "leads", "version": "^1.0"}]}, area="solutions")
        record = {}
        verdict = ws.test_pack(_FakeCli(self.root), self.root, "leads-sol", None, stamp="20261114-100000", validate=_ok_report,
                               update=_update_ok, boot=self._boot(record), populate=True, populator=populator)
        return verdict, record

    @unittest.skipUnless(importlib.util.find_spec("yaml"), "PyYAML is not installed")
    def test_a_solution_without_probes_replays_its_members_demos_and_reaches_populated(self):
        seen = {}
        verdict, record = self._solution_ladder(self._populator(seen))
        self.assertEqual(verdict["status"], "populated")
        self.assertEqual(self.steps(verdict)["behavior-probes"], "skipped")
        self.assertEqual(self.steps(verdict)["populate"], "pass")
        self.assertEqual([m["pack"] for m in seen["demo"]["solution"]["members"]], ["leads"])
        self.assertIn("=dev:demo-rep1:REP", record["env"]["NPDEV_AUTH_API_KEYS"])
        self.assertIn("=dev:workshop-reader:ADMIN", record["env"]["NPDEV_AUTH_API_KEYS"])
        self.assertTrue(record["stopped"])

    @unittest.skipUnless(importlib.util.find_spec("yaml"), "PyYAML is not installed")
    def test_a_solution_whose_demo_the_app_refuses_is_rejected(self):
        verdict, _ = self._solution_ladder(self._populator({}, result="fail", detail="Mockuper stopped with exit code 6", feedback=["x - y - z"]))
        self.assertEqual(verdict["status"], "rejected")
        self.assertEqual(self.steps(verdict)["populate"], "fail")

    def test_a_solution_with_a_member_that_needs_a_demo_skips_populate_and_says_which(self):
        verdict, record = self._solution_ladder(self._populator({}), member_has_demo=False)
        self.assertEqual(verdict["status"], "secure")
        step = [s for s in verdict["steps"] if s["step"] == "populate"][0]
        self.assertEqual(step["result"], "skipped")
        self.assertIn("leads@1.0.0", step["detail"])
        self.assertNotIn("consumer", record)   # nothing was booted: there was nothing to replay

    def test_populate_then_screens_climbs_to_browsed_and_photographs_the_demo_identities_but_not_the_reader(self):
        shot = {}
        verdict, _ = self._populated_ladder(self._populator({}), screens=True, shoot=self._shoot(shot))
        self.assertEqual(verdict["status"], "browsed")
        self.assertEqual(shot["shot"]["users"], ["rep", "plain", "demo-rep1"])
        self.assertIn("workshop-reader", shot["shot"]["keys"])   # its key exists in the app, it is just never photographed

    def test_a_demo_the_app_refuses_rejects_the_pack_and_skips_the_later_steps(self):
        shot = {}
        line = "demo/mockuper.yaml - while loading the demo into the pack's own app: 422 on /api/leads - fix the demo"
        verdict, record = self._populated_ladder(self._populator({}, result="fail", detail="Mockuper stopped with exit code 6", feedback=[line]),
                                                 screens=True, shoot=self._shoot(shot))
        self.assertEqual(verdict["status"], "rejected")
        self.assertEqual(self.steps(verdict)["populate"], "fail")
        self.assertNotIn("exposure-matrix", self.steps(verdict))
        self.assertNotIn("screens", self.steps(verdict))
        self.assertNotIn("shot", shot)
        self.assertIn(line, verdict["feedbackForAi"])
        self.assertTrue(record["stopped"])
        self.assertEqual(ws.highest_rung(verdict), "probed")   # populate did not pass: the rung is not climbed

    def test_a_demo_that_cannot_be_loaded_here_is_skipped_never_rejected_and_the_warning_reaches_the_author(self):
        verdict, _ = self._populated_ladder(self._populator({}, result="skipped", detail="Mockuper is not installed here",
                                                            feedback=["(warning) the demo was not loaded - Mockuper is not installed"]))
        self.assertEqual(verdict["status"], "probed")
        self.assertEqual(self.steps(verdict)["populate"], "skipped")
        self.assertIn("(warning) the demo was not loaded - Mockuper is not installed", verdict["feedbackForAi"])

    def test_a_loader_that_crashes_is_a_skipped_rung_not_a_crash_of_the_ladder(self):
        def broken(demo, run, base_url, keys):
            raise RuntimeError("boom")
        verdict, record = self._populated_ladder(broken)
        self.assertEqual(verdict["status"], "probed")
        step = [s for s in verdict["steps"] if s["step"] == "populate"][0]
        self.assertEqual(step["result"], "skipped")
        self.assertIn("RuntimeError: boom", step["detail"])
        self.assertTrue(record["stopped"])

    def test_a_pack_with_no_demo_skips_the_rung_and_everything_else_goes_on(self):
        called = []
        verdict, _ = self._populated_ladder(lambda *a: called.append(a), demo=False)
        self.assertEqual(verdict["status"], "probed")
        step = [s for s in verdict["steps"] if s["step"] == "populate"][0]
        self.assertEqual(step["result"], "skipped")
        self.assertIn("no demo/", step["detail"])
        self.assertEqual(called, [])

    def test_a_pack_with_no_demo_gets_a_draft_written_beside_the_run_and_the_reader_exists_to_fetch_the_api_docs(self):
        drafted = []
        real = ws._run_draft

        def spy(run, pack, probe_docs, base_url, reader_key, fetch=None):
            drafted.append((run.name, pack["pack"], len(probe_docs), reader_key))
            return real(run, pack, probe_docs, base_url, reader_key,
                        fetch=lambda url, key: json.dumps({"paths": {}, "components": {"schemas": {}}}).encode())
        ws._run_draft = spy
        try:
            verdict, record = self._populated_ladder(lambda *a: self.fail("no demo: nothing may be loaded"), demo=False)
        finally:
            ws._run_draft = real
        self.assertEqual(verdict["status"], "probed")
        self.assertEqual(len(drafted), 1)
        self.assertEqual(drafted[0][1:3], ("leads", 1))
        self.assertIn("workshop-reader", record["env"]["NPDEV_AUTH_API_KEYS"], "no demo/ yet: the reader still exists, it fetches /v3/api-docs")
        step = [s for s in verdict["steps"] if s["step"] == "populate"][0]
        self.assertEqual(step["result"], "skipped")
        self.assertIn("a draft demo/ for the author is in populate/demo-draft/", step["detail"])
        run = self.root / "runs" / "leads@1.0.0" / "20261114-100000"
        for name in ("api-docs.json", "demo-draft/identities.json", "demo-draft/mockuper.yaml"):
            self.assertTrue((run / "populate" / name).is_file(), name)

    def test_without_the_flag_the_demo_is_never_loaded_and_adds_no_identity(self):
        called, record = [], {}
        verdict, record = self._populated_ladder(lambda *a: called.append(a), populate=False)
        self.assertEqual(verdict["status"], "probed")
        self.assertNotIn("populate", self.steps(verdict))
        self.assertEqual(called, [])
        self.assertNotIn("demo-rep1", record["env"]["NPDEV_AUTH_API_KEYS"])
        self.assertNotIn("workshop-reader", record["env"]["NPDEV_AUTH_API_KEYS"])

    def test_a_demo_folder_that_cannot_work_is_rejected_at_the_first_rung_even_without_the_flag(self):
        folder = _put(self.root, _pack())
        self._demo(folder)
        (folder / "demo" / "mockuper.yaml").unlink()
        verdict = self.run_ladder()
        self.assertEqual(verdict["status"], "rejected")
        self.assertEqual(self.steps(verdict), {"static": "fail"})
        self.assertTrue(any(line.startswith("demo/mockuper.yaml - it is missing") for line in verdict["feedbackForAi"]), verdict["feedbackForAi"])

    def test_a_demo_identity_that_clashes_with_another_user_is_rejected_before_booting(self):
        # a probe user cannot be named like a demo identity (probe names have no hyphen), so the clash is forced here
        folder = _put(self.root, _pack())
        self._put_probe(folder, self._probe())
        self._demo(folder)
        record = {}
        import npdev_pack_populate
        with mock.patch.object(npdev_pack_populate, "merge_users", return_value=([], "the demo identity 'demo-rep1' has the role 'REP' but ...")):
            verdict = ws.test_pack(_FakeCli(self.root), self.root, "leads", None, stamp="20261114-100000", validate=_ok_report,
                                   update=_update_ok, boot=self._boot(record), populate=True, populator=self._populator({}))
        self.assertEqual(verdict["status"], "rejected")
        self.assertEqual(self.steps(verdict)["populate"], "fail")
        self.assertTrue(verdict["feedbackForAi"][0].startswith("demo/identities.json - the demo identity 'demo-rep1'"))
        self.assertNotIn("env", record)   # nothing was booted

    def test_populate_asked_for_a_pack_that_never_booted_is_skipped_with_the_reason(self):
        folder = _put(self.root, _pack())
        self._put_probe(folder, self._probe())
        self._demo(folder)
        verdict = ws.test_pack(_FakeCli(self.root), self.root, "leads", None, stamp="20261114-100000", validate=_ok_report,
                               update=_update_ok, boot=_no_boot, populate=True, populator=self._populator({}))
        self.assertEqual(verdict["status"], "secure")
        self.assertEqual(self.steps(verdict)["populate"], "skipped")

    def _with_dependency(self):
        _put(self.root, _pack("base-thing"))
        return _put(self.root, _pack("leads", packs=[{"pack": "base-thing", "version": "1.0.0"}]))

    def test_a_consumer_with_dependencies_is_locked_beside_its_own_model(self):
        self._with_dependency()
        locked = []

        def update(model):
            locked.append(model)
            return True, ""

        shot = {}
        verdict = ws.test_pack(_FakeCli(self.root), self.root, "leads", None, stamp="20261114-100000", validate=_ok_report,
                               update=update, boot=self._boot({}), screens=True, shoot=self._shoot(shot))
        self.assertEqual(verdict["status"], "secure")
        self.assertEqual([m.parent.name for m in locked], ["compose", "definition"])   # rung 2, then the consumer itself
        self.assertEqual(self.steps(verdict)["screens"], "pass")

    def test_a_refused_consumer_lock_is_skipped_never_rejected(self):
        self._with_dependency()
        answers = iter([(True, ""), (False, "lock refused")])
        verdict = ws.test_pack(_FakeCli(self.root), self.root, "leads", None, stamp="20261114-100000", validate=_ok_report,
                               update=lambda model: next(answers), boot=self._boot({}), screens=True, shoot=self._shoot({}))
        self.assertEqual(verdict["status"], "secure")
        steps = {s["step"]: s for s in verdict["steps"]}
        self.assertEqual((steps["behavior-probes"]["result"], steps["screens"]["result"]), ("skipped", "skipped"))
        self.assertIn("lock refused", steps["behavior-probes"]["detail"])

    def test_the_engine_is_searched_from_the_repo_and_a_running_one_is_found_again_by_files(self):
        import npdev_monitor
        import npdev_pack_screens as screens
        calls = []

        def detect(port=3010, configured_root=None, workspace_root=None, search_derived=True):
            calls.append((port, workspace_root is not None))
            if port == 3010:
                return {"found": True, "state": "running", "root": None}
            return {"found": True, "state": "installed-stopped", "root": str(self.root)}

        with mock.patch.object(npdev_monitor, "detect_engine", detect):
            self.assertEqual(screens.find_engine_root(), self.root)
        self.assertEqual(calls, [(3010, True), (0, True)])
        with mock.patch.object(npdev_monitor, "detect_engine", lambda **kw: {"found": False, "root": None}):
            with self.assertRaises(screens.ScreensUnavailable):
                screens.find_engine_root()

    def test_default_users_follow_the_roles_the_pack_names(self):
        import npdev_pack_screens as screens
        self.assertEqual(screens.default_users(["REP", "MANAGER"]),
                         [{"name": "rep-user", "role": "REP"}, {"name": "manager-user", "role": "MANAGER"}])
        self.assertEqual(screens.default_users([]), [{"name": "tester", "role": "USER"}])

    def test_the_capture_budget_grows_with_the_identities(self):
        import npdev_pack_screens as screens
        budgets = []

        def fake_shoot(root, url, out, users, keys, budget=None, own_pack=""):
            budgets.append(budget)
            (out / "manifest.json").write_text(json.dumps([{"user": "a", "role": "R", "screen": "Home", "file": "a.png"}]),
                                               encoding="utf-8")

        users = [{"name": f"u{i}", "role": "R"} for i in range(4)]
        with mock.patch.object(screens, "run_shoot", fake_shoot):
            screens.capture("http://x", users, {}, self.root / "s4", "t", engine_root=self.root)
            screens.capture("http://x", users[:1], {}, self.root / "s1", "t", engine_root=self.root)
        self.assertEqual(budgets, [4 * screens.SCREENS_SECONDS_PER_IDENTITY, screens.SCREENS_BUDGET_SECONDS])

    def test_the_ladder_tells_the_capture_which_pack_is_under_test(self):
        import npdev_pack_screens as screens
        _put(self.root, _pack())
        told = {}

        def fake_shoot(root, url, out, users, keys, budget=None, own_pack=""):
            told["pack"] = own_pack
            (out / "manifest.json").write_text(json.dumps([{"user": "a", "role": "R", "screen": "Home", "file": "a.png"}]),
                                               encoding="utf-8")
        with mock.patch.object(screens, "run_shoot", fake_shoot), mock.patch.object(screens, "find_engine_root", lambda: self.root):
            self.ladder5(self._boot({}), None, None)
        self.assertEqual(told, {"pack": "leads"})

    def test_gallery_escapes_what_the_app_printed(self):
        import npdev_pack_screens as screens
        page = screens.gallery_html("t<b>", [{"user": "u", "role": "R", "screen": "<script>", "file": "a.png"},
                                              {"user": "u", "role": "R", "navLinks": 1, "consoleErrors": ["<img onerror=x>"]}])
        self.assertNotIn("<script>", page)
        self.assertNotIn("<img onerror", page)

    def test_failed_probe_step_rejects_with_file_step_and_identity(self):
        folder = _put(self.root, _pack())
        self._put_probe(folder, self._probe())
        record = {}
        answers = iter([(201, {"id": "n1"}), (200, {"leak": True})])
        verdict = self.ladder4(self._boot(record), lambda key, method, path, body: next(answers))
        self.assertEqual(verdict["status"], "rejected")
        self.assertTrue(record["stopped"])
        self.assertIn("probes/basic.json step 'plain denied' (as plain)", verdict["feedbackForAi"][0])
        self.assertIn("status 200, wanted 403", verdict["feedbackForAi"][0])

    def test_malformed_probe_is_rejected_before_any_boot(self):
        folder = _put(self.root, _pack())
        self._put_probe(folder, self._probe(schemaVersion="wrong"))
        booted = []
        verdict = self.ladder4(lambda *a: booted.append(1), None)
        self.assertEqual(verdict["status"], "rejected")
        self.assertEqual(booted, [])
        self.assertTrue(verdict["feedbackForAi"][0].startswith("probes/basic.json: probe"))

    def test_probe_for_another_pack_and_conflicting_roles_are_rejected(self):
        folder = _put(self.root, _pack())
        self._put_probe(folder, self._probe(pack="other"))
        self.assertIn("'other'", self.ladder4(None, None)["feedbackForAi"][0])
        self._put_probe(folder, self._probe())
        self._put_probe(folder, self._probe(users=[{"name": "rep", "role": "BOSS"}, {"name": "plain"}]), "second.json")
        verdict = self.ladder4(None, None, version="1.0.0")
        self.assertIn("identity 'rep'", verdict["feedbackForAi"][0])

    def test_an_older_version_is_composed_as_itself_and_each_version_has_its_own_consumer(self):
        # wave 4 (2026-11-29): `test leads@1.0.0` composed the NEWEST leads, and both versions shared packprobe-leads
        old = _put(self.root, _pack(version="1.0.0"))
        newer = _pack(version="1.0.1")
        newer["concepts"][0]["name"] = "NewerLead"
        new = _put(self.root, newer)
        names = {}
        for version, folder in (("1.0.0", old), ("1.0.1", new)):
            self._put_probe(folder, self._probe())
            verdict = ws.test_pack(_FakeCli(self.root), self.root, "leads", version, stamp="20261129-100000", validate=_ok_report,
                                   update=_update_ok, boot=_no_boot)
            run = Path(verdict["_run"])
            composed = (run / "compose" / "packs" / "leads" / "pack.json").read_text(encoding="utf-8")
            self.assertEqual("NewerLead" in composed, version == "1.0.1", version)
            names[version] = json.loads((run / "consumer" / "definition" / "config.json").read_text(encoding="utf-8"))["scenario"]["name"]
        self.assertEqual(names, {"1.0.0": "packprobe-leads-1-0-0", "1.0.1": "packprobe-leads-1-0-1"})

    def test_default_boot_is_skipped_not_rejected_and_the_consumer_is_assembled(self):
        folder = _put(self.root, _pack())
        self._put_probe(folder, self._probe())
        verdict = ws.test_pack(_FakeCli(self.root), self.root, "leads", None, stamp="20261114-100000", validate=_ok_report, update=_update_ok,
                            boot=_no_boot)
        self.assertEqual(verdict["status"], "secure")
        step = [s for s in verdict["steps"] if s["step"] == "behavior-probes"][0]
        self.assertEqual(step["result"], "skipped")
        definition = Path(verdict["_run"]) / "consumer" / "definition"
        config = json.loads((definition / "config.json").read_text(encoding="utf-8"))
        model = json.loads((definition / "model.json").read_text(encoding="utf-8"))
        self.assertEqual(config["scenario"]["name"], f"packprobe-leads-{verdict['version'].replace('.', '-')}")
        # a plain pack's probe app is throwaway; only app-* (browsed again) is kept with the generated apps
        self.assertIn(f"Throwaway/packprobe-leads-{verdict['version'].replace('.', '-')}", config["scenario"]["outputRoot"])
        self.assertGreater(config["runtime"]["serverPort"], 0)
        self.assertEqual(model["roles"], [{"name": "REP", "concepts": {"leads::Lead": ["read", "create", "update", "delete"]}}])
        self.assertTrue((definition / "packs" / "leads" / "pack.json").is_file())
        self.assertTrue((definition / "db.definition.json").is_file())

    def test_example_model_wins_over_the_generated_one(self):
        folder = _put(self.root, _pack())
        self._put_probe(folder, self._probe())
        example = {"namespace": "x.example", "dslVersion": "3.0.0", "version": "1.0", "packs": [{"$ref": "packs/leads/pack.json", "as": "leads"}]}
        (folder / "example-model.json").write_text(json.dumps(example), encoding="utf-8")
        verdict = ws.test_pack(_FakeCli(self.root), self.root, "leads", None, stamp="20261114-100000", validate=_ok_report, update=_update_ok,
                            boot=_no_boot)
        model = json.loads((Path(verdict["_run"]) / "consumer" / "definition" / "model.json").read_text(encoding="utf-8"))
        self.assertEqual(model["namespace"], "x.example")

    def test_unknown_pack_is_refused(self):
        with self.assertRaises(ws.WorkshopError):
            self.run_ladder(pack="nothing")


class BootBudgetTest(unittest.TestCase):
    """Owner decision 2026-12-16: a consumer composed of 8+ packs (a sample app or a solution) has 900 s for generate + build + start;
    a single pack stays on the 5-minute rule (BOOT_BUDGET_SECONDS)."""

    def test_a_single_pack_keeps_the_five_minute_rule(self):
        self.assertEqual(ws.BOOT_BUDGET_SECONDS, 300)
        for packs in (1, 2, ws.META_BOOT_MIN_PACKS - 1):
            self.assertEqual(ws.boot_budget_seconds({"packs": packs}), 300, packs)

    def test_a_consumer_without_the_packs_key_is_a_single_pack(self):
        self.assertEqual(ws.boot_budget_seconds({}), 300)
        self.assertEqual(ws.boot_budget_seconds({"packs": None}), 300)

    def test_a_meta_pack_consumer_gets_the_longer_budget(self):
        for packs in (ws.META_BOOT_MIN_PACKS, 27, 39):
            self.assertEqual(ws.boot_budget_seconds({"packs": packs}), 900, packs)

    def test_default_boot_hands_each_step_the_budget_of_its_consumer(self):
        seen = []

        def fake_run(script, args, log, deadline, label, budget=ws.BOOT_BUDGET_SECONDS):
            seen.append((label, budget))
            raise ws.BootUnavailable("stop after the first step")

        with mock.patch.object(ws, "_run_script", fake_run):
            for packs in (1, 39):
                with self.assertRaises(ws.BootUnavailable):
                    ws.default_boot(None, {"folder": Path("no-such-consumer"), "outputRoot": Path("no-such-out"), "packs": packs}, {})
        self.assertEqual(seen, [("generate", 300), ("generate", 900)])

    def test_default_boot_generates_into_the_folder_it_then_reads(self):
        """The build script names the folder <-BuildRoot>/<app name>; scenario.outputRoot does not move it."""
        for root in ("Throwaway", "generated-finalapps"):
            seen = []

            def fake_run(script, args, log, deadline, label, budget=ws.BOOT_BUDGET_SECONDS):
                seen.append(list(args))
                raise ws.BootUnavailable("stop after the first step")

            out = Path("build") / root / "packprobe-leads-1-0-0"
            with mock.patch.object(ws, "_run_script", fake_run):
                with self.assertRaises(ws.BootUnavailable):
                    ws.default_boot(None, {"folder": Path("no-such-consumer"), "outputRoot": out}, {})
            self.assertIn("-BuildRoot", seen[0], root)
            self.assertEqual(Path(seen[0][seen[0].index("-BuildRoot") + 1]) / out.name, out)

    def test_the_budget_message_names_the_budget_that_ran_out(self):
        with self.assertRaises(ws.BootUnavailable) as caught:
            ws._run_script(Path("x.ps1"), [], Path(tempfile.gettempdir()) / "npdev-boot-budget.log", 0.0, "generate", 900)
        self.assertIn("900 s budget", str(caught.exception))


class MetaPinsTest(unittest.TestCase):
    """A meta-pack (a solution or a sample app) with EXACT versions in packs[] is composed from those versions, not from the newest copy."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)
        _put(self.root, _pack("comments", "1.0.0"))
        _put(self.root, _pack("comments", "1.0.2", requires={"roles": ["commenter"]}))
        _put(self.root, _pack("leads", "1.0.0"))

    def meta(self, entries, **extra):
        _put(self.root, {"dslVersion": "3.0.0", "pack": "app-x", "version": "1.0.0", "packs": entries, **extra}, area="apps")

    def version_found(self, finder, pack_id):
        return finder(pack_id).parent.name

    def test_exact_versions_pin_the_promoted_copy(self):
        self.meta([{"pack": "comments", "version": "1.0.0"}, {"pack": "leads", "version": "^1.0"}])
        find = ws.make_pack_finder(self.root, {"app-x": "1.0.0"})
        self.assertEqual(self.version_found(find, "comments"), "1.0.0")

    def test_a_range_stays_on_the_newest_copy(self):
        self.meta([{"pack": "comments", "version": "^1.0"}])
        find = ws.make_pack_finder(self.root, {"app-x": "1.0.0"})
        self.assertEqual(self.version_found(find, "comments"), "1.0.2")

    def test_a_pack_with_concepts_never_pins_its_dependencies(self):
        self.meta([{"pack": "comments", "version": "1.0.0"}], concepts=_pack()["concepts"])
        find = ws.make_pack_finder(self.root, {"app-x": "1.0.0"})
        self.assertEqual(self.version_found(find, "comments"), "1.0.2")

    def test_the_pack_under_test_wins_over_a_pin_of_the_same_id(self):
        self.meta([{"pack": "comments", "version": "1.0.0"}])
        find = ws.make_pack_finder(self.root, {"app-x": "1.0.0", "comments": "1.0.2"})
        self.assertEqual(self.version_found(find, "comments"), "1.0.2")

    def test_a_missing_exact_version_falls_back_to_nothing_rather_than_the_newest(self):
        self.meta([{"pack": "comments", "version": "1.0.9"}])
        find = ws.make_pack_finder(self.root, {"app-x": "1.0.0"})
        self.assertIsNone(find("comments"))


if __name__ == "__main__":
    unittest.main()
