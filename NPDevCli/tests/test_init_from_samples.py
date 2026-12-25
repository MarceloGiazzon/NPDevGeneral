"""`npdev init --from <sample>` / `--list` / the next-step lines, and the CLI's missing-input errors.

`--from` only ever accepted NPDevSamples/<s>/model.json + config.json, and exactly one sample has that
layout: the other 40 keep model.json under `Input/` (some one folder deeper, 12works/<s>/Input/), 3 have
no config.json, and 11 ship a packs/ folder the model refers to. These tests build a small fake clone
(`NPDevSamples/` with one sample per layout) and point `repo_root()` at it, so they pin the RULE, not
whatever the real corpus holds this week.

Run with:
    python -m unittest NPDevCli.tests.test_init_from_samples -v
"""

from __future__ import annotations

import argparse
import contextlib
import filecmp
import io
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402


def _write_json(path: Path, document: object) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(document, indent=2) + "\n", encoding="utf-8")


def _model(*concepts: str, **extra: object) -> dict:
    document = {"namespace": "x", "dslVersion": "3.0.0", "version": "1.0",
                "concepts": [{"name": name, "fields": []} for name in concepts]}
    document.update(extra)
    return document


# What the real default seed's config.json carries that `init` must adapt for an app outside the clone.
SEED_CONFIG = {
    "$schema": "..\\..\\NPDevContract\\schemas\\config.schema.json",
    "configVersion": "1.0",
    "scenario": {"name": "npdev-init-seed-demo"},
    "database": {"provider": "docker-postgres", "host": "localhost", "port": 5432},
    "runtime": {"serverPort": 8081},
    "trialDefaults": {"runtimeUrl": "http://localhost:8081/", "databaseMode": "step0-h2",
                      "notes": ["the dedicated port keeps this demo stable"]},
}


def _fake_clone(root: Path) -> None:
    samples = root / "NPDevSamples"
    # The default seed: the flat layout, with a db.definition.json.
    _write_json(samples / "npdev-init-seed" / "model.json", _model("Customer", "Order"))
    _write_json(samples / "npdev-init-seed" / "config.json", SEED_CONFIG)
    _write_json(samples / "npdev-init-seed" / "db.definition.json", {"database": {"engine": "H2Local"}})
    # Corpus layout: Input/, its own config, a packs/ folder + its lock, a relative $schema, a web/ folder.
    consumer = samples / "consumer" / "Input"
    _write_json(consumer / "model.json", _model(
        "Ticket", **{"$schema": "..\\..\\..\\NPDevContract\\schemas\\model.schema.json"},
        metadata={"purpose": "A consumer of the helpdesk pack. It binds roles. And more words."},
        packs=[{"$ref": "packs/helpdesk/pack.json", "as": "helpdesk"}]))
    _write_json(consumer / "config.json", {**SEED_CONFIG, "scenario": {"name": "consumer-own-config"}})
    _write_json(consumer / "packs" / "helpdesk" / "pack.json", {"pack": "helpdesk"})
    _write_json(consumer / "npdev.lock", {"schemaVersion": "npdev-lock.v1", "packs": {}})
    (consumer / "web").mkdir()
    (consumer / "web" / "index.html").write_text("<html></html>", encoding="utf-8")
    (consumer / "Requests").mkdir()
    # Corpus layout, no config.json at all, purpose only in the sample's manifest.json.
    bare = samples / "bare" / "Input"
    _write_json(bare / "model.json", _model("Contact", "Note", "Tag", "Label", "Extra"))
    _write_json(bare / "manifest.json", {"id": "bare", "purpose": "Bare sample."})
    # One folder deeper.
    _write_json(samples / "12works" / "nested" / "Input" / "model.json", _model("Idea"))
    _write_json(samples / "12works" / "nested" / "Input" / "config.json", SEED_CONFIG)
    # The legacy flat layout, with its own config.
    _write_json(samples / "flat" / "model.json", _model("Thing"))
    _write_json(samples / "flat" / "config.json", {**SEED_CONFIG, "scenario": {"name": "flat-own-config"}})
    # Test scaffolding: usable by path, never listed.
    _write_json(samples / "ai-scenarios" / "invalid-contract" / "model.json", _model("Broken"))
    _write_json(samples / "probes" / "p1" / "Input" / "model.json", _model("Probe"))
    # Same leaf name under two groups -> a bare name is ambiguous.
    _write_json(samples / "g1" / "dup" / "Input" / "model.json", _model("A"))
    _write_json(samples / "g2" / "dup" / "Input" / "model.json", _model("B"))
    # Not a sample: no model.json anywhere.
    (samples / "scripts").mkdir()
    (samples / "scripts" / "run.ps1").write_text("# not a sample\n", encoding="utf-8")


def _init_args(target: str | None, **overrides: object) -> argparse.Namespace:
    values = dict(name=target, from_sample=None, list_samples=False, json=True, engine="h2local",
                  db_host=None, db_port=None, db_user=None, db_password=None, externally_provisioned=False)
    values.update(overrides)
    return argparse.Namespace(**values)


class _FakeCloneCase(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="npdev-init-samples-")
        self.addCleanup(self._tmp.cleanup)
        base = Path(self._tmp.name).resolve()
        self.root = base / "clone"
        self.apps = base / "apps"
        self.apps.mkdir()
        _fake_clone(self.root)
        for patcher in (
            mock.patch.object(npdev_cli, "repo_root", return_value=self.root),
            # No real `git init` / commit in these tests: that is test_init_scaffold_config's business.
            mock.patch.object(npdev_cli, "_scaffold_git_history", return_value=npdev_cli.GitScaffold(True, None)),
        ):
            patcher.start()
            self.addCleanup(patcher.stop)

    def run_init(self, target: str, **overrides: object) -> dict:
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(0, npdev_cli.run_init(_init_args(str(self.apps / target), **overrides)))
        return json.loads(out.getvalue())

    def list_samples(self, as_json: bool) -> str:
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(0, npdev_cli.run_init(_init_args(None, list_samples=True, json=as_json)))
        return out.getvalue()


class InitFromBothLayoutsTest(_FakeCloneCase):
    def test_input_layout_sample_with_packs_is_scaffolded_whole(self):
        result = self.run_init("app1", from_sample="consumer")
        target = self.apps / "app1"

        self.assertEqual("consumer", result["created"]["fromSample"])
        self.assertIn("packs/", result["created"]["files"])
        self.assertIn("npdev.lock", result["created"]["files"])
        self.assertTrue((target / "packs" / "helpdesk" / "pack.json").is_file(),
                        "the pack the model $refs must travel with it")
        self.assertTrue((target / "npdev.lock").is_file())
        model = json.loads((target / "model.json").read_text(encoding="utf-8"))
        self.assertEqual("app1", model["namespace"])
        self.assertNotIn("$schema", model, "a sample's relative $schema dangles once the app is elsewhere")
        self.assertEqual([{"$ref": "packs/helpdesk/pack.json", "as": "helpdesk"}], model["packs"])
        # The sample's own config.json is used when it has one, adapted for an app outside the clone.
        config = json.loads((target / "config.json").read_text(encoding="utf-8"))
        self.assertEqual("consumer-own-config", config["scenario"]["name"])
        self.assertEqual(8080, config["runtime"]["serverPort"])
        self.assertTrue((target / "db.definition.json").is_file())
        # Folders init does not carry over are reported, not silently dropped; Requests/ is not app content.
        self.assertEqual(["web"], result["created"]["notCopied"])

    def test_a_starter_comes_first_in_the_list_and_brings_its_guide(self):
        starter = self.root / "NPDevSamples" / "starter-zoo"
        _write_json(starter / "Input" / "model.json", _model("Animal"))
        (starter / "README.md").write_text("# Zoo starter\n", encoding="utf-8")

        listed = [row["name"] for row in json.loads(self.list_samples(as_json=True))["samples"]]
        self.assertEqual("starter-zoo", listed[0], "starters come before the alphabet")

        result = self.run_init("zoo", from_sample="starter-zoo")
        self.assertTrue(filecmp.cmp(starter / "README.md", self.apps / "zoo" / "STARTER.md", shallow=False))
        self.assertIn("STARTER.md", result["created"]["files"])
        # Any other sample keeps to its model: no guide.
        self.run_init("app9", from_sample="consumer")
        self.assertFalse((self.apps / "app9" / "STARTER.md").exists())

    def test_sample_without_config_falls_back_to_the_default_seed_config_adapted(self):
        result = self.run_init("app2", from_sample="bare")
        target = self.apps / "app2"

        config = json.loads((target / "config.json").read_text(encoding="utf-8"))
        self.assertEqual("npdev-init-seed-demo", config["scenario"]["name"])
        self.assertEqual(8080, config["runtime"]["serverPort"], "the seed demo's port must not leak")
        self.assertEqual("http://localhost:8080/", config["trialDefaults"]["runtimeUrl"])
        self.assertNotIn("database", config, "h2local provisions nothing, so no database block")
        self.assertEqual([], result["created"]["notCopied"])
        self.assertNotIn("packs/", result["created"]["files"])
        self.assertTrue((target / "db.definition.json").is_file(), "same files a plain init writes")

    def test_nested_sample_resolves_by_full_name_and_by_unambiguous_short_name(self):
        for spec in ("12works/nested", "nested", "12works\\nested", "NPDevSamples/12works/nested"):
            with self.subTest(spec=spec):
                target = "nested-" + str(abs(hash(spec)))
                self.run_init(target, from_sample=spec)
                model = json.loads((self.apps / target / "model.json").read_text(encoding="utf-8"))
                self.assertEqual("Idea", model["concepts"][0]["name"])

    def test_legacy_flat_layout_still_works_and_keeps_its_own_config(self):
        self.run_init("app3", from_sample="flat")
        config = json.loads((self.apps / "app3" / "config.json").read_text(encoding="utf-8"))
        self.assertEqual("flat-own-config", config["scenario"]["name"])

    def test_the_app_maps_its_model_to_this_checkouts_schema_for_vs_code(self):
        schema = self.root / "NPDevContract" / "schemas" / "model.schema.json"
        _write_json(schema, {"type": "object"})
        result = self.run_init("app7")
        target = self.apps / "app7"

        self.assertIn(".vscode/settings.json", result["created"]["files"])
        settings = json.loads((target / ".vscode" / "settings.json").read_text(encoding="utf-8"))
        self.assertEqual([{"fileMatch": ["/model.json"], "url": schema.as_uri()}], settings["json.schemas"])
        # A machine path: not for the history.
        self.assertIn("\n.vscode/settings.json\n", (target / ".gitignore").read_text(encoding="utf-8"))

    def test_plain_init_is_unchanged(self):
        result = self.run_init("app4")
        self.assertIsNone(result["created"]["fromSample"])
        model = json.loads((self.apps / "app4" / "model.json").read_text(encoding="utf-8"))
        self.assertEqual(["Customer", "Order"], [c["name"] for c in model["concepts"]])
        config = json.loads((self.apps / "app4" / "config.json").read_text(encoding="utf-8"))
        self.assertEqual("npdev-init-seed-demo", config["scenario"]["name"])

    def test_scaffolding_fixture_samples_work_by_path(self):
        self.run_init("app5", from_sample="probes/p1")
        self.run_init("app6", from_sample="ai-scenarios/invalid-contract")


class InitFromErrorsTest(_FakeCloneCase):
    def error_of(self, spec: str) -> str:
        with self.assertRaises(npdev_cli.CliError) as ctx:
            npdev_cli.run_init(_init_args(str(self.apps / "never"), from_sample=spec))
        self.assertFalse((self.apps / "never").exists(), "a refused --from must create nothing")
        return str(ctx.exception)

    def test_unknown_sample_names_the_list_command(self):
        message = self.error_of("no-such-sample")
        self.assertIn("unknown sample 'no-such-sample'", message)
        self.assertIn("npdev init --list", message)

    def test_a_folder_of_samples_lists_what_is_inside(self):
        message = self.error_of("12works")
        self.assertIn("12works/nested", message)
        self.assertIn("npdev init --list", message)

    def test_an_ambiguous_short_name_lists_the_candidates(self):
        message = self.error_of("dup")
        self.assertIn("g1/dup", message)
        self.assertIn("g2/dup", message)

    def test_a_path_out_of_the_samples_folder_is_just_unknown(self):
        self.assertIn("unknown sample", self.error_of("../clone"))
        self.assertIn("unknown sample", self.error_of(str(self.root)))

    def test_missing_name_without_list_is_a_usage_error(self):
        calls = []
        args = _init_args(None, init_usage_error=lambda message: calls.append(message) or (_ for _ in ()).throw(SystemExit(2)))
        with self.assertRaises(SystemExit) as ctx:
            npdev_cli.run_init(args)
        self.assertEqual(2, ctx.exception.code)
        self.assertIn("--list", calls[0])


class InitListTest(_FakeCloneCase):
    def test_lists_usable_samples_with_one_line_descriptions(self):
        text = self.list_samples(as_json=False)

        for name in ("consumer", "bare", "12works/nested", "flat", "npdev-init-seed"):
            self.assertIn(name, text)
        # Test scaffolding, duplicates-by-design and non-samples stay out of the list.
        listed = [line.split()[0] for line in text.splitlines() if line.startswith("  ")]
        self.assertNotIn("ai-scenarios/invalid-contract", listed)
        self.assertNotIn("probes/p1", listed)
        self.assertNotIn("scripts", listed)
        self.assertIn("g1/dup", listed)
        # metadata.purpose -> first sentence only; manifest.json purpose; concepts as the last resort.
        self.assertIn("A consumer of the helpdesk pack.", text)
        self.assertNotIn("It binds roles", text)
        self.assertIn("Bare sample.", text)
        self.assertIn("(the default) concepts: Customer, Order", text)
        self.assertIn("concepts: Idea", text)
        self.assertIn("npdev init <directory> --from <sample>", text)

    def test_json_form_carries_name_description_and_flags(self):
        rows = {row["name"]: row for row in json.loads(self.list_samples(as_json=True))["samples"]}

        self.assertEqual("A consumer of the helpdesk pack.", rows["consumer"]["description"])
        self.assertTrue(rows["consumer"]["hasConfig"])
        self.assertTrue(rows["consumer"]["hasPacks"])
        self.assertFalse(rows["bare"]["hasConfig"])
        self.assertTrue(rows["npdev-init-seed"]["default"])
        self.assertNotIn("ai-scenarios/invalid-contract", rows)

    def test_listing_creates_nothing(self):
        before = sorted(p.name for p in self.apps.iterdir())
        self.list_samples(as_json=False)
        self.assertEqual(before, sorted(p.name for p in self.apps.iterdir()))


class InitNextStepsTest(_FakeCloneCase):
    """The lines under "Next:" must work as typed from where the person stands."""

    def setUp(self):
        super().setUp()
        (self.root / "npdev").write_text("#!/bin/sh\n", encoding="utf-8")
        (self.root / "npdev.bat").write_text("@echo off\n", encoding="utf-8")
        self._cwd = Path.cwd()
        self.addCleanup(os.chdir, self._cwd)

    def steps(self, target: Path, *, cwd: Path, on_path: str | None, posix: bool = True) -> list[str]:
        os.chdir(cwd)
        with mock.patch.object(npdev_cli.shutil, "which", return_value=on_path), \
                mock.patch.object(npdev_cli, "_next_steps_use_posix_shell", return_value=posix):
            return npdev_cli._init_next_steps(target)

    def test_not_on_path_prints_the_launcher_by_absolute_path_so_it_works_from_anywhere(self):
        steps = self.steps(self.apps / "my-app", cwd=self.apps, on_path=None)
        launcher = (self.root / "npdev").as_posix()
        self.assertEqual(["cd my-app", f"{launcher} validate model.json", f"{launcher} dev --model model.json"], steps)

    def test_on_path_as_this_clones_launcher_prints_bare_npdev(self):
        steps = self.steps(self.apps / "my-app", cwd=self.apps, on_path=str(self.root / "npdev"))
        self.assertEqual(["cd my-app", "npdev validate model.json", "npdev dev --model model.json"], steps)

    def test_an_npdev_on_path_that_is_not_this_clone_is_not_assumed(self):
        other = self.apps / "npdev"
        other.write_text("#!/bin/sh\n", encoding="utf-8")
        steps = self.steps(self.apps / "my-app", cwd=self.apps, on_path=str(other))
        self.assertTrue(steps[1].startswith((self.root / "npdev").as_posix()), steps)

    def test_the_cd_is_relative_below_the_current_directory_and_absolute_elsewhere(self):
        nested = self.steps(self.apps / "a" / "my-app", cwd=self.apps, on_path="x")
        self.assertEqual("cd a/my-app", nested[0])
        elsewhere = self.steps(self.apps / "my-app", cwd=self.root, on_path="x")
        self.assertEqual(f"cd {(self.apps / 'my-app').as_posix()}", elsewhere[0])

    def test_no_cd_when_already_inside_the_new_directory(self):
        (self.apps / "here").mkdir()
        steps = self.steps(self.apps / "here", cwd=self.apps / "here", on_path="x")
        self.assertFalse(any(step.startswith("cd ") for step in steps), steps)

    def test_a_path_with_spaces_is_quoted(self):
        steps = self.steps(self.apps / "my app", cwd=self.apps, on_path=None)
        self.assertEqual("cd 'my app'", steps[0])

    def test_windows_shell_quotes_with_double_quotes_and_keeps_backslashes(self):
        with mock.patch.object(npdev_cli, "repo_root", return_value=self.root):
            steps = self.steps(self.apps / "my app", cwd=self.apps, on_path=None, posix=False)
        self.assertEqual('cd "my app"', steps[0])
        self.assertTrue(steps[1].startswith(str(self.root / "npdev.bat")), steps)

    def spaced_clone(self, *parts: str) -> Path:
        """A clone (its launchers only) under a folder with a space in its name."""
        root = self.apps.parent.joinpath(*parts)
        _fake_clone(root)
        (root / "npdev").write_text("#!/bin/sh\n", encoding="utf-8")
        (root / "npdev.bat").write_text("@echo off\n", encoding="utf-8")
        return root

    def test_a_launcher_path_with_a_space_still_runs_in_powershell(self):
        """PowerShell reads a line that starts with a quoted path as a string, then fails on the next word."""
        home = self.apps.parent / "John Smith"
        root = self.spaced_clone("John Smith", "NPDevGeneral")
        with mock.patch.object(npdev_cli, "repo_root", return_value=root):
            steps = self.steps(home / "my-app", cwd=home, on_path=None, posix=False)
        # beside each other: the relative spelling from the new app's folder has no space, so no quoting at all
        relative = os.path.join("..", "NPDevGeneral", "npdev.bat")
        self.assertEqual(["cd my-app", f"{relative} validate model.json", f"{relative} dev --model model.json"], steps)

    def test_when_no_spaceless_spelling_exists_powershells_call_operator_is_used(self):
        root = self.spaced_clone("NPDev General")
        with mock.patch.object(npdev_cli, "repo_root", return_value=root):
            steps = self.steps(self.apps / "my-app", cwd=self.apps, on_path=None, posix=False)
            os.chdir(self.apps)
            out = io.StringIO()
            with contextlib.redirect_stdout(out), \
                    mock.patch.object(npdev_cli.shutil, "which", return_value=None), \
                    mock.patch.object(npdev_cli, "_next_steps_use_posix_shell", return_value=False):
                npdev_cli.run_init(_init_args(str(self.apps / "printed"), json=False))
        self.assertEqual(f'& "{root / "npdev.bat"}" validate model.json', steps[1])
        self.assertIn("leave out the leading &", out.getvalue())

    def readme_commands(self, app: str, *, on_path: str | None, posix: bool) -> tuple[str, list[str]]:
        os.chdir(self.apps)
        written: dict[str, str] = {}
        write_text = Path.write_text

        def spy(path, data, *args, **kwargs):   # what init wrote: no script reads a markdown file back
            written[path.name] = data
            return write_text(path, data, *args, **kwargs)

        with mock.patch.object(npdev_cli.shutil, "which", return_value=on_path), \
                mock.patch.object(npdev_cli, "_next_steps_use_posix_shell", return_value=posix), \
                mock.patch.object(Path, "write_text", spy):
            self.run_init(app)
        readme = written["README.md"]
        return readme, readme.split("```sh\n", 1)[1].split("\n```", 1)[0].splitlines()

    def test_the_new_apps_readme_names_a_launcher_that_exists_from_its_folder(self):
        for app, posix, name in (("readme-posix", True, "npdev"), ("readme-win", False, "npdev.bat")):
            with self.subTest(posix=posix):
                readme, commands = self.readme_commands(app, on_path=None, posix=posix)
                self.assertEqual(3, len(commands), commands)
                for command in commands:
                    launcher = command.split(" ")[0].replace("\\", os.sep)
                    self.assertNotEqual("npdev", launcher, "not on PATH: a bare `npdev` does not run")
                    self.assertTrue(os.path.samefile(self.apps / app / launcher, self.root / name), command)
                # the README is committed to the app's own history: no home folder in it
                self.assertNotIn(str(self.apps.parent), readme)
                self.assertNotIn(self.apps.parent.as_posix(), readme)

    def test_the_readme_keeps_bare_npdev_when_that_is_this_clone(self):
        readme, commands = self.readme_commands("on-path", on_path=str(self.root / "npdev"), posix=True)
        self.assertIn("\n\n```sh\n", readme, "the fence starts its own line or the block does not render")
        self.assertEqual(["npdev validate model.json", "npdev dev --model model.json", "npdev add concept <Name>"],
                         commands)

    def test_init_prints_and_reports_the_same_steps(self):
        os.chdir(self.apps)
        with mock.patch.object(npdev_cli.shutil, "which", return_value="x"), \
                mock.patch.object(npdev_cli, "_next_steps_use_posix_shell", return_value=True):
            result = self.run_init("printed", json=True)
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                npdev_cli.run_init(_init_args(str(self.apps / "printed2"), json=False))
        steps = result["created"]["nextSteps"]
        self.assertEqual("cd printed", steps[0])
        self.assertEqual("npdev dev", result["created"]["nextCommand"], "the key the Manager reads is unchanged")
        for step in ("cd printed2", *steps[1:]):
            self.assertIn(f"  {step}\n", out.getvalue())
        self.assertNotIn("<Name>", out.getvalue(), "a placeholder cannot work as typed")


class BuildJarHintTest(unittest.TestCase):
    def test_names_the_script_of_the_running_os(self):
        self.assertEqual("_ops/Build-FinalApp.ps1", npdev_cli._build_jar_hint(windows=True))
        self.assertEqual("_ops/build-final-app.sh", npdev_cli._build_jar_hint(windows=False))
        self.assertEqual(npdev_cli._build_jar_hint(windows=(os.name == "nt")), npdev_cli._build_jar_hint())

    def test_a_db_tool_without_a_built_jar_prints_that_hint(self):
        messages = []
        with tempfile.TemporaryDirectory() as tmp, \
                mock.patch.object(npdev_cli, "_resolve_db_connection_for_data_transfer",
                                  return_value=("jdbc:h2:mem:x", None, None)), \
                mock.patch.object(npdev_cli, "_data_transfer_classpath_and_java", return_value=("java", tmp)), \
                mock.patch.object(npdev_cli, "_print_data_transfer_message",
                                  side_effect=lambda args, label, message, ok: messages.append(message)):
            code = npdev_cli.run_db_export(argparse.Namespace(app=tmp, json=True))

        self.assertEqual(2, code)
        self.assertEqual(1, len(messages))
        self.assertIn(f"`{npdev_cli._build_jar_hint()}`", messages[0])
        if os.name != "nt":
            self.assertNotIn(".ps1", messages[0], "a Linux/macOS user must not be told to run a PowerShell script")


if __name__ == "__main__":
    unittest.main()
