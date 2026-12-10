#!/usr/bin/env python3
"""The curated data behind the contributor graphs (scripts/docs/generate_platform_graphs.py) has not drifted from the code.

    python -I scripts/quality/check-graph-sources.py

WHAT IT CHECKS (code, JSON and Java sources only -- no markdown is read)
  1. FLOW STATES.  scripts/policy/flow-lifecycle-edges.json names exactly the values of the Java enum FlowInstanceStatus,
                   and exactly the step kinds of FlowStepDefinition.Type.
  2. FLOW METHODS. Every method the curated transitions cite still exists in NPDevKernel/kernel/src/main/java. (The curated
                   file cites method NAMES, never line numbers: a line number drifts the day after it is written.)
  3. PIPELINE.     Every file scripts/policy/pipeline-stages.json cites exists, and every cited symbol (entry class,
                   method, script) is still written in that file.

Why: the flow transition table and the "idea to running app" map are the pages a new contributor reads first; a
citation that points at a deleted method teaches the wrong thing with every gate green. The verification itself lives in
the generator (`python scripts/docs/generate_platform_graphs.py --check` runs the same code), so the page and the check
cannot disagree.

Invoked by run-ai-knowledge-gate.ps1. Level core; triggers are the two curated files, the flow enums and the generator.
"""
from __future__ import annotations

import importlib.util
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]


def main() -> int:
    path = REPO_ROOT / "scripts" / "docs" / "generate_platform_graphs.py"
    spec = importlib.util.spec_from_file_location("npdev_platform_graphs", path)
    module = importlib.util.module_from_spec(spec)
    sys.modules["npdev_platform_graphs"] = module
    spec.loader.exec_module(module)
    problems = module.verify_sources(module.check_root(REPO_ROOT))
    for problem in problems:
        print(f"FAIL: {problem}")
    if problems:
        print(f"check-graph-sources: {len(problems)} problem(s). Fix scripts/policy/flow-lifecycle-edges.json or "
              "scripts/policy/pipeline-stages.json (cite symbols, not lines), then run "
              "python scripts/docs/generate_platform_graphs.py --check")
        return 1
    print("check-graph-sources: OK (flow edges and pipeline stages match the sources)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
