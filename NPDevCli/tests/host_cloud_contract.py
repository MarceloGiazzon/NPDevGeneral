"""The provider's own contract, as a test tool: match a request to a frozen OpenAPI operation, validate it, and build valid sample responses.

The fake Render / Neon / GitHub servers (host_cloud_fakes) ask this module about EVERY request they receive and about EVERY response
they send, so a fake cannot drift from the real API: an operation that is not frozen, a missing required field, a body field the
provider does not know (request bodies are validated as if every object said `additionalProperties: false`), a wrong enum value or a response that does
not match the documented schema is recorded as a violation and the test fails. Offline: reads tests/fixtures/host_cloud/*.openapi.json.

OpenAPI 3.0 is not JSON Schema: `nullable` is converted to a type union, and `oneOf` is read as `anyOf` because Render and GitHub
write `oneOf` over alternatives that all accept the same object (no discriminator ties them to a value), which a strict `oneOf`
would reject. `exclusiveMinimum` stays boolean (Draft 4 reads it the same way).
"""

from __future__ import annotations

import copy
import json
import re
import urllib.parse
from pathlib import Path
from typing import Any

import jsonschema

FIXTURES = Path(__file__).resolve().parent / "fixtures" / "host_cloud"
JSON = "application/json"


def _load(provider: str) -> dict:
    return json.loads((FIXTURES / f"{provider}.openapi.json").read_text(encoding="utf-8"))


def _convert(node: Any) -> Any:
    """OpenAPI 3.0 schema dialect -> JSON Schema Draft 4 (in a copy)."""
    if isinstance(node, list):
        return [_convert(v) for v in node]
    if not isinstance(node, dict):
        return node
    out = {("anyOf" if k == "oneOf" else k): _convert(v) for k, v in node.items()}
    if out.pop("nullable", False) is True:
        if isinstance(out.get("type"), str):
            out["type"] = [out["type"], "null"]
            if "enum" in out and None not in out["enum"]:
                out["enum"] = out["enum"] + [None]
        else:   # a $ref / allOf / oneOf with no plain type: "this, or null"
            out = {"anyOf": [out, {"type": "null"}]}
    return out


def _strictify(node: Any, in_properties: bool = False) -> Any:
    """Request bodies only: an object that lists its properties and says nothing about additionalProperties accepts NO others, so a typo
    in a field name, or a field that belongs to another alternative of an anyOf, is an error and not silently ignored. (An object
    built with allOf is left alone: its properties are spread over the parts.)"""
    if isinstance(node, list):
        return [_strictify(v) for v in node]
    if not isinstance(node, dict):
        return node
    out = {k: _strictify(v, (k == "properties") and not in_properties) if not in_properties else _strictify(v, False) for k, v in node.items()}
    if not in_properties and isinstance(out.get("properties"), dict) and "additionalProperties" not in out and "allOf" not in out:
        out["additionalProperties"] = False
    return out


class Operation:
    def __init__(self, method: str, template: str, spec: dict, doc: dict) -> None:
        self.method, self.template, self.spec, self.doc = method.upper(), template, spec, doc
        self.id = spec.get("operationId", f"{method} {template}")
        self.regex = re.compile("^" + re.sub(r"\{([^}/]+)\}", r"(?P<\1>[^/]+)", re.escape(template).replace(r"\{", "{").replace(r"\}", "}")) + "$")
        item = doc["paths"][template]
        self.parameters = [self._param(p) for p in list(item.get("parameters", [])) + list(spec.get("parameters", []))]
        self.static_segments = len(template.strip("/").split("/")) - template.count("{")

    def _param(self, param: dict) -> dict:
        return self.doc["components"]["parameters"][param["$ref"].rsplit("/", 1)[1]] if "$ref" in param else param

    def query_params(self) -> dict[str, dict]:
        return {p["name"]: p for p in self.parameters if p["in"] == "query"}

    def header_params(self) -> dict[str, dict]:
        return {p["name"].lower(): p for p in self.parameters if p["in"] == "header"}

    def request_schema(self) -> tuple[dict | None, bool]:
        """(schema of the JSON body or None, body required?)"""
        body = self.spec.get("requestBody")
        if not body:
            return None, False
        if "$ref" in body:
            body = self.doc["components"]["requestBodies"][body["$ref"].rsplit("/", 1)[1]]
        content = body.get("content", {})
        return (content.get(JSON) or {}).get("schema"), bool(body.get("required"))

    def request_has_body(self) -> bool:
        return "requestBody" in self.spec

    def response(self, status: int) -> dict | None:
        responses = self.spec.get("responses", {})
        found = responses.get(str(status)) or responses.get("default")
        if found and "$ref" in found:
            found = self.doc["components"]["responses"][found["$ref"].rsplit("/", 1)[1]]
        return found

    def response_schema(self, status: int) -> dict | None:
        found = self.response(status)
        return ((found or {}).get("content", {}).get(JSON) or {}).get("schema")


class Contract:
    def __init__(self, provider: str) -> None:
        self.provider = provider
        self.doc = _convert(_load(provider))
        server = urllib.parse.urlparse(self.doc["servers"][0]["url"])
        self.base_path = server.path.rstrip("/")
        self.operations: list[Operation] = [
            Operation(method, template, spec, self.doc)
            for template, item in self.doc["paths"].items() for method, spec in item.items()
            if method in ("get", "post", "put", "patch", "delete")
        ]
        self.operations.sort(key=lambda o: -o.static_segments)   # a literal segment beats a {variable} one
        self._strict_components = _strictify(self.doc["components"])

    # ---- matching ---------------------------------------------------------------------------------------------------
    def match(self, method: str, path: str) -> tuple[Operation, dict[str, str]] | None:
        if self.base_path and path.startswith(self.base_path + "/"):
            path = path[len(self.base_path):]
        for op in self.operations:
            if op.method == method.upper():
                found = op.regex.match(path)
                if found:
                    return op, {k: urllib.parse.unquote(v) for k, v in found.groupdict().items()}
        return None

    def known_paths(self) -> list[str]:
        return sorted({o.template for o in self.operations})

    # ---- validation -------------------------------------------------------------------------------------------------
    def _validator(self, schema: dict, *, request: bool) -> jsonschema.Draft4Validator:
        if request:
            return jsonschema.Draft4Validator({"components": self._strict_components, "allOf": [_strictify(schema)]})
        return jsonschema.Draft4Validator({"components": self.doc["components"], "allOf": [schema]})

    def validate_value(self, schema: dict, value: Any, *, request: bool = False) -> list[str]:
        out = []
        for err in sorted(self._validator(schema, request=request).iter_errors(value), key=lambda e: list(map(str, e.absolute_path))):
            err = self._closest_reason(err)
            where = "/".join(str(p) for p in list(err.absolute_path)) or "<body>"
            out.append(f"{where}: {err.message[:220]}")
        return out

    def _closest_reason(self, err: Any) -> Any:
        """An anyOf failed: report why the alternative the body was closest to refused it, not "not valid under any of the schemas"."""
        if not err.context:
            return err
        by_alternative: dict[Any, list] = {}
        for sub in err.context:
            by_alternative.setdefault(sub.schema_path[0] if sub.schema_path else None, []).append(sub)
        # fewest errors wins; on a tie the alternative whose error sits deeper got further into the body, so it is the one meant
        closest = min(by_alternative.values(), key=lambda errs: (len(errs), -max(len(e.absolute_path) for e in errs)))
        return self._closest_reason(jsonschema.exceptions.best_match(closest) or err)

    def _resolve(self, schema: dict) -> dict:
        while isinstance(schema, dict) and "$ref" in schema:
            node: Any = {"components": self.doc["components"]}
            for part in schema["$ref"].lstrip("#/").split("/"):
                node = node[part]
            schema = node
        return schema

    def check_request(self, method: str, raw_target: str, headers: dict[str, str], body: bytes) -> tuple[Operation | None, dict[str, str], list[str]]:
        parsed = urllib.parse.urlparse(raw_target)
        found = self.match(method, parsed.path)
        if not found:
            return None, {}, [f"{method} {parsed.path}: not an operation frozen in {self.provider}.openapi.json (known: {', '.join(self.known_paths())})"]
        op, path_params = found
        problems: list[str] = []
        query = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)
        declared = op.query_params()
        for name in query:
            if name not in declared:
                problems.append(f"query {name}: not a parameter of {op.id}")
        for name, param in declared.items():
            if param.get("required") and name not in query:
                problems.append(f"query {name}: required by {op.id}")
            if name in query:
                schema = self._resolve(param.get("schema", {}))
                kind = schema.get("type")
                for raw in query[name]:
                    for piece in (raw.split(",") if kind == "array" else [raw]):
                        item = self._resolve(schema.get("items", {})) if kind == "array" else schema
                        if item.get("enum") and piece not in [str(e) for e in item["enum"]]:
                            problems.append(f"query {name}={piece}: not in the enum of {op.id}")
                        if item.get("type") == "integer" and not re.fullmatch(r"-?\d+", piece):
                            problems.append(f"query {name}={piece}: not an integer")
        schema, required = op.request_schema()
        content_type = headers.get("content-type", "").split(";")[0].strip().lower()
        if schema is not None:
            if not body:
                if required:
                    problems.append(f"body: required by {op.id}")
            else:
                if content_type != JSON:
                    problems.append(f"content-type {content_type!r}: {op.id} takes {JSON}")
                try:
                    value = json.loads(body)
                except ValueError as exc:
                    problems.append(f"body: not JSON ({exc})")
                else:
                    problems.extend(f"body {p}" for p in self.validate_value(schema, value, request=True))
        elif body and not op.request_has_body():
            problems.append(f"body: {op.id} takes no request body")
        return op, path_params, problems

    def check_response(self, op: Operation, status: int, body: Any) -> list[str]:
        documented = op.response(status)
        if documented is None:
            return [f"{op.id}: status {status} is not documented (documented: {', '.join(op.spec.get('responses', {}))})"]
        schema = op.response_schema(status)
        if schema is None or body is None:
            return []
        return [f"response {p}" for p in self.validate_value(schema, body)]

    # ---- valid samples ----------------------------------------------------------------------------------------------
    def sample(self, schema: dict, _stack: tuple[str, ...] = ()) -> Any:
        """A minimal instance that satisfies `schema`: required properties only, first alternative of a oneOf/anyOf."""
        if "$ref" in schema:
            if schema["$ref"] in _stack:
                return None
            return self.sample(self._resolve(schema), _stack + (schema["$ref"],))
        for key in ("oneOf", "anyOf"):
            if schema.get(key):
                return self.sample(schema[key][0], _stack)
        if schema.get("allOf"):
            merged: Any = {}
            for sub in schema["allOf"]:
                piece = self.sample(sub, _stack)
                if isinstance(piece, dict) and isinstance(merged, dict):
                    merged.update(piece)
                else:
                    merged = piece
            return merged
        if "enum" in schema:
            return next((e for e in schema["enum"] if e is not None), None)
        if "default" in schema and schema.get("type") != "object":
            return schema["default"]
        kind = schema.get("type")
        if isinstance(kind, list):
            kind = next((k for k in kind if k != "null"), "null")
        if kind == "object" or "properties" in schema:
            out = {}
            for name in schema.get("required", []):
                sub = (schema.get("properties") or {}).get(name)
                out[name] = self.sample(sub, _stack) if sub else "x"
            return out
        if kind == "array":
            items = schema.get("items") or {}
            return [self.sample(items, _stack)] if schema.get("minItems", 0) > 0 else []
        if kind == "integer":
            return int(schema.get("minimum", 0)) + (1 if schema.get("exclusiveMinimum") else 0)
        if kind == "number":
            return float(schema.get("minimum", 0)) + (1 if schema.get("exclusiveMinimum") else 0)
        if kind == "boolean":
            return False
        fmt = schema.get("format")
        if fmt == "date-time":
            return "2026-01-01T00:00:00Z"
        if fmt == "date":
            return "2026-01-01"
        if fmt == "uuid":
            return "00000000-0000-4000-8000-000000000000"
        if fmt in ("uri", "url"):
            return "https://example.invalid/x"
        if fmt == "email":
            return "someone@example.invalid"
        return "x" * int(schema.get("minLength", 1)) if kind in ("string", None) else None

    def sample_response(self, op: Operation, status: int) -> Any:
        schema = op.response_schema(status)
        return None if schema is None else self.sample(schema)
