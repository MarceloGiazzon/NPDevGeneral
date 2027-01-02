//! Everything that shells out to the CLI (SPEC.md §3). **Standing rule: every Tauri command in
//! this file is a thin wrapper around `<python> <npdev_cli.py> <args>` -- if a screen needs logic
//! the CLI cannot already do standalone in a terminal, that is a CLI gap to report, not something
//! to reimplement here.**
//!
//! Stub mode (`NPDEV_MANAGER_FAKE=1`, Phase 2 M1) short-circuits every function in this module to
//! return a fixture captured from the real CLI instead of spawning anything -- the whole UI can be
//! built and every failure screen exercised with NPDev absent from the machine.

use std::collections::VecDeque;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::Mutex;

use serde_json::Value;
use tauri::{AppHandle, Emitter, Manager};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::process::{Child, Command};

use crate::state::AppState;

pub fn fake_mode() -> bool {
    std::env::var("NPDEV_MANAGER_FAKE")
        .map(|v| v == "1")
        .unwrap_or(false)
}

// ---------------------------------------------------------------------------------------------
// Fixtures (embedded at compile time -- captured live from the real CLI, never hand-written; see
// each fixture file's own header comment for exactly how/when it was captured).
// ---------------------------------------------------------------------------------------------

const FIXTURE_DOCTOR_ALL_GREEN: &str = include_str!("../fixtures/doctor-all-green.json");
const FIXTURE_DOCTOR_MISSING_JAVA: &str = include_str!("../fixtures/doctor-missing-java.json");
const FIXTURE_DOCTOR_WRONG_JAVA: &str = include_str!("../fixtures/doctor-wrong-java.json");
// deps-and-java/PLAN.md W1.7: hand-authored (no Java 11/22 install on the authoring machine to
// capture live from) to match npdev_cli.py's new >=17-passes/warn-on->17 doctor shape -- every
// other sibling fixture in this list IS a live capture; these two are the documented exception.
const FIXTURE_DOCTOR_ACCEPTABLE_NEWER_JAVA: &str = include_str!("../fixtures/doctor-acceptable-newer-java.json");
const FIXTURE_DOCTOR_NO_JARS: &str = include_str!("../fixtures/doctor-no-jars.json");
// M13. Both captured live on 2026-08-09 from `npdev db test-connection --json` against a real
// Postgres in a container (`npdev-local-pg`, host port 15432): the OK one with its real credentials,
// the refused one by pointing the same command at port 59999 with nothing listening. Neither is
// hand-written -- a hand-written fixture is a guess about the shape the CLI emits, and the whole
// reason stub mode exists is to build the UI against what the CLI ACTUALLY returns.
const FIXTURE_DB_TEST_CONNECTION_OK: &str = include_str!("../fixtures/db-test-connection-ok.json");
const FIXTURE_DB_TEST_CONNECTION_REFUSED: &str = include_str!("../fixtures/db-test-connection-refused.json");
// RUN-37. Not a live capture of a running container (the machine that wrote it had no Docker daemon):
// produced by the CLI's own `npdev_db_discovery.detect` with injected `docker ps` rows, so the SHAPE is
// the CLI's, only the two containers are made up.
const FIXTURE_DB_DETECT: &str = include_str!("../fixtures/db-detect.json");
// `npdev db provision --json` as the CLI's own `provision()` returns it, run against a scripted Docker
// (no daemon on the authoring machine, and a real run would pull a database image). Shape is the CLI's;
// the container and its password are made up.
const FIXTURE_DB_PROVISION: &str = include_str!("../fixtures/db-provision.json");
const FIXTURE_INIT_RESULT: &str = include_str!("../fixtures/init-result.json");
// `npdev init --list --json`, captured from the real CLI and cut to the starters plus two other samples.
const FIXTURE_INIT_LIST: &str = include_str!("../fixtures/init-list.json");
const FIXTURE_SETUP_EVENTS: &str = include_str!("../fixtures/setup-events.jsonl");
const FIXTURE_DEV_EVENTS: &str = include_str!("../fixtures/dev-events.jsonl");
// MONITOR_PLAN B1/D1/G1. Every one of these was CAPTURED from the real CLI on 2026-08-10 (see each
// file's own `_captured` header) -- never hand-written. A hand-written fixture is a guess about the
// shape the CLI emits, and the entire reason stub mode exists is to build the UI against what the
// CLI ACTUALLY returns.
const FIXTURE_MONITOR_SCAN_MIXED: &str = include_str!("../fixtures/monitor-scan-mixed.json");
const FIXTURE_MONITOR_SCAN_EMPTY: &str = include_str!("../fixtures/monitor-scan-empty.json");
const FIXTURE_JOBS_LIST: &str = include_str!("../fixtures/jobs-list.json");
const FIXTURE_MONITOR_PROBE: &str = include_str!("../fixtures/monitor-probe.json");
const FIXTURE_MONITOR_ENGINE_RUNNING: &str = include_str!("../fixtures/monitor-engine-running.json");
const FIXTURE_MONITOR_ENGINE_STOPPED: &str = include_str!("../fixtures/monitor-engine-stopped.json");
const FIXTURE_MONITOR_ENGINE_MISSING: &str = include_str!("../fixtures/monitor-engine-missing.json");
// Wave 7.2 (the Manager's Evals tab). Captured live on 2026-09-26 from `npdev eval
// list-scenarios`/`list-runs`/`compare` and a real single-scenario `eval run` -- never hand-written,
// same reason as every fixture above.
const FIXTURE_EVAL_LIST_SCENARIOS: &str = include_str!("../fixtures/eval-list-scenarios.json");
const FIXTURE_EVAL_LIST_RUNS: &str = include_str!("../fixtures/eval-list-runs.json");
const FIXTURE_EVAL_RUN_ONE_SCENARIO: &str = include_str!("../fixtures/eval-run-one-scenario.json");
const FIXTURE_EVAL_COMPARE: &str = include_str!("../fixtures/eval-compare.json");
const FIXTURE_MONITOR_LOGS: &str = include_str!("../fixtures/monitor-logs.json");
// NPDEV_MANAGER_SHARE_IMPLEMENTATION_PLAN M2. Captured live on 2026-09-09 against a real generated
// app (see fixtures/README.md's own "The Share screen" section for the exact command behind each
// one) -- never hand-written, for the same reason as every fixture above.
const FIXTURE_HOST_STATUS_DOWN: &str = include_str!("../fixtures/host-status-down.json");
const FIXTURE_HOST_STATUS_UP: &str = include_str!("../fixtures/host-status-up.json");
const FIXTURE_HOST_CHECK_CLEAN: &str = include_str!("../fixtures/host-check-clean.json");
const FIXTURE_HOST_CHECK_NEEDS_FIXING: &str = include_str!("../fixtures/host-check-needs-fixing.json");
const FIXTURE_HOST_DEPLOY_MISMATCH: &str = include_str!("../fixtures/host-deploy-mismatch.json");
const FIXTURE_HOST_DEPLOY_WRITTEN: &str = include_str!("../fixtures/host-deploy-written.json");
const FIXTURE_HOST_TARGETS: &str = include_str!("../fixtures/host-targets.json");
const FIXTURE_HOST_KEYS_LIST: &str = include_str!("../fixtures/host-keys-list.json");
const FIXTURE_HOST_KEYS_NEW: &str = include_str!("../fixtures/host-keys-new.json");
const FIXTURE_PROVIDERS_LIST: &str = include_str!("../fixtures/providers-list.json");
const FIXTURE_PROVIDERS_OK: &str = include_str!("../fixtures/providers-ok.json");
const FIXTURE_PROVIDERS_TEST: &str = include_str!("../fixtures/providers-test.json");
const FIXTURE_AI_VALIDATE: &str = include_str!("../fixtures/ai-validate.json");
/// AIP-4: `npdev ai <list> --json` captured 2026-10-22 against a scratch overlay (`NPDEV_AI_CONFIG`) that
/// adds an LM Studio provider, two models, a `local-coder` preset bound to the Prompter and a spend
/// cap. `ai-usage.json` is the real `ai usage --json` over a seeded usage log (no key or local LLM was
/// available to make real calls); `ai-test.json` is a real failure (nothing on :1234, no keys).
const FIXTURE_AI_PROVIDERS: &str = include_str!("../fixtures/ai-providers.json");
const FIXTURE_AI_MODELS: &str = include_str!("../fixtures/ai-models.json");
const FIXTURE_AI_PRESETS: &str = include_str!("../fixtures/ai-presets.json");
const FIXTURE_AI_USERS_REPORT: &str = include_str!("../fixtures/ai-users-report.json");
const FIXTURE_AI_BINDINGS: &str = include_str!("../fixtures/ai-bindings.json");
const FIXTURE_AI_USAGE: &str = include_str!("../fixtures/ai-usage.json");
const FIXTURE_AI_SPEND: &str = include_str!("../fixtures/ai-spend.json");
const FIXTURE_AI_DETECT: &str = include_str!("../fixtures/ai-detect.json");
const FIXTURE_AI_TEST: &str = include_str!("../fixtures/ai-test.json");
const FIXTURE_AI_WRITE_OK: &str = include_str!("../fixtures/ai-write-ok.json");
/// `ai app --json` on dsl-conformance-max's model and a scratch app whose agent-proxy.env sets only gemini.
const FIXTURE_AI_APP: &str = include_str!("../fixtures/ai-app.json");
/// Phase F. The one fixture here that is hand-authored rather than captured, and the file says why
/// in its own `_captured` header: capturing it means paying a third-party provider with a real key.
/// Same documented-exception shape as the two doctor fixtures above.
pub const FIXTURE_PROMPTER_GENERATE: &str = include_str!("../fixtures/prompter-generate.json");
/// Captured live on 2026-08-12 with `python NPDevCli/npdev_cli.py engines --json > fixtures/engines.json`
/// -- verbatim, not edited. Re-capture with that exact command when the engine list changes.
const FIXTURE_ENGINES: &str = include_str!("../fixtures/engines.json");
const FIXTURE_EXPLORE_LIST: &str = include_str!("../fixtures/explore-list.json");
const FIXTURE_EXPLORE_RUN_GREEN: &str = include_str!("../fixtures/explore-run-green.json");
const FIXTURE_EXPLORE_RUN_RED: &str = include_str!("../fixtures/explore-run-red.json");
const FIXTURE_EXPLORE_VALIDATE_OK: &str = include_str!("../fixtures/explore-validate-ok.json");
const FIXTURE_EXPLORE_VALIDATE_BAD: &str = include_str!("../fixtures/explore-validate-bad.json");
const FIXTURE_EXPLORE_PREFLIGHT: &str = include_str!("../fixtures/explore-preflight.json");
/// VERIFICATION_PANEL_AND_PROBE_PLAN 2026-08-27 Phase 3. Captured live from
/// `python NPDevCli/npdev_cli.py verify --panel --json` -- verbatim, not edited. Re-capture with
/// that exact command when the cadence or its schema drifts.
const FIXTURE_VERIFICATION_PANEL: &str = include_str!("../fixtures/verification-panel.json");

/// W3.2. Captured live from `python NPDevCli/npdev_cli.py pack list --model <path>` against a
/// real AppGen app (WmsOfficePackTest) with three resolved packs: two local, one remote and
/// unsigned -- verbatim, not edited. Re-capture with that exact command if the report shape
/// drifts.
const FIXTURE_PACK_LIST: &str = include_str!("../fixtures/pack-list.json");
/// W3.2. The SAME capture, but from a throwaway local app+pack built only to produce this one
/// fixture honestly: no real published pack was deprecated to get this. See fixtures/README.md.
const FIXTURE_PACK_LIST_DEPRECATED: &str = include_str!("../fixtures/pack-list-deprecated.json");
/// W3.2. Captured live from `python NPDevCli/npdev_cli.py pack why --model <path> identity`
/// against the same WmsOfficePackTest app.
const FIXTURE_PACK_WHY: &str = include_str!("../fixtures/pack-why.json");
/// P3. Captured live from `python NPDevCli/npdev_cli.py pack search --json --offline` (the catalog of 13 packs the
/// owner's NPR publishes, served from the local cache, so `catalogStatus` is "stale" -- the offline state is real).
const FIXTURE_PACK_SEARCH: &str = include_str!("../fixtures/pack-search.json");
/// P3. Captured live from `npdev pack add --model <scratch app> --from-catalog contacts --json` (accepted by the
/// temporary trust rule, validated), and the two refusals a real run produced: a pack the catalog does not have, and
/// `helpdesk`, which the scratch app could not take because it does not bind the role the pack names (the app is put back).
const FIXTURE_PACK_CHANGE_DONE: &str = include_str!("../fixtures/pack-change-done.json");
const FIXTURE_PACK_CHANGE_NOT_IN_CATALOG: &str = include_str!("../fixtures/pack-change-not-in-catalog.json");
const FIXTURE_PACK_CHANGE_INVALID: &str = include_str!("../fixtures/pack-change-invalid.json");
/// Data mobility tab: hand-written, not captured -- shaped exactly like the real
/// `npdev-cli-result.v1` envelope `run_db_export`/`run_db_import` (npdev_cli.py) emit with --json.
const FIXTURE_DB_EXPORT_RESULT: &str = include_str!("../fixtures/db-export-result.json");
const FIXTURE_DB_IMPORT_RESULT: &str = include_str!("../fixtures/db-import-result.json");
/// GPU Checks tab (Track B, G5): hand-written from the REAL `npdev-cli-result.v1` shapes captured
/// live in Track B's own session (`npdev gpu-check list/run/history --json` against
/// NPDevSamples/dsl-conformance-max's real generated manifest and a real GPU run on this machine's
/// NVIDIA GeForce MX330) -- not invented, trimmed from the actual captured output.
const FIXTURE_GPU_CHECK_LIST: &str = include_str!("../fixtures/gpu-check-list.json");
const FIXTURE_GPU_CHECK_RUN: &str = include_str!("../fixtures/gpu-check-run.json");
const FIXTURE_GPU_CHECK_HISTORY: &str = include_str!("../fixtures/gpu-check-history.json");

/// Which doctor fixture stub mode serves -- switchable at runtime (see `set_fake_doctor_scenario`
/// command) so every failure screen (missing Java, wrong version, unstaged jars) can be exercised
/// without restarting the Manager or ever having a real broken machine to test on.
pub static FAKE_DOCTOR_SCENARIO: Mutex<String> = Mutex::new(String::new());

#[cfg(debug_assertions)]
pub fn fake_doctor_scenario_names() -> Vec<&'static str> {
    vec![
        "doctor-all-green",
        "doctor-missing-java",
        "doctor-wrong-java",
        "doctor-acceptable-newer-java",
        "doctor-no-jars",
    ]
}

fn doctor_fixture_text(name: &str) -> &'static str {
    match name {
        "doctor-missing-java" => FIXTURE_DOCTOR_MISSING_JAVA,
        "doctor-wrong-java" => FIXTURE_DOCTOR_WRONG_JAVA,
        "doctor-acceptable-newer-java" => FIXTURE_DOCTOR_ACCEPTABLE_NEWER_JAVA,
        "doctor-no-jars" => FIXTURE_DOCTOR_NO_JARS,
        _ => FIXTURE_DOCTOR_ALL_GREEN,
    }
}

fn current_fake_doctor_scenario() -> String {
    let guard = FAKE_DOCTOR_SCENARIO.lock().expect("lock poisoned");
    if guard.is_empty() {
        "doctor-all-green".to_string()
    } else {
        guard.clone()
    }
}

// ---------------------------------------------------------------------------------------------
// Locating what to run
// ---------------------------------------------------------------------------------------------

/// `<version_dir>/NPDevCli/npdev_cli.py` -- the one entrypoint every command funnels through.
pub fn npdev_cli_path(version_dir: &Path) -> PathBuf {
    version_dir.join("NPDevCli").join("npdev_cli.py")
}

/// Run a command to completion and leave its command line, output tails and exit code on the current
/// run record (runs.rs) -- the process layer of "Get help with this error". The record is only
/// touched when the call happens under `runs::recorded`; elsewhere it is a plain `.output()`.
trait OutputRecorded {
    async fn output_recorded(&mut self) -> std::io::Result<std::process::Output>;
}

impl OutputRecorded for Command {
    async fn output_recorded(&mut self) -> std::io::Result<std::process::Output> {
        let std_cmd = self.as_std();
        let mut argv = vec![std_cmd.get_program().to_string_lossy().to_string()];
        argv.extend(std_cmd.get_args().map(|a| a.to_string_lossy().to_string()));
        let cwd = std_cmd.get_current_dir().map(|p| p.to_string_lossy().to_string());
        let output = self.output().await?;
        crate::runs::note_output(argv, cwd, &output.stdout, &output.stderr, output.status.code());
        Ok(output)
    }
}

pub(crate) fn build_command(python_exe: &Path, npdev_cli: &Path, args: &[&str], java_home: Option<&str>, cwd: Option<&Path>) -> Command {
    let mut cmd = Command::new(python_exe);
    cmd.arg(npdev_cli);
    for a in args {
        cmd.arg(a);
    }
    if let Some(jh) = java_home {
        // M3's whole thesis: JAVA_HOME set ONLY in the spawned process's own environment, never
        // touching this machine's PATH, registry, or any system setting.
        cmd.env("JAVA_HOME", jh);
        // ...which means JAVA_HOME deliberately DISAGREES with whatever `java` is on PATH, on any
        // machine that already has one. `npdev doctor`'s java-home-agreement check reads that
        // disagreement as a fault -- correctly, for a terminal user who set JAVA_HOME by hand and
        // now has Gradle silently using a different JDK than they think.
        //
        // Under the Manager it is the DESIGN, not a fault. So the Manager says so, rather than
        // leaving doctor to infer it from the shape of the path: inferring intent from where files
        // happen to live is REG-144's family, and this is the same question ("is this ours?") that
        // eleven build-root resolvers got wrong by guessing.
        //
        // Found by CI: manager-db-toolbox runs on a runner that ships a system JDK -- the same shape
        // as an ordinary developer's machine -- so doctor failed there while the bare container
        // (no system java, nothing to disagree with) stayed green. Every user who already has Java
        // would have hit this on their first Ready screen.
        cmd.env("NPDEV_MANAGED_JDK", "1");
    }
    // Without this, npdev_cli.py's own default (repo_root().parent / "Build", where repo_root()
    // is the installed version's own directory) would scatter runtimehost-libs/npdev-ai under
    // each version's own parent instead of the one shared location SPEC.md's disk layout names
    // (`<manager_home>/runtimehost-libs`) -- setup would then rebuild the jars from scratch on
    // every version switch instead of sharing them where compatible.
    //
    // RUN-33: EXCEPT in local-repo dev mode. There, repo_root() IS the platform developer's own
    // checkout, so npdev_cli.py's unset-env default (repo_root().parent / "Build") already lands
    // on exactly the shared restage target scripts/runtimehost/sync-runtimehost-libs.ps1 writes to
    // -- the same jars a terminal build restages. Overriding it to the Manager's separate AppData
    // cache instead made every Manager-spawned generate in local-repo mode stage from a cache the
    // repo's own restage workflow never touches, so it rotted silently the moment kernel/adapter
    // Java changed (found live: SEC-11's OAuth controller missing from an assembled app because the
    // AppData cache predated the commit that added it, restaged-but-not-mirrored). The downloaded-
    // version case below is unaffected -- version-independent jar sharing there is still the point.
    let local_repo_dev_mode = {
        let state = crate::state::ManagerState::load();
        state.use_local_repo && state.local_repo_path.as_deref().is_some_and(|p| !p.trim().is_empty())
    };
    if !local_repo_dev_mode {
        cmd.env("NPDEV_BUILD_ROOT", crate::state::manager_home());
    }
    if let Some(dir) = cwd {
        cmd.current_dir(dir);
    }
    // `dev` boots a JVM as a grandchild of this process (`npdev dev` spawns it itself) -- confirmed
    // live that killing just the tracked child process left that JVM running, still bound to its
    // port. Isolating every spawned command into its own process group / job (harmless for the
    // one-shot commands too) is what lets `stop_dev` take the whole tree down together.
    #[cfg(windows)]
    {
        const CREATE_NEW_PROCESS_GROUP: u32 = 0x0000_0200;
        // Without this, every button press flashes a console window: python.exe is a
        // console-subsystem binary, and Windows allocates it one by default when a GUI
        // (no-console) parent like this Tauri app spawns it without CREATE_NO_WINDOW.
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NEW_PROCESS_GROUP | CREATE_NO_WINDOW);
    }
    #[cfg(unix)]
    {
        cmd.process_group(0);
    }
    cmd.stdout(Stdio::piped()).stderr(Stdio::piped());
    cmd
}

/// The Manager runs whatever NPDev version the user INSTALLED, which may be older than this window.
/// argparse's answer to an unknown verb is a 40-line usage dump on stderr, and showing that to
/// somebody who pressed a button is telling them nothing they can act on.
///
/// Found by `--selftest` on 2026-08-10: the Monitor's very first call failed against the installed
/// `beta1.14`, which predates `npdev monitor`, and the message was the usage dump. The capability is
/// genuinely absent -- the honest report is which version is installed and what to do, not a stack
/// of choices.
fn version_too_old_message(stderr: &str, label: &str) -> Option<String> {
    if !stderr.contains("invalid choice") {
        return None;
    }
    let verb = label.split_whitespace().next().unwrap_or(label);
    if !stderr.contains(&format!("'{verb}'")) {
        return None;
    }
    Some(format!(
        "the installed NPDev version has no `npdev {verb}` command. This screen needs a newer one -- \
         install it on the Versions tab, then come back. (Nothing is broken: the feature simply does \
         not exist in the version currently selected.)"
    ))
}

pub(crate) fn parse_single_json(stdout: &[u8], stderr: &[u8], label: &str) -> Result<Value, String> {
    let text = String::from_utf8_lossy(stdout);
    let trimmed = text.trim();
    if trimmed.is_empty() {
        let err_text = String::from_utf8_lossy(stderr);
        let err_trimmed = err_text.trim();
        if let Some(message) = version_too_old_message(err_trimmed, label) {
            return Err(message);
        }
        return Err(if err_trimmed.is_empty() {
            format!("{label}: no output on stdout (and nothing on stderr either)")
        } else {
            format!("{label}: no output on stdout -- stderr: {err_trimmed}")
        });
    }
    serde_json::from_str(trimmed).map_err(|e| format!("{label}: could not parse JSON ({e}): {trimmed}"))
}

// ---------------------------------------------------------------------------------------------
// doctor
// ---------------------------------------------------------------------------------------------

/// `app_dir` is M15. Doctor's six database checks are app-scoped -- with no `--app`, doctor looks
/// for a `db.definition.json` in its own CWD, which for a Manager launched from a Start-menu
/// shortcut is never an app directory. So the Ready screen has been ABLE to render those six rows
/// since W5.3 and has never once had a database row to show: the renderer was wired, the argument
/// that produces the data was not.
pub async fn run_doctor(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        let scenario = current_fake_doctor_scenario();
        return serde_json::from_str(doctor_fixture_text(&scenario))
            .map_err(|e| format!("fixture {scenario} did not parse: {e}"));
    }
    let mut args: Vec<&str> = vec!["doctor", "--json"];
    if let Some(dir) = app_dir.filter(|d| !d.is_empty()) {
        args.push("--app");
        args.push(dir);
    }
    let output = build_command(python_exe, npdev_cli, &args, java_home, None)
        .output_recorded()
        .await
        .map_err(|e| format!("could not run doctor: {e}"))?;
    parse_single_json(&output.stdout, &output.stderr, "doctor")
}

const DB_PASSWORD_ENV: &str = "NPDEV_DB_PASSWORD";

/// The database password to hand over in the environment: a command line can be read by every program of this user.
/// An installed NPDev version from before the variable would ignore it, so that one still gets the flag.
fn db_password_env<'a>(npdev_cli: &Path, password: Option<&'a str>, args: &mut Vec<String>) -> Option<&'a str> {
    let password = password.filter(|p| !p.is_empty())?;
    if std::fs::read_to_string(npdev_cli).is_ok_and(|text| text.contains(DB_PASSWORD_ENV)) {
        return Some(password);
    }
    args.push("--db-password".into());
    args.push(password.into());
    None
}

#[cfg(test)]
mod db_password_env_tests {
    use super::db_password_env;

    #[test]
    fn the_password_is_on_the_command_line_only_for_a_cli_that_cannot_read_the_variable() {
        let dir = crate::guard::tests::scratch("db-password");
        let (new, old) = (dir.join("new.py"), dir.join("old.py"));
        std::fs::write(&new, "os.environ.get(\"NPDEV_DB_PASSWORD\")").unwrap();
        std::fs::write(&old, "args.db_password").unwrap();
        let mut args = Vec::new();
        assert_eq!(db_password_env(&new, Some("pw"), &mut args), Some("pw"));
        assert!(args.is_empty());
        assert_eq!(db_password_env(&new, Some(""), &mut args), None);
        assert!(args.is_empty());
        assert_eq!(db_password_env(&old, Some("pw"), &mut args), None);
        assert_eq!(args, ["--db-password", "pw"]);
        std::fs::remove_dir_all(&dir).unwrap();
    }
}

/// M13: the same five database checks, against a connection the user is still TYPING.
///
/// Deliberately `npdev db test-connection` rather than any logic here: the CLI shares one code path
/// with `doctor`'s database checks, so this button and the Ready screen cannot reach different
/// conclusions about the same database. A Rust reimplementation would be a second opinion, and the
/// point of the button is to be the SAME opinion, earlier.
#[allow(clippy::too_many_arguments)]
pub async fn run_db_test_connection(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    engine: &str,
    db_host: Option<&str>,
    db_port: Option<u16>,
    db_user: Option<&str>,
    db_password: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        // Port 59999 is the refused fixture purely so the failure screen is reachable in stub mode
        // with no broken machine to hand -- the same reason the doctor scenarios exist.
        let text = if db_port == Some(59999) {
            FIXTURE_DB_TEST_CONNECTION_REFUSED
        } else {
            FIXTURE_DB_TEST_CONNECTION_OK
        };
        return serde_json::from_str(text).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let mut args: Vec<String> = vec![
        "db".into(),
        "test-connection".into(),
        "--json".into(),
        "--engine".into(),
        engine.into(),
    ];
    // Same rule as run_init: forward only what the user actually typed, so the CLI's per-engine
    // defaults stay in charge. Probing a blank host would test something the app will never use.
    for (flag, value) in [("--db-host", db_host), ("--db-user", db_user)] {
        if let Some(value) = value.filter(|v| !v.is_empty()) {
            args.push(flag.into());
            args.push(value.into());
        }
    }
    let password_env = db_password_env(npdev_cli, db_password, &mut args);
    if let Some(port) = db_port.filter(|p| *p > 0) {
        args.push("--db-port".into());
        args.push(port.to_string());
    }
    let borrowed: Vec<&str> = args.iter().map(String::as_str).collect();
    let output = build_command(python_exe, npdev_cli, &borrowed, java_home, None)
        .envs(password_env.map(|p| (DB_PASSWORD_ENV, p)))
        .output_recorded()
        .await
        .map_err(|e| format!("could not test the connection: {e}"))?;
    // Exit 1 here means "the checks ran and some FAILED", which is a result to render, not an error
    // to raise. Only a total absence of output is a real failure -- parse_single_json says so.
    parse_single_json(&output.stdout, &output.stderr, "db test-connection")
}

/// RUN-37: database servers the user already runs (Docker containers and default-port listeners).
///
/// Read-only and password-free by construction in the CLI (`npdev db detect` never calls `docker
/// inspect`); this only relays its answer. Exit code is 0 even when Docker is unavailable -- that is
/// reported inside the result, so an empty list and "docker is not on PATH" stay distinguishable.
pub async fn run_db_detect(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_DB_DETECT).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let output = build_command(python_exe, npdev_cli, &["db", "detect", "--json"], java_home, None)
        .output_recorded()
        .await
        .map_err(|e| format!("could not look for databases: {e}"))?;
    parse_single_json(&output.stdout, &output.stderr, "db detect")
}

/// New-app, "create a database for me": `npdev db provision` -- a NEW Postgres/MySQL/SQL Server
/// container, published on 127.0.0.1 with a generated password, handed back for the app to adopt.
///
/// Unlike `run_db_detect` this changes the machine, so it is only ever called from a button the person
/// pressed. A refusal ("port in use", "Docker is not running") is NOT an `Err`: it arrives as the CLI's
/// own `{ok:false, error:{code,message,fix}}` object, because the card branches on `error.code` and an
/// `Err(String)` would flatten "Docker is down" and "image download failed" into one sentence.
/// The first run downloads the image (hundreds of MB), so there is deliberately no timeout here.
pub async fn run_db_provision(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    engine: &str,
    app_name: &str,
    port: Option<u16>,
    placement: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_DB_PROVISION).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let port_text = port.map(|p| p.to_string());
    let mut args: Vec<&str> =
        vec!["db", "provision", "--json", "--engine", engine, "--app-name", app_name, "--where", placement];
    if let Some(p) = port_text.as_deref() {
        args.push("--port");
        args.push(p);
    }
    let output = build_command(python_exe, npdev_cli, &args, java_home, None)
        .output_recorded()
        .await
        .map_err(|e| format!("could not create the database: {e}"))?;
    parse_single_json(&output.stdout, &output.stderr, "db provision")
}

/// `npdev db server start`: start NPDev's own (Docker-free) database servers that are not running.
pub async fn run_db_server_start(python_exe: &Path, npdev_cli: &Path, java_home: Option<&str>) -> Result<(), String> {
    let output = build_command(python_exe, npdev_cli, &["db", "server", "start", "--json"], java_home, None)
        .output_recorded()
        .await
        .map_err(|e| format!("could not start NPDev's database servers: {e}"))?;
    parse_single_json(&output.stdout, &output.stderr, "db server start").map(|_| ())
}

// ---------------------------------------------------------------------------------------------
// init
// ---------------------------------------------------------------------------------------------

/// The database choices, and the honest status of each, **read from the CLI**.
///
/// storage/FULL_SUPPORT_PLAN.md W5.3, requirement 1: the engine picker is "driven by the CLI's
/// engine list, not a hardcoded copy". A copy here would be free to drift the day an engine's status
/// changes -- and the status is the whole point, because BREAKING.md's "selectable but NOT
/// supported" must reach the user AT THE POINT OF CHOICE. A dropdown that silently offers MySQL is
/// the silent-answer defect in UI form.
pub async fn run_engines(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        // Missing until the Ready screen's engine panel made this load-bearing: stub mode showed an
        // empty engine dropdown and an error line, which reads as "this platform supports no
        // databases" -- the one claim the panel exists to disprove.
        return serde_json::from_str(FIXTURE_ENGINES).map_err(|e| format!("fixture engines did not parse: {e}"));
    }
    let output = build_command(python_exe, npdev_cli, &["engines", "--json"], java_home, None)
        .output_recorded()
        .await
        .map_err(|e| format!("could not list engines: {e}"))?;
    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr);
        return Err(format!("npdev engines failed: {stderr}"));
    }
    parse_single_json(&output.stdout, &output.stderr, "engines")
}

/// The samples `init --from` accepts, **read from the CLI** (`npdev init --list --json`), so the New-app
/// screen offers only the starters the NPDev in use actually has. An older NPDev without `--list` is an
/// `Err`, which the screen treats as "no starters" -- a blank app can always be created.
pub async fn run_init_list(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_INIT_LIST).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let output = build_command(python_exe, npdev_cli, &["init", "--list", "--json"], java_home, None)
        .output_recorded()
        .await
        .map_err(|e| format!("could not list the starters: {e}"))?;
    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr);
        return Err(format!("npdev init --list failed: {stderr}"));
    }
    parse_single_json(&output.stdout, &output.stderr, "init --list")
}

/// Scaffold an app. `engine` and the connection fields are optional so the no-engine call is
/// byte-identical to what it always was -- the CLI's own default is `h2local`, which is what this
/// used to produce implicitly.
#[allow(clippy::too_many_arguments)]
pub async fn run_init(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    target_dir: &str,
    engine: Option<&str>,
    db_host: Option<&str>,
    db_port: Option<u16>,
    db_user: Option<&str>,
    db_password: Option<&str>,
    externally_provisioned: bool,
    from_sample: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_INIT_RESULT).map_err(|e| e.to_string());
    }
    let mut args: Vec<String> = vec!["init".into(), target_dir.into(), "--json".into()];
    if let Some(value) = from_sample.filter(|v| !v.is_empty()) {
        args.push("--from".into());
        args.push(value.into());
    }
    if let Some(value) = engine {
        args.push("--engine".into());
        args.push(value.into());
    }
    // Each connection field is forwarded only when the user actually typed one, so the CLI's own
    // per-engine defaults stay in charge. Passing an empty --db-host would override a good default
    // with nothing, which is the shape of bug where a UI "helpfully" sends blanks.
    for (flag, value) in [("--db-host", db_host), ("--db-user", db_user)] {
        if let Some(value) = value.filter(|v| !v.is_empty()) {
            args.push(flag.into());
            args.push(value.into());
        }
    }
    let password_env = db_password_env(npdev_cli, db_password, &mut args);
    if let Some(port) = db_port.filter(|p| *p > 0) {
        args.push("--db-port".into());
        args.push(port.to_string());
    }
    // STOR-15. Unlike the connection fields above, this is NOT "forward only when the user typed
    // something": it is a store_true switch, so sending it means yes and omitting it means no --
    // both real answers. The CLI refuses it for embedded engines, which is why the checkbox lives
    // inside the connection group that appears only for engines that connect somewhere.
    if externally_provisioned {
        args.push("--externally-provisioned".into());
    }
    let borrowed: Vec<&str> = args.iter().map(String::as_str).collect();
    let output = build_command(python_exe, npdev_cli, &borrowed, java_home, None)
        .envs(password_env.map(|p| (DB_PASSWORD_ENV, p)))
        .output_recorded()
        .await
        .map_err(|e| format!("could not run init: {e}"))?;
    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr);
        return Err(format!("npdev init failed: {stderr}"));
    }
    parse_single_json(&output.stdout, &output.stderr, "init")
}

/// The stable text of the generator's warning that the app's extension Java runs here without an operating-system block
/// (B30). Twin of `ExtensionContainmentWarning.MARKER` in the generator; `npdev dev` turns it into an event itself.
const EXTENSION_JAVA_WARNING_MARKER: &str = "B30:extension_java_without_os_sandbox";

/// Generate an app's code from its model -- the step that WRITES the `_ops` toolbox.
/// `true` when the generator warned that the app has extension Java and this operating system does not block it.
///
/// Used by `--selftest` (not by a screen): the five database operations read
/// `_ops/resolved-db-plan.json`, which does not exist until an app has been generated, so a harness
/// that wants to drive the toolbox has to produce one first. Kept here rather than in selftest.rs so
/// it goes through `build_command` like every other invocation -- JAVA_HOME and NPDEV_BUILD_ROOT set
/// the same way, which is exactly the plumbing a hand-rolled `Command` in the test would get subtly
/// wrong.
pub async fn run_generate_app(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    model: &str,
    config: &str,
    output: &str,
) -> Result<bool, String> {
    let output_result = build_command(
        python_exe,
        npdev_cli,
        &["generate", "app", "--model", model, "--config", config, "--output", output],
        java_home,
        None,
    )
    .output_recorded()
    .await
    .map_err(|e| format!("could not run generate app: {e}"))?;
    if !output_result.status.success() {
        let stderr = String::from_utf8_lossy(&output_result.stderr);
        let stdout = String::from_utf8_lossy(&output_result.stdout);
        return Err(format!("npdev generate app failed: {}",
                           if stderr.trim().is_empty() { stdout.trim() } else { stderr.trim() }));
    }
    Ok(String::from_utf8_lossy(&output_result.stdout).contains(EXTENSION_JAVA_WARNING_MARKER))
}

/// Validate a candidate model.json against the real DSL validator (`npdev validate model`, which
/// itself wraps the `:NPDevContract:dsl:validateModel` Gradle task -- the exact structural +
/// semantic checks the generator runs, without generating).
///
/// A failed validation is a normal RESULT (the CLI exits 2 and still prints the typed
/// npdev-validation-report.v2 to stdout), not a transport error -- same non-zero-exit-is-a-result
/// handling as `run_db_operation` below, via the same `parse_single_json` helper.
pub async fn run_validate_model(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    model_path: &str,
) -> Result<Value, String> {
    let output = build_command(python_exe, npdev_cli, &["validate", "model", model_path], java_home, None)
        .output_recorded()
        .await
        .map_err(|e| format!("could not run validate model: {e}"))?;
    parse_single_json(&output.stdout, &output.stderr, "validate model")
}

/// M14: one of the five database operations, run through the CLI.
///
/// The Manager deliberately does NOT locate `_ops` or spawn PowerShell itself. Both would be a
/// second copy of a question the CLI already answers -- and "where does the build output live" is
/// the question eleven copies of got three different answers in one checkout (REG-144). The CLI
/// finds the generated script and runs it; this is a pipe.
pub async fn run_db_operation(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    operation: &str,
    confirm: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        return Ok(serde_json::json!({
            "schemaVersion": "npdev-cli-result.v1",
            "command": format!("db {operation}"),
            "ok": true,
            "exitCode": 0,
            "output": format!("STUB MODE -- `npdev db {operation}` was not run."),
        }));
    }
    let mut args: Vec<String> = vec!["db".into(), operation.into(), "--app".into(), app_dir.into(), "--json".into()];
    if let Some(token) = confirm.filter(|t| !t.is_empty()) {
        args.push("--confirm".into());
        args.push(token.into());
    }
    let borrowed: Vec<&str> = args.iter().map(String::as_str).collect();
    let output = build_command(python_exe, npdev_cli, &borrowed, java_home, None)
        .output_recorded()
        .await
        .map_err(|e| format!("could not run db {operation}: {e}"))?;
    // A non-zero exit is a RESULT here (the database is not running, the reset was refused), not a
    // transport failure -- the JSON carries `ok` and the script's own words. Only genuinely empty
    // output is an error, which parse_single_json reports with whatever stderr said.
    parse_single_json(&output.stdout, &output.stderr, &format!("db {operation}"))
}

// ---------------------------------------------------------------------------------------------
// relay -- "Use a browser AI": compose the one prompt any chat AI can answer, and check the answer
// the user brings back. The Manager is a pipe here: every decision (what the prompt says, what an
// answer means) is the CLI's, so a terminal and this window can never disagree about either.
// ---------------------------------------------------------------------------------------------

// Captured from the real CLI (`npdev ai relay prompt|ingest --json`) on 2026-11-09, session ZWW4 round 1.
const FIXTURE_RELAY_PROMPT: &str = include_str!("../fixtures/relay-prompt.json");
const FIXTURE_RELAY_INGEST_PARSED: &str = include_str!("../fixtures/relay-ingest-parsed.json");
const FIXTURE_RELAY_INGEST_TRUNCATED: &str = include_str!("../fixtures/relay-ingest-truncated.json");
// The session verbs, captured the same way on 2026-11-10 (a real create, then a real change applied with
// a backup and undone). Only the session code was relabelled to the prompt fixture's and the machine's
// own paths replaced by neutral ones. `relay start` answers with the same shape as `relay prompt`, so
// it serves FIXTURE_RELAY_PROMPT.
const FIXTURE_RELAY_INGEST_READY_CREATE: &str = include_str!("../fixtures/relay-ingest-ready-create.json");
const FIXTURE_RELAY_INGEST_READY_CHANGE: &str = include_str!("../fixtures/relay-ingest-ready-change.json");
const FIXTURE_RELAY_INGEST_READY_REMOVAL: &str = include_str!("../fixtures/relay-ingest-ready-removal.json");
// A rename (the data is kept): the confirm-box flow without the schema acknowledgment a removal needs (REG-320). Captured
// from the real engine on 2026-11-10 in a scratch session; the code is rewritten to the captured session's and the
// validator report names a neutral path.
const FIXTURE_RELAY_INGEST_READY_RENAME: &str = include_str!("../fixtures/relay-ingest-ready-rename.json");
const FIXTURE_RELAY_INGEST_NEEDS_FIX: &str = include_str!("../fixtures/relay-ingest-needs-fix.json");
const FIXTURE_RELAY_STATUS: &str = include_str!("../fixtures/relay-status.json");
const FIXTURE_RELAY_LIST: &str = include_str!("../fixtures/relay-list.json");
const FIXTURE_RELAY_APPLY: &str = include_str!("../fixtures/relay-apply.json");
const FIXTURE_RELAY_UNDO: &str = include_str!("../fixtures/relay-undo.json");
const FIXTURE_RELAY_ABORT: &str = include_str!("../fixtures/relay-abort.json");
// Choosing the chat AI (F3 T3.5), captured from the real CLI on 2026-11-10 with a scratch session; the code and sizes are
// rewritten to those of FIXTURE_RELAY_PROMPT and the file path is neutral. `chosen` is a prompt that fits ChatGPT's paste
// limit, `chosen-big` the same prompt against Google AI Mode's (8000), so it must go as a file.
const FIXTURE_RELAY_TARGETS: &str = include_str!("../fixtures/relay-targets.json");
const FIXTURE_RELAY_TARGET_CHOSEN: &str = include_str!("../fixtures/relay-target-chosen.json");
const FIXTURE_RELAY_TARGET_CHOSEN_BIG: &str = include_str!("../fixtures/relay-target-chosen-big.json");
const FIXTURE_RELAY_ATTACHMENT: &str = include_str!("../fixtures/relay-attachment.json");

/// A scratch text file that deletes itself when it goes out of scope, on every path out of the caller
/// (an early `?` included). The ask, the app's model and a pasted answer are handed to the CLI this
/// way and never on its command line: an argv is visible in every process listing, and the Manager's
/// own run record (runs.rs) keeps it. The file is created exclusively (no following a planted link)
/// and, on Unix, readable by its owner only.
struct TempTextFile {
    path: PathBuf,
}

impl TempTextFile {
    fn create(label: &str, text: &str) -> Result<Self, String> {
        use std::io::Write;
        use std::sync::atomic::{AtomicU64, Ordering};
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let path = std::env::temp_dir().join(format!(
            "npdev-relay-{label}-{}-{nanos}-{}.txt",
            std::process::id(),
            COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        let mut options = std::fs::OpenOptions::new();
        options.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        let mut file = options
            .open(&path)
            .map_err(|e| format!("could not write a temporary file for the AI relay: {e}"))?;
        // From here on the guard exists, so a failed write still removes the file.
        let guard = Self { path };
        file.write_all(text.as_bytes())
            .map_err(|e| format!("could not write a temporary file for the AI relay: {e}"))?;
        Ok(guard)
    }

    fn path_text(&self) -> String {
        self.path.to_string_lossy().to_string()
    }
}

impl Drop for TempTextFile {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.path);
    }
}

/// The Manager's language id (`en`, `pt`, `pt-BR` ...) -> the name the prompt composer tells the AI to
/// answer in. Kept here so no screen carries these words; anything not Portuguese is English.
pub fn relay_language_name(manager_language: &str) -> &'static str {
    let id = manager_language.trim().to_ascii_lowercase();
    match id.split(['-', '_']).next().unwrap_or("") {
        "pt" => "Portuguese (Brazil)",
        _ => "English",
    }
}

/// `npdev ai relay prompt` -- the text to paste into a chat AI, plus the session code and round that the
/// answer will carry back. `intent` is `create`, `change` (needs `model_text`) or `fix`. A refusal by the
/// CLI (exit 2, `{"ok": false, "error": ...}`) is a RESULT like any other, not a transport error.
pub async fn run_relay_prompt(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    intent: &str,
    ask: &str,
    model_text: Option<&str>,
    language: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_RELAY_PROMPT).map_err(|e| format!("fixture relay-prompt did not parse: {e}"));
    }
    if !matches!(intent, "create" | "change" | "fix") {
        return Err(format!("not a relay intent: '{intent}'"));
    }
    // The value goes after `--language` as its own argument, so only a leading dash could be misread.
    if language.is_empty() || language.starts_with('-') || language.len() > 64 {
        return Err("the language for the AI is not valid".to_string());
    }
    let ask_file = TempTextFile::create("ask", ask)?;
    let model_file = match model_text {
        Some(text) => Some(TempTextFile::create("model", text)?),
        None => None,
    };
    let ask_path = ask_file.path_text();
    let model_path = model_file.as_ref().map(TempTextFile::path_text);
    let mut args: Vec<&str> = vec!["ai", "relay", "prompt", "--intent", intent, "--ask-file", ask_path.as_str()];
    if let Some(path) = model_path.as_deref() {
        args.push("--model-file");
        args.push(path);
    }
    args.extend(["--language", language, "--json"]);
    let mut command = build_command(python_exe, npdev_cli, &args, java_home, None);
    // The ask, the model and the prompt are not ASCII; a Windows pipe would otherwise carry them in the
    // console code page and the Manager reads this output as UTF-8.
    command.env("PYTHONUTF8", "1");
    let output = command
        .output_recorded()
        .await
        .map_err(|e| format!("could not run relay prompt: {e}"))?;
    parse_single_json(&output.stdout, &output.stderr, "relay prompt")
}

/// `npdev ai relay ingest` -- classify what the user copied back from the chat AI. Every outcome
/// (including "this is not an answer") arrives as a normal result with exit 0; only a missing or
/// unreadable output is an error.
pub async fn run_relay_ingest_text(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    text: &str,
    code: &str,
    round: Option<u32>,
    source: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        return relay_fixture(relay_ingest_stub(text), "relay-ingest");
    }
    if code.is_empty() || code.len() > 16 || !code.chars().all(|c| c.is_ascii_alphanumeric()) {
        return Err("the session code is not valid".to_string());
    }
    if let Some(s) = source {
        check_relay_token("how the answer arrived", s)?;
    }
    let text_file = TempTextFile::create("answer", text)?;
    let text_path = text_file.path_text();
    let round_text = round.map(|r| r.to_string());
    let mut args: Vec<&str> = vec!["ai", "relay", "ingest", "--text-file", text_path.as_str(), "--code", code];
    if let Some(r) = round_text.as_deref() {
        args.push("--round");
        args.push(r);
    }
    if let Some(s) = source {
        args.push("--source");
        args.push(s);
    }
    args.push("--json");
    let mut command = build_command(python_exe, npdev_cli, &args, java_home, None);
    command.env("PYTHONUTF8", "1");
    let output = command
        .output_recorded()
        .await
        .map_err(|e| format!("could not run relay ingest: {e}"))?;
    parse_single_json(&output.stdout, &output.stderr, "relay ingest")
}

fn relay_fixture(text: &str, name: &str) -> Result<Value, String> {
    serde_json::from_str(text).map_err(|e| format!("fixture {name} did not parse: {e}"))
}

/// Stub mode's answer to a pasted text or a dropped file name (like `db`'s STUB MODE): a marker in it picks
/// which REAL capture comes back, so a person or a render check can walk every outcome without an AI. No
/// marker is the clean text-only answer. Every one of these was captured from the real CLI.
fn relay_ingest_stub(marker_text: &str) -> &'static str {
    const MARKERS: [(&str, &str); 6] = [
        ("STUB-TRUNCATED", FIXTURE_RELAY_INGEST_TRUNCATED),
        ("STUB-NEEDS-FIX", FIXTURE_RELAY_INGEST_NEEDS_FIX),
        ("STUB-REMOVAL", FIXTURE_RELAY_INGEST_READY_REMOVAL),
        ("STUB-RENAME", FIXTURE_RELAY_INGEST_READY_RENAME),
        ("STUB-CREATE", FIXTURE_RELAY_INGEST_READY_CREATE),
        ("STUB-READY", FIXTURE_RELAY_INGEST_READY_CHANGE),
    ];
    MARKERS.iter().find(|(m, _)| marker_text.contains(m)).map(|(_, f)| *f).unwrap_or(FIXTURE_RELAY_INGEST_PARSED)
}

/// A session code is what `relay start|prompt` printed: letters and digits, nothing else.
pub(crate) fn check_relay_code(code: &str) -> Result<(), String> {
    if code.is_empty() || code.len() > 16 || !code.chars().all(|c| c.is_ascii_alphanumeric()) {
        return Err("the session code is not valid".to_string());
    }
    Ok(())
}

/// A short name that follows a flag as its own argument (a chat AI, a way an answer arrived, a preview
/// warning's code). Only its SHAPE is checked here; which names exist is the CLI's decision.
fn check_relay_token(what: &str, value: &str) -> Result<(), String> {
    let shape_ok = !value.is_empty()
        && value.len() <= 64
        && !value.starts_with('-')
        && value.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_');
    if shape_ok { Ok(()) } else { Err(format!("{what} is not valid")) }
}

/// A preview warning's code, as the CLI printed it -- `REMOVAL:field:Customer.lastName` -- handed back with
/// the owner's yes. Names are the app's own, so letters of any language are fine; nothing that could be read
/// as a flag or split an argument is.
fn check_relay_warning_code(value: &str) -> Result<(), String> {
    let shape_ok = !value.is_empty()
        && value.chars().count() <= 200
        && !value.starts_with('-')
        // `>` is in every RENAME code (`RENAME:field:Customer.firstName>givenName`); the CLI is run directly, never through a shell.
        && value.chars().all(|c| c.is_alphanumeric() || matches!(c, '_' | '-' | ':' | '.' | '>'));
    if shape_ok { Ok(()) } else { Err("a warning code is not valid".to_string()) }
}

/// The folder name of a NEW app: it is joined to a parent folder by the CLI, so it must be one plain name --
/// no separator, no `..`, no drive, no leading dot or dash.
fn check_relay_app_name(value: &str) -> Result<(), String> {
    let shape_ok = !value.is_empty()
        && value.chars().count() <= 60
        && !value.starts_with(['-', '.'])
        && value.chars().all(|c| c.is_alphanumeric() || matches!(c, '_' | '-'));
    if shape_ok { Ok(()) } else { Err("the new app's name is not valid".to_string()) }
}

/// Free text or a path that follows a flag as its own argument. A leading dash would be read as the
/// next flag, a NUL cannot be on a command line; anything else is the CLI's to judge.
fn check_relay_value(what: &str, value: &str) -> Result<(), String> {
    if value.is_empty() || value.len() > 4096 || value.starts_with('-') || value.contains('\0') {
        return Err(format!("{what} is not valid"));
    }
    Ok(())
}

/// Runs one `npdev ai relay <verb> ... --json` and reads its single JSON answer. A refusal by the CLI
/// (`{"ok": false, "error": ...}`, exit 0 or 2) is a RESULT the screen words, not a transport error.
async fn run_relay_json(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    args: &[&str],
    what: &str,
) -> Result<Value, String> {
    let mut command = build_command(python_exe, npdev_cli, args, java_home, None);
    // Answers carry the user's own words and app; a Windows pipe would otherwise use the console code page.
    command.env("PYTHONUTF8", "1");
    let output = command
        .output_recorded()
        .await
        .map_err(|e| format!("could not run relay {what}: {e}"))?;
    parse_single_json(&output.stdout, &output.stderr, &format!("relay {what}"))
}

/// `npdev ai relay start` -- open a session: remembers the ask (and, for a change or fix, which app), and
/// composes the first prompt. Same answer shape as `run_relay_prompt` (code, round, prompt) plus the
/// session now exists, so `status`, `list`, `apply`, `undo` and `abort` can follow it. The ask and the
/// error text travel in temporary files; the app folder and the names are plain arguments.
pub async fn run_relay_start(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    intent: &str,
    ask: &str,
    app_dir: Option<&str>,
    new_app_name: Option<&str>,
    target: Option<&str>,
    language: &str,
    interview: bool,
    errors_text: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        return relay_fixture(FIXTURE_RELAY_PROMPT, "relay-prompt");
    }
    if !matches!(intent, "create" | "change" | "fix") {
        return Err(format!("not a relay intent: '{intent}'"));
    }
    check_relay_value("the language for the AI", language)?;
    if language.len() > 64 {
        return Err("the language for the AI is not valid".to_string());
    }
    if let Some(dir) = app_dir {
        check_relay_value("the app folder", dir)?;
    }
    if let Some(name) = new_app_name {
        check_relay_app_name(name)?;
    }
    if let Some(t) = target {
        check_relay_token("the chat AI", t)?;
    }
    let ask_file = TempTextFile::create("ask", ask)?;
    let errors_file = match errors_text {
        Some(text) => Some(TempTextFile::create("errors", text)?),
        None => None,
    };
    let ask_path = ask_file.path_text();
    let errors_path = errors_file.as_ref().map(TempTextFile::path_text);
    let mut args: Vec<&str> = vec!["ai", "relay", "start", "--intent", intent, "--ask-file", ask_path.as_str()];
    if let Some(dir) = app_dir {
        args.extend(["--app-dir", dir]);
    }
    if let Some(name) = new_app_name {
        args.extend(["--new-app-name", name]);
    }
    if let Some(t) = target {
        args.extend(["--target", t]);
    }
    // A change or a fix to an existing app may also carry a look, pages, menu and sample data (phase f4); a new app stays on the base phase.
    if matches!(intent, "change" | "fix") {
        args.extend(["--phase", "f4"]);
    }
    if interview {
        args.push("--interview");
    }
    if let Some(path) = errors_path.as_deref() {
        args.extend(["--errors-file", path]);
    }
    args.extend(["--language", language, "--json"]);
    run_relay_json(python_exe, npdev_cli, java_home, &args, "start").await
}

/// `npdev ai relay start --intent pack` -- a conversation that writes a reusable PART (a pack). `pack_id` is the
/// part's folder name (the AI never chooses it); `from_pack` is the existing part's pack.json when this is a NEW
/// VERSION of it. Same answer shape as `run_relay_start`.
pub async fn run_relay_start_pack(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    ask: &str,
    pack_id: &str,
    from_pack: Option<&str>,
    target: Option<&str>,
    language: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return relay_fixture(FIXTURE_RELAY_PROMPT, "relay-prompt");
    }
    check_relay_pack_id(pack_id)?;
    check_relay_value("the language for the AI", language)?;
    if language.len() > 64 {
        return Err("the language for the AI is not valid".to_string());
    }
    if let Some(path) = from_pack {
        check_relay_value("the part to start from", path)?;
    }
    if let Some(t) = target {
        check_relay_token("the chat AI", t)?;
    }
    let ask_file = TempTextFile::create("ask", ask)?;
    let ask_path = ask_file.path_text();
    let mut args: Vec<&str> = vec!["ai", "relay", "start", "--intent", "pack", "--ask-file", ask_path.as_str(), "--pack-id", pack_id];
    if let Some(path) = from_pack {
        args.extend(["--from-pack", path]);
    }
    if let Some(t) = target {
        args.extend(["--target", t]);
    }
    args.extend(["--language", language, "--json"]);
    run_relay_json(python_exe, npdev_cli, java_home, &args, "start").await
}

/// `npdev pack push` -- a part from "My parts" into the person's clone of the PUBLIC catalog. `confirm_public` is
/// `<id>@<version>` and is the ONLY thing that makes the CLI push anything; `dry_run` checks and shows what would
/// become public and touches nothing. The CLI decides every outcome; this only carries the words.
pub async fn run_pack_push(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    pack_dir: &str,
    npr_checkout: &str,
    dry_run: bool,
    confirm_public: Option<&str>,
    language: &str,
) -> Result<Value, String> {
    check_relay_value("the part's folder", pack_dir)?;
    check_relay_value("the catalog folder", npr_checkout)?;
    if let Some(confirm) = confirm_public {
        check_pack_confirmation(confirm)?;
    }
    let mut args: Vec<&str> = vec!["pack", "push", "--pack-dir", pack_dir, "--npr-checkout", npr_checkout];
    if dry_run {
        args.push("--dry-run");
    }
    if let Some(confirm) = confirm_public {
        args.extend(["--confirm-public", confirm]);
    }
    args.extend(["--language", language, "--json"]);
    run_relay_json(python_exe, npdev_cli, java_home, &args, "pack push").await
}

/// `<id>@<version>`: a part's name, an `@`, three numbers. Nothing else can ride on the command line as a confirmation.
fn check_pack_confirmation(value: &str) -> Result<(), String> {
    let Some((id, version)) = value.split_once('@') else {
        return Err("the confirmation is not valid".to_string());
    };
    check_relay_pack_id(id)?;
    let parts: Vec<&str> = version.split('.').collect();
    let numbers_ok = parts.len() == 3 && parts.iter().all(|p| !p.is_empty() && p.len() <= 9 && p.chars().all(|c| c.is_ascii_digit()));
    if numbers_ok { Ok(()) } else { Err("the confirmation is not valid".to_string()) }
}

/// A part's id: what the CLI accepts (lowercase letters, digits, `-` and `_`, starting with a letter). Checked here
/// as well because it becomes a folder name and a command-line argument.
fn check_relay_pack_id(value: &str) -> Result<(), String> {
    let mut chars = value.chars();
    let shape_ok = value.len() <= 60
        && chars.next().is_some_and(|c| c.is_ascii_lowercase())
        && chars.all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-' || c == '_');
    if shape_ok { Ok(()) } else { Err("the part's name is not valid".to_string()) }
}

/// `npdev ai relay ingest --file` -- the file(s) an AI made (`.json`, `.txt`, `.md` or `.zip`) and the
/// user dropped, picked, or that the Manager found in Downloads. Same answer as `run_relay_ingest_text`.
/// `source` says how it arrived (`drop`, `file-picker`, `downloads-watch`).
pub async fn run_relay_ingest_file(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    files: &[String],
    code: &str,
    round: Option<u32>,
    source: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        return relay_fixture(relay_ingest_stub(&files.join("\n")), "relay-ingest");
    }
    check_relay_code(code)?;
    if files.is_empty() || files.len() > 16 {
        return Err("choose between one and sixteen files".to_string());
    }
    for file in files {
        check_relay_value("a file path", file)?;
    }
    if let Some(s) = source {
        check_relay_token("how the answer arrived", s)?;
    }
    let round_text = round.map(|r| r.to_string());
    let mut args: Vec<&str> = vec!["ai", "relay", "ingest", "--code", code];
    for file in files {
        args.extend(["--file", file.as_str()]);
    }
    if let Some(r) = round_text.as_deref() {
        args.extend(["--round", r]);
    }
    if let Some(s) = source {
        args.extend(["--source", s]);
    }
    args.push("--json");
    run_relay_json(python_exe, npdev_cli, java_home, &args, "ingest").await
}

/// `npdev ai relay status` -- one session's state, rounds and last result.
pub async fn run_relay_status(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    code: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return relay_fixture(FIXTURE_RELAY_STATUS, "relay-status");
    }
    check_relay_code(code)?;
    run_relay_json(python_exe, npdev_cli, java_home, &["ai", "relay", "status", "--code", code, "--json"], "status").await
}

/// `npdev ai relay prompt --code X` -- the text a conversation already composed (the latest round, or `round`),
/// so a person who closed the window mid-conversation can copy it again. Nothing is composed or saved.
pub async fn run_relay_stored_prompt(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    code: &str,
    round: Option<u32>,
) -> Result<Value, String> {
    if fake_mode() {
        return relay_fixture(FIXTURE_RELAY_PROMPT, "relay-prompt");
    }
    check_relay_code(code)?;
    let round_text = round.map(|r| r.to_string());
    let mut args: Vec<&str> = vec!["ai", "relay", "prompt", "--code", code];
    if let Some(r) = round_text.as_deref() {
        args.extend(["--round", r]);
    }
    args.push("--json");
    run_relay_json(python_exe, npdev_cli, java_home, &args, "prompt").await
}

/// `npdev ai relay list` -- the sessions still open, so a window closed mid-conversation can pick one up.
pub async fn run_relay_list(python_exe: &Path, npdev_cli: &Path, java_home: Option<&str>) -> Result<Value, String> {
    if fake_mode() {
        return relay_fixture(FIXTURE_RELAY_LIST, "relay-list");
    }
    run_relay_json(python_exe, npdev_cli, java_home, &["ai", "relay", "list", "--json"], "list").await
}

/// `npdev ai relay apply` -- writes a READY answer: a create makes the app under `parent_dir`, a change
/// replaces the model after a backup. `confirmed` is the owner's yes to each preview warning that asked
/// for one (the CLI refuses with `confirmation-required` and names the missing ones, nothing written).
pub async fn run_relay_apply(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    code: &str,
    round: Option<u32>,
    confirmed: &[String],
    parent_dir: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        return relay_fixture(FIXTURE_RELAY_APPLY, "relay-apply");
    }
    check_relay_code(code)?;
    for warning in confirmed {
        check_relay_warning_code(warning)?;
    }
    if let Some(dir) = parent_dir {
        check_relay_value("the folder for the new app", dir)?;
    }
    let round_text = round.map(|r| r.to_string());
    let mut args: Vec<&str> = vec!["ai", "relay", "apply", "--code", code];
    if let Some(r) = round_text.as_deref() {
        args.extend(["--round", r]);
    }
    for warning in confirmed {
        args.extend(["--confirm-warning", warning.as_str()]);
    }
    if let Some(dir) = parent_dir {
        args.extend(["--parent-dir", dir]);
    }
    args.push("--json");
    run_relay_json(python_exe, npdev_cli, java_home, &args, "apply").await
}

/// `npdev ai relay undo` -- puts the app's model back byte for byte from the backup `apply` made.
/// Refuses when the app changed since (the owner's later edits are not overwritten) unless `force`.
pub async fn run_relay_undo(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    code: &str,
    force: bool,
) -> Result<Value, String> {
    if fake_mode() {
        return relay_fixture(FIXTURE_RELAY_UNDO, "relay-undo");
    }
    check_relay_code(code)?;
    let mut args: Vec<&str> = vec!["ai", "relay", "undo", "--code", code];
    if force {
        args.push("--force");
    }
    args.push("--json");
    run_relay_json(python_exe, npdev_cli, java_home, &args, "undo").await
}

/// The shape of one file name taken from an app's `browser-ai-code.json` (`web/hello.js`, `extensions/Greeter.java`):
/// relative, no empty / `.` / `..` part, only letters, digits and `_ - . /`, and never a flag. The Tauri command also
/// requires the name to be IN the record; this keeps the argument harmless on its own.
pub(crate) fn check_relay_code_path(path: &str) -> Result<(), String> {
    let shape_ok = !path.is_empty()
        && path.len() <= 200
        && !path.starts_with('/')
        && !path.starts_with('-')
        && !path.split('/').any(|part| part.is_empty() || part == "." || part == "..")
        && path.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '/' | '_' | '-' | '.'));
    if shape_ok { Ok(()) } else { Err("that file name is not valid".to_string()) }
}

/// `npdev ai relay remove-code --app <model folder> --path <file>` -- take ONE file a browser AI added (with its
/// record and, for a Java class, its manifest entry) out of an app (REG-354 / REG-355).
pub async fn run_relay_remove_code(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    model_dir: &str,
    path: &str,
) -> Result<Value, String> {
    check_relay_code_path(path)?;
    if model_dir.is_empty() || model_dir.contains('\0') || model_dir.starts_with('-') {
        return Err("the app's folder is not valid".to_string());
    }
    if fake_mode() {
        return Ok(serde_json::json!({ "ok": true, "removed": [path], "missing": [], "kept": [] }));
    }
    let args: Vec<&str> = vec!["ai", "relay", "remove-code", "--app", model_dir, "--path", path, "--json"];
    run_relay_json(python_exe, npdev_cli, java_home, &args, "remove-code").await
}

/// REG-321: the removals the owner ticked, as the `--ack-items` list the upgrade itemizes its acknowledgment by.
/// A preview warning's code is `REMOVAL:concept:Customer` or `REMOVAL:field:Customer.lastName`; any other code
/// (a rename, a settings change) is not a removal and is left out. The names are the CLI's own, copied, never made up.
pub fn removal_items_from_codes(confirmed: &[String]) -> Vec<String> {
    confirmed
        .iter()
        .filter_map(|code| {
            code.strip_prefix("REMOVAL:concept:").or_else(|| code.strip_prefix("REMOVAL:field:")).map(str::to_string)
        })
        .filter(|item| !item.is_empty())
        .collect()
}

/// `npdev upgrade --app <dir> --stop --allow-destructive --ack-items <items>` -- the guarded in-place upgrade of one
/// generated app (backup, validate, regenerate, build, impact check, boot, health, automatic rollback), told which
/// removals the owner ticked. It never runs without at least one item: an empty list would be a blanket yes.
/// The answer is `{ok, outcome: UPGRADED | REFUSED | ROLLED_BACK | ROLLBACK_FAILED, phase, backupDir, diagnostics, ...}`;
/// a refusal is a RESULT the screen words, not a transport error.
pub async fn run_upgrade_app(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    model_path: Option<&str>,
    ack_items: &[String],
) -> Result<Value, String> {
    if fake_mode() {
        return Ok(serde_json::json!({"ok": true, "outcome": "UPGRADED", "phase": "READY", "diagnostics": []}));
    }
    check_relay_value("the app folder", app_dir)?;
    if ack_items.is_empty() {
        return Err("no removal was confirmed, so the upgrade would drop data nobody agreed to".to_string());
    }
    for item in ack_items {
        check_relay_warning_code(item)?;
    }
    let joined = ack_items.join(",");
    let mut args: Vec<&str> = vec!["upgrade", "--app", app_dir, "--stop", "--allow-destructive", "--ack-items", joined.as_str()];
    if let Some(model) = model_path {
        check_relay_value("the model file", model)?;
        args.extend(["--model", model]);
    }
    args.push("--json");
    run_relay_json(python_exe, npdev_cli, java_home, &args, "upgrade").await
}

/// `npdev ai relay targets` -- the chat AIs this NPDev knows: where to open each and how much text it takes pasted.
/// The addresses come from the CLI's own list and nowhere else (never from an AI's answer).
pub async fn run_relay_targets(python_exe: &Path, npdev_cli: &Path, java_home: Option<&str>) -> Result<Value, String> {
    if fake_mode() {
        return relay_fixture(FIXTURE_RELAY_TARGETS, "relay-targets");
    }
    run_relay_json(python_exe, npdev_cli, java_home, &["ai", "relay", "targets", "--json"], "targets").await
}

/// `npdev ai relay target` -- the person picked a chat AI: it is remembered on the conversation, and the answer says
/// whether the latest prompt goes into that chat as a plain paste (`fits`) or should be offered as a file to attach.
pub async fn run_relay_choose_target(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    code: &str,
    target: &str,
) -> Result<Value, String> {
    if fake_mode() {
        let text = if target == "google-ai-mode" { FIXTURE_RELAY_TARGET_CHOSEN_BIG } else { FIXTURE_RELAY_TARGET_CHOSEN };
        return relay_fixture(text, "relay-target");
    }
    check_relay_code(code)?;
    check_relay_token("the AI", target)?;
    run_relay_json(
        python_exe,
        npdev_cli,
        java_home,
        &["ai", "relay", "target", "--code", code, "--target", target, "--json"],
        "target",
    )
    .await
}

/// `npdev ai relay prompt --as attachment` -- the latest prompt written to a file in the conversation's own folder
/// (never in Downloads, where the Downloads watcher would read it back), plus the one line to write in the chat beside it.
pub async fn run_relay_prompt_attachment(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    code: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return relay_fixture(FIXTURE_RELAY_ATTACHMENT, "relay-attachment");
    }
    check_relay_code(code)?;
    run_relay_json(
        python_exe,
        npdev_cli,
        java_home,
        &["ai", "relay", "prompt", "--code", code, "--as", "attachment", "--json"],
        "attachment",
    )
    .await
}

/// `npdev ai relay abort` -- gives up on a session: it is marked abandoned and no longer listed as open.
pub async fn run_relay_abort(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    code: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return relay_fixture(FIXTURE_RELAY_ABORT, "relay-abort");
    }
    check_relay_code(code)?;
    run_relay_json(python_exe, npdev_cli, java_home, &["ai", "relay", "abort", "--code", code, "--json"], "abort").await
}

// ---------------------------------------------------------------------------------------------
// setup / dev -- both stream JSON Lines; each parsed line is emitted as a Tauri event so the UI
// can update a progress bar / log view live instead of freezing until the whole thing finishes.
// ---------------------------------------------------------------------------------------------

/// `dev` boots a real app as a grandchild process (`npdev dev` spawns the JVM itself) -- on both
/// Windows and Unix, killing just the tracked `Child` (the `python npdev_cli.py dev` process)
/// leaves that JVM running as an orphan, still bound to the port. Confirmed live: killing the
/// tracked process directly left the booted app fully reachable. `job` (Windows) / process-group
/// membership (Unix) is what lets `stop_dev` actually take the whole tree down together.
pub struct RunningProcess {
    pub child: Child,
    #[cfg(windows)]
    pub job: Option<win32job::Job>,
}

/// Is `key` held by a process that is still running? One that has exited since (the app crashed, or refused to
/// boot -- the schema guard does, on purpose, for a destructive change) is forgotten here, because a stale entry
/// answered every later start with "already running from this window" while nothing was running. A process whose
/// state cannot be read counts as alive: a hiccup must not drop a live app from the table.
pub fn holds_live_process(running: &mut std::collections::HashMap<String, RunningProcess>, key: &str) -> bool {
    match running.remove(key) {
        None => false,
        Some(mut proc) => {
            let alive = proc.child.try_wait().ok().flatten().is_none();
            if alive {
                running.insert(key.to_string(), proc);
            }
            alive
        }
    }
}

#[cfg(windows)]
fn assign_to_new_job(child: &Child) -> Option<win32job::Job> {
    let job = win32job::Job::create().ok()?;
    let mut info = job.query_extended_limit_info().ok()?;
    info.limit_kill_on_job_close();
    job.set_extended_limit_info(&info).ok()?;
    job.assign_process(child.raw_handle()? as isize).ok()?;
    Some(job)
}

async fn stream_fixture_lines(app: &AppHandle, event_name: &str, fixture: &str) {
    for line in fixture.lines() {
        let line = line.trim();
        if line.is_empty() {
            continue;
        }
        if let Ok(value) = serde_json::from_str::<Value>(line) {
            let _ = app.emit(event_name, value);
            // Stub mode should still feel like real progress, not an instant dump.
            tokio::time::sleep(std::time::Duration::from_millis(150)).await;
        }
    }
}

pub async fn run_setup_streaming(app: AppHandle, python_exe: PathBuf, npdev_cli: PathBuf, java_home: Option<String>) -> Result<Value, String> {
    if fake_mode() {
        stream_fixture_lines(&app, "setup-event", FIXTURE_SETUP_EVENTS).await;
        let last_line = FIXTURE_SETUP_EVENTS.lines().rev().find(|l| !l.trim().is_empty()).unwrap_or("{}");
        return serde_json::from_str(last_line).map_err(|e| e.to_string());
    }
    let narration_app = app.clone();
    run_setup_streaming_with(
        python_exe,
        npdev_cli,
        java_home,
        move |value| {
            let _ = app.emit("setup-event", value.clone());
        },
        move |line| {
            let _ = narration_app.emit("setup-narration", line.to_string());
        },
    )
    .await
}

/// The real (never-fake-mode) body of `run_setup_streaming`, decoupled from `AppHandle` so
/// `--selftest` (I1, CLOSEOUT_PLAN.md) can drive the exact same `npdev setup` invocation with no
/// window -- staging the runtimehost jars + AI knowledge index is a precondition for `doctor` to
/// report all checks passing, the same as it is for a real user via the Ready screen's Setup step.
pub async fn run_setup_streaming_with(
    python_exe: PathBuf,
    npdev_cli: PathBuf,
    java_home: Option<String>,
    mut on_event: impl FnMut(&Value) + Send + 'static,
    mut on_narration: impl FnMut(&str) + Send + 'static,
) -> Result<Value, String> {
    let mut cmd = build_command(&python_exe, &npdev_cli, &["setup", "--json"], java_home.as_deref(), None);
    // SUP-2: the tail of setup's output is what a "Get help with this error" report quotes -- the
    // Gradle line that broke is on stderr, long before the exit code says anything useful.
    crate::runs::note_command(
        vec![python_exe.to_string_lossy().to_string(), npdev_cli.to_string_lossy().to_string(), "setup".into(), "--json".into()],
        None,
    );
    let sink = crate::runs::sink();
    let mut child = cmd.spawn().map_err(|e| format!("could not start setup: {e}"))?;
    let stdout = child.stdout.take().ok_or("setup: no stdout pipe")?;
    let stderr = child.stderr.take().ok_or("setup: no stderr pipe")?;
    let mut reader = BufReader::new(stdout).lines();

    // Narration (the human-readable "npdev setup: [1/3] ..." lines, and Gradle's own re-narrated
    // output) goes to the child's stderr in --json mode. It is the ONLY sign of life during the
    // ~10-minute local jar build -- stdout says "jars started" and then nothing until "done" -- so
    // it is forwarded, not just drained. Drained concurrently either way: on Windows an anonymous
    // pipe has a small OS buffer, and a child that fills it while nobody reads blocks on the WRITE
    // and never reaches its next stdout line either.
    let mut stderr_reader = BufReader::new(stderr).lines();
    tokio::spawn(async move {
        while let Ok(Some(line)) = stderr_reader.next_line().await {
            if !line.trim().is_empty() {
                sink.stderr(&line);
                on_narration(&line);
            }
        }
    });

    let mut last: Option<Value> = None;
    while let Some(line) = reader.next_line().await.map_err(|e| e.to_string())? {
        let line = line.trim();
        if line.is_empty() {
            continue;
        }
        sink.stdout(line);
        if let Ok(value) = serde_json::from_str::<Value>(line) {
            on_event(&value);
            last = Some(value);
        }
    }
    let status = child.wait().await.map_err(|e| e.to_string())?;
    sink.exit(status.code());
    match last {
        Some(value) if status.success() => Ok(value),
        Some(value) => Err(format!(
            "setup exited with {status}: {}",
            value.get("ok").map(|v| v.to_string()).unwrap_or_default()
        )),
        None => Err(format!("setup produced no JSON output (exit {status})")),
    }
}

/// How many of the last lines `npdev dev` printed for a person go with a failure event.
const WHY_LINES: usize = 40;

/// Keeps one stderr line for the window's log: without these, "the log says why" pointed at a log that did not.
/// Lines that carry the app's key never go on screen, and the rest is redacted like a help report.
fn keep_why(tail: &mut VecDeque<String>, line: &str) {
    if line.trim().is_empty() || line.contains("npdev-key=") || line.to_ascii_lowercase().contains("x-api-key") {
        return;
    }
    if tail.len() == WHY_LINES {
        tail.pop_front();
    }
    tail.push_back(crate::redact::redact(line, &[]).0);
}

fn tells_a_failure(event: &Value) -> bool {
    match event["kind"].as_str() {
        Some("result") => event["result"].as_str().is_some_and(|r| r != "ok"),
        Some("down") => true,
        _ => false,
    }
}

/// `dev` is long-running (watches the model forever) -- the returned `RunningProcess` is stashed
/// in `AppState.running_dev` so a later `stop_dev` command can kill it. Never buffers to the end:
/// a frozen window would be indistinguishable from a crash during the first ~45s cycle.
pub async fn start_dev_streaming(
    app: AppHandle,
    python_exe: PathBuf,
    npdev_cli: PathBuf,
    java_home: Option<String>,
    model_dir: PathBuf,
    port: u16,
) -> Result<Option<RunningProcess>, String> {
    if fake_mode() {
        let app2 = app.clone();
        tauri::async_runtime::spawn(async move {
            stream_fixture_lines(&app2, "dev-event", FIXTURE_DEV_EVENTS).await;
        });
        return Ok(None);
    }

    let port_str = port.to_string();
    let mut cmd = build_command(
        &python_exe,
        &npdev_cli,
        &["dev", "--json", "--port", &port_str],
        java_home.as_deref(),
        Some(&model_dir),
    );
    crate::runs::note_command(
        vec![python_exe.to_string_lossy().to_string(), npdev_cli.to_string_lossy().to_string(), "dev".into(), "--json".into(), "--port".into(), port_str.clone()],
        Some(model_dir.to_string_lossy().to_string()),
    );
    let sink = crate::runs::sink();
    let mut child = cmd.spawn().map_err(|e| format!("could not start dev: {e}"))?;
    #[cfg(windows)]
    let job = assign_to_new_job(&child);
    let stdout = child.stdout.take().ok_or("dev: no stdout pipe")?;
    let stderr = child.stderr.take().ok_or("dev: no stderr pipe")?;
    let mut reader = BufReader::new(stdout).lines();

    // Same reasoning as run_setup_streaming: drain stderr concurrently so the child can never stall on a full
    // pipe buffer. Its last lines are kept: they are what `npdev dev` says about a failure.
    let mut stderr_reader = BufReader::new(stderr).lines();
    let why = std::sync::Arc::new(Mutex::new(VecDeque::new()));
    let why_in = why.clone();
    tokio::spawn(async move {
        while let Ok(Some(line)) = stderr_reader.next_line().await {
            sink.stderr(&line);
            keep_why(&mut why_in.lock().expect("lock poisoned"), &line);
        }
    });

    tauri::async_runtime::spawn(async move {
        while let Ok(Some(line)) = reader.next_line().await {
            let line = line.trim();
            if line.is_empty() {
                continue;
            }
            sink.stdout(line);
            if let Ok(mut value) = serde_json::from_str::<Value>(line) {
                if tells_a_failure(&value) {
                    // The other pipe may be a moment behind this one.
                    tokio::time::sleep(std::time::Duration::from_millis(400)).await;
                    let lines: Vec<String> = why.lock().expect("lock poisoned").drain(..).collect();
                    value["detail"] = serde_json::json!(lines);
                }
                let _ = app.emit("dev-event", value);
            }
        }
        // `dev` can end without ever sending a result (it refused to begin, or crashed): its last words go along.
        tokio::time::sleep(std::time::Duration::from_millis(400)).await;
        let lines: Vec<String> = why.lock().expect("lock poisoned").drain(..).collect();
        let _ = app.emit("dev-event", serde_json::json!({"kind": "stopped", "detail": lines}));
    });

    Ok(Some(RunningProcess {
        child,
        #[cfg(windows)]
        job,
    }))
}

// ---------------------------------------------------------------------------------------------
// MONITOR_PLAN B1 / D1: `npdev monitor` and `npdev explore`, wrapped.
//
// Every function below is the same three lines -- build argv, run the CLI, parse one JSON object.
// That is the whole point. The Monitor's discovery rule, its health verdict, the exploration
// verdict, the retention policy and the engine-detection order all live in the CLI, so a terminal
// user has them and this window cannot form a second opinion. Two opinions about "is this app
// running" is the class of defect REG-144 cost twelve days of red CI.
// ---------------------------------------------------------------------------------------------

/// Runs the CLI and parses one JSON object, treating a non-zero exit as a RESULT rather than a
/// transport error whenever the command still produced JSON -- `_emit_json_error` guarantees it
/// does. Only genuinely empty stdout is a failure.
async fn run_json(
    python_exe: &Path,
    npdev_cli: &Path,
    args: &[String],
    java_home: Option<&str>,
    label: &str,
) -> Result<Value, String> {
    let borrowed: Vec<&str> = args.iter().map(String::as_str).collect();
    let output = build_command(python_exe, npdev_cli, &borrowed, java_home, None)
        .output_recorded()
        .await
        .map_err(|e| format!("could not run {label}: {e}"))?;
    parse_single_json(&output.stdout, &output.stderr, label)
}

pub async fn run_monitor_scan(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    paths: &[String],
    include_info: bool,
) -> Result<Value, String> {
    if fake_mode() {
        let text = if paths.is_empty() { FIXTURE_MONITOR_SCAN_EMPTY } else { FIXTURE_MONITOR_SCAN_MIXED };
        return serde_json::from_str(text).map_err(|e| format!("fixture did not parse: {e}"));
    }
    if paths.is_empty() {
        // Not an error and not an empty scan of the whole disk: with no inspect paths configured the
        // Monitor shows only the apps the Manager itself created, which is the honest answer. Guessing
        // where a user keeps their apps is how a path literal gets born.
        return Ok(serde_json::json!({
            "schemaVersion": "npdev-monitor-scan.v1", "command": "monitor scan", "ok": true,
            "searched": [], "apps": []
        }));
    }
    let mut args = vec!["monitor".to_string(), "scan".to_string(), "--json".to_string(),
                        "--paths".to_string(), paths.join(";")];
    if include_info {
        args.push("--include-info".to_string());
    }
    run_json(python_exe, npdev_cli, &args, java_home, "monitor scan").await
}

/// JOBS-3: `npdev jobs list|stop|restart --json`. Which job is `lost` is decided by the CLI (the Manager rule: no
/// decision the CLI does not already make); this only carries the question and the answer.
pub async fn run_jobs(python_exe: &Path, npdev_cli: &Path, java_home: Option<&str>, args: Vec<String>) -> Result<Value, String> {
    if fake_mode() {
        return match args.first().map(String::as_str) {
            Some("list") => serde_json::from_str(FIXTURE_JOBS_LIST).map_err(|e| format!("fixture did not parse: {e}")),
            _ => Ok(serde_json::json!({ "ok": true, "fake": true })),
        };
    }
    let mut full = vec!["jobs".to_string()];
    full.extend(args);
    full.push("--json".to_string());
    run_json(python_exe, npdev_cli, &full, java_home, "jobs").await
}

pub async fn run_monitor_probe(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    include_info: bool,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_MONITOR_PROBE).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let mut args = vec!["monitor".to_string(), "probe".to_string(), "--json".to_string(),
                        "--app-dir".to_string(), app_dir.to_string()];
    if include_info {
        args.push("--include-info".to_string());
    }
    run_json(python_exe, npdev_cli, &args, java_home, "monitor probe").await
}

/// D9. Three fixtures rather than one, because the three states drive three DIFFERENT screens --
/// enabled, "Start engine", and an honest "not installed" -- and the only way to be sure all three
/// render is to be able to reach all three without uninstalling anything.
pub async fn run_monitor_engine(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    port: u16,
    configured_root: Option<&str>,
    fake_scenario: &str,
) -> Result<Value, String> {
    if fake_mode() {
        let text = match fake_scenario {
            "engine-stopped" => FIXTURE_MONITOR_ENGINE_STOPPED,
            "engine-missing" => FIXTURE_MONITOR_ENGINE_MISSING,
            _ => FIXTURE_MONITOR_ENGINE_RUNNING,
        };
        return serde_json::from_str(text).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let mut args = vec!["monitor".to_string(), "engine".to_string(), "--json".to_string(),
                        "--port".to_string(), port.to_string()];
    if let Some(root) = configured_root.filter(|r| !r.is_empty()) {
        args.push("--root".to_string());
        args.push(root.to_string());
    }
    run_json(python_exe, npdev_cli, &args, java_home, "monitor engine").await
}

// ---------------------------------------------------------------------------------------------
// The Share screen (NPDEV_MANAGER_SHARE_IMPLEMENTATION_PLAN). Every function here builds an argv
// for `npdev host <verb>` and returns the parsed JSON -- no hosting decision (what is safe to
// share, which rung is available, whether a finding blocks, what a target requires) is made in
// this file. If a screen needs a decision the CLI does not already make, that belongs in
// NPDevCli/npdev_host.py, not here.
// ---------------------------------------------------------------------------------------------

/// Which fake state the Share screen shows in stub mode -- same runtime-switchable Mutex shape as
/// `FAKE_DOCTOR_SCENARIO` above, for the same reason: a screen with six states cannot be reviewed
/// if stub mode can only ever produce one of them without restarting the Manager. Default is the
/// state a user most often lands on first: nothing shared yet, and two things to fix.
pub static FAKE_HOST_SCENARIO: Mutex<String> = Mutex::new(String::new());

#[cfg(debug_assertions)]
pub fn fake_host_scenario_names() -> Vec<&'static str> {
    vec!["needs-fixing", "clean", "live", "engine-mismatch", "deploy-written"]
}

fn fake_host_scenario() -> String {
    let guard = FAKE_HOST_SCENARIO.lock().expect("lock poisoned");
    if guard.is_empty() {
        std::env::var("NPDEV_MANAGER_FAKE_HOST").unwrap_or_else(|_| "needs-fixing".to_string())
    } else {
        guard.clone()
    }
}

pub async fn run_host_status(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
) -> Result<Value, String> {
    if fake_mode() {
        let text = if fake_host_scenario() == "live" { FIXTURE_HOST_STATUS_UP } else { FIXTURE_HOST_STATUS_DOWN };
        return serde_json::from_str(text).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let args = vec![
        "host".to_string(), "status".to_string(),
        "--app".to_string(), app_dir.to_string(),
        "--json".to_string(),
    ];
    run_json(python_exe, npdev_cli, &args, java_home, "host status").await
}

/// `fix` is a parameter from this first commit even though M3/M4 always pass `false`: M6 turns it
/// on, and threading it in later would mean reopening this file and its command in main.rs a
/// second time.
///
/// `remote` is `npdev host check --target <url>` (M11) -- the same catalogue of checks run against
/// a deployed URL instead of this machine. A different question, not a different command, which is
/// why it is one flag here rather than a second wrapper.
pub async fn run_host_check(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    fix: bool,
    remote: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        // A --fix run reports the CLEAN state, because that is what applying the fixes produces.
        let text = if fix || fake_host_scenario() == "clean" {
            FIXTURE_HOST_CHECK_CLEAN
        } else {
            FIXTURE_HOST_CHECK_NEEDS_FIXING
        };
        return serde_json::from_str(text).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let mut args = vec![
        "host".to_string(), "check".to_string(),
        "--app".to_string(), app_dir.to_string(),
        "--json".to_string(),
    ];
    if fix {
        args.push("--fix".to_string());
    }
    if let Some(url) = remote {
        args.push("--target".to_string());
        args.push(url.to_string());
    }
    // `host check` exits 2 when findings need fixing, and `host deploy` exits 1 on ENGINE_MISMATCH
    // (see run_host_deploy below). Both are STATES this screen renders, not transport failures --
    // run_json/parse_single_json already parse stdout regardless of exit code, so no exit-code
    // check belongs here.
    run_json(python_exe, npdev_cli, &args, java_home, "host check").await
}

pub async fn run_host_explain(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_HOST_CHECK_CLEAN)
            .map_err(|e| format!("fixture did not parse: {e}"));
    }
    let args = vec![
        "host".to_string(), "explain".to_string(),
        "--app".to_string(), app_dir.to_string(),
        "--json".to_string(),
    ];
    run_json(python_exe, npdev_cli, &args, java_home, "host explain").await
}

/// The ladder's content (artboard 2). Reads scripts/policy/hosting-targets.json THROUGH the CLI
/// (`host plan --list-targets`) rather than from disk directly: the Manager must not learn a
/// second way to find the repo, and the CLI already resolves it and annotates each target against
/// this app's own engine (`compatible`/`incompatibleReason`) -- that decision belongs there, not
/// in this file or in JS.
pub async fn run_host_targets(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_HOST_TARGETS)
            .map_err(|e| format!("fixture did not parse: {e}"));
    }
    let args = vec![
        "host".to_string(), "plan".to_string(),
        "--app".to_string(), app_dir.to_string(),
        "--list-targets".to_string(), "--json".to_string(),
    ];
    run_json(python_exe, npdev_cli, &args, java_home, "host targets").await
}

/// The ladder's PICK action: writes host.definition.json for the rung (and, at rung >=3, target)
/// the user selected. `host check`/`host share` both refuse with "run `npdev host plan` first" if
/// this has never run for the app -- so the very first visit to this screen needs it before any
/// other host verb will do anything.
pub async fn run_host_plan(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    rung: u8,
    target: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        return Ok(serde_json::json!({
            "schemaVersion": "npdev-cli-result.v1", "command": "host plan", "ok": true,
            "path": format!("{app_dir}/host.definition.json"),
            "definition": {
                "schemaVersion": "npdev-host-definition.v1", "rung": rung, "target": target,
                "reachableBy": {"kind": if rung == 0 { "nobody" } else { "tunnel" }},
                "authMode": "apikey",
            },
        }));
    }
    let mut args = vec![
        "host".to_string(), "plan".to_string(),
        "--app".to_string(), app_dir.to_string(),
        "--rung".to_string(), rung.to_string(),
        "--yes".to_string(), "--json".to_string(),
    ];
    if let Some(t) = target {
        args.push("--target".to_string());
        args.push(t.to_string());
    }
    run_json(python_exe, npdev_cli, &args, java_home, "host plan").await
}

/// Artboard 3/4: open the tunnel. `npdev host share` already runs preflight, refreshes the shared
/// ingress and starts the tunnel in the right order and writes `data/host-state.json` itself --
/// this wrapper does not repeat any of that, only shells out and returns what the CLI decided.
pub async fn run_host_share(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    provider: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        // No fake-host scenario represents a still-blocked share (none of the five demo the
        // preflight-refusal shape), so stub mode always reports the live state here -- reusing
        // host-status-up.json's own `state` object rather than a second hand-authored copy of it.
        let status: Value = serde_json::from_str(FIXTURE_HOST_STATUS_UP)
            .map_err(|e| format!("fixture did not parse: {e}"))?;
        return Ok(serde_json::json!({
            "schemaVersion": "npdev-cli-result.v1", "command": "host share", "ok": true,
            "state": status["state"],
        }));
    }
    let mut args = vec![
        "host".to_string(), "share".to_string(),
        "--app".to_string(), app_dir.to_string(),
        "--json".to_string(),
    ];
    if let Some(p) = provider {
        args.push("--provider".to_string());
        args.push(p.to_string());
    }
    run_json(python_exe, npdev_cli, &args, java_home, "host share").await
}

/// Artboard 3: "Fix N things, then share" as a sequence the user can watch. Every step here is a
/// REAL, separate CLI invocation except the last three: `npdev host share` itself does the
/// ingress-refresh-then-tunnel-start work as one blocking call (its own docstring says so, in that
/// order), and the CLI has no incremental progress output for it -- there is no intermediate state
/// to observe honestly, so "ingress"/"tunnel"/"confirm" tick from running to done together around
/// that one call rather than pretending to see inside it. `host plan` (writing the picked rung, if
/// it changed) happens silently before the first emitted step -- it is not one of the five the
/// artboard names.
pub async fn run_host_share_streaming(
    app: AppHandle,
    python_exe: PathBuf,
    npdev_cli: PathBuf,
    java_home: Option<String>,
    app_dir: String,
    rung: u8,
    target: Option<String>,
    needs_plan: bool,
    provider: Option<String>,
) {
    let jh = java_home.as_deref();
    let emit = |id: &str, status: &str, detail: Option<String>| {
        let _ = app.emit("host-event", serde_json::json!({
            "kind": "step", "id": id, "status": status, "detail": detail,
        }));
    };

    if fake_mode() {
        for (id, delay_ms) in [("check", 250), ("fix", 250), ("ingress", 200), ("tunnel", 300), ("confirm", 150)] {
            emit(id, "running", None);
            tokio::time::sleep(std::time::Duration::from_millis(delay_ms)).await;
            emit(id, "done", None);
        }
        let share = run_host_share(&python_exe, &npdev_cli, jh, &app_dir, provider.as_deref()).await;
        let check = run_host_check(&python_exe, &npdev_cli, jh, &app_dir, false, None).await;
        let _ = app.emit("host-event", serde_json::json!({
            "kind": "done", "share": share.ok(), "check": check.ok(),
        }));
        return;
    }

    if needs_plan {
        if let Err(e) = run_host_plan(&python_exe, &npdev_cli, jh, &app_dir, rung, target.as_deref()).await {
            emit("check", "error", Some(e));
            let _ = app.emit("host-event", serde_json::json!({"kind": "done", "share": null, "check": null}));
            return;
        }
    }

    emit("check", "running", None);
    let mut check = match run_host_check(&python_exe, &npdev_cli, jh, &app_dir, false, None).await {
        Ok(v) => v,
        Err(e) => {
            emit("check", "error", Some(e));
            let _ = app.emit("host-event", serde_json::json!({"kind": "done", "share": null, "check": null}));
            return;
        }
    };
    emit("check", "done", None);

    let fix_count = check.get("counts").and_then(|c| c.get("fix")).and_then(|v| v.as_i64()).unwrap_or(0);
    if fix_count > 0 {
        emit("fix", "running", None);
        match run_host_check(&python_exe, &npdev_cli, jh, &app_dir, true, None).await {
            Ok(v) => { check = v; emit("fix", "done", None); }
            Err(e) => { emit("fix", "error", Some(e)); }
        }
    } else {
        emit("fix", "skipped", Some("Nothing needed fixing.".to_string()));
    }

    let remaining_fix = check.get("counts").and_then(|c| c.get("fix")).and_then(|v| v.as_i64()).unwrap_or(0);
    if remaining_fix > 0 {
        // What is left cannot be auto-fixed (app-running/db-reachable are the common case) -- the
        // check rows already say what; sharing would only repeat the CLI's own preflight refusal.
        emit("ingress", "skipped", Some("Blocked by the checks above.".to_string()));
        emit("tunnel", "skipped", None);
        emit("confirm", "skipped", None);
        let _ = app.emit("host-event", serde_json::json!({"kind": "done", "share": null, "check": check}));
        return;
    }

    emit("ingress", "running", None);
    emit("tunnel", "running", None);
    let share = run_host_share(&python_exe, &npdev_cli, jh, &app_dir, provider.as_deref()).await;
    match &share {
        Ok(_) => {
            emit("ingress", "done", None);
            emit("tunnel", "done", None);
            emit("confirm", "done", None);
        }
        Err(e) => {
            emit("ingress", "error", Some(e.clone()));
            emit("tunnel", "skipped", None);
            emit("confirm", "skipped", None);
        }
    }
    let _ = app.emit("host-event", serde_json::json!({
        "kind": "done", "share": share.ok(), "check": check,
    }));
}

/// Artboard 4's "Stop sharing", beside the address rather than in a menu.
pub async fn run_host_down(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return Ok(serde_json::json!({
            "schemaVersion": "npdev-cli-result.v1", "command": "host down", "ok": true,
        }));
    }
    let args = vec![
        "host".to_string(), "down".to_string(),
        "--app".to_string(), app_dir.to_string(),
        "--json".to_string(),
    ];
    run_json(python_exe, npdev_cli, &args, java_home, "host down").await
}

/// Artboards 5/6. On an engine/target mismatch this refuses and writes nothing (`code:
/// "ENGINE_MISMATCH"`); on success it writes the deployment manifest(s) and returns the
/// `requiredEnv` split this screen renders by its own `source` field. Which target is used comes
/// from host.definition.json (set by `run_host_plan` above), not a parameter here -- the CLI has
/// no `--target` flag on `deploy` itself, by design: the target is chosen once, at plan time.
pub async fn run_host_deploy(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
) -> Result<Value, String> {
    if fake_mode() {
        let text = if fake_host_scenario() == "deploy-written" {
            FIXTURE_HOST_DEPLOY_WRITTEN
        } else {
            FIXTURE_HOST_DEPLOY_MISMATCH
        };
        return serde_json::from_str(text).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let args = vec![
        "host".to_string(), "deploy".to_string(),
        "--app".to_string(), app_dir.to_string(),
        "--json".to_string(),
    ];
    run_json(python_exe, npdev_cli, &args, java_home, "host deploy").await
}

/// M9: list/mint API keys. `new` mirrors `--new`; the minted key's raw value comes back exactly
/// once, in this one response -- the screen must never re-display it after this call returns.
pub async fn run_host_keys(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    new: bool,
) -> Result<Value, String> {
    if fake_mode() {
        let text = if new { FIXTURE_HOST_KEYS_NEW } else { FIXTURE_HOST_KEYS_LIST };
        return serde_json::from_str(text).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let mut args = vec![
        "host".to_string(), "keys".to_string(),
        "--app".to_string(), app_dir.to_string(),
        "--json".to_string(),
    ];
    if new {
        args.push("--new".to_string());
    }
    run_json(python_exe, npdev_cli, &args, java_home, "host keys").await
}

// ---------------------------------------------------------------------------------------------
// providers: AI-provider API keys
// ---------------------------------------------------------------------------------------------

/// `npdev providers <args>`. The CLI owns the catalogue and the key store (DPAPI on Windows, the
/// desktop keyring on Linux), so the benchmark, `export-env` and this window share one set of keys.
/// A key goes in on stdin only -- never argv, where a process listing would show it -- and nothing
/// the CLI answers ever carries one back.
pub async fn run_providers(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    args: &[String],
    stdin: Option<String>,
) -> Result<Value, String> {
    if fake_mode() {
        let text = match args.first().map(String::as_str) {
            Some("list") => FIXTURE_PROVIDERS_LIST,
            Some("test") => FIXTURE_PROVIDERS_TEST,
            _ => FIXTURE_PROVIDERS_OK,
        };
        return serde_json::from_str(text).map_err(|e| format!("fixture did not parse: {e}"));
    }
    run_json_with_stdin(python_exe, npdev_cli, java_home, "providers", args, stdin).await
}

/// `npdev ai <args>` (AIP-2, 2.4): the AI configuration and `npdev ai complete`, the one client. The
/// Prompter and the AI Providers tab reach a provider ONLY through this -- the CLI resolves the key
/// from `npdev providers` inside its own process, so no provider key ever enters the Manager. A prompt
/// goes in on stdin (`--prompt-file -`), never on argv.
pub async fn run_ai(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    args: &[String],
    stdin: Option<String>,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(fake_ai_fixture(args)).map_err(|e| format!("fixture did not parse: {e}"));
    }
    run_json_with_stdin(python_exe, npdev_cli, java_home, "ai", args, stdin).await
}

/// The fixture fake mode answers `npdev ai <args>` with: a listing for a bare section (its next
/// argument, if any, is a flag), the captured "saved" answer for any change.
fn fake_ai_fixture(args: &[String]) -> &'static str {
    let action = args.get(1).filter(|a| !a.starts_with("--"));
    match (args.first().map(String::as_str), action) {
        (Some("complete"), _) => FIXTURE_PROMPTER_GENERATE,
        (Some("providers"), None) => FIXTURE_AI_PROVIDERS,
        (Some("models"), None) => FIXTURE_AI_MODELS,
        (Some("presets"), None) => FIXTURE_AI_PRESETS,
        (Some("users"), _) => FIXTURE_AI_USERS_REPORT,
        (Some("bindings"), _) => FIXTURE_AI_BINDINGS,
        (Some("spend"), None) => FIXTURE_AI_SPEND,
        (Some("usage"), _) => FIXTURE_AI_USAGE,
        (Some("detect"), _) => FIXTURE_AI_DETECT,
        (Some("test"), _) => FIXTURE_AI_TEST,
        (Some("validate"), _) => FIXTURE_AI_VALIDATE,
        (Some("app"), _) => FIXTURE_AI_APP,
        _ => FIXTURE_AI_WRITE_OK,
    }
}

/// `npdev <command> <args>` answering one JSON object, with `stdin` (a key, a prompt) piped in rather
/// than put on argv, where a process listing would show it.
async fn run_json_with_stdin(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    command: &str,
    args: &[String],
    stdin: Option<String>,
) -> Result<Value, String> {
    let mut full = vec![command.to_string()];
    full.extend(args.iter().cloned());
    let label = format!("{command} {}", args.first().map(String::as_str).unwrap_or(""));
    let borrowed: Vec<&str> = full.iter().map(String::as_str).collect();
    let mut cmd = build_command(python_exe, npdev_cli, &borrowed, java_home, None);
    cmd.stdin(if stdin.is_some() { Stdio::piped() } else { Stdio::null() });
    let mut child = cmd.spawn().map_err(|e| format!("could not run {label}: {e}"))?;
    if let Some(text) = stdin {
        let mut pipe = child.stdin.take().ok_or_else(|| format!("{label}: no stdin pipe"))?;
        pipe.write_all(format!("{text}\n").as_bytes()).await.map_err(|e| format!("{label}: {e}"))?;
        drop(pipe);
    }
    let output = child.wait_with_output().await.map_err(|e| format!("could not run {label}: {e}"))?;
    parse_single_json(&output.stdout, &output.stderr, &label)
}

// ---------------------------------------------------------------------------------------------
// verify --panel
// ---------------------------------------------------------------------------------------------

/// The Verification tab's data -- the npdev-verification-panel.v1 document for the NPDev repo, read
/// from `npdev verify --panel --json`. A thin pipe, per the file's standing rule: every decision
/// about what a check is, when it last ran, and what it said lives in the CLI (npdev_panel.py), so
/// this window and a terminal cannot reach different conclusions about the same ledger.
pub async fn run_verification_panel(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_VERIFICATION_PANEL)
            .map_err(|e| format!("fixture verification-panel did not parse: {e}"));
    }
    let args = vec!["verify".to_string(), "--panel".to_string(), "--json".to_string()];
    run_json(python_exe, npdev_cli, &args, java_home, "verify --panel").await
}

/// VERIFICATION_PANEL_AND_PROBE_PLAN 2026-08-27 Phase 5: the executor. Re-runs one runnable panel
/// item through the platform's controlled command runner and records the outcome. The item ID is
/// the ONLY input -- npdev_executor.py resolves the command from the freshly produced panel
/// document (which derives commands from the cadence declarations alone) and shells it through
/// Invoke-ControlledCommand.ps1, so no command string ever crosses this boundary and no HTTP
/// surface exists (the Phase 4 emitted app page stays read-only by construction: runnable=false).
pub async fn run_verification_run_item(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    item_id: &str,
    timeout_seconds: u32,
) -> Result<Value, String> {
    if fake_mode() {
        // Stub mode cannot run a real gate; an honest synthetic result keeps the Run-button UI
        // shape reachable without a real execution.
        return Ok(serde_json::json!({
            "schemaVersion": "npdev-verify-run-result.v1",
            "itemId": item_id,
            "stubMode": true,
            "result": "skipped",
            "ledger": {"recorded": false, "detail": "STUB MODE -- no gate was run."},
        }));
    }
    let mut args = vec!["verify".to_string(), "--run".to_string(), item_id.to_string(),
                        "--json".to_string()];
    if timeout_seconds > 0 {
        args.push("--timeout-seconds".to_string());
        args.push(timeout_seconds.to_string());
    }
    run_json(python_exe, npdev_cli, &args, java_home, "verify --run").await
}

// ---------------------------------------------------------------------------------------------
// W3.2: the Packs screen. Thin pipe, same standing rule as everything above -- no resolution
// logic here, only `npdev pack list`/`pack why`, exactly as a terminal user would run them.
// ---------------------------------------------------------------------------------------------

/// Which fake state the Packs screen shows in stub mode -- same runtime-switchable Mutex shape
/// as `FAKE_HOST_SCENARIO` above. Default is the common case: an app with a few ordinary
/// resolved packs, none deprecated.
pub static FAKE_PACK_SCENARIO: Mutex<String> = Mutex::new(String::new());

#[cfg(debug_assertions)]
pub fn fake_pack_scenario_names() -> Vec<&'static str> {
    vec!["normal", "deprecated"]
}

fn fake_pack_scenario() -> String {
    let guard = FAKE_PACK_SCENARIO.lock().expect("lock poisoned");
    if guard.is_empty() {
        std::env::var("NPDEV_MANAGER_FAKE_PACK").unwrap_or_else(|_| "normal".to_string())
    } else {
        guard.clone()
    }
}

/// The Packs screen's list -- `npdev pack list --model <appDir>/model.json`. W3.2's own report is
/// already enriched by the CLI itself (`_enrich_pack_list_report` in npdev_cli.py) with each
/// pack's `signature` status and `deprecated` block when either exists on disk; this function
/// never re-derives either, only shells out and returns what the CLI said.
pub async fn run_pack_list(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
) -> Result<Value, String> {
    if fake_mode() {
        let text = if fake_pack_scenario() == "deprecated" { FIXTURE_PACK_LIST_DEPRECATED } else { FIXTURE_PACK_LIST };
        return serde_json::from_str(text).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let model = format!("{app_dir}/model.json");
    let args = vec!["pack".to_string(), "list".to_string(), "--model".to_string(), model];
    run_json(python_exe, npdev_cli, &args, java_home, "pack list").await
}

/// The Packs screen's detail panel for one selected pack -- `npdev pack why --model <appDir>/
/// model.json <packId>`, verbatim.
pub async fn run_pack_why(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    pack_id: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_PACK_WHY).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let model = format!("{app_dir}/model.json");
    let args = vec!["pack".to_string(), "why".to_string(), "--model".to_string(), model,
                    pack_id.to_string()];
    run_json(python_exe, npdev_cli, &args, java_home, "pack why").await
}

/// P3, "Find more": `npdev pack search [query] --json [--offline]` -- the catalog, cached and offline-tolerant (the CLI says
/// whether what it returned is fresh or a saved copy). Verbatim.
pub async fn run_pack_search(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    query: &str,
    offline: bool,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_PACK_SEARCH).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let mut args = vec!["pack".to_string(), "search".to_string()];
    if !query.trim().is_empty() {
        args.push(query.trim().to_string());
    }
    args.push("--json".to_string());
    if offline {
        args.push("--offline".to_string());
    }
    run_json(python_exe, npdev_cli, &args, java_home, "pack search").await
}

/// P3: add a catalog part to an app (`pack add --model <m> --from-catalog <id> --json`) or bring its parts up to date
/// (`pack update --model <m> --json`). The CLI answers with ONE npdev-pack-change.v1 document and has already put
/// model.json and npdev.lock back when the part was refused or the app stopped validating; no decision lives here.
pub async fn run_pack_change(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    pack_id: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        let text = match fake_pack_scenario().as_str() {
            "not-in-catalog" => FIXTURE_PACK_CHANGE_NOT_IN_CATALOG,
            "invalid" => FIXTURE_PACK_CHANGE_INVALID,
            _ => FIXTURE_PACK_CHANGE_DONE,
        };
        return serde_json::from_str(text).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let model = format!("{app_dir}/model.json");
    let mut args = vec!["pack".to_string(), if pack_id.is_some() { "add" } else { "update" }.to_string(),
                        "--model".to_string(), model];
    if let Some(id) = pack_id {
        args.push("--from-catalog".to_string());
        args.push(id.to_string());
    }
    args.push("--json".to_string());
    run_json(python_exe, npdev_cli, &args, java_home, "pack change").await
}

/// The data-mobility tab's export half -- `npdev db export --app <dir> --out <dir> --format <f>
/// --scope <s> [--tables ...] --json`. Thin pipe, same shape as run_pack_list: no format/scope
/// decision lives here, `db export` (npdev_cli.py) owns argv building and connection resolution
/// (prefers _ops/resolved-db-plan.json, same as every other `db` subcommand).
pub async fn run_db_export(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    out_dir: &str,
    format: &str,
    scope: &str,
    tables: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_DB_EXPORT_RESULT).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let mut args = vec![
        "db".to_string(), "export".to_string(),
        "--app".to_string(), app_dir.to_string(),
        "--out".to_string(), out_dir.to_string(),
        "--format".to_string(), format.to_string(),
        "--scope".to_string(), scope.to_string(),
        "--json".to_string(),
    ];
    if let Some(tables) = tables.filter(|t| !t.is_empty()) {
        args.push("--tables".to_string());
        args.push(tables.to_string());
    }
    run_json(python_exe, npdev_cli, &args, java_home, "db export").await
}

/// The data-mobility tab's import half -- `npdev db import --app <dir> --in <dir> --format <f>
/// [--apply] [--force] --json`. `apply=false` runs the pre-import "DB Structure Check" only and
/// writes nothing; `force=true` additionally imports a COMPATIBLE (not EQUAL) table -- see
/// ImportMain's own javadoc (NPDevRuntimeHost/runtimehost-core) for the full EQUAL/COMPATIBLE/
/// INCOMPATIBLE gating this passes straight through to.
pub async fn run_db_import(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    in_dir: &str,
    format: &str,
    apply: bool,
    force: bool,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_DB_IMPORT_RESULT).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let mut args = vec![
        "db".to_string(), "import".to_string(),
        "--app".to_string(), app_dir.to_string(),
        "--in".to_string(), in_dir.to_string(),
        "--format".to_string(), format.to_string(),
        "--json".to_string(),
    ];
    if apply {
        args.push("--apply".to_string());
    }
    if force {
        args.push("--force".to_string());
    }
    run_json(python_exe, npdev_cli, &args, java_home, "db import").await
}

// ---------------------------------------------------------------------------------------------
// GPU Checks tab (Track B, G5): `npdev gpu-check list/run/history/show/bundle`, wrapped. Same
// thin-pipe rule as every tab above -- engine choice, packing, GPU/CPU dispatch, host checks and
// the run record's own shape all live in NPDevCli/npdev_gpu_check.py; this file only builds argv
// and parses the one JSON object back.
// ---------------------------------------------------------------------------------------------

/// `npdev gpu-check list --app <dir> --json` -- every check in the app's GPU check manifest, with
/// its engine eligibility (gpu / host / skipped + reason).
pub async fn run_gpu_check_list(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_GPU_CHECK_LIST).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let args = vec!["gpu-check".to_string(), "list".to_string(),
                     "--app".to_string(), app_dir.to_string(), "--json".to_string()];
    run_json(python_exe, npdev_cli, &args, java_home, "gpu-check list").await
}

/// `npdev gpu-check run --app <dir> --engine <e> [--verify] --json` -- export, pack, run every
/// check, write a run record. `engine`: "auto" | "gpu" | "cpu".
pub async fn run_gpu_check_run(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    engine: &str,
    verify: bool,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_GPU_CHECK_RUN).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let mut args = vec!["gpu-check".to_string(), "run".to_string(),
                         "--app".to_string(), app_dir.to_string(),
                         "--engine".to_string(), engine.to_string(), "--json".to_string()];
    if verify {
        args.push("--verify".to_string());
    }
    run_json(python_exe, npdev_cli, &args, java_home, "gpu-check run").await
}

/// `npdev gpu-check history --app <dir> --json` -- previous runs for this app, newest first.
pub async fn run_gpu_check_history(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_GPU_CHECK_HISTORY).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let args = vec!["gpu-check".to_string(), "history".to_string(),
                     "--app".to_string(), app_dir.to_string(), "--json".to_string()];
    run_json(python_exe, npdev_cli, &args, java_home, "gpu-check history").await
}

/// `npdev gpu-check show --app <dir> --run <id> --json` -- one run's full result record (per-check
/// violations, sample ids, timings).
pub async fn run_gpu_check_show(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    run_id: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_GPU_CHECK_RUN).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let args = vec!["gpu-check".to_string(), "show".to_string(),
                     "--app".to_string(), app_dir.to_string(), "--run".to_string(), run_id.to_string(),
                     "--json".to_string()];
    run_json(python_exe, npdev_cli, &args, java_home, "gpu-check show").await
}

/// `npdev gpu-check bundle --app <dir> --run <id> --out <zip>` -- zips one run's record (never the
/// CSV export). This CLI subcommand has no `--json` mode (it only ever prints the written zip
/// path) -- wraps the raw stdout into an `npdev-cli-result.v1`-shaped object by hand so the UI
/// side has one envelope convention regardless.
pub async fn run_gpu_check_bundle(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    run_id: &str,
    out_zip: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return Ok(serde_json::json!({
            "schemaVersion": "npdev-cli-result.v1", "command": "gpu-check bundle",
            "ok": true, "exitCode": 0, "path": out_zip
        }));
    }
    let args = vec!["gpu-check".to_string(), "bundle".to_string(),
                     "--app".to_string(), app_dir.to_string(), "--run".to_string(), run_id.to_string(),
                     "--out".to_string(), out_zip.to_string()];
    let borrowed: Vec<&str> = args.iter().map(String::as_str).collect();
    let output = build_command(python_exe, npdev_cli, &borrowed, java_home, None)
        .output_recorded()
        .await
        .map_err(|e| format!("could not run gpu-check bundle: {e}"))?;
    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        return Err(if stderr.is_empty() { "gpu-check bundle failed".to_string() } else { stderr });
    }
    let path = String::from_utf8_lossy(&output.stdout).trim().to_string();
    Ok(serde_json::json!({
        "schemaVersion": "npdev-cli-result.v1", "command": "gpu-check bundle",
        "ok": true, "exitCode": 0, "path": path
    }))
}

/// S16 (NPDEV_MEGA_ROADMAP.md, Track B): `npdev impact --baseline <old> --current <new> --app <d>`
/// -- the one-command blast-radius preview. The CLI joins the migration plan with the app's own
/// provenance-index.json (S14), destructive first, before any build; this function only shells out
/// and returns the typed report, same thin shape as `run_pack_why`.
pub async fn run_impact_cli(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    baseline_model: &str,
    current_model: &str,
    app_dir: Option<&str>,
) -> Result<Value, String> {
    let mut args = vec![
        "impact".to_string(),
        "--baseline".to_string(), baseline_model.to_string(),
        "--current".to_string(), current_model.to_string(),
        "--timeout".to_string(), "180".to_string(),
    ];
    if let Some(app) = app_dir {
        if !app.trim().is_empty() {
            args.push("--app".to_string());
            args.push(app.trim().to_string());
        }
    }
    run_json(python_exe, npdev_cli, &args, java_home, "impact").await
}

/// Wave 6.1 (the Manager's Studio tab, NPDEV_FEATURE_PLAN_2026-09-24.md): wraps `npdev monitor
/// studio-apply` -- classifies an already-written model.json against its pre-write backup and, if
/// live-reloadable, pushes it into the running app (B28 model-reload, plus the metadata-hotswap
/// display-catalog patch for a metadata-only change). No `fake_mode` fixture yet -- this is a brand
/// new screen verified against a real running app, not the Manager's existing headless-mode suite.
pub async fn run_monitor_studio_apply(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    model_path: &str,
    baseline_path: &str,
) -> Result<Value, String> {
    let args = vec![
        "monitor".to_string(), "studio-apply".to_string(), "--json".to_string(),
        "--app-dir".to_string(), app_dir.to_string(),
        "--model-path".to_string(), model_path.to_string(),
        "--baseline-path".to_string(), baseline_path.to_string(),
    ];
    run_json(python_exe, npdev_cli, &args, java_home, "monitor studio-apply").await
}

/// Wave 7.2 (the Manager's Evals tab, NPDEV_FEATURE_PLAN_2026-09-24.md): thin wrappers over
/// `npdev eval *` (7.1). None of these take `--json` -- unlike `monitor studio-apply` above, every
/// `eval` subcommand always prints JSON, there is no human-readable mode to opt out of.
pub async fn run_eval_list_scenarios(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_EVAL_LIST_SCENARIOS).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let args = vec!["eval".to_string(), "list-scenarios".to_string()];
    run_json(python_exe, npdev_cli, &args, java_home, "eval list-scenarios").await
}

pub async fn run_eval_list_runs(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_EVAL_LIST_RUNS).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let args = vec!["eval".to_string(), "list-runs".to_string()];
    run_json(python_exe, npdev_cli, &args, java_home, "eval list-runs").await
}

/// `scenario`/`run_id` are `Option` because "Run all" (no `--scenario`) is the same command as
/// "Run one" (with it) -- the CLI already draws that distinction, this only threads it through.
/// Blocking: the caller (the Evals tab's Run button) awaits this directly and shows a spinner for
/// the run's duration, which is why `eval_stop` (below) exists as a SEPARATE command rather than a
/// cancel parameter here -- there would be no way to call it while this one is still awaited.
pub async fn run_eval_run(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    scenario: Option<&str>,
    run_id: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_EVAL_RUN_ONE_SCENARIO).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let mut args = vec!["eval".to_string(), "run".to_string(), "--run-id".to_string(), run_id.to_string()];
    if let Some(s) = scenario {
        args.push("--scenario".to_string());
        args.push(s.to_string());
    }
    run_json(python_exe, npdev_cli, &args, java_home, "eval run").await
}

/// Writes the CANCELLED sentinel `run_eval_run`'s own loop checks between scenarios -- cooperative,
/// same reasoning as `ai_loop_cancel` (state.rs): a run in the middle of a real generate/build/boot
/// has a child process underway that a hard kill would orphan, so this only ever takes effect at
/// the NEXT scenario boundary, never mid-subprocess.
pub async fn run_eval_stop(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    run_id: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return Ok(serde_json::json!({
            "schemaVersion": "npdev-eval-stop.v1", "runId": run_id, "ok": true,
            "message": "STUB MODE -- no run was actually cancelled."
        }));
    }
    let args = vec!["eval".to_string(), "stop".to_string(), run_id.to_string()];
    run_json(python_exe, npdev_cli, &args, java_home, "eval stop").await
}

pub async fn run_eval_compare(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    run_a: &str,
    run_b: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_EVAL_COMPARE).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let args = vec!["eval".to_string(), "compare".to_string(), run_a.to_string(), run_b.to_string()];
    run_json(python_exe, npdev_cli, &args, java_home, "eval compare").await
}

pub async fn run_monitor_logs(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    source: &str,
    tail: u32,
) -> Result<Value, String> {
    if fake_mode() {
        return serde_json::from_str(FIXTURE_MONITOR_LOGS).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let args = vec!["monitor".to_string(), "logs".to_string(), "--json".to_string(),
                    "--app-dir".to_string(), app_dir.to_string(),
                    "--source".to_string(), source.to_string(),
                    "--tail".to_string(), tail.to_string()];
    run_json(python_exe, npdev_cli, &args, java_home, "monitor logs").await
}

pub async fn run_monitor_logs_export(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    app_dir: &str,
    out_zip: &str,
) -> Result<Value, String> {
    if fake_mode() {
        return Ok(serde_json::json!({
            "schemaVersion": "npdev-monitor-logs-export.v1", "command": "monitor logs export",
            "ok": true, "zip": out_zip, "bytes": 0,
            "included": ["STUB MODE -- no bundle was written."],
        }));
    }
    let args = vec!["monitor".to_string(), "logs".to_string(), "export".to_string(),
                    "--json".to_string(), "--app-dir".to_string(), app_dir.to_string(),
                    "--out".to_string(), out_zip.to_string()];
    run_json(python_exe, npdev_cli, &args, java_home, "monitor logs export").await
}

pub async fn run_explore(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    args: Vec<String>,
    label: &str,
) -> Result<Value, String> {
    run_explore_with_env(python_exe, npdev_cli, java_home, args, label, None).await
}

/// `run_explore` plus one environment variable for the child process.
///
/// It exists so a SECRET can reach the CLI without going on its argv, where every process listing on
/// the machine can read it. The one caller passes `NPDEV_AI_API_KEY`; the variable name is a
/// parameter rather than baked in so this stays a general "give the child one env var" and not a
/// key-shaped hole.
pub async fn run_explore_with_env(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    args: Vec<String>,
    label: &str,
    env: Option<(String, String)>,
) -> Result<Value, String> {
    if fake_mode() {
        let text = match label {
            "explore list" => FIXTURE_EXPLORE_LIST,
            "explore preflight" => FIXTURE_EXPLORE_PREFLIGHT,
            "explore validate" => {
                if args.iter().any(|a| a.contains("invalid")) { FIXTURE_EXPLORE_VALIDATE_BAD }
                else { FIXTURE_EXPLORE_VALIDATE_OK }
            }
            "explore run" => {
                // Reaching the RED screen must not require a broken app -- the same reason the doctor
                // scenarios exist.
                if args.iter().any(|a| a.contains("red")) { FIXTURE_EXPLORE_RUN_RED }
                else { FIXTURE_EXPLORE_RUN_GREEN }
            }
            _ => FIXTURE_EXPLORE_LIST,
        };
        return serde_json::from_str(text).map_err(|e| format!("fixture did not parse: {e}"));
    }
    let borrowed: Vec<&str> = args.iter().map(String::as_str).collect();
    let mut command = build_command(python_exe, npdev_cli, &borrowed, java_home, None);
    if let Some((name, value)) = env {
        command.env(name, value);
    }
    let output = command
        .output_recorded()
        .await
        .map_err(|e| format!("could not run {label}: {e}"))?;
    parse_single_json(&output.stdout, &output.stderr, label)
}

/// B5 + D10 source 2: run one `_ops` script, streaming its output as `ops-event` so the window shows
/// a build happening instead of freezing for two minutes. The CLI also tees every line to
/// `<app>/logs/ops-<script>-<timestamp>.log`, so a closed window is not a lost run.
pub async fn run_ops_script_streaming(
    app: AppHandle,
    python_exe: PathBuf,
    npdev_cli: PathBuf,
    java_home: Option<String>,
    app_dir: String,
    script: String,
    confirm: Option<String>,
) -> Result<Option<RunningProcess>, String> {
    if fake_mode() {
        let app2 = app.clone();
        let script2 = script.clone();
        tauri::async_runtime::spawn(async move {
            for line in [
                format!("STUB MODE -- `npdev monitor ops --script {script2}` was not run."),
                "This is what the streamed output looks like.".to_string(),
            ] {
                let _ = app2.emit("ops-event", serde_json::json!({"kind": "line", "text": line}));
                tokio::time::sleep(std::time::Duration::from_millis(200)).await;
            }
            let _ = app2.emit("ops-event", serde_json::json!({"kind": "done", "exitCode": 0}));
        });
        return Ok(None);
    }

    let mut args: Vec<String> = vec!["monitor".into(), "ops".into(), "--json".into(),
                                     "--app-dir".into(), app_dir.clone(), "--script".into(), script.clone()];
    if let Some(token) = confirm.filter(|t| !t.is_empty()) {
        args.push("--confirm".into());
        args.push(token);
    }
    let borrowed: Vec<&str> = args.iter().map(String::as_str).collect();
    let mut cmd = build_command(&python_exe, &npdev_cli, &borrowed, java_home.as_deref(), None);
    let mut child = cmd.spawn().map_err(|e| format!("could not start {script}: {e}"))?;
    #[cfg(windows)]
    let job = assign_to_new_job(&child);
    let stdout = child.stdout.take().ok_or("ops: no stdout pipe")?;
    let stderr = child.stderr.take().ok_or("ops: no stderr pipe")?;
    let mut reader = BufReader::new(stdout).lines();
    // Same reason as run_setup_streaming: a full stderr pipe blocks the child's next stdout write.
    let mut stderr_reader = BufReader::new(stderr).lines();
    tokio::spawn(async move { while let Ok(Some(_)) = stderr_reader.next_line().await {} });

    let app2 = app.clone();
    let script2 = script.clone();
    let running_key = format!("ops:{app_dir}:{script}");
    tauri::async_runtime::spawn(async move {
        let mut last: Option<Value> = None;
        while let Ok(Some(line)) = reader.next_line().await {
            let line = line.trim();
            if line.is_empty() {
                continue;
            }
            if let Ok(value) = serde_json::from_str::<Value>(line) {
                let _ = app2.emit("ops-event", value.clone());
                last = Some(value);
            }
        }
        let exit_code = last
            .as_ref()
            .and_then(|v| v.get("exitCode"))
            .and_then(|v| v.as_i64())
            .unwrap_or(0);
        let _ = app2.emit("ops-event", serde_json::json!({
            "kind": "done", "script": script2, "exitCode": exit_code,
            "logFile": last.and_then(|v| v.get("logFile").cloned()),
        }));
        // The caller (run_ops_script) inserts `running_key` into AppState.running right after this
        // function returns, so the same run "wait for it to finish" lock survives forever unless
        // something removes it -- nothing else ever did, so a script that finished cleanly still
        // blocked every future run of itself for the rest of the window's session.
        app2.state::<AppState>().running.lock().expect("lock poisoned").remove(&running_key);
    });

    Ok(Some(RunningProcess {
        child,
        #[cfg(windows)]
        job,
    }))
}

/// Session 2 (NPDEV_MEGA_ROADMAP.md): like `run_ops_script_streaming` above, but for a caller that
/// needs to know the run's FINAL outcome directly rather than only see it via the global
/// `ops-event` broadcast every Monitor-tab listener shares. `ai_loop::run` awaits one specific
/// `build-finalapp` invocation's exit code and log file without racing whatever else that shared
/// bus carries. `on_line` still gets every parsed JSON-Lines event as it arrives, so a caller that
/// wants live output (the AI loop streams its own `ai-loop-event`) is not left blind until the end.
pub async fn run_ops_script_capture(
    python_exe: PathBuf,
    npdev_cli: PathBuf,
    java_home: Option<String>,
    app_dir: String,
    script: String,
    on_line: impl Fn(&Value),
) -> Result<Value, String> {
    if fake_mode() {
        let line = serde_json::json!({
            "kind": "line",
            "text": format!("STUB MODE -- `npdev monitor ops --script {script}` was not run."),
        });
        on_line(&line);
        let done = serde_json::json!({"kind": "done", "script": script, "exitCode": 0, "logFile": Value::Null});
        on_line(&done);
        return Ok(done);
    }

    let args: Vec<String> = vec!["monitor".into(), "ops".into(), "--json".into(),
                                 "--app-dir".into(), app_dir, "--script".into(), script.clone()];
    let borrowed: Vec<&str> = args.iter().map(String::as_str).collect();
    let mut cmd = build_command(&python_exe, &npdev_cli, &borrowed, java_home.as_deref(), None);
    let mut child = cmd.spawn().map_err(|e| format!("could not start {script}: {e}"))?;
    #[cfg(windows)]
    let _job = assign_to_new_job(&child);
    let stdout = child.stdout.take().ok_or("ops: no stdout pipe")?;
    let stderr = child.stderr.take().ok_or("ops: no stderr pipe")?;
    let mut reader = BufReader::new(stdout).lines();
    // Same reason as run_ops_script_streaming: a full stderr pipe blocks the child's next stdout
    // write.
    let mut stderr_reader = BufReader::new(stderr).lines();
    tokio::spawn(async move { while let Ok(Some(_)) = stderr_reader.next_line().await {} });

    let mut last: Option<Value> = None;
    while let Ok(Some(line)) = reader.next_line().await {
        let line = line.trim();
        if line.is_empty() {
            continue;
        }
        if let Ok(value) = serde_json::from_str::<Value>(line) {
            on_line(&value);
            last = Some(value);
        }
    }
    let _ = child.wait().await;
    let exit_code = last
        .as_ref()
        .and_then(|v| v.get("exitCode"))
        .and_then(|v| v.as_i64())
        .unwrap_or(0);
    let done = serde_json::json!({
        "kind": "done", "script": script, "exitCode": exit_code,
        "logFile": last.and_then(|v| v.get("logFile").cloned()),
    });
    on_line(&done);
    Ok(done)
}

/// Session 2 (NPDEV_MEGA_ROADMAP.md): spawns a long-running ops script (`run-finalapp`) and returns
/// immediately, the same fire-and-forget shape `start_app` already gets from
/// `run_ops_script_streaming` -- but decoupled from `AppHandle`/`ops-event`/the confirm-token dance
/// none of which `run-finalapp` needs, so `ai_loop::run` can call it from the headless `--ai-loop`
/// CLI path too. Stdout is drained and discarded in a background task purely so the child can never
/// block on a full pipe (same reason as every other spawn in this file) -- boot diagnosis reads the
/// app's OWN log via `run_monitor_logs`, not this stream.
pub async fn spawn_ops_script(
    python_exe: PathBuf,
    npdev_cli: PathBuf,
    java_home: Option<String>,
    app_dir: String,
    script: String,
) -> Result<RunningProcess, String> {
    if fake_mode() {
        return Err("cannot spawn a real process in stub mode".to_string());
    }
    let args: Vec<String> = vec!["monitor".into(), "ops".into(), "--json".into(),
                                 "--app-dir".into(), app_dir, "--script".into(), script.clone()];
    let borrowed: Vec<&str> = args.iter().map(String::as_str).collect();
    let mut cmd = build_command(&python_exe, &npdev_cli, &borrowed, java_home.as_deref(), None);
    let mut child = cmd.spawn().map_err(|e| format!("could not start {script}: {e}"))?;
    #[cfg(windows)]
    let job = assign_to_new_job(&child);
    if let Some(stdout) = child.stdout.take() {
        let mut reader = BufReader::new(stdout).lines();
        tokio::spawn(async move { while let Ok(Some(_)) = reader.next_line().await {} });
    }
    if let Some(stderr) = child.stderr.take() {
        let mut reader = BufReader::new(stderr).lines();
        tokio::spawn(async move { while let Ok(Some(_)) = reader.next_line().await {} });
    }
    Ok(RunningProcess {
        child,
        #[cfg(windows)]
        job,
    })
}

/// R2: the engine outlives requests by design, so the Manager starts it through the process registry
/// and it dies with the window. Started via the CLI, so the SSRF allowlist is composed in exactly one
/// place (R4) -- the UI never assembles origins.
pub async fn start_engine_streaming(
    python_exe: PathBuf,
    npdev_cli: PathBuf,
    java_home: Option<String>,
    root: String,
    port: u16,
    origins: Vec<String>,
) -> Result<RunningProcess, String> {
    let mut args: Vec<String> = vec!["monitor".into(), "engine-start".into(), "--json".into(),
                                     "--root".into(), root, "--port".into(), port.to_string()];
    for origin in origins.iter().filter(|o| !o.is_empty()) {
        args.push("--allow-origin".into());
        args.push(origin.clone());
    }
    let borrowed: Vec<&str> = args.iter().map(String::as_str).collect();
    let mut cmd = build_command(&python_exe, &npdev_cli, &borrowed, java_home.as_deref(), None);
    let child = cmd.spawn().map_err(|e| format!("could not start the exploration engine: {e}"))?;
    #[cfg(windows)]
    let job = assign_to_new_job(&child);
    Ok(RunningProcess {
        child,
        #[cfg(windows)]
        job,
    })
}

/// Kills the whole process tree `start_dev_streaming` started, not just the tracked `Child` --
/// confirmed live that killing only that one process left the booted JVM running as an orphan,
/// still bound to its port. On Windows, closing the job (with kill-on-close already set) takes
/// the JVM down with it; the explicit `child.kill()` is a redundant fallback for when the job
/// could not be created. On Unix, the whole process group gets SIGKILL.
pub async fn stop_running_process(mut proc: RunningProcess) -> Result<(), String> {
    #[cfg(unix)]
    {
        if let Some(pid) = proc.child.id() {
            unsafe {
                libc::kill(-(pid as i32), libc::SIGKILL);
            }
        }
    }
    #[cfg(windows)]
    {
        drop(proc.job.take());
    }
    let _ = proc.child.kill().await;
    Ok(())
}

#[cfg(test)]
mod fake_ai_tests {
    use super::*;

    fn args(list: &[&str]) -> Vec<String> {
        list.iter().map(|a| a.to_string()).collect()
    }

    #[test]
    fn every_ai_fixture_parses_and_answers_ok_where_captured_ok() {
        for (name, text) in [("providers", FIXTURE_AI_PROVIDERS), ("models", FIXTURE_AI_MODELS),
                             ("presets", FIXTURE_AI_PRESETS), ("bindings", FIXTURE_AI_BINDINGS),
                             ("usage", FIXTURE_AI_USAGE), ("spend", FIXTURE_AI_SPEND), ("detect", FIXTURE_AI_DETECT),
                             ("users report", FIXTURE_AI_USERS_REPORT),
                             ("write", FIXTURE_AI_WRITE_OK), ("validate", FIXTURE_AI_VALIDATE), ("app", FIXTURE_AI_APP)] {
            let value: Value = serde_json::from_str(text).unwrap_or_else(|e| panic!("{name}: {e}"));
            assert_eq!(value["ok"], true, "{name}");
        }
        let test: Value = serde_json::from_str(FIXTURE_AI_TEST).unwrap();
        assert_eq!(test["ok"], false, "the captured test is a real failure");
    }

    #[test]
    fn a_bare_section_lists_and_an_action_saves() {
        assert_eq!(fake_ai_fixture(&args(&["models", "--provider", "lmstudio", "--json"])), FIXTURE_AI_MODELS);
        assert_eq!(fake_ai_fixture(&args(&["models", "disable", "lmstudio", "x", "--json"])), FIXTURE_AI_WRITE_OK);
        assert_eq!(fake_ai_fixture(&args(&["users", "report", "--json"])), FIXTURE_AI_USERS_REPORT);
        assert_eq!(fake_ai_fixture(&args(&["spend", "--json"])), FIXTURE_AI_SPEND);
        assert_eq!(fake_ai_fixture(&args(&["spend", "cap", "20", "--json"])), FIXTURE_AI_WRITE_OK);
        assert_eq!(fake_ai_fixture(&args(&["bind", "prompter", "deep", "--json"])), FIXTURE_AI_WRITE_OK);
        assert_eq!(fake_ai_fixture(&args(&["test", "deep", "--json"])), FIXTURE_AI_TEST);
    }
}

/// SUP-2: the process layer. A real child process that fails the way `npdev setup` does -- narration on
/// stderr, a Gradle failure line, a non-zero exit -- must leave that line in the run record, so a
/// "Get help with this error" report quotes the line that broke and not just "setup exited with 1".
#[cfg(test)]
mod process_layer_tests {
    use super::*;

    fn find_python() -> Option<PathBuf> {
        for name in ["python", "python3"] {
            if std::process::Command::new(name).arg("--version").output().map(|o| o.status.success()).unwrap_or(false) {
                return Some(PathBuf::from(name));
            }
        }
        None
    }

    fn tracked(python: &PathBuf, code: &str) -> RunningProcess {
        let child = Command::new(python).args(["-c", code]).spawn().expect("python starts");
        RunningProcess {
            child,
            #[cfg(windows)]
            job: None,
        }
    }

    /// Found on the real window: an app this window started refused to boot (the schema guard, on purpose), and its
    /// dead process stayed in the table, so every later start said "already running" and nothing ever ran.
    #[tokio::test]
    async fn a_process_that_has_exited_does_not_count_as_a_running_app() {
        let Some(python) = find_python() else {
            eprintln!("SKIPPED: no python on PATH");
            return;
        };
        let mut running = std::collections::HashMap::new();
        assert!(!holds_live_process(&mut running, "nothing"), "an unknown app holds nothing");

        let mut gone = tracked(&python, "pass");
        gone.child.wait().await.expect("exits at once");
        running.insert("gone".to_string(), gone);
        assert!(!holds_live_process(&mut running, "gone"), "an exited process is not a running app");
        assert!(!running.contains_key("gone"), "and it is forgotten, so the next start is not refused");

        running.insert("alive".to_string(), tracked(&python, "import time; time.sleep(60)"));
        assert!(holds_live_process(&mut running, "alive"), "a live process is held");
        assert!(running.contains_key("alive"), "and stays in the table");
        let mut alive = running.remove("alive").unwrap();
        alive.child.kill().await.ok();
    }

    #[tokio::test]
    async fn a_failing_setup_leaves_the_failing_gradle_line_in_the_report() {
        let _serial = crate::runs::serial_test_guard();
        let Some(python) = find_python() else {
            eprintln!("SKIPPED: no python on PATH");
            return;
        };
        let dir = std::env::temp_dir().join(format!("npdev-sup2-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let script = dir.join("fake_npdev_cli.py");
        std::fs::write(
            &script,
            "import sys\n\
             print('npdev setup: [1/3] building Kernel/Contract runtime jars', file=sys.stderr)\n\
             print('> Task :kernel:compileJava FAILED', file=sys.stderr)\n\
             print('FAILURE: Build failed with an exception. password=hunter-two-secret', file=sys.stderr)\n\
             print('{\"ok\": false}')\n\
             sys.exit(1)\n",
        )
        .unwrap();

        let result = crate::runs::recorded("npdev-setup", async {
            run_setup_streaming_with(python, script.clone(), None, |_| {}, |_| {}).await
        })
        .await;
        assert!(result.is_err(), "the fake setup exits 1");
        // the stderr drain runs on a spawned task; give it a moment to finish the last lines
        tokio::time::sleep(std::time::Duration::from_millis(300)).await;

        let rec = crate::runs::latest(Some("npdev-setup")).expect("setup was recorded");
        assert_eq!(rec.exit_code, Some(1));
        assert!(rec.argv.iter().any(|a| a == "setup"), "{:?}", rec.argv);
        let out = crate::support::build_report(crate::support::ReportInputs {
            record: Some(rec),
            operation: "npdev-setup".into(),
            fallback_error: None,
            screen: "install".into(),
            app_dir: None,
            ui_language: "en".into(),
            manager_version: "test".into(),
            source: "test".into(),
            os: "test".into(),
            admin: "no".into(),
            java: "17".into(),
            python: "3".into(),
            known_secrets: vec![],
        });
        assert!(out.text.contains("kernel:compileJava FAILED"), "{}", out.text);
        assert!(out.text.contains("FAILURE: Build failed"), "{}", out.text);
        assert!(!out.text.contains("hunter-two-secret"), "{}", out.text);
        let _ = std::fs::remove_dir_all(&dir);
    }
}

/// "Use a browser AI": the ask, the app's model and the pasted answer reach the CLI in temporary files,
/// never on its command line, and those files are gone when the call returns. A real child process (a
/// stand-in CLI that echoes what it was given) proves it; the CLI's own tests prove the answers.
#[cfg(test)]
mod relay_pipe_tests {
    use super::*;

    fn find_python() -> Option<PathBuf> {
        for name in ["python", "python3"] {
            if std::process::Command::new(name).arg("--version").output().map(|o| o.status.success()).unwrap_or(false) {
                return Some(PathBuf::from(name));
            }
        }
        None
    }

    /// A stand-in `npdev_cli.py`: prints its argv and the content of whatever files it was pointed at.
    fn write_echo_cli(dir: &Path) -> PathBuf {
        std::fs::create_dir_all(dir).unwrap();
        let script = dir.join("echo_cli.py");
        std::fs::write(
            &script,
            "import json, sys\n\
             a = sys.argv[1:]\n\
             def val(flag):\n\
             \x20   return a[a.index(flag) + 1] if flag in a else None\n\
             def read(flag):\n\
             \x20   path = val(flag)\n\
             \x20   return open(path, encoding='utf-8').read() if path else None\n\
             print(json.dumps({'ok': True, 'argv': a, 'ask': read('--ask-file'), 'model': read('--model-file'),\n\
             \x20                'text': read('--text-file'), 'errors': read('--errors-file'),\n\
             \x20                'files': [val(f) for f in ('--ask-file', '--model-file', '--text-file', '--errors-file') if val(f)]}))\n",
        )
        .unwrap();
        script
    }

    fn scratch(name: &str) -> PathBuf {
        std::env::temp_dir().join(format!("npdev-relay-test-{name}-{}", std::process::id()))
    }

    #[tokio::test]
    async fn the_ask_and_the_model_travel_in_files_that_are_removed_afterwards() {
        let Some(python) = find_python() else {
            eprintln!("SKIPPED: no python on PATH");
            return;
        };
        if fake_mode() {
            eprintln!("SKIPPED: stub mode serves fixtures");
            return;
        }
        let dir = scratch("prompt");
        let script = write_echo_cli(&dir);
        let ask = "Adicione o campo situação aos pedidos — é urgente";
        let model = "{ \"namespace\": \"t.orders\" }";
        let result = run_relay_prompt(&python, &script, None, "change", ask, Some(model), "Portuguese (Brazil)")
            .await
            .expect("the stand-in CLI answers");
        assert_eq!(result["ask"], ask, "the ask arrives intact, accents included");
        assert_eq!(result["model"], model);
        let argv = result["argv"].as_array().unwrap().iter().map(|v| v.as_str().unwrap().to_string()).collect::<Vec<_>>();
        assert_eq!(&argv[..3], ["ai", "relay", "prompt"], "{argv:?}");
        assert!(argv.iter().any(|a| a == "--language") && argv.iter().any(|a| a == "Portuguese (Brazil)"), "{argv:?}");
        assert!(argv.iter().any(|a| a == "--intent") && argv.iter().any(|a| a == "change"), "{argv:?}");
        assert!(!argv.iter().any(|a| a.contains("situação") || a.contains("namespace")), "no content on argv: {argv:?}");
        for file in result["files"].as_array().unwrap() {
            assert!(!Path::new(file.as_str().unwrap()).exists(), "temporary file left behind: {file}");
        }
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn a_pasted_answer_travels_in_a_file_with_its_code_and_round() {
        let Some(python) = find_python() else {
            eprintln!("SKIPPED: no python on PATH");
            return;
        };
        if fake_mode() {
            eprintln!("SKIPPED: stub mode serves fixtures");
            return;
        }
        let dir = scratch("ingest");
        let script = write_echo_cli(&dir);
        let answer = "NPDEV-BEGIN K7Q2-1\n{ \"a\": \"ação\" }\nNPDEV-END K7Q2-1 files=1";
        let result = run_relay_ingest_text(&python, &script, None, answer, "K7Q2", Some(1), Some("paste"))
            .await
            .expect("the stand-in CLI answers");
        assert_eq!(result["text"], answer);
        let argv = result["argv"].as_array().unwrap().iter().map(|v| v.as_str().unwrap().to_string()).collect::<Vec<_>>();
        assert_eq!(&argv[..3], ["ai", "relay", "ingest"], "{argv:?}");
        assert!(argv.windows(2).any(|w| w == ["--code", "K7Q2"]) && argv.windows(2).any(|w| w == ["--round", "1"]), "{argv:?}");
        assert!(argv.windows(2).any(|w| w == ["--source", "paste"]), "the way it arrived is passed on: {argv:?}");
        assert!(!argv.iter().any(|a| a.contains("NPDEV-BEGIN")), "the answer is not on argv: {argv:?}");
        for file in result["files"].as_array().unwrap() {
            assert!(!Path::new(file.as_str().unwrap()).exists(), "temporary file left behind: {file}");
        }
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn nothing_odd_reaches_the_command_line() {
        if fake_mode() {
            return;
        }
        let python = Path::new("python");
        let cli = Path::new("never-run.py");
        assert!(run_relay_prompt(python, cli, None, "format-the-disk", "x", None, "English").await.is_err());
        assert!(run_relay_prompt(python, cli, None, "create", "x", None, "--json").await.is_err());
        assert!(run_relay_ingest_text(python, cli, None, "x", "--json", None, None).await.is_err());
        assert!(run_relay_ingest_text(python, cli, None, "x", "", None, None).await.is_err());
        assert!(run_relay_ingest_text(python, cli, None, "x", "K7Q2", None, Some("--json")).await.is_err());
    }

    fn argv_of(result: &Value) -> Vec<String> {
        result["argv"].as_array().unwrap().iter().map(|v| v.as_str().unwrap().to_string()).collect()
    }

    fn has_pair(argv: &[String], flag: &str, value: &str) -> bool {
        argv.windows(2).any(|w| w[0] == flag && w[1] == value)
    }

    #[test]
    fn a_dev_failure_carries_its_last_lines_without_the_apps_key() {
        use serde_json::json;
        let mut tail = std::collections::VecDeque::new();
        for n in 0..50 {
            keep_why(&mut tail, &format!("line {n}"));
        }
        keep_why(&mut tail, "  07:36:27  X-Api-Key: 40774578327a17473f9462926a08a5d5  (saved to secrets)");
        keep_why(&mut tail, "  07:36:27  Open http://localhost:8295/#npdev-key=40774578327a1747");
        keep_why(&mut tail, "");
        keep_why(&mut tail, "  FAILED after 20.2s");
        assert_eq!(tail.len(), WHY_LINES);
        assert_eq!(tail.back().map(String::as_str), Some("  FAILED after 20.2s"));
        assert!(!tail.iter().any(|line| line.contains("40774578")), "{tail:?}");
        assert!(tells_a_failure(&json!({ "kind": "result", "result": "FAILED" })));
        assert!(tells_a_failure(&json!({ "kind": "down", "reason": "the app stopped" })));
        assert!(!tells_a_failure(&json!({ "kind": "result", "result": "ok" })));
        assert!(!tells_a_failure(&json!({ "kind": "phase", "phase": "build" })));
    }

    #[tokio::test]
    async fn the_starter_picked_in_new_app_reaches_init_as_from() {
        let Some(python) = find_python() else {
            eprintln!("SKIPPED: no python on PATH");
            return;
        };
        if fake_mode() {
            return;
        }
        let dir = scratch("init-from");
        let script = write_echo_cli(&dir);
        let init = |starter: Option<&'static str>| run_init(&python, &script, None, "D:/apps/shop/shop", None, None, None, None, None, false, starter);
        let from = argv_of(&init(Some("starter-shop")).await.expect("echo CLI answers"));
        assert!(has_pair(&from, "--from", "starter-shop"), "{from:?}");
        let basic = argv_of(&init(None).await.expect("echo CLI answers"));
        assert!(!basic.iter().any(|a| a == "--from"), "the basic app is plain `init`: {basic:?}");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn only_an_exact_part_and_version_reaches_the_command_line_as_a_publish_confirmation() {
        let Some(python) = find_python() else {
            eprintln!("SKIPPED: no python on PATH");
            return;
        };
        if fake_mode() {
            return;
        }
        let dir = scratch("push");
        let script = write_echo_cli(&dir);
        let ok = run_pack_push(&python, &script, None, "some/part", "some/npr", false, Some("ratings@1.0.0"), "Portuguese (Brazil)").await.expect("echo CLI answers");
        let argv = argv_of(&ok);
        assert!(has_pair(&argv, "--confirm-public", "ratings@1.0.0") && !argv.iter().any(|a| a == "--dry-run"), "{argv:?}");
        assert!(has_pair(&argv, "--language", "Portuguese (Brazil)"), "the summary must be asked for in the person's language: {argv:?}");
        let dry = argv_of(&run_pack_push(&python, &script, None, "some/part", "some/npr", true, None, "English").await.unwrap());
        assert!(dry.iter().any(|a| a == "--dry-run") && !dry.iter().any(|a| a == "--confirm-public"), "{dry:?}");
        for bad in ["", "ratings", "ratings@1.0", "ratings@1.0.0 --json", "-x@1.0.0", "ratings@a.b.c", "../x@1.0.0", "ratings@1.0.0;x"] {
            assert!(run_pack_push(&python, &script, None, "p", "n", false, Some(bad), "English").await.is_err(), "accepted {bad:?}");
        }
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn a_pack_conversation_sends_the_ask_in_a_file_and_the_part_as_flags() {
        let Some(python) = find_python() else {
            eprintln!("SKIPPED: no python on PATH");
            return;
        };
        if fake_mode() {
            eprintln!("SKIPPED: stub mode serves fixtures");
            return;
        }
        let dir = scratch("start-pack");
        let script = write_echo_cli(&dir);
        let result = run_relay_start_pack(&python, &script, None, "avaliações de corridas", "ratings", Some("some/pack.json"), None, "Portuguese (Brazil)")
            .await
            .expect("the stand-in CLI answers");
        let argv = argv_of(&result);
        assert!(has_pair(&argv, "--intent", "pack") && has_pair(&argv, "--pack-id", "ratings"), "{argv:?}");
        assert!(has_pair(&argv, "--from-pack", "some/pack.json"), "{argv:?}");
        assert!(!argv.iter().any(|a| a.contains("avalia")), "no content on argv: {argv:?}");
        for bad in ["", "Ratings", "-x", "a b", "1abc", "a;b", "../x"] {
            assert!(run_relay_start_pack(&python, &script, None, "x", bad, None, None, "English").await.is_err(), "accepted {bad:?}");
        }
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn a_started_session_sends_the_ask_and_the_errors_in_files_and_the_rest_as_flags() {
        let Some(python) = find_python() else {
            eprintln!("SKIPPED: no python on PATH");
            return;
        };
        if fake_mode() {
            eprintln!("SKIPPED: stub mode serves fixtures");
            return;
        }
        let dir = scratch("start");
        let script = write_echo_cli(&dir);
        let ask = "Corrija o pedido — não abre";
        let errors = "ERROR: falha ao compilar a ação";
        let result = run_relay_start(
            &python, &script, None, "fix", ask, Some("some/app"), Some("Loja"), Some("claude"), "Portuguese (Brazil)", true, Some(errors),
        )
        .await
        .expect("the stand-in CLI answers");
        assert_eq!(result["ask"], ask);
        assert_eq!(result["errors"], errors);
        let argv = argv_of(&result);
        assert_eq!(&argv[..3], ["ai", "relay", "start"], "{argv:?}");
        assert!(has_pair(&argv, "--intent", "fix") && has_pair(&argv, "--app-dir", "some/app"), "{argv:?}");
        assert!(has_pair(&argv, "--new-app-name", "Loja") && has_pair(&argv, "--target", "claude"), "{argv:?}");
        assert!(has_pair(&argv, "--language", "Portuguese (Brazil)") && argv.iter().any(|a| a == "--interview"), "{argv:?}");
        assert!(has_pair(&argv, "--phase", "f4"), "a fix of an app asks for phase f4: {argv:?}");
        assert_eq!(argv.last().map(String::as_str), Some("--json"), "{argv:?}");
        assert!(!argv.iter().any(|a| a.contains("Corrija") || a.contains("compilar")), "no content on argv: {argv:?}");
        for file in result["files"].as_array().unwrap() {
            assert!(!Path::new(file.as_str().unwrap()).exists(), "temporary file left behind: {file}");
        }
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn dropped_files_reach_the_cli_as_repeated_file_flags() {
        let Some(python) = find_python() else {
            eprintln!("SKIPPED: no python on PATH");
            return;
        };
        if fake_mode() {
            eprintln!("SKIPPED: stub mode serves fixtures");
            return;
        }
        let dir = scratch("ingest-file");
        let script = write_echo_cli(&dir);
        let files = vec!["downloads/answer one.zip".to_string(), "downloads/model.json".to_string()];
        let result = run_relay_ingest_file(&python, &script, None, &files, "K7Q2", Some(2), Some("drop"))
            .await
            .expect("the stand-in CLI answers");
        let argv = argv_of(&result);
        assert_eq!(&argv[..3], ["ai", "relay", "ingest"], "{argv:?}");
        assert!(has_pair(&argv, "--file", "downloads/answer one.zip") && has_pair(&argv, "--file", "downloads/model.json"), "{argv:?}");
        assert!(has_pair(&argv, "--code", "K7Q2") && has_pair(&argv, "--round", "2") && has_pair(&argv, "--source", "drop"), "{argv:?}");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn the_session_verbs_reach_the_cli_with_their_own_flags() {
        let Some(python) = find_python() else {
            eprintln!("SKIPPED: no python on PATH");
            return;
        };
        if fake_mode() {
            eprintln!("SKIPPED: stub mode serves fixtures");
            return;
        }
        let dir = scratch("verbs");
        let script = write_echo_cli(&dir);

        let status = argv_of(&run_relay_status(&python, &script, None, "K7Q2").await.unwrap());
        assert_eq!(status, ["ai", "relay", "status", "--code", "K7Q2", "--json"]);
        let list = argv_of(&run_relay_list(&python, &script, None).await.unwrap());
        assert_eq!(list, ["ai", "relay", "list", "--json"]);
        let abort = argv_of(&run_relay_abort(&python, &script, None, "K7Q2").await.unwrap());
        assert_eq!(abort, ["ai", "relay", "abort", "--code", "K7Q2", "--json"]);

        let undo = argv_of(&run_relay_undo(&python, &script, None, "K7Q2", false).await.unwrap());
        assert_eq!(undo, ["ai", "relay", "undo", "--code", "K7Q2", "--json"]);
        let forced = argv_of(&run_relay_undo(&python, &script, None, "K7Q2", true).await.unwrap());
        assert_eq!(forced, ["ai", "relay", "undo", "--code", "K7Q2", "--force", "--json"]);

        let removed = argv_of(&run_relay_remove_code(&python, &script, None, "C:/apps/Shop", "web/hello.js").await.unwrap());
        assert_eq!(removed, ["ai", "relay", "remove-code", "--app", "C:/apps/Shop", "--path", "web/hello.js", "--json"]);
        for bad in ["", "../x", "/etc/passwd", "a//b", "-rf", "web/hello js", "web\\hello.js", "web/./x.js", "x;y"] {
            assert!(run_relay_remove_code(&python, &script, None, "C:/apps/Shop", bad).await.is_err(), "remove-code accepted {bad:?}");
        }
        assert!(run_relay_remove_code(&python, &script, None, "-app", "web/hello.js").await.is_err());

        let confirmed = vec!["REMOVAL:field:Customer.lastName".to_string(), "RENAME:field:Order.situação".to_string()];
        let apply = argv_of(&run_relay_apply(&python, &script, None, "K7Q2", Some(2), &confirmed, Some("apps")).await.unwrap());
        assert_eq!(&apply[..5], ["ai", "relay", "apply", "--code", "K7Q2"], "{apply:?}");
        assert!(has_pair(&apply, "--round", "2") && has_pair(&apply, "--parent-dir", "apps"), "{apply:?}");
        assert!(
            has_pair(&apply, "--confirm-warning", "REMOVAL:field:Customer.lastName") && has_pair(&apply, "--confirm-warning", "RENAME:field:Order.situação"),
            "{apply:?}"
        );
        let bare = argv_of(&run_relay_apply(&python, &script, None, "K7Q2", None, &[], None).await.unwrap());
        assert_eq!(bare, ["ai", "relay", "apply", "--code", "K7Q2", "--json"]);

        // REG-321: only the removals ticked become the itemized acknowledgment; a rename is not one.
        let items = removal_items_from_codes(&confirmed);
        assert_eq!(items, ["Customer.lastName"]);
        let upgrade = argv_of(&run_upgrade_app(&python, &script, None, "apps/Shop", Some("apps/Shop/model.json"), &items).await.unwrap());
        assert_eq!(&upgrade[..3], ["upgrade", "--app", "apps/Shop"], "{upgrade:?}");
        assert!(upgrade.contains(&"--stop".to_string()) && upgrade.contains(&"--allow-destructive".to_string()), "{upgrade:?}");
        assert!(has_pair(&upgrade, "--ack-items", "Customer.lastName") && has_pair(&upgrade, "--model", "apps/Shop/model.json"), "{upgrade:?}");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn an_upgrade_is_never_run_without_a_ticked_removal() {
        if fake_mode() {
            return;
        }
        let python = Path::new("python");
        let cli = Path::new("never-run.py");
        assert!(run_upgrade_app(python, cli, None, "apps/Shop", None, &[]).await.is_err(), "an empty list is a blanket yes");
        assert!(run_upgrade_app(python, cli, None, "apps/Shop", None, &["--force".to_string()]).await.is_err());
        assert!(run_upgrade_app(python, cli, None, "apps/Shop", None, &["A,B".to_string()]).await.is_err());
        assert!(run_upgrade_app(python, cli, None, "--app", None, &["A".to_string()]).await.is_err());
        assert!(removal_items_from_codes(&["RENAME:field:Order.a>b".to_string(), "CHANGE_SETTINGS".to_string()]).is_empty());
    }

    #[tokio::test]
    async fn nothing_odd_reaches_the_command_line_from_the_session_verbs() {
        if fake_mode() {
            return;
        }
        let python = Path::new("python");
        let cli = Path::new("never-run.py");
        for bad in ["", "--json", "AB CD", "K7Q2;rm", "WAYTOOLONGACODEFORASESSION1"] {
            assert!(run_relay_status(python, cli, None, bad).await.is_err(), "status accepted {bad:?}");
            assert!(run_relay_abort(python, cli, None, bad).await.is_err(), "abort accepted {bad:?}");
            assert!(run_relay_undo(python, cli, None, bad, false).await.is_err(), "undo accepted {bad:?}");
            assert!(run_relay_apply(python, cli, None, bad, None, &[], None).await.is_err(), "apply accepted {bad:?}");
            assert!(run_relay_ingest_file(python, cli, None, &["a.json".to_string()], bad, None, None).await.is_err());
        }
        let ok_files = ["a.json".to_string()];
        assert!(run_relay_ingest_file(python, cli, None, &[], "K7Q2", None, None).await.is_err(), "no files");
        assert!(run_relay_ingest_file(python, cli, None, &["--code".to_string()], "K7Q2", None, None).await.is_err());
        assert!(run_relay_ingest_file(python, cli, None, &ok_files, "K7Q2", None, Some("--json")).await.is_err());
        assert!(run_relay_ingest_file(python, cli, None, &vec!["x".to_string(); 17], "K7Q2", None, None).await.is_err());
        assert!(run_relay_apply(python, cli, None, "K7Q2", None, &["--force".to_string()], None).await.is_err());
        assert!(run_relay_apply(python, cli, None, "K7Q2", None, &["a b".to_string()], None).await.is_err());
        assert!(run_relay_apply(python, cli, None, "K7Q2", None, &[], Some("--json")).await.is_err());
        let start = |intent: &'static str, app: Option<&'static str>, name: Option<&'static str>, target: Option<&'static str>, lang: &'static str| async move {
            run_relay_start(Path::new("python"), Path::new("never-run.py"), None, intent, "x", app, name, target, lang, false, None).await
        };
        assert!(start("format-the-disk", None, None, None, "English").await.is_err());
        assert!(start("create", None, None, None, "--json").await.is_err());
        assert!(start("create", Some("--json"), None, None, "English").await.is_err());
        assert!(start("create", None, Some("-rf"), None, "English").await.is_err());
        assert!(start("create", None, None, Some("chat gpt"), "English").await.is_err());
        assert!(start("create", None, None, Some("-x"), "English").await.is_err());
    }

    #[test]
    fn a_warning_code_and_a_new_apps_name_have_to_be_one_plain_token() {
        // The codes the CLI really prints (see the removal fixture), accents included.
        for ok in ["REMOVAL:field:Customer.lastName", "RENAME:field:Order.situação", "SECURITY_CHANGE", "a-b_c"] {
            assert!(check_relay_warning_code(ok).is_ok(), "{ok}");
        }
        let long_code = "A".repeat(201);
        for bad in ["", "--force", "-x", "a b", "a;b", "a\"b", "a/b", "a\\b", "x\0y", long_code.as_str()] {
            assert!(check_relay_warning_code(bad).is_err(), "{bad:?}");
        }
        for ok in ["Shop", "Bike-shop", "oficina_2", "Oficina-de-bicicletas", "Mercadão"] {
            assert!(check_relay_app_name(ok).is_ok(), "{ok}");
        }
        // The CLI joins this to a parent folder: nothing that is more than one plain name gets through.
        let long_name = "A".repeat(61);
        for bad in ["", ".", "..", "../x", "a/b", "a\\b", "C:x", "D:\\x", "-x", ".hidden", "a b", "a.b", "x\0y", long_name.as_str()] {
            assert!(check_relay_app_name(bad).is_err(), "{bad:?}");
        }
    }

    #[test]
    fn stub_mode_walks_every_outcome_from_a_marker() {
        let outcome = |marker: &str| serde_json::from_str::<Value>(relay_ingest_stub(marker)).unwrap()["outcome"].as_str().unwrap().to_string();
        assert_eq!(outcome("anything"), "PARSED");
        assert_eq!(outcome("x STUB-TRUNCATED x"), "TRUNCATED");
        assert_eq!(outcome("STUB-NEEDS-FIX"), "NEEDS_FIX");
        for marker in ["STUB-READY", "STUB-REMOVAL", "STUB-RENAME", "STUB-CREATE"] {
            assert_eq!(outcome(marker), "READY", "{marker}");
        }
    }

    #[test]
    fn the_managers_language_picks_the_ais_language() {
        assert_eq!(relay_language_name("pt"), "Portuguese (Brazil)");
        assert_eq!(relay_language_name("pt-BR"), "Portuguese (Brazil)");
        assert_eq!(relay_language_name("en"), "English");
        assert_eq!(relay_language_name(""), "English");
        assert_eq!(relay_language_name("de"), "English");
    }

    #[test]
    fn the_relay_fixtures_are_what_the_screens_expect() {
        let prompt: Value = serde_json::from_str(FIXTURE_RELAY_PROMPT).unwrap();
        assert_eq!(prompt["ok"], true);
        assert!(prompt["prompt"].as_str().unwrap().starts_with("NPDEV-PROMPT "), "the composed text starts with its marker");
        let code = prompt["code"].as_str().unwrap();
        let parsed: Value = serde_json::from_str(FIXTURE_RELAY_INGEST_PARSED).unwrap();
        assert_eq!(parsed["outcome"], "PARSED");
        assert_eq!(parsed["session"]["expected"], code, "the captured answer belongs to the captured prompt's session");
        assert!(parsed["files"].as_array().unwrap().iter().any(|f| f["path"] == "model.json" && f["content"].is_string()));
        let truncated: Value = serde_json::from_str(FIXTURE_RELAY_INGEST_TRUNCATED).unwrap();
        assert_eq!(truncated["outcome"], "TRUNCATED");
    }

    #[test]
    fn the_session_fixtures_are_one_session_the_screens_can_follow() {
        let prompt: Value = serde_json::from_str(FIXTURE_RELAY_PROMPT).unwrap();
        let code = prompt["code"].as_str().unwrap();
        let status: Value = serde_json::from_str(FIXTURE_RELAY_STATUS).unwrap();
        assert_eq!(status["ok"], true);
        assert_eq!(status["session"]["code"], code, "status describes the session the prompt opened");
        assert_eq!(status["session"]["state"], "waiting-answer");
        assert_eq!(status["session"]["rounds"][0]["round"], 1);
        let list: Value = serde_json::from_str(FIXTURE_RELAY_LIST).unwrap();
        assert_eq!(list["sessions"][0]["code"], code);
        for (text, outcome) in [
            (FIXTURE_RELAY_INGEST_READY_CREATE, "READY"),
            (FIXTURE_RELAY_INGEST_READY_CHANGE, "READY"),
            (FIXTURE_RELAY_INGEST_READY_REMOVAL, "READY"),
            (FIXTURE_RELAY_INGEST_READY_RENAME, "READY"),
            (FIXTURE_RELAY_INGEST_NEEDS_FIX, "NEEDS_FIX"),
        ] {
            let ingest: Value = serde_json::from_str(text).unwrap();
            assert_eq!(ingest["outcome"], outcome);
            assert_eq!(ingest["session"]["expected"], code, "every captured answer belongs to the one captured session");
            assert!(!text.contains("dev1m") && !text.contains("scratchpad"), "a fixture carries a real machine path");
        }
        let removal: Value = serde_json::from_str(FIXTURE_RELAY_INGEST_READY_REMOVAL).unwrap();
        let needs: Vec<&str> = removal["preview"]["warnings"]
            .as_array()
            .unwrap()
            .iter()
            .filter(|w| w["needsConfirmation"] == true)
            .map(|w| w["code"].as_str().unwrap())
            .collect();
        assert_eq!(needs, ["REMOVAL:field:Customer.firstName"], "the capture the blocked-removal checks rely on");
        assert!(needs.iter().all(|c| check_relay_warning_code(c).is_ok()), "a real warning code passes the pipe's own check");
        assert_eq!(removal["preview"]["needsSchemaAcknowledgment"], true, "a removal says the app will want its own acknowledgment");
        let rename: Value = serde_json::from_str(FIXTURE_RELAY_INGEST_READY_RENAME).unwrap();
        let renames: Vec<&str> = rename["preview"]["warnings"]
            .as_array()
            .unwrap()
            .iter()
            .filter(|w| w["needsConfirmation"] == true)
            .map(|w| w["code"].as_str().unwrap())
            .collect();
        assert_eq!(renames, ["RENAME:field:Customer.firstName>givenName"], "the capture the confirm-box checks rely on");
        assert!(renames.iter().all(|c| check_relay_warning_code(c).is_ok()), "a real RENAME code (it carries a `>`) passes the pipe's own check");
        assert_ne!(rename["preview"]["needsSchemaAcknowledgment"], true, "a rename keeps the data: nothing for the app to acknowledge");
        let needs_fix: Value = serde_json::from_str(FIXTURE_RELAY_INGEST_NEEDS_FIX).unwrap();
        assert!(needs_fix["next"]["prompt"].as_str().unwrap().starts_with("NPDEV-PROMPT "), "the message to copy back");
        let apply: Value = serde_json::from_str(FIXTURE_RELAY_APPLY).unwrap();
        assert_eq!(apply["ok"], true);
        assert_eq!(apply["code"], code);
        assert!(apply["backupPath"].is_string(), "a change is applied with a backup, so there is something to undo");
        let undo: Value = serde_json::from_str(FIXTURE_RELAY_UNDO).unwrap();
        assert_eq!((undo["ok"].clone(), undo["code"].clone()), (Value::Bool(true), Value::String(code.to_string())));
        let abort: Value = serde_json::from_str(FIXTURE_RELAY_ABORT).unwrap();
        assert_eq!(abort["state"], "abandoned");
        let targets: Value = serde_json::from_str(FIXTURE_RELAY_TARGETS).unwrap();
        let listed = targets["targets"].as_array().unwrap();
        assert!(listed.iter().all(|t| t["url"].is_null() || t["url"].as_str().unwrap().starts_with("https://")), "only https addresses");
        let chosen: Value = serde_json::from_str(FIXTURE_RELAY_TARGET_CHOSEN).unwrap();
        let big: Value = serde_json::from_str(FIXTURE_RELAY_TARGET_CHOSEN_BIG).unwrap();
        assert_eq!((chosen["code"].clone(), big["code"].clone()), (Value::String(code.to_string()), Value::String(code.to_string())));
        assert_eq!((chosen["fits"].clone(), big["fits"].clone()), (Value::Bool(true), Value::Bool(false)), "the same prompt fits one chat, not the other");
        assert_eq!(chosen["chars"].as_u64().unwrap() as usize, prompt["prompt"].as_str().unwrap().chars().count(), "sizes belong to the captured prompt");
        let attachment: Value = serde_json::from_str(FIXTURE_RELAY_ATTACHMENT).unwrap();
        assert!(attachment["chatMessage"].as_str().unwrap().contains("attached file"));
        for text in [FIXTURE_RELAY_TARGETS, FIXTURE_RELAY_TARGET_CHOSEN, FIXTURE_RELAY_TARGET_CHOSEN_BIG, FIXTURE_RELAY_ATTACHMENT] {
            assert!(!text.contains("dev1m") && !text.contains("scratchpad"), "a fixture carries a real machine path");
        }
        for text in [FIXTURE_RELAY_STATUS, FIXTURE_RELAY_LIST, FIXTURE_RELAY_APPLY, FIXTURE_RELAY_UNDO, FIXTURE_RELAY_ABORT] {
            assert!(!text.contains("dev1m") && !text.contains("scratchpad"), "a fixture carries a real machine path");
        }
    }
}
