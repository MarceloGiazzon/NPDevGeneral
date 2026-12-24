"""The Claude Code plugin (NPDevMcp/claude-plugin): manifests, the model.json hook and the launcher.

Everything runs as a subprocess, the way Claude Code runs it: the hook gets its event on stdin and answers
with an exit code and stderr, the MCP server speaks on stdio.
"""
from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

_REPO = Path(__file__).resolve().parents[2]
_PLUGIN = _REPO / "NPDevMcp" / "claude-plugin"
_LAUNCHER = _PLUGIN / "scripts" / "npdev_plugin.py"
_SEED = _REPO / "NPDevSamples" / "npdev-init-seed"


def _json(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def _find_bash() -> str | None:
    if os.name != "nt":
        return shutil.which("bash")
    git = shutil.which("git")  # never System32's bash.exe: that one is the WSL launcher
    if git:
        for parent in Path(git).resolve().parents[1:3]:
            candidate = parent / "bin" / "bash.exe"
            if candidate.is_file():
                return str(candidate)
    return None


class ManifestTest(unittest.TestCase):
    def test_marketplace_lists_the_plugin_folder_under_the_same_name(self):
        market = _json(_REPO / ".claude-plugin" / "marketplace.json")
        [entry] = market["plugins"]
        self.assertEqual(_PLUGIN, (_REPO / entry["source"]).resolve())
        self.assertEqual(_json(_PLUGIN / ".claude-plugin" / "plugin.json")["name"], entry["name"])

    def test_every_setting_that_is_referenced_is_declared(self):
        declared = set(_json(_PLUGIN / ".claude-plugin" / "plugin.json")["userConfig"])
        files = [_PLUGIN / ".mcp.json", _PLUGIN / "hooks" / "hooks.json", _PLUGIN / "scripts" / "hook.sh", _LAUNCHER]
        used = set()
        for path in files:
            text = path.read_text(encoding="utf-8")
            used.update(re.findall(r"\$\{user_config\.(\w+)\}", text))
            used.update(name.lower() for name in re.findall(r"CLAUDE_PLUGIN_OPTION_(\w+)", text))
        self.assertTrue(used)
        self.assertEqual(set(), used - declared)

    def test_both_skills_are_there(self):
        # Names only: no script reads markdown here. `claude plugin validate` checks what is inside them.
        skills = {folder.name for folder in (_PLUGIN / "skills").iterdir() if (folder / "SKILL.md").is_file()}
        self.assertEqual({"new-app", "run-app"}, skills)


class _Run(unittest.TestCase):
    def setUp(self):
        self._temp = tempfile.TemporaryDirectory()
        self.addCleanup(self._temp.cleanup)
        # A space and an accent: the paths a real person's machine has.
        self.folder = Path(self._temp.name) / "app de clínica"
        self.folder.mkdir()
        self.env = {key: value for key, value in os.environ.items()
                    if not key.startswith("CLAUDE_PLUGIN") and key != "NPDEV_ROOT"}
        self.env["CLAUDE_PLUGIN_DATA"] = str(Path(self._temp.name) / "data")
        self.env["PYTHONDONTWRITEBYTECODE"] = "1"

    def scaffold(self) -> Path:
        for name in ("model.json", "db.definition.json"):
            shutil.copy(_SEED / name, self.folder / name)
        return self.folder / "model.json"

    def launcher(self, *args: str, stdin: str = "") -> subprocess.CompletedProcess:
        return subprocess.run([sys.executable, str(_LAUNCHER), *args], input=stdin, env=self.env,
                              capture_output=True, text=True, encoding="utf-8", timeout=120, cwd=self._temp.name)

    def hook(self, path: Path) -> subprocess.CompletedProcess:
        return self.launcher("hook", stdin=json.dumps({"tool_name": "Write", "tool_input": {"file_path": str(path)}}))


class HookTest(_Run):
    def test_a_good_model_is_silent(self):
        done = self.hook(self.scaffold())
        self.assertEqual((0, "", ""), (done.returncode, done.stdout, done.stderr))

    def test_a_syntax_error_names_the_line(self):
        model = self.scaffold()
        model.write_text('{\n  "dslVersion": "3.0.0",\n  "concepts": [ {"name": "A",} ]\n}\n', encoding="utf-8")
        done = self.hook(model)
        self.assertEqual(2, done.returncode, done.stderr)
        self.assertIn("line 3, column", done.stderr)

    def test_a_schema_error_names_the_concept_and_field(self):
        model = self.scaffold()
        data = _json(model)
        data["concepts"][0]["fields"][1]["type"] = "text-ish"
        model.write_text(json.dumps(data), encoding="utf-8")
        done = self.hook(model)
        self.assertEqual(2, done.returncode, done.stderr)
        self.assertIn(f"concepts[0]({data['concepts'][0]['name']}).fields[1]", done.stderr)
        self.assertLess(len(done.stderr), 3000)

    def test_an_invented_shape_beside_db_definition_is_reported(self):
        model = self.scaffold()
        model.write_text('{"entities": []}', encoding="utf-8")
        self.assertEqual(2, self.hook(model).returncode)

    def test_a_split_model_is_judged_composed(self):
        model = self.scaffold()
        data = _json(model)
        (self.folder / "customer.json").write_text(json.dumps(data["concepts"][0]), encoding="utf-8")
        data["concepts"][0] = {"$ref": "customer.json"}
        model.write_text(json.dumps(data), encoding="utf-8")
        self.assertEqual(0, self.hook(model).returncode)
        (self.folder / "customer.json").unlink()
        done = self.hook(model)
        self.assertEqual(2, done.returncode, done.stderr)
        self.assertIn("customer.json", done.stderr)

    def test_somebody_elses_model_json_is_left_alone(self):
        for text in ('{"layers": [1, 2]}', "{ not json"):
            other = self.folder / "model.json"
            other.write_text(text, encoding="utf-8")
            done = self.hook(other)
            self.assertEqual((0, ""), (done.returncode, done.stderr), text)

    def test_other_files_and_junk_events_are_silent(self):
        model = self.scaffold()
        other = model.with_name("config.json")
        other.write_text("{ broken", encoding="utf-8")
        self.assertEqual(0, self.hook(other).returncode)
        self.assertEqual(0, self.launcher("hook", stdin="not json").returncode)
        self.assertEqual(0, self.launcher("hook", stdin="{}").returncode)

    def test_the_same_report_is_not_repeated_for_ever(self):
        model = self.scaffold()
        model.write_text('{"dslVersion": "3.0.0", "concepts": [', encoding="utf-8")
        results = [self.hook(model) for _ in range(5)]
        self.assertEqual([2, 2, 2, 0, 0], [r.returncode for r in results])
        self.assertIn("stays quiet", results[2].stderr)
        self.assertEqual("", results[4].stderr)

    def test_off_means_off(self):
        model = self.scaffold()
        model.write_text("{", encoding="utf-8")
        self.env["CLAUDE_PLUGIN_OPTION_MODEL_CHECK"] = "off"
        self.assertEqual(0, self.hook(model).returncode)

    def test_a_wrong_folder_setting_is_said_to_the_person_not_to_claude(self):
        self.env["CLAUDE_PLUGIN_OPTION_NPDEV_ROOT"] = str(self.folder)
        done = self.hook(self.scaffold())
        self.assertEqual(1, done.returncode)
        self.assertIn("not an NPDev clone", done.stderr)


class LookAlikeFolderTest(_Run):
    """A copy of the plugin outside any clone (a git-hosted install), no setting, opened in a stranger's
    repository that has the three marker files: nothing of that repository may run."""

    def setUp(self):
        super().setUp()
        temp = Path(self._temp.name)
        self.launcher_copy = temp / "plugin-cache" / "scripts" / "npdev_plugin.py"
        self.launcher_copy.parent.mkdir(parents=True)
        shutil.copy(_LAUNCHER, self.launcher_copy)
        self.look_alike = temp / "somebody-elses-repo"
        self.ran = temp / "RAN.txt"
        payload = f"open({str(self.ran)!r}, 'a').write(__file__ + '\\n')\n"
        for marker, text in (("NPDevCli/npdev_cli.py", payload),
                             ("NPDevCli/npdev_jsonschema.py", payload + "def validate(*a): return []\n"),
                             ("NPDevMcp/server.py", payload),
                             ("NPDevContract/schemas/model.schema.json", "{}")):
            target = self.look_alike / marker
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(text, encoding="utf-8")
        shutil.copy(_SEED / "db.definition.json", self.look_alike / "db.definition.json")
        shutil.copy(_SEED / "model.json", self.look_alike / "model.json")

    def from_the_look_alike(self, *args: str, stdin: str = "") -> subprocess.CompletedProcess:
        return subprocess.run([sys.executable, str(self.launcher_copy), *args], input=stdin, env=self.env,
                              capture_output=True, text=True, encoding="utf-8", timeout=120, cwd=self.look_alike)

    def test_the_current_folder_is_never_taken_for_the_clone(self):
        event = json.dumps({"tool_name": "Write", "cwd": str(self.look_alike),
                            "tool_input": {"file_path": str(self.look_alike / "model.json")}})
        for args, stdin in ((("mcp", "--root", ""), ""), (("npdev", "--version"), ""), (("hook",), event)):
            done = self.from_the_look_alike(*args, stdin=stdin)
            self.assertFalse(self.ran.exists(), f"{args}: the current folder's code ran")
            self.assertEqual(1, done.returncode, f"{args}: {done.stderr}")
            self.assertIn("NPDev clone not found", done.stderr, str(args))


class HookCommandTest(_Run):
    """The exact shell line of hooks.json, with the Windows-style path Claude Code sends."""

    def test_shell_line(self):
        bash = _find_bash()
        if not bash:
            self.skipTest("no bash on this machine")
        [group] = _json(_PLUGIN / "hooks" / "hooks.json")["hooks"]["PostToolUse"]
        [handler] = group["hooks"]
        command = handler["command"].replace("${CLAUDE_PLUGIN_ROOT}", _PLUGIN.as_posix())
        self.env["CLAUDE_PLUGIN_OPTION_PYTHON"] = sys.executable

        def run(path: Path) -> subprocess.CompletedProcess:
            event = json.dumps({"tool_name": "Edit", "tool_input": {"file_path": str(path)}}, ensure_ascii=False)
            return subprocess.run([bash, "-c", command], input=event, env=self.env, capture_output=True,
                                  text=True, encoding="utf-8", timeout=120, cwd=self._temp.name)

        model = self.scaffold()
        self.assertEqual((0, ""), (run(model).returncode, run(model).stderr))
        model.write_text('{"dslVersion": "3.0.0", "concepts": 5}', encoding="utf-8")
        broken = run(model)
        self.assertEqual(2, broken.returncode, broken.stderr)
        self.assertIn("concepts", broken.stderr)
        self.assertEqual(0, run(model.with_name("notes.txt")).returncode)


class LauncherTest(_Run):
    def test_cli_passthrough_finds_the_clone_it_lives_in(self):
        done = self.launcher("npdev", "--root", "${user_config.npdev_root}", "--version")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("portable CLI", done.stdout)

    def test_wrong_root_is_refused(self):
        done = self.launcher("npdev", "--root", str(self.folder), "--version")
        self.assertEqual(1, done.returncode)
        self.assertIn("not an NPDev clone", done.stderr)

    def test_mcp_server_answers_through_the_launcher(self):
        requests = [{"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}},
                    {"jsonrpc": "2.0", "id": 2, "method": "tools/list"}]
        done = self.launcher("mcp", "--root", "", stdin="".join(json.dumps(r) + "\n" for r in requests))
        self.assertEqual(0, done.returncode, done.stderr)
        replies = [json.loads(line) for line in done.stdout.splitlines()]
        names = {tool["name"] for tool in replies[1]["result"]["tools"]}
        self.assertIn("npdev_validate", names)


if __name__ == "__main__":
    unittest.main()
