"""`npdev pack workshop site`: the public pack pages show the map, the evidence, the seeds and the screenshots (REG-370)."""

from __future__ import annotations

import hashlib
import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

CLI_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CLI_DIR))
import npdev_pack_evidence as evidence  # noqa: E402
import npdev_pack_site as site  # noqa: E402

SCRIPTS = ("strings.js", "npdev-i18n.js", "elk.bundled.js", "model-map.js", "access-matrix.js")
PAGE = "<html><body>\n" + "\n".join(f'<script src="/npdev-model-map/{s}"></script>' for s in SCRIPTS) + "\n</body></html>\n"
GRAPH = {"schema": "npdev-model-graph.v1", "namespace": "t", "concepts": [{"name": "a::Thing"}], "packs": [{"id": "a"}]}
PNG = b"\x89PNG\r\n\x1a\n" + b"\x00" * 16
JWT = "eyJ" + "a" * 12 + "." + "b" * 12 + "." + "c" * 12   # built from parts: no secret-shaped literal in this file


def write(path: Path, text, binary=False):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(text) if binary else path.write_text(text if isinstance(text, str) else json.dumps(text), encoding="utf-8")


class SiteTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        base = Path(self._tmp.name)
        self.packs = base / "packs"
        self.out = base / "site"
        self.res = base / "app" / "resources"
        write(self.res / "static" / "model-map.html", PAGE)
        for name in SCRIPTS:
            write(self.res / "static" / "npdev-model-map" / name, f"// {name}\n" + ("window.NPDevGraphSource;" if name == "model-map.js" else ""))
        self.stage("alpha", "1.0.0", concepts=True)
        self.stage("alpha", "1.0.1", concepts=True, seeds=True)
        self.stage("beta", "1.0.0", concepts=False)

    def stage(self, pack, version, concepts, seeds=False, evidence=True, graph=True, deps=None):
        folder = self.packs / pack / version
        doc = {"pack": pack, "version": version, "description": f"The {pack} pack <b>&</b> more", "category": "crm"}
        if deps:
            doc["packs"] = deps
        if concepts:
            doc["concepts"] = [{"name": "Thing"}]
        if seeds:
            doc["seeds"] = [{"concept": "Thing", "data": {"name": "x", "code": "y"}},
                            {"concept": "Thing", "count": 3, "data": {"name": "n"}}, {"concept": "Thing", "repeatOver": "Region", "alias": "r", "data": {}}]
        write(folder / "pack.json", doc)
        if not evidence:
            return folder
        ev = folder / "evidence"
        write(ev / "evidence.json", {"schemaVersion": "npdev-pack-evidence.v1", "pack": pack, "version": version, "run": "20261201-000000",
                                     "summary": {"rung": "probed", "line": "2/2 probe steps passed"}, "logs": [], "modelMap": False, "modelGraph": graph})
        write(ev / "test-verdict.json", {"status": "probed", "steps": [{"step": "static", "result": "pass", "seconds": 0.1}]})
        write(ev / "probe-plan.json", [])
        write(ev / "exposure-matrix.json", {"matrix": {}, "violations": [], "warnings": []})
        write(ev / "screens" / "manifest.json", [{"user": "admin", "role": "ADMIN", "screen": "home", "file": "00-admin-home.png"}])
        write(ev / "screens" / "00-admin-home.png", PNG, binary=True)
        if graph and concepts:
            write(ev / "model-map" / "model-graph.json", GRAPH)
        return folder

    def build(self):
        return site.build(self.packs, self.out, self.res)

    def read(self, rel):
        return (self.out / rel).read_text(encoding="utf-8")

    def test_layout_one_shared_viewer_and_a_page_per_version(self):
        result = self.build()
        self.assertEqual((result["packs"], result["versions"], result["graphs"]), (2, 3, 2))
        for rel in ("index.html", "viewer.html", "assets/model-map.js", "assets/graph-from-url.js", "assets/site.css", "assets/filter.js",
                    "p/alpha/1.0.0/index.html", "p/alpha/1.0.1/index.html", "p/beta/1.0.0/index.html", site.SITE_MARKER):
            self.assertTrue((self.out / rel).is_file(), rel)
        viewer = self.read("viewer.html")
        self.assertNotIn('src="/npdev-model-map/', viewer)
        self.assertLess(viewer.index("assets/graph-from-url.js"), viewer.index("assets/model-map.js"))   # the hook is defined first
        self.assertEqual(viewer.count("graph-from-url.js"), 1)
        self.assertFalse(any(p.name == "model-map.html" for p in self.out.rglob("*")))   # no page per pack

    def test_the_layout_library_travels_with_its_licence_and_where_its_source_is(self):
        self.build()
        self.assertIn("Eclipse Public License - v 2.0", self.read("assets/elk.bundled.LICENSE.md"))
        self.assertIn("registry.npmjs.org/elkjs", json.loads(self.read("assets/elk.bundled.VERSION.json"))["source"])

    def test_without_the_licence_file_no_site_is_built(self):
        with mock.patch.object(site, "ELK_VENDOR", Path(self._tmp.name) / "gone"), self.assertRaises(site.SiteError) as caught:
            self.build()
        self.assertIn("licence", str(caught.exception))
        self.assertFalse(self.out.exists())

    def test_the_map_is_a_graph_file_and_a_link_to_the_viewer_with_a_comparison_to_the_previous_version(self):
        self.build()
        self.assertEqual(json.loads(self.read("p/alpha/1.0.1/model-graph.json")), GRAPH)
        page = self.read("p/alpha/1.0.1/index.html")
        self.assertIn("Open the model map", page)
        self.assertIn("what changed since 1.0.0", page)
        self.assertIn("viewer.html?graph=p%2Falpha%2F1.0.1%2Fmodel-graph.json&amp;pack=alpha", page)
        self.assertIn("compare=p%2Falpha%2F1.0.0%2Fmodel-graph.json", page)
        first = self.read("p/alpha/1.0.0/index.html")
        self.assertIn("Open the model map", first)
        self.assertNotIn("what changed since", first)   # nothing earlier to compare with
        self.assertIn("declares no concepts", self.read("p/beta/1.0.0/index.html"))

    def test_screenshots_are_kept_for_the_latest_version_only(self):
        result = self.build()
        self.assertTrue((self.out / "p/alpha/1.0.1/screens/00-admin-home.png").is_file())
        self.assertFalse((self.out / "p/alpha/1.0.0/screens").exists())
        self.assertIn("screens/00-admin-home.png", self.read("p/alpha/1.0.1/index.html"))
        old = self.read("p/alpha/1.0.0/index.html")
        self.assertIn("Screenshots are kept for the latest version only", old)
        self.assertIn("../1.0.1/index.html", old)
        self.assertEqual(result["screens"], 2)   # alpha 1.0.1 and beta 1.0.0 (each is the latest of its pack)

    def test_declared_seeds_are_a_table_and_a_json_file_and_a_pack_without_them_says_so(self):
        self.build()
        page = self.read("p/alpha/1.0.1/index.html")
        self.assertIn("<h2>Seeds</h2>", page)
        self.assertIn("3 generated", page)
        self.assertIn("one per Region", page)
        doc = json.loads(self.read("p/alpha/1.0.1/seeds.json"))
        self.assertEqual([r["concept"] for r in doc["declared"]], ["Thing", "Thing", "Thing"])
        self.assertEqual(doc["declared"][0]["fields"], ["code", "name"])
        self.assertIn("declares no seeds", self.read("p/alpha/1.0.0/index.html"))
        self.assertFalse((self.out / "p/alpha/1.0.0/seeds.json").exists())

    def test_demo_files_travel_but_the_cache_does_not(self):
        folder = self.packs / "alpha" / "1.0.1"
        write(folder / "demo" / "identities.json", {"users": []})
        write(folder / "demo" / "mockuper.yaml", "schema_version: 2\n")
        write(folder / "demo" / "cache" / "k1.json", "{}")
        write(folder / "demo" / "cache" / "k2.json", "{}")
        self.build()
        self.assertTrue((self.out / "p/alpha/1.0.1/demo/identities.json").is_file())
        self.assertFalse((self.out / "p/alpha/1.0.1/demo/cache").exists())
        self.assertIn("2 cached answer file(s), not published", self.read("p/alpha/1.0.1/index.html"))

    def test_text_from_a_pack_is_escaped_in_the_catalogue_and_the_page(self):
        self.build()
        index = self.read("index.html")
        self.assertNotIn("<b>&</b>", index)
        self.assertIn("&lt;b&gt;&amp;&lt;/b&gt;", index)
        self.assertIn("&lt;b&gt;&amp;&lt;/b&gt;", self.read("p/alpha/1.0.1/index.html"))
        self.assertIn('data-find="', index)

    def test_a_version_without_evidence_still_gets_a_page(self):
        self.stage("gamma", "2.0.0", concepts=True, evidence=False)
        self.build()
        self.assertIn("No evidence was staged", self.read("p/gamma/2.0.0/index.html"))

    def test_nothing_is_built_while_something_private_is_staged(self):
        write(self.packs / "alpha" / "1.0.1" / "evidence" / "logs" / "start.log", f"Authorization: Bearer {JWT}\n")
        with self.assertRaises(site.SiteError) as ctx:
            self.build()
        self.assertIn("something private", str(ctx.exception))
        self.assertNotIn(JWT, str(ctx.exception))
        self.assertFalse(self.out.exists())

    def test_assets_from_an_app_generated_before_the_hooks_existed_are_refused(self):
        write(self.res / "static" / "npdev-model-map" / "model-map.js", "// old\n")
        with self.assertRaises(site.SiteError) as ctx:
            self.build()
        self.assertIn("NPDevGraphSource", str(ctx.exception))

    def test_a_folder_it_did_not_make_is_never_wiped_and_one_it_made_is_rebuilt_from_scratch(self):
        write(self.out / "precious.txt", "mine")
        with self.assertRaises(site.SiteError):
            self.build()
        self.assertTrue((self.out / "precious.txt").is_file())
        shutil.rmtree(self.out)
        self.build()
        write(self.out / "stale.html", "old")
        self.build()
        self.assertFalse((self.out / "stale.html").exists())

    def test_the_build_is_byte_stable(self):
        def digest():
            return {p.relative_to(self.out).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(self.out.rglob("*")) if p.is_file()}
        self.build()
        first = digest()
        self.build()
        self.assertEqual(first, digest())

    def test_only_builds_just_the_named_packs_with_every_version_of_each(self):
        result = site.build(self.packs, self.out, self.res, only=["alpha"])
        self.assertEqual((result["packs"], result["versions"]), (1, 2))
        self.assertTrue((self.out / "p/alpha/1.0.0/index.html").is_file())
        self.assertTrue((self.out / "p/alpha/1.0.1/index.html").is_file())
        self.assertFalse((self.out / "p/beta").exists())
        self.assertNotIn("beta", self.read("index.html"))
        self.assertIn("what changed since 1.0.0", self.read("p/alpha/1.0.1/index.html"))   # the comparison survives the subset

    def test_only_an_unstaged_pack_is_a_refusal_not_a_smaller_site(self):
        with self.assertRaises(site.SiteError) as ctx:
            site.build(self.packs, self.out, self.res, only=["alpha", "nope"])
        self.assertIn("nope", str(ctx.exception))
        self.assertFalse(self.out.exists())

    def test_only_scans_exactly_the_packs_it_publishes(self):
        write(self.packs / "beta" / "1.0.0" / "evidence" / "logs" / "start.log", f"Authorization: Bearer {JWT}\n")
        site.build(self.packs, self.out, self.res, only=["alpha"])           # beta is not published: its finding does not block
        self.assertTrue((self.out / "p/alpha/1.0.1/index.html").is_file())
        with self.assertRaises(site.SiteError):
            site.build(self.packs, self.out, self.res, only=["beta"])
        with self.assertRaises(site.SiteError):
            self.build()                                                       # all of them: still blocked

    def test_the_result_says_whether_the_viewer_shares_packed_pages(self):
        self.assertFalse(self.build()["sharesPacked"])
        write(self.res / "static" / "npdev-model-map" / "packed-loader.js", "// loader\n")
        self.assertTrue(self.build()["sharesPacked"])

    def test_a_page_lists_what_the_pack_depends_on_and_links_only_what_is_on_the_site(self):
        self.stage("alpha", "1.0.2", concepts=True, deps=[{"pack": "beta", "version": "^1.0"}, {"pack": "ghost", "version": "^2.0"},
                                                          {"pack": "x<y", "version": ""}])
        self.build()
        page = self.read("p/alpha/1.0.2/index.html")
        self.assertIn("Depends on:", page)
        self.assertIn("<a href='../../beta/1.0.0/index.html'>beta <span class=muted>^1.0</span></a>", page)
        self.assertIn("ghost <span class=muted>^2.0</span> <span class=muted>(not on this site)</span>", page)
        self.assertIn("x&lt;y", page)                                   # a pack name is escaped
        self.assertNotIn("Depends on:", self.read("p/alpha/1.0.1/index.html"))   # a pack with no dependencies adds no line
        self.assertTrue((self.out / "p/beta/1.0.0/index.html").is_file())        # the link target exists

    def test_the_pages_workflow_template_deploys_the_built_folder_with_no_branch(self):
        text = (site.ASSET_SOURCE / "pages-workflow.yml").read_text(encoding="utf-8")
        body = "\n".join(line for line in text.splitlines() if not line.lstrip().startswith("#"))
        self.assertIn("uses: actions/deploy-pages@v4", body)
        self.assertIn("uses: actions/upload-pages-artifact@v3", body)
        self.assertIn("path: site", body)                       # the folder `site --out` builds, published as it is
        self.assertIn("pages: write", body)
        self.assertIn("branches: [main]", body)                 # the only branch there is
        self.assertNotIn("gh-pages", body)
        self.assertNotIn("secrets.", body)                      # nothing in it reads a secret

    def test_the_pages_workflow_template_uses_the_same_pinned_actions_as_the_one_already_proven_on_github(self):
        # `.github/workflows/pages-graphs.yml` deploys this repo's contributor pages the same way and last ran green;
        # the NPR template has never run in the NPR, so what it can borrow from that proof it must copy exactly.
        template = (site.ASSET_SOURCE / "pages-workflow.yml").read_text(encoding="utf-8")
        proven = (Path(__file__).resolve().parents[2] / ".github" / "workflows" / "pages-graphs.yml").read_text(encoding="utf-8")

        def pins(text: str) -> dict[str, str]:
            found = (line.split("uses:", 1)[1].strip().split("@") for line in text.splitlines()
                     if not line.lstrip().startswith("#") and "uses:" in line)
            return {name: ref for name, ref in found if name.startswith(("actions/configure-pages", "actions/upload-pages-artifact",
                                                                         "actions/deploy-pages"))}

        self.assertEqual(sorted(pins(template)), ["actions/configure-pages", "actions/deploy-pages", "actions/upload-pages-artifact"])
        self.assertEqual(pins(template), pins(proven))
        for needed in ("timeout-minutes: 10", "id-token: write", "name: github-pages", "cancel-in-progress: false"):
            self.assertIn(needed, template)
            self.assertIn(needed, proven)

    def test_a_solutions_boot_summary_travels_as_a_raw_file_beside_its_evidence(self):
        folder = self.stage("gamma", "1.0.0", concepts=False)
        write(folder / "evidence" / "app-run.json", {"packsInModel": 3})
        self.build()
        self.assertTrue((self.out / "p" / "gamma" / "1.0.0" / "app-run.json").is_file())
        self.assertIn("app-run.json", self.read("p/gamma/1.0.0/index.html"))

    def test_nothing_staged_is_a_refusal(self):
        shutil.rmtree(self.packs)
        with self.assertRaises(site.SiteError):
            self.build()


@unittest.skipUnless(shutil.which("node"), "node is not installed")
class AppRunEvidenceTest(unittest.TestCase):
    """A solution is a pack of packs with nothing of its own to probe: what booting it as a real app proved is its evidence."""
    APP_RUN = {"packsInModel": 13, "seed": {"steps": 81, "ok": 81}, "walkthrough": {"steps": 9, "withRows": 9},
               "screens": {"shots": 40, "consoleErrors": 0}}

    def test_a_solution_with_no_probes_says_what_its_boot_proved_not_zero_of_zero(self):
        summary = evidence.summarize({"status": "secure"}, [], None, [], None, self.APP_RUN)
        self.assertEqual(summary["line"].split(" · ")[0],
                         "booted as an app of 13 packs: seed 81/81 steps, walkthrough 9/9 screens with rows, 0 console error(s)")
        self.assertNotIn("0/0", summary["line"])
        self.assertEqual(summary["appRun"]["seed"]["ok"], 81)

    def test_without_an_app_run_the_line_is_what_it_always_was(self):
        summary = evidence.summarize({"status": "probed"}, [], None, [], None, None)
        self.assertTrue(summary["line"].startswith("0/0 probe steps passed"))
        self.assertNotIn("appRun", summary)

    def test_a_pack_with_probes_keeps_them_in_front_of_the_boot(self):
        plan = [{"ok": True, "expected": 200}]
        summary = evidence.summarize({"status": "probed"}, plan, None, [], None, self.APP_RUN)
        self.assertTrue(summary["line"].startswith("1/1 probe steps passed"))
        self.assertIn("booted as an app of 13 packs", summary["line"])

    def test_a_copied_file_keeps_its_line_ends(self):
        # on Windows the copy turned \r\n into \r\r\n, and the published demo rows carried it
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "plan.json"
            source.write_bytes(b'{\r\n  "rows": 2\r\n}\r\n')
            evidence._copy_text(source, Path(tmp) / "out" / "plan.json")
            self.assertEqual((Path(tmp) / "out" / "plan.json").read_bytes(), source.read_bytes())


class GraphFromUrlTest(unittest.TestCase):
    """graph-from-url.js run for real in node, with a stub location and fetch."""

    SCRIPT = site.ASSET_SOURCE / "graph-from-url.js"

    def run_hook(self, search, origin="https://packs.example.test", calls="await window.NPDevGraphSource()"):
        base = "file:///site" if origin == "null" else origin   # a page opened from disk has origin "null" and a file: href
        harness = f"""
const fs = require('fs');
const sent = [];
global.window = global; global.location = {{ origin: {json.dumps(origin)}, href: {json.dumps(base + '/viewer.html' + search)}, search: {json.dumps(search)} }};
global.fetch = async (url, opts) => {{ sent.push([url, opts && opts.credentials]); return {{ ok: !url.includes('missing'), status: url.includes('missing') ? 404 : 200, json: async () => ({{ url }}) }}; }};
eval(fs.readFileSync({json.dumps(str(self.SCRIPT))}, 'utf8'));
(async () => {{
  let out;
  try {{ out = {{ ok: await ({calls}) }}; }} catch (e) {{ out = {{ error: e.message }}; }}
  console.log(JSON.stringify({{ out, sent, hasCompare: typeof window.NPDevCompareSource }}));
}})();
"""
        done = subprocess.run(["node", "-e", harness], capture_output=True, text=True, timeout=60)
        self.assertEqual(done.returncode, 0, done.stderr)
        return json.loads(done.stdout.strip().splitlines()[-1])

    def test_a_graph_on_the_same_site_is_fetched_without_credentials(self):
        got = self.run_hook("?graph=p/a/1.0.0/model-graph.json")
        self.assertEqual(got["out"], {"ok": {"url": "https://packs.example.test/p/a/1.0.0/model-graph.json"}})
        self.assertEqual(got["sent"], [["https://packs.example.test/p/a/1.0.0/model-graph.json", "omit"]])
        self.assertEqual(got["hasCompare"], "undefined")

    def test_an_address_on_another_site_is_refused_before_any_request(self):
        got = self.run_hook("?graph=https://evil.example/g.json")
        self.assertIn("not on this site", got["out"]["error"])
        self.assertEqual(got["sent"], [])

    def test_a_page_opened_from_disk_is_refused(self):
        got = self.run_hook("?graph=p/a/1.0.0/model-graph.json", origin="null")
        self.assertIn("not on this site", got["out"]["error"])

    def test_a_missing_parameter_and_a_missing_file_say_what_is_wrong(self):
        self.assertIn("?graph= is missing", self.run_hook("")["out"]["error"])
        self.assertIn("(404)", self.run_hook("?graph=missing.json")["out"]["error"])

    def test_the_comparison_source_exists_only_with_a_compare_parameter_and_names_the_other_version(self):
        got = self.run_hook("?graph=g.json&compare=p/a/1.0.0/model-graph.json&compareName=a%401.0.0", calls="await window.NPDevCompareSource()")
        self.assertEqual(got["hasCompare"], "function")
        self.assertEqual(got["out"]["ok"]["name"], "a@1.0.0")
        self.assertFalse(got["out"]["ok"]["otherIsNewer"])
        self.assertEqual(got["out"]["ok"]["graph"], {"url": "https://packs.example.test/p/a/1.0.0/model-graph.json"})


if __name__ == "__main__":
    unittest.main()
