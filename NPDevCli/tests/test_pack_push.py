"""P5: `pack push` -- a pack from "My parts" into a clone of the public catalog, public only with an explicit confirmation.

Everything runs against a LOCAL bare repository standing in for the public one: no network, no credentials. The model
validator is a stub (fast); the publish gate (Gradle) is mocked where a test needs a verdict.

Run with: python -m unittest NPDevCli.tests.test_pack_push -v
"""
from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

import npdev_pack_push as pp  # noqa: E402
import npdev_relay_engine as engine  # noqa: E402

PACK = {"dslVersion": "3.0.0", "pack": "ratings", "version": "1.0.0", "namespace": "com.example.ratings",
        "description": "Star ratings.", "concepts": [{"name": "Rating", "fields": [
            {"name": "id", "type": "uuid", "id": True, "required": True}, {"name": "stars", "type": "integer", "min": 1, "max": 5}]}]}
PASSED = {"status": "passed", "diagnostics": []}
FAILED = {"status": "failed", "diagnostics": [{"severity": "error", "path": "/packs/0", "message": "type is not allowed"}]}


def git(cwd, *args):
    return subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@localhost", *args], cwd=cwd, capture_output=True, text=True, check=True).stdout


class PushCase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        root = Path(self.tmp.name)
        self.bare = root / "public.git"
        subprocess.run(["git", "init", "--bare", "-q", "-b", "main", str(self.bare)], check=True)
        self.clone = root / "npr"
        subprocess.run(["git", "clone", "-q", str(self.bare), str(self.clone)], check=True, capture_output=True)
        (self.clone / "README.md").write_text("catalog\n", encoding="utf-8")
        git(self.clone, "add", "README.md")
        git(self.clone, "commit", "-q", "-m", "init")
        git(self.clone, "push", "-q", "origin", "HEAD:main")
        self.part = root / "mine" / "ratings"
        self.part.mkdir(parents=True)
        self.write(PACK)
        self.cli = engine._cli_module()

    def write(self, pack):
        (self.part / "pack.json").write_text(json.dumps(pack, indent=2), encoding="utf-8")

    def run_push(self, validate=None, **kw):
        return pp.push(self.cli, pack_dir=self.part, npr_checkout=self.clone, validate=validate or (lambda *_: PASSED), **kw)

    def bare_tags(self):
        return git(self.bare, "tag").split()

    def clone_head(self):
        return git(self.clone, "rev-parse", "HEAD").strip()


class PushTests(PushCase):
    def test_a_dry_run_shows_what_would_become_public_and_touches_nothing(self):
        before = self.clone_head()
        result = self.run_push(dry_run=True)
        self.assertTrue(result["ok"] and result["dryRun"] and not result["committed"] and not result["pushed"])
        self.assertEqual(result["summary"]["files"], ["packs/ratings/pack.json", "catalog-index.json"])
        self.assertIn("Anyone on the internet", result["summary"]["public"])
        self.assertEqual(result["confirmWith"], "ratings@1.0.0")
        self.assertEqual(self.clone_head(), before)
        self.assertFalse((self.clone / "packs").exists())

    def test_without_a_confirmation_it_commits_locally_and_stops_before_the_push(self):
        result = self.run_push()
        self.assertTrue(result["ok"] and result["committed"] and not result["pushed"], result)
        self.assertIn("--confirm-public ratings@1.0.0", result["message"])
        self.assertTrue((self.clone / "packs" / "ratings" / "pack.json").is_file())
        self.assertIn("ratings-1.0.0", git(self.clone, "tag").split())
        self.assertEqual(self.bare_tags(), [])  # nothing reached the public repository

    def test_a_confirmation_for_another_part_or_version_is_refused_before_anything_is_written(self):
        before = self.clone_head()
        for wrong in ("ratings@2.0.0", "other@1.0.0", "ratings", ""):
            result = self.run_push(confirm_public=wrong)
            self.assertFalse(result["ok"])
            self.assertEqual(result["error"], "confirm-mismatch")
        self.assertEqual(self.clone_head(), before)
        self.assertFalse((self.clone / "packs").exists())
        self.assertEqual(self.bare_tags(), [])

    def test_a_needed_pack_that_cannot_be_read_is_named_instead_of_crashing(self):
        self.write({**PACK, "packs": [{"pack": "base", "version": "^1.0"}]})
        needed = self.part.parent / "base" / "pack.json"
        needed.parent.mkdir()
        for content, said in ((b'{"pack": "base",', "not valid JSON (line 1, column 17"), (b"[]", "not a JSON object"),
                              (b'{"pack": "base", "description": "\xe9"}', "not UTF-8 text")):
            needed.write_bytes(content)
            result = self.run_push(dry_run=True, validate=lambda *_: self.fail("the validator was asked"))
            self.assertFalse(result["ok"])
            self.assertEqual(1, len(result["problems"]), result)
            self.assertIn(str(needed.resolve()), result["problems"][0])
            self.assertIn(said, result["problems"][0])

    def test_the_right_confirmation_pushes_the_commit_and_the_tag(self):
        result = self.run_push(confirm_public="ratings@1.0.0")
        self.assertTrue(result["ok"] and result["pushed"], result)
        self.assertEqual(self.bare_tags(), ["ratings-1.0.0"])
        self.assertEqual(git(self.bare, "rev-parse", "main").strip(), self.clone_head())
        index = json.loads(git(self.bare, "show", "main:catalog-index.json"))
        self.assertIn("ratings", json.dumps(index))

    def test_a_confirmation_after_the_local_commit_still_pushes_it(self):
        self.run_push()  # first call: local commit only
        again = self.run_push(confirm_public="ratings@1.0.0")
        self.assertTrue(again["ok"] and again["pushed"], again)
        self.assertEqual(self.bare_tags(), ["ratings-1.0.0"])

    def test_a_push_that_fails_says_nothing_was_published(self):
        git(self.clone, "remote", "set-url", "origin", str(self.bare.parent / "gone.git"))
        result = self.run_push(confirm_public="ratings@1.0.0")
        self.assertFalse(result["ok"])
        self.assertEqual(result["error"], "push-failed")
        self.assertIn("Nothing was published", result["message"])

    def test_when_the_catalog_refuses_the_tag_the_commit_does_not_go_either(self):
        hook = self.bare / "hooks" / "update"   # the server says no to tags only, as a tag protection rule does
        hook.write_bytes(b'#!/bin/sh\ncase "$1" in refs/tags/*) echo "tags are protected" >&2; exit 1;; esac\n')
        hook.chmod(0o755)
        before = git(self.bare, "rev-parse", "main")
        result = self.run_push(confirm_public="ratings@1.0.0")
        self.assertEqual((result["ok"], result["pushed"], result["error"]), (False, False, "push-failed"))
        self.assertIn("Nothing was published", result["message"])
        self.assertEqual(self.bare_tags(), [])
        self.assertEqual(git(self.bare, "rev-parse", "main"), before)   # ... and the message is true
        hook.unlink()
        self.assertTrue(self.run_push(confirm_public="ratings@1.0.0")["pushed"])   # the same command publishes once the rule is gone
        self.assertEqual(self.bare_tags(), ["ratings-1.0.0"])

    def test_a_published_version_cannot_be_changed(self):
        self.run_push(confirm_public="ratings@1.0.0")
        self.write({**PACK, "description": "changed after publishing"})
        result = self.run_push(confirm_public="ratings@1.0.0")
        self.assertFalse(result["ok"])
        self.assertEqual(result["error"], "immutable-version")

    def test_a_version_bump_smaller_than_the_change_is_refused(self):
        self.run_push(confirm_public="ratings@1.0.0")
        self.write({**PACK, "version": "1.0.1"})
        report = {"allowed": False, "message": "ADDITIVE change needs a minor version bump"}

        def gate(args):
            Path(args.out).write_text(json.dumps(report), encoding="utf-8")
            return 2

        with mock.patch.object(self.cli, "run_pack_publish", side_effect=gate):
            result = self.run_push(confirm_public="ratings@1.0.1")
        self.assertFalse(result["ok"])
        self.assertIn("minor version bump", " ".join(result["problems"]))
        self.assertEqual(self.bare_tags(), ["ratings-1.0.0"])

    def test_a_secret_or_a_binding_or_a_part_that_does_not_compose_is_refused(self):
        self.write({**PACK, "description": "Authorization: Bearer abcdefghijklmnopqrstuvwxyz0123456789"})
        self.assertIn("secret", " ".join(self.run_push()["problems"]))
        self.write({**PACK, "bindings": [{"capability": "x", "adapter": "y"}]})
        self.assertIn("bindings", " ".join(self.run_push()["problems"]))
        self.write(PACK)
        failed = self.run_push(validate=lambda *_: FAILED)
        self.assertFalse(failed["ok"])
        self.assertIn("type is not allowed", " ".join(failed["problems"]))
        self.assertFalse((self.clone / "packs").exists())

    def test_a_check_that_could_not_run_never_lets_a_part_through(self):
        result = self.run_push(validate=lambda *_: None, confirm_public="ratings@1.0.0")
        self.assertFalse(result["ok"])
        self.assertIn("could not check", " ".join(result["problems"]))
        self.assertEqual(self.bare_tags(), [])

    def test_a_folder_that_is_not_a_clone_of_the_catalog_is_refused(self):
        result = pp.push(self.cli, pack_dir=self.part, npr_checkout=self.part.parent, validate=lambda *_: PASSED)
        self.assertEqual(result["error"], "not-a-catalog-clone")

    def test_the_command_line_reaches_it(self):
        out = subprocess.run([sys.executable, str(HERE.parent / "npdev_cli.py"), "pack", "push", "--pack-dir", str(self.part),
                              "--npr-checkout", str(self.clone), "--dry-run", "--json"], capture_output=True, text=True)
        self.assertIn(out.returncode, (0, 2), out.stderr[-400:])
        document = json.loads(out.stdout)
        self.assertEqual(document["packId"] if "packId" in document else "ratings", "ratings")
        self.assertFalse(document["pushed"])


if __name__ == "__main__":
    unittest.main()


class ProbeStagingTests(unittest.TestCase):
    """The publish probe must be able to compose a pack that depends on other packs and that names roles/capabilities/scopes."""

    def test_the_probe_carries_dependencies_a_lock_role_bindings_capabilities_and_scopes(self):
        import npdev_relay_pack as relay_pack

        with tempfile.TemporaryDirectory() as tmp:
            parent = Path(tmp) / "mine"
            for pid, body in (("base", {"pack": "base", "version": "1.2.0"}),
                              ("top", {"pack": "top", "version": "2.0.0", "packs": [{"pack": "base", "version": "^1.0"}],
                                       "requires": {"capabilities": ["sendMail"]},
                                       "properties": [{"key": "top.on", "settableAt": ["tenant"]}],
                                       "access": "$user.roles.contains(role('boss'))"})):
                (parent / pid).mkdir(parents=True)
                (parent / pid / "pack.json").write_text(json.dumps(body), encoding="utf-8")
            top = json.loads((parent / "top" / "pack.json").read_text(encoding="utf-8"))
            folder = Path(tmp) / "probe"
            model_path = relay_pack.stage_probe(folder, "top", json.dumps(top), relay_pack.probe_model("top", top), siblings=parent)
            model = json.loads(model_path.read_text(encoding="utf-8"))
            self.assertTrue((folder / "packs" / "base" / "pack.json").is_file())
            lock = json.loads((folder / "npdev.lock").read_text(encoding="utf-8"))
            self.assertEqual(sorted(lock["packs"]), ["base", "top"])
            self.assertTrue(lock["packs"]["base"]["digest"].startswith("sha256:"))
            self.assertEqual(model["provides"]["capabilities"], ["sendMail"])
            self.assertEqual(model["provides"]["roleBindings"], {"boss": "PROBE_BOSS"})
            self.assertEqual(model["propertyScopes"], [{"name": "tenant"}])

    def test_the_probes_own_concept_is_opened_so_a_pack_with_roles_is_not_refused_for_it(self):
        # Found on the owner's real round (REG-334, 2026-11-20): a pack declaring roles was answered with "Concept Probe has no
        # read/write rule and roles exist" -- a problem in the relay's own probe, which no chat AI can fix.
        import npdev_relay_pack as relay_pack

        probe = next(c for c in relay_pack.probe_model("solo")["concepts"] if c["name"] == "Probe")
        self.assertEqual(probe["access"], {"read": "true", "write": "true"})

    def test_the_probe_imports_the_pack_under_its_own_id_so_qualified_references_resolve(self):
        # REG-370: 13 of the first 21 public packs were refused ("reference target not found: properties::Property") because the
        # probe imported them as "probe"; the workshop's consumer and `npdev pack add` use the pack id as the alias.
        import npdev_relay_pack as relay_pack

        self.assertEqual(relay_pack.probe_model("rentals")["packs"], [{"$ref": "packs/rentals/pack.json", "as": "rentals"}])

    def test_what_a_dependency_requires_of_the_application_is_supplied_too(self):
        # REG-370: marketplace -> ecommerce -> payments -> pix-charge requires a capability only the DEPENDENCY names; the probe
        # supplied just the pack's own, so the application was refused for something every real consumer provides.
        import npdev_relay_pack as relay_pack

        with tempfile.TemporaryDirectory() as tmp:
            parent = Path(tmp) / "mine"
            bodies = {"pay": {"pack": "pay", "version": "1.0.0", "requires": {"capabilities": ["pixProvider"]},
                              "properties": [{"key": "pay.on", "settableAt": ["tenant", "user"]}]},
                      "shop": {"pack": "shop", "version": "1.0.0", "packs": [{"pack": "pay", "version": "^1.0"}],
                               "requires": {"capabilities": ["sendMail"]}, "properties": [{"key": "shop.on", "settableAt": ["tenant"]}]},
                      "top": {"pack": "top", "version": "1.0.0", "packs": [{"pack": "shop", "version": "^1.0"}]}}
            for pid, body in bodies.items():
                (parent / pid).mkdir(parents=True)
                (parent / pid / "pack.json").write_text(json.dumps(body), encoding="utf-8")
            folder = Path(tmp) / "probe"
            top = bodies["top"]
            model = json.loads(relay_pack.stage_probe(folder, "top", json.dumps(top), relay_pack.probe_model("top", top), siblings=parent)
                               .read_text(encoding="utf-8"))
            self.assertEqual(sorted(model["provides"]["capabilities"]), ["pixProvider", "sendMail"])
            self.assertEqual(sorted(s["name"] for s in model["propertyScopes"]), ["tenant", "user"])

    def test_a_pack_with_no_dependencies_gets_the_plain_probe_and_no_lock(self):
        import npdev_relay_pack as relay_pack

        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp) / "probe"
            relay_pack.stage_probe(folder, "solo", json.dumps({"pack": "solo", "version": "1.0.0"}), relay_pack.probe_model("solo"))
            self.assertFalse((folder / "npdev.lock").exists())
