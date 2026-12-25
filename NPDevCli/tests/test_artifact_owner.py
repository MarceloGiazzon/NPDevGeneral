"""BUILD-5: generate writes an app's intermediate artifacts to `<output>/../ArtifactNP`. Sibling apps -- the
layout the README itself teaches -- shared that folder, so the second app replaced the first app's artifacts
(and said so, on a newcomer's second app). Each app now gets a folder of its own."""
from __future__ import annotations

import argparse
import re
import shutil
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import npdev_cli


class SiblingAppsDoNotShareArtifacts(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.parent = Path(tmp.name).resolve()

    def generate(self, app: str) -> Path:
        """One captured generate (what `npdev dev` and `run` call) with the Java generator faked: it only
        creates the `--out` folder. Returns that folder."""
        model = self.parent / f"{app}.model.json"
        model.write_text("{}", encoding="utf-8")
        config = self.parent / f"{app}.config.json"
        config.write_text("{}", encoding="utf-8")
        output = self.parent / app
        output.mkdir(exist_ok=True)
        written: list[Path] = []

        def fake_generator(command, cwd, deadline):  # noqa: ARG001
            args = next(part for part in command if part.startswith("--args="))
            found = re.search(r'--out (?:"([^"]+)"|(\S+))', args)
            written.append(Path(found.group(1) or found.group(2)))
            written[0].mkdir(exist_ok=True)
            return mock.MagicMock(returncode=0, stdout="", stderr="")

        with mock.patch.object(npdev_cli, "_run_bounded", side_effect=fake_generator), \
                mock.patch.object(npdev_cli, "stage_seeds_into_final_app"), \
                mock.patch.object(npdev_cli, "_emit_static_pages"):
            ok, detail = npdev_cli._generate_phase_captured(
                npdev_cli.repo_root(), argparse.Namespace(model=str(model), config=str(config)), output, 0.0)
        self.assertTrue(ok, detail)
        return written[0]

    def test_the_first_app_keeps_the_usual_folder_and_the_second_gets_its_own(self):
        self.assertEqual(self.parent / "ArtifactNP", self.generate("alpha-app"))
        self.assertEqual(self.parent / "ArtifactNP-beta-app", self.generate("beta-app"))
        # and each keeps its folder on every later save
        self.assertEqual(self.parent / "ArtifactNP", self.generate("alpha-app"))
        self.assertEqual(self.parent / "ArtifactNP-beta-app", self.generate("beta-app"))

    def test_the_shared_folder_of_a_deleted_app_is_taken_over(self):
        self.generate("alpha-app")
        shutil.rmtree(self.parent / "alpha-app")  # a generated app holds files (data/npdev-source.json)
        self.assertEqual(self.parent / "ArtifactNP", self.generate("gamma-app"))

    def test_the_provenance_index_is_read_from_the_apps_own_folder(self):
        for app, folder in (("alpha-app", "ArtifactNP"), ("beta-app", "ArtifactNP-beta-app")):
            self.generate(app)
            index = self.parent / folder / "src" / "main" / "resources" / "npdev" / "provenance-index.json"
            index.parent.mkdir(parents=True)
            index.write_text('{"specNodes": [], "app": "%s"}' % app, encoding="utf-8")
        # asked by the app folder, and by the model folder `npdev init` made it from (`<d>` -> `<d>-app`)
        self.assertEqual("beta-app", npdev_cli._load_app_provenance_index(self.parent / "beta-app")["app"])
        self.assertEqual("beta-app", npdev_cli._load_app_provenance_index(self.parent / "beta")["app"])
        self.assertEqual("alpha-app", npdev_cli._load_app_provenance_index(self.parent / "alpha")["app"])

    def test_claim_skips_a_missing_artifact_dir(self):
        artifact = self.parent / "ArtifactNP"
        npdev_cli.claim_artifact_dir(artifact, self.parent / "alpha-app")
        self.assertFalse(artifact.exists())


if __name__ == "__main__":
    unittest.main()
