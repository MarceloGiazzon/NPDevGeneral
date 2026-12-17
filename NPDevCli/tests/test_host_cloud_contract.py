"""The test tool of `npdev host deploy --api` (host_cloud_contract) must itself be trustworthy: it has to ACCEPT everything the frozen
Render / Neon / GitHub OpenAPI documents allow and REFUSE what they forbid, or the fake servers built on it prove nothing. Offline."""

from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from host_cloud_contract import FIXTURES, Contract  # noqa: E402

GOOD_RENDER_BODY = {
    "type": "web_service", "name": "app", "ownerId": "tea-1", "repo": "https://github.com/x/y", "envVars": [{"key": "A", "value": "1"}, {"key": "S", "generateValue": True}],
    "serviceDetails": {"runtime": "docker", "plan": "free", "region": "oregon", "envSpecificDetails": {"dockerfilePath": "./Dockerfile.build"}},
}


class FrozenFixtureTests(unittest.TestCase):
    def test_sources_record_where_each_slice_came_from(self) -> None:
        sources = json.loads((FIXTURES / "SOURCES.json").read_text(encoding="utf-8"))
        self.assertEqual(sorted(sources), ["github", "neon", "render"])
        for name, entry in sources.items():
            self.assertTrue(entry["url"].startswith("https://"), name)
            self.assertEqual(len(entry["fullDocumentSha256"]), 64, name)
            self.assertGreater(len(entry["operations"]), 3, name)

    def test_every_frozen_operation_is_a_known_operation_of_its_contract(self) -> None:
        sources = json.loads((FIXTURES / "SOURCES.json").read_text(encoding="utf-8"))
        for name, entry in sources.items():
            contract = Contract(name)
            have = {f"{o.method} {o.template}" for o in contract.operations}
            self.assertEqual(have, set(entry["operations"]), name)


class SamplesPassTheirOwnContractTests(unittest.TestCase):
    """A generated sample is the fakes' starting point: if the sampler or the dialect conversion were wrong, a fake would be built on sand."""

    def test_samples_of_every_request_and_success_response_validate(self) -> None:
        for provider in ("render", "neon", "github"):
            contract = Contract(provider)
            for op in contract.operations:
                schema, _ = op.request_schema()
                if schema is not None:
                    self.assertEqual(contract.validate_value(schema, contract.sample(schema), request=True), [], f"{provider} {op.id} request")
                for status in op.spec["responses"]:
                    if status.startswith("2"):
                        self.assertEqual(contract.check_response(op, int(status), contract.sample_response(op, int(status))), [], f"{provider} {op.id} {status}")


class MatchingTests(unittest.TestCase):
    def test_a_path_is_matched_to_its_operation_with_the_variables_extracted(self) -> None:
        contract = Contract("render")
        op, params = contract.match("GET", "/v1/services/srv-1/deploys/dep-9")
        self.assertEqual((op.id, params), ("retrieve-deploy", {"serviceId": "srv-1", "deployId": "dep-9"}))
        self.assertEqual(contract.match("POST", "/v1/services/srv-1/suspend")[0].id, "suspend-service")
        self.assertEqual(contract.match("GET", "/services")[0].id, "list-services", "the base path is optional in a path that has none")

    def test_a_request_for_an_operation_that_was_not_frozen_is_a_violation_not_a_silent_404(self) -> None:
        op, _, problems = Contract("render").check_request("GET", "/v1/blueprints", {}, b"")
        self.assertIsNone(op)
        self.assertIn("not an operation frozen", problems[0])
        _, _, wrong_method = Contract("neon").check_request("PUT", "/api/v2/projects", {}, b"")
        self.assertTrue(wrong_method)


class RequestValidationTests(unittest.TestCase):
    def check(self, provider: str, method: str, target: str, body: object = None, content_type: str = "application/json") -> list[str]:
        raw = b"" if body is None else json.dumps(body).encode("utf-8")
        return Contract(provider).check_request(method, target, {"content-type": content_type}, raw)[2]

    def test_the_request_the_client_will_send_is_accepted(self) -> None:
        self.assertEqual(self.check("render", "POST", "/v1/services", GOOD_RENDER_BODY), [])
        self.assertEqual(self.check("neon", "POST", "/api/v2/projects", {"project": {"name": "x", "region_id": "aws-us-east-2", "pg_version": 17}}), [])
        self.assertEqual(self.check("github", "POST", "/user/repos", {"name": "r", "private": True, "auto_init": False}), [])

    def test_a_typo_in_a_field_name_is_caught_at_any_depth(self) -> None:
        deep = json.loads(json.dumps(GOOD_RENDER_BODY))
        deep["serviceDetails"]["envSpecificDetails"] = {"dockerfilePat": "./x"}
        self.assertIn("dockerfilePat", " ".join(self.check("render", "POST", "/v1/services", deep)))
        self.assertTrue(self.check("render", "POST", "/v1/services", {**GOOD_RENDER_BODY, "nmae": "x"}))
        self.assertTrue(self.check("render", "POST", "/v1/services", {**GOOD_RENDER_BODY, "envVars": [{"key": "A", "valu": "1"}]}))

    def test_a_value_outside_the_documented_enum_is_caught(self) -> None:
        bad_plan = json.loads(json.dumps(GOOD_RENDER_BODY))
        bad_plan["serviceDetails"]["plan"] = "gold"
        problems = self.check("render", "POST", "/v1/services", bad_plan)
        self.assertEqual(len(problems), 1)
        self.assertIn("'gold' is not one of", problems[0])
        self.assertTrue(self.check("render", "POST", "/v1/services", {**GOOD_RENDER_BODY, "type": "nope"}))

    def test_a_missing_required_field_or_body_is_caught(self) -> None:
        self.assertIn("ownerId", " ".join(self.check("render", "POST", "/v1/services", {"type": "web_service", "name": "a"})))
        self.assertIn("required", " ".join(self.check("neon", "POST", "/api/v2/projects", {})))
        self.assertIn("body: required"," ".join(Contract("github").check_request("POST", "/user/repos", {}, b"")[2]))

    def test_wrong_content_type_unknown_or_missing_query_and_unexpected_body_are_caught(self) -> None:
        self.assertIn("content-type", " ".join(self.check("render", "POST", "/v1/services", GOOD_RENDER_BODY, content_type="text/plain")))
        self.assertIn("not a parameter", " ".join(self.check("render", "GET", "/v1/services?nmae=x")))
        self.assertIn("required", " ".join(self.check("neon", "GET", "/api/v2/projects/p1/connection_uri?database_name=neondb")))
        self.assertEqual(self.check("neon", "GET", "/api/v2/projects/p1/connection_uri?database_name=neondb&role_name=r"), [])
        self.assertIn("takes no request body", " ".join(self.check("render", "DELETE", "/v1/services/srv-1", {"x": 1})))
        self.assertIn("not an integer", " ".join(self.check("render", "GET", "/v1/services?limit=many")))


class ResponseValidationTests(unittest.TestCase):
    def test_an_undocumented_status_or_a_wrong_shape_is_a_violation(self) -> None:
        contract = Contract("render")
        op = contract.match("DELETE", "/v1/services/srv-1")[0]
        self.assertEqual(contract.check_response(op, 204, None), [])
        self.assertIn("not documented", " ".join(contract.check_response(op, 202, None)))
        create = contract.match("POST", "/v1/services")[0]
        self.assertTrue(contract.check_response(create, 201, {"service": {"id": "srv-1"}, "deployId": "d"}), "an incomplete service is not a documented service")

    def test_the_sample_of_an_error_carries_the_documented_fields(self) -> None:
        neon = Contract("neon")
        op = neon.match("GET", "/api/v2/projects/p1")[0]
        self.assertEqual(neon.check_response(op, 404, {"code": "NOT_FOUND", "message": "gone"}), [])
        self.assertTrue(neon.check_response(op, 404, {"oops": 1}))


if __name__ == "__main__":
    unittest.main()
