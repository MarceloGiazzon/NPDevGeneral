"""P3: what the Manager's "Ready-made parts" screen asks of the CLI (npdev_pack_manage). No Gradle, no network.

Run with: python -m unittest NPDevCli.tests.test_pack_manage -v
"""
from __future__ import annotations

import argparse
import contextlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402
import npdev_pack_manage as manage  # noqa: E402

BEFORE = '{"packs": []}\n'
AFTER = '{"packs": [{"from": "x"}]}\n'


class FakeCli:
    """Just enough of npdev_cli for `change`: a runner that edits the files like the real one, and a validator."""
    CliError = npdev_cli.CliError

    def __init__(self, folder: Path, raises=None, code=0, valid=True, lines=()):
        self.folder, self.raises, self.code, self.valid, self.lines = folder, raises, code, valid, lines

    def _runner(self, args):
        (self.folder / "model.json").write_text(AFTER, encoding="utf-8")
        (self.folder / "npdev.lock").write_text("NEW LOCK", encoding="utf-8")
        print("added pack")
        if self.raises:
            raise self.raises
        return self.code

    run_pack_add = run_pack_update = _runner
    read_json = staticmethod(npdev_cli.read_json)
    resolve_split_model = staticmethod(npdev_cli.resolve_split_model)
    _read_lock_entries_from_text = staticmethod(npdev_cli._read_lock_entries_from_text)
    _resolve_pack_source_path = staticmethod(npdev_cli._resolve_pack_source_path)

    def _pack_catalog_url(self, override):
        return override

    def _load_pack_catalog(self, url, *, refresh):
        return {"packs": []}, {"status": "fresh"}

    def run_validate_semantic(self, model, report_path, quiet=True):
        if self.valid is None:
            raise RuntimeError("no java")
        diagnostics = [{"severity": "error", "path": "$.x", "message": line} for line in self.lines]
        Path(report_path).write_text(json.dumps({"status": "passed" if self.valid else "failed",
                                                 "diagnostics": diagnostics}), encoding="utf-8")


class ChangeTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = Path(self.tmp.name)
        (self.dir / "model.json").write_text(BEFORE, encoding="utf-8")
        self.args = argparse.Namespace(model=str(self.dir / "model.json"), from_catalog="contacts")

    def run_change(self, **kwargs):
        return manage.change(FakeCli(self.dir, **kwargs), "add", self.args)

    def assert_untouched(self):
        self.assertEqual((self.dir / "model.json").read_text(encoding="utf-8"), BEFORE)
        self.assertFalse((self.dir / "npdev.lock").exists(), "a refused part leaves no lock behind")

    def test_a_valid_add_is_kept(self):
        doc = self.run_change()
        self.assertTrue(doc["ok"], doc)
        self.assertEqual((doc["code"], doc["validated"]), ("DONE", True))
        self.assertEqual((self.dir / "model.json").read_text(encoding="utf-8"), AFTER)

    def test_an_untrusted_part_is_refused_and_everything_put_back(self):
        doc = self.run_change(raises=npdev_cli.CliError("REFUSED (UNSIGNED): pack 'contacts' has no detached signature"))
        self.assertEqual((doc["ok"], doc["code"]), (False, "UNTRUSTED"))
        self.assert_untouched()

    def test_no_internet_is_its_own_code(self):
        doc = self.run_change(raises=npdev_cli.CliError("git clone failed: Could not resolve host: github.com"))
        self.assertEqual(doc["code"], "OFFLINE")
        self.assert_untouched()

    def test_a_part_missing_from_the_catalog(self):
        doc = self.run_change(raises=npdev_cli.CliError("no pack named 'zzz' in the catalog"))
        self.assertEqual(doc["code"], "NOT_IN_CATALOG")
        self.assert_untouched()

    def test_an_add_that_breaks_the_app_is_undone_with_the_validators_words(self):
        doc = self.run_change(valid=False, lines=["Customer.email is declared twice"])
        self.assertEqual((doc["ok"], doc["code"]), (False, "INVALID"))
        self.assertEqual(doc["details"], ["$.x - Customer.email is declared twice"])
        self.assert_untouched()

    def test_a_file_path_on_this_computer_never_reaches_the_person(self):
        lines = manage._validation_lines({"diagnostics": [{"severity": "error", "path": "/home/x/pack.json",
                                                           "message": "/home/x/.npdev/pack.json /packs: pack 'helpdesk' needs a role"}]})
        self.assertEqual(lines, ["pack 'helpdesk' needs a role"])

    def test_a_validator_that_cannot_run_here_does_not_undo_the_add(self):
        doc = self.run_change(valid=None)
        self.assertTrue(doc["ok"])
        self.assertFalse(doc["validated"])

    def test_a_nonzero_exit_is_a_refusal_too(self):
        doc = self.run_change(code=2)
        self.assertFalse(doc["ok"])
        self.assert_untouched()

    def test_a_missing_model(self):
        (self.dir / "model.json").unlink()
        self.assertEqual(self.run_change()["code"], "NO_MODEL")


def entry(pack, *needs):
    return {"pack": pack, "version": "1.0.0", "from": f"git+https://example.com/npr.git//packs/{pack}@{pack}-1.0.0",
            **({"needs": list(needs)} if needs else {})}


class NeedsTests(unittest.TestCase):
    """`pack add --from-catalog purchasing` in an empty model used to fail with a bare "cannot find ...packs/contacts/pack.json"."""
    CATALOG = [entry("purchasing", "contacts", "products"), entry("contacts"), entry("products", "units"), entry("units"),
               entry("mrp", "production", "purchasing"), entry("loop-a", "loop-b"), entry("loop-b", "loop-a")]

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.model = Path(self.tmp.name) / "model.json"
        self.cli = SimpleNamespace(CliError=npdev_cli.CliError, read_json=npdev_cli.read_json, _pack_catalog_url=lambda override: "u",
                                   _load_pack_catalog=lambda url, refresh: ({"packs": self.CATALOG}, {"status": "fresh"}))

    def add(self, pack, packs=None):
        self.model.write_text(json.dumps({"namespace": "é", **({} if packs is None else {"packs": packs})}), encoding="utf-8")
        with contextlib.redirect_stdout(io.StringIO()):
            return manage.add_needs(self.cli, self.model, pack, argparse.Namespace())

    def imports(self):
        return json.loads(self.model.read_text(encoding="utf-8")).get("packs")

    def test_everything_a_part_builds_on_is_imported_dependencies_first(self):
        self.assertEqual(self.add("purchasing"), ["contacts", "units", "products"])
        self.assertEqual(self.imports(), [{"from": entry(p)["from"]} for p in ("contacts", "units", "products")])

    def test_what_the_app_already_has_is_left_as_it_is(self):
        folder = self.model.parent
        (folder / "mine").mkdir()
        (folder / "mine" / "pack.json").write_text('{"pack": "units"}', encoding="utf-8")   # a local pack, whatever its folder is called
        have = [{"from": "git+https://example.com/npr.git//packs/contacts@contacts-0.9.0", "as": "crm"}, {"$ref": "mine/pack.json"}]
        self.assertEqual(self.add("purchasing", have), ["products"])
        self.assertEqual(self.imports(), [*have, {"from": entry("products")["from"]}])

    def test_a_copy_beside_the_model_is_enough(self):
        beside = self.model.parent / "packs" / "contacts"
        beside.mkdir(parents=True)
        (beside / "pack.json").write_text('{"pack": "contacts"}', encoding="utf-8")
        self.assertEqual(self.add("purchasing"), ["units", "products"])

    def test_a_part_that_needs_nothing_leaves_the_model_untouched(self):
        self.assertEqual(self.add("contacts"), [])
        self.assertIsNone(self.imports())

    def test_an_unknown_part_is_left_to_the_add_itself_to_refuse(self):
        self.assertEqual(self.add("zzz"), [])

    def test_a_need_the_catalog_does_not_have_is_said_and_nothing_is_written(self):
        with self.assertRaisesRegex(npdev_cli.CliError, "'mrp' needs the pack 'production', which is not in the catalog"):
            self.add("mrp")
        self.assertIsNone(self.imports())

    def test_a_circle_ends(self):
        self.assertEqual(self.add("loop-a"), ["loop-b"])

    def test_the_manager_is_told_what_came_along(self):
        self.model.write_text(BEFORE, encoding="utf-8")
        fake = FakeCli(self.model.parent)
        fake._load_pack_catalog = self.cli._load_pack_catalog
        fake.run_pack_add = lambda args: 0
        doc = manage.change(fake, "add", argparse.Namespace(model=str(self.model), from_catalog="purchasing"))
        self.assertEqual((doc["ok"], doc["code"], doc["alsoAdded"]), (True, "DONE", ["contacts", "units", "products"]))


def concept(name, **access):
    return {"name": name, **({"access": access} if access else {})}


# `purchasing` names a role in its access rules; `contacts`, which it builds on, has concepts with no rule at all.
PARTS = {
    "purchasing": {"pack": "purchasing", "concepts": [
        concept("Order", read="contains(user.roles, role('buyer'))", write="contains(user.roles, role( \"payables\" ))")]},
    "contacts": {"pack": "contacts", "concepts": [concept("Organization"), concept("Address")]},
}


class RoleBindingTests(unittest.TestCase):
    """`pack add --from-catalog purchasing` used to be refused: the pack says role('buyer') and no app binds it."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = Path(self.tmp.name)
        self.model = self.dir / "model.json"

    def lock(self, ids, parts):
        entries = {}
        for pack_id in ids:
            folder = self.dir / "packs" / pack_id
            folder.mkdir(parents=True, exist_ok=True)
            (folder / "pack.json").write_text(json.dumps(parts[pack_id]), encoding="utf-8")
            entries[pack_id] = {"resolvedVersion": "1.0.0", "sourcePath": f"packs/{pack_id}/pack.json"}
        (self.dir / "npdev.lock").write_text(json.dumps({"packs": entries}), encoding="utf-8")

    def add(self, app, parts=PARTS, locked_before=(), provides=None, **fake):
        """`change` with a runner that does what the real `pack add` leaves behind: the pack files and the lock."""
        self.model.write_text(json.dumps(app), encoding="utf-8")
        if locked_before:
            self.lock(locked_before, parts)
        cli = FakeCli(self.dir, **fake)
        cli.run_pack_add = lambda args: self.lock(parts, parts) or 0
        return manage.change(cli, "add", argparse.Namespace(model=str(self.model), from_catalog="purchasing",
                                                            provides=provides))

    def written(self):
        return json.loads(self.model.read_text(encoding="utf-8"))

    def test_an_app_without_roles_gets_the_pack_roles_bound_and_stays_without_roles(self):
        doc = self.add({"concepts": [concept("Customer")]})
        self.assertEqual((doc["ok"], doc["code"]), (True, "DONE"), doc)
        self.assertEqual(self.written()["provides"], {"roleBindings": {"buyer": "ADMIN", "payables": "ADMIN"}})
        self.assertNotIn("roles", self.written(), "roles[] would switch default deny on for the app's own concepts")
        self.assertEqual(doc["rolesBound"], {"buyer": "ADMIN", "payables": "ADMIN"})
        self.assertNotIn("conceptsGranted", doc)

    def test_a_role_the_app_already_has_is_used_and_an_earlier_binding_is_kept(self):
        doc = self.add({"roles": [{"name": "Buyer", "concepts": {"Customer": ["read"]}}, {"name": "Treasurer",
                        "concepts": {"Customer": ["read"]}}], "provides": {"roleBindings": {"payables": "Treasurer"}},
                        "concepts": [concept("Customer")]})
        self.assertEqual(doc["rolesBound"], {"buyer": "Buyer"})
        self.assertEqual(self.written()["provides"]["roleBindings"], {"payables": "Treasurer", "buyer": "Buyer"})

    def test_an_app_with_roles_gets_the_new_unruled_concepts_granted_and_nothing_else(self):
        roles = [{"name": "Buyer", "concepts": {"Customer": ["read"]}}, {"name": "Guest", "concepts": {"Customer": ["read"]}}]
        doc = self.add({"roles": roles, "concepts": [concept("Customer")]})
        everything = ["read", "create", "update", "delete"]
        new = ["contacts::Organization", "contacts::Address"]
        self.assertEqual(self.written()["roles"], [
            {"name": "Buyer", "concepts": {"Customer": ["read"], new[0]: ["read"], new[1]: ["read"]}},
            {"name": "Guest", "concepts": {"Customer": ["read"]}},
            {"name": "ADMIN", "concepts": {name: everything for name in new}},
        ])
        self.assertEqual(doc["conceptsGranted"], {"ADMIN": new, "Buyer": new})

    def test_grants_use_the_name_the_app_gave_the_part_and_skip_what_was_already_there(self):
        app = {"packs": [{"$ref": "packs/contacts/pack.json", "as": "crm"}],
               "roles": [{"name": "admin", "concepts": {"Customer": ["read"]}}], "concepts": [concept("Customer")]}
        self.assertEqual(self.add(app)["conceptsGranted"], {"admin": ["crm::Organization", "crm::Address"]})
        self.assertNotIn("conceptsGranted", self.add(app, locked_before=["contacts"]))

    def test_a_required_role_is_declared_as_provided(self):
        parts = {"comments": {"pack": "comments", "requires": {"roles": ["commenter"]}, "concepts": []}}
        doc = self.add({"provides": {"roles": ["clerk"]}}, parts=parts)
        self.assertEqual(self.written()["provides"]["roles"], ["clerk", "commenter"])
        self.assertEqual(doc["rolesProvided"], ["commenter"])

    def test_a_refused_part_takes_its_bindings_with_it(self):
        doc = self.add({"concepts": []}, valid=False, lines=["no"])
        self.assertEqual(doc["code"], "INVALID")
        self.assertEqual(self.written(), {"concepts": []})
        self.assertNotIn("rolesBound", doc)


class UpdateBindingTests(unittest.TestCase):
    """A new version of a part names a new role or brings a new concept: `pack update` used to be refused for it."""

    setUp = RoleBindingTests.setUp
    lock = RoleBindingTests.lock
    written = RoleBindingTests.written

    NEW = {**PARTS, "purchasing": {"pack": "purchasing", "concepts": [
        *PARTS["purchasing"]["concepts"], concept("Audit", read="contains(user.roles, role('auditor'))"),
        concept("Quote")]}}

    def update(self, app, after=NEW, **fake):
        self.model.write_text(json.dumps(app), encoding="utf-8")
        self.lock(PARTS, PARTS)
        cli = FakeCli(self.dir, **fake)
        cli.run_pack_update = lambda args: self.lock(after, after) or 0
        return manage.change(cli, "update", argparse.Namespace(model=str(self.model)))

    def app(self):
        return {"roles": [{"name": "Buyer", "concepts": {"Customer": ["read"]}}], "concepts": [concept("Customer")],
                "provides": {"roleBindings": {"buyer": "Buyer", "payables": "Buyer"}}}

    def test_a_new_role_is_bound_and_only_the_new_unruled_concept_is_granted(self):
        doc = self.update(self.app())
        self.assertTrue(doc["ok"], doc)
        self.assertEqual(doc.get("rolesBound"), {"auditor": "ADMIN"})
        self.assertEqual(self.written()["provides"]["roleBindings"],
                         {"buyer": "Buyer", "payables": "Buyer", "auditor": "ADMIN"})
        self.assertEqual(doc.get("conceptsGranted"), {"ADMIN": ["purchasing::Quote"], "Buyer": ["purchasing::Quote"]},
                         "Organization and Address were there before: the app decides about them")

    def edited_where_it_lies(self, roles):
        """A part of the app's own: the person changes its pack.json, then runs `pack update`. What it held before is
        gone, and only the lock's digest says it changed."""
        app = self.app()
        app["roles"] = roles
        self.model.write_text(json.dumps(app), encoding="utf-8")
        self.lock(self.NEW, self.NEW)
        lock = self.dir / "npdev.lock"
        entries = json.loads(lock.read_text(encoding="utf-8"))["packs"]
        entries["purchasing"]["digest"] = "sha256:" + "0" * 64  # locked from the earlier text of the file
        lock.write_text(json.dumps({"packs": entries}), encoding="utf-8")
        return FakeCli(self.dir)

    def test_a_part_edited_where_it_lies_still_gets_its_new_concept_granted(self):
        cli = self.edited_where_it_lies([{"name": "Buyer", "concepts": {
            "Customer": ["read"], "contacts::Organization": ["read"], "contacts::Address": ["read"]}}])
        cli.run_pack_update = lambda args: self.lock(self.NEW, self.NEW) or 0
        doc = manage.change(cli, "update", argparse.Namespace(model=str(self.model)))
        self.assertEqual(doc.get("conceptsGranted"), {"ADMIN": ["purchasing::Quote"], "Buyer": ["purchasing::Quote"]},
                         doc)

    def test_a_grant_made_in_a_model_fragment_is_not_widened(self):
        roles = [{"name": "Buyer", "concepts": {"Customer": ["read"]}}]
        cli = self.edited_where_it_lies(roles)
        fragment = {"name": "Clerk", "concepts": {
            "purchasing::Quote": ["read"], "contacts::Organization": ["read"], "contacts::Address": ["read"]}}
        cli.resolve_split_model = lambda path: {"roles": [*roles, fragment]}
        cli.run_pack_update = lambda args: self.lock(self.NEW, self.NEW) or 0
        doc = manage.change(cli, "update", argparse.Namespace(model=str(self.model)))
        self.assertTrue(doc["ok"], doc)
        self.assertNotIn("conceptsGranted", doc, "the app already says who reads these")

    def test_an_update_that_brings_nothing_new_writes_nothing(self):
        doc = self.update(self.app(), after=PARTS)
        self.assertEqual(self.written(), self.app())
        self.assertNotIn("conceptsGranted", doc)

    def test_a_refused_update_takes_its_bindings_with_it(self):
        doc = self.update(self.app(), valid=False, lines=["no"])
        self.assertEqual(doc["code"], "INVALID")
        self.assertEqual(self.written(), self.app())

    def test_the_text_form_binds_and_says_so(self):
        self.model.write_text(json.dumps(self.app()), encoding="utf-8")
        self.lock(PARTS, PARTS)
        out = io.StringIO()
        with mock.patch.object(npdev_cli, "_run_pack_gradle_task_with_tamper_guard",
                               side_effect=lambda *a: self.lock(self.NEW, self.NEW) or 0), \
                contextlib.redirect_stdout(out):
            code = npdev_cli.run_pack_update(argparse.Namespace(model=str(self.model), json=False, allow_unsigned=False))
        self.assertEqual(code, 0)
        self.assertEqual(self.written()["provides"]["roleBindings"].get("auditor"), "ADMIN")
        self.assertIn("'auditor'", out.getvalue())


def requiring(capability, **declared):
    """A part that needs `capability` connected, and declares its contract the way pix-charge does."""
    return {"pay": {"pack": "pay", "requires": {"capabilities": [capability]}, "concepts": [],
                    "capabilities": [{"name": capability, "operations": [], **declared}]}}


class CapabilityTests(unittest.TestCase):
    """A part with `requires.capabilities` was refused with no way to say yes: the CLI never wrote
    provides.capabilities, and the text form left an app that no longer validated."""

    setUp = RoleBindingTests.setUp
    lock = RoleBindingTests.lock
    written = RoleBindingTests.written
    add = RoleBindingTests.add

    def test_an_unconnected_service_is_refused_with_the_way_to_say_yes(self):
        doc = self.add({"concepts": []}, parts=requiring("pixProvider"))
        self.assertEqual((doc["ok"], doc["code"]), (False, "INVALID"), doc)
        self.assertEqual(doc["needsConnection"], ["pixProvider"])
        self.assertIn("--provides pixProvider", " ".join(doc["details"]))
        self.assertEqual(self.written(), {"concepts": []})
        self.assertFalse((self.dir / "npdev.lock").exists(), "a refused part leaves no lock behind")

    def test_the_person_can_say_yes_and_is_told_it_is_not_connected(self):
        doc = self.add({"concepts": []}, parts=requiring("pixProvider"), provides=["pixProvider"])
        self.assertTrue(doc["ok"], doc)
        self.assertEqual(self.written()["provides"]["capabilities"], ["pixProvider"])
        self.assertEqual(doc["capabilitiesProvided"], ["pixProvider"])
        self.assertEqual(doc["notConnected"], ["pixProvider"])

    def test_what_every_app_has_connected_is_declared_without_asking(self):
        doc = self.add({"concepts": []}, parts={"c": {"pack": "c", "concepts": [],
                                                      "requires": {"capabilities": ["notification"]}}})
        self.assertTrue(doc["ok"], doc)
        self.assertEqual(self.written()["provides"]["capabilities"], ["notification"])
        self.assertNotIn("notConnected", doc)

    def test_a_service_the_app_already_connected_is_declared_without_asking(self):
        app = {"concepts": [], "capabilities": [{"name": "pixProvider", "adapter": "http-connector"}]}
        doc = self.add(app, parts={"d": {"pack": "d", "concepts": [], "requires": {"capabilities": ["pixProvider"]}}})
        self.assertTrue(doc["ok"], doc)
        self.assertEqual(self.written()["provides"]["capabilities"], ["pixProvider"])
        self.assertNotIn("notConnected", doc)

    def test_the_text_form_refuses_and_leaves_the_app_as_it_was(self):
        app = '{"concepts": []}'
        self.model.write_text(app, encoding="utf-8")
        parts = requiring("pixProvider")
        err = io.StringIO()
        with mock.patch.object(manage, "add_needs"), mock.patch.object(npdev_cli, "_add_pack_from_catalog"), \
                mock.patch.object(npdev_cli, "_run_pack_gradle_task_with_tamper_guard",
                                  side_effect=lambda *a: self.lock(parts, parts) or 0), \
                contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(err):
            code = npdev_cli.run_pack_add(argparse.Namespace(model=str(self.model), from_catalog="pay", json=False,
                                                             allow_unsigned=False, provides=None))
        self.assertEqual(code, 2)
        self.assertIn("--provides pixProvider", err.getvalue())
        self.assertEqual(self.model.read_text(encoding="utf-8"), app)
        self.assertFalse((self.dir / "npdev.lock").exists())

    def test_the_parser_takes_provides_on_add_and_update(self):
        for command in ("add", "update"):
            args = npdev_cli.build_parser().parse_args(
                ["pack", command, "--model", "m.json", "--provides", "a", "--provides", "b"])
            self.assertEqual(args.provides, ["a", "b"])


class EnrichTests(unittest.TestCase):
    def cli(self, catalog=None, rules=()):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        cache = Path(tmp.name) / "catalog-cache.json"
        if catalog is not None:
            cache.write_text(json.dumps({"catalog": {"packs": catalog}}), encoding="utf-8")
        return SimpleNamespace(_pack_catalog_cache_path=lambda: cache, _load_pack_trust_defaults=lambda: list(rules))

    def test_trust_end_date_and_newer_version_are_added(self):
        packs = {"contacts": {"resolvedVersion": "1.0.0", "signature": {"status": "unsigned", "acceptedBy": "trust-defaults:own-npr"}},
                 "sales": {"resolvedVersion": "1.2.0"}, "tracing": {"resolvedVersion": "1.0.2"}}
        cli = self.cli([{"pack": "contacts", "version": "1.1.0"}, {"pack": "contacts", "version": "1.0.5"},
                        {"pack": "sales", "version": "1.2.0"}, {"pack": "tracing", "version": "1.0.1"}],
                       [{"id": "own-npr", "until": "2027-02-28"}])
        manage.enrich(cli, packs)
        self.assertEqual(packs["contacts"]["trustUntil"], "2027-02-28")
        self.assertEqual(packs["contacts"]["latestVersion"], "1.1.0")
        self.assertNotIn("latestVersion", packs["sales"], "same version is not an update")
        self.assertNotIn("latestVersion", packs["tracing"], "an older catalog version is not an update")
        self.assertNotIn("trustUntil", packs["sales"])

    def test_no_cached_catalog_means_no_update_hint_and_never_an_error(self):
        packs = {"contacts": {"resolvedVersion": "1.0.0"}}
        manage.enrich(self.cli(None), packs)
        self.assertEqual(packs, {"contacts": {"resolvedVersion": "1.0.0"}})


class CliDispatchTests(unittest.TestCase):
    def test_json_flag_prints_one_document_and_does_not_recurse(self):
        with tempfile.TemporaryDirectory() as tmp:
            model = Path(tmp) / "model.json"
            model.write_text(BEFORE, encoding="utf-8")
            args = argparse.Namespace(model=str(model), from_catalog="contacts", json=True, allow_unsigned=False)
            out = io.StringIO()
            with mock.patch.object(npdev_cli, "_add_pack_from_catalog"), \
                    mock.patch.object(npdev_cli, "_load_pack_catalog", return_value=({"packs": []}, {"status": "fresh"})), \
                    mock.patch.object(npdev_cli, "_run_pack_gradle_task_with_tamper_guard", return_value=0) as gradle, \
                    mock.patch.object(npdev_cli, "run_validate_semantic", side_effect=RuntimeError("no java")), \
                    contextlib.redirect_stdout(out):
                code = npdev_cli.run_pack_add(args)
            self.assertEqual(code, 0)
            self.assertEqual(json.loads(out.getvalue())["schemaVersion"], "npdev-pack-change.v1")
            gradle.assert_called_once()

    def test_the_text_form_brings_what_the_pack_needs_before_adding_it(self):
        args = argparse.Namespace(model="model.json", from_catalog="purchasing", json=False, allow_unsigned=False)
        seen = []
        with mock.patch.object(manage, "add_needs", side_effect=lambda *a: seen.append("needs")), \
                mock.patch.object(npdev_cli, "_add_pack_from_catalog", side_effect=lambda *a: seen.append("add")), \
                mock.patch.object(npdev_cli, "_run_pack_gradle_task_with_tamper_guard", return_value=0):
            self.assertEqual(npdev_cli.run_pack_add(args), 0)
        self.assertEqual(seen, ["needs", "add"])

    def test_the_text_form_binds_the_roles_and_says_so(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            model = folder / "model.json"
            model.write_text("{}", encoding="utf-8")

            def gradle(task, path, args):
                (folder / "packs").mkdir()
                (folder / "packs" / "p.json").write_text(json.dumps(PARTS["purchasing"]), encoding="utf-8")
                (folder / "npdev.lock").write_text(json.dumps({"packs": {"purchasing": {"sourcePath": "packs/p.json"}}}),
                                                   encoding="utf-8")
                return 0

            out = io.StringIO()
            args = argparse.Namespace(model=str(model), from_catalog="purchasing", json=False, allow_unsigned=False)
            with mock.patch.object(manage, "add_needs"), mock.patch.object(npdev_cli, "_add_pack_from_catalog"), \
                    mock.patch.object(npdev_cli, "_run_pack_gradle_task_with_tamper_guard", side_effect=gradle), \
                    contextlib.redirect_stdout(out):
                self.assertEqual(npdev_cli.run_pack_add(args), 0)
            self.assertEqual(json.loads(model.read_text(encoding="utf-8"))["provides"]["roleBindings"]["buyer"], "ADMIN")
            self.assertIn("'buyer'", out.getvalue())
            self.assertIn("provides.roleBindings", out.getvalue())

    def test_the_parser_knows_json_on_add_and_update(self):
        parser_source = (Path(__file__).resolve().parent.parent / "npdev_cli.py").read_text(encoding="utf-8")
        self.assertEqual(parser_source.count('pack_add.add_argument("--json"'), 1)
        self.assertEqual(parser_source.count('pack_update.add_argument("--json"'), 1)


if __name__ == "__main__":
    unittest.main()
