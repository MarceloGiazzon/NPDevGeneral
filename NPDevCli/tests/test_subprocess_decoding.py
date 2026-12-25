"""Guard: every subprocess call that asks for text mode must say how to handle undecodable bytes.

Why: under PYTHONUTF8=1 (the Manager sets it), `text=True` decodes a child's output with UTF-8 in a reader thread.
On a non-English Windows the console code page writes accented bytes that UTF-8 cannot read; the reader thread dies
with UnicodeDecodeError and stdout comes back as None. `errors="replace"` keeps the call alive.

Scope: every .py file under NPDevCli/ and NPDevMcp/, except test folders and NPDevCli/independent_tester.
Only `subprocess.<name>(...)` and bare `<name>(...)` calls to run / Popen / check_output / call / check_call are
checked, and only when `text=True` or `universal_newlines=True` is passed as a literal True.
"""

import ast
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCAN_ROOTS = ("NPDevCli", "NPDevMcp")
EXCLUDED_DIR_NAMES = {"tests", "independent_tester", "__pycache__"}
SUBPROCESS_CALLS = {"run", "Popen", "check_output", "call", "check_call"}
TEXT_MODE_KEYWORDS = ("text", "universal_newlines")


def _iter_scanned_files():
    for root_name in SCAN_ROOTS:
        root = REPO_ROOT / root_name
        for path in sorted(root.rglob("*.py")):
            relative_parts = path.relative_to(REPO_ROOT).parts[:-1]
            if any(part in EXCLUDED_DIR_NAMES for part in relative_parts):
                continue
            yield path


def _is_subprocess_call(func):
    if isinstance(func, ast.Attribute):
        return func.attr in SUBPROCESS_CALLS and isinstance(func.value, ast.Name) and func.value.id == "subprocess"
    if isinstance(func, ast.Name):
        return func.id in SUBPROCESS_CALLS
    return False


def _is_text_mode_without_errors(call):
    keywords = {kw.arg: kw.value for kw in call.keywords if kw.arg is not None}
    if "errors" in keywords:
        return False
    for name in TEXT_MODE_KEYWORDS:
        value = keywords.get(name)
        if isinstance(value, ast.Constant) and value.value is True:
            return True
    return False


def find_undecodable_text_calls():
    """Return a sorted list of 'relative/path.py:line' strings for offending calls."""
    offenders = []
    for path in _iter_scanned_files():
        tree = ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
        for node in ast.walk(tree):
            if isinstance(node, ast.Call) and _is_subprocess_call(node.func) and _is_text_mode_without_errors(node):
                relative = path.relative_to(REPO_ROOT).as_posix()
                offenders.append(f"{relative}:{node.lineno}")
    return sorted(offenders)


class SubprocessDecodingGuardTest(unittest.TestCase):
    def test_text_mode_subprocess_calls_pass_errors_argument(self):
        offenders = find_undecodable_text_calls()
        self.assertEqual(
            offenders,
            [],
            "subprocess calls with text=True / universal_newlines=True and no errors= argument "
            "(add errors=\"replace\"):\n  " + "\n  ".join(offenders),
        )


if __name__ == "__main__":
    unittest.main()
