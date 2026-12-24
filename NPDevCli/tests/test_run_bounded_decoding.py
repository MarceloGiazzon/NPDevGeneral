"""`npdev run app` must show the generator's own error even when the child writes bytes that are not UTF-8."""

from __future__ import annotations

import sys
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import npdev_cli  # noqa: E402


class RunBoundedDecodingTest(unittest.TestCase):

    def test_undecodable_output_keeps_the_error_text(self) -> None:
        # 0x81 is undefined in cp1252 and "\xe3o" is invalid UTF-8, so neither default decoding can read this.
        script = (
            "import sys; sys.stdout.buffer.write(b'BUILD FAILED: caminho n\\x81\\xe3o encontrado\\r\\n');"
            " sys.stderr.buffer.write(b'what went wrong\\n'); sys.exit(1)"
        )

        completed = npdev_cli._run_bounded([sys.executable, "-c", script], None, time.monotonic() + 60)

        self.assertEqual(1, completed.returncode)
        self.assertIn("BUILD FAILED: caminho", completed.stdout)
        self.assertIn("encontrado\n", completed.stdout)
        self.assertIn("what went wrong", completed.stderr)


if __name__ == "__main__":
    unittest.main()
