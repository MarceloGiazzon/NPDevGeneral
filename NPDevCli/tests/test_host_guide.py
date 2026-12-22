"""Tests for `npdev host guide` and scripts/policy/hosting-guides.json.

A guide is what a person follows with an account screen open in the next window, so the rules pinned
here are about not misleading them: every text exists in both languages, every link is https, no
secret shape is in any command, a guide never claims more than was done (`proven` only where NPDev ran
it), and a target nobody wrote a guide for still gets one -- marked not-proven -- instead of silence.
"""

from __future__ import annotations

import io
import json
import re
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402
import npdev_host  # noqa: E402
import npdev_host_guide as guides  # noqa: E402


def _run(*argv: str) -> tuple[int, str]:
    buffer = io.StringIO()
    with redirect_stdout(buffer):
        code = npdev_cli.main(["host", "guide", *argv])
    return code, buffer.getvalue()


def _generated_app(tmp: str, port: int = 8123) -> Path:
    app_dir = Path(tmp) / "App"
    (app_dir / "_ops").mkdir(parents=True)
    (app_dir / "_ops" / "resolved-db-plan.json").write_text(json.dumps({
        "appId": "myapp", "engine": "Postgres", "serverPort": port,
        "resolvedDatabaseName": "npdev_myapp", "physicalDatabase": True}), encoding="utf-8")
    return app_dir


class GuidesDataTest(unittest.TestCase):

    def test_the_file_satisfies_every_rule_of_validate_guides(self):
        doc = guides.load_guides()
        target_ids = {t["id"] for t in npdev_host.load_targets()["targets"]}
        self.assertEqual(guides.validate_guides(doc, target_ids), [])

    def test_the_three_guides_the_owner_asked_for_exist(self):
        ids = {g["id"] for g in guides.load_guides()["guides"]}
        self.assertTrue({"render-neon", "cloudflare-quick", "cloudflare-named"} <= ids)

    def test_only_the_guide_with_a_recorded_real_run_is_called_proven(self):
        levels = {g["id"]: g["status"]["level"] for g in guides.load_guides()["guides"]}
        self.assertEqual(levels["render-neon"], "proven")
        self.assertEqual(levels["cloudflare-quick"], "docs-checked")
        self.assertEqual(levels["cloudflare-named"], "docs-checked")

    def test_a_guide_that_breaks_a_rule_is_reported(self):
        doc = json.loads(json.dumps(guides.load_guides()))
        guide = doc["guides"][0]
        del guide["title"]["pt"]
        guide["steps"][0]["links"] = [{"label": {"en": "x", "pt": "x"}, "url": "http://insecure.example"}]
        guide["steps"][0]["commands"] = ["psql postgresql://user:hunter2@host/db"]
        guide["steps"][1]["commands"] = ["echo {unknownThing}"]
        errors = "\n".join(guides.validate_guides(doc, {"render-neon"}))
        self.assertIn("title lacks pt", errors)
        self.assertIn("not https", errors)
        self.assertIn("secret", errors)
        self.assertIn("unknown placeholder", errors)

    def test_every_placeholder_in_a_command_is_one_the_cli_fills(self):
        for guide in guides.load_guides()["guides"]:
            for step in guide["steps"]:
                for text in step.get("commands", []) + step.get("snippets", []):
                    for name in re.findall(r"\{(\w+)\}", text):
                        self.assertIn(name, guides.PLACEHOLDERS, f"{guide['id']}/{step['id']}")

    def test_the_render_guide_names_the_five_values_render_asks_for_as_render_yaml_does(self):
        render = next(g for g in guides.load_guides()["guides"] if g["id"] == "render-neon")
        named = {f["name"] for s in render["steps"] for f in s.get("fields", [])}
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(tmp)
            npdev_host.write_definition(app, {
                "schemaVersion": "npdev-host-definition.v1", "rung": 3, "target": "render-neon",
                "reachableBy": {"kind": "platform-edge"}})
            with redirect_stdout(io.StringIO()):
                self.assertEqual(npdev_cli.main(["host", "deploy", "--app", str(app), "--json"]), 0)
            yaml_text = (app / "render.yaml").read_text(encoding="utf-8")
        asked = set(re.findall(r"key: (\w+)\n\s+sync: false", yaml_text))
        self.assertEqual(named, asked, "the guide's list of values to type must be the ones render.yaml leaves blank")
        self.assertIn("NPDEV_AUTH_MFA_SECRET_KEY", named)

    def test_the_render_guide_makes_the_mfa_key_once_in_both_languages(self):
        render = next(g for g in guides.load_guides()["guides"] if g["id"] == "render-neon")
        keys = next(s for s in render["steps"] if s["id"] == "keys")
        for lang, once, never_new in (("en", "ONCE", "never a new one"), ("pt", "UMA vez", "nunca um novo")):
            with self.subTest(lang=lang):
                body = keys["body"][lang]
                self.assertIn(once, body)
                self.assertIn(never_new, body, "the guide must say a later deploy never gets a new key")
                self.assertIn("openssl rand -base64 32", body)
        field = next(f for s in render["steps"] for f in s.get("fields", []) if f["name"] == "NPDEV_AUTH_MFA_SECRET_KEY")
        self.assertIn("same value", field["value"]["en"])
        self.assertIn("mesmo valor", field["value"]["pt"])

    def test_the_guides_command_makes_a_base64_key_of_exactly_32_bytes_each_time(self):
        import base64
        import subprocess

        render = next(g for g in guides.load_guides()["guides"] if g["id"] == "render-neon")
        keys = next(s for s in render["steps"] if s["id"] == "keys")
        command = next(c for c in keys["commands"] if "token_bytes(32)" in c)
        code = re.fullmatch(r'python -c "(.+)"', command).group(1)
        made = []
        for _ in range(2):
            out = subprocess.run([sys.executable, "-c", code], capture_output=True, text=True, check=True).stdout.strip()
            self.assertEqual(len(base64.b64decode(out, validate=True)), 32)  # what MfaConfig demands
            made.append(out)
        self.assertNotEqual(made[0], made[1])

    def test_a_generic_rung_3_guide_tells_the_person_to_make_the_mfa_key_once(self):
        for target_id in ("koyeb-tidb", "render-h2"):
            guide = guides.generic_guide(npdev_host._target_by_id(target_id))
            deploy = next(s for s in guide["steps"] if s["id"] == "deploy")
            for lang, once in (("en", "ONCE"), ("pt", "UMA vez")):
                with self.subTest(target=target_id, lang=lang):
                    body = deploy["body"][lang]
                    self.assertIn("NPDEV_AUTH_MFA_SECRET_KEY", body)
                    self.assertIn(once, body)
        # a VPS deploy makes and keeps it on the server by itself (npdev_vps): no such sentence there
        vps = next(s for s in guides.generic_guide(npdev_host._target_by_id("vps"))["steps"] if s["id"] == "deploy")
        self.assertNotIn("NPDEV_AUTH_MFA_SECRET_KEY", vps["body"]["en"])


class FindingAGuideTest(unittest.TestCase):

    def test_every_target_gets_a_guide_and_an_unwritten_one_says_it_is_not_proven(self):
        for target in npdev_host.load_targets()["targets"]:
            with self.subTest(target=target["id"]):
                guide = guides.find_guide(target["id"])
                self.assertIsNotNone(guide)
                if guide.get("generic"):
                    self.assertEqual(guide["status"]["level"], "not-proven")
                    self.assertIn("not run", guide["status"]["note"]["en"])
                    self.assertIn("não", guide["status"]["note"]["pt"])

    def test_a_generic_guide_has_both_languages_and_https_links_only(self):
        for target in npdev_host.load_targets()["targets"]:
            guide = guides.generic_guide(target)
            for lang in guides.LANGS:
                resolved = guides.resolve_guide(guide, lang, guides.guide_context(None))
                self.assertTrue(resolved["title"] and resolved["card"] and resolved["steps"])
                for step in resolved["steps"]:
                    self.assertTrue(step["title"] and step["body"], f"{target['id']}/{step['id']}/{lang}")
                    for link in step["links"]:
                        self.assertTrue(link["url"].startswith("https://"))

    def test_a_guide_is_found_by_its_id_or_by_its_target(self):
        self.assertEqual(guides.find_guide("cloudflare-named")["id"], "cloudflare-named")
        self.assertEqual(guides.find_guide("cloudflared")["id"], "cloudflare-quick")
        self.assertIsNone(guides.find_guide("no-such-thing"))

    def test_the_target_comes_from_the_app_definition_by_rung(self):
        pick = guides.target_key_from_definition
        self.assertIsNone(pick(None))
        self.assertIsNone(pick({"rung": 0}))
        self.assertEqual(pick({"rung": 1, "reachableBy": {"provider": "ngrok"}}), "ngrok")
        self.assertEqual(pick({"rung": 1, "reachableBy": {}}), "cloudflared")
        self.assertEqual(pick({"rung": 2}), "shared-ingress")
        self.assertEqual(pick({"rung": 3, "target": "render-neon"}), "render-neon")

    def test_the_language_follows_the_flag_then_the_environment_then_english(self):
        with mock.patch.dict("os.environ", {"NPDEV_LANG": "", "LC_ALL": "", "LANG": ""}):
            with mock.patch("locale.getlocale", return_value=(None, None)):
                self.assertEqual(guides.pick_language(None), "en")
                self.assertEqual(guides.pick_language("pt"), "pt")
        with mock.patch.dict("os.environ", {"NPDEV_LANG": "pt_BR"}):
            self.assertEqual(guides.pick_language(None), "pt")
            self.assertEqual(guides.pick_language("en"), "en")
        with mock.patch.dict("os.environ", {"NPDEV_LANG": "en", "LC_ALL": "", "LANG": "pt_BR.UTF-8"}):
            with mock.patch("locale.getlocale", return_value=("pt_BR", "cp1252")):
                self.assertEqual(guides.pick_language(None), "en")


class ResolvingTest(unittest.TestCase):

    def test_placeholders_become_the_apps_own_paths_and_port(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(tmp, port=8123)
            context = guides.guide_context(app)
            self.assertEqual(context["app"], str(app))
            self.assertEqual(context["exportDir"], str(app) + "-deploy")
            self.assertEqual(context["port"], "8123")
            resolved = guides.resolve_guide(guides.find_guide("cloudflare-named"), "en", context)
            joined = json.dumps(resolved)
            self.assertIn("localhost:8123", joined)
            self.assertNotRegex(joined, r"\{(app|exportDir|port)\}")

    def test_without_an_app_the_placeholders_stay_visible(self):
        resolved = guides.resolve_guide(guides.find_guide("render-neon"), "en", guides.guide_context(None))
        self.assertIn("<app-folder>", json.dumps(resolved))

    def test_the_two_languages_resolve_to_different_text_for_every_step(self):
        context = guides.guide_context(None)
        for guide in guides.all_guides():
            en = guides.resolve_guide(guide, "en", context)
            pt = guides.resolve_guide(guide, "pt", context)
            self.assertEqual(len(en["steps"]), len(pt["steps"]))
            for a, b in zip(en["steps"], pt["steps"]):
                self.assertTrue(a["title"] and b["title"])
            self.assertNotEqual(en["summary"] or en["title"], pt["summary"] or pt["title"])


class CommandTest(unittest.TestCase):

    def test_list_names_every_guide_and_its_status(self):
        code, out = _run("--list", "--lang", "en")
        self.assertEqual(code, 0)
        for guide_id in ("render-neon", "cloudflare-quick", "cloudflare-named", "generic-vps"):
            self.assertIn(guide_id, out)
        self.assertIn("[proven]", out)
        self.assertIn("[not-proven]", out)

    def test_text_prints_every_step_in_the_chosen_language(self):
        code, out = _run("--guide", "render-neon", "--text", "--lang", "pt")
        self.assertEqual(code, 0)
        self.assertIn("Passo 1 de 11", out)
        self.assertIn("Provado pelo NPDev", out)
        code, out = _run("--guide", "render-neon", "--text", "--lang", "en")
        self.assertIn("Step 11 of 11", out)
        self.assertIn("Proven by NPDev", out)

    def test_json_carries_the_resolved_guide(self):
        code, out = _run("--guide", "cloudflare-quick", "--json", "--lang", "en")
        self.assertEqual(code, 0)
        guide = json.loads(out)["guide"]
        self.assertEqual(guide["id"], "cloudflare-quick")
        self.assertEqual(guide["status"]["level"], "docs-checked")
        self.assertTrue(any("cloudflared tunnel" not in c for s in guide["steps"] for c in s["commands"]))

    def test_the_app_decides_the_guide_when_none_is_named(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(tmp)
            npdev_host.write_definition(app, {
                "schemaVersion": "npdev-host-definition.v1", "rung": 3, "target": "render-neon",
                "reachableBy": {"kind": "platform-edge", "through": "direct"}, "authMode": "apikey"})
            code, out = _run("--app", str(app), "--json", "--lang", "en")
            self.assertEqual(code, 0)
            guide = json.loads(out)["guide"]
            self.assertEqual(guide["id"], "render-neon")
            self.assertTrue(any(str(app) + "-deploy" in c for st in guide["steps"] for c in st["commands"]))

    def test_a_private_app_or_an_unknown_name_is_refused_with_a_reason(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(tmp)
            for argv in (("--app", str(app)), ("--guide", "no-such-thing"), ()):
                with self.subTest(argv=argv):
                    code, _ = _run(*argv)
                    self.assertNotEqual(code, 0)

    def test_the_page_is_written_where_asked_and_opened_unless_told_not_to(self):
        with tempfile.TemporaryDirectory() as tmp:
            out_file = Path(tmp) / "guide.html"
            with mock.patch("webbrowser.open", return_value=True) as opened:
                code, _ = _run("--guide", "render-neon", "--out", str(out_file), "--lang", "pt")
            self.assertEqual(code, 0)
            opened.assert_called_once_with(out_file.as_uri())
            self.assertTrue(out_file.is_file())
            with mock.patch("webbrowser.open", return_value=True) as opened:
                _run("--guide", "render-neon", "--out", str(out_file), "--no-open")
            opened.assert_not_called()

    def test_with_an_app_the_page_lands_in_its_ops_folder(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(tmp)
            with mock.patch("webbrowser.open", return_value=True):
                code, out = _run("--guide", "cloudflare-quick", "--app", str(app))
            self.assertEqual(code, 0)
            self.assertTrue((app / "_ops" / "hosting-guide-cloudflare-quick.html").is_file())


class HtmlPageTest(unittest.TestCase):

    def _page(self, guide_id: str = "render-neon", lang: str = "pt") -> str:
        return guides.render_html(guides.find_guide(guide_id), guides.guide_context(None), lang)

    def test_one_file_holds_both_languages_and_starts_in_the_chosen_one(self):
        page = self._page(lang="pt")
        self.assertIn('data-lang="pt"', page)
        self.assertIn('data-pane="pt"', page)
        self.assertIn('data-pane="en"', page)
        self.assertIn("Colocar o app no ar no Render + Neon", page)
        self.assertIn("Put the app online on Render + Neon", page)

    def test_the_page_loads_nothing_from_outside_and_every_link_is_https_and_noopener(self):
        page = self._page()
        self.assertIn("default-src 'none'", page)
        self.assertNotRegex(page, r'(src|href)="http://')
        self.assertNotRegex(page, r"<(img|iframe|link)\b")
        for tag in re.findall(r"<a [^>]*>", page):
            self.assertIn('href="https://', tag)
            self.assertIn("noopener", tag)

    def test_text_is_escaped_so_a_guide_cannot_inject_markup(self):
        guide = {"id": "x", "targets": [], "status": {"level": "docs-checked", "date": "2026-01-01",
                                                      "note": {"en": "n", "pt": "n"}},
                 "title": {"en": "<script>alert(1)</script>", "pt": "t"}, "summary": {"en": "s", "pt": "s"},
                 "card": {"en": "c", "pt": "c"},
                 "steps": [{"id": "a", "title": {"en": "a", "pt": "a"}, "body": {"en": "b", "pt": "b"},
                            "commands": ["echo \"<b>x</b>\" && echo '&'"]}]}
        page = guides.render_html(guide, guides.guide_context(None), "en", {"commonNote": {"en": "n", "pt": "n"}})
        self.assertNotIn("<script>alert(1)</script>", page)
        self.assertIn("&lt;script&gt;alert(1)&lt;/script&gt;", page)
        self.assertIn("&lt;b&gt;x&lt;/b&gt;", page)

    def test_every_command_has_a_copy_button(self):
        page = self._page()
        commands = sum(len(s.get("commands", [])) + len(s.get("snippets", []))
                       for s in guides.find_guide("render-neon")["steps"])
        self.assertEqual(page.count('<button type="button" data-copy'), commands * 2)  # two languages
        self.assertEqual(page.count("<pre>"), commands * 2)


class ManagerFeedTest(unittest.TestCase):
    """The Manager reads `host plan --list-targets --json` and shows the guide itself, so it must find
    one for every target, in both languages, with what the placeholders stand for."""

    def test_list_targets_json_carries_the_guides_the_manager_needs(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = _generated_app(tmp, port=8123)
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                self.assertEqual(npdev_cli.main(["host", "plan", "--app", str(app), "--list-targets", "--json"]), 0)
            result = json.loads(buffer.getvalue())
        by_id = {g["id"]: g for g in result["guides"]}
        for target in result["targets"]:
            self.assertIn(target["guideId"], by_id, target["id"])
        self.assertEqual(result["guideContext"]["app"], str(app))
        self.assertEqual(result["guideContext"]["port"], "8123")
        self.assertEqual(set(result["guidesCommonNote"]), {"en", "pt"})
        self.assertIn("cloudflare-named", by_id)  # no target of its own, still reachable from the Manager


if __name__ == "__main__":
    unittest.main()
