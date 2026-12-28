"""The authoring gate's Gradle has a limit, and reaching it stops what Gradle started too.

`subprocess.run(timeout=...)` stops only the process it made. For a `.bat` that is `cmd.exe`: the Java under it lives
on, holds the output pipes, and the call never returns.
"""

from __future__ import annotations

import argparse
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402
import npdev_jobs  # noqa: E402

CHILD = "import os, sys, time; open(sys.argv[1], 'w').write(str(os.getpid())); time.sleep(90)"
PARENT = "import subprocess, sys; subprocess.run([sys.executable, '-c', sys.argv[1], sys.argv[2]])"


class CapturedTreeTest(unittest.TestCase):
    def test_a_timeout_stops_the_grandchild_that_holds_the_pipes(self):
        with tempfile.TemporaryDirectory(prefix="npdev-tree-") as temp:
            pid_file = Path(temp) / "pid"
            started = time.monotonic()
            with self.assertRaises(subprocess.TimeoutExpired):
                npdev_cli._run_captured_tree(
                    [sys.executable, "-c", PARENT, CHILD, str(pid_file)], cwd=temp, timeout=6)
            self.assertLess(time.monotonic() - started, 45)
            grandchild = int(pid_file.read_text())
            for _ in range(20):
                if not npdev_jobs.pid_alive(grandchild):
                    break
                time.sleep(0.25)
            self.assertFalse(npdev_jobs.pid_alive(grandchild), "the grandchild is still running")

    def test_a_command_that_ends_gives_its_code_and_decoded_output(self):
        script = "import sys; sys.stdout.buffer.write('não'.encode('utf-8')); sys.stderr.write('why'); sys.exit(3)"
        completed = npdev_cli._run_captured_tree([sys.executable, "-c", script], cwd=None, timeout=60)
        self.assertEqual((3, "não", "why"), (completed.returncode, completed.stdout, completed.stderr))


class AuthoringGateTest(unittest.TestCase):
    def test_the_gate_says_it_was_stopped(self):
        with tempfile.TemporaryDirectory(prefix="npdev-gate-") as temp:
            model = Path(temp) / "model.json"
            model.write_text("{}", encoding="utf-8")
            args = argparse.Namespace(previous=str(model), submitted=str(model), manifest=None, output=temp)
            with mock.patch.object(npdev_cli, "_run_captured_tree",
                                   side_effect=subprocess.TimeoutExpired("gradlew", 900)) as run,                     self.assertRaises(npdev_cli.CliError) as refused:
                npdev_cli._run_authoring_gate(args, archive_dir=None)
        self.assertEqual(npdev_cli.AUTHORING_GATE_TIMEOUT_SECONDS, run.call_args.kwargs["timeout"])
        self.assertIn("did not finish within 900 s", str(refused.exception))


if __name__ == "__main__":
    unittest.main()
