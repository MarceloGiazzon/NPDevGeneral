"""`npdev pack workshop scan` and the scan inside `promote`: nothing private goes to the public pack repo (REG-370)."""

from __future__ import annotations

import json
import struct
import sys
import tempfile
import unittest
import zlib
from pathlib import Path

CLI_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CLI_DIR))
import npdev_pack_scrub as scrub  # noqa: E402
import npdev_pack_workshop as ws  # noqa: E402
sys.path.insert(0, str(Path(__file__).resolve().parent))
import test_pack_workshop_status as status_tests  # noqa: E402  (the module, not its class: unittest would collect the class)

# Built from parts so this file itself carries no secret-shaped or drive-path-shaped literal.
JWT = "eyJ" + "a" * 12 + "." + "b" * 12 + "." + "c" * 12
DRIVE = "D" + ":"


def _png(extra_chunk: bytes | None = None) -> bytes:
    def chunk(kind: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)
    header = struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0)
    body = chunk(b"IHDR", header) + (extra_chunk or b"") + chunk(b"IDAT", zlib.compress(b"\x00\x00\x00\x00")) + chunk(b"IEND", b"")
    return scrub.PNG_SIGNATURE + body


def _text_chunk(key: bytes, value: bytes) -> bytes:
    data = key + b"\x00" + value
    return struct.pack(">I", len(data)) + b"tEXt" + data + struct.pack(">I", zlib.crc32(b"tEXt" + data) & 0xFFFFFFFF)


class ScanTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.folder = Path(self._tmp.name) / "stage"
        self.folder.mkdir()
        self.addCleanup(self._tmp.cleanup)

    def put(self, name: str, text: str | bytes) -> Path:
        path = self.folder / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(text if isinstance(text, bytes) else text.encode("utf-8"))
        return path

    def rules(self, result: dict) -> list[str]:
        return sorted(f["rule"] for f in result["findings"])

    def test_a_clean_folder_reports_nothing(self):
        self.put("pack.json", json.dumps({"pack": "alpha", "version": "1.0.0", "description": "a pack"}))
        self.put("evidence/screens/home.png", _png())
        result = scrub.scan_folder(self.folder)
        self.assertEqual(result["findings"], [])
        self.assertEqual(result["files"], 2)

    def test_local_paths_are_found_in_plain_forward_slash_and_json_escaped_form_and_fixed_keeping_the_tail(self):
        workshop = Path(self._tmp.name) / "Workshop"
        win = DRIVE + "\\Work\\Build\\generated\\app-1\\x.log"
        self.put("evidence/logs/build.log", f"compiled {win}, then {DRIVE}/Work/Build/generated/app-2\n")
        self.put("handoff.json", json.dumps({"run": DRIVE + "\\Elsewhere\\runs\\r1"}))
        self.assertEqual(self.rules(scrub.scan_folder(self.folder)), ["local-path", "local-path", "local-path"])
        fixed = scrub.scan_folder(self.folder, {"build-root": DRIVE + "/Work/Build", "workshop-root": workshop}, fix=True)
        self.assertEqual(fixed["findings"], [])
        self.assertEqual((fixed["fixedFiles"], fixed["fixedPaths"]), (2, 3))
        log = (self.folder / "evidence/logs/build.log").read_text(encoding="utf-8")
        self.assertIn("compiled <build-root>/generated/app-1/x.log, then <build-root>/generated/app-2", log)
        handoff = json.loads((self.folder / "handoff.json").read_text(encoding="utf-8"))   # still valid JSON
        self.assertEqual(handoff["run"], "<local-path>")
        self.assertEqual(scrub.scan_folder(self.folder)["findings"], [])

    def test_fix_keeps_line_endings_and_a_trailing_full_stop(self):
        self.put("a.txt", f"see {DRIVE}\\Work\\Build\\x.\r\nnext line\r\n")
        scrub.scan_folder(self.folder, {"build-root": DRIVE + "/Work/Build"}, fix=True)
        self.assertEqual((self.folder / "a.txt").read_bytes(), b"see <build-root>/x.\r\nnext line\r\n")

    def test_secrets_are_reported_never_fixed_and_never_quoted_in_the_report(self):
        self.put("evidence/logs/start.log", f"Authorization: Bearer {JWT}\nplain line\n")
        result = scrub.scan_folder(self.folder, fix=True)
        self.assertTrue(set(self.rules(result)) <= {"auth-header", "bearer-or-basic", "jwt"} and result["findings"])
        self.assertEqual(result["fixedPaths"], 0)
        self.assertIn(JWT, (self.folder / "evidence/logs/start.log").read_text(encoding="utf-8"))   # not edited
        self.assertNotIn(JWT, json.dumps(result))
        report = scrub.format_report(result)
        self.assertNotIn(JWT, report)
        self.assertIn("FOUND:", report)
        self.assertIn("evidence/logs/start.log:1", report)
        self.assertEqual(result["findings"][0]["line"], 1)

    def test_reserved_example_addresses_pass_and_real_ones_do_not(self):
        self.put("probes/basic.json", '{"email": "paula@example.com", "other": "a@mail.example.org", "t": "x@corp.test"}')
        self.assertEqual(scrub.scan_folder(self.folder)["findings"], [])
        self.put("evidence/note.txt", "contact john.smith@realcompany.io today")
        self.assertEqual(self.rules(scrub.scan_folder(self.folder)), ["email"])

    def test_a_pack_version_after_an_at_sign_is_not_an_email(self):
        self.put("evidence/compose.txt", "composed accounting-br@1.0.1 and cpf-cnpj@1.0.1\n")
        self.assertEqual(scrub.scan_folder(self.folder)["findings"], [])

    def test_pack_vocabulary_is_not_a_credential_but_a_value_with_a_digit_is(self):
        self.put("evidence/exposure-matrix.json", '{"credentials": {"secret": "presentation"}, "identity_credentials": ["x"]}')
        self.put("evidence/classes.txt", "Credential: presentation\nsecret: presentation\n")
        self.assertEqual(scrub.scan_folder(self.folder)["findings"], [])
        self.put("evidence/logs/start.log", "password=hunter2x9\n")
        self.assertEqual(self.rules(scrub.scan_folder(self.folder)), ["key-value"])

    def test_png_text_chunks_are_found_but_a_plain_screenshot_is_not(self):
        self.put("evidence/screens/clean.png", _png())
        self.put("evidence/screens/tagged.png", _png(_text_chunk(b"Comment", b"made by someone")))
        result = scrub.scan_folder(self.folder)
        self.assertEqual([(f["rule"], f["file"], f["chunk"]) for f in result["findings"]],
                         [("png-metadata", "evidence/screens/tagged.png", "tEXt")])

    def test_the_demo_load_records_are_scanned_and_a_local_path_in_them_is_rewritten(self):
        # evidence/populate/requests.jsonl and created.jsonl are copied into the public site: they must be read like any other text
        self.put("evidence/populate/requests.jsonl", f'{{"as": "demo-manager", "header": "Authorization: Bearer {JWT}"}}\n')
        self.put("evidence/populate/created.jsonl", '{"table": "t", "note": "' + DRIVE + '/some/where/else/file.txt"}\n')
        result = scrub.scan_folder(self.folder, fix=True)
        self.assertEqual(result["unscanned"], {})
        self.assertTrue(set(self.rules(result)) <= {"auth-header", "bearer-or-basic", "jwt"} and result["findings"])
        self.assertTrue(all(f["file"] == "evidence/populate/requests.jsonl" for f in result["findings"]))
        self.assertIn("<local-path>", (self.folder / "evidence/populate/created.jsonl").read_text(encoding="utf-8"))

    def test_a_made_up_web_address_in_the_demo_rows_becomes_an_example_one_the_same_everywhere(self):
        # the generated rows carry addresses nobody chose; some are somebody's real site, and the public pages would link them to a demo
        rows = ('{"website": "https://www.realshop.com.br/", "other": "http://realshop.gov.br:8080/x?y=1"}\n'
                '{"website": "https://www.realshop.com.br/", "app": "http://localhost:18080/api", "ok": "https://acme.example.com/a"}\n')
        self.put("evidence/populate/requests.jsonl", rows)
        self.put("evidence/logs/build.log", "see https://docs.gradle.org/8.10/userguide\n")   # a tool's own link, not a row
        self.assertEqual(self.rules(scrub.scan_folder(self.folder)), ["web-address"] * 3)
        fixed = scrub.scan_folder(self.folder, fix=True)
        self.assertEqual((fixed["findings"], fixed["fixedFiles"], fixed["fixedAddresses"], fixed["fixedPaths"]), ([], 1, 3, 0))
        self.assertIn("3 web address(es)", scrub.format_report(fixed))
        self.assertEqual((self.folder / "evidence/populate/requests.jsonl").read_text(encoding="utf-8"),
                         '{"website": "https://realshop-com-br.example.com/", "other": "http://realshop-gov-br.example.com:8080/x?y=1"}\n'
                         '{"website": "https://realshop-com-br.example.com/", "app": "http://localhost:18080/api", "ok": "https://acme.example.com/a"}\n')
        self.assertIn("docs.gradle.org", (self.folder / "evidence/logs/build.log").read_text(encoding="utf-8"))

    def test_forbidden_file_names_and_unscanned_extensions(self):
        self.put(".env", "A=1")
        self.put("keys/server.PEM", "x")
        self.put("evidence/data.mv.db", "x")
        self.put("evidence/notes.xyz", "no rule reads this")
        result = scrub.scan_folder(self.folder)
        self.assertEqual(self.rules(result), ["forbidden-file"] * 3)
        self.assertEqual(result["unscanned"], {".xyz": 1})

    def test_unix_home_is_found_but_not_fixable(self):
        self.put("evidence/logs/start.log", "cwd /home/someone/work\n")
        result = scrub.scan_folder(self.folder, fix=True)
        self.assertEqual(self.rules(result), ["unix-user-home"])
        self.assertFalse(result["findings"][0]["fixable"])


class StagingSelectionTest(unittest.TestCase):
    def test_latest_only_takes_the_highest_version_numerically(self):
        with tempfile.TemporaryDirectory() as tmp:
            packs = Path(tmp)
            for pack, versions in {"a": ["1.0.0", "1.10.0", "1.9.0"], "b": ["2.0.0"]}.items():
                for v in versions:
                    (packs / pack / v).mkdir(parents=True)
                    (packs / pack / v / "pack.json").write_text("{}", encoding="utf-8")
            (packs / "a" / "notes").mkdir()
            pick = lambda **kw: [(p, v) for p, v, _ in scrub.staged_versions(packs, **kw)]  # noqa: E731
            self.assertEqual(pick(latest_only=True), [("a", "1.10.0"), ("b", "2.0.0")])
            self.assertEqual(pick(pack="a"), [("a", "1.0.0"), ("a", "1.9.0"), ("a", "1.10.0")])
            self.assertEqual(pick(pack="a", version="1.9.0"), [("a", "1.9.0")])
            self.assertEqual(scrub.scan_staging(packs, latest_only=True)["versions"], 2)


class PolicyTest(unittest.TestCase):
    def test_the_policy_loads_and_its_rules_exist_in_the_redaction_rules(self):
        policy = scrub.load_policy()
        ids = {rid for rid, _cls, _mask, _rx in scrub.npdev_redact_rules()}
        self.assertIn(policy["kv_rule"], ids)
        self.assertIn(policy["email_rule"], ids)
        self.assertTrue(policy["skip_rules"] <= ids)


class PromoteScrubTest(unittest.TestCase):
    """promote_pack scrubs what it stages. The fixtures are the promote tests' own (test_pack_workshop_status.StatusTest),
    used through an instance so its tests are not collected a second time."""

    def setUp(self):
        self.fixtures = status_tests.StatusTest("test_rung_of_rejected_verdict_is_the_highest_climbed")
        self.fixtures.setUp()
        self.addCleanup(self.fixtures.doCleanups)
        self.root = self.fixtures.root
        self.fixtures.pack("alpha")
        self.run = self.fixtures.run_with_results(screens=False)
        self.log = self.run / "consumer" / "logs" / "start.log"   # what the evidence builder copies into evidence/logs/

    def reviewed_verdicts(self):
        return [p for p in (self.root / "runs" / "alpha@1.0.0").glob("*/verdict.json")
                if json.loads(p.read_text(encoding="utf-8")).get("status") == "reviewed"]

    def test_promote_rewrites_this_machines_paths_in_the_staged_copy_only(self):
        self.log.write_text(f"app at {DRIVE}\\Work\\Build\\generated\\alpha-1 started\n", encoding="utf-8")
        result = ws.promote_pack(self.root, "alpha", "1.0.0", True, build_root=Path(DRIVE + "/Work/Build"))
        staged = (Path(result["staging"]) / "evidence" / "logs" / "start.log").read_text(encoding="utf-8")
        self.assertIn("app at <build-root>/generated/alpha-1 started", staged)
        self.assertGreaterEqual(result["scrub"]["localPathsRewritten"], 1)
        self.assertIn(DRIVE, self.log.read_text(encoding="utf-8"))   # the test run's own evidence is untouched
        self.assertEqual(scrub.scan_folder(Path(result["staging"]))["findings"], [])
        self.assertEqual(len(self.reviewed_verdicts()), 1)

    def test_a_clean_promotion_says_so(self):
        result = ws.promote_pack(self.root, "alpha", "1.0.0", True)
        self.assertEqual(result["scrub"]["localPathsRewritten"], 0)

    def test_promote_refuses_and_stages_nothing_when_a_secret_is_in_the_evidence(self):
        self.log.write_text(f"Authorization: Bearer {JWT}\n", encoding="utf-8")
        with self.assertRaises(ws.WorkshopError) as ctx:
            ws.promote_pack(self.root, "alpha", "1.0.0", True)
        message = str(ctx.exception)
        self.assertIn("NOT staged", message)
        self.assertNotIn(JWT, message)
        self.assertFalse((self.root / "npr-staging" / "packs" / "alpha" / "1.0.0").exists())
        self.assertEqual(self.reviewed_verdicts(), [])


if __name__ == "__main__":
    unittest.main()
