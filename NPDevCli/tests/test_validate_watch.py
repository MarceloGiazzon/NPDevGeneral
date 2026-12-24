"""`npdev validate --watch`: the check runs again when the model, or a file it includes, is saved.

The check itself is replaced; what is tested is the loop around it and which files it watches.

Run with:
    python -m unittest NPDevCli.tests.test_validate_watch -v
"""

from __future__ import annotations

import json
import os
import sys
import time
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402

_REAL_SLEEP = time.sleep


def _save(path: Path) -> None:
    """A save the watch must notice, whatever the file system's mtime resolution."""
    later = path.stat().st_mtime + 10
    os.utime(path, (later, later))


class ValidateWatchTest(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        (root / "concepts").mkdir()
        self.fragment = root / "concepts" / "order.json"
        self.fragment.write_text(json.dumps({"name": "Order", "fields": []}), encoding="utf-8")
        self.model = root / "model.json"
        self.model.write_text(json.dumps({"concepts": [{"$ref": "concepts/order.json"}]}), encoding="utf-8")
        self.runs: list[str] = []

    def _watch(self, steps, argv=None) -> int:
        """Run the watch; each check does the next step (returns a code, or raises). Ctrl+C after the last one."""
        def one_check(args):
            self.runs.append(args.path)
            if len(self.runs) > len(steps):
                raise KeyboardInterrupt
            return steps[len(self.runs) - 1]()

        polls: list[int] = []

        def bounded_sleep(seconds):
            polls.append(1)
            if len(polls) > 80:
                raise AssertionError("the watch never noticed the save")
            _REAL_SLEEP(seconds)

        with mock.patch.object(npdev_cli, "_run_validate_model", side_effect=one_check), \
                mock.patch("time.sleep", side_effect=bounded_sleep), mock.patch("sys.stderr"):
            return npdev_cli.main(argv or ["validate", "model", str(self.model), "--watch"])

    def test_a_saved_fragment_is_checked_again_and_ctrl_c_returns_the_last_result(self):
        def first():
            _save(self.fragment)
            return 2

        def second():
            _save(self.model)
            return 0

        self.assertEqual(0, self._watch([first, second]))
        self.assertEqual(3, len(self.runs), "one first check, one per save")

    def test_a_check_that_cannot_run_does_not_end_the_watch(self):
        def half_saved():
            _save(self.model)
            raise npdev_cli.CliError("model.json: not valid JSON")

        def fixed():
            _save(self.model)
            return 0

        self.assertEqual(0, self._watch([half_saved, fixed]))
        self.assertEqual(3, len(self.runs))

    def test_validate_watch_alone_checks_model_json_in_this_folder(self):
        previous = os.getcwd()
        os.chdir(self.model.parent)
        try:
            self._watch([], argv=["validate", "--watch"])
        finally:
            os.chdir(previous)
        self.assertEqual(["model.json"], self.runs)


if __name__ == "__main__":
    unittest.main()
