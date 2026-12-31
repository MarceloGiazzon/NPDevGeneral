#!/usr/bin/env python3
"""Lay out the Cloudflare version of the validation service, ready for `npx wrangler deploy`.

    python NPDevContract/portable-validator/cloudflare/build.py

Needs the generated validator (scripts/quality/run-validator-parity.py or the Gradle task packageValidator builds it).
Output: <build root>/gradle/npdev-portable-validator/cloudflare/. Nothing is sent anywhere.
"""
from __future__ import annotations

import json
import os
import shutil
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]
sys.path.insert(0, str(REPO / "NPDevMcp"))
import server  # noqa: E402
import validation_service as service  # noqa: E402

TOOLS = ("npdev_validate", "npdev_core_context", "npdev_get_schema")  # the searches need the indexes of a computer
ABOUT_PACKS = " To check a reusable PACK instead"


def folder() -> Path:
    configured = os.environ.get("NPDEV_BUILD_ROOT", "").strip()
    return (Path(configured) if configured else REPO.parent / "Build") / "gradle" / "npdev-portable-validator"


def core_context(variant: str) -> str:
    answer = server.tool_core_context({"variant": variant})
    if answer["isError"]:
        sys.exit(f"FAIL: {answer['content'][0]['text']}")
    return answer["content"][0]["text"]


def facts() -> dict:
    tools = [tool for tool in service.remote_tools_list() if tool["name"] in TOOLS]
    for tool in tools:
        tool["description"] = tool["description"].split(ABOUT_PACKS)[0]
    schemas = REPO / "NPDevContract" / "schemas"
    return {
        "protocolVersions": list(service.MCP_SUPPORTED_VERSIONS),
        "instructions": service.MCP_INSTRUCTIONS,
        "tools": tools,
        "context": {"compact": core_context("compact"), "full": core_context("full")},
        "schemas": {name: (schemas / f"{name}.schema.json").read_text(encoding="utf-8") for name in ("model", "pack")},
    }


def main() -> int:
    validator = folder() / "root" / "packages" / "npm" / "npdev-validator.js"
    if not validator.is_file():
        sys.exit(f"FAIL: {validator} does not exist; build it with scripts/quality/run-validator-parity.py")
    out = folder() / "cloudflare"
    public = out / "public"
    public.mkdir(parents=True, exist_ok=True)
    for name in ("worker.js", "service.js", "wrangler.jsonc"):
        shutil.copy2(HERE / name, out / name)
    shutil.copy2(validator, out / validator.name)
    (out / "facts.json").write_text(json.dumps(facts(), ensure_ascii=False), encoding="utf-8")

    page = (REPO / "NPDevMcp" / "static" / "validate.html").read_text(encoding="utf-8")
    scripts = '<script src="npdev-validator.js"></script>\n<script src="service.js"></script>\n<script>\n(function () {'
    if page.count("<script>\n(function () {") != 1:
        sys.exit("FAIL: validate.html changed; the place for the validator's scripts was not found")
    (public / "index.html").write_text(page.replace("<script>\n(function () {", scripts), encoding="utf-8")
    shutil.copy2(validator, public / validator.name)
    shutil.copy2(HERE / "service.js", public / "service.js")
    (public / "_headers").write_text(
        "/*\n  Content-Security-Policy: default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'unsafe-inline'; "
        "connect-src *; base-uri 'none'; form-action 'none'\n  X-Content-Type-Options: nosniff\n  Referrer-Policy: no-referrer\n",
        encoding="utf-8")
    print(f"OK: {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
