"""OPS-12: `npdev upgrade --app` orchestrator (npdev_app_upgrade.upgrade_app).

Every subprocess / run_app / validator call is patched: what this file owns is the ORDER of the phases,
the backup contents, and the rollback decisions -- not whether Gradle or the JVM work (the manual
end-to-end upgrade of a real app proves that).

Run with:
    python -m unittest discover -s NPDevCli/tests -p "test_app_upgrade.py" -v
"""

from __future__ import annotations

import argparse
import io
import json
import os
import shutil
import signal
import subprocess
import sys
import time
import unittest
import zipfile
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import mock

CLI_DIR = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(CLI_DIR))

import npdev_app_upgrade  # noqa: E402
import npdev_cli  # noqa: E402
import npdev_jobs  # noqa: E402


def _a_jar(content: str, library: bytes | None = None) -> bytes:
    """A real (tiny) jar; `library` goes in stored, the way a Spring Boot jar holds its libraries."""
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w") as archive:
        archive.writestr("META-INF/MANIFEST.MF", content)
        if library is not None:
            archive.writestr("BOOT-INF/lib/library.jar", library)
    return out.getvalue()


class FakeApp:
    """A generated-app tree plus a fake `run_app` that behaves like the real one on disk: the
    stop_after_build call REGENERATES (wipes everything but data/logs/secrets, writes a new jar)."""

    def __init__(self, root: Path, engine: str = "H2Local"):
        self.root = root / "demo-app"
        self.engine = engine
        (self.root / "_ops").mkdir(parents=True)
        (self.root / "_ops" / "marker.txt").write_text("old-ops", encoding="utf-8")
        (self.root / "_ops" / "resolved-db-plan.json").write_text("{}", encoding="utf-8")
        (self.root / "build" / "libs").mkdir(parents=True)
        (self.root / "build" / "libs" / "FinalExec-0.1.0.jar").write_bytes(b"OLD-JAR")
        (self.root / "npdev-generated").mkdir()
        (self.root / "npdev-generated" / "compiled-model.json").write_text("old-model", encoding="utf-8")
        (self.root / "data").mkdir()
        (self.root / "data" / "app.mv.db").write_bytes(b"customer-1")
        (self.root / "data" / "backups").mkdir()
        (self.root / "data" / "backups" / "older.txt").write_text("keep", encoding="utf-8")
        self.model = root / "model.json"
        self.model.write_text("{}", encoding="utf-8")
        (root / "config.json").write_text("{}", encoding="utf-8")
        self.calls: list[dict] = []
        self.boot_jars: list[bytes] = []
        self.build_ok = True
        self.new_boot_ok = True
        self.old_boot_ok = True
        self.interrupt_at: str | None = None  # "wipe", "build" or "boot": Ctrl+C right there

    def _stop_here(self, step: str) -> None:
        if self.interrupt_at == step:
            raise KeyboardInterrupt

    def record(self, *, listening: bool = False) -> dict:
        if not (self.root / "_ops" / "resolved-db-plan.json").is_file():  # what discovery goes by
            return {"isAppRoot": False, "detail": "not a generated NPDev app"}
        return {"isAppRoot": True, "finalAppRoot": str(self.root), "name": "demo", "port": 8299,
                "engine": self.engine, "dataRoot": str(self.root / "data"), "listening": listening,
                "modelPath": str(self.model)}

    def run_app(self, ns: argparse.Namespace) -> dict:
        self.calls.append({"stop_after_build": ns.stop_after_build, "skip": ns.skip_generate_and_build,
                           "destructive_ack": getattr(ns, "destructive_ack", None)})
        if ns.stop_after_build:
            server_scripts = (self.root / "deploy" / "backup.sh").is_file()
            for child in list(self.root.iterdir()):
                if child.name not in ("data", "logs", "secrets"):
                    if child.is_dir():
                        shutil.rmtree(child)
                    else:
                        child.unlink()
            self._stop_here("wipe")  # the generator has deleted the app and written nothing back yet
            (self.root / "npdev-generated").mkdir()
            (self.root / "npdev-generated" / "compiled-model.json").write_text("new-model", encoding="utf-8")
            (self.root / "_ops").mkdir()
            (self.root / "_ops" / "marker.txt").write_text("new-ops", encoding="utf-8")
            (self.root / "_ops" / "resolved-db-plan.json").write_text("{}", encoding="utf-8")
            if server_scripts:
                (self.root / "deploy").mkdir()
                (self.root / "deploy" / "backup.sh").write_text("#!/bin/sh\n", encoding="utf-8")
            npdev_app_upgrade.record_app_source(self.root, self.model, self.model.parent / "config.json")
            self._stop_here("build")  # Gradle is at work: no jar yet
            if not self.build_ok:
                return {"ok": False, "phase": "BUILD",
                        "diagnostics": [{"code": "BUILD_FAILED", "message": "boom"}]}
            (self.root / "build" / "libs").mkdir(parents=True)
            jar = self.root / "build" / "libs" / "FinalExec-0.1.0.jar"
            jar.write_bytes(b"NEW-JAR")
            return {"ok": True, "phase": "BUILD", "jarPath": str(jar), "diagnostics": []}
        # a BOOT: the new JVM "migrates" the embedded data before it fails, the old one just boots
        jar = (self.root / "build" / "libs" / "FinalExec-0.1.0.jar").read_bytes()
        self.boot_jars.append(jar)
        ok = self.new_boot_ok if jar == b"NEW-JAR" else self.old_boot_ok
        if jar == b"NEW-JAR":
            (self.root / "data" / "app.mv.db").write_bytes(b"half-migrated")
            self._stop_here("boot")  # waiting for the health check
        if not ok:
            return {"ok": False, "phase": "BOOT", "diagnostics": [{"code": "BOOT_FAILED", "message": "x"}],
                    "logExcerpt": "boom"}
        return {"ok": True, "phase": "READY", "baseUrl": "http://127.0.0.1:8299", "diagnostics": [],
                "openUrl": "http://127.0.0.1:8299/", "apiKeyFile": str(self.root / "secrets" / "api-key.env")}


def _args(app: FakeApp, **overrides) -> argparse.Namespace:
    values = dict(app=str(app.root), model=str(app.model), config=None, port=8299, profile="dev",
                  stop=False, force=False, allow_destructive=False, skip_db_backup=False, timeout=900,
                  output=None, baseline_model=None, keep_running=False, clean=False,
                  require_db_definition=False)
    values.update(overrides)
    return argparse.Namespace(**values)


class UpgradeAppTest(unittest.TestCase):
    def setUp(self):
        self._tmp = TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.app = FakeApp(Path(self._tmp.name))
        self.report = {"status": "passed", "diagnostics": []}
        self.impact = 0
        self.impact_text = "  summary: 0 safe / 0 attention / 1 destructive\n  acknowledgment token: " + "ab12" * 16 + "\n"
        self.listening = False
        self.service = "no"
        self.stop_calls = 0
        self.stale_jars = False

    def _upgrade(self, **overrides):
        self._patch_world()
        return npdev_app_upgrade.upgrade_app(_args(self.app, **overrides), npdev_cli)

    def _patch_world(self):
        app = self.app

        def fake_validate(model_path, report_out, quiet=False):
            Path(report_out).write_text(json.dumps(self.report), encoding="utf-8")
            return 2 if self.report.get("status") == "failed" else 0

        def fake_stop(cli, app_root, record, wait_seconds=60):
            self.stop_calls += 1
            self.listening = False
            return True

        patches = [
            # The test runner itself must not be put into a job object; InterruptedProcessTest covers the real one.
            mock.patch.object(npdev_app_upgrade, "_kill_on_close_job", return_value=lambda finished: None),
            mock.patch.object(npdev_cli.npdev_monitor, "probe_app",
                              side_effect=lambda *a, **k: app.record(listening=self.listening)),
            mock.patch.object(npdev_cli, "_is_port_in_use", side_effect=lambda port: self.listening),
            mock.patch.object(npdev_cli, "java_launcher", return_value="java"),
            mock.patch.object(npdev_cli, "ensure_api_key", return_value="k"),
            mock.patch.object(npdev_cli, "run_app", side_effect=app.run_app),
            mock.patch.object(npdev_cli, "run_validate_semantic", side_effect=fake_validate),
            mock.patch.object(npdev_app_upgrade, "impact_run",
                              side_effect=lambda *a, **k: (self.impact, self.impact_text)),
            mock.patch.object(npdev_app_upgrade, "service_state", side_effect=lambda *a, **k: self.service),
            mock.patch.object(npdev_app_upgrade, "_stop_app", side_effect=fake_stop),
            # Never this machine's own jars: a test says whether they are older than the sources.
            mock.patch.object(npdev_cli, "stale_jars_diagnostic", side_effect=lambda phase, libs=None:
                              npdev_cli._diag(phase, "STALE_JARS", "old jars", suggested_fix="npdev setup")
                              if self.stale_jars else None),
        ]
        for p in patches:
            p.start()
            self.addCleanup(p.stop)

    def _check(self, new_model: dict | None = None, **overrides):
        """`--check`, with the generator's compile step replaced by writing `new_model`."""
        self._patch_world()

        def fake_compile(cli, model_path, out_path, timeout):
            if new_model is None:
                return False
            out_path.write_text(json.dumps(new_model), encoding="utf-8")
            return True

        with mock.patch.object(npdev_app_upgrade, "compile_model", side_effect=fake_compile):
            return npdev_app_upgrade.check_app(_args(self.app, **overrides), npdev_cli)

    def _built_model(self, model: dict):
        path = self.app.root / "npdev-generated" / "src" / "main" / "resources" / "npdev" / "compiled-model.json"
        path.parent.mkdir(parents=True)
        path.write_text(json.dumps(model), encoding="utf-8")

    def test_check_says_what_would_happen_and_touches_nothing(self):
        def fields(*names):
            return [{"name": n, "dslType": "string"} for n in names]

        self._built_model({"concepts": [{"name": "Order", "fields": fields("number", "note")},
                                        {"name": "Tag", "fields": fields("label")}]})
        before = npdev_cli._hash_tree(self.app.root)
        self.listening = True
        result = self._check({"concepts": [{"name": "Order", "fields": fields("number", "total")}]}, stop=True)
        self.assertEqual(result["outcome"], "WOULD_UPGRADE")
        self.assertTrue(result["ok"])
        self.assertEqual(result["diagnostics"], [])
        self.assertEqual(self.stop_calls, 0, "--check never stops the app, even with --stop")
        self.assertEqual(self.app.calls, [], "no build, no boot")
        self.assertEqual(npdev_cli._hash_tree(self.app.root), before)
        self.assertEqual(self._backups(), [])
        self.assertIn("stop the app", result["steps"][0])
        self.assertEqual(result["modelChanges"]["removedConcepts"], ["Tag"])
        self.assertEqual(result["modelChanges"]["addedFields"], ["Order.total"])
        self.assertEqual(result["modelChanges"]["removedFields"], ["Order.note"])
        self.assertIn("--allow-destructive", result["note"])

    def test_check_lists_every_blocker_at_once(self):
        self.listening = True
        self.app.engine = "Postgres"
        self.report = {"status": "failed", "diagnostics": [
            {"severity": "error", "code": "BAD_FIELD", "message": "no such type"}]}
        result = self._check()
        self.assertEqual(result["outcome"], "REFUSED")
        self.assertFalse(result["ok"])
        self.assertEqual([d["code"] for d in result["diagnostics"]], ["APP_RUNNING", "BAD_FIELD", "NO_DB_BACKUP"])
        self.assertEqual(self.app.calls, [])

    def test_check_still_answers_when_the_models_cannot_be_compared(self):
        result = self._check()
        self.assertEqual(result["outcome"], "WOULD_UPGRADE")
        self.assertIsNone(result["modelChanges"])
        self.assertIn("could not be compared", result["note"])

    def test_model_changes_follows_declared_renames(self):
        old = {"concepts": [{"name": "Client", "fields": [{"name": "phone", "dslType": "string"},
                                                        {"name": "age", "dslType": "int"}]}]}
        new = {"concepts": [{"name": "Customer", "renamedFrom": "Client", "fields": [
            {"name": "mobile", "renamedFrom": "phone", "dslType": "string"},
            {"name": "age", "dslType": "string"}]}]}
        changes = npdev_app_upgrade.model_changes(old, new)
        self.assertEqual(changes["renamedConcepts"], [{"from": "Client", "to": "Customer"}])
        self.assertEqual(changes["renamedFields"], [{"concept": "Customer", "from": "phone", "to": "mobile"}])
        self.assertEqual(changes["retypedFields"], [{"field": "Customer.age", "from": "int", "to": "string"}])
        for key in ("addedConcepts", "removedConcepts", "addedFields", "removedFields"):
            self.assertEqual(changes[key], [], key)

    def _backups(self):
        return sorted(p for p in (self.app.root / "data" / "backups").glob("pre-upgrade-*"))

    def test_running_app_without_stop_is_refused_and_nothing_is_copied(self):
        self.listening = True
        result = self._upgrade()
        self.assertEqual(result["outcome"], "REFUSED")
        self.assertFalse(result["ok"])
        self.assertEqual(result["diagnostics"][0]["code"], "APP_RUNNING")
        self.assertEqual(self._backups(), [])
        self.assertEqual(self.app.calls, [])

    def test_running_app_with_stop_is_stopped_then_upgraded(self):
        self.listening = True
        result = self._upgrade(stop=True)
        self.assertEqual(self.stop_calls, 1)
        self.assertEqual(result["outcome"], "UPGRADED")

    def test_jars_older_than_the_sources_are_refused_before_the_app_is_stopped(self):
        self.listening = True
        self.stale_jars = True
        result = self._upgrade(stop=True)
        self.assertEqual("REFUSED", result["outcome"])
        self.assertEqual(["STALE_JARS"], [d["code"] for d in result["diagnostics"]])
        self.assertEqual(0, self.stop_calls)
        self.assertEqual([], self.app.calls)
        self.assertIsNone(result["backupDir"])

    def test_check_lists_jars_older_than_the_sources(self):
        self.stale_jars = True
        result = self._check()
        self.assertFalse(result["ok"])
        self.assertIn("STALE_JARS", [d["code"] for d in result["diagnostics"]])

    def test_installed_service_is_refused(self):
        self.service = "yes"
        result = self._upgrade()
        self.assertEqual(result["outcome"], "REFUSED")
        self.assertEqual(result["diagnostics"][0]["code"], "SERVICE_INSTALLED")
        self.assertEqual(self.app.calls, [])

    def test_unknown_service_state_is_refused_without_force(self):
        self.service = "unknown"
        result = self._upgrade()
        self.assertEqual(result["outcome"], "REFUSED")
        self.assertEqual(result["diagnostics"][0]["code"], "SERVICE_STATE_UNKNOWN")
        self.assertEqual(self._backups(), [])
        self.assertEqual(self.app.calls, [])

    def test_unknown_service_state_with_force_upgrades(self):
        self.service = "unknown"
        result = self._upgrade(force=True)
        self.assertEqual(result["outcome"], "UPGRADED")

    def test_force_does_not_override_a_service_that_is_installed(self):
        self.service = "yes"
        result = self._upgrade(force=True)
        self.assertEqual(result["diagnostics"][0]["code"], "SERVICE_INSTALLED")

    def test_happy_path_backs_up_code_and_data_and_ends_upgraded(self):
        result = self._upgrade()
        self.assertEqual(result["outcome"], "UPGRADED")
        self.assertTrue(result["ok"])
        self.assertEqual(result["phase"], "READY")
        self.assertEqual(result["baseUrl"], "http://127.0.0.1:8299")
        backups = self._backups()
        self.assertEqual(len(backups), 1)
        self.assertEqual(result["backupDir"], str(backups[0]))
        self.assertEqual((backups[0] / "code" / "FinalExec-0.1.0.jar").read_bytes(), b"OLD-JAR")
        self.assertEqual((backups[0] / "data" / "app.mv.db").read_bytes(), b"customer-1")
        self.assertTrue((backups[0] / "code" / "npdev-generated" / "compiled-model.json").is_file())
        self.assertFalse((backups[0] / "data" / "backups").exists(), "backups must not be copied into itself")
        self.assertEqual(self.app.boot_jars, [b"NEW-JAR"])
        self.assertEqual([c["stop_after_build"] for c in self.app.calls], [True, False])
        self.assertEqual(result["apiKeyFile"], str(self.app.root / "secrets" / "api-key.env"))  # a pointer, never the key

    def test_destructive_impact_without_flag_is_refused_and_original_jar_is_back(self):
        self.impact = 3
        result = self._upgrade()
        self.assertEqual(result["outcome"], "REFUSED")
        self.assertIn("DESTRUCTIVE_SCHEMA_CHANGE", [d["code"] for d in result["diagnostics"]])
        self.assertEqual((self.app.root / "build" / "libs" / "FinalExec-0.1.0.jar").read_bytes(), b"OLD-JAR")
        self.assertEqual((self.app.root / "npdev-generated" / "compiled-model.json").read_text(), "old-model")
        self.assertEqual(self.app.boot_jars, [b"OLD-JAR"], "only the restored old version was booted")

    def test_destructive_impact_with_flag_proceeds(self):
        self.impact = 3
        result = self._upgrade(allow_destructive=True)
        self.assertEqual(result["outcome"], "UPGRADED")

    def test_reg321_destructive_with_flag_rebuilds_with_the_token_from_the_report(self):
        self.impact = 3
        result = self._upgrade(allow_destructive=True)
        self.assertEqual(result["outcome"], "UPGRADED")
        acks = [c.get("destructive_ack") for c in self.app.calls]
        self.assertEqual(acks, [None, "ab12" * 16, None], "build, token rebuild, boot")

    def test_reg321_no_token_in_the_report_rolls_back_instead_of_booting_into_a_refusal(self):
        self.impact = 3
        self.impact_text = "  summary: 0 safe / 0 attention / 1 destructive\n"
        result = self._upgrade(allow_destructive=True)
        self.assertEqual(result["outcome"], "ROLLED_BACK")
        self.assertIn("ACK_TOKEN_MISSING", [d["code"] for d in result["diagnostics"]])
        self.assertEqual(self.app.boot_jars, [b"OLD-JAR"])

    def _impact_with(self, *rows: str) -> str:
        head = "NPDev schema impact report\n  verdict:     DESTRUCTIVE\n" \
               "      SAFETY  TABLE  COLUMN  CHANGE  ROWS  NOTE\n"
        return (head + "".join(f"  !!  {row}  3  \n" for row in rows)
                + f"  summary: 0 safe / 0 attention / {len(rows)} destructive\n"
                + "  acknowledgment token: " + "ab12" * 16 + "\n")

    def test_reg321_ack_items_covering_every_destructive_row_proceeds(self):
        self.impact = 3
        self.impact_text = self._impact_with("DESTRUCTIVE_DROP_TABLE  order_lines  -  DROP TABLE",
                                             "DESTRUCTIVE_DROP_COLUMN  customers  nick_name  DROP COLUMN")
        result = self._upgrade(allow_destructive=True, ack_items="OrderLine, Customer.nickName")
        self.assertEqual(result["outcome"], "UPGRADED")
        self.assertEqual([c.get("destructive_ack") for c in self.app.calls], [None, "ab12" * 16, None])

    def test_reg321_a_destructive_row_nobody_ticked_stops_the_upgrade(self):
        self.impact = 3
        self.impact_text = self._impact_with("DESTRUCTIVE_DROP_TABLE  order_lines  -  DROP TABLE",
                                             "DESTRUCTIVE_DROP_COLUMN  customers  email  DROP COLUMN")
        result = self._upgrade(allow_destructive=True, ack_items="OrderLine")
        self.assertEqual(result["outcome"], "REFUSED")
        diag = [d for d in result["diagnostics"] if d["code"] == "UNACKNOWLEDGED_DESTRUCTIVE_ITEM"]
        self.assertEqual(len(diag), 1)
        self.assertIn("customers.email", diag[0]["message"])
        self.assertNotIn("order_lines", diag[0]["message"])
        self.assertEqual(self.app.boot_jars, [b"OLD-JAR"], "nothing new was booted, the old version is back")
        self.assertNotIn("ab12" * 16, [c.get("destructive_ack") for c in self.app.calls], "no token rebuild")

    def test_reg321_a_type_narrowing_is_never_covered_by_a_ticked_removal(self):
        self.impact = 3
        self.impact_text = self._impact_with("DESTRUCTIVE_NARROW_TYPE  customers  name  NARROW")
        result = self._upgrade(allow_destructive=True, ack_items="Customer.name")
        self.assertEqual(result["outcome"], "REFUSED")

    def test_reg321_an_explicit_table_name_is_refused_cleanly_not_acknowledged_blind(self):
        # A concept with an explicit tableName ("tag_store") drops a table the snake+"s" rule does not
        # name, so the ticked "Tag" must NOT cover it: a clean REFUSED naming the table, old jar back.
        self.impact = 3
        self.impact_text = self._impact_with("DESTRUCTIVE_DROP_TABLE  tag_store  -  DROP TABLE")
        result = self._upgrade(allow_destructive=True, ack_items="Tag")
        self.assertEqual(result["outcome"], "REFUSED")
        diag = [d for d in result["diagnostics"] if d["code"] == "UNACKNOWLEDGED_DESTRUCTIVE_ITEM"]
        self.assertEqual(len(diag), 1)
        self.assertIn("tag_store", diag[0]["message"])
        self.assertEqual(self.app.boot_jars, [b"OLD-JAR"])
        self.assertNotIn("ab12" * 16, [c.get("destructive_ack") for c in self.app.calls])

    def test_reg321_unreadable_rows_fail_closed(self):
        self.impact = 3
        self.impact_text = "  summary: 0 safe / 0 attention / 2 destructive\n  acknowledgment token: " + "ab12" * 16 + "\n"
        result = self._upgrade(allow_destructive=True, ack_items="Customer")
        self.assertEqual(result["outcome"], "REFUSED")

    def test_reg321_without_ack_items_the_blanket_flag_behaves_as_before(self):
        self.impact = 3
        self.impact_text = self._impact_with("DESTRUCTIVE_DROP_TABLE  anything  -  DROP TABLE")
        self.assertEqual(self._upgrade(allow_destructive=True)["outcome"], "UPGRADED")

    def test_needs_attention_impact_continues_with_a_diagnostic(self):
        self.impact = 2
        result = self._upgrade()
        self.assertEqual(result["outcome"], "UPGRADED")
        self.assertIn("NEEDS_ATTENTION", [d["code"] for d in result["diagnostics"]])

    def test_boot_failure_restores_data_and_old_jar_and_ends_rolled_back(self):
        self.app.new_boot_ok = False
        result = self._upgrade()
        self.assertEqual(result["outcome"], "ROLLED_BACK")
        self.assertFalse(result["ok"])
        self.assertEqual(self.app.boot_jars, [b"NEW-JAR", b"OLD-JAR"])
        self.assertEqual((self.app.root / "data" / "app.mv.db").read_bytes(), b"customer-1",
                         "the half-migrated embedded database must be put back")
        self.assertTrue((self.app.root / "data" / "backups" / "older.txt").is_file(), "older backups survive")
        self.assertEqual((self.app.root / "_ops" / "marker.txt").read_text(), "old-ops")

    def test_rollback_failed_when_the_old_version_will_not_boot_either(self):
        self.app.new_boot_ok = False
        self.app.old_boot_ok = False
        result = self._upgrade()
        self.assertEqual(result["outcome"], "ROLLBACK_FAILED")
        self.assertIn("OLD_VERSION_DID_NOT_BOOT", [d["code"] for d in result["diagnostics"]])
        self.assertTrue(result["backupDir"])

    def test_build_failure_rolls_back(self):
        self.app.build_ok = False
        result = self._upgrade()
        self.assertEqual(result["outcome"], "ROLLED_BACK")
        self.assertEqual(self.app.boot_jars, [b"OLD-JAR"])

    def test_validation_errors_refuse_before_any_copy_and_suggest_the_codemod(self):
        self.report = {"status": "failed", "diagnostics": [
            {"severity": "error", "code": "RETIRED_ALIAS", "message": "flowStep.type 'waitForEvent' is a retired alias"}]}
        result = self._upgrade()
        self.assertEqual(result["outcome"], "REFUSED")
        self.assertEqual(result["phase"], "VALIDATE")
        fixes = [d.get("suggestedFix") or "" for d in result["diagnostics"]]
        self.assertTrue(any("npdev migrate dsl-2" in f for f in fixes))
        self.assertEqual(self._backups(), [])
        self.assertEqual(self.app.calls, [])

    def test_server_engine_without_backup_script_is_refused_before_any_build(self):
        self.app.engine = "Postgres"
        result = self._upgrade()
        self.assertEqual(result["outcome"], "REFUSED")
        self.assertEqual(result["diagnostics"][0]["code"], "NO_DB_BACKUP")
        self.assertIn("--skip-db-backup", result["diagnostics"][0]["suggestedFix"])
        self.assertEqual(self.app.calls, [])

    def test_server_engine_with_skip_flag_upgrades_and_never_touches_data(self):
        self.app.engine = "Postgres"
        result = self._upgrade(skip_db_backup=True)
        self.assertEqual(result["outcome"], "UPGRADED")
        self.assertFalse((Path(result["backupDir"]) / "data").exists())

    def test_server_engine_boot_failure_prints_restore_command_but_does_not_restore(self):
        self.app.engine = "Postgres"
        (self.app.root / "deploy").mkdir()
        (self.app.root / "deploy" / "backup.sh").write_text("#!/bin/sh\n", encoding="utf-8")
        (self.app.root / "backups").mkdir()
        dump = self.app.root / "backups" / "demo-1.sql"
        dump.write_text("-- dump", encoding="utf-8")
        completed = mock.Mock(returncode=0, stdout=f"Done: {dump}\n", stderr="")
        self.app.new_boot_ok = False
        with mock.patch.object(npdev_app_upgrade.shutil, "which", return_value="bash"), \
                mock.patch.object(npdev_app_upgrade, "backup_server_data", return_value=completed):
            result = self._upgrade()
        self.assertEqual(result["outcome"], "ROLLED_BACK")
        manual = [d for d in result["diagnostics"] if d["code"] == "DB_RESTORE_MANUAL"]
        self.assertEqual(len(manual), 1)
        self.assertIn("deploy/restore.sh", manual[0]["message"])
        self.assertIn("--yes", manual[0]["message"])
        self.assertTrue((Path(result["backupDir"]) / "db-dump" / "demo-1.sql").is_file())

    def test_a_second_upgrade_at_the_same_time_is_refused(self):
        with npdev_app_upgrade._one_upgrade_at_a_time(npdev_cli, self.app.root):
            result = self._upgrade()
        self.assertEqual(result["outcome"], "REFUSED")
        self.assertEqual(result["diagnostics"][-1]["code"], "UPGRADE_IN_PROGRESS")
        self.assertEqual(self.app.calls, [])
        self.assertEqual(self._backups(), [])

    def test_not_an_app_is_refused(self):
        with mock.patch.object(npdev_cli.npdev_monitor, "probe_app",
                               return_value={"isAppRoot": False, "detail": "not a generated NPDev app"}):
            result = npdev_app_upgrade.upgrade_app(_args(self.app), npdev_cli)
        self.assertEqual(result["outcome"], "REFUSED")
        self.assertEqual(result["diagnostics"][0]["code"], "NOT_AN_APP")


class InterruptedUpgradeTest(unittest.TestCase):
    """An upgrade stopped half way (Ctrl+C here; a killed process leaves the same files), and the run after it."""

    _patch_world = UpgradeAppTest._patch_world
    _upgrade = UpgradeAppTest._upgrade
    _check = UpgradeAppTest._check
    _backups = UpgradeAppTest._backups

    def setUp(self):
        UpgradeAppTest.setUp(self)
        quiet = mock.patch("sys.stderr", new_callable=io.StringIO)
        self.stderr = quiet.start()
        self.addCleanup(quiet.stop)

    # ---- helpers ----------------------------------------------------------------------------------
    def _interrupt(self, step: str | None = None, **overrides):
        self.app.interrupt_at = step
        with self.assertRaises(KeyboardInterrupt):
            self._upgrade(**overrides)
        self.app.interrupt_at = None
        self.app.boot_jars.clear()

    def _jar(self) -> bytes | None:
        jar = self.app.root / "build" / "libs" / "FinalExec-0.1.0.jar"
        return jar.read_bytes() if jar.is_file() else None

    def _data(self) -> bytes:
        return (self.app.root / "data" / "app.mv.db").read_bytes()

    def _codes(self, result: dict) -> list[str]:
        return [d["code"] for d in result["diagnostics"]]

    def _assert_previous_version_is_back(self):
        self.assertEqual(self._jar(), b"OLD-JAR")
        self.assertEqual((self.app.root / "npdev-generated" / "compiled-model.json").read_text(), "old-model")
        self.assertEqual((self.app.root / "_ops" / "marker.txt").read_text(), "old-ops")
        self.assertEqual(self._data(), b"customer-1")

    def _next_run_fails_to_build(self) -> dict:
        self.app.build_ok = False
        result = self._upgrade()
        self.assertEqual(result["outcome"], "ROLLED_BACK", result["diagnostics"])
        self.assertNotIn("NO_PREVIOUS_JAR", self._codes(result))
        self.assertEqual(self.app.boot_jars, [b"OLD-JAR"])
        self._assert_previous_version_is_back()
        return result

    # ---- one interruption per step ----------------------------------------------------------------
    def test_interrupted_during_the_backup_leaves_the_app_as_it_was(self):
        def half_a_copy(data_root, dest):
            (dest / "data").mkdir(parents=True)
            raise KeyboardInterrupt

        with mock.patch.object(npdev_app_upgrade, "backup_embedded_data", side_effect=half_a_copy):
            self._interrupt()
        self._assert_previous_version_is_back()
        result = self._upgrade()
        self.assertEqual(result["outcome"], "UPGRADED")
        self.assertNotIn("PREVIOUS_VERSION_PUT_BACK", self._codes(result))
        self.assertEqual(len(self._backups()), 2, "never into the interrupted run's folder")

    def test_interrupted_while_gradle_builds_the_next_run_still_has_the_previous_jar(self):
        self._interrupt("build")
        self.assertIsNone(self._jar(), "what made the old code report NO_PREVIOUS_JAR")
        self.assertIn(str(self._backups()[0]), self.stderr.getvalue())
        result = self._next_run_fails_to_build()
        self.assertIn("PREVIOUS_VERSION_PUT_BACK", self._codes(result))
        self.assertEqual((Path(result["backupDir"]) / "code" / "FinalExec-0.1.0.jar").read_bytes(), b"OLD-JAR")
        self.assertEqual(len(self._backups()), 2, "no backup is deleted")

    def test_interrupted_while_gradle_builds_the_next_run_can_upgrade(self):
        self._interrupt("build")
        result = self._upgrade()
        self.assertEqual(result["outcome"], "UPGRADED", result["diagnostics"])
        self.assertEqual(self._jar(), b"NEW-JAR")
        self.assertEqual((Path(result["backupDir"]) / "code" / "FinalExec-0.1.0.jar").read_bytes(), b"OLD-JAR")

    def test_interrupted_after_the_generator_deleted_ops_the_app_is_still_recognized(self):
        self._interrupt("wipe")
        self.assertFalse((self.app.root / "_ops").exists())
        self._next_run_fails_to_build()

    def test_interrupted_twice_the_third_run_still_rolls_back_to_the_first_version(self):
        self._interrupt("build")
        self._interrupt("wipe")
        self._next_run_fails_to_build()

    def test_interrupted_during_the_impact_check_the_new_jar_is_not_the_previous_one(self):
        self._patch_world()
        with mock.patch.object(npdev_app_upgrade, "impact_run", side_effect=KeyboardInterrupt), \
                self.assertRaises(KeyboardInterrupt):
            npdev_app_upgrade.upgrade_app(_args(self.app), npdev_cli)
        self.assertEqual(self._jar(), b"NEW-JAR")
        self._next_run_fails_to_build()

    def test_interrupted_during_the_health_check_the_data_from_before_comes_back(self):
        self._interrupt("boot")
        self.assertEqual(self._data(), b"half-migrated")
        result = self._next_run_fails_to_build()
        put_back = next(d for d in result["diagnostics"] if d["code"] == "PREVIOUS_VERSION_PUT_BACK")
        kept = list(self._backups()[0].glob("data-as-found-*/data/app.mv.db"))
        self.assertEqual([k.read_bytes() for k in kept], [b"half-migrated"], "what was there is never deleted")
        self.assertIn(str(kept[0].parent), put_back["message"])

    def test_interrupted_while_rolling_back_the_next_run_restores_first(self):
        def half_a_restore(app_root, dest, embedded, data_root=None):
            (app_root / "data" / "app.mv.db").unlink()
            raise KeyboardInterrupt

        self.app.new_boot_ok = False
        with mock.patch.object(npdev_app_upgrade, "restore", side_effect=half_a_restore):
            self._interrupt()
        self.assertFalse((self.app.root / "data" / "app.mv.db").exists())
        self.app.new_boot_ok = True
        result = self._upgrade()
        self.assertEqual(result["outcome"], "UPGRADED", result["diagnostics"])
        self.assertEqual((Path(result["backupDir"]) / "data" / "app.mv.db").read_bytes(), b"customer-1",
                         "the upgrade ran on the data from before, not on a half restored folder")

    def test_interrupted_at_the_health_check_on_a_server_database_names_the_earlier_dump(self):
        self.app.engine = "Postgres"
        (self.app.root / "deploy").mkdir()
        (self.app.root / "deploy" / "backup.sh").write_text("#!/bin/sh\n", encoding="utf-8")
        dump = self.app.root / "data" / "demo-1.sql"
        dump.write_text("-- dump", encoding="utf-8")
        completed = mock.Mock(returncode=0, stdout=f"Done: {dump}\n", stderr="")
        with mock.patch.object(npdev_app_upgrade.shutil, "which", return_value="bash"), \
                mock.patch.object(npdev_app_upgrade, "backup_server_data", return_value=completed):
            self._interrupt("boot")
            result = self._upgrade()
        self.assertEqual(result["outcome"], "UPGRADED", result["diagnostics"])
        put_back = next(d for d in result["diagnostics"] if d["code"] == "PREVIOUS_VERSION_PUT_BACK")
        self.assertIn("NOT changed back", put_back["message"])
        self.assertIn(str(self._backups()[0] / "db-dump" / "demo-1.sql"), put_back["message"])
        self.assertEqual(self._data(), b"half-migrated", "a server database's folder is left alone")

    def test_interrupted_after_the_wipe_on_a_server_database_is_not_refused_for_the_missing_script(self):
        self.app.engine = "Postgres"
        (self.app.root / "deploy").mkdir()
        (self.app.root / "deploy" / "backup.sh").write_text("#!/bin/sh\n", encoding="utf-8")
        completed = mock.Mock(returncode=0, stdout="", stderr="")
        with mock.patch.object(npdev_app_upgrade.shutil, "which", return_value="bash"), \
                mock.patch.object(npdev_app_upgrade, "backup_server_data", return_value=completed):
            self._interrupt("wipe")
            result = self._upgrade()
        self.assertEqual(result["outcome"], "UPGRADED", result["diagnostics"])

    # ---- when the earlier backup must NOT be used -------------------------------------------------
    def test_an_app_the_person_rebuilt_since_is_what_the_next_run_keeps(self):
        self._interrupt("build")
        # `run app` afterwards: the same generate, outside an upgrade, and a jar
        (self.app.root / "build" / "libs").mkdir(parents=True)
        (self.app.root / "build" / "libs" / "FinalExec-0.1.0.jar").write_bytes(b"THEIR-JAR")
        npdev_app_upgrade.record_app_source(self.app.root, self.app.model, self.app.model)
        later = time.time() + 60
        os.utime(self.app.root / "data" / "npdev-source.json", (later, later))
        result = self._upgrade()
        self.assertEqual(result["outcome"], "UPGRADED", result["diagnostics"])
        self.assertNotIn("PREVIOUS_VERSION_PUT_BACK", self._codes(result))
        self.assertEqual((Path(result["backupDir"]) / "code" / "FinalExec-0.1.0.jar").read_bytes(), b"THEIR-JAR")

    def _put_jar(self, content: bytes):
        libs = self.app.root / "build" / "libs"
        libs.mkdir(parents=True, exist_ok=True)
        (libs / "FinalExec-0.1.0.jar").write_bytes(content)

    def _script_rebuild(self, jar: bytes):
        """What Build-NpdevApp.ps1 and its Build-App.ps1 leave: everything but data/ deleted and generated again, no
        data/npdev-source.json written."""
        for child in list(self.app.root.iterdir()):
            if child.name not in ("data", "logs", "secrets"):
                shutil.rmtree(child) if child.is_dir() else child.unlink()
        for folder, name, text in (("npdev-generated", "compiled-model.json", "their-model"),
                                   ("_ops", "resolved-db-plan.json", "{}")):
            (self.app.root / folder).mkdir()
            (self.app.root / folder / name).write_text(text, encoding="utf-8")
        self._put_jar(jar)

    def _assert_their_rebuild_is_kept(self, theirs: bytes):
        result = self._upgrade()
        self.assertEqual(result["outcome"], "UPGRADED", result["diagnostics"])
        self.assertIn("UNFINISHED_UPGRADE_KEPT", self._codes(result))
        self.assertNotIn("PREVIOUS_VERSION_PUT_BACK", self._codes(result))
        self.assertEqual((Path(result["backupDir"]) / "code" / "FinalExec-0.1.0.jar").read_bytes(), theirs)

    def test_an_app_an_appgen_script_rebuilt_after_an_interrupted_build_is_kept(self):
        self._interrupt("build")
        theirs = _a_jar("theirs")
        self._script_rebuild(theirs)
        self._assert_their_rebuild_is_kept(theirs)

    def test_an_app_an_appgen_script_rebuilt_after_an_interrupted_health_check_is_kept(self):
        self._interrupt("boot")
        theirs = _a_jar("theirs")
        self._script_rebuild(theirs)
        self._assert_their_rebuild_is_kept(theirs)

    def test_the_whole_jar_of_the_upgrade_itself_is_not_taken_for_a_rebuild(self):
        self._interrupt("build")
        self._put_jar(_a_jar("the upgrade's own"))  # killed just after Gradle finished the jar
        self.assertIn("PREVIOUS_VERSION_PUT_BACK", self._codes(self._next_run_fails_to_build()))

    def test_a_script_rebuild_cut_off_while_compiling_is_not_kept(self):
        self._interrupt("build")
        nested = _a_jar("a library")
        whole = _a_jar("theirs", nested)
        self._script_rebuild(whole[:whole.index(nested) + len(nested)])  # ends like a jar: the nested one's end
        self.assertIn("PREVIOUS_VERSION_PUT_BACK", self._codes(self._next_run_fails_to_build()))

    def test_an_upgrade_of_an_earlier_npdev_left_no_mark_so_its_jar_is_not_taken_for_a_rebuild(self):
        self._interrupt("build")
        state_file = self._backups()[0] / "upgrade-state.json"
        state = json.loads(state_file.read_text(encoding="utf-8"))
        del state["marksBuild"]
        state_file.write_text(json.dumps(state), encoding="utf-8")
        (self.app.root / "_ops" / "upgrade-build.json").unlink()
        self._put_jar(_a_jar("the earlier upgrade's own"))
        self.assertIn("PREVIOUS_VERSION_PUT_BACK", self._codes(self._next_run_fails_to_build()))

    def _started_later(self, path: Path):
        after_the_upgrade = time.time() + 7200  # past the run's own deadline
        os.utime(path, (after_the_upgrade, after_the_upgrade))

    def test_new_version_used_since_the_interrupted_health_check_keeps_its_data(self):
        self._interrupt("boot")  # the person then ran Start-App.ps1 and worked in it
        (self.app.root / "data" / "app.mv.db").write_bytes(b"a-week-of-work")
        self._started_later(self.app.root / "data" / "app.mv.db")
        self.app.build_ok = False
        result = self._upgrade()
        self.assertIn("UNFINISHED_UPGRADE_KEPT", self._codes(result))
        self.assertNotIn("PREVIOUS_VERSION_PUT_BACK", self._codes(result))
        backup = Path(result["backupDir"])  # what a rollback returns to: what they were using
        self.assertEqual((backup / "data" / "app.mv.db").read_bytes(), b"a-week-of-work")
        self.assertEqual((backup / "code" / "FinalExec-0.1.0.jar").read_bytes(), b"NEW-JAR")

    def test_start_app_since_counts_as_used_even_when_the_data_is_elsewhere(self):
        self._interrupt("boot")
        (self.app.root / "_ops" / "app.pid").write_text("123", encoding="utf-8")
        self._started_later(self.app.root / "_ops" / "app.pid")
        result = self._upgrade()
        self.assertIn("UNFINISHED_UPGRADE_KEPT", self._codes(result))
        self.assertEqual((Path(result["backupDir"]) / "code" / "FinalExec-0.1.0.jar").read_bytes(), b"NEW-JAR")

    def test_a_finished_upgrade_is_never_put_back(self):
        self.assertEqual(self._upgrade()["outcome"], "UPGRADED")
        (self.app.root / "build" / "libs" / "FinalExec-0.1.0.jar").unlink()
        result = self._upgrade()
        self.assertNotIn("PREVIOUS_VERSION_PUT_BACK", self._codes(result))
        self.assertIn("NO_PREVIOUS_JAR", self._codes(result))

    def test_a_backup_of_an_earlier_npdev_gives_the_jar_but_never_the_data(self):
        old = self.app.root / "data" / "backups" / "pre-upgrade-20260101T000000Z"
        (old / "code").mkdir(parents=True)
        (old / "code" / "FinalExec-0.1.0.jar").write_bytes(b"OLD-JAR")
        (old / "data").mkdir()
        (old / "data" / "app.mv.db").write_bytes(b"months-old")
        (self.app.root / "build" / "libs" / "FinalExec-0.1.0.jar").unlink()
        self.app.build_ok = False
        result = self._upgrade()
        self.assertEqual(result["outcome"], "ROLLED_BACK", result["diagnostics"])
        self.assertEqual(self._jar(), b"OLD-JAR")
        self.assertEqual(self._data(), b"customer-1")

    def test_a_refused_run_does_not_touch_an_app_that_is_running(self):
        self._interrupt("boot")
        self.listening = True
        result = self._upgrade()
        self.assertEqual(self._codes(result), ["APP_RUNNING"])
        self.assertEqual(self._data(), b"half-migrated")

    def test_check_says_the_earlier_upgrade_did_not_finish_and_writes_nothing(self):
        self._interrupt("build")
        before = npdev_cli._hash_tree(self.app.root)
        result = self._check()
        self.assertEqual(result["unfinishedUpgrade"], str(self._backups()[0]))
        self.assertTrue(any("did not finish" in step for step in result["steps"]))
        self.assertEqual(npdev_cli._hash_tree(self.app.root), before)

    def test_check_on_an_app_without_ops_says_to_run_the_upgrade(self):
        self._interrupt("wipe")
        result = self._check()
        self.assertEqual(self._codes(result), ["NOT_AN_APP"])
        self.assertIn("without --check", result["diagnostics"][0]["suggestedFix"])


@unittest.skipUnless(os.name == "nt", "the job object is Windows; elsewhere the terminal signals the whole group")
class InterruptedProcessTest(unittest.TestCase):
    """Real processes: a Python that runs a .bat (as `gradlew.bat`) which starts the program doing the work."""

    MIDDLE = """
import subprocess, sys, time
sys.path.insert(0, sys.argv[1])
import npdev_app_upgrade
with npdev_app_upgrade._children_stop_with_us():
    subprocess.Popen([sys.argv[2]], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    while not __import__("os").path.exists(sys.argv[3]):
        time.sleep(0.1)
    if sys.argv[4] == "wait":
        time.sleep(120)
    if sys.argv[4] == "interrupt":
        raise KeyboardInterrupt
"""

    def setUp(self):
        self._tmp = TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.dir = Path(self._tmp.name)
        self.worker_pid = self.dir / "worker.pid"
        (self.dir / "worker.py").write_text(
            "import os, sys, time\n"
            "open(sys.argv[1] + '.part', 'w').write(str(os.getpid()))\n"
            "os.replace(sys.argv[1] + '.part', sys.argv[1])\n"
            "time.sleep(120)\n", encoding="utf-8")
        (self.dir / "build.bat").write_text(
            f'@"{sys.executable}" "{self.dir / "worker.py"}" "{self.worker_pid}"\n', encoding="utf-8")
        (self.dir / "middle.py").write_text(self.MIDDLE, encoding="utf-8")

    def _start(self, mode: str, python=(sys.executable,)) -> tuple[subprocess.Popen, int]:
        middle = subprocess.Popen(
            [*python, "-B", str(self.dir / "middle.py"), str(CLI_DIR), str(self.dir / "build.bat"),
             str(self.worker_pid), mode], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.addCleanup(npdev_jobs.kill_tree, middle.pid)
        self._until(self.worker_pid.is_file, "the worker did not start")
        worker = int(self.worker_pid.read_text())
        self.addCleanup(npdev_jobs.kill_tree, worker)
        return middle, worker

    def _until(self, done, message: str) -> None:
        deadline = time.monotonic() + 30
        while not done():
            self.assertLess(time.monotonic(), deadline, message)
            time.sleep(0.1)

    def test_a_killed_upgrade_takes_its_build_with_it_and_nothing_else(self):
        bystander = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(120)"])
        self.addCleanup(bystander.wait, 30)
        self.addCleanup(bystander.kill)
        middle, worker = self._start("wait")
        self.assertTrue(npdev_jobs.pid_alive(worker))
        middle.kill()  # TerminateProcess: no Python code runs
        middle.wait(30)
        self._until(lambda: not npdev_jobs.pid_alive(worker), "the build survived the killed upgrade")
        self.assertIsNone(bystander.poll(), "a process the upgrade did not start was stopped")

    def test_ctrl_c_takes_the_build_with_it(self):
        middle, worker = self._start("interrupt")
        middle.wait(30)
        self._until(lambda: not npdev_jobs.pid_alive(worker), "the build survived the interrupted upgrade")

    def test_a_finished_upgrade_leaves_what_it_started_running(self):
        middle, worker = self._start("finish")
        self.assertEqual(middle.wait(30), 0)
        time.sleep(1)
        self.assertTrue(npdev_jobs.pid_alive(worker), "the booted app must outlive the command")

    @unittest.skipUnless(shutil.which("py"), "needs the py launcher, which npdev.bat prefers")
    def test_the_same_holds_through_the_py_launcher(self):
        middle, worker = self._start("finish", python=("py", "-3"))
        self.assertEqual(middle.wait(30), 0)
        time.sleep(1)
        self.assertTrue(npdev_jobs.pid_alive(worker), "the booted app died with the py launcher's own job")
        npdev_jobs.kill_tree(worker)
        self.worker_pid.unlink()
        middle, worker = self._start("wait", python=("py", "-3"))
        middle.kill()
        middle.wait(30)
        self._until(lambda: not npdev_jobs.pid_alive(worker), "the build survived the killed upgrade")


@unittest.skipUnless(sys.platform.startswith("linux"), "the parent-death signal is Linux's")
class KilledUpgradeOnLinuxTest(unittest.TestCase):
    """Real processes: SIGKILL runs no code of the upgrade, so the kernel has to stop what it was waiting for."""

    MIDDLE = """
import sys, time
sys.path.insert(0, sys.argv[1])
import npdev_app_upgrade, npdev_cli
if sys.argv[2] == "build":
    npdev_cli._run_bounded(["sh", sys.argv[3]], sys.argv[4], time.monotonic() + 100)
else:
    npdev_app_upgrade.impact_run(sys.argv[3], "app.jar", sys.argv[4], "dev", timeout=100)
"""

    def _kill_while_waiting(self, step: str) -> None:
        with TemporaryDirectory() as tmp:
            folder = Path(tmp)
            pid_file = folder / "worker.pid"
            (folder / "worker.py").write_text(
                "import os, sys, time\n"
                "open(sys.argv[1] + '.part', 'w').write(str(os.getpid()))\n"
                "os.replace(sys.argv[1] + '.part', sys.argv[1])\n"
                "time.sleep(120)\n", encoding="utf-8")
            # `exec`, as gradlew starts Java
            program = folder / "program.sh"
            program.write_text(f'#!/bin/sh\nexec "{sys.executable}" "{folder / "worker.py"}" "{pid_file}"\n',
                               encoding="utf-8")
            program.chmod(0o755)
            (folder / "middle.py").write_text(self.MIDDLE, encoding="utf-8")
            middle = subprocess.Popen([sys.executable, "-B", str(folder / "middle.py"), str(CLI_DIR), step,
                                       str(program), str(folder)])
            self.addCleanup(middle.kill)
            deadline = time.monotonic() + 30
            while not pid_file.is_file():
                self.assertLess(time.monotonic(), deadline, "the worker did not start")
                time.sleep(0.1)
            worker = int(pid_file.read_text())

            def stop_worker() -> None:  # this one process: it shares this test run's process group
                if npdev_jobs.pid_alive(worker):
                    os.kill(worker, signal.SIGKILL)

            self.addCleanup(stop_worker)
            middle.kill()  # SIGKILL
            middle.wait(30)
            while npdev_jobs.pid_alive(worker):
                self.assertLess(time.monotonic(), deadline, f"the {step} survived the killed upgrade")
                time.sleep(0.1)

    def test_a_killed_upgrade_takes_its_build_with_it(self):
        self._kill_while_waiting("build")

    def test_a_killed_upgrade_takes_its_impact_check_with_it(self):
        self._kill_while_waiting("impact")


class UpgradeFindsTheModelTest(unittest.TestCase):
    """`upgrade --app` run from any folder, with no --model. An app built by beta1.21 `run app` records nothing about
    where it came from: the answer then has to say exactly what to pass."""

    _patch_world = UpgradeAppTest._patch_world
    _check = UpgradeAppTest._check

    def setUp(self):
        UpgradeAppTest.setUp(self)
        empty = Path(self._tmp.name) / "elsewhere"
        empty.mkdir()
        cwd = mock.patch.object(Path, "cwd", return_value=empty)
        cwd.start()
        self.addCleanup(cwd.stop)
        record = self.app.record
        self.app.record = lambda **kw: {**record(**kw), "modelPath": None}

    def _record_source(self, model: Path, config: Path) -> None:
        (self.app.root / "data" / "npdev-source.json").write_text(
            json.dumps({"model": str(model), "config": str(config)}), encoding="utf-8")

    def test_the_model_and_config_the_app_was_generated_from_are_used(self):
        other = Path(self._tmp.name) / "settings.json"
        other.write_text("{}", encoding="utf-8")
        self._record_source(self.app.model, other)
        result = self._check(model=None)
        self.assertEqual([], result["diagnostics"])
        self.assertEqual(str(self.app.model.resolve()), result["model"])
        self.assertEqual(str(other), self._inferred_config())

    def _inferred_config(self) -> str:
        app, _ = npdev_app_upgrade._probe(_args(self.app, model=None), npdev_cli)
        infer_args, failure = npdev_app_upgrade._infer_model(_args(self.app, model=None), npdev_cli, app, 60)
        self.assertIsNone(failure)
        return infer_args.config

    def test_without_a_record_it_says_what_to_pass_and_points_at_the_folder_beside_the_app(self):
        beside = Path(self._tmp.name) / "demo"
        beside.mkdir()
        for name in ("model.json", "config.json"):
            (beside / name).write_text("{}", encoding="utf-8")
        result = self._check(model=None)
        diagnostic = next(d for d in result["diagnostics"] if d["code"] == "MODEL_NOT_FOUND")
        self.assertIn("does not record", diagnostic["message"])
        self.assertIn(f'--model "{beside.resolve() / "model.json"}"', diagnostic["suggestedFix"])
        self.assertIn(f'--config "{beside.resolve() / "config.json"}"', diagnostic["suggestedFix"])
        self.assertIsNone(result["model"], "a folder that only looks right is never used by itself")

    def test_without_a_record_or_a_folder_it_still_names_both_arguments(self):
        result = self._check(model=None)
        diagnostic = next(d for d in result["diagnostics"] if d["code"] == "MODEL_NOT_FOUND")
        self.assertIn("--model <your model.json>", diagnostic["suggestedFix"])
        self.assertIn("--config <your config.json>", diagnostic["suggestedFix"])

    def test_a_recorded_model_that_is_gone_is_named(self):
        self._record_source(Path(self._tmp.name) / "moved" / "model.json", Path(self._tmp.name) / "config.json")
        result = self._check(model=None)
        diagnostic = next(d for d in result["diagnostics"] if d["code"] == "MODEL_NOT_FOUND")
        self.assertIn("moved", diagnostic["message"])


class GenerateRecordsItsSourceTest(unittest.TestCase):
    """Both ways of generating an app leave behind which model and config they used."""

    def setUp(self):
        self._tmp = TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        root = Path(self._tmp.name).resolve()
        self.model = root / "model.json"
        self.config = root / "config.json"
        for path in (self.model, self.config):
            path.write_text("{}", encoding="utf-8")
        (root / "gradlew").write_text("", encoding="utf-8")
        self.app_root = root / "out-app"
        done = argparse.Namespace(returncode=0, stdout="", stderr="")
        for name, value in (("gradle_wrapper", root / "gradlew"), ("_run_bounded", done),
                            ("_run_with_phase_narration", None), ("claim_artifact_dir", None),
                            ("stage_seeds_into_final_app", None), ("_emit_static_pages", None),
                            ("_missing_generate_input", None), ("resolve_web_assets_root", None),
                            ("_tell_if_jars_stale", None)):
            patch = mock.patch.object(npdev_cli, name, return_value=value)
            patch.start()
            self.addCleanup(patch.stop)
        self.args = argparse.Namespace(model=str(self.model), config=str(self.config), output=str(self.app_root))

    def _recorded(self) -> dict:
        path = self.app_root / "data" / "npdev-source.json"
        self.assertTrue(path.is_file(), "nothing says which model the app was generated from")
        return json.loads(path.read_text(encoding="utf-8"))

    def test_run_app_records_it(self):
        ok, output = npdev_cli._generate_phase_captured(npdev_cli.repo_root(), self.args, self.app_root, 0.0)
        self.assertTrue(ok, output)
        self.assertEqual((str(self.model), str(self.config)),
                         (self._recorded()["model"], self._recorded()["config"]))

    def test_generate_app_records_it(self):
        with mock.patch("sys.stdout"), mock.patch("sys.stderr"):
            npdev_cli.run_generate(self.args)
        self.assertEqual((str(self.model), str(self.config)),
                         (self._recorded()["model"], self._recorded()["config"]))


class ServiceStateTest(unittest.TestCase):
    """X0: a probe that cannot run answers "unknown", never "no"."""

    def _run(self, returncode=0, stdout=""):
        return mock.patch.object(npdev_app_upgrade.subprocess, "run",
                                 return_value=mock.Mock(returncode=returncode, stdout=stdout))

    def test_windows_task_listed_is_yes_and_absent_is_no(self):
        listing = '"\\Other","N/A","Ready"\n"\\npdev-my-app","N/A","Ready"\n'
        with self._run(stdout=listing):
            self.assertEqual(npdev_app_upgrade.service_state("my app", True), "yes")
        with self._run(stdout='"\\npdev-my-app-2","N/A","Ready"\n'):
            self.assertEqual(npdev_app_upgrade.service_state("my app", True), "no")

    def test_windows_query_failure_or_missing_binary_is_unknown(self):
        with self._run(returncode=1):
            self.assertEqual(npdev_app_upgrade.service_state("a", True), "unknown")
        with mock.patch.object(npdev_app_upgrade.subprocess, "run", side_effect=FileNotFoundError):
            self.assertEqual(npdev_app_upgrade.service_state("a", True), "unknown")

    def test_linux_load_state(self):
        with mock.patch.object(npdev_app_upgrade.shutil, "which", return_value="/bin/systemctl"):
            for stdout, returncode, expected in [("not-found\n", 0, "no"), ("masked\n", 0, "no"),
                                                 ("loaded\n", 0, "yes"), ("", 0, "unknown"),
                                                 ("loaded\n", 1, "unknown")]:
                with self._run(returncode=returncode, stdout=stdout):
                    self.assertEqual(npdev_app_upgrade.service_state("zz-no-such-npdev-app", False),
                                     expected, stdout)

    def test_linux_without_systemctl_is_no(self):
        with mock.patch.object(npdev_app_upgrade.shutil, "which", return_value=None):
            self.assertEqual(npdev_app_upgrade.service_state("zz-no-such-npdev-app", False), "no")


class UpgradeParserTest(unittest.TestCase):
    def test_package_mode_is_unchanged_and_app_mode_needs_one_of_them(self):
        with mock.patch.object(npdev_cli, "run_upgrade", return_value=0) as legacy:
            self.assertEqual(npdev_cli.main(["upgrade", "--package", "p", "--target", "t"]), 0)
            legacy.assert_called_once()
        with mock.patch.object(npdev_app_upgrade, "upgrade_app", return_value={"ok": True}) as new:
            with mock.patch("builtins.print"):
                self.assertEqual(npdev_cli.main(["upgrade", "--app", "x"]), 0)
            new.assert_called_once()
        with mock.patch("builtins.print"), mock.patch("sys.stderr"):
            self.assertNotEqual(npdev_cli.main(["upgrade"]), 0)

    def test_app_check_never_reaches_the_upgrade(self):
        with mock.patch.object(npdev_app_upgrade, "upgrade_app") as upgrade, \
                mock.patch.object(npdev_app_upgrade, "check_app", return_value={"ok": False}) as check, \
                mock.patch("builtins.print"):
            self.assertEqual(npdev_cli.main(["upgrade", "--app", "x", "--check"]), 2)
        check.assert_called_once()
        upgrade.assert_not_called()


if __name__ == "__main__":
    unittest.main()
