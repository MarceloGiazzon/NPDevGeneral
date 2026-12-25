"""The screenshot rung photographs the pack's OWN screens first (a pack that builds on others used to show only theirs).

The real pack_screens_shoot.cjs runs under node against a stand-in for Playwright: no browser, no app.

Run with: python -m unittest NPDevCli.tests.test_pack_screens -v
"""
from __future__ import annotations

import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import npdev_pack_screens as screens  # noqa: E402

# A menu longer than the 12-screen limit, dependencies first, like the one a composed app really shows.
HOME = "__home__"   # the menu's own link to the page that is photographed first anyway
MENU = [f"contacts--Thing{i:02d}" for i in range(14)] + ["rentals--Lease", "rentals--RentInvoice", "rentals-extra--Other"]
FAKE_PLAYWRIGHT = """
const fs = require("fs");
const links = %s.map((id) => ({ href: "/npdev-business-ui/#concept-" + id, label: id }));
let height = 900;   // of the window; the page itself is 1500 high
const page = {
  on() {}, goto: async () => {}, waitForSelector: async () => {}, waitForTimeout: async () => {}, reload: async () => {},
  setViewportSize: async (size) => { height = size.height; },
  evaluate: async (fn) => (String(fn).includes("scrollHeight") ? 1500 : false),
  screenshot: async ({ path }) => fs.writeFileSync(path, "window " + height),
  $$eval: async (selector) => (selector.startsWith("#sideNav") ? links : 1),
};
const context = { addInitScript: async () => {}, newPage: async () => page, close: async () => {} };
module.exports = { chromium: { launch: async () => ({ newContext: async () => context, close: async () => {} }) } };
"""


@unittest.skipUnless(shutil.which("node"), "node is not on PATH")
class OwnScreensFirstTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        module = self.root / "engine" / "node_modules" / "playwright"
        module.mkdir(parents=True)
        (module / "index.js").write_text(FAKE_PLAYWRIGHT % json.dumps([HOME, *MENU]), encoding="utf-8")

    def sections(self, **kwargs):
        out = self.root / "screens"
        screens.capture("http://localhost:1", [{"name": "admin", "role": "ADMIN"}], {"admin": "k"}, out, "rentals@1.2.0",
                        engine_root=self.root / "engine", **kwargs)
        rows = json.loads((out / "manifest.json").read_text(encoding="utf-8"))
        return [row["section"].removeprefix("concept-") for row in rows if "section" in row]

    def test_the_packs_own_screens_come_first_and_the_limit_still_holds(self):
        taken = self.sections(own_pack="rentals")
        self.assertEqual(taken[:2], ["rentals--Lease", "rentals--RentInvoice"])
        self.assertEqual(taken[2:], MENU[:10])   # then the menu's own order; a pack whose name only starts the same is not "own"

    def test_without_an_own_pack_the_menu_order_is_kept(self):
        self.assertEqual(self.sections(), MENU[:12])

    def test_a_long_list_is_photographed_whole(self):
        # The app is as high as the window: a full-page picture of a longer list was the first 900 pixels over an empty area.
        self.sections()
        taken = {f.read_text(encoding="utf-8") for f in (self.root / "screens").glob("*.png")}
        self.assertEqual(taken, {"window 1500"})


if __name__ == "__main__":
    unittest.main()
