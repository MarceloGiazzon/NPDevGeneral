"""Tests for `npdev model-map bake` (npdev_model_map.py).

A throwaway "generated app" is built in a temp dir with the same layout ModelMapEmitter writes (a tiny page with the three
marker lines and two /npdev-model-map/ script tags), then baked. Covers: markers filled with one-line JSON, scripts inlined
with "</script" neutralised, "<" escaped inside the embedded JSON, --pack validated against the graph, --view validated,
the app root OR its parent accepted, and a clear error for a folder that is not a generated app.
--compare: a model-graph.json or a baked page (its EMBEDDED_GRAPH line) lands in COMPARE_GRAPH; a bad file is refused with
nothing written; a page generated before the COMPARE marker existed is refused only when --compare is given.

Stdlib-only (unittest), matching this repo's convention for CLI-adjacent tests. Run with:
    python -m unittest NPDevCli.tests.test_model_map -v
"""

from __future__ import annotations

import base64
import io
import json
import shutil
import subprocess
import sys
import tempfile
import unittest
import zlib
from contextlib import redirect_stderr, redirect_stdout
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
# the same page as a current app has it: with the optional fourth marker line
PAGE_WITH_COMPARE = PAGE.replace("//FOCUS_END\n", "//FOCUS_END\nconst COMPARE_GRAPH = null; //COMPARE_END\n")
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


OTHER = {"schema": "npdev-model-graph.v1", "namespace": "t", "version": "0", "digest": "fedcba9876543210",
         "packs": [{"id": "shop", "version": "0.9.0", "concepts": 1}],
         "concepts": [{"name": "shop::Order", "label": "<b>old</b>"}], "flows": [], "events": [], "roles": []}


class CompareTest(unittest.TestCase):
    """bake --compare <file>: the other version of the model rides in the COMPARE_GRAPH line."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.app = self.make_app("new-app", PAGE_WITH_COMPARE)
        self.old_app = self.make_app("old-app", PAGE)   # generated before the COMPARE marker existed
        self.out = self.root / "out" / "page.html"

    def tearDown(self):
        self.tmp.cleanup()

    def make_app(self, name: str, page: str) -> Path:
        app = self.root / name / "App"
        res = app / "npdev-generated" / "src" / "main" / "resources"
        (res / "static" / "npdev-model-map").mkdir(parents=True)
        (res / "npdev").mkdir(parents=True)
        (res / "static" / "model-map.html").write_text(page, encoding="utf-8")
        (res / "static" / "npdev-model-map" / "a.js").write_text("var a = 1;", encoding="utf-8")
        (res / "static" / "npdev-model-map" / "b.js").write_text("var b = 2;", encoding="utf-8")
        (res / "npdev" / "model-graph.json").write_text(json.dumps(GRAPH), encoding="utf-8")
        return app

    def write(self, name: str, text: str) -> Path:
        path = self.root / name
        path.write_bytes(text.encode("utf-8"))   # bytes: the text keeps exactly the line ends it was given
        return path

    def embedded(self, html: str, name: str, marker: str):
        line = next(l for l in html.splitlines() if l.startswith(f"const {name} = "))
        return json.loads(line[len(f"const {name} = "):-len(f"; //{marker}")])

    def test_json_file_goes_into_the_compare_marker(self):
        other = self.write("other.model-graph.json", json.dumps(OTHER))
        result = npdev_model_map.bake(self.app, self.out, compare_path=other)
        html = self.out.read_text(encoding="utf-8")
        self.assertEqual(OTHER, self.embedded(html, "COMPARE_GRAPH", "COMPARE_END"))
        self.assertEqual(GRAPH, self.embedded(html, "EMBEDDED_GRAPH", "GRAPH_END"), "the page's own model is untouched")
        compare_line = next(l for l in html.splitlines() if l.startswith("const COMPARE_GRAPH = "))
        self.assertNotIn("<", compare_line, "'<' inside the compared JSON is written as \\u003c")
        self.assertEqual(str(other), result["compare"])
        self.assertEqual("fedcba9876543210", result["compareDigest"])

    def test_without_compare_the_marker_stays_null(self):
        npdev_model_map.bake(self.app, self.out)
        self.assertIn("const COMPARE_GRAPH = null; //COMPARE_END", self.out.read_text(encoding="utf-8"))

    def test_baked_page_is_accepted_as_the_other_file(self):
        first = self.root / "first.html"
        npdev_model_map.bake(self.make_app("v1", PAGE_WITH_COMPARE), first)   # EMBEDDED_GRAPH = GRAPH, with "<" escaped
        npdev_model_map.bake(self.app, self.out, compare_path=first)
        self.assertEqual(GRAPH, self.embedded(self.out.read_text(encoding="utf-8"), "COMPARE_GRAPH", "COMPARE_END"))
        crlf = self.write("crlf.html", first.read_text(encoding="utf-8").replace("\n", "\r\n"))
        npdev_model_map.bake(self.app, self.out, compare_path=crlf)           # a page saved with Windows line ends
        self.assertEqual(GRAPH, self.embedded(self.out.read_text(encoding="utf-8"), "COMPARE_GRAPH", "COMPARE_END"))

    def test_bad_files_are_refused_and_nothing_is_written(self):
        cases = {
            "missing.json": (None, "not found"),
            "not-json.json": ("{ nope", "not valid JSON"),
            "wrong-schema.json": (json.dumps({"schema": "npdev-diagram-view.v1"}), "is not npdev-model-graph.v1"),
            "no-concepts.json": (json.dumps({"schema": "npdev-model-graph.v1", "packs": []}), "not a complete"),
            "list.json": ("[1, 2]", "is not npdev-model-graph.v1"),
            "app-page.html": (PAGE_WITH_COMPARE, "without its model inside"),   # EMBEDDED_GRAPH is null: an app page
            "other-page.html": ("<html><body>no marker here</body></html>", "has no 'EMBEDDED_GRAPH"),
        }
        for name, (text, reason) in cases.items():
            path = self.root / name if text is None else self.write(name, text)
            with self.subTest(name), self.assertRaisesRegex(npdev_model_map.BakeError, reason):
                npdev_model_map.bake(self.app, self.out, compare_path=path)
        self.assertFalse(self.out.exists(), "nothing is written when the comparison file is refused")

    def test_old_page_without_the_marker_refuses_only_when_compare_is_given(self):
        npdev_model_map.bake(self.old_app, self.out)                    # no --compare: baked as before
        self.assertNotIn("COMPARE_GRAPH", self.out.read_text(encoding="utf-8"))
        self.out.unlink()
        other = self.write("other.model-graph.json", json.dumps(OTHER))
        with self.assertRaisesRegex(npdev_model_map.BakeError, "generate the app again"):
            npdev_model_map.bake(self.old_app, self.out, compare_path=other)
        self.assertFalse(self.out.exists())

    def test_cli_flag(self):
        other = self.write("other.model-graph.json", json.dumps(OTHER))
        with redirect_stdout(io.StringIO()) as out:
            self.assertEqual(0, npdev_model_map.main(["model-map", "bake", "--app", str(self.app), "--out", str(self.out),
                                                      "--compare", str(other)]))
        self.assertIn("comparing with", out.getvalue())
        self.assertEqual(OTHER, self.embedded(self.out.read_text(encoding="utf-8"), "COMPARE_GRAPH", "COMPARE_END"))
        bad = self.write("bad.json", "{ nope")
        with redirect_stderr(io.StringIO()) as err:
            self.assertEqual(2, npdev_model_map.main(["model-map", "bake", "--app", str(self.app), "--out", str(self.out),
                                                      "--compare", str(bad)]))
        self.assertIn("model-map bake:", err.getvalue())
        with redirect_stderr(io.StringIO()) as err:
            self.assertEqual(2, npdev_model_map.main(["model-map", "bake", "--app", str(self.old_app), "--out", str(self.out),
                                                      "--compare", str(other)]))
        self.assertIn("generate the app again", err.getvalue())
        with redirect_stdout(io.StringIO()) as out:
            self.assertEqual(0, npdev_model_map.main(["model-map", "bake", "--app", str(self.old_app), "--out", str(self.out), "--json"]))
        self.assertIsNone(json.loads(out.getvalue())["compare"])


PACKED_PAGE = """<!doctype html>
<html><body>
<script src="/npdev-model-map/npdev-i18n.js"></script>
<script src="/npdev-model-map/strings.js"></script>
<script src="/npdev-model-map/big.js"></script>
<script>
const EMBEDDED_GRAPH = null; //GRAPH_END
const BAKED = null; //BAKED_END
const FOCUS_PACK = null; //FOCUS_END
const COMPARE_GRAPH = null; //COMPARE_END
</script>
<script src="/npdev-model-map/model-map.js"></script>
<script src="/npdev-model-map/views.js"></script>
</body></html>
"""

class PackedBakeTest(unittest.TestCase):
    """The packed standalone page (REG-370; twin-pair rule model-map-packed-payload): the scripts but npdev-i18n.js and strings.js
    travel as ONE deflate-raw + base64 payload that packed-loader.js unpacks in the browser; the markers stay readable text."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.app = self.root / "App"
        res = self.app / "npdev-generated" / "src" / "main" / "resources"
        self.scripts = res / "static" / "npdev-model-map"
        self.scripts.mkdir(parents=True)
        (res / "npdev").mkdir(parents=True)
        (res / "static" / "model-map.html").write_text(PACKED_PAGE, encoding="utf-8")
        self.sources = {"npdev-i18n.js": "window.NPDevI18n = {};", "strings.js": "NPDevI18n.use({});",
                        "big.js": "/* vendored */\n" + "".join(f"function f{i}(a, b) {{ return a + b * {i}; }}\n" for i in range(2000)),
                        "model-map.js": "var map = '</script>'; // é ü ✓", "views.js": "var views = 1;",
                        "packed-loader.js": "/* loader */ var loader = document.getElementById('mmPacked');"}
        for name, text in self.sources.items():
            (self.scripts / name).write_text(text, encoding="utf-8")
        (res / "npdev" / "model-graph.json").write_text(json.dumps(GRAPH), encoding="utf-8")
        self.out = self.root / "page.html"

    def tearDown(self):
        self.tmp.cleanup()

    def payload(self, html: str) -> list:
        start = html.index('id="mmPacked"')
        body = html[html.index(">", start) + 1:html.index("</script>", start)]
        raw = zlib.decompressobj(-15).decompress(base64.b64decode(body))
        return json.loads(raw.decode("utf-8"))

    def test_packed_page_round_trips_and_stays_in_order(self):
        result = npdev_model_map.bake(self.app, self.out)
        html = self.out.read_text(encoding="utf-8")
        self.assertTrue(result["packed"])
        self.assertEqual([("big.js", self.sources["big.js"]), ("model-map.js", self.sources["model-map.js"]),
                          ("views.js", self.sources["views.js"])], [(s["name"], s["text"]) for s in self.payload(html)],
                         "the packed scripts come back byte for byte (raw, not HTML-escaped), in the order the page loads them")
        self.assertIn("window.NPDevI18n = {};", html, "the text lookup stays readable: the loader needs it for its own message")
        self.assertIn("NPDevI18n.use({});", html)
        self.assertNotIn("function f1(", html, "a packed script is not also inlined")
        self.assertNotIn('src="/npdev-model-map/', html)
        self.assertEqual(1, html.count('id="mmPacked"'))
        self.assertIn("/* loader */", html)
        self.assertLess(html.index('id="mmPacked"'), html.index("const EMBEDDED_GRAPH"),
                        "the payload and its loader sit where the first packed script was, before the marker script")
        self.assertLess(html.index("/* loader */"), html.index("const EMBEDDED_GRAPH"))
        self.assertLess(len(html), len(self.sources["big.js"]) // 3, "packed, the page is a fraction of its scripts")

    def test_markers_stay_readable_one_line_text(self):
        npdev_model_map.bake(self.app, self.out, pack="shop")
        html = self.out.read_text(encoding="utf-8")
        line = next(l for l in html.splitlines() if l.startswith("const EMBEDDED_GRAPH = "))
        self.assertEqual(GRAPH, json.loads(line[len("const EMBEDDED_GRAPH = "):-len("; //GRAPH_END")]))
        self.assertIn('const FOCUS_PACK = "shop"; //FOCUS_END', html)
        # a packed page is a valid --compare source: its model is read from the readable line, not from the payload
        other = self.root / "other.html"
        npdev_model_map.bake(self.app, other)
        self.assertEqual(GRAPH, npdev_model_map.load_compare_graph(other))

    def test_plain_keeps_every_script_readable(self):
        result = npdev_model_map.bake(self.app, self.out, plain=True)
        html = self.out.read_text(encoding="utf-8")
        self.assertFalse(result["packed"])
        self.assertNotIn("mmPacked", html)
        self.assertIn("function f1(", html)
        self.assertIn("var map = '<\\/script>';", html)

    def test_an_app_without_the_loader_is_inlined_plain(self):
        (self.scripts / "packed-loader.js").unlink()
        result = npdev_model_map.bake(self.app, self.out)
        self.assertFalse(result["packed"])
        self.assertIn("function f1(", self.out.read_text(encoding="utf-8"))

    def test_cli_plain_flag(self):
        with redirect_stdout(io.StringIO()) as out:
            self.assertEqual(0, npdev_model_map.main(["model-map", "bake", "--app", str(self.app), "--out", str(self.out), "--json"]))
        self.assertTrue(json.loads(out.getvalue())["packed"])
        with redirect_stdout(io.StringIO()) as out:
            self.assertEqual(0, npdev_model_map.main(["model-map", "bake", "--app", str(self.app), "--out", str(self.out), "--json",
                                                      "--plain"]))
        self.assertFalse(json.loads(out.getvalue())["packed"])


LOADER = Path(__file__).resolve().parents[2] / "NPDevGenerator" / "generator" / "src" / "main" / "resources" / "npdev-templates" / "model-map" / "packed-loader.js"

# packed-loader.js run for real in node (vm context, stub document): it reads the payload `bake` wrote with Python's zlib, inflates it
# with the platform's DecompressionStream('deflate-raw') and runs each script in order.
HARNESS = r"""
const fs = require('fs'), vm = require('vm');
const [loaderFile, htmlFile, mode, expected] = process.argv.slice(1);
const html = fs.readFileSync(htmlFile, 'utf8');
const m = /<script type="text\/plain" id="mmPacked" data-format="deflate-raw\+base64">([^<]*)<\/script>/.exec(html);
const holder = { textContent: '\n' + m[1] + '\n' };
const fatal = { textContent: '', style: {} };
const appended = [];
const ctx = vm.createContext({ Blob, Response, Uint8Array, atob, console, ran: [],
  NPDevI18n: { t: (id, en, vars) => id + '|' + (vars ? Object.keys(vars).join(',') : '') } });
if (mode === 'ok') ctx.DecompressionStream = DecompressionStream;
if (mode === 'corrupt') { ctx.DecompressionStream = DecompressionStream; holder.textContent = 'AAAA'; }
ctx.document = { getElementById: id => (id === 'mmPacked' ? holder : id === 'fatal' ? fatal : null),
  createElement: tag => ({ tag, attrs: {}, setAttribute(k, v) { this.attrs[k] = v; }, textContent: '' }),
  body: { appendChild(el) { appended.push({ name: el.attrs['data-mm-script'], transient: 'data-mm-transient' in el.attrs });
                            vm.runInContext(el.textContent, ctx); } } };
vm.runInContext(fs.readFileSync(loaderFile, 'utf8'), ctx);
const started = Date.now();
(function wait() {
  if (appended.length >= Number(expected) || fatal.textContent || Date.now() - started > 5000)
    console.log(JSON.stringify({ appended, ran: ctx.ran, fatal: fatal.textContent, display: fatal.style.display }));
  else setTimeout(wait, 10);
})();
"""


@unittest.skipUnless(shutil.which("node"), "node is not installed")
class PackedLoaderTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.app = self.root / "App"
        res = self.app / "npdev-generated" / "src" / "main" / "resources"
        scripts = res / "static" / "npdev-model-map"
        scripts.mkdir(parents=True)
        (res / "npdev").mkdir(parents=True)
        (res / "static" / "model-map.html").write_text(PACKED_PAGE, encoding="utf-8")
        for name, text in {"npdev-i18n.js": "", "strings.js": "", "big.js": "ran.push('big');",
                           "model-map.js": "ran.push('map </script> é ü ✓');", "views.js": "ran.push('views');"}.items():
            (scripts / name).write_text(text, encoding="utf-8")
        shutil.copy2(LOADER, scripts / "packed-loader.js")
        (res / "npdev" / "model-graph.json").write_text(json.dumps(GRAPH), encoding="utf-8")
        self.out = self.root / "page.html"
        npdev_model_map.bake(self.app, self.out)

    def tearDown(self):
        self.tmp.cleanup()

    def run_loader(self, mode):
        done = subprocess.run(["node", "-e", HARNESS, str(LOADER), str(self.out), mode, "3"], capture_output=True, text=True,
                              timeout=60, encoding="utf-8")
        self.assertEqual(done.returncode, 0, done.stderr)
        return json.loads(done.stdout.strip().splitlines()[-1])

    def test_the_loader_runs_what_bake_packed_in_page_order_as_transient_scripts(self):
        got = self.run_loader("ok")
        self.assertEqual(["big.js", "model-map.js", "views.js"], [a["name"] for a in got["appended"]])
        self.assertTrue(all(a["transient"] for a in got["appended"]), "Share as page strips what the loader appended")
        self.assertEqual(["big", "map </script> é ü ✓", "views"], got["ran"], "UTF-8 and a closing script tag survive the round trip")
        self.assertEqual("", got["fatal"])

    def test_a_browser_without_decompression_says_so_and_runs_nothing(self):
        got = self.run_loader("none")
        self.assertEqual([], got["appended"])
        self.assertEqual("modelmap.packed.noDecompression|", got["fatal"])
        self.assertEqual("flex", got["display"])

    def test_a_payload_that_cannot_be_inflated_is_reported_with_its_reason(self):
        got = self.run_loader("corrupt")
        self.assertEqual([], got["appended"])
        self.assertEqual("modelmap.packed.failed|reason", got["fatal"])


class ViewerAccessibilityContractTest(unittest.TestCase):
    """The accessibility fixes of /model-map (an axe-core sweep of three apps went from 5 violated rules to 0, 2026-12-16)
    are markup facts; a browser sweep proves them, these cheap checks keep a later edit from silently undoing them.
    The sweep itself needs a browser (headless Chromium + axe-core), so it is not a CI test."""

    TEMPLATES = LOADER.parent
    CATALOGUES = LOADER.parents[2] / "npdev-i18n"

    @classmethod
    def setUpClass(cls):
        cls.html = (cls.TEMPLATES / "model-map.html").read_text(encoding="utf-8")
        cls.js = (cls.TEMPLATES / "model-map.js").read_text(encoding="utf-8")

    def test_the_two_landmarks_and_the_svg_have_a_translated_name(self):
        import re
        for ident, key in (("side", "modelmap.side.label"), ("panel", "modelmap.panel.label")):
            tag = re.search(r'<aside id="%s"[^>]*>' % ident, self.html).group(0)
            self.assertIn('aria-label="', tag, ident)
            self.assertIn("aria-label=" + key, tag, ident)
        svg = re.search(r'<svg id="svg"[^>]*>', self.html).group(0)
        self.assertIn("aria-label=modelmap.svg.label", svg)
        self.assertNotIn('role="img"', svg, "role=img hides the concept boxes from a screen reader and from the keyboard")
        for lang in ("en", "pt"):
            ids = json.loads((self.CATALOGUES / f"modelmap.{lang}.json").read_text(encoding="utf-8"))
            for key in ("modelmap.side.label", "modelmap.panel.label", "modelmap.svg.label"):
                self.assertIn(key, ids, f"{lang}: {key}")

    def test_a_concept_box_is_a_keyboard_reachable_button_and_enter_or_space_selects_it(self):
        node = self.js[self.js.index('<g class="concept'):].split("`")[0]
        self.assertIn('tabindex="0"', node)
        self.assertIn('role="button"', node)
        self.assertNotIn("aria-label", node, "an aria-label that differs from the visible text breaks label-in-name (WCAG 2.5.3)")
        self.assertIn("e.key !== 'Enter' && e.key !== ' '", self.js)
        self.assertIn(".concept:focus-visible", self.js, "a focused box needs a visible ring")

    def test_the_pack_checkbox_is_beside_the_summary_not_inside_it(self):
        self.assertNotIn("<summary><input", self.js, "an interactive control inside <summary> is nested-interactive")
        self.assertIn('class="pkcb" data-pack=', self.js)
        self.assertIn('aria-label="${esc(packName(p.id))}"', self.js, "the pack checkbox needs a name")

    def test_muted_table_text_keeps_a_readable_contrast(self):
        self.assertNotIn("td.t{color:#777", self.html)
        self.assertNotIn("color:#777;font-size:11px", self.js)

    def test_the_saved_views_list_is_named_by_its_heading(self):
        # axe "select-name", found on the APP-mode page (2026-12-16): the list is hidden on a standalone page, so the first sweep missed it
        import re
        select = re.search(r'<select id="views"[^>]*>', self.html).group(0)
        self.assertIn('aria-labelledby="viewsHeading"', select)
        self.assertIn('<h2 id="viewsHeading"', self.html)

    def test_the_pack_count_and_the_dependency_label_are_not_light_grey(self):
        """#999 on white is 2.84:1 (WCAG AA asks 4.5:1 for 12 px text). It only shows in a model made of packs: the 49-concept
        dsl-conformance-max page had ONE axe violation, the count in `.pkw > details > summary > .cnt`, at 1280/900/390 px, while
        the three apps of the first sweep had none. #595959 is about 7:1."""
        self.assertNotIn(".cnt{color:#999", self.html)
        self.assertNotIn('<i style="color:#999">', self.js)
        self.assertIn(".cnt{color:#595959", self.html)


class ConceptTraceViewContractTest(unittest.TestCase):
    """concept-trace.js draws two views (What it becomes, Impact) from one document whose `verb` comes from the semantic graph.
    A verb with no label would reach a person as an internal key such as `joinsOn`; these checks keep the label list and the writer
    from drifting apart, and the Impact view registered. The browser proof (real data, axe) is evidence outside the repo."""

    ROOT = Path(__file__).resolve().parents[2]
    TEMPLATES = LOADER.parent
    CATALOGUES = LOADER.parents[2] / "npdev-i18n"
    # Verbs whose target is a procedure, flow, event, page, data source or invariant, never a concept or one of its fields, so
    # the trace's usedBy never carries them. A NEW verb in the writer fails the test below until someone files it here or labels it.
    NEVER_ON_A_CONCEPT = {"calls", "checks", "emits", "linksTo", "loadsVia", "nestsUnder", "publishes", "starts", "typedAs"}

    @classmethod
    def setUpClass(cls):
        import re
        cls.js = (cls.TEMPLATES / "concept-trace.js").read_text(encoding="utf-8")
        writer = (cls.ROOT / "NPDevContract/dsl/src/main/java/com/npdev/dsl/v1/xref/SemanticGraphJson.java").read_text(encoding="utf-8", errors="replace")
        cls.writer_verbs = set(re.findall(r'm\.put\(ReferenceIndex\.\w+,\s*"([A-Za-z]+)"\)', writer))
        label_fn = cls.js[cls.js.index("function verbLabel"):cls.js.index("const label =")]
        cls.labelled = set(re.findall(r"case '([A-Za-z]+)'", label_fn))

    def test_the_writer_still_has_the_verbs_this_test_knows_about(self):
        self.assertIn("joinsOn", self.writer_verbs, "the regex no longer reads SemanticGraphJson: fix the test, not the list")
        self.assertGreater(len(self.writer_verbs), 25)

    def test_every_verb_that_can_land_on_a_concept_has_a_plain_label(self):
        missing = self.writer_verbs - self.labelled - self.NEVER_ON_A_CONCEPT
        self.assertEqual(set(), missing, "label these in verbLabel (concept-trace.js) with en+pt catalogue ids, or add them to NEVER_ON_A_CONCEPT")

    def test_an_unknown_verb_falls_back_to_words_never_to_its_key(self):
        fn = self.js[self.js.index("function verbLabel"):self.js.index("const label =")]
        self.assertNotIn("default: return verb;", fn)
        self.assertIn("modelmap.trace.verbUsesIt", fn)

    def test_the_impact_view_is_registered_as_a_button_and_as_a_concept_panel_action(self):
        self.assertIn("id: 'impact'", self.js)
        self.assertIn("M.addView({\n    id: 'impact'", self.js)
        self.assertIn("M.addPanelAction({ id: 'impact'", self.js)

    def test_every_id_the_view_uses_exists_in_both_languages(self):
        import re
        ids = set(re.findall(r"NPDevI18n\.t\('(modelmap\.(?:impact|trace)\.[A-Za-z]+)'", self.js))
        self.assertGreater(len(ids), 40)
        for lang in ("en", "pt"):
            catalogue = json.loads((self.CATALOGUES / f"modelmap.{lang}.json").read_text(encoding="utf-8"))
            self.assertEqual([], sorted(i for i in ids if i not in catalogue), lang)


if __name__ == "__main__":
    unittest.main()
