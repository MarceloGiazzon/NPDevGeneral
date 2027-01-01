"""P2: a browser AI's answer may import packs from the NPDev catalog (`packs[]` with a remote `from`).

NPDev resolves them the way `npdev pack update` does, INTO the staged folder, with allow_unsigned False -- so only a
real signature or the temporary trust rule (P1) lets a pack in -- and the lock travels with the model on apply.
Everything but the last class runs without Gradle or a network (the CLI's pack update is replaced by a stub);
the last class resolves a real `git+file://` fixture through the real Gradle-backed machinery (~15-25 s).

Run with: python -m unittest NPDevCli.tests.test_relay_packs -v
"""
from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
sys.path.insert(0, str(HERE))

import npdev_cli  # noqa: E402
import npdev_relay_apply as apply_mod  # noqa: E402
import npdev_relay_authoring as authoring  # noqa: E402
import npdev_relay_engine as engine  # noqa: E402
import npdev_relay_files as files_mod  # noqa: E402
from test_relay_engine import SEED_MODEL, EngineCase, answer  # noqa: E402

COORD = "git+https://github.com/MarceloGiazzon/NPR.git//packs/contacts@contacts-1.0.0"
CATALOG = {
    "schemaVersion": "npdev-pack-catalog.v1", "repository": "https://github.com/MarceloGiazzon/NPR",
    "packs": [
        {"pack": "contacts", "version": "1.0.0", "description": "Organizations, people, addresses",
         "from": COORD},
        {"pack": "sales", "version": "2.0.0", "description": "x " * 80,
         "from": "git+https://github.com/MarceloGiazzon/NPR.git//packs/sales@sales-2.0.0"},
        {"pack": "odd", "version": "1.0.0", "description": "", "from": "git+https://example.org/other.git//p@v1"},
    ],
}
LOCK = json.dumps({"schemaVersion": "npdev-lock.v1", "packs": {"contacts": {
    "from": COORD, "resolvedVersion": "1.0.0", "digest": "sha256:aa", "sourcePath": "x"}}}, indent=2) + "\n"


def model_with_packs(*entries: dict) -> str:
    model = json.loads(SEED_MODEL)
    model["packs"] = list(entries)
    return json.dumps(model, indent=2)


def writes_lock(text: str = LOCK):
    """A stand-in for `npdev pack update`: writes the lock beside the model it is given, like the real one."""
    def run(args):
        (Path(args.model).parent / "npdev.lock").write_text(text, encoding="utf-8")
        return 0
    return run


class PackEntriesTests(unittest.TestCase):
    def test_only_remote_from_entries_count(self):
        model = {"packs": [{"from": COORD}, {"$ref": "packs/local/pack.json"}, {"from": "  "}, "junk"]}
        self.assertEqual(files_mod.remote_pack_entries(model), [{"from": COORD}])
        self.assertEqual(files_mod.remote_pack_entries({}), [])

    def test_names_come_from_the_alias_or_the_coordinate(self):
        self.assertEqual(files_mod.pack_name({"from": COORD}), "contacts")
        self.assertEqual(files_mod.pack_name({"from": COORD, "as": "people"}), "people")


class ResolvePacksTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.model_path = Path(self.tmp.name) / "model.json"
        self.model = json.loads(model_with_packs({"from": COORD}))
        self.model_path.write_text(json.dumps(self.model), encoding="utf-8")

    def test_the_lock_is_written_beside_the_staged_model_and_returned(self):
        with mock.patch.object(npdev_cli, "run_pack_update", side_effect=writes_lock()) as update:
            text = files_mod.resolve_packs(self.model_path, self.model)
        self.assertEqual(text, LOCK)
        args = update.call_args.args[0]
        self.assertFalse(args.allow_unsigned, "only a signature or the trust rule may accept a pack")

    def test_nothing_to_do_without_remote_packs_or_when_the_lock_already_covers_them(self):
        with mock.patch.object(npdev_cli, "run_pack_update") as update:
            self.assertIsNone(files_mod.resolve_packs(self.model_path, {"packs": [{"$ref": "x.json"}]}))
            (self.model_path.parent / "npdev.lock").write_text(LOCK, encoding="utf-8")
            self.assertIsNone(files_mod.resolve_packs(self.model_path, self.model))
        update.assert_not_called()

    def test_no_internet_gives_the_plain_sentence(self):
        failure = npdev_cli.CliError("pack packUpdate failed (gradle exit 1): git clone failed (exit 128): "
                                     "fatal: unable to access 'https://github.com/x/': Could not resolve host: github.com")
        with mock.patch.object(npdev_cli, "run_pack_update", side_effect=failure):
            with self.assertRaises(files_mod.PackError) as raised:
                files_mod.resolve_packs(self.model_path, self.model)
        self.assertEqual(str(raised.exception), files_mod.OFFLINE_MESSAGE)

    def test_an_unknown_pack_names_the_pack(self):
        failure = npdev_cli.CliError("git clone failed (exit 128): warning: Could not find remote branch ghost-9.9.9")
        model = json.loads(model_with_packs({"from": COORD.replace("contacts", "ghost").replace("1.0.0", "9.9.9")}))
        with mock.patch.object(npdev_cli, "run_pack_update", side_effect=failure):
            with self.assertRaises(files_mod.PackError) as raised:
                files_mod.resolve_packs(self.model_path, model)
        self.assertIn("ghost", str(raised.exception))
        self.assertNotIn("no internet", str(raised.exception))

    def test_an_unsigned_pack_outside_the_trust_rule_is_refused_in_plain_words(self):
        failure = npdev_cli.CliError("REFUSED (UNSIGNED): pack 'contacts' @ 1.0.0 has no detached signature. Pass --allow-unsigned")
        with mock.patch.object(npdev_cli, "run_pack_update", side_effect=failure):
            with self.assertRaises(files_mod.PackError) as raised:
                files_mod.resolve_packs(self.model_path, self.model)
        self.assertIn("contacts", str(raised.exception))
        self.assertNotIn("--allow-unsigned", str(raised.exception), "the AI cannot pass flags")

    def test_a_missing_dependency_names_the_packs_the_answer_must_also_import(self):
        # REG-332: importing only `sales` fails because its dependencies resolve beside the model, never from the catalog.
        # the wording is the OS's (here Portuguese Windows), so the pack ids are found by path, not by the sentence
        failure = npdev_cli.CliError("C" ":\\app\\packs\\contacts\\pack.json (O sistema nao pode encontrar o caminho)\n"
                                     "packs/products/pack.json: path not found")
        with mock.patch.object(npdev_cli, "run_pack_update", side_effect=failure):
            with self.assertRaises(files_mod.PackError) as raised:
                files_mod.resolve_packs(self.model_path, self.model)
        message = str(raised.exception)
        self.assertIn("contacts, products", message)
        self.assertIn("packs[]", message)
        self.assertNotIn("could not download", message)
        self.assertEqual(files_mod.missing_dependencies("nothing relevant", self.model_path.parent), [])

    def test_a_downloaded_pack_that_fails_the_current_schema_says_the_catalog_is_out_of_date(self):
        failure = npdev_cli.CliError("Model schema validation failed for pack.json:\n"
                                     " - $.dslVersion: $.dslVersion: must be the constant '3.0.0'")
        with mock.patch.object(npdev_cli, "run_pack_update", side_effect=failure):
            with self.assertRaises(files_mod.PackError) as raised:
                files_mod.resolve_packs(self.model_path, self.model)
        text = str(raised.exception)
        self.assertIn("contacts", text)
        self.assertIn("out of date", text)
        self.assertNotIn("could not download", text, "the download worked; the old sentence blamed the wrong thing")

    def test_a_failed_update_that_leaves_no_lock_is_refused(self):
        with mock.patch.object(npdev_cli, "run_pack_update", return_value=2):
            with self.assertRaises(files_mod.PackError):
                files_mod.resolve_packs(self.model_path, self.model)


def coord(pack: str) -> str:
    return COORD.replace("contacts", pack).replace("1.0.0", "2.0.0")


class DependencyOrderMessageTests(unittest.TestCase):
    """The loader binds a pack's dependency to the model's own import of it wherever packs[] lists it (c5-glm-1: sales,
    products, contacts used to fail on the order alone), so a dependency the failure names is one the answer lacks: it is
    told to add it, and never to reorder."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.model_path = Path(self.tmp.name) / "model.json"
        self.model_path.write_text("{}", encoding="utf-8")

    def refused(self, entries: list, *missing: str) -> str:
        model = json.loads(model_with_packs(*entries))
        failure = npdev_cli.CliError("; ".join(f"x\\packs\\{name}\\pack.json (O sistema nao pode encontrar o caminho)"
                                               for name in missing))
        with mock.patch.object(npdev_cli, "run_pack_update", side_effect=failure):
            with self.assertRaises(files_mod.PackError) as raised:
                files_mod.resolve_packs(self.model_path, model)
        return str(raised.exception)

    def test_a_dependency_that_is_not_listed_is_told_to_be_added(self):
        message = self.refused([{"from": coord("sales")}], "contacts")
        self.assertIn("need contacts as well", message)
        self.assertIn("add each", message)
        self.assertNotIn("BEFORE", message)
        self.assertNotIn("dependencies first", message)
        self.assertNotIn("could not download", message)

    def test_every_missing_dependency_is_named_in_one_message(self):
        message = self.refused([{"from": coord("sales")}, {"from": coord("contacts")}], "products", "contacts")
        self.assertIn("need contacts, products as well", message)
        self.assertNotIn("reorder", message)


# What Gradle's `packUpdate` really prints on a Portuguese Windows when a dependency is missing: JSON whose message is in
# the ANSI page ("não" = 0xe3). 0x81 is a byte NEITHER UTF-8 nor cp1252 can decode, so the old `text=True` read failed on
# every machine (a dying reader thread loses the whole stream, the exit code then read as 0 and the answer was told
# "could not download ... never invent a pack" instead of "needs contacts as well").
LOCALIZED_CHILD = ('import sys; sys.stdout.buffer.write(b\'{"status":"failed","error":"x/packs/contacts/pack.json '
                   '(O sistema n\\xe3o pode encontrar o caminho \\x81)"}\')')


def gradle_that_prints_localized_bytes():
    """Replaces the runner of Gradle tasks: the real runner (and so the real decoding), with another child."""
    real_run = npdev_cli._run_captured_tree

    def run(command, *, cwd, timeout, env=None):
        return real_run([sys.executable, "-c", LOCALIZED_CHILD], cwd=None, timeout=timeout)
    return mock.patch.object(npdev_cli, "_run_captured_tree", side_effect=run)


class ChildOutputDecodingTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.model_path = Path(self.tmp.name) / "model.json"
        self.model = json.loads(model_with_packs({"from": COORD.replace("contacts", "sales").replace("1.0.0", "2.0.0")}))
        self.model_path.write_text(json.dumps(self.model), encoding="utf-8")

    def test_a_failure_report_in_the_ansi_page_is_still_read_as_a_failure(self):
        with gradle_that_prints_localized_bytes():
            code, report, raw = npdev_cli._run_pack_gradle_task_raw("packUpdate", self.model_path)
        self.assertEqual(code, 2, "an unreadable stream used to come back as exit code 0 (success)")
        self.assertEqual(report.get("status"), "failed")
        self.assertIn("packs/contacts/pack.json", report.get("error", ""))
        self.assertIn("pack.json", raw, "the raw stream is kept whole, whatever its encoding")

    def test_the_answer_is_told_which_pack_it_forgot_and_not_that_the_download_failed(self):
        with gradle_that_prints_localized_bytes():
            with self.assertRaises(files_mod.PackError) as raised:
                files_mod.resolve_packs(self.model_path, self.model)
        message = str(raised.exception)
        self.assertIn("contacts", message)
        self.assertIn("as well", message)
        self.assertNotIn("could not download", message)

    def test_decoding_never_raises_and_keeps_utf8_text(self):
        self.assertEqual(npdev_cli._decode_child_output(None), "")
        self.assertEqual(npdev_cli._decode_child_output("já texto"), "já texto")
        self.assertEqual(npdev_cli._decode_child_output("não".encode("utf-8")), "não")
        self.assertEqual(npdev_cli._decode_child_output(b"a\r\nb\rc"), "a\nb\nc", "text mode used to translate newlines")
        self.assertIsInstance(npdev_cli._decode_child_output(b"\xe3\x81 \xff"), str)


class RelayPackTests(EngineCase):
    def test_an_answer_with_an_npr_pack_is_ready_and_carries_the_lock(self):
        code = self.start()["code"]
        with mock.patch.object(npdev_cli, "run_pack_update", side_effect=writes_lock()):
            result = engine.ingest(code, answer(code, 1, model_with_packs({"from": COORD})), source="paste")
        self.assertEqual(result["outcome"], "READY", result.get("errorLines"))
        lock = [f for f in result["files"] if f["path"] == "npdev.lock"]
        self.assertEqual([f["status"] for f in lock], ["generated"])
        self.assertEqual(files_mod.answer_files(result)[0], {"npdev.lock": LOCK})

    def test_a_model_made_only_of_packs_is_ready_and_its_preview_counts_the_pack(self):
        # The pack brings the concepts when it resolves, so the answer carries none of its own. The Java validator
        # (stubbed to PASSED here, as in every engine test) reads the resolved model; the relay must not refuse it first.
        code = self.start()["code"]
        model = json.loads(SEED_MODEL)
        model.pop("concepts")
        model["packs"] = [{"from": COORD}]
        with mock.patch.object(npdev_cli, "run_pack_update", side_effect=writes_lock()):
            result = engine.ingest(code, answer(code, 1, json.dumps(model, indent=2)), source="paste")
        self.assertEqual(result["outcome"], "READY", result.get("errorLines"))
        self.assertIn("1 pack", result["preview"]["sentences"][0])
        self.assertNotIn("0 kinds", result["preview"]["sentences"][0])

    def test_a_model_with_neither_concepts_nor_packs_is_still_refused_and_the_sentence_says_what_to_add(self):
        for label, packs in (("no packs key", None), ("an empty packs list", [])):
            with self.subTest(label):
                code = self.start()["code"]
                model = json.loads(SEED_MODEL)
                model.pop("concepts")
                if packs is not None:
                    model["packs"] = packs
                result = engine.ingest(code, answer(code, 1, json.dumps(model, indent=2)), source="paste")
                self.assertEqual(result["outcome"], "NEEDS_FIX")
                self.assertEqual(result["errorLines"], [authoring.NOT_AN_APP_MODEL])
                self.assertIn("`packs`", result["errorLines"][0])

    def test_apply_writes_the_lock_beside_the_new_model(self):
        code = self.start()["code"]
        with mock.patch.object(npdev_cli, "run_pack_update", side_effect=writes_lock()):
            engine.ingest(code, answer(code, 1, model_with_packs({"from": COORD})), source="paste")
        out = apply_mod.apply_round(engine.load_session(code), 1, [], parent_dir=self.dir / "apps")
        self.assertTrue(out["ok"], out)
        app = Path(out["appDir"])
        self.assertEqual((app / "npdev.lock").read_text(encoding="utf-8"), LOCK)
        self.assertIn("npdev.lock", out["files"])

    def test_no_internet_is_a_needs_fix_with_the_plain_sentence(self):
        code = self.start()["code"]
        failure = npdev_cli.CliError("git clone failed (exit 128): Could not resolve host: github.com")
        with mock.patch.object(npdev_cli, "run_pack_update", side_effect=failure):
            result = engine.ingest(code, answer(code, 1, model_with_packs({"from": COORD})), source="paste")
        self.assertEqual(result["outcome"], "NEEDS_FIX")
        self.assertEqual(result["errorLines"], [files_mod.OFFLINE_MESSAGE])
        self.validation_mock.assert_not_called()

    def test_an_invented_pack_is_a_needs_fix_naming_it(self):
        code = self.start()["code"]
        failure = npdev_cli.CliError("git clone failed (exit 128): Remote branch ghost-1.0.0 not found")
        with mock.patch.object(npdev_cli, "run_pack_update", side_effect=failure):
            result = engine.ingest(code, answer(code, 1, model_with_packs(
                {"from": "git+https://github.com/MarceloGiazzon/NPR.git//packs/ghost@ghost-1.0.0"})), source="paste")
        self.assertEqual(result["outcome"], "NEEDS_FIX")
        self.assertIn("ghost", result["errorLines"][0])

    def test_a_model_without_packs_never_calls_the_pack_machinery(self):
        code = self.start()["code"]
        with mock.patch.object(npdev_cli, "run_pack_update") as update:
            result = engine.ingest(code, answer(code, 1), source="paste")
        self.assertEqual(result["outcome"], "READY")
        update.assert_not_called()


class CatalogBriefingTests(unittest.TestCase):
    def test_the_list_is_generated_from_the_catalog(self):
        text = engine.pack_catalog_text(CATALOG)
        self.assertIn("- contacts 1.0.0 - Organizations, people, addresses\n", text)
        self.assertIn("git+https://github.com/MarceloGiazzon/NPR.git//packs/<id>@<id>-<version>", text)
        self.assertIn("-- from: `git+https://example.org/other.git//p@v1`", text)  # off-pattern: its own coordinate
        sales = next(line for line in text.splitlines() if line.startswith("- sales"))
        self.assertTrue(sales.endswith("..."), sales)  # a long description is cut to one short line

    def test_a_pack_with_dependencies_says_to_import_them_too(self):
        catalog = {"repository": "https://github.com/MarceloGiazzon/NPR.git", "packs": [
            {"pack": "sales", "version": "2.0.0", "needs": ["contacts", "products"],
             "from": "git+https://github.com/MarceloGiazzon/NPR.git//packs/sales@sales-2.0.0"},
            {"pack": "contacts", "version": "1.1.0",
             "from": "git+https://github.com/MarceloGiazzon/NPR.git//packs/contacts@contacts-1.1.0"}]}
        text = engine.pack_catalog_text(catalog)
        self.assertIn("- sales 2.0.0 [also import: contacts, products]", text)
        self.assertNotIn("- contacts 1.1.0 [also import", text)
        self.assertIn("[also import: ...]", text)  # the rule is stated once, above the list

    def test_the_real_concept_and_role_names_are_listed_with_the_three_rules(self):
        catalog = {"repository": "https://github.com/MarceloGiazzon/NPR.git", "packs": [
            {"pack": "sales", "version": "2.0.0", "needs": ["contacts"], "concepts": ["Customer", "SalesOrder"],
             "roles": ["salesRep", "accountant"],
             "from": "git+https://github.com/MarceloGiazzon/NPR.git//packs/sales@sales-2.0.0"},
            {"pack": "bare", "version": "1.0.0",
             "from": "git+https://github.com/MarceloGiazzon/NPR.git//packs/bare@bare-1.0.0"}]}
        text = engine.pack_catalog_text(catalog)
        self.assertIn("- sales 2.0.0 [also import: contacts] [concepts: Customer, SalesOrder] [roles: salesRep, accountant]", text)
        self.assertTrue(any(line == "- bare 1.0.0" for line in text.splitlines()))  # neither concepts nor roles: no marker
        for rule in ("`<pack>::<Name>`", "`provides.roleBindings`", "access rule"):
            self.assertIn(rule, text)

    def test_no_catalog_no_section(self):
        self.assertEqual(engine.pack_catalog_text(None), "")
        self.assertEqual(engine.pack_catalog_text({"packs": []}), "")

    # --- D-8: the directive, and the Manager choosing the packs that fit the request --------------------------

    @staticmethod
    def _big_catalog() -> dict:
        repo = "https://github.com/MarceloGiazzon/NPR.git"

        def pack(name, desc, concepts=(), roles=(), needs=()):
            entry = {"pack": name, "version": "1.0.0", "description": desc,
                     "from": f"git+{repo}//packs/{name}@{name}-1.0.0"}
            if concepts:
                entry["concepts"] = list(concepts)
            if roles:
                entry["roles"] = list(roles)
            if needs:
                entry["needs"] = list(needs)
            return entry

        filler = [pack(f"filler{i}", "Unrelated housekeeping tools") for i in range(10)]
        return {"repository": repo, "packs": filler + [
            pack("appointments", "Book and manage appointments", ["Appointment"], ["scheduler"], ["contacts"]),
            pack("contacts", "Organizations, people, addresses", ["Person"]),
            pack("invoicing", "Issue invoices and track payments", ["Invoice"], ["accountant"])]}

    def test_the_directive_is_in_every_catalog_section(self):
        for text in (engine.pack_catalog_text(CATALOG), engine.pack_catalog_text(CATALOG, "any ask at all")):
            self.assertIn("Use a pack when it already does what the request asks", text)
            self.assertIn("do not re-declare its concepts", text)
            self.assertIn("model that part inline and say so", text)

    def test_a_small_catalog_is_listed_whole_even_with_an_ask(self):
        text = engine.pack_catalog_text(CATALOG, "contacts for my clinic")
        self.assertNotIn("Packs chosen for this request", text)
        self.assertIn("- sales 2.0.0", text)

    def test_a_big_catalog_shows_only_the_packs_that_fit_the_request_and_their_dependencies(self):
        text = engine.pack_catalog_text(self._big_catalog(), "A clinic that books appointments and sends invoices")
        self.assertIn("Packs chosen for this request (13 exist", text)
        for name in ("appointments", "invoicing", "contacts"):   # contacts: appointments needs it
            self.assertEqual(text.count(f"### {name} 1.0.0"), 1, name)       # each pack is described once ...
            self.assertEqual(text.count(f"//packs/{name}@{name}-1.0.0"), 1, name)   # ... with its own `from` once
        self.assertNotIn("filler", text)
        self.assertIn("- roles (bind them all): scheduler", text)
        self.assertIn("- roles (bind them all): accountant", text)
        self.assertIn("- brings with it: contacts", text)
        self.assertIn("A pack that \"brings\" others only works when each of those is in your `packs[]` too.", text)

    def test_when_the_relay_adds_what_a_pack_needs_the_ai_is_not_asked_to_list_it(self):
        text = engine.pack_catalog_text(self._big_catalog(), "A clinic that books appointments", completes=True)
        self.assertIn("NPDev adds the packs a pack needs.", text)
        self.assertNotIn("only works when", text)
        self.assertIn("### contacts 1.0.0 - Organizations, people, addresses (comes with appointments)", text)
        whole = engine.pack_catalog_text(self._big_catalog(), completes=True)
        self.assertNotIn("also import", whole)
        self.assertIn("NPDev adds the packs a pack needs.", whole)

    def test_a_request_that_matches_no_pack_falls_back_to_the_whole_list(self):
        text = engine.pack_catalog_text(self._big_catalog(), "Quero uma clinica com agenda de consultas")
        self.assertNotIn("Packs chosen for this request", text)
        self.assertIn("- filler3 1.0.0", text)

    def test_no_ask_means_the_whole_list(self):
        text = engine.pack_catalog_text(self._big_catalog())
        self.assertNotIn("Packs chosen for this request", text)
        self.assertIn("- filler9 1.0.0", text)

    def test_the_choice_is_deterministic_best_first_and_capped(self):
        catalog = self._big_catalog()
        crowded = [dict(e, description="Appointments and invoices") for e in catalog["packs"][:10]] + catalog["packs"][10:]
        first = [e["pack"] for e in engine.select_catalog_entries(crowded, "appointments invoices")]
        again = [e["pack"] for e in engine.select_catalog_entries(crowded, "appointments invoices")]
        self.assertEqual(first, again)
        self.assertEqual(first[:2], ["appointments", "invoicing"])   # id words outweigh description words
        self.assertLessEqual(len([n for n in first if n.startswith("filler")]), engine.CATALOG_PICK_MAX - 2)
        self.assertEqual(engine.select_catalog_entries(crowded, "the and for"), [])   # stop words alone pick nothing

    def test_a_chosen_pack_brings_what_its_own_dependencies_need(self):
        entries = [{"pack": "shipping", "description": "Ship parcels", "needs": ["inventory"]},
                   {"pack": "inventory", "description": "Warehouses", "needs": ["products"]},
                   {"pack": "products", "description": "Register of things"},
                   {"pack": "unrelated", "description": "Something else"}]
        chosen = [e["pack"] for e in engine.select_catalog_entries(entries, "ship my parcels")]
        self.assertEqual(chosen, ["shipping", "inventory", "products"])

    def test_words_that_most_packs_use_do_not_crowd_out_the_pack_the_request_is_about(self):
        # REG-414: "I am the manager and see everything" outweighed "how many units of each product are left"
        chatter = "A manager keeps the records and sees them; nothing is ever lost, never."
        entries = [{"pack": f"other{i:02d}", "description": chatter, "roles": ["manager"]} for i in range(20)]
        entries.append({"pack": "inventory", "description": "Warehouses and a stock ledger",
                        "concepts": ["StockItem", "Warehouse"]})
        ask = ("I know how many units of each item are left, and which are running low. I am the manager and see "
               "everything; I keep my records, and the same groomer must never have two appointments.")
        chosen = [e["pack"] for e in engine.select_catalog_entries(entries, ask, limit=3)]
        self.assertEqual(chosen, ["inventory"])

    # --- L1 cards of the chosen packs (FORM P7: the Manager picks, the AI reads the few cards that matter) -----------------

    CARD = {"id": "appointments", "version": "1.0.0", "need": "Book and manage appointments",
            "provides": {"concepts": ["Appointment(startsAt, status:BOOKED|DONE)"], "roles": ["scheduler -> writes Appointment"],
                         "events": ["AppointmentBooked", "AppointmentDone"]},
            "use": '{"from": "git+x//packs/appointments@appointments-1.0.0"}', "limit": "No recurring bookings.",
            "requires": ["contacts"]}

    def test_the_cards_of_the_chosen_packs_follow_the_list(self):
        text = engine.pack_catalog_text(self._big_catalog(), "A clinic that books appointments", {"appointments": self.CARD})
        self.assertIn("### appointments 1.0.0 - Book and manage appointments", text)
        self.assertIn("- concepts: Appointment(startsAt, status:BOOKED|DONE)", text)
        self.assertIn("- roles (bind them all): scheduler writes Appointment", text)
        self.assertNotIn("AppointmentDone", text)   # events are not something an app model writes down
        self.assertIn("- brings with it: contacts", text)
        self.assertIn('- add to the model root: {"packs":[{"from":"git+x//packs/appointments@appointments-1.0.0"}]}', text)
        self.assertIn("- limit: No recurring bookings.", text)
        self.assertLess(text.index("### appointments"), text.index("### contacts"))   # chosen first, then what it needs

    def test_a_card_published_with_provides_inside_the_pack_entry_is_shown_as_the_contract_says(self):
        # the cards already public carry `{"from": ..., "provides": ...}`; the AI copied that into packs[]
        old = dict(self.CARD, use='{"from": "git+x//packs/appointments@appointments-1.0.0", '
                                  '"provides": {"roleBindings": {"scheduler": "<YourRole>"}}}')
        line = next(one for one in engine.card_text(old).splitlines() if '"from"' in one)
        fragment = json.loads(line[line.index("{"):])
        self.assertEqual(fragment["packs"], [{"from": "git+x//packs/appointments@appointments-1.0.0"}])
        self.assertEqual(fragment["provides"], {"roleBindings": {"scheduler": "<YourRole>"}})
        again = engine.card_text(dict(self.CARD, use=line[line.index("{"):]))   # the new shape is left as it is
        self.assertIn(line[line.index("{"):], again)

    def test_without_cards_the_section_is_what_it_was(self):
        big = self._big_catalog()
        ask = "A clinic that books appointments"
        self.assertEqual(engine.pack_catalog_text(big, ask), engine.pack_catalog_text(big, ask, {}))
        # with no published card the catalog's own entry is the card
        self.assertIn("- concepts: Appointment\n- roles (bind them all): scheduler", engine.pack_catalog_text(big, ask))

    def test_a_card_of_a_pack_that_was_not_chosen_is_not_shown(self):
        other = dict(self.CARD, id="filler3", need="Unrelated")
        text = engine.pack_catalog_text(self._big_catalog(), "A clinic that books appointments", {"filler3": other})
        self.assertNotIn("### filler3", text)

    def test_a_whole_catalog_shows_no_cards(self):
        text = engine.pack_catalog_text(CATALOG, "contacts for my clinic", {"contacts": dict(self.CARD, id="contacts")})
        self.assertNotIn("### ", text)

    def test_fetch_cards_reads_each_card_and_skips_what_it_cannot(self):
        class Reply:
            def __init__(self, body):
                self.body = body

            def __enter__(self):
                return self

            def __exit__(self, *exc):
                return False

            def read(self):
                return self.body

        seen = []

        def fake_open(request, timeout=None):
            seen.append(request.full_url)
            if request.full_url.endswith("/appointments.json"):
                return Reply(json.dumps(self.CARD).encode("utf-8"))
            if request.full_url.endswith("/contacts.json"):
                return Reply(json.dumps(dict(self.CARD, id="somebody-else")).encode("utf-8"))   # wrong id: not trusted
            raise OSError("no such card")

        with mock.patch("urllib.request.urlopen", fake_open):
            got = engine.fetch_cards("https://example.invalid/NPR/main/catalog-index.json", ["appointments", "contacts", "invoicing"])
        self.assertEqual(list(got), ["appointments"])
        self.assertEqual(seen[0], "https://example.invalid/NPR/main/catalog/cards/appointments.json")

    def test_with_pack_catalog_fetches_cards_only_for_the_chosen_packs(self):
        with mock.patch.object(npdev_cli, "_load_pack_catalog", return_value=(self._big_catalog(), {"status": "fresh"})),                 mock.patch.object(engine, "fetch_cards", return_value={"appointments": self.CARD}) as fetched:
            text, manifest = engine.with_pack_catalog("bundle\n", {"bytes": 7, "sections": []}, "A clinic that books appointments")
        asked = fetched.call_args[0][1]
        self.assertIn("appointments", asked)
        self.assertNotIn("filler0", asked)
        self.assertIn("### appointments 1.0.0", text)
        self.assertEqual(manifest["bytes"], len(text.encode("utf-8")))

    def test_with_pack_catalog_does_not_touch_the_network_for_a_small_catalog(self):
        with mock.patch.object(npdev_cli, "_load_pack_catalog", return_value=(CATALOG, {"status": "fresh"})),                 mock.patch.object(engine, "fetch_cards") as fetched:
            engine.with_pack_catalog("bundle\n", {"bytes": 7, "sections": []}, "contacts for my clinic")
        fetched.assert_not_called()

    def test_offline_with_nothing_cached_leaves_the_bundle_alone(self):
        with mock.patch.object(npdev_cli, "_load_pack_catalog", side_effect=npdev_cli.CliError("no cache")):
            self.assertEqual(engine.with_pack_catalog("bundle\n", {"bytes": 7}), ("bundle\n", {"bytes": 7}))

    def test_the_section_is_appended_and_the_manifest_follows(self):
        with mock.patch.object(npdev_cli, "_load_pack_catalog", return_value=(CATALOG, {"status": "fresh"})):
            text, manifest = engine.with_pack_catalog("bundle\n", {"bytes": 7, "sections": []})
        self.assertTrue(text.startswith("bundle\n\n## Pack catalog"))
        self.assertEqual(manifest["bytes"], len(text.encode("utf-8")))
        self.assertEqual(manifest["sections"][-1]["title"], "Pack catalog")


def _git(cwd: Path, *cmd: str) -> None:
    subprocess.run(["git", "-c", "user.name=npdev-test", "-c", "user.email=npdev-test@example.com", *cmd],
                   cwd=str(cwd), check=True, capture_output=True, text=True)


@unittest.skipUnless(shutil.which("git") and npdev_cli.java_launcher() is not None, "git and Java are needed")
class RealResolutionTests(unittest.TestCase):
    """A real `git+file://` pack repo through the real Gradle-backed `pack update` (no network)."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = Path(self.tmp.name)
        repo = self.dir / "npr"
        (repo / "packs" / "widgets").mkdir(parents=True)
        (repo / "packs" / "widgets" / "pack.json").write_text(json.dumps({
            "dslVersion": "3.0.0", "pack": "widgets", "version": "1.0.0",
            "concepts": [{"name": "Widget", "fields": [{"name": "id", "type": "uuid", "id": True, "required": True}]}],
        }), encoding="utf-8")
        _git(repo, "init", "--quiet", "--initial-branch=main")
        _git(repo, "add", "-A")
        _git(repo, "commit", "--quiet", "-m", "v1")
        _git(repo, "tag", "widgets-1.0.0")
        self.prefix = f"git+{repo.resolve().as_uri()}"
        self.model = json.loads(model_with_packs({"from": f"{self.prefix}//packs/widgets@widgets-1.0.0"}))
        self.staged = self.dir / "stage" / "model.json"
        self.staged.parent.mkdir()
        self.staged.write_text(json.dumps(self.model), encoding="utf-8")
        patcher = mock.patch.dict(os.environ, {"NPDEV_PACK_CACHE_ROOT": str(self.dir / "pack-cache")})
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_an_unsigned_pack_outside_the_trust_rule_is_refused(self):
        with mock.patch.object(npdev_cli, "_load_pack_trust_defaults", return_value=[]):
            with self.assertRaises(files_mod.PackError) as raised:
                files_mod.resolve_packs(self.staged, self.model)
        self.assertIn("widgets", str(raised.exception))
        self.assertFalse((self.staged.parent / "npdev.lock").exists(), "a refused pack leaves no lock behind")

    def test_the_trust_rule_lets_the_same_pack_in_and_the_lock_records_it(self):
        rule = [{"id": "fixture", "match": self.prefix, "until": "2999-12-31"}]
        with mock.patch.object(npdev_cli, "_load_pack_trust_defaults", return_value=rule):
            text = files_mod.resolve_packs(self.staged, self.model)
        lock = json.loads(text)
        self.assertEqual(lock["packs"]["widgets"]["signature"]["acceptedBy"], "trust-defaults:fixture")




class UnboundRolesHintTests(unittest.TestCase):
    """REG-332 stand-in 2026-11-19: the composer names ONE unbound pack role per run; the relay names them all at once."""

    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        cache = self.tmp / "home" / "packs" / "sha256" / "abc"
        cache.mkdir(parents=True)
        (cache / "pack.json").write_text("{\"a\": \"role('salesManager')\", \"b\": \"role('salesRep')\"}", encoding="utf-8")
        self.model_dir = self.tmp / "stage"
        (self.model_dir / "packs" / "contacts").mkdir(parents=True)
        (self.model_dir / "packs" / "contacts" / "pack.json").write_text("{\"c\": \"role('accountant')\"}", encoding="utf-8")
        lock = {"packs": {"sales": {"sourcePath": "sha256/abc/pack.json"},
                          "contacts": {"sourcePath": "packs/contacts/pack.json"}}}
        (self.model_dir / "npdev.lock").write_text(json.dumps(lock), encoding="utf-8")
        self.model_path = self.model_dir / "model.json"
        self.line = (str(cache / "pack.json") + " /packs: pack 'sales' references role('salesManager'), which the app does not "
                     "declare in provides.roleBindings.'salesManager' -- composition refuses")

    def test_every_role_the_imported_packs_name_is_listed_at_once(self):
        hint = engine._unbound_roles_hint(self.model_path, {}, [self.line])
        self.assertIsNotNone(hint)
        for name in ("accountant", "salesManager", "salesRep"):
            self.assertIn(name, hint)

    def test_roles_the_answer_already_binds_are_left_out(self):
        model = {"provides": {"roleBindings": {"salesManager": "SalesManager"}}}
        hint = engine._unbound_roles_hint(self.model_path, model, [self.line])
        self.assertIn("accountant", hint)
        self.assertNotIn("salesManager,", hint)
        self.assertNotIn("salesManager", hint.split(":")[-1])

    def test_nothing_to_add_for_a_single_missing_role_or_another_failure(self):
        model = {"provides": {"roleBindings": {"salesManager": "A", "salesRep": "B"}}}
        self.assertIsNone(engine._unbound_roles_hint(self.model_path, model, [self.line]))
        self.assertIsNone(engine._unbound_roles_hint(self.model_path, {}, ["$.concepts: something else is wrong"]))

    def test_no_lock_means_no_hint(self):
        (self.model_dir / "npdev.lock").unlink()
        self.assertIsNone(engine._unbound_roles_hint(self.model_path, {}, [self.line]))


if __name__ == "__main__":
    unittest.main()
