"""OPS-12: `npdev upgrade --app` orchestrator (npdev_app_upgrade.upgrade_app).

Every subprocess / run_app / validator call is patched: what this file owns is the ORDER of the phases,
the backup contents, and the rollback decisions -- not whether Gradle or the JVM work (the manual
end-to-end upgrade of a real app proves that).

Run with:
    python -m unittest discover -s NPDevCli/tests -p "test_app_upgrade.py" -v
"""

from __future__ import annotations

import argparse
import json
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_app_upgrade  # noqa: E402
import npdev_cli  # noqa: E402


class FakeApp:
    """A generated-app tree plus a fake `run_app` that behaves like the real one on disk: the
    stop_after_build call REGENERATES (wipes everything but data/logs/secrets, writes a new jar)."""

    def __init__(self, root: Path, engine: str = "H2Local"):
        self.root = root / "demo-app"
        self.engine = engine
        (self.root / "_ops").mkdir(parents=True)
        (self.root / "_ops" / "marker.txt").write_text("old-ops", encoding="utf-8")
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

    def record(self, *, listening: bool = False) -> dict:
        return {"isAppRoot": True, "finalAppRoot": str(self.root), "name": "demo", "port": 8299,
                "engine": self.engine, "dataRoot": str(self.root / "data"), "listening": listening,
                "modelPath": str(self.model)}

    def run_app(self, ns: argparse.Namespace) -> dict:
        self.calls.append({"stop_after_build": ns.stop_after_build, "skip": ns.skip_generate_and_build,
                           "destructive_ack": getattr(ns, "destructive_ack", None)})
        if ns.stop_after_build:
            for child in list(self.root.iterdir()):
                if child.name not in ("data", "logs", "secrets"):
                    if child.is_dir():
                        import shutil
                        shutil.rmtree(child)
                    else:
                        child.unlink()
            if not self.build_ok:
                return {"ok": False, "phase": "BUILD",
                        "diagnostics": [{"code": "BUILD_FAILED", "message": "boom"}]}
            (self.root / "build" / "libs").mkdir(parents=True)
            jar = self.root / "build" / "libs" / "FinalExec-0.1.0.jar"
            jar.write_bytes(b"NEW-JAR")
            (self.root / "npdev-generated").mkdir()
            (self.root / "npdev-generated" / "compiled-model.json").write_text("new-model", encoding="utf-8")
            return {"ok": True, "phase": "BUILD", "jarPath": str(jar), "diagnostics": []}
        # a BOOT: the new JVM "migrates" the embedded data before it fails, the old one just boots
        jar = (self.root / "build" / "libs" / "FinalExec-0.1.0.jar").read_bytes()
        self.boot_jars.append(jar)
        ok = self.new_boot_ok if jar == b"NEW-JAR" else self.old_boot_ok
        if jar == b"NEW-JAR":
            (self.root / "data" / "app.mv.db").write_bytes(b"half-migrated")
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

    def test_not_an_app_is_refused(self):
        with mock.patch.object(npdev_cli.npdev_monitor, "probe_app",
                               return_value={"isAppRoot": False, "detail": "not a generated NPDev app"}):
            result = npdev_app_upgrade.upgrade_app(_args(self.app), npdev_cli)
        self.assertEqual(result["outcome"], "REFUSED")
        self.assertEqual(result["diagnostics"][0]["code"], "NOT_AN_APP")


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
