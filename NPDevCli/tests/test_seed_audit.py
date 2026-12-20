"""`npdev pack workshop seed-audit` (npdev_seed_audit): every signal with a synthetic populate run that triggers it AND one that must not,
the format validators, the row/PUT/id reconstruction, the chains of an app, the 4 KB digest, the triage thresholds, the command, and one
real case (a reduced back-office run, tests/fixtures/seed_audit/back_office_min). Offline: no app, no AI, no Mockuper."""

from __future__ import annotations

import contextlib
import io
import json
import shutil
import sys
import tempfile
import types
import unittest
import uuid
from pathlib import Path

CLI_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CLI_DIR))
import npdev_seed_audit as audit  # noqa: E402

FIXTURE = Path(__file__).resolve().parent / "fixtures" / "seed_audit" / "back_office_min"
GOOD_CPF, GOOD_CNPJ = "529.982.247-25", "11.222.333/0001-81"


def rid(table: str, i: int) -> str:
    return str(uuid.uuid5(uuid.NAMESPACE_URL, f"{table}/{i}"))


def prop(kind="string", **extra) -> dict:
    return {"type": kind, **extra}


class Workshop:
    """A throw-away workshop root with one object's populate run built from {table: (props, [body, ...])}."""

    def __init__(self, test: unittest.TestCase):
        self.root = Path(tempfile.mkdtemp(prefix="seed-audit-"))
        test.addCleanup(shutil.rmtree, self.root, True)

    def run(self, tables: dict, obj_id="demo@1.0.0", stamp="20261207-000001", puts=None, members=None, required=None, pack=None) -> audit.Run:
        folder = self.root / "runs" / obj_id / stamp / "populate"
        folder.mkdir(parents=True, exist_ok=True)
        schemas, requests, created = {}, [], []
        for table, (props, rows) in tables.items():
            schemas[table] = {"type": "object", "properties": {"id": prop(format="uuid", readOnly=True), **props},
                              "required": (required or {}).get(table, []), "x-npdev-pack": (pack or table.split("__")[0])}
            for i, body in enumerate(rows):
                requests.append({"table": table, "method": "POST", "path": f"/api/concepts/{table}", "body": body, "as": "admin"})
                created.append({"table": table, "local_key": [f"k{i}"], "remote_id": rid(table, i), "delete": "x", "as": "admin"})
        for table, i, body in (puts or []):
            requests.append({"table": table, "method": "PUT", "path": f"/api/concepts/{table}/{rid(table, i)}", "body": body, "as": "admin"})
        (folder / "requests.jsonl").write_text("\n".join(json.dumps(r) for r in requests) + "\n", encoding="utf-8")
        (folder / "created.jsonl").write_text("\n".join(json.dumps(c) for c in created) + "\n", encoding="utf-8")
        (folder / "api-docs.json").write_text(json.dumps({"openapi": "3.0.1", "components": {"schemas": schemas}}), encoding="utf-8")
        if members is not None:
            (folder / "solution").mkdir(exist_ok=True)
            (folder / "solution" / "solution.json").write_text(json.dumps({"members": [{"pack": m} for m in members]}), encoding="utf-8")
        return audit.Run(obj_id, stamp, folder)


def signals(result: dict, name: str) -> list[dict]:
    return [s for s in result["signals"] if s["signal"] == name]


class Base(unittest.TestCase):
    def setUp(self):
        self.ws = Workshop(self)

    def audit_text(self, values: list, column="note", locale="pt_BR", **extra) -> dict:
        rows = [{column: v} for v in values]
        return audit.audit_run(self.ws.run({"demo__Thing": ({column: prop(**extra)}, rows)}), locale)


class ValidatorTests(unittest.TestCase):
    def test_cpf_and_cnpj_check_digits(self):
        self.assertTrue(audit.valid_cpf(GOOD_CPF))
        self.assertTrue(audit.valid_cpf("52998224725"))
        self.assertFalse(audit.valid_cpf("529.982.247-26"))
        self.assertFalse(audit.valid_cpf("111.111.111-11"))
        self.assertTrue(audit.valid_cnpj(GOOD_CNPJ))
        self.assertFalse(audit.valid_cnpj("11.222.333/0001-82"))
        self.assertFalse(audit.valid_cnpj("00000000000000"))

    def test_phone_needs_a_real_area_code_and_the_right_length(self):
        for good in ("(11) 98765-4321", "+55 21 91234-5678", "1133334444", "5511987654321"):
            self.assertTrue(audit.valid_phone(good), good)
        for bad in ("(393)424-7961x46344", "+1-289-461-6460x15719", "(10) 98765-4321", "12345", "(11) 88765-4321"):
            self.assertFalse(audit.valid_phone(bad), bad)

    def test_plate_cep_pix(self):
        self.assertTrue(audit.valid_plate("ABC-1234") and audit.valid_plate("BRA2E19"))
        self.assertFalse(audit.valid_plate("AB-12345"))
        self.assertTrue(audit.format_ok("cep", "01310-100") and not audit.format_ok("cep", "20345"))
        self.assertTrue(audit.valid_pix("a@example.com") and audit.valid_pix(GOOD_CPF) and audit.valid_pix("+5511987654321"))
        self.assertTrue(audit.valid_pix(str(uuid.uuid4())))
        self.assertFalse(audit.valid_pix("45.892.110/0001-99"))

    def test_column_kind_reads_whole_words(self):
        self.assertIsNone(audit.column_kind("bodyTemplate", {}))          # "plate" inside "template"
        self.assertIsNone(audit.column_kind("externalTemplateId", {}))
        self.assertEqual(audit.column_kind("vehiclePlate", {}), "plate")
        self.assertEqual(audit.column_kind("postalCode", {}), "cep")
        self.assertEqual(audit.column_kind("payoutPixKey", {}), "pix")
        self.assertEqual(audit.column_kind("customerCpf", {}), "cpf")
        self.assertEqual(audit.column_kind("cpfCnpj", {}), "cpf_cnpj")
        self.assertEqual(audit.column_kind("taxId", {}), "cpf_cnpj")      # the catalogue's own name for it; an 8-digit one passed before
        self.assertIsNone(audit.column_kind("taxRate", {}))
        self.assertEqual(audit.column_kind("whatever", {"x-npdev-domain": "phone-br::Phone"}), "phone")
        self.assertEqual(audit.column_kind("whatever", {"x-npdev-domain": "vehicle-plate::Plate"}), "plate")

    def test_file_stem_is_safe_on_windows(self):
        self.assertEqual(audit.file_stem("app:clinic-suite"), "app--clinic-suite")
        self.assertEqual(audit.file_stem("approval-tiers@1.0.1"), "approval-tiers@1.0.1")


class TextSignalTests(Base):
    def test_junk_and_placeholder(self):
        r = self.audit_text(["Maria Souza", "probe 7", "alice", "Joao Lima", "z3", "Bob", "Alice"], column="name")
        self.assertEqual(signals(r, "junk")[0]["count"], 3)
        self.assertEqual(signals(r, "junk")[0]["severity"], "red")
        r = self.audit_text(["Maria Souza", "n/a", "string", "null"], column="name")
        self.assertEqual(signals(r, "placeholder")[0]["count"], 3)

    def test_ordinary_portuguese_is_not_junk(self):
        r = self.audit_text(["Teste de glicemia", "Alice Moraes", "Consulta de rotina", "Bobó de camarão"], column="name")
        self.assertEqual(signals(r, "junk"), [])
        self.assertEqual(r["triage"], "GREEN")

    def test_lorem_is_red_when_mostly_filler_and_amber_when_stray(self):
        filler = "Sunt excepturi quos modi repudiandae aliquam aspernatur."
        r = self.audit_text([filler, filler + " ", "Pagamento do aluguel de junho."], column="notes")
        self.assertEqual((signals(r, "lorem")[0]["count"], signals(r, "lorem")[0]["severity"]), (2, "red"))
        r = self.audit_text([filler, "Pagamento de junho.", "Compra de material.", "Reunião com cliente."], column="notes")
        self.assertEqual(signals(r, "lorem")[0]["severity"], "amber")

    def test_mojibake_and_replacement_char(self):
        r = self.audit_text(["RecuperaÃ§Ã£o de dados", "Recupera��o", "AÇÃO JUDICIAL"], column="title")
        self.assertEqual(signals(r, "mojibake")[0]["count"], 2)

    def test_email_outside_example_is_red(self):
        r = self.audit_text(["ana@example.com", "joao@gmail.com", "x@example.org", "y@empresa.com.br"], column="contact")
        self.assertEqual(signals(r, "email")[0]["count"], 2)

    def test_secret_shaped_values(self):
        r = self.audit_text(["AKIAABCDEFGHIJKLMNOP", "sk-" + "a" * 24, "plain text"], column="token")
        self.assertEqual(signals(r, "secret")[0]["count"], 2)
        self.assertEqual(signals(r, "secret")[0]["example"], "<redacted>")

    def test_english_only_in_a_pt_locale_and_only_with_two_function_words(self):
        english = ["Peer-to-peer transfer for the merchandise", "Payment to the supplier for this order", "Invoice for the services of your team"]
        self.assertEqual(signals(self.audit_text(english, column="description"), "english")[0]["count"], 3)
        self.assertEqual(signals(self.audit_text(english, column="description", locale="en_US"), "english"), [])
        criteria = ["status = ativo AND canal = 'SMS' AND nome = 'maiores'"] * 3     # an expression, not an English sentence
        self.assertEqual(signals(self.audit_text(criteria, column="criteria"), "english"), [])
        self.assertEqual(signals(self.audit_text(["Aut at facilis at."] * 3, column="notes"), "english"), [])

    def test_truncation_needs_words_and_the_maximum_length(self):
        cut = ["Pagamento referente ao contrato de manuten", "Reunião de alinhamento sobre o orcame"]
        r = self.audit_text(cut, column="notes", maxLength=len(cut[0]))
        self.assertEqual(signals(r, "truncated")[0]["count"], 1)
        digest = "9537562ce6341c6c0b4d31a52fbf7610e169aa3c335c921590e863b3ab1ad5f0"
        self.assertEqual(signals(self.audit_text([digest] * 3, column="checksum", maxLength=64), "truncated"), [])

    def test_sequence_flags_item_n_but_not_ids_or_codes(self):
        r = self.audit_text(["Item 1", "Item 2", "Item 3", "Item 4", "Cliente especial"], column="name")
        self.assertEqual(signals(r, "sequence")[0]["count"], 4)
        self.assertEqual(signals(self.audit_text(["agente_01", "agente_02", "agente_03", "agente_04", "agente_05"], column="assignedAgentId"), "sequence"), [])
        self.assertEqual(signals(self.audit_text(["Item 1", "Item 2", "Item 3"], column="name"), "sequence"), [])   # fewer than 5 values

    def test_enum_columns_are_not_text_checked(self):
        r = self.audit_text(["NONE", "null", "SOME"], column="noticeGiven", enum=["NONE", "null", "SOME"])
        self.assertEqual(r["signals"], [])

    def test_short_text_in_a_name_column(self):
        r = self.audit_text(["Booking.com", "ex", "Airbnb"], column="channelName", maxLength=80)
        self.assertEqual(signals(r, "short_text")[0]["count"], 1)


class FormatSignalTests(Base):
    def test_cpf_cnpj_rates_decide_the_severity(self):
        good = [GOOD_CPF] * 19
        r = self.audit_text(good + ["529.982.247-26"], column="customerCpf")                      # 1/20 = 5%: not above the limit
        self.assertEqual((signals(r, "cpf")[0]["count"], signals(r, "cpf")[0]["severity"]), (1, "amber"))
        r = self.audit_text(good[:10] + ["529.982.247-26"] * 3, column="customerCpf")             # 3/13
        self.assertEqual(signals(r, "cpf")[0]["severity"], "red")
        r = self.audit_text([GOOD_CNPJ, "11.222.333/0001-82"], column="supplierCnpj")
        self.assertEqual(signals(r, "cnpj")[0]["count"], 1)

    def test_phone_cep_plate_in_one_table(self):
        props = {"phone": prop(), "postalCode": prop(), "vehiclePlate": prop()}
        rows = [{"phone": "(11) 98765-4321", "postalCode": "01310-100", "vehiclePlate": "ABC1D23"},
                {"phone": "(393)424-7961x46344", "postalCode": "20345", "vehiclePlate": "ZZ-99"}]
        r = audit.audit_run(self.ws.run({"demo__Thing": (props, rows)}))
        for name in ("phone", "cep", "plate"):
            self.assertEqual(signals(r, name)[0]["count"], 1, name)

    def test_pix_key(self):
        r = self.audit_text(["a@example.com", "45.892.110/0001-99"], column="payoutPixKey")
        self.assertEqual(signals(r, "pix")[0]["count"], 1)


class ValueSignalTests(Base):
    def run_table(self, props, rows, **kw):
        return audit.audit_run(self.ws.run({"demo__Thing": (props, rows)}, **kw))

    def test_date_order_and_range_order(self):
        props = {"createdAt": prop(format="date-time"), "completedAt": prop(format="date-time"),
                 "minAmount": prop("number"), "maxAmount": prop("number")}
        rows = [{"createdAt": "2026-05-01T10:00:00-03:00", "completedAt": "2026-05-02T10:00:00-03:00", "minAmount": 10, "maxAmount": 50},
                {"createdAt": "2026-09-13T16:43:58-03:00", "completedAt": "2026-05-12T05:46:51-03:00", "minAmount": 90, "maxAmount": 20},
                {"createdAt": "2026-06-01T10:00:00-03:00", "completedAt": None, "minAmount": 5, "maxAmount": None}]
        r = self.run_table(props, rows)
        self.assertEqual((signals(r, "date_order")[0]["count"], signals(r, "date_order")[0]["of"]), (1, 2))
        self.assertEqual(signals(r, "date_order")[0]["severity"], "red")        # 1 of 2 rows compared
        self.assertEqual((signals(r, "range_order")[0]["count"], signals(r, "range_order")[0]["of"]), (1, 2))

    def test_state_fill_flags_a_decision_in_the_first_state(self):
        props = {"status": prop(enum=["PENDING", "APPROVED"]), "decidedBy": prop(), "decisionComment": prop(), "note": prop()}
        rows = [{"status": "PENDING", "decidedBy": "carlos", "decisionComment": "ok", "note": "a"},
                {"status": "PENDING", "decidedBy": None, "decisionComment": None, "note": "b"},
                {"status": "APPROVED", "decidedBy": "marta", "decisionComment": "bom", "note": "c"}]
        run = self.ws.run({"demo__Thing": (props, rows)})
        run.schemas["demo__Thing"]["x-npdev-lifecycle"] = {"field": "status", "initial": "PENDING"}
        found = signals(audit.audit_run(run), "state_fill")
        self.assertEqual(sorted(s["column"] for s in found), ["decidedBy", "decisionComment"])
        self.assertEqual((found[0]["count"], found[0]["of"], found[0]["severity"]), (1, 2, "red"))     # 1 of the 2 waiting rows
        self.assertNotIn("note", [s["column"] for s in found])                                          # not a decision column
        required = self.ws.run({"demo__Thing": (props, rows)}, stamp="20261207-000003", required={"demo__Thing": ["decidedBy"]})
        required.schemas["demo__Thing"]["x-npdev-lifecycle"] = {"field": "status", "initial": "PENDING"}
        self.assertEqual([s["column"] for s in signals(audit.audit_run(required), "state_fill")], ["decisionComment"])   # required: cannot be left empty

    def test_state_fill_stays_quiet_when_the_decisions_follow_the_state(self):
        props = {"status": prop(enum=["PENDING", "APPROVED"]), "decidedBy": prop()}
        rows = [{"status": "PENDING", "decidedBy": None}, {"status": "APPROVED", "decidedBy": "marta"}]
        run = self.ws.run({"demo__Thing": (props, rows)})
        run.schemas["demo__Thing"]["x-npdev-lifecycle"] = {"field": "status", "initial": "PENDING"}
        self.assertEqual(signals(audit.audit_run(run), "state_fill"), [])                                # positive control: clean data
        no_initial = self.ws.run({"demo__Thing": (props, [{"status": "PENDING", "decidedBy": "x"}])}, stamp="20261207-000002")
        no_initial.schemas["demo__Thing"]["x-npdev-lifecycle"] = {"field": "status"}
        self.assertEqual(signals(audit.audit_run(no_initial), "state_fill"), [])                         # no `initial` declared: nothing to compare

    def test_start_end_issue_due_and_prefixed_names(self):
        props = {"startDate": prop(format="date"), "endDate": prop(format="date"), "issueDate": prop(format="date"), "dueDate": prop(format="date"),
                 "periodStart": prop(format="date"), "periodEnd": prop(format="date")}
        rows = [{"startDate": "2026-03-01", "endDate": "2026-02-01", "issueDate": "2026-03-01", "dueDate": "2026-03-30",
                 "periodStart": "2026-01-01", "periodEnd": "2026-01-31"}]
        r = self.run_table(props, rows)
        self.assertEqual([s["column"] for s in signals(r, "date_order")], ["startDate/endDate"])

    def test_negative_numbers_except_in_signed_columns(self):
        props = {"quantity": prop("integer"), "balance": prop("number")}
        r = self.run_table(props, [{"quantity": -3, "balance": -10.5}, {"quantity": 4, "balance": 3}])
        self.assertEqual([s["column"] for s in signals(r, "negative")], ["quantity"])

    def test_constant_column_but_not_booleans_enums_status_or_currency(self):
        props = {"city": prop(), "active": prop("boolean"), "currency": prop(), "status": prop(enum=["A", "B"]), "n": prop("integer")}
        rows = [{"city": "Pelotas", "active": True, "currency": "BRL", "status": "A", "n": i} for i in range(6)]
        r = self.run_table(props, rows)
        self.assertEqual([s["column"] for s in signals(r, "constant")], ["city"])
        self.assertEqual(signals(r, "state_mix"), [])                                         # 6 rows < 8: state_mix waits for 8
        r = self.run_table(props, rows + [dict(rows[0], n=i) for i in range(6, 10)])
        self.assertEqual([s["column"] for s in signals(r, "state_mix")], ["status"])

    def test_state_mix_uses_the_lifecycle_field(self):
        run = self.ws.run({"demo__Thing": ({"phase": prop(enum=["NEW", "DONE", "LOST"])}, [{"phase": "NEW"}] * 9 + [{"phase": "DONE"}])})
        run.schemas["demo__Thing"]["x-npdev-lifecycle"] = {"field": "phase"}
        self.assertEqual(signals(audit.audit_run(run), "state_mix")[0]["column"], "phase")

    def test_all_null_optional_columns(self):
        props = {"name": prop(), "a": prop(), "b": prop(), "c": prop()}
        rows = [{"name": f"Maria {chr(65 + i)}"} for i in range(6)]
        r = self.run_table(props, rows, required={"demo__Thing": ["name"]})
        self.assertEqual((signals(r, "all_null")[0]["count"], signals(r, "all_null")[0]["of"]), (3, 3))

    def test_duplicates_ignore_unique_columns(self):
        props = {"code": prop(**{"x-npdev-unique": True}), "name": prop(), "city": prop()}
        rows = [{"code": "A1", "name": "Ana", "city": "Rio"}, {"code": "A2", "name": "Ana", "city": "Rio"}, {"code": "A3", "name": "Bia", "city": "Rio"}]
        self.assertEqual(signals(self.run_table(props, rows), "duplicates")[0]["count"], 1)


class ReconstructionTests(Base):
    def test_put_bodies_are_laid_over_the_post(self):
        run = self.ws.run({"demo__Order": ({"status": prop(), "total": prop("number")}, [{"status": "DRAFT", "total": 10}, {"status": "DRAFT", "total": 20}])},
                          puts=[("demo__Order", 1, {"status": "PAID"})])
        by_table, by_id = audit.load_rows(run)
        self.assertEqual([r["body"]["status"] for r in by_table["demo__Order"]], ["DRAFT", "PAID"])
        self.assertEqual(by_id[rid("demo__Order", 1)]["body"]["total"], 20)

    def test_count_mismatch_leaves_rows_without_ids_and_warns(self):
        run = self.ws.run({"demo__Order": ({"total": prop("number")}, [{"total": 1}, {"total": 2}])})
        (run.dir / "created.jsonl").write_text(json.dumps({"table": "demo__Order", "remote_id": "x"}) + "\n", encoding="utf-8")
        run = audit.Run(run.id, run.stamp, run.dir)
        by_table, by_id = audit.load_rows(run)
        self.assertEqual(len(by_table["demo__Order"]), 2)
        self.assertEqual(by_id, {})
        self.assertTrue(any("2 POST(s) but 1 created" in w for w in run.warnings))

    def test_a_bad_jsonl_line_is_skipped_with_a_warning(self):
        run = self.ws.run({"demo__Order": ({"total": prop("number")}, [{"total": 1}])})
        with open(run.dir / "requests.jsonl", "a", encoding="utf-8") as f:
            f.write("{not json\n")
        run = audit.Run(run.id, run.stamp, run.dir)
        self.assertEqual(len(run.requests), 1)
        self.assertTrue(any("not JSON" in w for w in run.warnings))


class StoryTests(Base):
    def chain_run(self, linked: bool, **kw):
        tables = {
            "leads__Lead": ({"name": prop()}, [{"name": f"Cliente {c}"} for c in "ABCD"]),
            "orders__Order": ({"lead": prop(format="uuid", **{"x-npdev-ref": "leads__Lead"}), "total": prop("number")},
                              [{"lead": rid("leads__Lead", i) if linked else None, "total": 10 + i} for i in range(4)]),
            "billing__Invoice": ({"order": prop(format="uuid", **{"x-npdev-ref": "orders__Order"}), "total": prop("number")},
                                 [{"order": rid("orders__Order", i) if linked else None, "total": 10 + i} for i in range(4)]),
        }
        return audit.audit_run(self.ws.run(tables, members=["leads", "orders", "billing"], **kw))

    def test_a_chain_across_three_packs_is_a_story(self):
        r = self.chain_run(True)
        self.assertEqual(r["kind"], "solution")
        self.assertEqual(r["chains"][0]["path"], ["leads__Lead", "orders__Order", "billing__Invoice"])
        self.assertEqual((r["chains"][0]["packs"], r["chains"][0]["anchors"]), (3, 4))
        self.assertEqual(signals(r, "no_story"), [])

    def test_a_composition_named_app_dash_is_an_app_and_any_other_is_a_solution(self):
        r = self.chain_run(True, obj_id="app-clinic-suite@1.0.0")
        self.assertEqual((r["kind"], r["id"]), ("app", "app-clinic-suite@1.0.0"))
        self.assertEqual(r["chains"][0]["packs"], 3)          # an app is answerable for the tables of its members, like a solution
        self.assertEqual(audit.brief_name("app-clinic-suite"), "clinic-suite")
        self.assertEqual(audit.brief_name("barbershop-sol"), "barbershop-sol")

    def test_unlinked_rows_are_no_story(self):
        r = self.chain_run(False)
        self.assertEqual(signals(r, "no_story")[0]["defect"], "D09")
        self.assertEqual(r["triage"], "AMBER")

    def hub_run(self, spread: bool):
        """One vehicle row that trips AND position pings point at: no descending chain is longer than 2 tables."""
        ref = prop(format="uuid", **{"x-npdev-ref": "fleet__Vehicle"})
        pings = "tracking__Ping" if spread else "rides__Ping"
        tables = {
            "fleet__Vehicle": ({"plate": prop()}, [{"plate": f"ABC-100{i}"} for i in range(4)]),
            "rides__Trip": ({"vehicle": ref, "km": prop("number")}, [{"vehicle": rid("fleet__Vehicle", i), "km": 10 + i} for i in range(4)]),
            pings: ({"vehicle": ref, "speed": prop("number")}, [{"vehicle": rid("fleet__Vehicle", i), "speed": 30 + i} for i in range(4)]),
        }
        return audit.audit_run(self.ws.run(tables, members=["fleet", "rides", "tracking"] if spread else ["fleet", "rides"]))

    def test_a_row_seen_from_two_other_packs_is_a_story_no_single_chain_shows(self):
        r = self.hub_run(True)
        chain = r["chains"][0]
        self.assertEqual(signals(r, "no_story"), [])
        self.assertEqual((chain["packs"], chain["anchors"]), (3, 4))
        self.assertEqual(len({t.split("__")[0] for t in chain["path"]}), 2)        # the descending chain alone is still 2 packs
        self.assertEqual(set(chain["around"]), {"fleet__Vehicle", "rides__Trip", "tracking__Ping"})

    def test_the_same_hub_with_both_neighbours_in_one_pack_is_still_no_story(self):
        r = self.hub_run(False)
        self.assertEqual(signals(r, "no_story")[0]["defect"], "D09")
        self.assertEqual(r["chains"][0]["packs"], 2)
        self.assertNotIn("around", r["chains"][0])

    def test_a_descending_chain_that_already_reaches_three_packs_carries_no_neighbourhood(self):
        self.assertNotIn("around", self.chain_run(True)["chains"][0])

    def test_a_plain_pack_has_no_chain_check(self):
        r = audit.audit_run(self.ws.run({"leads__Lead": ({"name": prop()}, [{"name": "Ana"}])}))
        self.assertEqual((r["kind"], r["chains"], signals(r, "no_story")), ("pack", [], []))


class TableCoverageTests(Base):
    def test_empty_own_table_of_a_pack_is_red_when_it_is_a_root(self):
        tables = {"clinic__Patient": ({"name": prop()}, [{"name": "Ana"}]), "clinic__Visit": ({"note": prop()}, [])}
        r = audit.audit_run(self.ws.run(tables, obj_id="clinic@1.0.0"))
        self.assertEqual((signals(r, "empty_table")[0]["count"], signals(r, "empty_table")[0]["severity"]), (1, "red"))

    def test_a_dependency_left_empty_is_not_the_packs_defect(self):
        tables = {"clinic__Patient": ({"name": prop()}, [{"name": "Ana"}]), "contacts__Address": ({"street": prop()}, [])}
        r = audit.audit_run(self.ws.run(tables, obj_id="clinic@1.0.0"))
        self.assertEqual(signals(r, "empty_table"), [])

    def test_builtin_packs_are_never_expected_to_have_rows(self):
        tables = {"clinic__Patient": ({"name": prop()}, [{"name": "Ana"}]), "identity__User": ({"name": prop()}, [])}
        r = audit.audit_run(self.ws.run(tables, obj_id="clinic@1.0.0", pack=None))
        self.assertEqual(signals(r, "empty_table"), [])

    def test_thin_tables_over_a_quarter(self):
        tables = {f"clinic__T{i}": ({"name": prop()}, [{"name": f"Ana {i}"}] * n) for i, n in enumerate((1, 1, 5, 6))}
        self.assertEqual(signals(audit.audit_run(self.ws.run(tables, obj_id="clinic@1.0.0")), "thin")[0]["count"], 2)


class DigestAndTriageTests(Base):
    def big_run(self):
        tables = {}
        for t in range(14):
            props = {f"c{c}": prop() for c in range(10)}
            tables[f"demo__Table{t:02d}"] = (props, [{f"c{c}": f"Valor longo numero {c} da linha {i} " * 3 for c in range(10)} for i in range(40)])
        return self.ws.run(tables)

    def test_the_digest_always_fits_4_kb_and_keeps_the_verdict_inputs(self):
        run = self.big_run()
        result = audit.audit_run(run)
        digest = audit.digest_of(result, run.schemas)
        raw = json.dumps(digest, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        self.assertLessEqual(len(raw), audit.DIGEST_LIMIT)
        for key in ("id", "kind", "triage", "rows", "signals", "signalsTotal"):
            self.assertIn(key, digest)
        self.assertEqual(digest["rows"], 14 * 40)

    def test_the_digest_samples_biggest_tables_without_ids_or_nulls(self):
        tables = {"demo__Small": ({"name": prop()}, [{"name": "Ana"}]),
                  "demo__Big": ({"name": prop(), "owner": prop(format="uuid", **{"x-npdev-ref": "demo__Small"}), "note": prop()},
                                [{"name": f"Bia {i}", "owner": rid("demo__Small", 0), "note": None} for i in range(9)])}
        run = self.ws.run(tables)
        result = audit.audit_run(run)
        digest = audit.digest_of(result, run.schemas)
        sample = digest["samples"]["demo__Big"]
        self.assertTrue(sample and all(set(row) == {"#", "name", "owner"} for row in sample))  # no id, no null; the reference stays as a link
        self.assertEqual([row["#"] for row in sample], [0, 3, 6, 8])                          # each row says its own n, so a link can be followed
        self.assertTrue(all(row["owner"] == "->Small#0" for row in sample))                   # row 0 of demo__Small
        self.assertEqual(digest["emptyCols"], {"demo__Big": ["note"]})                        # an omitted column is an empty one, and it says which

    def test_an_empty_column_needs_three_rows_and_80_percent(self):
        rows = [{"body": {"a": None, "b": "x", "c": None}} for _ in range(2)]
        self.assertEqual(audit.empty_columns(rows, {"properties": {"a": {}, "b": {}}}), [])   # two rows say nothing
        rows = [{"body": {"b": "x", "c": "y" if i == 0 else None}} for i in range(5)]
        self.assertEqual(audit.empty_columns(rows, {"properties": {"a": {}, "b": {}, "c": {}, "id": {}, "stamp": {"readOnly": True}}}), ["a", "c"])

    def test_watched_tables_come_first_with_their_counts_and_zero_when_missing(self):
        run = self.big_run()
        result = audit.audit_run(run)
        digest = audit.digest_of(result, run.schemas, watch=["demo__Gone", "demo__Table07", "demo__Table03"])
        self.assertEqual(list(digest["tables"])[:3], ["demo__Gone", "demo__Table07", "demo__Table03"])
        self.assertEqual((digest["tables"]["demo__Gone"], digest["tables"]["demo__Table07"]), (0, 40))
        self.assertLessEqual(len(json.dumps(digest, ensure_ascii=False, separators=(",", ":")).encode("utf-8")), audit.DIGEST_LIMIT)

    def test_brief_tables_are_the_chain_tables_of_an_app_or_solution_only(self):
        briefs = self.ws.root / "seed-quality" / "briefs"
        briefs.mkdir(parents=True)
        (briefs / "clinic-suite.json").write_text(json.dumps({"chains": [["a__A", "b__B"], ["b__B", "c__C"]]}), encoding="utf-8")
        self.assertEqual(audit.brief_tables(self.ws.root, "app-clinic-suite@1.0.0", "app"), ["a__A", "b__B", "c__C"])
        self.assertEqual(audit.brief_tables(self.ws.root, "clinic-suite@1.0.0", "pack"), [])
        self.assertEqual(audit.brief_tables(self.ws.root, "app-none@1.0.0", "app"), [])

    def test_clean_seed_is_green_and_each_colour_has_its_rule(self):
        r = self.audit_clean()
        self.assertEqual((r["triage"], r["signals"]), ("GREEN", []))
        self.assertEqual(audit.severity("junk", 1, 100, {}), "red")
        self.assertEqual(audit.severity("cpf", 1, 20, {}), "amber")
        self.assertEqual(audit.severity("cpf", 2, 20, {}), "red")
        self.assertEqual(audit.severity("constant", 5, 5, {}), "amber")
        self.assertEqual(audit.severity("empty_table", 1, 2, {"kind": "solution", "share": 0.2}), "info")
        self.assertEqual(audit.severity("nothing-known", 1, 1, {}), "info")

    def audit_clean(self):
        rows = [{"name": n, "city": c} for n, c in (("Maria Souza", "Pelotas"), ("João Lima", "Rio Grande"), ("Ana Prado", "Bagé"),
                                                      ("Carla Dias", "Pelotas"), ("Paulo Reis", "Jaguarão"), ("Lia Mota", "Pelotas"))]
        return audit.audit_run(self.ws.run({"demo__Customer": ({"name": prop(), "city": prop()}, rows)}))


class DiscoveryAndCommandTests(Base):
    def test_latest_run_is_the_newest_one_with_all_three_files(self):
        self.ws.run({"demo__A": ({"n": prop()}, [{"n": "x"}])}, stamp="20261201-000000")
        self.ws.run({"demo__A": ({"n": prop()}, [{"n": "x"}])}, stamp="20261203-000000")
        (self.ws.root / "runs" / "demo@1.0.0" / "20261205-000000").mkdir()                              # newest, but no populate files
        self.assertEqual(audit.latest_populate_run(self.ws.root / "runs", "demo@1.0.0")[0], "20261203-000000")
        self.assertIsNone(audit.latest_populate_run(self.ws.root / "runs", "nobody@1.0.0"))

    def test_latest_flags_mark_the_newest_version_of_each_pack(self):
        flags = audit.latest_flags(["a@1.0.0", "a@1.0.10", "a@1.0.9", "b@2.0.0"])
        self.assertEqual(flags, {"a@1.0.0": False, "a@1.0.10": True, "a@1.0.9": False, "b@2.0.0": True})

    def test_the_command_writes_audit_digest_and_triage(self):
        clean = [{"note": n} for n in ("Compra de material", "Pagamento de junho", "Reuniao com cliente")]
        self.ws.run({"demo__Thing": ({"note": prop()}, [{"note": "probe 1"}] + clean[:2])}, obj_id="demo@1.0.0")
        self.ws.run({"demo__Thing": ({"note": prop()}, clean)}, obj_id="demo@1.0.1")
        args = types.SimpleNamespace(ids=[], all=True, list="red", locale="pt_BR", json=False, root=str(self.ws.root))
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = audit.main(None, args, "seed-audit")
        self.assertEqual(code, 0)
        text = out.getvalue()
        self.assertIn("GREEN 1  AMBER 0  RED 1", text)
        self.assertIn("demo@1.0.0", text)
        quality = self.ws.root / "seed-quality"
        index = json.loads((quality / "triage.json").read_text(encoding="utf-8"))
        self.assertEqual({o["id"]: (o["triage"], o["latestVersion"]) for o in index["objects"]},
                         {"demo@1.0.0": ("RED", False), "demo@1.0.1": ("GREEN", True)})
        self.assertTrue((quality / "audit" / "demo@1.0.0.json").is_file())
        self.assertLessEqual((quality / "digest" / "demo@1.0.0.json").stat().st_size, audit.DIGEST_LIMIT * 2)

    def test_a_named_object_without_a_populate_run_is_refused(self):
        args = types.SimpleNamespace(ids=["ghost@1.0.0"], all=False, list=None, locale="pt_BR", json=False, root=str(self.ws.root))
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(audit.main(None, args, "seed-audit"), 2)
        self.assertIn("refused", out.getvalue())


class RealCaseTests(unittest.TestCase):
    """The first real defects found in the back-office run, kept as a reduced fixture (4 tables, 32 rows)."""

    def setUp(self):
        self.root = Path(tempfile.mkdtemp(prefix="seed-audit-real-"))
        self.addCleanup(shutil.rmtree, self.root, True)
        folder = self.root / "runs" / "back-office@1.0.0" / "20261207-073123" / "populate"
        shutil.copytree(FIXTURE, folder)
        self.result = audit.audit_object(self.root, "back-office@1.0.0", write=False)

    def test_rows_and_foreign_keys_are_rebuilt_from_the_real_files(self):
        self.assertEqual(self.result["rows"], 8 + 8 + 15 + 1)
        run = audit.Run("back-office@1.0.0", "x", self.root / "runs" / "back-office@1.0.0" / "20261207-073123" / "populate")
        by_table, by_id = audit.load_rows(run)
        centers = {r["id"] for r in by_table["cost-centers__CostCenter"]}
        self.assertTrue(centers and all(r["body"]["costCenter"] in centers for r in by_table["cost-centers__Allocation"]))
        self.assertEqual(self.result["warnings"], [])

    def test_the_real_filler_text_is_found_and_the_rest_is_clean(self):
        lorem = signals(self.result, "lorem")
        self.assertEqual([(s["table"], s["column"], s["severity"]) for s in lorem], [("approvals__ApprovalRequest", "description", "red")])
        self.assertIn("excepturi", lorem[0]["example"])
        self.assertEqual(self.result["triage"], "RED")
        self.assertEqual([s["signal"] for s in self.result["signals"] if s["severity"] == "red"], ["lorem"])

    def test_the_tier_table_profile_shows_what_a_reader_must_judge(self):
        columns = self.result["tables"]["approval-tiers__ApprovalTier"]["columns"]
        self.assertEqual(columns["maxAmount"]["nulls"], 8)                    # an open ceiling on every tier
        self.assertEqual(columns["requiredApprovals"]["max"], 5)
        self.assertEqual(columns["approverRole"]["distinct"] > 1, True)


class AcceptedConstantsTests(Base):
    """Owner decision 2026-12-16: a constant column that is design (a year, an attachment, one channel) is listed in
    seed-audit-accepted.json with its reason; the signal stays in the report as info and no longer turns the object AMBER."""

    ROWS = [{"city": "Pelotas", "n": i} for i in range(6)]
    PROPS = {"city": prop(), "n": prop("integer")}

    def audited(self, accepted, obj_id="demo@1.0.0"):
        run = self.ws.run({"demo__Thing": (self.PROPS, self.ROWS)}, obj_id=obj_id)
        return audit.audit_run(run, accepted=accepted)

    def test_without_an_exception_a_constant_column_is_amber(self):
        r = self.audited({})
        self.assertEqual((r["triage"], [s["severity"] for s in signals(r, "constant")]), ("AMBER", ["amber"]))

    def test_an_accepted_constant_is_info_with_its_reason_and_the_object_turns_green(self):
        r = self.audited({("demo__Thing", "city"): {"reason": "one city by design", "objects": []}})
        sig = signals(r, "constant")[0]
        self.assertEqual((r["triage"], sig["severity"], sig["accepted"]), ("GREEN", "info", "one city by design"))
        self.assertEqual(audit.triage_line(r, True)["accepted"], 1)

    def test_an_exception_scoped_to_other_objects_does_not_apply(self):
        r = self.audited({("demo__Thing", "city"): {"reason": "x", "objects": ["other"]}})
        self.assertEqual(r["triage"], "AMBER")
        r = self.audited({("demo__Thing", "city"): {"reason": "x", "objects": ["demo"]}})
        self.assertEqual(r["triage"], "GREEN")

    def test_the_policy_file_may_only_accept_constants_and_every_entry_needs_a_reason(self):
        folder = Path(tempfile.mkdtemp(prefix="seed-accepted-"))
        self.addCleanup(shutil.rmtree, folder, True)
        bad = folder / "bad.json"
        for doc, needle in (({"state_mix": []}, "only `constant`"), ({"constant": [{"table": "t", "column": "c", "reason": " "}]}, "reason")):
            bad.write_text(json.dumps(doc), encoding="utf-8")
            with self.assertRaises(audit.AuditError) as caught:
                audit.load_accepted(bad)
            self.assertIn(needle, str(caught.exception))
        self.assertEqual(audit.load_accepted(folder / "missing.json"), {})

    def test_the_shipped_policy_is_valid_and_never_hides_state_or_empty_columns(self):
        accepted = audit.load_accepted()
        self.assertGreaterEqual(len(accepted), 20)
        self.assertTrue(all(rule["reason"] for rule in accepted.values()))
        doc = json.loads(audit.ACCEPTED_FILE.read_text(encoding="utf-8"))
        self.assertEqual([k for k in doc if not k.startswith("_")], ["constant"])


if __name__ == "__main__":
    unittest.main()
