"""Tests for R9.5's `npdev package` + `npdev upgrade` (npdev_cli.py: `run_package`, `run_upgrade`,
`_find_runnable_jar`, `_app_datasource_summary`, `_read_package_manifest`, `_hash_tree`).

PREMISE CHECKED BEFORE WRITING ANY OF THIS (see npdev_cli.py's own R9.5 module comment for the
full detail):
  1. Running an already-built app needs only a JRE + PowerShell (`java -jar <FinalExec-*.jar>`,
     read verbatim out of a real `App/_ops/Start-App.ps1`) -- never the Gradle wrapper, never a
     JDK. `package`/`upgrade` close the PACKAGING gap, not a "cannot run without a build toolchain"
     gap that did not actually exist for an already-built app.
  2. `resolved-db-plan.json` is NOT what a running app connects to -- `application-npdev-db.
     properties`, compiled into the built jar, is. Confirmed on a real sample under
     `D:\\WorkSpace\\NPDev\\Build\\generated-finalapps\\r94-simple-user-registry` before writing
     any of this code. `package` therefore never edits the plan to "retarget" a database (it
     wouldn't do anything); its manifest reports a REDACTED datasource summary purely for
     information.
  3. Regeneration spares exactly `data`/`logs`/`secrets` (CLAUDE.md's three-seam rule) -- `upgrade`
     must respect the same three and invent no fourth. Proven below with an actual before/after
     byte-hash comparison of those three directories across an in-place upgrade, not merely
     asserted.

Stdlib-only (unittest). Run with:
    python -m unittest NPDevCli.tests.test_package_upgrade -v
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import shutil
import subprocess
import tempfile
import unittest
import zipfile
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock

import sys
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_app_upgrade  # noqa: E402
import npdev_cli  # noqa: E402
import npdev_monitor  # noqa: E402

CLI_DIR = Path(__file__).resolve().parent.parent


def _build_app(root: Path, *, jar_name: str = "FinalExec-1.0.0.jar", jar_content: bytes = b"jar-bytes-v1",
               server_port: int = 0, db_url: str = "jdbc:h2:file:./data/npdev_sample;MODE=PostgreSQL",
               engine: str = "H2Local", java_version: str = "17", app_id: str = "sample-app") -> Path:
    """A minimal synthetic FinalApp tree -- just enough for `npdev_monitor.discovery_rule`/
    `probe_app` to recognize it and for `run_package`/`run_upgrade` to find what they look for.
    Mirrors the REAL layout read from a built sample app before writing this test (see this
    module's own docstring)."""
    (root / "_ops").mkdir(parents=True, exist_ok=True)
    plan = {
        "appId": app_id, "serverPort": server_port, "defaultSpringProfiles": "dev",
        "engine": engine, "storageMode": "jdbc", "username": "sa", "password": "super-secret-pw",
        "host": "localhost", "hostPort": 0, "resolvedDatabaseName": "npdev_sample",
        "requestedDatabaseName": "npdev_sample", "physicalDatabase": True,
    }
    (root / "_ops" / "resolved-db-plan.json").write_text(json.dumps(plan, indent=2), encoding="utf-8")
    for script in ("Start-App.ps1", "Stop-App.ps1", "Status-App.ps1",
                   "Start-Environment.ps1", "Stop-Environment.ps1"):
        (root / "_ops" / script).write_text(f"# {script} for {root.name}\n", encoding="utf-8")
    (root / ".npdev-root").write_text("", encoding="utf-8")
    (root / "gradle.properties").write_text(f"npdevAppJavaVersion={java_version}\n", encoding="utf-8")

    libs = root / "build" / "libs"
    libs.mkdir(parents=True, exist_ok=True)
    (libs / jar_name).write_bytes(jar_content)
    (libs / jar_name.replace(".jar", "-plain.jar")).write_bytes(b"PLAIN-JAR-NOT-RUNNABLE")

    props_dir = root / "build" / "resources" / "main"
    props_dir.mkdir(parents=True, exist_ok=True)
    (props_dir / "application-npdev-db.properties").write_text(
        f"npdev.database.engine={engine}\nspring.datasource.url={db_url}\n"
        f"spring.datasource.username=sa\nspring.datasource.password=super-secret-pw\n",
        encoding="utf-8")

    (root / "data").mkdir(parents=True, exist_ok=True)
    (root / "data" / "npdev_sample.mv.db").write_bytes(b"DATABASE-BYTES-DO-NOT-LOSE-ME")
    (root / "logs").mkdir(parents=True, exist_ok=True)
    (root / "logs" / "app-20260101T000000Z.log").write_text("boot ok\n", encoding="utf-8")
    (root / "secrets").mkdir(parents=True, exist_ok=True)
    (root / "secrets" / "api-key.env").write_text("NPDEV_AUTH_API_KEYS=realkey=dev:developer:admin\n",
                                                    encoding="utf-8")
    (root / "secrets" / "agent-proxy.env.example").write_text("# ANTHROPIC_API_KEY=\n", encoding="utf-8")
    return root


class RunPackageUnitTest(unittest.TestCase):
    def test_package_bundles_runnable_jar_excludes_plain_jar(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_root = _build_app(Path(tmp) / "app")
            out_dir = Path(tmp) / "out"
            args = argparse.Namespace(app=str(app_root), out=str(out_dir), zip=False, force=False)
            with redirect_stdout(io.StringIO()) as out:
                code = npdev_cli.run_package(args)
            self.assertEqual(0, code, out.getvalue())

            jar = out_dir / "app" / "build" / "libs" / "FinalExec-1.0.0.jar"
            self.assertTrue(jar.is_file())
            self.assertEqual(b"jar-bytes-v1", jar.read_bytes())
            self.assertFalse((out_dir / "app" / "build" / "libs" / "FinalExec-1.0.0-plain.jar").exists())

    def test_package_never_ships_source_data_logs_or_real_secrets(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_root = _build_app(Path(tmp) / "app")
            out_dir = Path(tmp) / "out"
            args = argparse.Namespace(app=str(app_root), out=str(out_dir), zip=False, force=False)
            with redirect_stdout(io.StringIO()):
                npdev_cli.run_package(args)

            self.assertEqual([], list((out_dir / "app" / "data").iterdir()))
            self.assertEqual([], list((out_dir / "app" / "logs").iterdir()))
            self.assertFalse((out_dir / "app" / "secrets" / "api-key.env").exists(),
                              "a real secret must never be bundled into a distributable package")
            self.assertTrue((out_dir / "app" / "secrets" / "agent-proxy.env.example").exists(),
                             "a .example template is safe and useful to ship")

    def test_package_redacts_the_db_plan_password(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_root = _build_app(Path(tmp) / "app")
            out_dir = Path(tmp) / "out"
            args = argparse.Namespace(app=str(app_root), out=str(out_dir), zip=False, force=False)
            with redirect_stdout(io.StringIO()):
                npdev_cli.run_package(args)

            plan = json.loads((out_dir / "app" / "_ops" / "resolved-db-plan.json").read_text(encoding="utf-8"))
            self.assertEqual("<redacted>", plan["password"])
            self.assertEqual("sa", plan["username"], "only the credential itself is redacted, not everything")

    def test_manifest_reports_java_version_and_redacted_database_summary(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_root = _build_app(
                Path(tmp) / "app", java_version="21",
                db_url="jdbc:postgresql://dbhost:5432/npdev?password=super-secret-pw&user=sa",
                engine="Postgres")
            out_dir = Path(tmp) / "out"
            args = argparse.Namespace(app=str(app_root), out=str(out_dir), zip=False, force=False)
            with redirect_stdout(io.StringIO()):
                npdev_cli.run_package(args)

            manifest = json.loads((out_dir / npdev_cli.PACKAGE_MANIFEST_NAME).read_text(encoding="utf-8"))
            self.assertEqual(npdev_cli.PACKAGE_SCHEMA_VERSION, manifest["schemaVersion"])
            self.assertEqual("21", manifest["javaVersionRequired"])
            self.assertEqual("Postgres", manifest["database"]["engine"])
            self.assertNotIn("super-secret-pw", manifest["database"]["url"])
            self.assertIn("<redacted>", manifest["database"]["url"])
            self.assertEqual(sorted(npdev_monitor._CLONE_SPARED_DIR_NAMES), manifest["sparedDirectories"])
            self.assertEqual(f"sha256:{hashlib.sha256(b'jar-bytes-v1').hexdigest()}", manifest["jarSha256"])

    def test_zip_mode_produces_a_zip_with_the_manifest_and_jar(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_root = _build_app(Path(tmp) / "app")
            out_zip = Path(tmp) / "out.zip"
            args = argparse.Namespace(app=str(app_root), out=str(out_zip), zip=False, force=False)
            with redirect_stdout(io.StringIO()):
                npdev_cli.run_package(args)
            self.assertTrue(out_zip.is_file())
            with zipfile.ZipFile(out_zip) as zf:
                names = zf.namelist()
            self.assertIn(npdev_cli.PACKAGE_MANIFEST_NAME, names)
            self.assertIn("app/build/libs/FinalExec-1.0.0.jar", names)

    def test_existing_out_without_force_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_root = _build_app(Path(tmp) / "app")
            out_dir = Path(tmp) / "out"
            out_dir.mkdir()
            args = argparse.Namespace(app=str(app_root), out=str(out_dir), zip=False, force=False)
            with self.assertRaises(npdev_cli.CliError):
                npdev_cli.run_package(args)

    def test_app_with_no_jar_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_root = Path(tmp) / "app"
            (app_root / "_ops").mkdir(parents=True)
            (app_root / "_ops" / "resolved-db-plan.json").write_text(
                json.dumps({"appId": "app", "serverPort": 0}), encoding="utf-8")
            args = argparse.Namespace(app=str(app_root), out=str(Path(tmp) / "out"), zip=False, force=False)
            with self.assertRaises(npdev_cli.CliError):
                npdev_cli.run_package(args)

    def test_not_a_generated_app_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            args = argparse.Namespace(app=tmp, out=str(Path(tmp) / "out"), zip=False, force=False)
            with self.assertRaises(npdev_cli.CliError):
                npdev_cli.run_package(args)


class RunUpgradeUnitTest(unittest.TestCase):
    def _package(self, tmp: Path, **build_kwargs) -> Path:
        app_root = _build_app(tmp / f"src-{len(build_kwargs)}-{build_kwargs.get('jar_content', b'')!r}"[:120], **build_kwargs)
        out_dir = tmp / (app_root.name + "-package")
        with redirect_stdout(io.StringIO()):
            npdev_cli.run_package(argparse.Namespace(app=str(app_root), out=str(out_dir), zip=False, force=False))
        return out_dir

    def test_fresh_install_creates_a_running_layout(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            package = self._package(tmp_path, jar_content=b"v1")
            target = tmp_path / "installed"
            with redirect_stdout(io.StringIO()) as out:
                code = npdev_cli.run_upgrade(argparse.Namespace(package=str(package), target=str(target), force=False))
            report = json.loads(out.getvalue())
            self.assertEqual(0, code, out.getvalue())
            self.assertTrue(report["freshInstall"])
            self.assertTrue((target / "build" / "libs" / "FinalExec-1.0.0.jar").is_file())
            self.assertTrue((target / "_ops" / "Start-App.ps1").is_file())
            self.assertEqual([], list((target / "data").iterdir()))

    def test_in_place_upgrade_preserves_data_logs_secrets_byte_for_byte(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            package_v1 = self._package(tmp_path, jar_content=b"v1")
            target = tmp_path / "installed"
            with redirect_stdout(io.StringIO()):
                npdev_cli.run_upgrade(argparse.Namespace(package=str(package_v1), target=str(target), force=False))

            # Simulate real usage: the installed app accumulates its OWN data/logs/secrets,
            # independent of anything `package`/`upgrade` ever wrote.
            (target / "data" / "real-runtime.mv.db").write_bytes(b"REAL RUNTIME DATA")
            (target / "logs" / "app-real-run.log").write_text("real boot log\n", encoding="utf-8")
            (target / "secrets" / "api-key.env").write_text("NPDEV_AUTH_API_KEYS=liveKey=dev:developer:admin\n",
                                                              encoding="utf-8")
            # And a site-specific DB plan with a REAL password that must survive the upgrade.
            plan_path = target / "_ops" / "resolved-db-plan.json"
            site_plan = json.loads(plan_path.read_text(encoding="utf-8"))
            site_plan["password"] = "THE-REAL-SITE-PASSWORD"
            plan_path.write_text(json.dumps(site_plan), encoding="utf-8")

            def data_in_use() -> dict:  # the upgrade adds its copy under data/backups/, and nothing else
                return {name: digest for name, digest in npdev_cli._hash_tree(target / "data").items()
                        if not name.startswith("backups/")}

            before = data_in_use()
            before_logs = npdev_cli._hash_tree(target / "logs")
            before_secrets = npdev_cli._hash_tree(target / "secrets")
            self.assertTrue(before)  # sanity: there really is something to lose

            package_v2 = self._package(tmp_path, jar_content=b"v2-newer-build")
            with redirect_stdout(io.StringIO()) as out:
                code = npdev_cli.run_upgrade(argparse.Namespace(package=str(package_v2), target=str(target), force=False))
            report = json.loads(out.getvalue())

            self.assertEqual(0, code, out.getvalue())
            self.assertFalse(report["freshInstall"])
            self.assertTrue(report["dataPreserved"], report)
            self.assertEqual(before, data_in_use())
            self.assertEqual(before_logs, npdev_cli._hash_tree(target / "logs"))
            self.assertEqual(before_secrets, npdev_cli._hash_tree(target / "secrets"))

            # The jar was actually swapped to the new build...
            jars = list((target / "build" / "libs").glob("FinalExec-*.jar"))
            self.assertEqual(1, len(jars), "no stale jar left behind")
            self.assertEqual(b"v2-newer-build", jars[0].read_bytes())

            # ...but the site-specific DB plan (with its real password) was left alone, never
            # overwritten by the package's own redacted copy.
            self.assertEqual("THE-REAL-SITE-PASSWORD",
                              json.loads(plan_path.read_text(encoding="utf-8"))["password"])
            self.assertFalse(report["wroteFreshDbPlan"])

            # Two `run_upgrade` calls happened in this test (the initial fresh install, then this
            # in-place upgrade), so the history accumulates two entries -- append-only, per install.
            history = json.loads((target / "_ops" / npdev_cli.UPGRADE_HISTORY_NAME).read_text(encoding="utf-8"))
            self.assertEqual(2, len(history["entries"]))
            self.assertTrue(history["entries"][-1]["dataPreserved"])

    def test_upgrade_refuses_a_running_target_without_force(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            package_v1 = self._package(tmp_path, jar_content=b"v1")
            target = tmp_path / "installed"
            with redirect_stdout(io.StringIO()):
                npdev_cli.run_upgrade(argparse.Namespace(package=str(package_v1), target=str(target), force=False))

            package_v2 = self._package(tmp_path, jar_content=b"v2")
            running_record = {"isAppRoot": True, "finalAppRoot": str(target), "opsDir": str(target / "_ops"),
                              "listening": True, "pid": 12345, "port": 8317}
            with mock.patch.object(npdev_cli.npdev_monitor, "probe_app", return_value=running_record):
                with self.assertRaises(npdev_cli.CliError) as ctx:
                    npdev_cli.run_upgrade(argparse.Namespace(package=str(package_v2), target=str(target), force=False))
            self.assertIn("running", str(ctx.exception))

            # --force overrides the guard.
            with mock.patch.object(npdev_cli.npdev_monitor, "probe_app", return_value=running_record):
                with redirect_stdout(io.StringIO()) as out:
                    code = npdev_cli.run_upgrade(argparse.Namespace(package=str(package_v2), target=str(target), force=True))
            self.assertEqual(0, code, out.getvalue())

    def test_zip_package_can_be_upgraded_from(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            app_root = _build_app(tmp_path / "src", jar_content=b"zipped")
            out_zip = tmp_path / "package.zip"
            with redirect_stdout(io.StringIO()):
                npdev_cli.run_package(argparse.Namespace(app=str(app_root), out=str(out_zip), zip=True, force=False))
            target = tmp_path / "installed"
            with redirect_stdout(io.StringIO()) as out:
                code = npdev_cli.run_upgrade(argparse.Namespace(package=str(out_zip), target=str(target), force=False))
            self.assertEqual(0, code, out.getvalue())
            self.assertTrue((target / "build" / "libs" / "FinalExec-1.0.0.jar").is_file())

    def _installed(self, tmp_path: Path) -> Path:
        package = self._package(tmp_path, jar_content=b"v1")
        target = tmp_path / "installed"
        with redirect_stdout(io.StringIO()):
            npdev_cli.run_upgrade(argparse.Namespace(package=str(package), target=str(target), force=False))
        return target

    def test_check_writes_nothing_and_names_what_would_change(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            target = self._installed(tmp_path)
            package_v2 = self._package(tmp_path, jar_name="FinalExec-2.0.0.jar", jar_content=b"v2")
            before = npdev_cli._hash_tree(target)
            with redirect_stdout(io.StringIO()) as out:
                code = npdev_cli.main(["upgrade", "--package", str(package_v2), "--target", str(target), "--check"])
            report = json.loads(out.getvalue())
            self.assertEqual(0, code, out.getvalue())
            self.assertEqual(before, npdev_cli._hash_tree(target))
            self.assertTrue(report["check"])
            self.assertFalse(report["freshInstall"])
            self.assertEqual(["FinalExec-1.0.0.jar"], report["removedJars"])
            self.assertEqual("FinalExec-2.0.0.jar", report["installedJar"])
            self.assertIn("Start-App.ps1", report["updatedOpsScripts"])
            self.assertFalse(report["wroteFreshDbPlan"])

    def test_check_on_a_new_target_creates_nothing(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            package = self._package(tmp_path, jar_content=b"v1")
            target = tmp_path / "not-there"
            with redirect_stdout(io.StringIO()) as out:
                code = npdev_cli.run_upgrade(argparse.Namespace(
                    package=str(package), target=str(target), force=False, check=True))
            self.assertEqual(0, code, out.getvalue())
            self.assertTrue(json.loads(out.getvalue())["freshInstall"])
            self.assertFalse(target.exists())

    def test_check_reports_a_running_target(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            target = self._installed(tmp_path)
            package_v2 = self._package(tmp_path, jar_content=b"v2")
            record = {"isAppRoot": True, "finalAppRoot": str(target), "opsDir": str(target / "_ops"),
                      "listening": True, "pid": 12345, "port": 8317}
            with mock.patch.object(npdev_cli.npdev_monitor, "probe_app", return_value=record), \
                    redirect_stdout(io.StringIO()) as out:
                code = npdev_cli.run_upgrade(argparse.Namespace(
                    package=str(package_v2), target=str(target), force=False, check=True))
            report = json.loads(out.getvalue())
            self.assertEqual(2, code)
            self.assertFalse(report["ok"])
            self.assertEqual(["APP_RUNNING"], [d["code"] for d in report["diagnostics"]])

    def test_a_package_without_a_jar_leaves_the_installed_jar_alone(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            target = self._installed(tmp_path)
            broken = self._package(tmp_path, jar_content=b"v2")
            for jar in (broken / "app" / "build" / "libs").glob("*.jar"):
                jar.unlink()
            with self.assertRaises(npdev_cli.CliError):
                npdev_cli.run_upgrade(argparse.Namespace(package=str(broken), target=str(target), force=False))
            self.assertEqual(b"v1", (target / "build" / "libs" / "FinalExec-1.0.0.jar").read_bytes())

    def test_package_without_manifest_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            not_a_package = Path(tmp) / "junk"
            not_a_package.mkdir()
            with self.assertRaises(npdev_cli.CliError):
                npdev_cli.run_upgrade(argparse.Namespace(package=str(not_a_package),
                                                          target=str(Path(tmp) / "t"), force=False))


# A process that dies in the middle of the swap: the jar and npdev-generated/ are new, _ops/ is not yet.
_KILLED_MID_SWAP = """
import argparse, os, sys
sys.path.insert(0, sys.argv[1])
import npdev_cli
npdev_cli._copy_ops_tree = lambda *ignored: os._exit(9)
npdev_cli.run_upgrade(argparse.Namespace(package=sys.argv[2], target=sys.argv[3], force=False))
"""


class PackageUpgradeKeepsAWayBackTest(unittest.TestCase):
    """`upgrade --package` on an installed app: a copy of the code and the embedded data first, and a swap that
    does not finish is undone."""

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name)
        self.target = self.tmp / "installed"
        self._run(self._package("v1"))
        (self.target / "data" / "app.mv.db").write_bytes(b"CUSTOMERS")

    def _package(self, version: str) -> Path:
        source = _build_app(self.tmp / f"src-{version}", jar_content=f"jar-{version}".encode())
        (source / "npdev-generated").mkdir()
        (source / "npdev-generated" / "model.txt").write_text(version, encoding="utf-8")
        (source / "_ops" / "Start-App.ps1").write_text(f"# {version}", encoding="utf-8")
        out = self.tmp / f"package-{version}"
        with redirect_stdout(io.StringIO()):
            npdev_cli.run_package(argparse.Namespace(app=str(source), out=str(out), zip=False, force=False))
        return out

    def _run(self, package: Path, *, force: bool = False, **extra) -> dict:
        args = argparse.Namespace(package=str(package), target=str(self.target), force=force, **extra)
        with redirect_stdout(io.StringIO()) as out:
            code = npdev_cli.run_upgrade(args)
        self.assertEqual(0, code, out.getvalue())
        return json.loads(out.getvalue())

    def _kill_during_upgrade(self, package: Path) -> None:
        script = self.tmp / "killed.py"
        script.write_text(_KILLED_MID_SWAP, encoding="utf-8")
        done = subprocess.run([sys.executable, "-B", str(script), str(CLI_DIR), str(package), str(self.target)],
                              capture_output=True, text=True, timeout=120)
        self.assertEqual(9, done.returncode, done.stdout + done.stderr)
        self.assertEqual(("jar-v2", "v2", "# v1"), self._installed())  # half of each

    @staticmethod
    def _version(root: Path) -> tuple[str, str, str]:
        jar = next((root / "build" / "libs").glob("FinalExec-*.jar"))
        return (jar.read_text(encoding="utf-8"),
                (root / "npdev-generated" / "model.txt").read_text(encoding="utf-8"),
                (root / "_ops" / "Start-App.ps1").read_text(encoding="utf-8"))

    def _installed(self) -> tuple[str, str, str]:
        return self._version(self.target)

    def _data(self) -> bytes:
        return (self.target / "data" / "app.mv.db").read_bytes()

    def _backups(self) -> list[Path]:
        return sorted((self.target / "data" / "backups").glob("pre-upgrade-*"))

    @staticmethod
    def _codes(report: dict) -> list[str]:
        return [d["code"] for d in report["diagnostics"]]

    def _set_engine(self, engine: str) -> None:
        path = self.target / "_ops" / "resolved-db-plan.json"
        plan = json.loads(path.read_text(encoding="utf-8"))
        plan["engine"] = engine
        path.write_text(json.dumps(plan), encoding="utf-8")

    def _backup_script(self) -> None:
        (self.target / "deploy").mkdir()
        (self.target / "deploy" / "backup.sh").write_text("#!/bin/sh\n", encoding="utf-8")

    def test_the_version_and_the_data_from_before_are_kept(self):
        report = self._run(self._package("v2"))
        self.assertEqual(("jar-v2", "v2", "# v2"), self._installed())
        backup = Path(report["backupDir"])
        self.assertEqual([backup], self._backups())
        self.assertEqual(b"jar-v1", (backup / "code" / "FinalExec-1.0.0.jar").read_bytes())
        self.assertEqual("v1", (backup / "code" / "npdev-generated" / "model.txt").read_text(encoding="utf-8"))
        self.assertEqual("# v1", (backup / "code" / "_ops" / "Start-App.ps1").read_text(encoding="utf-8"))
        self.assertEqual(b"CUSTOMERS", (backup / "data" / "app.mv.db").read_bytes())
        self.assertEqual(["PREVIOUS_VERSION_KEPT"], self._codes(report))
        self.assertTrue(report["dataPreserved"])

    def test_a_new_install_and_a_check_make_no_copy(self):
        package = self._package("v2")
        self.assertIsNone(self._run(package, check=True)["backupDir"])
        self.assertEqual([], self._backups())
        self.target = self.tmp / "second"
        self.assertIsNone(self._run(package)["backupDir"])
        self.assertEqual([], self._backups())

    def test_a_swap_that_fails_is_undone(self):
        package = self._package("v2")
        with mock.patch.object(npdev_cli, "_copy_ops_tree", side_effect=OSError("disk full")), \
                self.assertRaises(npdev_cli.CliError) as ctx:
            self._run(package)
        self.assertIn("was put back", str(ctx.exception))
        self.assertEqual(("jar-v1", "v1", "# v1"), self._installed())
        self.assertEqual(b"CUSTOMERS", self._data())

    def test_a_swap_stopped_with_ctrl_c_is_undone(self):
        package = self._package("v2")
        with mock.patch.object(npdev_cli, "_copy_ops_tree", side_effect=KeyboardInterrupt), \
                mock.patch.object(sys, "stderr", io.StringIO()), self.assertRaises(KeyboardInterrupt):
            self._run(package)
        self.assertEqual(("jar-v1", "v1", "# v1"), self._installed())

    def test_the_next_run_puts_back_what_a_killed_upgrade_left(self):
        package = self._package("v2")
        self._kill_during_upgrade(package)
        report = self._run(package)
        self.assertEqual(["PREVIOUS_VERSION_PUT_BACK", "PREVIOUS_VERSION_KEPT"], self._codes(report))
        code = Path(report["backupDir"]) / "code"
        self.assertEqual(b"jar-v1", (code / "FinalExec-1.0.0.jar").read_bytes())  # a way back that works
        self.assertEqual("v1", (code / "npdev-generated" / "model.txt").read_text(encoding="utf-8"))
        self.assertEqual(("jar-v2", "v2", "# v2"), self._installed())
        self.assertEqual(b"CUSTOMERS", self._data())

    def test_an_app_rebuilt_by_a_script_after_a_killed_upgrade_is_kept(self):
        package = self._package("v2")
        self._kill_during_upgrade(package)
        (self.target / "_ops" / "upgrade-build.json").unlink()  # every generate writes _ops/ anew
        jar = self.target / "build" / "libs" / "FinalExec-1.0.0.jar"
        with zipfile.ZipFile(jar, "w") as archive:
            archive.writestr("BOOT-INF/theirs", "theirs")
        theirs = jar.read_bytes()
        report = self._run(package)
        self.assertIn("UNFINISHED_UPGRADE_KEPT", self._codes(report))
        self.assertEqual(theirs, (Path(report["backupDir"]) / "code" / jar.name).read_bytes())

    def test_a_lost_toolbox_does_not_turn_the_next_run_into_a_new_install(self):
        plan_path = self.target / "_ops" / "resolved-db-plan.json"
        plan = json.loads(plan_path.read_text(encoding="utf-8"))
        plan["password"] = "THIS-INSTALL'S-OWN"
        plan_path.write_text(json.dumps(plan), encoding="utf-8")
        package = self._package("v2")
        self._kill_during_upgrade(package)
        shutil.rmtree(self.target / "_ops")  # killed while the previous _ops/ was being put back
        report = self._run(package)
        self.assertFalse(report["freshInstall"], report)
        self.assertEqual("THIS-INSTALL'S-OWN", json.loads(plan_path.read_text(encoding="utf-8"))["password"])

    def test_nothing_is_put_back_under_a_running_app(self):
        package = self._package("v2")
        self._kill_during_upgrade(package)
        record = {"isAppRoot": True, "finalAppRoot": str(self.target), "opsDir": str(self.target / "_ops"),
                  "engine": "H2Local", "listening": True, "pid": 12345, "port": 8317}
        with mock.patch.object(npdev_cli.npdev_monitor, "probe_app", return_value=record):
            report = self._run(package, force=True)
        self.assertEqual(["PREVIOUS_VERSION_KEPT", "DATA_COPIED_WHILE_RUNNING"], self._codes(report))

    def test_an_undo_that_fails_too_says_where_the_copy_is(self):
        package = self._package("v2")
        with mock.patch.object(npdev_cli, "_copy_ops_tree", side_effect=OSError("disk full")), \
                mock.patch.object(npdev_app_upgrade, "restore", side_effect=PermissionError("jar in use")), \
                self.assertRaises(npdev_cli.CliError) as ctx:
            self._run(package)
        self.assertIn(str(self._backups()[0] / "code"), str(ctx.exception))
        report = self._run(package)
        self.assertIn("PREVIOUS_VERSION_PUT_BACK", self._codes(report))
        self.assertEqual(b"jar-v1", (Path(report["backupDir"]) / "code" / "FinalExec-1.0.0.jar").read_bytes())

    def test_a_copy_that_cannot_be_made_refuses_and_changes_nothing(self):
        package = self._package("v2")
        with mock.patch.object(npdev_app_upgrade, "backup_embedded_data", side_effect=OSError("no space")), \
                self.assertRaises(npdev_cli.CliError) as ctx:
            self._run(package)
        self.assertIn("nothing was changed", str(ctx.exception))
        self.assertEqual(("jar-v1", "v1", "# v1"), self._installed())
        self.assertEqual([], self._backups())

    def test_a_failed_database_dump_refuses_unless_the_person_made_one(self):
        self._set_engine("Postgres")
        self._backup_script()
        package = self._package("v2")
        failed = mock.Mock(returncode=1, stdout="", stderr="the database is down")
        with mock.patch.object(npdev_app_upgrade, "backup_server_data", return_value=failed) as dump:
            with self.assertRaises(npdev_cli.CliError) as ctx:
                self._run(package)
            self.assertIn("--skip-db-backup", str(ctx.exception))
            self.assertEqual(("jar-v1", "v1", "# v1"), self._installed())
            self.assertEqual([], self._backups())
            dump.reset_mock()
            self.assertIn("DB_NOT_BACKED_UP", self._codes(self._run(package, skip_db_backup=True)))
            dump.assert_not_called()

    def test_a_database_dump_is_kept_with_the_copy_or_its_absence_is_said(self):
        self._set_engine("Postgres")
        self.assertIn("DB_NOT_BACKED_UP", self._codes(self._run(self._package("v2"))))
        self._backup_script()
        (self.target / "dump.sql").write_text("-- rows", encoding="utf-8")
        made = mock.Mock(returncode=0, stdout="Done: dump.sql\n", stderr="")
        with mock.patch.object(npdev_app_upgrade, "backup_server_data", return_value=made):
            report = self._run(self._package("v3"))
        self.assertIn("DB_BACKED_UP", self._codes(report))
        self.assertEqual("-- rows", (Path(report["backupDir"]) / "db-dump" / "dump.sql").read_text(encoding="utf-8"))

    def test_a_second_upgrade_at_the_same_time_is_refused(self):
        package = self._package("v2")
        with npdev_app_upgrade._one_upgrade_at_a_time(npdev_cli, self.target):
            with self.assertRaises(npdev_cli.CliError) as ctx:
                self._run(package)
        self.assertIn("another upgrade", str(ctx.exception))
        self.assertEqual(("jar-v1", "v1", "# v1"), self._installed())
        self.assertEqual([], self._backups())
        self._run(package)  # free again once the first one ends

    def test_every_jar_the_swap_removes_is_kept(self):
        (self.target / "build" / "libs" / "FinalExec-0.9.0.jar").write_bytes(b"jar-before-that")
        code = Path(self._run(self._package("v2"))["backupDir"]) / "code"
        self.assertEqual(b"jar-before-that", (code / "FinalExec-0.9.0.jar").read_bytes())
        self.assertEqual(b"jar-v1", (code / "FinalExec-1.0.0.jar").read_bytes())

    def test_an_undo_on_a_full_disk_never_leaves_the_app_without_a_jar(self):
        backup = Path(self._run(self._package("v2"))["backupDir"])
        with mock.patch.object(npdev_app_upgrade.shutil, "copy2", side_effect=OSError("disk full")), \
                self.assertRaises(OSError):
            npdev_app_upgrade.restore(self.target, backup, embedded=False)
        self.assertEqual(b"jar-v2", (self.target / "build" / "libs" / "FinalExec-1.0.0.jar").read_bytes())

    def test_restoring_data_never_deletes_the_copy_it_restores_from(self):
        backup = self.target / "data" / "backups" / "pre-upgrade-20260101T000000Z"
        (backup / "data").mkdir(parents=True)
        (backup / "code").mkdir()
        (backup / "data" / "kept.txt").write_text("from before", encoding="utf-8")
        npdev_app_upgrade.restore(self.target, backup, embedded=True, data_root=self.target)
        self.assertTrue((backup / "data" / "kept.txt").is_file())

    def test_scripts_kept_beside_the_app_are_copied_and_put_back(self):
        old_layout = self.tmp / "old-layout"
        shutil.move(str(self.target), str(old_layout / "App"))
        shutil.move(str(old_layout / "App" / "_ops"), str(old_layout / "_ops"))
        plan_path = old_layout / "_ops" / "resolved-db-plan.json"
        plan = json.loads(plan_path.read_text(encoding="utf-8"))
        plan["finalAppPath"] = "App"
        plan_path.write_text(json.dumps(plan), encoding="utf-8")
        self.target = old_layout
        script = old_layout / "_ops" / "Start-App.ps1"
        package = self._package("v2")

        real_copy = npdev_cli._copy_ops_tree

        def scripts_then_full_disk(source, dest):
            real_copy(source, dest)
            raise OSError("disk full")

        with mock.patch.object(npdev_cli, "_copy_ops_tree", side_effect=scripts_then_full_disk), \
                self.assertRaises(npdev_cli.CliError):
            self._run(package)
        self.assertEqual("# v1", script.read_text(encoding="utf-8"))
        backup = Path(self._run(package)["backupDir"])
        self.assertEqual("# v2", script.read_text(encoding="utf-8"))
        self.assertEqual("# v1", (backup / "code" / "_ops-beside-the-app" / "Start-App.ps1").read_text(encoding="utf-8"))

    def test_a_toolbox_that_cannot_be_put_back_stops_the_run(self):
        package = self._package("v2")
        self._kill_during_upgrade(package)
        shutil.rmtree(self.target / "_ops")
        with mock.patch.object(npdev_app_upgrade.shutil, "copytree", side_effect=OSError("disk full")), \
                self.assertRaises(npdev_cli.CliError) as ctx:
            self._run(package)
        self.assertIn("could not be put back", str(ctx.exception))
        self.assertFalse((self.target / "_ops").exists())  # not installed over as if it were new

    def test_a_start_that_cannot_be_written_down_changes_nothing(self):
        package = self._package("v2")
        with mock.patch.object(npdev_app_upgrade, "_write_state", return_value=False), \
                self.assertRaises(npdev_cli.CliError) as ctx:
            self._run(package)
        self.assertIn("nothing was changed", str(ctx.exception))
        self.assertEqual(("jar-v1", "v1", "# v1"), self._installed())
        self.assertEqual([], self._backups())

    def test_an_end_that_cannot_be_written_down_is_said(self):
        package = self._package("v2")
        with mock.patch.object(npdev_app_upgrade, "_write_state", side_effect=[True, False]):
            self.assertIn("NOT_MARKED_DONE", self._codes(self._run(package)))

    def test_an_app_that_does_not_say_its_engine_still_gets_its_data_copied(self):
        self._set_engine("")
        backup = Path(self._run(self._package("v2"))["backupDir"])
        self.assertEqual(b"CUSTOMERS", (backup / "data" / "app.mv.db").read_bytes())

    def test_a_package_never_replaces_the_installs_upgrade_history(self):
        source = self.tmp / "src-v2"
        package = self._package("v2")
        (source / "_ops" / npdev_cli.UPGRADE_HISTORY_NAME).write_text('{"entries": []}', encoding="utf-8")
        shutil.rmtree(package)
        with redirect_stdout(io.StringIO()):
            npdev_cli.run_package(argparse.Namespace(app=str(source), out=str(package), zip=False, force=False))
        self._run(package)
        self._run(package)
        history = json.loads((self.target / "_ops" / npdev_cli.UPGRADE_HISTORY_NAME).read_text(encoding="utf-8"))
        self.assertEqual(3, len(history["entries"]))  # the install and the two upgrades

    def test_the_mark_of_one_install_never_travels_in_a_package(self):
        self._run(self._package("v2"))
        self.assertTrue((self.target / "_ops" / "upgrade-build.json").is_file())
        out = self.tmp / "from-installed"
        with redirect_stdout(io.StringIO()):
            npdev_cli.run_package(argparse.Namespace(app=str(self.target), out=str(out), zip=False, force=False))
        self.assertFalse((out / "app" / "_ops" / "upgrade-build.json").exists())


class UpgradePackageSaysWhatItDidNotDoTest(unittest.TestCase):
    """REG-411: a package of another app is refused, and the result says the app was neither started nor checked."""

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name)
        self.target = self.tmp / "installed"
        self._run(self._package("shop", "v1"))
        (self.target / "data" / "app.mv.db").write_bytes(b"CUSTOMERS")

    def _package(self, app_id: str, version: str) -> Path:
        source = _build_app(self.tmp / f"src-{app_id}-{version}", jar_content=f"{app_id}-{version}".encode(),
                            app_id=app_id)
        out = self.tmp / f"package-{app_id}-{version}"
        with redirect_stdout(io.StringIO()):
            npdev_cli.run_package(argparse.Namespace(app=str(source), out=str(out), zip=False, force=False))
        return out

    def _run(self, package: Path, **extra) -> tuple[int, dict, str]:
        args = argparse.Namespace(package=str(package), target=str(self.target), force=False, **extra)
        with redirect_stdout(io.StringIO()) as out, redirect_stderr(io.StringIO()) as said:
            code = npdev_cli.run_upgrade(args)
        return code, json.loads(out.getvalue()), said.getvalue()

    def test_a_package_of_another_app_is_refused_and_nothing_changes(self):
        other = self._package("clinic", "v2")
        before = npdev_cli._hash_tree(self.target)
        for force in (False, True):  # --force answers "is it running?", never "is it this app?"
            with self.assertRaises(npdev_cli.CliError) as refused:
                npdev_cli.run_upgrade(argparse.Namespace(package=str(other), target=str(self.target), force=force))
            self.assertIn("'clinic'", str(refused.exception))
            self.assertIn("'shop'", str(refused.exception))
        self.assertEqual(before, npdev_cli._hash_tree(self.target))

    def test_check_names_a_package_of_another_app(self):
        before = npdev_cli._hash_tree(self.target)
        code, report, _ = self._run(self._package("clinic", "v2"), check=True)
        self.assertEqual(2, code)
        self.assertFalse(report["ok"])
        self.assertEqual(["PACKAGE_OF_ANOTHER_APP"], [d["code"] for d in report["diagnostics"]])
        self.assertEqual(before, npdev_cli._hash_tree(self.target))

    def test_the_same_app_is_upgraded_and_the_result_says_it_was_not_started(self):
        code, report, said = self._run(self._package("shop", "v2"))
        self.assertEqual(0, code)
        self.assertTrue(report["ok"])
        self.assertFalse(report["appStarted"])
        self.assertFalse(report["startChecked"])
        self.assertIn("did not start the app", report["note"])
        self.assertIn("did not check that it starts", report["note"])
        self.assertIn(report["note"], said)

    def test_a_new_install_says_the_same(self):
        self.target = self.tmp / "second"
        code, report, said = self._run(self._package("shop", "v3"))
        self.assertEqual(0, code)
        self.assertFalse(report["startChecked"])
        self.assertIn(report["note"], said)


if __name__ == "__main__":
    unittest.main()
