"""`npdev doctor`'s first-run text output: the NPDev libraries row, the hidden engine table
(`--engines`), the one-line engine count, and the closing "Next:" line.

What is pinned:
  - the libraries row says "built" or "not built yet: run `npdev setup`", and a missing setup never
    changes the exit code;
  - the engine table is hidden without --engines and shown with it;
  - --json keeps the same keys and carries the table data, with no libraries row in `checks`;
  - the last line is "Next: npdev setup" when setup has not run, else "Next: npdev init ../my-app".

Every environment-dependent check is patched, and NPDEV_BUILD_ROOT points at a temp directory, so
nothing here reads or writes a real Build folder.

Run with:
    python -m pytest NPDevCli/tests/test_doctor_first_run.py -q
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
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402

MATRIX = (
    "capability          H2   PostgreSQL\n"
    "--------------------------------------\n"
    "DDL_IN_TRANSACTION  no   yes\n"
    "SNAPSHOT_RESTORE    no   yes\n"
)

JSON_KEYS = {
    "schemaVersion", "command", "ok", "exitCode", "checks",
    "storageCapabilities", "storageCapabilitiesUnavailableReason",
}


class DoctorFirstRunTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory(prefix="npdev-doctor-first-run-")
        self.tmp_path = Path(self._tmp.name)
        self._saved = {
            name: getattr(npdev_cli, name) for name in (
                "_runtimehost_libs_built", "_storage_capability_matrix", "_database_checks",
                "_scrapforai_check", "java_launcher", "_default_runtimehost_libs_dir",
                "_cli_command_for_next_steps",
            )
        }
        self._saved_env = {k: os.environ.get(k) for k in ("JAVA_HOME", "NPDEV_BUILD_ROOT")}
        os.environ.pop("JAVA_HOME", None)
        os.environ["NPDEV_BUILD_ROOT"] = str(self.tmp_path / "Build")

        npdev_cli._database_checks = lambda app_path: []
        npdev_cli._scrapforai_check = lambda: npdev_cli._check("scrapforai", "ScrapForAI", "pass")
        npdev_cli.java_launcher = lambda: "/fake/bin/java"
        npdev_cli._default_runtimehost_libs_dir = lambda: self.tmp_path
        npdev_cli._cli_command_for_next_steps = lambda: "npdev"

    def tearDown(self) -> None:
        for name, value in self._saved.items():
            setattr(npdev_cli, name, value)
        for key, value in self._saved_env.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value
        self._tmp.cleanup()

    def _run(self, *, built: bool, engines: bool = False, json_mode: bool = False,
             matrix: str | None = MATRIX) -> tuple[int, str]:
        npdev_cli._runtimehost_libs_built = lambda: built
        npdev_cli._storage_capability_matrix = lambda: (matrix, "" if matrix is not None else "no jars")
        real_run = npdev_cli.subprocess.run

        def fake_run(cmd, *args_, **kwargs):
            if isinstance(cmd, list) and len(cmd) >= 2 and str(cmd[1]) == "-version":
                return SimpleNamespace(returncode=0, stdout="", stderr='java version "17.0.12"')
            return real_run(cmd, *args_, **kwargs)

        npdev_cli.subprocess.run = fake_run
        args = argparse.Namespace(app=None, json=json_mode, engines=engines)
        buf = io.StringIO()
        try:
            with contextlib.redirect_stdout(buf):
                code = npdev_cli.run_doctor(args)
        finally:
            npdev_cli.subprocess.run = real_run
        return code, buf.getvalue()

    # --- libraries row -------------------------------------------------------------------------

    def test_libraries_row_built(self) -> None:
        _, out = self._run(built=True)
        self.assertIn("NPDev libraries: built", out)
        self.assertNotIn("not built yet", out)

    def test_libraries_row_not_built_and_exit_code_unchanged(self) -> None:
        code_built, _ = self._run(built=True)
        code_missing, out = self._run(built=False)
        self.assertIn(
            "NPDev libraries: not built yet: run `npdev setup` (about 10 minutes, once per clone)", out)
        self.assertEqual(code_built, code_missing,
                         "a missing `npdev setup` is a warning, so it must not change the exit code")

    def test_built_helper_uses_setup_manifest_as_the_signal(self) -> None:
        # Redirected to a temp build root (NPDEV_BUILD_ROOT set in setUp), so no real folder is touched.
        self.assertFalse(npdev_cli._runtimehost_libs_built())
        libs = self.tmp_path / "Build" / "runtimehost-libs"
        libs.mkdir(parents=True)
        self.assertFalse(npdev_cli._runtimehost_libs_built(), "jar folder alone is not 'built'")
        (libs / "runtimehost-libs-manifest.json").write_text("{}", encoding="utf-8")
        self.assertTrue(npdev_cli._runtimehost_libs_built())

    # --- engine table ----------------------------------------------------------------------------

    def test_engine_table_hidden_without_flag_shows_count(self) -> None:
        _, out = self._run(built=True, engines=False)
        self.assertNotIn("Storage engines:", out)
        self.assertNotIn("cannot do", out)
        self.assertIn("Database engines: 2 available (run `npdev doctor --engines` for details)", out)

    def test_engine_table_shown_with_flag(self) -> None:
        _, out = self._run(built=True, engines=True)
        self.assertIn("Storage engines:", out)
        self.assertIn("H2: cannot do DDL_IN_TRANSACTION, SNAPSHOT_RESTORE", out)
        self.assertIn("PostgreSQL: supports everything NPDev asks for", out)
        self.assertNotIn("Database engines:", out)

    def test_engine_count_when_matrix_unavailable(self) -> None:
        _, out = self._run(built=True, engines=False, matrix=None)
        self.assertIn("Database engines: unavailable (no jars)", out)

    # --- --json --------------------------------------------------------------------------------

    def test_json_keys_and_table_data_unchanged(self) -> None:
        code, out = self._run(built=False, json_mode=True)
        result = json.loads(out)
        self.assertEqual(set(result), JSON_KEYS)
        self.assertEqual(result["command"], "doctor")
        self.assertEqual(result["storageCapabilities"], MATRIX)
        self.assertIsNone(result["storageCapabilitiesUnavailableReason"])
        self.assertEqual(result["exitCode"], code)
        check_ids = {c["id"] for c in result["checks"]}
        self.assertNotIn("runtimehost-libs-built", check_ids,
                         "the libraries row is text-only; it must not leak into checks")
        self.assertNotIn("NPDev libraries", out)
        self.assertNotIn("Next:", out)

    def test_json_ignores_engines_flag(self) -> None:
        _, plain = self._run(built=True, json_mode=True, engines=False)
        _, with_flag = self._run(built=True, json_mode=True, engines=True)
        self.assertEqual(json.loads(plain), json.loads(with_flag))

    # --- Next: line ------------------------------------------------------------------------------

    def test_next_line_when_setup_not_run(self) -> None:
        _, out = self._run(built=False)
        self.assertEqual(out.rstrip().splitlines()[-1], "Next: npdev setup")

    def test_next_line_when_setup_done(self) -> None:
        _, out = self._run(built=True)
        self.assertEqual(out.rstrip().splitlines()[-1], "Next: npdev init ../my-app")

    def test_next_line_uses_the_launcher_helper(self) -> None:
        npdev_cli._cli_command_for_next_steps = lambda: "CLI_X"
        _, out = self._run(built=False)
        self.assertEqual(out.rstrip().splitlines()[-1], "Next: CLI_X setup")

    def test_next_line_is_last_with_engines_flag(self) -> None:
        _, out = self._run(built=True, engines=True)
        self.assertEqual(out.rstrip().splitlines()[-1], "Next: npdev init ../my-app")


if __name__ == "__main__":
    unittest.main()
