"""Tests for `npdev model-map bake` (npdev_model_map.py).

A throwaway "generated app" is built in a temp dir with the same layout ModelMapEmitter writes (a tiny page with the three
marker lines and two /npdev-model-map/ script tags), then baked. Covers: markers filled with one-line JSON, scripts inlined
with "</script" neutralised, "<" escaped inside the embedded JSON, --pack validated against the graph, --view validated,
the app root OR its parent accepted, and a clear error for a folder that is not a generated app.

Stdlib-only (unittest), matching this repo's convention for CLI-adjacent tests. Run with:
    python -m unittest NPDevCli.tests.test_model_map -v
"""

from __future__ import annotations

import io
import json
import sys
import tempfile
import unittest
from contextlib import redirect_stderr
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))  # NPDevCli/ (in the repo: tests/ is one level down)
sys.path.insert(0, str(Path(__file__).resolve().parent))         # the plan folder keeps the module next to this test

import npdev_model_map  # noqa: E402

PAGE = """<!doctype html>
<html><body>
<script src="/npdev-model-map/a.js"></script>
<script>
const EMBEDDED_GRAPH = null; //GRAPH_END
const BAKED = null; //BAKED_END
const FOCUS_PACK = null; //FOCUS_END
</script>
<script src="/npdev-model-map/b.js"></script>
</body></html>
"""
GRAPH = {"schema": "npdev-model-graph.v1", "namespace": "t", "version": "1", "digest": "0123456789abcdef",
         "packs": [{"id": "", "version": None, "concepts": 1}, {"id": "shop", "version": "1.0.0", "concepts": 1}],
         "concepts": [{"name": "Note", "label": "</script><b>x</b>"}], "flows": [], "events": [], "roles": []}
VIEW = {"schema": "npdev-diagram-view.v1", "modelDigest": "0123456789abcdef", "concepts": [], "positions": {}, "hidden": [],
        "filter": {"q": "", "mode": "dim", "neighbours": False}, "viewport": {"s": 1, "tx": 0, "ty": 0}}


class BakeTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.app = self.root / "my-app" / "App"
        res = self.app / "npdev-generated" / "src" / "main" / "resources"
        (res / "static" / "npdev-model-map").mkdir(parents=True)
        (res / "npdev").mkdir(parents=True)
        (res / "static" / "model-map.html").write_text(PAGE, encoding="utf-8")
        (res / "static" / "npdev-model-map" / "a.js").write_text("var a = '</script>';", encoding="utf-8")
        (res / "static" / "npdev-model-map" / "b.js").write_text("var b = 2;", encoding="utf-8")
        (res / "npdev" / "model-graph.json").write_text(json.dumps(GRAPH), encoding="utf-8")
        self.out = self.root / "out" / "page.html"

    def tearDown(self):
        self.tmp.cleanup()

    def line(self, html: str, name: str) -> str:
        return next(l for l in html.splitlines() if l.startswith(f"const {name} = "))

    def test_bake_fills_markers_and_inlines_scripts(self):
        result = npdev_model_map.bake(self.app, self.out)
        html = self.out.read_text(encoding="utf-8")
        self.assertNotIn('src="/npdev-model-map/', html)
        self.assertIn("var b = 2;", html)
        self.assertIn("var a = '<\\/script>';", html, "a closing script tag inside a script must be neutralised")
        graph_line = self.line(html, "EMBEDDED_GRAPH")
        self.assertTrue(graph_line.endswith("; //GRAPH_END"))
        self.assertNotIn("<", graph_line, "'<' inside the embedded JSON is written as \\u003c")
        embedded = json.loads(graph_line[len("const EMBEDDED_GRAPH = "):-len("; //GRAPH_END")])
        self.assertEqual(GRAPH, embedded)
        self.assertEqual("const BAKED = null; //BAKED_END", self.line(html, "BAKED"))
        self.assertEqual("const FOCUS_PACK = null; //FOCUS_END", self.line(html, "FOCUS_PACK"))
        self.assertEqual(1, result["concepts"])

    def test_pack_and_view(self):
        view = self.root / "v.view.json"
        view.write_text(json.dumps(VIEW), encoding="utf-8")
        npdev_model_map.bake(self.app.parent, self.out, pack="shop", view_path=view)   # the parent folder is accepted too
        html = self.out.read_text(encoding="utf-8")
        self.assertEqual('const FOCUS_PACK = "shop"; //FOCUS_END', self.line(html, "FOCUS_PACK"))
        self.assertIn('"schema":"npdev-diagram-view.v1"', self.line(html, "BAKED"))
        npdev_model_map.bake(self.app, self.out, pack="")   # "" = the app's own concepts, a valid pack id
        self.assertEqual('const FOCUS_PACK = ""; //FOCUS_END', self.line(self.out.read_text(encoding="utf-8"), "FOCUS_PACK"))

    def test_refusals(self):
        with self.assertRaisesRegex(npdev_model_map.BakeError, "pack 'nope' is not in this model"):
            npdev_model_map.bake(self.app, self.out, pack="nope")
        bad_view = self.root / "bad.json"
        bad_view.write_text('{"hello": 1}', encoding="utf-8")
        with self.assertRaisesRegex(npdev_model_map.BakeError, "not a npdev-diagram-view.v1 file"):
            npdev_model_map.bake(self.app, self.out, view_path=bad_view)
        with self.assertRaisesRegex(npdev_model_map.BakeError, "is not a generated app with a model map"):
            npdev_model_map.bake(self.root, self.out)
        self.assertFalse(self.out.exists(), "nothing is written when the bake is refused")

    def test_cli_exit_codes(self):
        self.assertEqual(0, npdev_model_map.main(["model-map", "bake", "--app", str(self.app), "--out", str(self.out)]))
        with redirect_stderr(io.StringIO()) as err:
            self.assertEqual(2, npdev_model_map.main(["model-map", "bake", "--app", str(self.root), "--out", str(self.out)]))
        self.assertIn("model-map bake:", err.getvalue())


if __name__ == "__main__":
    unittest.main()
