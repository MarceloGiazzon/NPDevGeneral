"""The staged NPDev jars are told apart from the sources they were built from.

THE DEFECT THIS PINS. `git pull` changes the sources and leaves the jars `npdev setup` staged. Nothing said so: apps
were generated and built with the old jars, and `npdev upgrade` rolled back with "cannot find symbol".

Run with:
    python -m unittest discover -s NPDevCli/tests -p "test_runtime_jars.py" -v
"""

from __future__ import annotations

import io
import json
import os
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402

SOURCE = "NPDevKernel/kernel/src/main/java/Runner.java"


def _write(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def _git(repo: Path, *args: str) -> None:
    subprocess.run(["git", "-c", "user.name=test", "-c", "user.email=test@example.invalid", *args],
                   cwd=repo, check=True, capture_output=True)


class _Checkout(unittest.TestCase):
    """A small git checkout with the folders the jars are built from, and an empty build root."""

    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix="npdev-jars-", ignore_cleanup_errors=True)
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.repo = self.root / "repo"
        self.build = self.root / "build"
        self.libs = self.build / "runtimehost-libs"
        self.libs.mkdir(parents=True)
        for path in ("NPDevContract/dsl/src/main/java/Model.java", "NPDevGenerator/generator/src/main/java/Gen.java",
                     SOURCE, "NPDevRuntimeHost/runtimehost-core/src/main/java/Core.java", "NPDevCli/ai-providers.json"):
            _write(self.repo / path, "one\n")
        _git(self.repo, "init", "-q")
        self.commit("one")
        env = {k: v for k, v in os.environ.items() if k not in ("NPDEV_RUNTIMEHOST_LIBS_DIR", "NPDEV_AI_TOOLS_JAR")}
        env["NPDEV_BUILD_ROOT"] = str(self.build)
        for patch in (mock.patch.dict(os.environ, env, clear=True),
                      mock.patch.object(npdev_cli, "repo_root", return_value=self.repo)):
            patch.start()
            self.addCleanup(patch.stop)
        told = getattr(npdev_cli, "_STALE_JARS_TOLD", None)
        if told is not None:
            told.clear()

    def commit(self, message: str) -> None:
        _git(self.repo, "add", "-A")
        _git(self.repo, "commit", "-q", "-m", message)

    def said(self) -> str:
        """What a command about to use the jars tells the person."""
        told = getattr(npdev_cli, "_STALE_JARS_TOLD", None)
        if told is not None:
            told.clear()
        with mock.patch("sys.stderr", new_callable=io.StringIO) as err:
            npdev_cli._default_runtimehost_libs_dir()
        return err.getvalue()

    def run_setup(self) -> None:
        """The real `npdev setup`, with Gradle, the download and the JDBC drivers faked."""
        jar = self.root / "kernel.jar"
        jar.write_bytes(b"jar")
        wrapper = self.root / "gradlew"
        wrapper.write_text("", encoding="utf-8")
        with mock.patch.object(npdev_cli, "gradle_wrapper", return_value=wrapper), \
                mock.patch.object(npdev_cli, "_current_git_tag", return_value=None), \
                mock.patch.object(npdev_cli, "_discover_runtimehost_source_jars", return_value={"kernel.jar": jar}), \
                mock.patch.object(npdev_cli, "_ensure_jdbc_driver", return_value=(None, "skipped")), \
                mock.patch.object(npdev_cli._SetupOutput, "run", lambda *a: None), \
                mock.patch("sys.stdout", new_callable=io.StringIO):
            self.assertEqual(0, npdev_cli.run_setup(npdev_cli.argparse.Namespace(json=False, build_local=True)))

    def manifest(self) -> dict:
        return json.loads((self.libs / "runtimehost-libs-manifest.json").read_text(encoding="utf-8"))


class SetupRecordsItsSourcesTest(_Checkout):
    def test_nothing_is_said_right_after_setup(self):
        self.run_setup()
        self.assertTrue(self.manifest().get("sourceFingerprint"), "setup records what the jars were built from")
        self.assertEqual("", self.said())

    def test_a_pulled_change_is_said_with_the_exact_command(self):
        self.run_setup()
        _write(self.repo / SOURCE, "two\n")
        self.commit("two")
        said = self.said()
        self.assertIn("npdev.bat setup" if os.name == "nt" and not os.environ.get("MSYSTEM") else "./npdev setup", said)
        self.assertIn(str(self.libs), said)

    def test_a_new_or_deleted_source_file_is_said(self):
        self.run_setup()
        _write(self.repo / "NPDevGenerator/generator/src/main/java/New.java", "new\n")
        self.assertIn("setup", self.said())
        (self.repo / "NPDevGenerator/generator/src/main/java/New.java").unlink()
        (self.repo / SOURCE).unlink()
        self.assertIn("setup", self.said())

    def test_jars_built_from_an_edit_stay_current_when_it_is_committed(self):
        _write(self.repo / SOURCE, "edited, not committed\n")
        self.run_setup()
        self.assertEqual("", self.said())
        self.commit("the edit")
        self.assertEqual("", self.said())

    def test_changes_that_are_in_no_jar_say_nothing(self):
        self.run_setup()
        _write(self.repo / "NPDevKernel/kernel/src/test/java/RunnerTest.java", "test\n")
        _write(self.repo / "NPDevKernel/README.md", "words\n")
        _write(self.repo / "NPDevCli/npdev_cli.py", "cli\n")
        self.commit("tests and words")
        self.assertEqual("", self.said())

    def test_a_command_says_it_once(self):
        self.run_setup()
        _write(self.repo / SOURCE, "two\n")
        with mock.patch("sys.stderr", new_callable=io.StringIO) as err:
            npdev_cli._default_runtimehost_libs_dir()
            npdev_cli._default_runtimehost_libs_dir()
        self.assertEqual(1, err.getvalue().count("setup"))

    def test_the_validator_jar_asks_too(self):
        self.run_setup()
        _write(self.repo / SOURCE, "two\n")
        _write(self.build / "ai-tools" / "npdev-ai-tools.jar", "jar")
        with mock.patch("sys.stderr", new_callable=io.StringIO) as err:
            npdev_cli._default_ai_tools_jar()
        self.assertIn("setup", err.getvalue())


class OlderManifestTest(_Checkout):
    """Jars staged before `sourceFingerprint` existed: beta1.21's setup (no record at all) and the sync script
    (`sourceTrees`)."""

    def write_manifest(self, **extra) -> None:
        stamp = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        _write(self.libs / "runtimehost-libs-manifest.json", json.dumps({"generatedAt": stamp, **extra}))

    def age_sources(self) -> None:
        past = time.time() - 3600
        for path in self.repo.rglob("*"):
            if path.is_file() and ".git" not in path.parts:
                os.utime(path, (past, past))

    def test_beta121_jars_say_nothing_until_the_sources_move(self):
        self.age_sources()
        self.write_manifest()
        self.assertEqual("", self.said())
        _write(self.repo / SOURCE, "pulled\n")
        future = time.time() + 60
        os.utime(self.repo / SOURCE, (future, future))
        self.assertIn("setup", self.said())

    def test_recorded_trees_that_match_say_nothing_even_for_newer_files(self):
        trees = {}
        for folder in ("NPDevContract", "NPDevGenerator", "NPDevKernel", "NPDevRuntimeHost/runtimehost-core",
                       "NPDevCli/ai-providers.json"):
            done = subprocess.run(["git", "rev-parse", f"HEAD:{folder}"], cwd=self.repo, capture_output=True,
                                  text=True, check=True)
            trees[folder] = done.stdout.strip()
        self.write_manifest(sourceTrees=trees)
        future = time.time() + 60
        os.utime(self.repo / SOURCE, (future, future))  # a fresh clone: newer files, same content
        self.assertEqual("", self.said())

    def test_a_manifest_without_a_date_says_nothing(self):
        _write(self.libs / "runtimehost-libs-manifest.json", "{}")
        self.assertEqual("", self.said())


class FailedBuildNamesStaleJarsTest(_Checkout):
    def test_the_build_failure_names_setup_instead_of_a_compiler_line(self):
        self.run_setup()
        self.assertIsNone(npdev_cli._classify_build_failure("error: cannot find symbol"))
        _write(self.repo / SOURCE, "two\n")
        diagnostic = npdev_cli._classify_build_failure("error: cannot find symbol")
        self.assertIsNotNone(diagnostic)
        self.assertEqual("STALE_JARS", diagnostic["code"])
        self.assertIn("setup", diagnostic["suggestedFix"])


if __name__ == "__main__":
    unittest.main()
