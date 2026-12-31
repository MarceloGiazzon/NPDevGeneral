"""Tests for what NPDevMcp/server.py tells an MCP client about itself and its tools (spec 2025-11-25):
protocol-version negotiation, a `title` and `annotations` on every tool, and `structuredContent` +
`outputSchema` on npdev_validate. Stdlib unittest; jsonschema (already used by test_validation_service.py)
only for the cross-checks, which are skipped when it is absent. Run with:
    python -m pytest NPDevMcp/tests/test_mcp_tool_metadata.py -q
"""

from __future__ import annotations

import importlib.util
import json
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import server  # noqa: E402

_HAVE_JSONSCHEMA = importlib.util.find_spec("jsonschema") is not None
_REPORT_SCHEMA_FILE = Path(__file__).resolve().parents[2] / "schemas" / "ai" / "model-validation-report.schema.json"

# The decision, written out: these tools only read (see the comment above TOOL_META in server.py for what
# "read" tolerates), and these write. A new tool must be added to one of the two lists on purpose.
READ_ONLY_TOOLS = {
    "npdev_validate", "npdev_validate_structural", "npdev_inspect_app", "npdev_inspect_bonds",
    "npdev_list_schemas", "npdev_get_schema", "npdev_get_constrained_schema", "npdev_core_context",
    "npdev_app_context", "npdev_docs", "npdev_search_examples", "npdev_pack_search", "npdev_pack_card", "npdev_search_fix",
    "npdev_check_support", "npdev_graph_explain", "npdev_graph_reuse", "npdev_author_tier",
    "npdev_migration_diff", "npdev_author_diff_gate", "npdev_impact", "npdev_test_model",
}
WRITING_TOOLS = {
    # name: (destructiveHint, idempotentHint)
    "npdev_author_submit": (False, True),
    "npdev_generate": (True, True),
    "npdev_new_app": (False, False),
    "npdev_run": (True, False),
    "npdev_build_and_run": (True, False),
    "npdev_close_loop": (True, False),
    "npdev_build_review_pack": (False, True),
    "npdev_ingest_review_verdict": (True, False),
}

# What `npdev validate model` really prints for a failing model (captured from a live run, paths shortened):
# note `hint` on each diagnostic, which schemas/ai/model-validation-report.schema.json does not allow.
REAL_REPORT = {
    "contractVersion": "npdev-validation-report.v2",
    "status": "failed",
    "model": "/work/broken-model.json",
    "summary": {"errors": 2, "warnings": 0},
    "diagnostics": [
        {
            "layer": "structural", "severity": "error", "code": "json_schema_enum",
            "message": "$.concepts[0].fields[1].type: does not have a value in the enumeration [\"string\"]",
            "path": "$.concepts[0].fields[1].type", "section": "root",
            "suggestedFix": "Update the model so it satisfies the canonical schema at $.concepts[0].fields[1].type.",
            "helpKey": "validation.structural.json_schema_enum",
            "hint": "concepts[0].fields[1].type: 'strng' is not allowed -- did you mean 'string'?",
        },
        {
            "layer": "structural", "severity": "error", "code": "json_schema_additionalproperties",
            "message": "$: property 'bogusKey' is not defined in the schema", "path": "$", "section": "root",
            "boundaryId": "B-7", "hint": "$: 'bogusKey' is not allowed here.",
        },
    ],
    # The shape `npdev validate` really emits (npdev_cli._auto_fixable): an object, not a list.
    "autoFixable": {"count": 1, "rules": ["desire-path"],
                    "command": "npdev normalize desire-paths model.json --output model.json"},
}


def _rpc(method: str, params=None, msg_id: int = 1) -> dict:
    message = {"jsonrpc": "2.0", "id": msg_id, "method": method}
    if params is not None:
        message["params"] = params
    return server.handle_request(message)


def _call(name: str, arguments: dict) -> dict:
    return _rpc("tools/call", {"name": name, "arguments": arguments})["result"]


class ProtocolNegotiationTest(unittest.TestCase):
    def test_the_supported_versions_include_2025_11_25_and_the_latest_is_the_first(self):
        self.assertEqual(("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05"), server.MCP_SUPPORTED_VERSIONS)
        self.assertEqual("2025-11-25", server.MCP_LATEST_VERSION)

    def test_a_supported_version_is_echoed(self):
        for asked in server.MCP_SUPPORTED_VERSIONS:
            result = _rpc("initialize", {"protocolVersion": asked})["result"]
            self.assertEqual(asked, result["protocolVersion"])

    def test_an_unsupported_or_garbage_version_is_answered_with_the_latest_not_echoed(self):
        for asked in ("1999-01-01", "2099-12-31", "", "latest", 20251125, None, ["2025-11-25"], {"v": 1}, True):
            result = _rpc("initialize", {"protocolVersion": asked})["result"]
            self.assertEqual("2025-11-25", result["protocolVersion"], repr(asked))

    def test_a_missing_version_or_a_malformed_params_is_answered_with_the_latest(self):
        for params in (None, {}, [], "x", 5):
            message = {"jsonrpc": "2.0", "id": 1, "method": "initialize"}
            if params is not None:
                message["params"] = params
            result = server.handle_request(message)["result"]
            self.assertEqual("2025-11-25", result["protocolVersion"], repr(params))

    def test_the_rest_of_the_initialize_answer_is_unchanged(self):
        result = _rpc("initialize", {"protocolVersion": "2024-11-05"})["result"]
        self.assertEqual({"tools": {}}, result["capabilities"])
        self.assertEqual("npdev-mcp", result["serverInfo"]["name"])
        self.assertIn("npdev_validate", result["instructions"])


class ToolMetadataTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tools = {t["name"]: t for t in _rpc("tools/list")["result"]["tools"]}

    def test_the_decision_covers_exactly_the_tools_the_server_has(self):
        self.assertEqual(30, len(self.tools))
        self.assertEqual(set(self.tools), READ_ONLY_TOOLS | set(WRITING_TOOLS))
        self.assertFalse(READ_ONLY_TOOLS & set(WRITING_TOOLS))
        self.assertEqual(set(self.tools), set(server.TOOL_HANDLERS))
        self.assertEqual(set(self.tools), set(server.TOOL_META), "a TOOL_META row without a tool")

    def test_every_tool_has_a_title_repeated_in_its_annotations(self):
        for name, tool in self.tools.items():
            self.assertTrue(tool["title"].strip(), name)
            self.assertEqual(tool["title"], tool["annotations"]["title"], name)
        titles = [t["title"] for t in self.tools.values()]
        self.assertEqual(len(titles), len(set(titles)), "two tools share a title")

    def test_the_read_only_set_is_what_was_decided(self):
        read_only = {name for name, t in self.tools.items() if t["annotations"]["readOnlyHint"] is True}
        self.assertEqual(READ_ONLY_TOOLS, read_only)
        for name in READ_ONLY_TOOLS:
            # destructive/idempotent are meaningless for a reader, so they are not sent.
            self.assertEqual({"title", "readOnlyHint", "openWorldHint"}, set(self.tools[name]["annotations"]), name)
            self.assertFalse(self.tools[name]["annotations"]["openWorldHint"], name)

    def test_every_writer_says_whether_it_is_destructive_and_idempotent(self):
        for name, (destructive, idempotent) in WRITING_TOOLS.items():
            annotations = self.tools[name]["annotations"]
            self.assertFalse(annotations["readOnlyHint"], name)
            self.assertIs(destructive, annotations["destructiveHint"], name)
            self.assertIs(idempotent, annotations["idempotentHint"], name)
            self.assertFalse(annotations["openWorldHint"], name)

    def test_the_tools_that_write_files_or_start_processes_are_not_read_only(self):
        for name in ("npdev_generate", "npdev_build_and_run", "npdev_close_loop", "npdev_author_submit"):
            self.assertFalse(self.tools[name]["annotations"]["readOnlyHint"], name)

    def test_the_old_fields_are_untouched_and_only_validate_has_an_output_schema(self):
        for name, tool in self.tools.items():
            self.assertEqual("object", tool["inputSchema"]["type"], name)
            self.assertTrue(tool["description"].strip(), name)
        self.assertEqual({"npdev_validate"}, {n for n, t in self.tools.items() if "outputSchema" in t})
        self.assertEqual(list(self.tools["npdev_validate"]),
                         ["name", "title", "description", "inputSchema", "outputSchema", "annotations"])

    def test_a_tool_without_a_meta_row_stops_the_import_instead_of_shipping_unannotated(self):
        with self.assertRaises(RuntimeError):
            server._with_metadata({"name": "npdev_new_tool", "description": "d", "inputSchema": {"type": "object"}})


class ValidateStructuredContentTest(unittest.TestCase):
    @staticmethod
    def _validate(stdout: str, exit_code: int = 2) -> dict:
        result = {"ok": True, "exitCode": exit_code, "stdout": stdout, "stderr": "validate: 12 ms (warm path)"}
        with patch.object(server, "run_cli", lambda *a, **k: result):
            return _call("npdev_validate", {"model_path": "model.json"})

    def test_structured_content_equals_the_parsed_text_and_the_text_is_what_the_cli_printed(self):
        stdout = json.dumps(REAL_REPORT, indent=2)
        result = self._validate("\n" + stdout + "\n")
        self.assertEqual(stdout, result["content"][0]["text"], "the text block is the CLI's stdout, stripped, verbatim")
        self.assertEqual(json.loads(result["content"][0]["text"]), result["structuredContent"])
        self.assertEqual(REAL_REPORT, result["structuredContent"])
        self.assertEqual(["content", "structuredContent", "isError"], list(result))

    def test_a_model_that_fails_validation_is_still_a_normal_result_with_its_status(self):
        result = self._validate(json.dumps(REAL_REPORT))
        self.assertIs(False, result["isError"])
        self.assertEqual("failed", result["structuredContent"]["status"])
        for status in ("passed", "warning"):
            report = {**REAL_REPORT, "status": status, "diagnostics": [], "summary": {"errors": 0, "warnings": 0}}
            report.pop("autoFixable")
            result = self._validate(json.dumps(report), exit_code=0)
            self.assertIs(False, result["isError"])
            self.assertEqual(status, result["structuredContent"]["status"])

    def test_stdout_that_is_not_a_conforming_report_is_an_error_with_its_text_unchanged_and_no_structure(self):
        bad = {
            "not json": "validation exploded",
            "an array": "[]",
            "a bare object": json.dumps({"status": "failed"}),
            "a scalar": "42",
            "other contract": json.dumps({**REAL_REPORT, "contractVersion": "npdev-validation-report.v1"}),
            "unknown status": json.dumps({**REAL_REPORT, "status": "bogus"}),
            "negative count": json.dumps({**REAL_REPORT, "summary": {"errors": -1, "warnings": 0}}),
            "boolean count": json.dumps({**REAL_REPORT, "summary": {"errors": True, "warnings": 0}}),
            "diagnostics not a list": json.dumps({**REAL_REPORT, "diagnostics": {}}),
            "diagnostic without a message": json.dumps({**REAL_REPORT, "diagnostics": [{"severity": "error"}]}),
            "diagnostic path not a string": json.dumps({**REAL_REPORT, "diagnostics": [
                {"severity": "error", "message": "m", "path": 3}]}),
            "model not a string": json.dumps({**REAL_REPORT, "model": 1}),
        }
        for label, stdout in bad.items():
            result = self._validate(stdout)
            self.assertIs(True, result["isError"], label)
            self.assertEqual(stdout, result["content"][0]["text"], label)
            self.assertNotIn("structuredContent", result, label)

    def test_no_stdout_is_the_same_error_as_before(self):
        with patch.object(server, "run_cli", lambda *a, **k: {"ok": False, "stdout": "", "stderr": "model not found"}):
            result = _call("npdev_validate", {"model_path": "missing.json"})
        self.assertEqual({"content": [{"type": "text", "text": "model not found"}], "isError": True}, result)

    def test_a_missing_model_path_is_still_a_tool_error(self):
        result = _call("npdev_validate", {})
        self.assertTrue(result["isError"])
        self.assertEqual("model_path is required", result["content"][0]["text"])

    def test_the_other_tools_return_no_structured_content(self):
        with patch.object(server, "run_cli", lambda *a, **k: {"ok": True, "stdout": json.dumps(REAL_REPORT)}):
            for name, arguments in (("npdev_validate_structural", {"model_path": "m.json"}),
                                    ("npdev_inspect_app", {"model_path": "m.json"})):
                self.assertNotIn("structuredContent", _call(name, arguments), name)


@unittest.skipUnless(_HAVE_JSONSCHEMA, "jsonschema is not installed")
class OutputSchemaTest(unittest.TestCase):
    def setUp(self) -> None:
        from jsonschema import Draft202012Validator

        Draft202012Validator.check_schema(server.VALIDATION_REPORT_OUTPUT_SCHEMA)
        self.validator = Draft202012Validator(server.VALIDATION_REPORT_OUTPUT_SCHEMA)

    def test_the_real_report_with_its_extra_keys_fits_the_declared_schema(self):
        self.assertEqual([], [e.message for e in self.validator.iter_errors(REAL_REPORT)])
        self.assertTrue(server._conforms(REAL_REPORT, server.VALIDATION_REPORT_OUTPUT_SCHEMA))

    def test_the_published_strict_schema_would_have_rejected_that_real_report(self):
        # The reason the declared schema is looser than the file: the CLI adds `hint`, `autoFixable`.
        from jsonschema import Draft202012Validator

        strict = Draft202012Validator(json.loads(_REPORT_SCHEMA_FILE.read_text(encoding="utf-8")))
        self.assertNotEqual([], list(strict.iter_errors(REAL_REPORT)))

    def test_the_declared_schema_keeps_the_published_schemas_contract_and_status_vocabulary(self):
        published = json.loads(_REPORT_SCHEMA_FILE.read_text(encoding="utf-8"))
        declared = server.VALIDATION_REPORT_OUTPUT_SCHEMA
        self.assertEqual(published["required"], declared["required"])
        self.assertEqual(published["properties"]["contractVersion"], declared["properties"]["contractVersion"])
        self.assertEqual(published["properties"]["status"]["enum"], declared["properties"]["status"]["enum"])
        self.assertEqual(published["properties"]["summary"]["required"], declared["properties"]["summary"]["required"])
        diagnostic = published["$defs"]["diagnostic"]
        declared_item = declared["properties"]["diagnostics"]["items"]
        self.assertTrue(set(diagnostic["properties"]) <= set(declared_item["properties"]),
                        "a field of the published diagnostic is missing from the declared schema")
        self.assertTrue(set(declared_item["required"]) <= set(diagnostic["required"]))

    def test_the_hand_rolled_check_agrees_with_jsonschema_on_every_sample(self):
        good = [REAL_REPORT, {**REAL_REPORT, "status": "passed", "diagnostics": [],
                              "summary": {"errors": 0, "warnings": 0}}]
        bad = [
            {}, [], "x", None, {"status": "failed"},
            {**REAL_REPORT, "contractVersion": "other"},
            {**REAL_REPORT, "status": "bogus"},
            {**REAL_REPORT, "summary": {"errors": -1, "warnings": 0}},
            {**REAL_REPORT, "summary": {"errors": 1.5, "warnings": 0}},
            {**REAL_REPORT, "summary": {"errors": True, "warnings": 0}},
            {**REAL_REPORT, "summary": {"errors": 1}},
            {**REAL_REPORT, "diagnostics": "none"},
            {**REAL_REPORT, "diagnostics": [{"severity": "error"}]},
            {**REAL_REPORT, "diagnostics": [{"severity": 1, "message": "m"}]},
            {**REAL_REPORT, "diagnostics": [{"severity": "error", "message": "m", "hint": 7}]},
            {**REAL_REPORT, "model": None},
            {**REAL_REPORT, "autoFixable": []},
        ]
        for sample in good + bad:
            self.assertEqual(not list(self.validator.iter_errors(sample)),
                             server._conforms(sample, server.VALIDATION_REPORT_OUTPUT_SCHEMA), repr(sample)[:120])
        for sample in good:
            self.assertTrue(server._conforms(sample, server.VALIDATION_REPORT_OUTPUT_SCHEMA))
        for sample in bad:
            self.assertFalse(server._conforms(sample, server.VALIDATION_REPORT_OUTPUT_SCHEMA), repr(sample)[:120])


if __name__ == "__main__":
    unittest.main()
