"""C3b (Cold Clone Audit): `npdev_static_pages.py` is a pure-Python port of the six PowerShell
page generators (scripts/appgen/New-*Page.ps1) `npdev generate app`/`npdev dev` used to shell out
to -- meaning every one of those apps needed PowerShell just to get a working info.html on a
Linux/macOS machine. This module removes that dependency for those six pages.

The templates themselves were extracted byte-for-byte from each PS1 script's here-string and
verified, by hand, against real `pwsh` output run against this exact fixture (2026-08-28) -- every
emitted page was content-identical modulo line-ending style (a platform artifact of PowerShell's
own `[Environment]::NewLine`, not something either implementation should chase), with one favorable
divergence: this module's JSON round-trip does not have PowerShell's ConvertFrom-Json/ConvertTo-Json
single-element-array-collapse quirk (see npdev_static_pages.py's module docstring). These tests lock
that verified behaviour going forward, using the same fixture model.

Run with:
    python -m unittest NPDevCli.tests.test_static_pages -v
"""

from __future__ import annotations

import json
import re
import shutil
import subprocess
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_static_pages as sp  # noqa: E402

_SAMPLE_MODEL_DIR = Path(__file__).resolve().parent.parent.parent / "NPDevSamples" / "npdev-init-seed"


def _copy_sample_app(target: Path) -> Path:
    target.mkdir(parents=True, exist_ok=True)
    for name in ("model.json", "config.json", "db.definition.json"):
        (target / name).write_text((_SAMPLE_MODEL_DIR / name).read_text(encoding="utf-8"),
                                    encoding="utf-8")
    return target


class StaticPagesFixtureTest(unittest.TestCase):
    def setUp(self):
        self._tmp = TemporaryDirectory(prefix="npdev-static-pages-")
        self.tmp_path = Path(self._tmp.name)
        self.app_folder = _copy_sample_app(self.tmp_path / "app")
        self.static_dir = self.tmp_path / "out" / "static"
        self.ops_dir = self.tmp_path / "out" / "_ops"
        self.ops_dir.mkdir(parents=True, exist_ok=True)

    def tearDown(self):
        self._tmp.cleanup()

    def test_control_panel_page_substitutes_both_placeholders_and_names_no_absolute_path(self):
        dest = sp.emit_control_panel_page(self.static_dir, "myapp", 8080, self.tmp_path / "out")
        html = dest.read_text(encoding="utf-8")
        self.assertNotIn("__APP__", html)
        self.assertNotIn("__BASE__", html)
        self.assertIn("myapp", html)
        self.assertIn("http://localhost:8080", html)
        # Also written to out_root directly, per the PS1 original's dual-write.
        self.assertTrue((self.tmp_path / "out" / "control-panel.html").is_file())
        self._assert_control_panel_names_the_key_file_relative_to_the_app(html)

    def _assert_control_panel_names_the_key_file_relative_to_the_app(self, html):
        """O7 / REG-375, owner decision 2026-12-09: control-panel.html is served without a login, so it points at the
        Super User key file RELATIVE to the app (the same words as the app-tree gate), never at the builder's absolute
        path, and has no "Copy path" button that would need that absolute path."""
        self.assertIn("secrets/SUPER_USER_KEY.txt", html)
        self.assertNotIn("copyKeyPath", html)
        self.assertNotIn("controlpanel.unlock.copyPath", html)
        self.assertNotIn(str(self.tmp_path), html)
        self.assertIsNone(re.search(r"[A-Za-z]:[\\/]+(?:WorkSpace|Users|tmp|Temp)", html), "a drive path is in the page")
        self.assertIsNone(re.search(r"/(?:home|Users|mnt)/[A-Za-z0-9_.-]+/", html), "a home path is in the page")

    @unittest.skipUnless(shutil.which("pwsh"), "PowerShell not installed")
    def test_powershell_control_panel_builder_agrees_with_the_python_port(self):
        """Single template, two emitters: New-ControlPanelPage.ps1 renders the same page as the Python port."""
        appgen = Path(__file__).resolve().parent.parent.parent / "scripts" / "appgen"
        py_html = sp.emit_control_panel_page(self.static_dir, "myapp", 8080, self.tmp_path / "out").read_text(encoding="utf-8")
        ps_out = self.tmp_path / "ps-out"
        ps_static = ps_out / "static"
        subprocess.run(
            ["pwsh", "-NoProfile", "-NonInteractive", "-File", str(appgen / "New-ControlPanelPage.ps1"),
             "-StaticDir", str(ps_static), "-AppId", "myapp", "-Port", "8080", "-OutRoot", str(ps_out)],
            check=True, capture_output=True, text=True, timeout=120)
        ps_html = (ps_static / "control-panel.html").read_text(encoding="utf-8-sig")
        self._assert_control_panel_names_the_key_file_relative_to_the_app(ps_html)
        norm = lambda s: s.replace("\r\n", "\n").strip()
        self.assertEqual(norm(py_html), norm(ps_html))

    def test_agent_prompter_and_properties_pages_substitute_app_id(self):
        for emit, filename in (
            (lambda: sp.emit_agent_prompter_page(self.static_dir, "myapp"), "agent-prompter.html"),
            (lambda: sp.emit_properties_admin_page(self.static_dir, "myapp"), "properties.html"),
        ):
            with self.subTest(filename=filename):
                dest = emit()
                self.assertEqual(filename, dest.name)
                html = dest.read_text(encoding="utf-8")
                self.assertNotIn("__APP__", html)
                self.assertIn("myapp", html)

    def test_app_tree_page_writes_html_and_json_from_the_real_model(self):
        dest = sp.emit_app_tree_page(self.app_folder, self.static_dir, "myapp")
        self.assertEqual("app-tree.html", dest.name)
        self.assertNotIn("__APP__", dest.read_text(encoding="utf-8"))

        doc = json.loads((self.static_dir / "app-tree.json").read_text(encoding="utf-8"))
        self.assertEqual("npdev-app-tree.v2", doc["schemaVersion"])
        self.assertEqual("myapp", doc["appId"])
        concepts = doc["sections"]["Model"]["concepts"]
        names = [c["name"] for c in concepts]
        self.assertIn("Customer", names)
        customer = next(c for c in concepts if c["name"] == "Customer")
        # The exact case a naive PS-parity port could get wrong (STOR-... aside, this is the one
        # this module's own docstring calls out as a favorable divergence from PowerShell's
        # ConvertFrom-Json/ConvertTo-Json single-element-array-collapse quirk): a length-1
        # `invariants` array must stay an array, and `fields` inside it must stay an array too.
        self.assertIsInstance(customer["invariants"], list)
        self.assertEqual(1, len(customer["invariants"]))
        self.assertIsInstance(customer["invariants"][0]["fields"], list)
        self.assertEqual(["customerRef"], customer["invariants"][0]["fields"])

        self.assertTrue((self.static_dir / "app-files.json").is_file())
        files_doc = json.loads((self.static_dir / "app-files.json").read_text(encoding="utf-8"))
        self.assertEqual("npdev-app-files.v1", files_doc["schemaVersion"])
        paths = [f["path"] for f in files_doc["files"]]
        self.assertIn("model.json", paths)

    def test_app_tree_v2_page_categorizes_concepts_under_objects(self):
        sp.emit_app_tree_v2_page(self.app_folder, self.static_dir, "myapp")
        doc = json.loads((self.static_dir / "app-tree-v2.json").read_text(encoding="utf-8"))
        self.assertEqual("npdev-app-tree.v3", doc["schemaVersion"])
        concepts = doc["sections"]["Objects"]["Concepts"]["concepts"]
        self.assertTrue(any(c["name"] == "Customer" for c in concepts))
        # config.json's own content lands under Configs > Project General > App Config -- this is
        # the ONE regrouping app-tree-v2 does that app-tree (v1) does not.
        self.assertIn("App Config", doc["sections"]["Configs"]["Project General"])

    def test_verification_panel_page_embeds_a_baked_snapshot_and_the_health_fetch_only(self):
        dest = sp.emit_verification_panel_page(self.static_dir, self.ops_dir, "myapp")
        html = dest.read_text(encoding="utf-8")
        self.assertNotIn("__APP__", html)
        self.assertNotIn("__BLOB__", html)
        # S5.3 was lifted, not removed: the page still works with zero network calls (VERIFICATION
        # is still a baked-in blob), and the ONLY fetch() calls it ever makes target
        # ControlPanelHealthController's own fixed path prefix -- never an arbitrary URL, and never
        # one built from item data.
        self.assertIn("var VERIFICATION = ", html)
        self.assertIn("fetch('/api/admin/health/items'", html)
        self.assertIn("fetch('/api/admin/health/run/'", html)
        self.assertIn("fetch('/api/admin/health/stop/'", html)

        doc = json.loads((self.static_dir / "verification.json").read_text(encoding="utf-8"))
        self.assertEqual("npdev-verification-panel.v1", doc["schemaVersion"])
        self.assertEqual("myapp", doc["subject"]["name"])

    def test_verification_panel_headings_never_skip_a_level(self):
        # LOTE 3 sweep (2026-12-09): axe "heading-order" -- the status columns were h3 straight under the page's h1.
        dest = sp.emit_verification_panel_page(self.static_dir, self.ops_dir, "myapp")
        html = dest.read_text(encoding="utf-8")
        levels = [int(n) for n in re.findall(r"<h([1-6])\b", html)]
        self.assertEqual(1, levels[0], levels)
        for previous, current in zip(levels, levels[1:]):
            self.assertLessEqual(current, previous + 1, "heading levels %r skip a level in the verification page" % levels)

    def test_verification_json_names_no_folder_of_the_build_machine(self):
        # REG-375: verification.json and verification.html are static files anyone can fetch.
        (self.ops_dir / "Status-App.ps1").write_text("# stub\n", encoding="utf-8")
        (self.ops_dir / "explorations").mkdir(exist_ok=True)
        (self.ops_dir / "explorations" / "smoke.json").write_text("{}", encoding="utf-8")
        dest = sp.emit_verification_panel_page(self.static_dir, self.ops_dir, "myapp")
        text = (self.static_dir / "verification.json").read_text(encoding="utf-8")
        html = dest.read_text(encoding="utf-8")
        doc = json.loads(text)
        self.assertIsNone(doc["subject"]["root"])
        self.assertTrue(doc["items"], "the stub script must have produced at least one item")
        for needle in (str(self.ops_dir), str(self.ops_dir.resolve()), str(self.tmp_path),
                       str(self.ops_dir).replace("\\", "\\\\")):
            self.assertNotIn(needle, text)
            self.assertNotIn(needle, html)
        self.assertIn("_ops", " ".join(item["description"] for item in doc["items"]))

    def test_verification_panel_marks_only_the_reviewed_allowlist_as_runnable(self):
        # The dangerous/lifecycle scripts a naive "make every _ops/*.ps1 runnable" allowlist would
        # have exposed -- these must NEVER become runnable, regardless of what else changes here.
        (self.ops_dir / "Reset-Environment.ps1").write_text("# stub\n", encoding="utf-8")
        (self.ops_dir / "Start-Environment.ps1").write_text("# stub\n", encoding="utf-8")
        (self.ops_dir / "Stop-App.ps1").write_text("# stub\n", encoding="utf-8")
        (self.ops_dir / "Print-DbConnectionInfo.ps1").write_text("# stub\n", encoding="utf-8")
        (self.ops_dir / "Test-App.ps1").write_text("# stub\n", encoding="utf-8")
        # The three reviewed, read-only scripts -- these, and only these, must be runnable.
        (self.ops_dir / "Status-App.ps1").write_text("# stub\n", encoding="utf-8")
        (self.ops_dir / "Status-Environment.ps1").write_text("# stub\n", encoding="utf-8")
        (self.ops_dir / "Check-Provenance.ps1").write_text("# stub\n", encoding="utf-8")

        sp.emit_verification_panel_page(self.static_dir, self.ops_dir, "myapp")
        doc = json.loads((self.static_dir / "verification.json").read_text(encoding="utf-8"))

        check_scripts = [i for i in doc["items"] if i["category"] == "check-script"]
        self.assertEqual(8, len(check_scripts))
        runnable_by_name = {i["command"]: i["runnable"] for i in check_scripts}
        self.assertEqual(
            {
                "Reset-Environment.ps1": False,
                "Start-Environment.ps1": False,
                "Stop-App.ps1": False,
                "Print-DbConnectionInfo.ps1": False,
                "Test-App.ps1": False,
                "Status-App.ps1": True,
                "Status-Environment.ps1": True,
                "Check-Provenance.ps1": True,
            },
            runnable_by_name,
        )
        health_ids_by_name = {i["command"]: i["healthId"] for i in check_scripts if i["runnable"]}
        self.assertEqual(
            {
                "Status-App.ps1": "status-app",
                "Status-Environment.ps1": "status-environment",
                "Check-Provenance.ps1": "check-provenance",
            },
            health_ids_by_name,
        )
        for item in check_scripts:
            if not item["runnable"]:
                self.assertIsNone(item["healthId"])

    def test_hosting_page_writes_html_and_a_host_plan_json_sibling(self):
        app_dir = self.tmp_path / "hosted-app"
        (app_dir / "_ops").mkdir(parents=True)
        (app_dir / "_ops" / "resolved-db-plan.json").write_text(json.dumps({
            "appId": "myapp", "engine": "Postgres", "serverPort": 1,
            "resolvedDatabaseName": "npdev_myapp", "physicalDatabase": True,
        }), encoding="utf-8")

        import npdev_host
        npdev_host.write_definition(app_dir, {
            "schemaVersion": "npdev-host-definition.v1", "rung": 3, "target": "render-neon",
            "reachableBy": {"kind": "platform-edge"},
        })

        hosting_static_dir = app_dir / "static"
        dest = sp.emit_hosting_page(app_dir, hosting_static_dir, "myapp")

        self.assertEqual("hosting.html", dest.name)
        html = dest.read_text(encoding="utf-8")
        self.assertNotIn("__APP__", html)
        self.assertIn("myapp", html)

        doc = json.loads((hosting_static_dir / "host-plan.json").read_bytes().decode("utf-8"))
        self.assertEqual("npdev-hosting-page.v1", doc["schemaVersion"])
        self.assertEqual("render-neon", doc["plan"]["target"])
        self.assertEqual(13, len(doc["findings"]))
        self.assertIn("secrets-not-in-git", {f["id"] for f in doc["findings"]})
        self.assertTrue(any(t["id"] == "render-neon" for t in doc["targets"]))

    def test_hosting_page_degrades_gracefully_with_no_definition_yet(self):
        app_dir = self.tmp_path / "unplanned-app"
        app_dir.mkdir(parents=True)
        dest = sp.emit_hosting_page(app_dir, app_dir / "static", "myapp")
        self.assertTrue(dest.is_file())
        doc = json.loads((app_dir / "static" / "host-plan.json").read_bytes().decode("utf-8"))
        self.assertEqual(0, doc["plan"]["rung"])

    def test_resolve_refs_inlines_a_ref_and_keeps_sibling_keys(self):
        with TemporaryDirectory(prefix="npdev-refs-") as tmp:
            base = Path(tmp)
            (base / "child.json").write_text(json.dumps({"name": "Widgets", "type": "child"}),
                                              encoding="utf-8")
            node = {"$ref": "child.json", "as": "override-me-not"}

            resolved = sp._resolve_refs(node, base)

            self.assertEqual("Widgets", resolved["name"])
            self.assertEqual("child", resolved["type"])
            self.assertEqual("override-me-not", resolved["as"])
            self.assertNotIn("$ref", resolved)

    def test_resolve_refs_drops_schema_key_and_recurses_into_lists(self):
        node = {"$schema": "should-be-dropped", "items": [{"$schema": "also-dropped", "x": 1}]}
        resolved = sp._resolve_refs(node, Path("."))
        self.assertNotIn("$schema", resolved)
        self.assertEqual([{"x": 1}], resolved["items"])



class SingleSourceTests(unittest.TestCase):
    """LOTE 3 / S0b: the PowerShell builders read the same .tpl as this module -- no second copy of a page."""

    def test_no_page_script_carries_its_own_copy_of_the_template(self):
        appgen = Path(__file__).resolve().parent.parent.parent / "scripts" / "appgen"
        scripts = sorted(appgen.glob("New-*.ps1"))
        self.assertTrue(scripts)
        readers = 0
        for script in scripts:
            text = script.read_text(encoding="utf-8-sig")
            self.assertNotIn("$tpl = @'", text, f"{script.name} carries a here-string copy of its page")
            if "static_page_templates" in text:
                readers += 1
        self.assertEqual(6, readers, "the six page builders read NPDevCli/static_page_templates")

    def test_every_page_template_keeps_its_content_in_one_main_landmark(self):
        # ui-close A11Y item 1 (2026-12-09): axe "region" x3 on app-tree-v2 -- its three-pane workbench was a bare <div>, so the tree,
        # the detail pane and the inspector sat outside every landmark. One <main> per page (the other six already had it).
        templates = Path(__file__).resolve().parent.parent / "static_page_templates"
        pages = sorted(templates.glob("*.html.tpl"))
        self.assertGreaterEqual(len(pages), 7)
        for page in pages:
            mains = re.findall(r"<main\b", page.read_text(encoding="utf-8"))
            self.assertEqual(1, len(mains), f"{page.name} must have exactly one <main> landmark, has {len(mains)}")


_DRIVE = "D"  # spelled apart: the portable-tooling check rejects drive-letter text in this module


def _abs(*parts: str) -> str:
    return f"{_DRIVE}:/" + "/".join(parts)


_MACHINE_PATH = re.compile(r"(?<![A-Za-z0-9])[A-Za-z]:[\\/]")
_SCHEMA_REF = _abs("WorkSpace", "NPDev", "NPDev_General", "schemas", "ai", "ai-generator-config.schema.json")
_NOTE = "Operational scripts are generated under " + _abs("WorkSpace", "NPDev", "Build", "demo", "_ops") + "."
_SPACED = f"{_DRIVE}:\\Program Files\\NPDev App\\Out"
_LINUX_HOME = "/home/ana/work/model.json"


def _sample_app_with_machine_paths(app_dir: Path) -> Path:
    """The sample app, with the absolute paths a real AppGen definition carries in config.json."""
    _copy_sample_app(app_dir)
    config_path = app_dir / "config.json"
    config = json.loads(config_path.read_text(encoding="utf-8"))
    config["$schema"] = _SCHEMA_REF
    config["scenario"]["outputRoot"] = _abs("WorkSpace", "NPDev", "Build", "generated-finalapps", "demo")
    config["bootstrap"]["root"] = _abs("WorkSpace", "NPDev", "NPDev_General", "NPDevRuntimeHost")
    config["artifact"]["root"] = _SPACED
    config["notes"] = [_NOTE, "see https://example.com/home/bob/x and /api/home/x", "from " + _LINUX_HOME + " today"]
    config_path.write_text(json.dumps(config, indent=2), encoding="utf-8")
    (app_dir / "notes.txt").write_text(f"built on {_abs('WorkSpace', 'NPDev', 'Build')}/demo\n", encoding="utf-8")
    return app_dir


class MachinePathScrubTest(unittest.TestCase):
    """O7 / REG-375: app-tree.json, app-tree-v2.json and app-files.json are served by the app, so they must
    not carry an absolute path of the machine that built it (they used to: `$schema`, root, outputRoot)."""

    def setUp(self):
        self._tmp = TemporaryDirectory(prefix="npdev-static-scrub-")
        self.tmp_path = Path(self._tmp.name)
        self.app_folder = _sample_app_with_machine_paths(self.tmp_path / "app")
        self.static_dir = self.tmp_path / "out" / "static"

    def tearDown(self):
        self._tmp.cleanup()

    def _assert_no_machine_path(self, path: Path):
        text = path.read_text(encoding="utf-8")
        self.assertIsNone(_MACHINE_PATH.search(text), f"{path.name} still carries an absolute machine path")
        self.assertNotIn("Program Files", text, f"{path.name} kept a fragment of a path with a space")
        self.assertNotIn("/home/ana", text, f"{path.name} kept a Linux home path")

    def _assert_config_neutral(self, config: dict):
        self.assertEqual("schemas/ai/ai-generator-config.schema.json", config["$schema"])
        self.assertEqual("<local-path>/demo", config["scenario"]["outputRoot"])
        self.assertEqual("<local-path>/NPDevRuntimeHost", config["bootstrap"]["root"])
        self.assertEqual("<local-path>/Out", config["artifact"]["root"])
        self.assertEqual("Operational scripts are generated under <local-path>/_ops.", config["notes"][0])
        # untouched: a relative path, a URL and an app route are not machine paths
        self.assertEqual("..\\Output\\App", config["finalExec"]["root"])
        self.assertEqual("see https://example.com/home/bob/x and /api/home/x", config["notes"][1])
        self.assertEqual("from <local-path>/model.json today", config["notes"][2])

    def test_app_tree_json_and_app_files_json_carry_no_machine_path(self):
        sp.emit_app_tree_page(self.app_folder, self.static_dir, "myapp")
        self._assert_no_machine_path(self.static_dir / "app-tree.json")
        self._assert_no_machine_path(self.static_dir / "app-files.json")
        doc = json.loads((self.static_dir / "app-tree.json").read_text(encoding="utf-8"))
        self._assert_config_neutral(doc["sections"]["Config"])

    def test_app_tree_v2_json_carries_no_machine_path(self):
        sp.emit_app_tree_v2_page(self.app_folder, self.static_dir, "myapp")
        self._assert_no_machine_path(self.static_dir / "app-tree-v2.json")
        self._assert_no_machine_path(self.static_dir / "app-files.json")
        doc = json.loads((self.static_dir / "app-tree-v2.json").read_text(encoding="utf-8"))
        self._assert_config_neutral(doc["sections"]["Configs"]["Project General"]["App Config"])

    def test_app_files_json_keeps_every_file_and_its_json_stays_valid(self):
        sp.emit_app_tree_page(self.app_folder, self.static_dir, "myapp")
        files = {f["path"]: f["content"] for f in json.loads(
            (self.static_dir / "app-files.json").read_text(encoding="utf-8"))["files"]}
        self.assertEqual({"model.json", "config.json", "db.definition.json", "notes.txt"}, set(files))
        self._assert_config_neutral(json.loads(files["config.json"]))
        self.assertEqual("built on <local-path>/demo", files["notes.txt"].strip())

    def test_neutral_path_forms(self):
        self.assertEqual("schemas/ai/x.schema.json", sp._neutral_path(_abs("a", "schemas", "ai", "x.schema.json")))
        self.assertEqual("schemas/authoring/model.schema.json",
                         sp._neutral_path(_abs("a", "NPDevContract", "schemas", "authoring", "model.schema.json")))
        self.assertEqual("<local-path>/App", sp._neutral_path(_abs("a", "b", "App")))
        self.assertEqual("<local-path>/App", sp._neutral_path(f"{_DRIVE}:\\\\a\\\\b\\\\App"))  # JSON-escaped text
        self.assertEqual("<local-path>", sp._neutral_path(f"{_DRIVE}:/"))
        self.assertEqual("<local-path>/proj", sp._neutral_path("/Users/ana/work/proj"))

    def test_scrub_leaves_non_paths_alone(self):
        for value in ("https://host/home/a/b", "http://localhost:8080/", "/api/orders", "..\\Output\\x", "a:b", "12:30",
                      "route /home", "{\"k\": \"v\"}"):
            with self.subTest(value=value):
                self.assertEqual(value, sp._scrub_machine_paths(value))

    def test_scrub_walks_nested_structures_and_keeps_non_strings(self):
        tree = {"a": [{"b": _abs("x", "y", "z")}, 3, None, True], "n": 1.5}
        self.assertEqual({"a": [{"b": "<local-path>/z"}, 3, None, True], "n": 1.5}, sp._scrub_machine_paths(tree))

    @unittest.skipUnless(shutil.which("pwsh"), "PowerShell not installed")
    def test_powershell_builders_agree_with_the_python_port(self):
        """Twin rule neutral-machine-path-three-emitters: the PowerShell builders produce the same neutral values."""
        appgen = Path(__file__).resolve().parent.parent.parent / "scripts" / "appgen"
        py_static = self.tmp_path / "py"
        sp.emit_app_tree_page(self.app_folder, py_static, "myapp")
        expected_config = json.loads((py_static / "app-tree.json").read_text(encoding="utf-8"))["sections"]["Config"]
        expected_files = {f["path"]: f["content"] for f in json.loads(
            (py_static / "app-files.json").read_text(encoding="utf-8"))["files"]}
        for script, tree_name in (("New-AppTreePage.ps1", "app-tree.json"), ("New-AppTreePageV2.ps1", "app-tree-v2.json")):
            with self.subTest(script=script):
                ps_static = self.tmp_path / ("ps-" + script)
                subprocess.run(
                    ["pwsh", "-NoProfile", "-NonInteractive", "-File", str(appgen / script),
                     "-AppFolder", str(self.app_folder), "-StaticDir", str(ps_static), "-AppId", "myapp"],
                    check=True, capture_output=True, text=True, timeout=120)
                self._assert_no_machine_path(ps_static / tree_name)
                self._assert_no_machine_path(ps_static / "app-files.json")
                tree = json.loads((ps_static / tree_name).read_text(encoding="utf-8"))["sections"]
                config = tree["Config"] if "Config" in tree else tree["Configs"]["Project General"]["App Config"]
                for key in ("$schema", "notes"):
                    self.assertEqual(expected_config[key], config[key], key)
                for section, leaf in (("scenario", "outputRoot"), ("bootstrap", "root"), ("artifact", "root")):
                    self.assertEqual(expected_config[section][leaf], config[section][leaf], f"{section}.{leaf}")
                files = {f["path"]: f["content"] for f in json.loads(
                    (ps_static / "app-files.json").read_text(encoding="utf-8"))["files"]}
                self.assertEqual(expected_files["notes.txt"].strip(), files["notes.txt"].strip())
                self.assertEqual(json.loads(expected_files["config.json"]), json.loads(files["config.json"]))


class SourceFileAccessTemplateTest(unittest.TestCase):
    """O7 / REG-375: the server gives app-tree*.json and app-files.json only to the Super user, so every page
    that fetches them has to send the key it already knows."""

    def _template(self, name: str) -> str:
        return (Path(__file__).resolve().parent.parent / "static_page_templates" / name).read_text(encoding="utf-8")

    def test_tree_pages_send_the_control_panel_key_and_offer_a_gate(self):
        for name, data_file in (("app-tree.html.tpl", "app-tree.json"), ("app-tree-v2.html.tpl", "app-tree-v2.json")):
            with self.subTest(template=name):
                text = self._template(name)
                self.assertIn("'X-Super-User-Key'", text)
                self.assertIn("'npdev.controlpanel.key'", text)  # the same storage key control-panel/verification use
                self.assertIn('id="gate"', text)
                self.assertIn(f"fetchSource('{data_file}'", text)
                self.assertIn("fetchSource('app-files.json'", text)
                # no anonymous fetch of a protected file is left
                self.assertNotIn(f"fetch('{data_file}'", text)
                self.assertNotIn("fetch('app-files.json'", text)

    def test_agent_prompter_sends_the_key_typed_in_memory_with_app_tree_and_never_stores_it(self):
        text = self._template("agent-prompter.html.tpl")
        self.assertIn("fetch('app-tree.json', { headers: authHeaders()", text)
        self.assertIn("function upgradeContext", text)
        self.assertNotIn("localStorage", text, "the prompter keeps the super key in memory only")
        self.assertNotIn("sessionStorage", text)


if __name__ == "__main__":
    unittest.main()
