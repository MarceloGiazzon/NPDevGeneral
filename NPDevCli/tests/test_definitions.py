"""Where the definitions are looked for (npdev_definitions): the Definitions folder first, the old flat layout second."""
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import npdev_definitions as d  # noqa: E402


class DefinitionsLayoutTest(unittest.TestCase):

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.workspace = Path(self._tmp.name)

    def test_the_definitions_folder_wins(self):
        (self.workspace / "Definitions" / "PackWorkshop").mkdir(parents=True)
        (self.workspace / "PackWorkshop").mkdir()
        self.assertEqual(self.workspace / "Definitions" / "PackWorkshop", d.definition_dir(self.workspace, "PackWorkshop"))

    def test_a_workspace_that_was_not_moved_still_resolves(self):
        (self.workspace / "PackWorkshop").mkdir()
        self.assertEqual(self.workspace / "PackWorkshop", d.definition_dir(self.workspace, "PackWorkshop"))

    def test_with_neither_the_answer_is_the_new_place(self):
        self.assertEqual(self.workspace / "Definitions" / "AppGen", d.definition_dir(self.workspace, "AppGen"))

    def test_the_apps_folder_follows_the_workspace_and_the_variable_overrides_it(self):
        with mock.patch.dict("os.environ", {d.ENV_APPGEN_APPS: ""}):
            self.assertEqual(self.workspace / "Definitions" / "AppGen" / "apps", d.appgen_apps(self.workspace / "repo"))
        with mock.patch.dict("os.environ", {d.ENV_APPGEN_APPS: str(self.workspace / "elsewhere")}):
            self.assertEqual((self.workspace / "elsewhere").resolve(), d.appgen_apps(self.workspace / "repo"))

    def test_sample_apps_are_found_under_definitions_and_the_old_place_still_resolves(self):
        workshops = (self.workspace / "Definitions" / "PackWorkshop", self.workspace / "PackWorkshop")
        for workshop in workshops:  # not moved
            self.assertEqual(self.workspace / "SampleApps", d.workspace_sibling(workshop, "SampleApps"))
        (self.workspace / "Definitions" / "SampleApps").mkdir(parents=True)
        for workshop in workshops:
            self.assertEqual(self.workspace / "Definitions" / "SampleApps", d.workspace_sibling(workshop, "SampleApps"))
            self.assertEqual(self.workspace / "NPR", d.workspace_sibling(workshop, "NPR"))


if __name__ == "__main__":
    unittest.main()
