"""`npdev mcp install --client claude-code`: the optional `permissions.allow` hint.

What is pinned:
  - the rules come from the server's own TOOL_META (`readOnlyHint: true`), named
    `mcp__npdev__<tool>`, and no writing tool is among them;
  - a server file that cannot be loaded gives no rules (the hint is advice, never a failure);
  - the hint prints only for claude-code, and only prints (no file is written for it).

Run with:
    python -m unittest NPDevCli/tests/test_mcp_install_allow_hint.py
"""

from __future__ import annotations

import argparse
import contextlib
import io
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402

REPO = Path(__file__).resolve().parents[2]
SERVER = REPO / "NPDevMcp" / "server.py"
WRITERS = {"npdev_author_submit", "npdev_generate", "npdev_build_and_run", "npdev_close_loop",
           "npdev_build_review_pack", "npdev_ingest_review_verdict"}


class McpAllowRulesTest(unittest.TestCase):
    def test_rules_are_the_read_only_tools_of_the_real_server(self) -> None:
        rules = npdev_cli._mcp_read_only_allow_rules(SERVER)
        self.assertIn("mcp__npdev__npdev_validate", rules)
        self.assertIn("mcp__npdev__npdev_core_context", rules)
        self.assertTrue(all(rule.startswith("mcp__npdev__npdev_") for rule in rules))
        for writer in WRITERS:
            self.assertNotIn(f"mcp__npdev__{writer}", rules)

    def test_an_unloadable_server_gives_no_rules(self) -> None:
        with tempfile.TemporaryDirectory(prefix="npdev-mcp-hint-") as tmp:
            broken = Path(tmp) / "server.py"
            broken.write_text("raise RuntimeError('boom')\n", encoding="utf-8")
            self.assertEqual(npdev_cli._mcp_read_only_allow_rules(broken), [])
            self.assertEqual(npdev_cli._mcp_read_only_allow_rules(Path(tmp) / "missing.py"), [])

    def test_print_mode_shows_the_hint_for_claude_code_only(self) -> None:
        def run(client: str | None) -> str:
            out = io.StringIO()
            args = argparse.Namespace(client=client, print_only=True)
            with contextlib.redirect_stdout(out):
                self.assertEqual(npdev_cli.run_mcp_install(args), 0)
            return out.getvalue()

        claude_code = run("claude-code")
        self.assertIn('"permissions"', claude_code)
        self.assertIn("mcp__npdev__npdev_validate", claude_code)
        self.assertNotIn("mcp__npdev__npdev_generate", claude_code)
        self.assertNotIn('"permissions"', run("claude-desktop"))
        self.assertNotIn('"permissions"', run(None))

    def test_writing_mode_writes_only_the_mcp_config(self) -> None:
        with tempfile.TemporaryDirectory(prefix="npdev-mcp-hint-") as tmp:
            cwd = os.getcwd()
            os.chdir(tmp)
            try:
                out = io.StringIO()
                args = argparse.Namespace(client="claude-code", print_only=False)
                with contextlib.redirect_stdout(out):
                    self.assertEqual(npdev_cli.run_mcp_install(args), 0)
            finally:
                os.chdir(cwd)
            written = json.loads((Path(tmp) / ".mcp.json").read_text(encoding="utf-8"))
            self.assertIn("npdev", written["mcpServers"])
            self.assertNotIn("permissions", written)
            self.assertFalse((Path(tmp) / ".claude").exists())
            self.assertIn("mcp__npdev__npdev_validate", out.getvalue())


if __name__ == "__main__":
    unittest.main()
