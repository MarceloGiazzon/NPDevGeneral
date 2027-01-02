"""Tests for `npdev dev`'s watch loop (`dev_loop.py`) -- specifically RUN-24 gap 1: a METADATA_ONLY
change against an ALREADY-RUNNING app must hot swap (`MetadataHotSwapController#apply` via
`cli._metadata_hotswap_apply`) instead of the unconditional stop/generate/build/boot cycle that ran
on every single save before this fix, restarting the app (new PID) regardless of classification.

Filesystem-and-stub level, same shape as `test_monitor_hotswap.py`: what `run_cycle`/`_try_hot_swap`
own is deciding WHETHER to attempt the swap and wiring the (mocked) classify-emit-apply pipeline
together, not `RuntimeMetadataService`/`MetadataHotSwapController` themselves (RUN-22's own live
boot-edit-swap-observe proof, plus `MetadataHotSwapControllerStandaloneTest.java`, own that), nor the
HTTP/manifest-patch mechanics of `_metadata_hotswap_apply`/`_patch_generated_ui_manifest`
(`test_monitor_hotswap.py` owns those directly). Nothing green here proves a real running JVM's
catalogs -- or a real browser's rendered grid -- actually changed; see RUN-24.yml's own verification
section for the live proof that closes that gap.
"""

from __future__ import annotations

import argparse
import io
import json
import sys
import time
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import dev_loop
import npdev_cli
import npdev_monitor


class FakeAppProcess:
    """Enough of `dev_loop.AppProcess`'s surface for `run_cycle` to drive: `.alive()` (checked
    before attempting a hot swap and again by the Windows-only stop-first branch below it),
    `.stop()` (must NOT be called on a successful hot swap -- that is the entire point of RUN-24;
    IS called on a fallback-to-restart, which this repo's Windows environment always takes before
    GENERATE), and `.jar` (read by the swap phase on a full restart)."""

    def __init__(self):
        self.stopped = False
        self.jar = Path("previous.jar")

    def alive(self) -> bool:
        return not self.stopped

    def stop(self, timeout: float = 20.0) -> None:  # noqa: ARG002
        self.stopped = True


def make_options(tmp: Path) -> dev_loop.DevOptions:
    model = tmp / "model.json"
    model.write_text("{}", encoding="utf-8")
    config = tmp / "config.json"
    config.write_text("{}", encoding="utf-8")
    output = tmp / "app"
    output.mkdir()
    options = dev_loop.DevOptions(model=model, config=config, output=output, port=18099)
    options.state_dir.mkdir(parents=True, exist_ok=True)
    # `fast` is only even evaluated once a baseline exists (cycle 2+, matching a real dev session --
    # cycle 1 always takes the full path since there is nothing to diff against yet).
    options.baseline.write_bytes(model.read_bytes())
    return options


def make_cli(**overrides) -> mock.MagicMock:
    """A stand-in for the `npdev_cli` module `run_cycle` is injected with (`sys.modules[__name__]`
    in real use) -- a MagicMock so every call is both observable (`assert_called`/`call_count`) and
    safely a no-op unless overridden."""
    cli = mock.MagicMock()
    cli.repo_root.return_value = Path("/repo")
    cli.run_validate_semantic.return_value = 0
    cli.ensure_environment.return_value = None
    cli._is_port_in_use.return_value = False
    cli._cli_command_for_next_steps.return_value = "npdev"
    for key, value in overrides.items():
        setattr(cli, key, value)
    return cli


def silent_output() -> dev_loop.Output:
    return dev_loop.Output(json_events=False)


APPLIED_LIVE = {"ok": True, "code": "APPLIED_LIVE", "route": "model-reload",
                "metadataHotswap": {"uiManifestPatch": {
                    "patched": True, "fieldsChanged": ["WidgetShipmentEvent.warehouseId"]}}}
NEEDS_REBUILD = {"ok": True, "code": "NEEDS_REBUILD", "route": "needs-rebuild",
                 "message": "this change needs a full regenerate + rebuild"}


def failing_generate_cli(**overrides) -> mock.MagicMock:
    return make_cli(
        _generate_phase_captured=mock.MagicMock(return_value=(False, "stub generate failure")),
        _log_excerpt=mock.MagicMock(return_value="stub generate failure"),
        **overrides)


class HotSwapFastPath(unittest.TestCase):
    """ENG-5: `run_cycle` applies a change to a running app through `cli._live_apply` (the router
    Manager Studio shares) and only falls back to generate+build+restart when that says otherwise."""

    def test_live_applied_change_against_a_running_app_swaps_with_no_restart(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            current = FakeAppProcess()
            cli = make_cli(_live_apply=mock.MagicMock(return_value=APPLIED_LIVE))
            buf = io.StringIO()
            with mock.patch.object(dev_loop, "_super_user_key", return_value="a-key"), \
                    redirect_stderr(buf):
                result, app = dev_loop.run_cycle(options, current, silent_output(), cli)

            self.assertTrue(result.ok)
            self.assertEqual(result.phase, "READY")
            self.assertTrue(result.fast)
            # SAME app object -- no restart, no new process, same PID.
            self.assertIs(app, current)
            self.assertFalse(current.stopped)
            cli._generate_phase_captured.assert_not_called()
            cli._build_phase.assert_not_called()
            cli._live_apply.assert_called_once()
            args = cli._live_apply.call_args.args
            self.assertEqual(args[0], "http://127.0.0.1:18099")
            self.assertEqual(args[1], "a-key")
            self.assertEqual(args[2], options.baseline)
            self.assertEqual(args[3], options.model)
            self.assertIn("change applied live (model-reload)", buf.getvalue())
            self.assertIn("served UI manifest patched", buf.getvalue())
            # The baseline advances exactly as on a normal successful cycle.
            self.assertEqual(options.baseline.read_bytes(), options.model.read_bytes())

    def test_a_live_apply_signs_the_rewritten_files_again(self):
        """The app hashes npdev-generated/ at start-up; without this a hot-swapped app could not be started again."""
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            (options.output / "npdev-generated").mkdir()
            libs = Path(tmp) / "libs"
            libs.mkdir()
            (libs / "runtime-validation-0.1.0.jar").write_bytes(b"jar")
            cli = make_cli(_live_apply=mock.MagicMock(return_value=APPLIED_LIVE),
                           _jars_dir_in_use=mock.MagicMock(return_value=libs),
                           java_launcher=mock.MagicMock(return_value="java"))
            with mock.patch.object(dev_loop, "_super_user_key", return_value="a-key"), \
                    mock.patch.object(dev_loop.subprocess, "run",
                                      return_value=mock.MagicMock(returncode=0)) as run, \
                    redirect_stderr(io.StringIO()):
                result, _ = dev_loop.run_cycle(options, FakeAppProcess(), silent_output(), cli)

            self.assertTrue(result.ok)
            command = run.call_args.args[0]
            self.assertIn("com.npdev.adapters.runtime.validation.GeneratedFolderSignatureMain", command)
            self.assertEqual(command[-1], str(options.output / "npdev-generated"))

    def test_new_concept_change_is_applied_live(self):
        """A brand-new concept (all-ADD_TABLE diff) comes back from the shared router as a live
        model-reload too: no generate, no build, no restart."""
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            current = FakeAppProcess()
            cli = make_cli(_live_apply=mock.MagicMock(
                return_value={"ok": True, "code": "APPLIED_LIVE", "route": "model-reload"}))
            with mock.patch.object(dev_loop, "_super_user_key", return_value="a-key"), \
                    redirect_stderr(io.StringIO()):
                result, app = dev_loop.run_cycle(options, current, silent_output(), cli)

            self.assertTrue(result.ok)
            self.assertIs(app, current)
            self.assertFalse(current.stopped)
            cli._generate_phase_captured.assert_not_called()
            cli._build_phase.assert_not_called()

    def test_new_field_on_an_existing_concept_is_applied_live_and_reported_honestly(self):
        """LIVE-1: the router now takes a new optional scalar field live; `npdev dev` names the field
        and says the typed /api/<route> controllers do not see it until a rebuild (never over-claims)."""
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            current = FakeAppProcess()
            cli = make_cli(_live_apply=mock.MagicMock(return_value={
                "ok": True, "code": "APPLIED_LIVE", "route": "model-reload",
                "modelReload": {"ok": True, "fieldsProvisioned": ["Thing.nickname"],
                                "uiManifestFieldsFailed": {"Thing.other": "no node"}}}))
            buf = io.StringIO()
            with mock.patch.object(dev_loop, "_super_user_key", return_value="a-key"),                     redirect_stderr(buf):
                result, app = dev_loop.run_cycle(options, current, silent_output(), cli)

            self.assertTrue(result.ok)
            self.assertIs(app, current)
            self.assertFalse(current.stopped)
            cli._build_phase.assert_not_called()
            self.assertIn("Thing.nickname", buf.getvalue())
            self.assertIn("typed /api/<route> controllers", buf.getvalue())
            self.assertIn("served UI manifest NOT updated for: Thing.other", buf.getvalue())

    def test_needs_rebuild_falls_back_to_the_existing_restart_path(self):
        """Never silent: a change the router cannot take live must still reach GENERATE."""
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            current = FakeAppProcess()
            cli = failing_generate_cli(_live_apply=mock.MagicMock(return_value=NEEDS_REBUILD))
            buf = io.StringIO()
            with mock.patch.object(dev_loop, "_super_user_key", return_value="a-key"), \
                    redirect_stderr(buf):
                result, app = dev_loop.run_cycle(options, current, silent_output(), cli)

            cli._live_apply.assert_called_once()
            cli._generate_phase_captured.assert_called_once()
            self.assertFalse(result.ok)
            self.assertEqual(result.phase, "GENERATE")
            self.assertIn("needs a rebuild -- NEEDS_REBUILD", buf.getvalue())

    def test_live_apply_failure_falls_back_to_the_restart_path(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            cli = failing_generate_cli(_live_apply=mock.MagicMock(
                return_value={"ok": False, "code": "UNREACHABLE", "message": "connection refused"}))
            with mock.patch.object(dev_loop, "_super_user_key", return_value="a-key"), \
                    redirect_stderr(io.StringIO()):
                result, _ = dev_loop.run_cycle(options, FakeAppProcess(), silent_output(), cli)

            cli._generate_phase_captured.assert_called_once()
            self.assertEqual(result.phase, "GENERATE")

    def test_no_super_user_key_falls_back_without_calling_the_router(self):
        """The ordinary case for the default in-memory dev database (SuperUserBootstrapper never
        issues a credential without a physical database) -- refused BEFORE spending a classifier
        run or an HTTP call on a swap that could never authenticate."""
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            cli = failing_generate_cli()
            buf = io.StringIO()
            with mock.patch.object(dev_loop, "_super_user_key", return_value=None), \
                    redirect_stderr(buf):
                dev_loop.run_cycle(options, FakeAppProcess(), silent_output(), cli)

            cli._live_apply.assert_not_called()
            cli._generate_phase_captured.assert_called_once()
            self.assertIn("no secrets/SUPER_USER_KEY.txt found", buf.getvalue())

    def test_first_cycle_with_no_running_app_never_attempts_a_live_apply(self):
        """`current is None` on the very first cycle (nothing to apply into) -- straight to the full
        path with no crash and no router call."""
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            cli = failing_generate_cli()
            with redirect_stderr(io.StringIO()):
                dev_loop.run_cycle(options, None, silent_output(), cli)

            cli._live_apply.assert_not_called()
            cli._generate_phase_captured.assert_called_once()


class BootOptsIntoLiveConceptProvisioning(unittest.TestCase):
    def test_boot_enables_live_concept_provisioning(self):
        """REG-244's live table creation is default-off; the dev loop (and only it) opts in so a new
        concept saved while `npdev dev` runs is provisioned by /model-reload."""
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            cli = make_cli(java_launcher=mock.MagicMock(return_value="java"))
            fake_proc = mock.MagicMock()
            fake_proc.pid = 4242
            fake_proc.poll.return_value = None
            with mock.patch.object(dev_loop.subprocess, "Popen", return_value=fake_proc) as popen, \
                    mock.patch.object(dev_loop, "_health_ok", return_value=True):
                app = dev_loop.boot(options, Path("app.jar"), cli)

            self.assertIsNotNone(app)
            argv = popen.call_args.args[0]
            app._log.close()
            self.assertIn("--npdev.runtime.hotswap.new-concept-provisioning-enabled=true", argv)


class BootStartsTheEnvironmentFirst(unittest.TestCase):
    def test_environment_started_before_the_jar(self):
        """An H2Server app died on "Connection refused: localhost:9092" because `dev` never ran the
        Start-Environment that Start-App.ps1 always runs."""
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            order = []
            cli = make_cli(java_launcher=mock.MagicMock(return_value="java"),
                           ensure_environment=mock.MagicMock(side_effect=lambda root: order.append("env")))
            fake_proc = mock.MagicMock()
            fake_proc.pid = 4242
            fake_proc.poll.return_value = None
            with mock.patch.object(dev_loop.subprocess, "Popen",
                                   side_effect=lambda *a, **k: order.append("java") or fake_proc), \
                    mock.patch.object(dev_loop, "_health_ok", return_value=True):
                app = dev_loop.boot(options, Path("app.jar"), cli)
            app._log.close()
            self.assertEqual(["env", "java"], order)
            cli.ensure_environment.assert_called_once_with(options.output)

    def test_environment_failure_is_logged_and_the_jar_never_starts(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            cli = make_cli(java_launcher=mock.MagicMock(return_value="java"),
                           ensure_environment=mock.MagicMock(return_value="Start-Environment.ps1 exited 1: boom"))
            with mock.patch.object(dev_loop.subprocess, "Popen") as popen:
                self.assertIsNone(dev_loop.boot(options, Path("app.jar"), cli))
            popen.assert_not_called()
            self.assertIn("boom", options.app_log.read_text(encoding="utf-8"))


@unittest.skipUnless(sys.platform == "win32", "tasklist is Windows only")
class StaleLockOnANonEnglishWindows(unittest.TestCase):
    """tasklist replies in the console code page; the Manager runs the CLI with PYTHONUTF8=1."""

    def test_an_accented_no_task_reply_frees_the_port(self):
        real_run = dev_loop.subprocess.run
        # "INFORMACOES: nenhuma tarefa" as cp850 bytes, read the way text=True reads them under PYTHONUTF8=1.
        reply = b"INFORMA\x80\xe5ES: nenhuma tarefa em execu\x87\xc6o.\n"

        def tasklist(_command, **kwargs):
            return real_run([sys.executable, "-c", f"import sys; sys.stdout.buffer.write({reply!r})"],
                            encoding="utf-8", **kwargs)

        with TemporaryDirectory() as tmp:
            lock = Path(tmp) / "port.lock"
            lock.write_text("999999", encoding="utf-8")
            with mock.patch.object(dev_loop.subprocess, "run", tasklist):
                self.assertIsNone(dev_loop._lock_holder(lock))
            self.assertFalse(lock.exists())


class OpsToolboxCanStopTheApp(unittest.TestCase):
    """RUN-38: _ops/Stop-App.ps1 reads _ops/app.pid; an app the CLI booted must leave it there."""

    def test_boot_records_the_pid_for_the_toolbox(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            cli = make_cli(java_launcher=mock.MagicMock(return_value="java"))
            fake_proc = mock.MagicMock()
            fake_proc.pid = 4242
            fake_proc.poll.return_value = None
            with mock.patch.object(dev_loop.subprocess, "Popen", return_value=fake_proc), \
                    mock.patch.object(dev_loop, "_health_ok", return_value=True):
                app = dev_loop.boot(options, Path("app.jar"), cli)
            app._log.close()
            cli.record_app_pid.assert_called_once_with(options.output, 4242, options.port)

    def test_probe_looks_for_the_app_on_the_port_it_was_booted_on(self):
        """`npdev dev` boots on --port (8080), not the plan's serverPort: without the recorded port every
        `--app-dir` command said "stopped" about a running app."""
        with TemporaryDirectory() as tmp:
            app_root = Path(tmp)
            (app_root / "_ops").mkdir()
            (app_root / "_ops" / "resolved-db-plan.json").write_text('{"serverPort": 8433}', encoding="utf-8")
            (app_root / ".npdev-root").write_text("", encoding="utf-8")
            npdev_cli.record_app_pid(app_root, 4242, 8080)
            snapshot = mock.MagicMock()
            snapshot.enumerated = True
            snapshot.command_line.return_value = None
            snapshot.listeners_on.side_effect = lambda port: [4242] if port == 8080 else []
            with mock.patch.object(npdev_monitor, "_http_json", return_value=(200, {"status": "UP"})):
                record = npdev_monitor.probe_app(app_root, snapshot=snapshot)
            self.assertEqual(8080, record["port"])
            self.assertTrue(record["listening"])
            # Someone else's process on that port, or nothing: back to the plan's serverPort.
            snapshot.listeners_on.side_effect = lambda port: [9] if port == 8080 else []
            with mock.patch.object(npdev_monitor, "_http_json", return_value=(None, "no")):
                self.assertEqual(8433, npdev_monitor.probe_app(app_root, snapshot=snapshot)["port"])

    def test_record_app_pid_writes_the_file_stop_app_reads(self):
        with TemporaryDirectory() as tmp:
            app_root = Path(tmp)
            npdev_cli.record_app_pid(app_root, 77)
            self.assertFalse((app_root / "_ops" / "app.pid").exists(), "no _ops: nothing to write into")
            (app_root / "_ops").mkdir()
            npdev_cli.record_app_pid(app_root, 77)
            self.assertEqual("77", (app_root / "_ops" / "app.pid").read_text(encoding="utf-8"))

    def test_teardown_forgets_only_its_own_pid(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            ops = options.output / "_ops"
            ops.mkdir(parents=True, exist_ok=True)
            options.state_dir.mkdir(parents=True, exist_ok=True)
            (options.state_dir / "app.pid").write_text("4242", encoding="utf-8")
            (ops / "app.pid").write_text("9999", encoding="utf-8")
            dev_loop._forget_ops_pid(options)
            self.assertTrue((ops / "app.pid").exists(), "a pid Start-App.ps1 wrote is not ours")
            (ops / "app.pid").write_text("4242", encoding="utf-8")
            dev_loop._forget_ops_pid(options)
            self.assertFalse((ops / "app.pid").exists())


class SuperUserKeyDiscovery(unittest.TestCase):
    def test_reads_the_key_the_app_keeps_in_secrets(self):
        """`SuperUserBootstrapper` writes into `secrets/`, which regeneration keeps, so a rebuild does not lose it."""
        with TemporaryDirectory() as tmp:
            app_root = Path(tmp)
            (app_root / "secrets").mkdir()
            (app_root / "secrets" / "SUPER_USER_KEY.txt").write_text("kept-key\n", encoding="utf-8")
            (app_root / "SUPER_USER_KEY.txt").write_text("older-key\n", encoding="utf-8")
            self.assertEqual(dev_loop._super_user_key(app_root), "kept-key")

    def test_reads_the_root_location_of_an_app_built_before(self):
        with TemporaryDirectory() as tmp:
            app_root = Path(tmp)
            (app_root / "SUPER_USER_KEY.txt").write_text("raw-key\n", encoding="utf-8")
            self.assertEqual(dev_loop._super_user_key(app_root), "raw-key")

    def test_falls_back_to_the_ops_relocated_location(self):
        with TemporaryDirectory() as tmp:
            app_root = Path(tmp)
            (app_root / "_ops").mkdir()
            (app_root / "_ops" / "SUPER_USER_KEY.txt").write_text("relocated-key\n", encoding="utf-8")
            self.assertEqual(dev_loop._super_user_key(app_root), "relocated-key")

    def test_none_when_no_key_exists_anywhere(self):
        with TemporaryDirectory() as tmp:
            self.assertIsNone(dev_loop._super_user_key(Path(tmp)))


# --- S-1: a destructive edit is refused BEFORE generate/build, the app keeps serving -----------------

DROP_PHONE = "Field removed: column 'customers.phone' will be dropped, deleting its data."
ADD_MOBILE = "New optional field adds column 'customers.mobile'."
# What `_live_apply` hands back for a rename that was NOT declared (journey rows 9-10): the router says
# NEEDS_REBUILD, but the classification inside it is the stop sign.
NEEDS_REBUILD_DESTRUCTIVE = {
    "ok": True, "code": "NEEDS_REBUILD", "route": "needs-rebuild", "classification": "MANUAL_REVIEW",
    "classificationReasons": [f"[MANUAL_REVIEW] {DROP_PHONE}", f"[SAFE_ADDITIVE] {ADD_MOBILE}"],
    "message": f"this change needs a full regenerate + rebuild -- classification=MANUAL_REVIEW: {DROP_PHONE}",
}
# The classifier's own report. `droppedField` is ABSENT, as in the real one: the dropped field is not in
# the current model that `enrichRenameCandidatesWithFieldNames` resolves names against.
RENAME_REPORT = {
    "classification": "MANUAL_REVIEW",
    "classificationReasons": NEEDS_REBUILD_DESTRUCTIVE["classificationReasons"],
    "items": [
        {"kind": "DROP_COLUMN", "table": "customers", "column": "phone", "destructive": True,
         "description": DROP_PHONE},
        {"kind": "ADD_COLUMN", "table": "customers", "column": "mobile", "destructive": False,
         "description": ADD_MOBILE},
    ],
    "renameCandidates": [
        {"table": "customers", "droppedColumn": "phone", "addedColumn": "mobile", "score": 74, "maxScore": 100,
         "concept": "Customer", "addedField": "mobile"},
    ],
}


def refusal_cli(report=None, live=NEEDS_REBUILD_DESTRUCTIVE, **overrides) -> mock.MagicMock:
    """A cli whose live router says `live` and whose detail classifier returns `report`; generate and build
    are real mocks so a test can assert they were never reached."""
    classify = (mock.MagicMock(side_effect=report) if isinstance(report, Exception)
                else mock.MagicMock(return_value=report))
    return failing_generate_cli(
        _live_apply=mock.MagicMock(return_value=live), _studio_classify_and_route=classify, **overrides)


def run_refused_cycle(options, current, cli, key="a-key"):
    buf = io.StringIO()
    with mock.patch.object(dev_loop, "_super_user_key", return_value=key), redirect_stderr(buf):
        result, app = dev_loop.run_cycle(options, current, silent_output(), cli)
    return result, app, buf.getvalue()


class DestructiveEditIsRefusedBeforeAnyBuild(unittest.TestCase):
    def test_undeclared_rename_is_refused_with_the_fix_and_the_app_is_not_touched(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            before = options.model.read_bytes()
            current = FakeAppProcess()
            cli = refusal_cli(RENAME_REPORT)

            result, app, text = run_refused_cycle(options, current, cli)

            self.assertFalse(result.ok)
            self.assertEqual(result.phase, "REFUSED")
            # The app was never stopped, never replaced: it keeps serving the previous model.
            self.assertIs(app, current)
            self.assertFalse(current.stopped)
            # Nothing past the verdict ran: no generate, no build, no boot, no stop-first on Windows.
            cli._generate_phase_captured.assert_not_called()
            cli._build_phase.assert_not_called()
            # What was detected ...
            self.assertIn("REFUSED", text)
            self.assertIn("your app was NOT stopped", text)
            self.assertIn(DROP_PHONE, text)
            self.assertIn("Looks like a RENAME: Customer.phone -> mobile (score 74/100)", text)
            # ... the line to add (never written for the person: S-1) ...
            self.assertIn('"mobile": { ..., "renamedFrom": "phone" }', text)
            # ... and the exact command, with the real syntax (`--model` is required, the old field must exist).
            self.assertIn(f"npdev migrate rename --model {options.model} Customer.phone mobile --write", text)
            self.assertIn("put the old name back first", text)
            self.assertIn("still serving the previous model on http://localhost:18099", text)
            self.assertEqual(options.model.read_bytes(), before, "the loop must not edit the model")
            self.assertEqual(options.baseline.read_bytes(), before, "the baseline advances only on success")

    def test_refusal_holds_on_the_platform_that_stops_the_app_before_generate(self):
        """The Windows branch stops the app before GENERATE. The verdict comes first, so it must not run."""
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            current = FakeAppProcess()
            with mock.patch.object(dev_loop, "_stops_before_build", return_value=True):
                result, app, text = run_refused_cycle(options, current, refusal_cli(RENAME_REPORT))

            self.assertEqual(result.phase, "REFUSED")
            self.assertFalse(current.stopped)
            self.assertIs(app, current)
            self.assertNotIn("stopping the app first", text)

    def test_removal_with_no_rename_candidate_is_still_refused_without_inventing_a_hint(self):
        report = dict(RENAME_REPORT, renameCandidates=[], items=[RENAME_REPORT["items"][0]])
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            current = FakeAppProcess()
            cli = refusal_cli(report)
            result, _, text = run_refused_cycle(options, current, cli)

            self.assertEqual(result.phase, "REFUSED")
            self.assertFalse(current.stopped)
            cli._generate_phase_captured.assert_not_called()
            self.assertIn(DROP_PHONE, text)
            self.assertNotIn("Looks like a RENAME", text)
            self.assertNotIn("npdev migrate rename", text)
            self.assertIn("No rename candidate was found", text)
            self.assertIn("To really drop it", text)

    def test_a_review_item_that_deletes_nothing_does_not_promise_a_drop(self):
        """UNKNOWN is the classifier's catch-all (e.g. a new REQUIRED column with no literal default: the boot
        refuses it, but no data is lost). Refused all the same; never told to "drop" anything."""
        required = ("Table 'customers' expects new required column 'given_name' with no literal default "
                    "declared -- boot refuses until a literal default is declared or the field is optional.")
        report = {"classification": "MANUAL_REVIEW", "classificationReasons": [f"[MANUAL_REVIEW] {required}"],
                  "items": [{"kind": "UNKNOWN", "table": "", "column": None, "destructive": True,
                             "description": required}],
                  "renameCandidates": []}
        with TemporaryDirectory() as tmp:
            current = FakeAppProcess()
            cli = refusal_cli(report)
            result, _, text = run_refused_cycle(make_options(Path(tmp)), current, cli)

            self.assertEqual(result.phase, "REFUSED")
            self.assertFalse(current.stopped)
            cli._generate_phase_captured.assert_not_called()
            self.assertIn(required, text)
            self.assertNotIn("To really drop it", text)
            self.assertNotIn("No rename candidate", text)

    def test_a_weak_rename_guess_is_not_offered(self):
        """Below half of the maximum score is the boot log's own noise floor: not shown as a rename."""
        weak = dict(RENAME_REPORT, renameCandidates=[dict(RENAME_REPORT["renameCandidates"][0], score=30)])
        with TemporaryDirectory() as tmp:
            result, _, text = run_refused_cycle(make_options(Path(tmp)), FakeAppProcess(), refusal_cli(weak))
            self.assertEqual(result.phase, "REFUSED")
            self.assertNotIn("Looks like a RENAME", text)
            self.assertIn("No rename candidate was found", text)

    def test_refusal_survives_a_detail_classifier_that_cannot_run(self):
        """The verdict came from the live router; the second, detail classification is a bonus. Its failure
        must neither crash the loop nor let the destructive edit through."""
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            current = FakeAppProcess()
            cli = refusal_cli(RuntimeError("classifier jar missing"))
            result, _, text = run_refused_cycle(options, current, cli)

            self.assertEqual(result.phase, "REFUSED")
            self.assertFalse(current.stopped)
            cli._generate_phase_captured.assert_not_called()
            self.assertIn(DROP_PHONE, text, "the router's own reasons carry the message")
            self.assertNotIn("Looks like a RENAME", text)

    def test_the_old_field_name_is_read_from_the_baseline_model_not_guessed_from_the_column(self):
        candidate = {"table": "customers", "droppedColumn": "phone_number", "addedColumn": "mobile",
                     "score": 80, "maxScore": 100, "concept": "Customer", "addedField": "mobile"}
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            options.baseline.write_text(
                '{"concepts": [{"name": "Customer", "fields": [{"name": "phoneNumber", "type": "string"}]}]}',
                encoding="utf-8")
            report = dict(RENAME_REPORT, renameCandidates=[candidate])
            _, _, text = run_refused_cycle(options, FakeAppProcess(), refusal_cli(report))

            self.assertIn("Customer.phoneNumber mobile --write", text)
            self.assertIn('"renamedFrom": "phoneNumber"', text)

    def test_a_declared_rename_is_not_refused(self):
        """`renamedFrom` turns the drop+add into RENAME_COLUMN (SAFE_ADDITIVE): the normal rebuild path."""
        safe = dict(NEEDS_REBUILD_DESTRUCTIVE, classification="SAFE_ADDITIVE",
                    classificationReasons=["[SAFE_ADDITIVE] Field renamed: 'customers.phone' becomes 'mobile'."])
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            cli = refusal_cli(RENAME_REPORT, live=safe)
            result, _, _ = run_refused_cycle(options, FakeAppProcess(), cli)

            self.assertEqual(result.phase, "GENERATE", "went on to the rebuild")
            cli._generate_phase_captured.assert_called_once()
            cli._studio_classify_and_route.assert_not_called()

    def test_a_backfill_edit_is_not_refused_here(self):
        """BACKFILL_REQUIRED may boot (a literal default backfills); the classifier cannot tell, so the
        refusal, if the app gives one, is reported by the boot path instead."""
        backfill = dict(NEEDS_REBUILD_DESTRUCTIVE, classification="BACKFILL_REQUIRED")
        with TemporaryDirectory() as tmp:
            cli = refusal_cli(RENAME_REPORT, live=backfill)
            result, _, _ = run_refused_cycle(make_options(Path(tmp)), FakeAppProcess(), cli)
            self.assertEqual(result.phase, "GENERATE")
            cli._generate_phase_captured.assert_called_once()

    def test_without_a_key_a_persistent_database_is_classified_here_and_refused(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            (options.config.parent / "db.definition.json").write_text(
                '{"database": {"engine": "H2Local"}}', encoding="utf-8")
            current = FakeAppProcess()
            cli = refusal_cli(RENAME_REPORT)
            result, _, text = run_refused_cycle(options, current, cli, key=None)

            self.assertEqual(result.phase, "REFUSED")
            self.assertFalse(current.stopped)
            cli._live_apply.assert_not_called()
            cli._studio_classify_and_route.assert_called_once()
            cli._generate_phase_captured.assert_not_called()
            self.assertIn("Customer.phone mobile --write", text)

    def test_without_a_key_an_in_memory_database_keeps_the_plain_rebuild(self):
        """No data to lose, nothing that can refuse the boot: no extra classifier run per save."""
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            cli = refusal_cli(RENAME_REPORT)
            result, _, _ = run_refused_cycle(options, FakeAppProcess(), cli, key=None)

            self.assertEqual(result.phase, "GENERATE")
            cli._studio_classify_and_route.assert_not_called()

    def test_with_no_app_serving_there_is_nothing_to_protect(self):
        """First cycle, or the app is already down: the boot's own schema check is the authority."""
        with TemporaryDirectory() as tmp:
            cli = refusal_cli(RENAME_REPORT)
            result, _, _ = run_refused_cycle(make_options(Path(tmp)), None, cli)
            self.assertEqual(result.phase, "GENERATE")
            cli._live_apply.assert_not_called()

    def test_json_event_names_what_was_refused(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            out = dev_loop.Output(json_events=True)
            stdout = io.StringIO()
            with mock.patch.object(dev_loop, "_super_user_key", return_value="a-key"), \
                    redirect_stderr(io.StringIO()), mock.patch.object(sys, "stdout", stdout):
                dev_loop.run_cycle(options, FakeAppProcess(), out, refusal_cli(RENAME_REPORT))
            events = [json.loads(line) for line in stdout.getvalue().splitlines() if line.strip()]
            refused = next(e for e in events if e["kind"] == "refused")
            self.assertEqual(refused["reason"], "destructive-edit")
            self.assertEqual(refused["renames"][0]["old"], "phone")
            self.assertIn("result", [e["kind"] for e in events])
            self.assertEqual([e for e in events if e["kind"] == "result"][-1]["result"], "REFUSED")


def saved_data(tmp: Path, engine: str = "H2Local", database_file: bool = True) -> dev_loop.DevOptions:
    """An app `npdev dev` ran before and that is stopped now: a database that keeps its data, the last model
    that served in the baseline, and a model.json edited since."""
    options = make_options(tmp)
    (options.config.parent / "db.definition.json").write_text(
        json.dumps({"database": {"engine": engine}}), encoding="utf-8")
    if database_file:
        (options.output / "data").mkdir()
        (options.output / "data" / "app.mv.db").write_bytes(b"rows")
    options.model.write_text('{"edited": true}', encoding="utf-8")
    return options


class DestructiveEditIsRefusedAtStartToo(unittest.TestCase):
    """R5: stop `npdev dev` after a refused edit, start it again: two minutes of build, a Java log, app DOWN."""

    def test_a_restart_with_a_destructive_edit_is_refused_before_any_build(self):
        with TemporaryDirectory() as tmp:
            options = saved_data(Path(tmp))
            cli = refusal_cli(RENAME_REPORT)

            result, app, text = run_refused_cycle(options, None, cli)

            self.assertEqual(result.phase, "REFUSED")
            self.assertIsNone(app)
            cli._generate_phase_captured.assert_not_called()
            cli._build_phase.assert_not_called()
            self.assertIn("The app was not started and its data was not touched", text)
            self.assertIn("Customer.phone mobile --write", text)
            self.assertIn("The app is NOT running", text)
            self.assertNotIn("still serving", text)
            # the way out when the start-up check cannot know the change is fine (acknowledged, database emptied)
            self.assertIn(str(options.baseline), text)
            self.assertNotEqual(options.baseline.read_bytes(), options.model.read_bytes())

    def test_a_server_database_cannot_be_looked_into_so_the_edit_is_refused(self):
        with TemporaryDirectory() as tmp:
            options = saved_data(Path(tmp), engine="Postgres", database_file=False)
            result, _, _ = run_refused_cycle(options, None, refusal_cli(RENAME_REPORT))
            self.assertEqual(result.phase, "REFUSED")

    def test_an_embedded_database_that_does_not_exist_has_nothing_to_lose(self):
        """The refusal tells the person to delete the database to start over: doing so must get them past it."""
        with TemporaryDirectory() as tmp:
            options = saved_data(Path(tmp), database_file=False)
            cli = refusal_cli(RENAME_REPORT)
            result, _, _ = run_refused_cycle(options, None, cli)
            self.assertEqual(result.phase, "GENERATE")
            cli._studio_classify_and_route.assert_not_called()

    def test_an_unchanged_model_is_not_classified(self):
        with TemporaryDirectory() as tmp:
            options = saved_data(Path(tmp))
            options.model.write_bytes(options.baseline.read_bytes())
            cli = refusal_cli(RENAME_REPORT)
            result, _, _ = run_refused_cycle(options, None, cli)
            self.assertEqual(result.phase, "GENERATE")
            cli._studio_classify_and_route.assert_not_called()

    def test_a_safe_edit_and_a_classifier_that_cannot_run_both_build(self):
        for report in ({"classification": "NEEDS_REBUILD"}, RuntimeError("no java")):
            with self.subTest(report=report), TemporaryDirectory() as tmp:
                cli = refusal_cli(report)
                result, _, _ = run_refused_cycle(saved_data(Path(tmp)), None, cli)
                self.assertEqual(result.phase, "GENERATE")
                cli._studio_classify_and_route.assert_called_once()

    def test_the_rename_command_is_spelled_the_way_it_can_be_typed(self):
        """`npdev` is not on PATH: the command the refusal offers must name the launcher, running or not."""
        launcher = r"..\NPDevGeneral\npdev.bat"
        for current in (FakeAppProcess(), None):
            with self.subTest(running=current is not None), TemporaryDirectory() as tmp:
                options = saved_data(Path(tmp))
                cli = refusal_cli(RENAME_REPORT)
                cli._cli_command_for_next_steps.return_value = launcher
                _, _, text = run_refused_cycle(options, current, cli)
                self.assertIn(f"{launcher} migrate rename --model {options.model} Customer.phone mobile --write", text)

    def test_an_app_that_died_is_checked_like_a_stopped_one(self):
        with TemporaryDirectory() as tmp:
            options = saved_data(Path(tmp))
            dead = FakeAppProcess()
            dead.alive = lambda: False
            result, _, _ = run_refused_cycle(options, dead, refusal_cli(RENAME_REPORT))
            self.assertEqual(result.phase, "REFUSED")


# --- a refused boot: the refusal is shown, the first log is kept, DOWN is said, a restore is checked -------

REFUSAL_LOG = "\n".join([
    "2026-12-21 20:53:20 INFO  Starting FinalExecApplication",
    "Caused by: java.lang.IllegalStateException: NPDev schema impact report",
    "  fingerprint: aaaa -> bbbb",
    "  verdict:     DESTRUCTIVE",
    "  possible rename(s) -- NPDev cannot tell a rename from a drop+add by shape alone, so it still refuses:",
    "    'phone' -> 'mobile' on customers (score 74/100):",
    "        If this is a RENAME, declare it and re-run:",
    "          \"mobile\": { ..., \"renamedFrom\": \"phone\" }",
    "Schema fingerprint changed from aaaa to bbbb and includes destructive change(s) requiring an explicit, "
    "itemized acknowledgment (LNCH-1 Phase 4).",
    "B7:refusal_residue: this boot committed 2 step(s) before refusing:",
    "  1 MIGRATION_CLAIM          committed  idempotent",
    "  2 IN_PLACE_RENAME_WIDEN    committed  idempotent",
    "Verdict: RETRY_SAFE",
    "\tat com.finalexec.db.BeforeMigrateDecisionPass.run(BeforeMigrateDecisionPass.java:563)",
    "\tat org.springframework.boot.SpringApplication.run(SpringApplication.java:1)",
    "",
])
CLEAN_FAILURE_LOG = "Web server failed to start. Port 8080 was already in use.\n"


SERVING_BYTES = b"jar that is serving"
REBUILT_BYTES = b"jar the rebuild just wrote"
JAR_NAME = "FinalExec-0.1.0.jar"


class ABusyPortIsNotReady(unittest.TestCase):
    def test_boot_refuses_a_port_another_program_holds(self):
        """The health check cannot tell whose app answered: "ready" used to name the OTHER app."""
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            cli = make_cli()
            cli._is_port_in_use.return_value = True
            with mock.patch.object(dev_loop, "_health_ok", return_value=True), \
                    mock.patch.object(dev_loop.subprocess, "Popen") as popen:
                app = dev_loop.boot(options, Path(tmp) / "app.jar", cli)

            self.assertIsNone(app)
            popen.assert_not_called()
            self.assertIn("already in use", options.app_log.read_text(encoding="utf-8"))


class TheBaselineKeepsTheFilesItRefersTo(unittest.TestCase):
    def test_a_pack_ref_resolves_from_the_saved_baseline(self):
        """The classifier compiles the baseline copy. A lone model.json there could not find its packs, so every
        model with one lost the live hot swap and the destructive-edit guard."""
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            pack = Path(tmp) / "packs" / "identity" / "pack.json"
            pack.parent.mkdir(parents=True)
            pack.write_text('{"pack": "identity", "concepts": []}', encoding="utf-8")
            options.model.write_text('{"packs": [{"$ref": "packs/identity/pack.json"}]}', encoding="utf-8")

            dev_loop._save_baseline(options, npdev_cli)

            sources: set[Path] = set()
            npdev_cli.resolve_split_model(options.baseline, collect_sources=sources)  # raises on a missing ref
            self.assertEqual(len(sources), 2)


class BootCase:
    """One full cycle that reaches the swap, shaped like the real thing: the app serving the previous model
    runs from `build/libs/FinalExec-0.1.0.jar` and the BUILD writes the new jar to that SAME path. `boot()` is
    replaced by a scripted stand-in that writes the given logs into app.log exactly as the real one does (it
    truncates the file on every call) and records which jar -- and which bytes -- it was asked to start."""

    def __init__(self, tmp: Path, *, boots, stops_before_build=False, serving=True, jar_on_disk=True,
                 build_ok=True, generate_ok=True):
        self.options = make_options(tmp)
        self.new_jar = self.options.output / "build" / "libs" / JAR_NAME
        self.new_jar.parent.mkdir(parents=True)
        if jar_on_disk:
            self.new_jar.write_bytes(SERVING_BYTES)
        case = self

        class ServingApp(FakeAppProcess):
            def stop(self, timeout: float = 20.0) -> None:
                # Windows stops the app BEFORE the generator wipes the output tree: the copy must already exist.
                case.copy_existed_at_stop = case.copy_path.is_file()
                super().stop(timeout)

        self.copy_path = self.options.previous_build_dir / JAR_NAME
        self.copy_existed_at_stop = None
        self.current = ServingApp() if serving else None
        if self.current is not None:
            self.current.jar = self.new_jar

        def build(output, deadline, clean=False):  # noqa: ARG001
            if not build_ok:
                return False, "compile error", None, False
            self.new_jar.parent.mkdir(parents=True, exist_ok=True)
            self.new_jar.write_bytes(REBUILT_BYTES)
            return True, "", self.new_jar, False

        self.cli = make_cli(
            _generate_phase_captured=mock.MagicMock(return_value=(generate_ok, "" if generate_ok else "gen failed")),
            _log_excerpt=mock.MagicMock(return_value="gen failed"),
            _build_phase=mock.MagicMock(side_effect=build),
            _classify_build_failure=mock.MagicMock(return_value=None),
            _classify_boot_failure=mock.MagicMock(return_value=None))
        self.boots = boots            # [(log text written into app.log, app returned or None)]
        self.jars = []                # the jar each boot() call was given
        self.jar_bytes = []           # ... and what was in it at that moment
        self.stops_before_build = stops_before_build

    def _fake_boot(self, options, jar, cli):  # noqa: ARG002
        log, app = self.boots[len(self.jars)]
        self.jars.append(Path(jar))
        self.jar_bytes.append(Path(jar).read_bytes() if Path(jar).is_file() else None)
        options.app_log.write_text(log, encoding="utf-8")
        return app

    def run(self):
        buf = io.StringIO()
        with mock.patch.object(dev_loop, "boot", side_effect=self._fake_boot), \
                mock.patch.object(dev_loop, "_stops_before_build", return_value=self.stops_before_build), \
                mock.patch.object(dev_loop, "_super_user_key", return_value=None), \
                redirect_stderr(buf):
            self.result, self.app = dev_loop.run_cycle(self.options, self.current, silent_output(), self.cli)
        self.text = buf.getvalue()
        return self


class RefusedBootIsReported(unittest.TestCase):
    def test_refusal_block_is_printed_the_first_log_is_kept_and_down_is_said(self):
        """The journey: refused boot, residue committed, nothing serving. Before: `restart FAILED`, a pointer
        to a log the restore then overwrote, and silence."""
        with TemporaryDirectory() as tmp:
            case = BootCase(Path(tmp), boots=[(REFUSAL_LOG, None)]).run()

            self.assertFalse(case.result.ok)
            self.assertEqual(case.result.phase, "BOOT")
            self.assertIsNone(case.app)
            self.assertEqual(case.jars, [case.new_jar], "residue: the older build is not restarted against the database")
            self.assertEqual(case.jar_bytes, [REBUILT_BYTES])
            # the refusal block, quoted from the boot log, without the stack frames
            self.assertIn("the app refused to start", case.text)
            self.assertIn("possible rename(s)", case.text)
            self.assertIn('"mobile": { ..., "renamedFrom": "phone" }', case.text)
            self.assertIn("B7:refusal_residue: this boot committed 2 step(s) before refusing", case.text)
            self.assertNotIn("BeforeMigrateDecisionPass.run", case.text)
            # DOWN, plainly, with why and how to get back
            self.assertIn("the app is DOWN: nothing is serving http://localhost:18099", case.text)
            self.assertIn("already committed schema-lifecycle steps", case.text)
            self.assertIn("to get it back: fix the cause above and save", case.text)
            # the first failure's log is on disk, byte for byte, and named in the message
            kept = case.options.failed_boot_log
            self.assertEqual(kept.read_text(encoding="utf-8"), REFUSAL_LOG)
            self.assertIn(str(kept), case.text)

    def test_the_first_failures_log_survives_a_failed_restore(self):
        with TemporaryDirectory() as tmp:
            case = BootCase(Path(tmp), boots=[(CLEAN_FAILURE_LOG, None), ("restore crashed\n", None)]).run()

            self.assertEqual(len(case.jars), 2, "no residue: a restore is attempted")
            self.assertEqual(case.jars[1], case.copy_path)
            self.assertIsNone(case.app)
            self.assertIn("restoring the previous build", case.text)
            self.assertIn("the previous build did not start either", case.text)
            self.assertIn("the app is DOWN", case.text)
            self.assertEqual(case.options.app_log.read_text(encoding="utf-8"), "restore crashed\n")
            self.assertEqual(case.options.failed_boot_log.read_text(encoding="utf-8"), CLEAN_FAILURE_LOG)
            self.assertIn(str(case.options.failed_boot_log), case.text)
            self.assertIn("Port 8080 was already in use", case.text, "no refusal block: the log's tail is shown")

    def test_a_restore_boots_the_jar_that_was_serving_not_the_one_the_rebuild_just_wrote(self):
        """The REAL restore. build/libs/FinalExec-*.jar is the same path every cycle, so by the time the new jar
        fails to boot the old bytes are gone from there; only the copy made before the rebuild still has them."""
        restored = FakeAppProcess()
        with TemporaryDirectory() as tmp:
            case = BootCase(Path(tmp), boots=[(CLEAN_FAILURE_LOG, None), ("started\n", restored)]).run()

            self.assertEqual(case.jars, [case.new_jar, case.copy_path])
            self.assertEqual(case.jar_bytes, [REBUILT_BYTES, SERVING_BYTES],
                             "the second boot got the OLD jar's bytes, not a re-run of the refused one")
            self.assertFalse(case.result.ok, "the edit did not go live")
            self.assertIs(case.app, restored, "the loop now owns the restored app")
            self.assertIn("restoring the previous build (the copy made before the rebuild)", case.text)
            self.assertIn("restored: the previous build is serving again on the PREVIOUS model", case.text)
            self.assertNotIn("the app is DOWN", case.text)
            self.assertEqual(case.options.failed_boot_log.read_text(encoding="utf-8"), CLEAN_FAILURE_LOG)
            self.assertIn(str(case.options.failed_boot_log), case.text)

    def test_a_serving_jar_that_is_not_on_disk_cannot_be_restored(self):
        with TemporaryDirectory() as tmp:
            case = BootCase(Path(tmp), boots=[(CLEAN_FAILURE_LOG, None)], jar_on_disk=False).run()

            self.assertEqual(len(case.jars), 1)
            self.assertIn("is not on disk, so it could not be copied aside", case.text)
            self.assertIn("the app is DOWN", case.text)

    def test_a_copy_that_fails_does_not_fail_the_cycle_and_the_down_message_says_why(self):
        with TemporaryDirectory() as tmp:
            case = BootCase(Path(tmp), boots=[(CLEAN_FAILURE_LOG, None)])
            with mock.patch.object(dev_loop.shutil, "copy2", side_effect=OSError("disk full")):
                case.run()

            self.assertEqual(case.result.phase, "BOOT", "the rebuild went on")
            self.assertEqual(len(case.jars), 1)
            self.assertIn("could not be copied aside before the rebuild (disk full)", case.text)
            self.assertIn("the app is DOWN", case.text)
            self.assertFalse(case.options.previous_build_dir.exists(), "no half-copied jar left behind")

    def test_where_the_app_is_stopped_first_the_copy_is_made_before_the_stop_and_restores_from_it(self):
        """Windows: nothing serves during GENERATE/BUILD, but the copy was taken while the app still did."""
        restored = FakeAppProcess()
        with TemporaryDirectory() as tmp:
            case = BootCase(Path(tmp), boots=[(CLEAN_FAILURE_LOG, None), ("started\n", restored)],
                            stops_before_build=True).run()

            self.assertTrue(case.current.stopped)
            self.assertTrue(case.copy_existed_at_stop, "the copy exists by the time the app is stopped")
            self.assertEqual(case.jar_bytes, [REBUILT_BYTES, SERVING_BYTES])
            self.assertIs(case.app, restored)
            self.assertIn("stopping the app first", case.text)
            self.assertNotIn("the app is DOWN", case.text)

    def test_where_the_app_is_stopped_first_a_refusal_with_residue_is_down_not_restored(self):
        with TemporaryDirectory() as tmp:
            case = BootCase(Path(tmp), boots=[(REFUSAL_LOG, None)], stops_before_build=True).run()

            self.assertTrue(case.current.stopped)
            self.assertEqual(len(case.jars), 1)
            self.assertIsNone(case.app)
            self.assertIn("already committed schema-lifecycle steps", case.text)
            self.assertIn("the app is DOWN", case.text)

    def test_no_app_serving_means_no_copy_no_restore_and_a_stale_copy_is_removed(self):
        with TemporaryDirectory() as tmp:
            case = BootCase(Path(tmp), boots=[(CLEAN_FAILURE_LOG, None)], serving=False)
            case.copy_path.parent.mkdir(parents=True)
            case.copy_path.write_bytes(b"stale copy from an earlier cycle")
            case.run()

            self.assertEqual(len(case.jars), 1, "a stale copy is never booted")
            self.assertFalse(case.copy_path.exists())
            self.assertIn("no app was serving when the rebuild started", case.text)
            self.assertIn("the app is DOWN", case.text)

    def test_a_failed_rebuild_puts_back_the_screens_the_old_jar_was_serving(self):
        """The app reads its screens and metadata from disk, and GENERATE rewrites them: without this the
        "restored" (or still running) app showed the new model's screens over the old server."""
        for stopped_first in (True, False):
            with self.subTest(stopped_first=stopped_first), TemporaryDirectory() as tmp:
                case = BootCase(Path(tmp), boots=[("started\n", FakeAppProcess())], build_ok=False,
                                stops_before_build=stopped_first)
                served = case.options.output / "npdev-generated" / "src" / "main" / "resources" / "static" / "s.js"
                served.parent.mkdir(parents=True)
                served.write_text("old screens", encoding="utf-8")

                def generate(*args, **kwargs):  # noqa: ARG001
                    served.write_text("new screens", encoding="utf-8")
                    return True, ""

                case.cli._generate_phase_captured.side_effect = generate
                case.run()

                self.assertFalse(case.result.ok)
                self.assertEqual(served.read_text(encoding="utf-8"), "old screens")

    def test_a_boot_that_works_changes_nothing_about_the_happy_path(self):
        fresh = FakeAppProcess()
        with TemporaryDirectory() as tmp:
            case = BootCase(Path(tmp), boots=[("started\n", fresh)]).run()

            self.assertTrue(case.result.ok)
            self.assertIs(case.app, fresh)
            self.assertNotIn("DOWN", case.text)
            self.assertFalse(case.options.failed_boot_log.exists())
            self.assertEqual(case.options.baseline.read_bytes(), case.options.model.read_bytes())
            self.assertFalse(case.options.previous_build_dir.exists(),
                             "the copy of the old build is dropped once the new one serves")

    def test_a_restored_app_runs_from_the_copy_and_the_next_rebuild_does_not_copy_it_onto_itself(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            options.previous_build_dir.mkdir(parents=True)
            copy = options.previous_build_dir / JAR_NAME
            copy.write_bytes(SERVING_BYTES)
            running = FakeAppProcess()
            running.jar = copy

            previous = dev_loop._stash_previous_build(options, running)

            self.assertEqual(previous.jar, copy)
            self.assertEqual(copy.read_bytes(), SERVING_BYTES, "left intact: it IS the previous build")

    def test_session_end_removes_the_copy(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            options.previous_build_dir.mkdir(parents=True)
            (options.previous_build_dir / JAR_NAME).write_bytes(SERVING_BYTES)
            dev_loop._clear_previous_build(options)
            self.assertFalse(options.previous_build_dir.exists())

    def test_json_event_says_down(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            stdout = io.StringIO()
            with mock.patch.object(sys, "stdout", stdout), redirect_stderr(io.StringIO()):
                dev_loop.Output(json_events=True).down(options, "because", options.failed_boot_log)
            event = json.loads(stdout.getvalue().splitlines()[-1])
            self.assertEqual(event["kind"], "down")
            self.assertEqual(event["reason"], "because")
            self.assertEqual(event["failedBootLog"], str(options.failed_boot_log))


class FailedGenerateOrBuildSaysTheTruthAboutTheApp(unittest.TestCase):
    """"app left running on the previous build" was printed unconditionally -- false once Windows had
    stopped the app before GENERATE."""

    def _run(self, *, stops_before_build, current, cli):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            buf = io.StringIO()
            with mock.patch.object(dev_loop, "_stops_before_build", return_value=stops_before_build), \
                    mock.patch.object(dev_loop, "_super_user_key", return_value=None), \
                    redirect_stderr(buf):
                result, app = dev_loop.run_cycle(options, current, silent_output(), cli)
            return result, app, buf.getvalue()

    def test_generate_failure_where_the_app_keeps_serving(self):
        current = FakeAppProcess()
        result, app, text = self._run(stops_before_build=False, current=current, cli=failing_generate_cli())
        self.assertEqual(result.phase, "GENERATE")
        self.assertIs(app, current)
        self.assertFalse(current.stopped)
        self.assertIn("app left running on the previous build", text)
        self.assertNotIn("DOWN", text)

    def test_generate_failure_after_the_windows_stop_with_nothing_to_restore_says_down(self):
        current = FakeAppProcess()      # its jar is not on disk: no copy could be made
        result, app, text = self._run(stops_before_build=True, current=current, cli=failing_generate_cli())
        self.assertEqual(result.phase, "GENERATE")
        self.assertIsNone(app)
        self.assertTrue(current.stopped)
        self.assertIn("the app is DOWN", text)
        self.assertIn("the rebuild failed, and the serving build", text)
        self.assertNotIn("left running", text)

    def test_build_failure_after_the_windows_stop_with_nothing_to_restore_says_down(self):
        cli = make_cli(_generate_phase_captured=mock.MagicMock(return_value=(True, "")),
                       _build_phase=mock.MagicMock(return_value=(False, "compile error", None, False)),
                       _classify_build_failure=mock.MagicMock(return_value=None))
        result, app, text = self._run(stops_before_build=True, current=FakeAppProcess(), cli=cli)
        self.assertEqual(result.phase, "BUILD")
        self.assertIsNone(app)
        self.assertIn("the app is DOWN", text)
        self.assertNotIn("left running", text)

    def test_generate_failure_after_the_windows_stop_restores_the_previous_build(self):
        """Windows stopped the app for a rebuild that then failed: the copy made before the stop brings it back."""
        restored = FakeAppProcess()
        with TemporaryDirectory() as tmp:
            case = BootCase(Path(tmp), boots=[("started\n", restored)], stops_before_build=True,
                            generate_ok=False).run()

            self.assertEqual(case.result.phase, "GENERATE")
            self.assertIs(case.app, restored)
            self.assertEqual(case.jars, [case.copy_path])
            self.assertEqual(case.jar_bytes, [SERVING_BYTES])
            self.assertIn("restored: the previous build is serving again on the PREVIOUS model", case.text)
            self.assertIn("the rebuild failed", case.text)
            self.assertNotIn("the app is DOWN", case.text)
            case.cli._build_phase.assert_not_called()

    def test_build_failure_after_the_windows_stop_says_down_when_the_restore_fails_too(self):
        with TemporaryDirectory() as tmp:
            case = BootCase(Path(tmp), boots=[("crashed\n", None)], stops_before_build=True,
                            build_ok=False).run()

            self.assertEqual(case.result.phase, "BUILD")
            self.assertIsNone(case.app)
            self.assertEqual(case.jars, [case.copy_path])
            self.assertIn("the app is DOWN", case.text)
            self.assertIn("the rebuild failed, and the previous build did not start either", case.text)

    def test_generate_failure_where_the_app_keeps_serving_attempts_no_restore(self):
        """POSIX: the app is still serving, nothing to restore; the copy exists only for a failed BOOT."""
        with TemporaryDirectory() as tmp:
            case = BootCase(Path(tmp), boots=[], generate_ok=False).run()

            self.assertIs(case.app, case.current)
            self.assertFalse(case.current.stopped)
            self.assertEqual(case.jars, [])
            self.assertIn("app left running on the previous build", case.text)

    def test_failure_with_no_app_ever_started_does_not_claim_one_is_running(self):
        result, app, text = self._run(stops_before_build=False, current=None, cli=failing_generate_cli())
        self.assertIsNone(app)
        self.assertIn("no app is running", text)
        self.assertNotIn("left running", text)


class RefusalBlockExtraction(unittest.TestCase):
    def test_block_runs_from_the_first_marker_to_the_first_stack_frame(self):
        block = dev_loop.refusal_block(REFUSAL_LOG)
        self.assertEqual(block[0], "Caused by: java.lang.IllegalStateException: NPDev schema impact report")
        self.assertEqual(block[-1], "Verdict: RETRY_SAFE")

    def test_no_marker_means_no_block(self):
        self.assertEqual(dev_loop.refusal_block(CLEAN_FAILURE_LOG), [])
        self.assertEqual(dev_loop.refusal_block(""), [])

    def test_block_is_capped(self):
        long_log = "NPDev schema impact report\n" + "\n".join(f"  row {i}" for i in range(500))
        self.assertEqual(len(dev_loop.refusal_block(long_log)), dev_loop.REFUSAL_BLOCK_MAX_LINES)


# --- first-run lines: how to sign in, a real API route, warnings once ------------------------------------

API_KEY = "k1+/x" + "a" * 20     # characters that must be percent-encoded in a URL fragment
NO_ROLES = ("Model declares no roles, so every signed-in user can read and write these concepts: "
            "Customer, Order -- add roles[] with concept grants, or an access rule per concept, to restrict them")


def write_key_file(output: Path, key: str = API_KEY) -> Path:
    key_file = output / "secrets" / "api-key.env"
    key_file.parent.mkdir(parents=True, exist_ok=True)
    key_file.write_text(f"NPDEV_AUTH_API_KEYS={key}=dev:developer:admin\n", encoding="utf-8")
    return key_file


def write_ui_manifest(output: Path, concepts: list[dict]) -> None:
    manifest = output / dev_loop.UI_MANIFEST_RELATIVE
    manifest.parent.mkdir(parents=True, exist_ok=True)
    manifest.write_text(json.dumps({"concepts": concepts}), encoding="utf-8")


class FirstRunHelpers(unittest.TestCase):
    def test_api_key_is_read_like_the_manager_reads_it(self):
        with TemporaryDirectory() as tmp:
            key_file = Path(tmp) / "api-key.env"
            key_file.write_text("# comment\nNPDEV_AUTH_API_KEYS=first=dev:developer:admin,second=x:y:z\n",
                                encoding="utf-8")
            self.assertEqual(dev_loop.api_key_from(key_file), "first")
            key_file.write_text("SOMETHING_ELSE=1\n", encoding="utf-8")
            self.assertIsNone(dev_loop.api_key_from(key_file))
            self.assertIsNone(dev_loop.api_key_from(Path(tmp) / "missing.env"))

    def test_sign_in_url_puts_the_key_in_the_fragment_percent_encoded_like_the_manager(self):
        # NPDevManager/src/main.rs signed_in_url test: "k1+/x" -> "k1%2B%2Fx"
        self.assertEqual(dev_loop.sign_in_url(8097, "k1+/x"), "http://localhost:8097/#npdev-key=k1%2B%2Fx")
        self.assertEqual(dev_loop.sign_in_url(8080, "abc-DEF_1.2~"), "http://localhost:8080/#npdev-key=abc-DEF_1.2~")

    def test_api_routes_are_the_real_ones_from_the_generated_manifest_platform_concepts_last(self):
        with TemporaryDirectory() as tmp:
            output = Path(tmp)
            write_ui_manifest(output, [
                {"conceptName": "AuditLog", "admin": True, "endpointBase": "/api/concepts/audit_logs"},
                {"conceptName": "Customer", "admin": False, "endpointBase": "/api/concepts/customers"},
                {"conceptName": "Order", "endpointBase": "/api/concepts/orders"},
                {"conceptName": "Broken"},
            ])
            self.assertEqual(dev_loop.api_routes(output),
                             ["/api/concepts/customers", "/api/concepts/orders", "/api/concepts/audit_logs"])
            self.assertEqual(dev_loop.api_routes(Path(tmp) / "nowhere"), [])

    def test_first_run_prints_the_key_the_signing_in_address_and_a_real_route(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            key_file = write_key_file(options.output)
            buf = io.StringIO()
            with redirect_stderr(buf):
                silent_output().first_run(options, API_KEY, key_file,
                                          ["/api/concepts/customers", "/api/concepts/orders"])
            text = buf.getvalue()
            self.assertIn(f"X-Api-Key: {API_KEY}  (saved to {key_file})", text, "the existing line, unchanged")
            self.assertIn("Open http://localhost:18099/#npdev-key=k1%2B%2Fx", text)
            self.assertIn("API  GET http://localhost:18099/api/concepts/customers", text)
            self.assertIn("also /api/concepts/orders", text)
            self.assertNotIn("/api/Customer", text, "no invented route shapes")

    def test_first_run_without_a_key_says_where_to_find_it_instead_of_a_broken_address(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            buf = io.StringIO()
            with redirect_stderr(buf):
                silent_output().first_run(options, None, options.output / "secrets" / "api-key.env", [])
            self.assertIn("Open http://localhost:18099   (sign in with the API key in", buf.getvalue())
            self.assertNotIn("npdev-key", buf.getvalue())
            self.assertNotIn("API  GET", buf.getvalue())

    def test_the_key_never_reaches_a_json_event(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            stdout, stderr = io.StringIO(), io.StringIO()
            with mock.patch.object(sys, "stdout", stdout), redirect_stderr(stderr):
                dev_loop.Output(json_events=True).first_run(
                    options, API_KEY, write_key_file(options.output), ["/api/concepts/customers"])
            self.assertIn(API_KEY, stderr.getvalue(), "the one console line carries it")
            self.assertNotIn(API_KEY, stdout.getvalue(), "the machine-readable stream never does")
            self.assertNotIn("k1%2B%2Fx", stdout.getvalue())
            event = json.loads(stdout.getvalue().splitlines()[-1])
            self.assertEqual(event["kind"], "firstRun")
            self.assertEqual(event["url"], "http://localhost:18099")
            self.assertEqual(event["apiRoutes"], ["/api/concepts/customers"])


class DevLoopPrintsFirstRunLinesOnce(unittest.TestCase):
    """`dev()` itself: the lines come at the first cycle that brings the app UP, and only then."""

    def _run_dev(self, tmp: Path, results):
        options = make_options(tmp)
        write_key_file(options.output)
        write_ui_manifest(options.output, [{"conceptName": "Customer", "endpointBase": "/api/concepts/customers"}])
        args = mock.MagicMock(model=str(options.model), config=str(options.config), output=str(options.output),
                              port=options.port, profile="dev", timeout=60, json=False, clean_build=False)
        changes = [[options.model] for _ in results[1:]] + [[]]
        buf = io.StringIO()
        with mock.patch.object(dev_loop, "run_cycle", side_effect=[(r, FakeAppProcess()) for r in results]), \
                mock.patch.object(dev_loop, "wait_for_change", side_effect=changes), \
                mock.patch.object(dev_loop, "watch_set", return_value={}), \
                mock.patch.object(dev_loop, "_reclaim_orphan"), \
                mock.patch.object(dev_loop.Stopper, "install"), \
                redirect_stderr(buf):
            rc = dev_loop.dev(args, make_cli())
        return rc, buf.getvalue()

    def test_lines_are_printed_once_even_after_several_successful_cycles(self):
        ok = dev_loop.CycleResult(True, "READY", elapsed=1.0)
        with TemporaryDirectory() as tmp:
            rc, text = self._run_dev(Path(tmp), [ok, ok, ok])
        self.assertEqual(rc, 0)
        self.assertEqual(text.count("X-Api-Key:"), 1)
        self.assertEqual(text.count("Open http://localhost:18099/#npdev-key="), 1)
        self.assertEqual(text.count("API  GET http://localhost:18099/api/concepts/customers"), 1)
        self.assertEqual(text.count("ready in"), 3)

    def test_a_failed_first_cycle_does_not_swallow_them_the_later_success_prints_them(self):
        bad = dev_loop.CycleResult(False, "VALIDATE")
        ok = dev_loop.CycleResult(True, "READY", elapsed=1.0)
        with TemporaryDirectory() as tmp:
            _, text = self._run_dev(Path(tmp), [bad, ok])
        self.assertEqual(text.count("X-Api-Key:"), 1)
        self.assertEqual(text.count("Open http://localhost:18099/#npdev-key="), 1)
        self.assertLess(text.index("ready in"), text.index("X-Api-Key:"))

    def test_nothing_is_printed_while_the_app_never_comes_up(self):
        bad = dev_loop.CycleResult(False, "BOOT")
        with TemporaryDirectory() as tmp:
            _, text = self._run_dev(Path(tmp), [bad, bad])
        self.assertNotIn("X-Api-Key:", text)
        self.assertNotIn("npdev-key", text)


class ExtensionJavaIsSaidAtStartToo(unittest.TestCase):
    """B30: `npdev dev` captures the generator's output, so its warning about extension Java has to be passed on."""

    LINE = ("npdev generate app: WARNING B30:extension_java_without_os_sandbox -- this app has extension Java, and on "
            "Windows nothing at the operating-system level blocks that code from the network or from files")

    @staticmethod
    def _cli(generator_output: str):
        return make_cli(
            _generate_phase_captured=mock.MagicMock(return_value=(True, generator_output)),
            _build_phase=mock.MagicMock(return_value=(False, "stub build failure", None, False)),
            _classify_build_failure=mock.MagicMock(return_value=None))

    def _two_cycles(self, generator_output: str) -> tuple[str, str]:
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            out = dev_loop.Output(json_events=True)
            events, console = io.StringIO(), io.StringIO()
            with redirect_stdout(events), redirect_stderr(console):
                for _ in range(2):
                    dev_loop.run_cycle(options, None, out, self._cli(generator_output))
            return events.getvalue(), console.getvalue()

    def test_the_line_and_its_event_come_once_in_a_session(self):
        events, console = self._two_cycles(f"> Task :generator:run\n{self.LINE}\nGeneration OK. Output: x\n")
        self.assertEqual(console.count(self.LINE), 1)
        self.assertEqual(events.count('"kind": "extensionJavaWithoutSandbox"'), 1)

    def test_an_app_without_extension_java_gets_neither(self):
        events, console = self._two_cycles("> Task :generator:run\nGeneration OK. Output: x\n")
        self.assertNotIn("B30", console)
        self.assertNotIn("extensionJavaWithoutSandbox", events)

    def test_run_app_passes_the_line_on_too(self):
        with TemporaryDirectory() as tmp:
            args = argparse.Namespace(timeout=60, output=str(Path(tmp) / "app"), baseline_model=None,
                                      keep_running=True, port=18099, clean=False)
            console = io.StringIO()
            with mock.patch.object(npdev_cli, "_infer_run_app_paths", return_value=None), \
                    mock.patch.object(npdev_cli, "_generate_phase_captured", return_value=(True, self.LINE + "\n")), \
                    mock.patch.object(npdev_cli, "_build_phase", return_value=(False, "stub", None, False)), \
                    redirect_stderr(console):
                result = npdev_cli.run_app(args)
            self.assertEqual(result["phase"], "BUILD")
            self.assertIn(self.LINE, console.getvalue())

    def test_the_marker_is_the_generators(self):
        java = (Path(__file__).resolve().parents[2] / "NPDevGenerator" / "generator" / "src" / "main" / "java" / "com"
                / "npdev" / "generator" / "emitters" / "ExtensionContainmentWarning.java")
        self.assertIn(f'"{dev_loop.EXTENSION_JAVA_WARNING_MARKER}"', java.read_text(encoding="utf-8"))


class ValidationWarningsShownOnce(unittest.TestCase):
    """The "no roles" warning was only ever seen as validation JSON dumped to STDOUT -- one copy per save,
    surfacing together at shutdown when stdout was redirected."""

    @staticmethod
    def _validate_writing(report_json: dict, rc: int = 0):
        def fake(model, report, **kwargs):  # noqa: ARG001
            Path(report).write_text(json.dumps(report_json), encoding="utf-8")
            return rc
        return mock.MagicMock(side_effect=fake)

    def test_validate_runs_quiet_so_the_cli_never_dumps_the_report_to_stdout(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            cli = failing_generate_cli(run_validate_semantic=self._validate_writing({"diagnostics": []}))
            with redirect_stderr(io.StringIO()):
                dev_loop.run_cycle(options, None, silent_output(), cli)
            cli.run_validate_semantic.assert_called_once_with(
                options.model, options.state_dir / "validation.json", quiet=True)

    def test_the_no_roles_warning_is_shown_once_across_cycles_and_not_dumped_again(self):
        report = {"status": "warning", "diagnostics": [
            {"severity": "warning", "code": "semantic_validation_warning", "message": NO_ROLES}]}
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            out = silent_output()
            buf = io.StringIO()
            with redirect_stderr(buf):
                for _ in range(3):
                    dev_loop.run_cycle(options, None, out, failing_generate_cli(
                        run_validate_semantic=self._validate_writing(report)))
            text = buf.getvalue()
            self.assertEqual(text.count(f"warning: {NO_ROLES}"), 1)
            self.assertLess(text.index("warning:"), text.index("generate"), "at startup, before the build")
            self.assertNotIn('"diagnostics"', text, "no JSON dump of the report")

    def test_a_new_warning_is_shown_when_it_appears(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            out = silent_output()
            first = {"diagnostics": [{"severity": "warning", "message": "first"}]}
            second = {"diagnostics": [{"severity": "warning", "message": "first"},
                                      {"severity": "warning", "message": "second"},
                                      {"severity": "error", "message": "not a warning"}]}
            buf = io.StringIO()
            with redirect_stderr(buf):
                for report in (first, second):
                    dev_loop.run_cycle(options, None, out, failing_generate_cli(
                        run_validate_semantic=self._validate_writing(report)))
            text = buf.getvalue()
            self.assertEqual(text.count("warning: first"), 1)
            self.assertEqual(text.count("warning: second"), 1)
            self.assertNotIn("not a warning", text)

    def test_a_flood_of_warnings_is_capped_with_a_pointer_to_the_report(self):
        many = {"diagnostics": [{"severity": "warning", "message": f"w{i}"} for i in range(9)]}
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            buf = io.StringIO()
            with redirect_stderr(buf):
                dev_loop.run_cycle(options, None, silent_output(), failing_generate_cli(
                    run_validate_semantic=self._validate_writing(many)))
            text = buf.getvalue()
            self.assertEqual(text.count("warning: w"), dev_loop.MAX_WARNINGS_SHOWN)
            self.assertIn(f"... and {9 - dev_loop.MAX_WARNINGS_SHOWN} more warning(s)", text)

    def test_warnings_are_json_events_without_leaking_anything_else(self):
        report = {"diagnostics": [{"severity": "warning", "message": NO_ROLES}]}
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            options.state_dir.joinpath("validation.json").write_text(json.dumps(report), encoding="utf-8")
            stdout = io.StringIO()
            with mock.patch.object(sys, "stdout", stdout), redirect_stderr(io.StringIO()):
                dev_loop.Output(json_events=True).warnings_once(options.state_dir / "validation.json")
            event = json.loads(stdout.getvalue().splitlines()[-1])
            self.assertEqual(event["kind"], "warnings")
            self.assertEqual(event["messages"], [NO_ROLES])

    def test_a_failing_validation_still_gets_the_designed_limit_narration(self):
        """quiet=True also skips the CLI's "LIMIT ... run: npdev why" lines; the loop calls them itself on failure."""
        report = {"status": "failed", "diagnostics": [
            {"severity": "error", "message": "x", "boundaryId": "B13"}]}
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            cli = failing_generate_cli(run_validate_semantic=self._validate_writing(report, rc=2))
            with redirect_stderr(io.StringIO()):
                result, _ = dev_loop.run_cycle(options, None, silent_output(), cli)
            self.assertEqual(result.phase, "VALIDATE")
            cli._print_boundary_limits.assert_called_once_with(report)
            cli._generate_phase_captured.assert_not_called()


def full_cycle_cli(**overrides) -> mock.MagicMock:
    """A cycle with no running app: validate ok, generate ok, build ok, boot ok (boot is patched by the caller)."""
    return make_cli(
        _generate_phase_captured=mock.MagicMock(return_value=(True, "")),
        _build_phase=mock.MagicMock(return_value=(True, "", Path("app.jar"), False)),
        **overrides)


class StageLinesAndTiming(unittest.TestCase):
    """The first run of `npdev dev` takes minutes; each of its three stages now says when it starts, how
    long it took when it ends, and (on an interactive terminal only) that it is still working."""

    def test_a_full_cycle_prints_the_three_numbered_stages_with_durations(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            buf = io.StringIO()
            with mock.patch.object(dev_loop, "boot", return_value=FakeAppProcess()), redirect_stderr(buf):
                result, _ = dev_loop.run_cycle(options, None, silent_output(), full_cycle_cli())
        text = buf.getvalue()
        self.assertEqual(result.phase, "READY")
        lines = text.splitlines()
        starts = [next(i for i, l in enumerate(lines) if marker in l)
                  for marker in ("[1/3] Generating the app...", "[2/3] Building...", "[3/3] Starting...")]
        self.assertEqual(starts, sorted(starts), "the stages are printed in order")
        for number in ("1", "2", "3"):
            self.assertRegex(text, rf"\[{number}/3\] done in \d+\.\ds")

    def test_a_failed_stage_keeps_its_message_and_adds_the_elapsed_time(self):
        with TemporaryDirectory() as tmp:
            options = make_options(Path(tmp))
            buf = io.StringIO()
            cli = failing_generate_cli()
            with redirect_stderr(buf):
                result, _ = dev_loop.run_cycle(options, None, silent_output(), cli)
        text = buf.getvalue()
        self.assertEqual(result.phase, "GENERATE")
        self.assertRegex(text, r"\[1/3\] FAILED after \d+\.\ds")
        self.assertIn("stub generate failure", text, "the failure detail is still printed")
        self.assertNotIn("[2/3]", text, "the build stage never started")
        cli._build_phase.assert_not_called()

    def test_the_duration_is_the_time_between_the_stage_start_and_end(self):
        out = silent_output()
        buf = io.StringIO()
        with mock.patch.object(dev_loop.time, "monotonic", side_effect=[100.0, 112.5]), redirect_stderr(buf):
            out.phase("build")
            out.result("ok")
        self.assertIn("[2/3] done in 12.5s", buf.getvalue())

    def test_the_one_line_phases_keep_their_format(self):
        out = silent_output()
        buf = io.StringIO()
        with redirect_stderr(buf):
            out.phase("validate")
            out.result("ok")
        lines = buf.getvalue().splitlines()
        self.assertEqual(len(lines), 1)
        self.assertIn("validate", lines[0])
        self.assertTrue(lines[0].endswith(" ok"))
        self.assertNotIn("[", lines[0])

    def test_still_working_lines_appear_on_a_terminal_while_a_stage_runs(self):
        out = silent_output()
        buf = io.StringIO()
        with mock.patch.object(dev_loop, "_interactive_terminal", return_value=True), \
                mock.patch.object(dev_loop, "STILL_WORKING_SECONDS", 0.01), redirect_stderr(buf):
            out.phase("generate")
            time.sleep(0.2)
            out.result("ok")
            settled = buf.getvalue()
            time.sleep(0.05)
        self.assertIn("still working (", settled)
        self.assertEqual(buf.getvalue(), settled, "no more lines once the stage has ended")

    def test_no_still_working_lines_when_output_is_not_a_terminal(self):
        out = silent_output()
        buf = io.StringIO()
        with mock.patch.object(dev_loop, "STILL_WORKING_SECONDS", 0.01), redirect_stderr(buf):
            out.phase("build")
            time.sleep(0.1)
            out.result("ok")
        self.assertNotIn("still working", buf.getvalue())
        self.assertIn("[2/3] Building...", buf.getvalue())

    def test_close_stops_the_ticker_of_an_interrupted_stage(self):
        out = silent_output()
        buf = io.StringIO()
        with mock.patch.object(dev_loop, "_interactive_terminal", return_value=True), \
                mock.patch.object(dev_loop, "STILL_WORKING_SECONDS", 0.01), redirect_stderr(buf):
            out.phase("restart")
            out.close()
            settled = buf.getvalue()
            time.sleep(0.05)
        self.assertIsNone(out._ticker)
        self.assertEqual(buf.getvalue(), settled)

    def test_json_events_on_stdout_are_unchanged_by_the_stage_lines(self):
        out = dev_loop.Output(json_events=True)
        stdout, stderr = io.StringIO(), io.StringIO()
        with mock.patch.object(sys, "stdout", stdout), redirect_stderr(stderr):
            out.phase("generate")
            out.result("ok")
        events = [json.loads(line) for line in stdout.getvalue().splitlines()]
        self.assertEqual([e["kind"] for e in events], ["phase", "result"])
        self.assertEqual(sorted(events[0]), ["kind", "phase", "ts"])
        self.assertEqual(sorted(events[1]), ["kind", "result", "ts"])
        self.assertIn("[1/3] Generating the app...", stderr.getvalue(), "the stage line is narration, on stderr")
        self.assertNotIn("Generating", stdout.getvalue())


if __name__ == "__main__":
    unittest.main()
