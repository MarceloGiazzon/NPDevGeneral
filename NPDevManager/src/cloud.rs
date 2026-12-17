//! "Publish online": `npdev host deploy --api`, run by the window (Deploy to Cloud, phase 2.3).
//!
//! The same standing rule as `npdev.rs`: everything that DECIDES -- what to create on Render, Neon and
//! GitHub, what to refuse, what to undo when a step fails -- lives in the CLI, where a terminal user has
//! it too. This file only does what a CLI cannot do for a window:
//!
//! * keep the three account keys in the operating system's credential store (`secrets.rs`, scope
//!   `deploy`, environment `prod`, ids `render`/`neon`/`github`), and hand them to the child process
//!   through its ENVIRONMENT -- a key on an argv is readable by every process listing on the machine,
//!   and a key in the page is one screenshot away from leaking. The UI is told whether a key exists,
//!   never its value;
//! * run one command per app at a time, and narrate it: the CLI's progress lines (`npdev: ...` on
//!   stderr) become `cloud-event` narration, then ONE `cloud-event` "done" carries the CLI's own JSON
//!   document, refusals included -- a refusal is a RESULT with a stable `error.code`, not a transport
//!   error, so the screen can say what to do next in the person's language.
//!
//! A failure of the Manager itself (the CLI cannot start, printed nothing) is also turned into a
//! document -- `error.code` `MANAGER_ERROR` -- so the screen has exactly one shape to render.

use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Mutex, OnceLock};

use serde_json::{json, Value};
use tauri::{AppHandle, Emitter};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, BufReader};

use crate::{npdev, runs, secrets};

/// Where the three keys live in the OS credential store: account `deploy/prod/<provider>`.
pub const SCOPE: &str = "deploy";
pub const ENV: &str = "prod";
const PROVIDERS: [&str; 3] = ["render", "neon", "github"];
const ACTIONS: [&str; 5] = ["deploy", "status", "suspend", "resume", "destroy"];
/// The id in `ui/support-intents.json`; a failed publish shows on Home with a "Get help" link.
const OPERATION: &str = "publish-online";

const FIXTURE_STATUS: &str = include_str!("../fixtures/host-cloud-status.json");
const FIXTURE_PLAN: &str = include_str!("../fixtures/host-cloud-plan.json");
const FIXTURE_DONE: &str = include_str!("../fixtures/host-cloud-done.json");
const FIXTURE_NEEDS_OWNER: &str = include_str!("../fixtures/host-cloud-error-needs-owner.json");
const FIXTURE_DESTROY_NAME: &str = include_str!("../fixtures/host-cloud-destroy-name.json");

// ---------------------------------------------------------------------------------------------
// The keys
// ---------------------------------------------------------------------------------------------

/// `render` / `neon` / `github`, or a refusal -- the id is part of the credential-store account name, so
/// it is never taken from the page as-is.
pub fn provider_id(raw: &str) -> Result<&'static str, String> {
    let wanted = raw.trim().to_ascii_lowercase();
    PROVIDERS
        .iter()
        .copied()
        .find(|p| *p == wanted)
        .ok_or_else(|| "the provider must be render, neon or github".to_string())
}

/// The variable the CLI reads the provider's key from (`npdev_host_cloud_cli.py`).
fn env_var(provider: &str) -> &'static str {
    match provider {
        "render" => "NPDEV_RENDER_API_KEY",
        "neon" => "NPDEV_NEON_API_KEY",
        _ => "NPDEV_GITHUB_TOKEN",
    }
}

/// The name the Credentials screen shows for the saved key.
pub fn key_label(provider: &str) -> &'static str {
    match provider {
        "render" => "Render API key (Publish online)",
        "neon" => "Neon API key (Publish online)",
        _ => "GitHub token (Publish online)",
    }
}

/// A pasted key, ready to store: trimmed, one token, no whitespace or control characters inside (a key
/// with a line break in it is a paste accident, and one that reaches an environment block is a bug).
/// The message never contains the value.
pub fn clean_key(raw: &str) -> Result<String, String> {
    let value = raw.trim();
    if value.is_empty() {
        return Err("the key is empty".to_string());
    }
    if value.chars().count() > 512 {
        return Err("that is too long to be a key".to_string());
    }
    if value.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return Err("a key has no spaces or line breaks: copy it again, on its own".to_string());
    }
    Ok(value.to_string())
}

static FAKE_KEYS: OnceLock<Mutex<HashSet<String>>> = OnceLock::new();

/// Fake mode keeps the keys in memory (never the real credential store). `NPDEV_MANAGER_FAKE_CLOUD_KEYS`
/// (a comma list, e.g. `render,neon`) says which ones start as saved; default none.
fn fake_keys() -> &'static Mutex<HashSet<String>> {
    FAKE_KEYS.get_or_init(|| {
        let start = std::env::var("NPDEV_MANAGER_FAKE_CLOUD_KEYS").unwrap_or_default();
        Mutex::new(start.split(',').map(|s| s.trim().to_string()).filter(|s| !s.is_empty()).collect())
    })
}

pub fn fake_key_set(provider: &str, present: bool) {
    let mut keys = fake_keys().lock().expect("lock poisoned");
    if present {
        keys.insert(provider.to_string());
    } else {
        keys.remove(provider);
    }
}

fn has_key(provider: &str) -> bool {
    if npdev::fake_mode() {
        fake_keys().lock().expect("lock poisoned").contains(provider)
    } else {
        secrets::has_secret_scoped(SCOPE, Some(ENV), provider)
    }
}

/// `{render, neon, github}`: whether a key is stored. Never the key.
pub fn keys_status() -> Value {
    let mut out = serde_json::Map::new();
    for provider in PROVIDERS {
        out.insert(provider.to_string(), Value::Bool(has_key(provider)));
    }
    Value::Object(out)
}

/// The stored keys as `(variable, value)` pairs for the child's environment: only the ones that exist,
/// so the CLI's own "no key" refusal (with its variable name) is what the person sees for a missing one.
fn stored_env() -> Result<Vec<(String, String)>, String> {
    let mut out = Vec::new();
    for provider in PROVIDERS {
        match secrets::get_secret_scoped(SCOPE, Some(ENV), provider) {
            Ok(Some(value)) if !value.trim().is_empty() => out.push((env_var(provider).to_string(), value.trim().to_string())),
            Ok(_) => {}
            Err(e) => return Err(format!("could not read the {provider} key from this computer's key store: {e}")),
        }
    }
    Ok(out)
}

// ---------------------------------------------------------------------------------------------
// The command line
// ---------------------------------------------------------------------------------------------

#[derive(Debug, Clone, Default)]
pub struct CloudRequest {
    pub app_dir: String,
    pub action: String,
    pub repo: Option<String>,
    pub github_repo: Option<String>,
    pub public: bool,
    pub workspace: Option<String>,
    pub region: Option<String>,
    pub confirm_name: Option<String>,
    pub dry_run: bool,
    pub keep_on_failure: bool,
}

/// One value for the command line. It may not start with `-` (so it can never be read as an option),
/// hold a control character, or -- unless `spaces` -- hold whitespace. The CLI refuses a bad repository
/// address itself (`BAD_REPO_URL`); this is the wall in front of it.
fn plain(what: &str, raw: &str, max: usize, spaces: bool) -> Result<String, String> {
    let value = raw.trim();
    if value.is_empty() {
        return Err(format!("{what} is empty"));
    }
    if value.starts_with('-') {
        return Err(format!("{what} cannot start with a dash"));
    }
    if value.chars().count() > max {
        return Err(format!("{what} is too long"));
    }
    if value.chars().any(|c| c.is_control() || (!spaces && c.is_whitespace())) {
        return Err(format!("{what} has a character that is not allowed"));
    }
    Ok(value.to_string())
}

/// A field the page may leave blank: `None` or only spaces means "not given".
fn optional(raw: &Option<String>, what: &str, max: usize, spaces: bool) -> Result<Option<String>, String> {
    match raw.as_deref().map(str::trim) {
        None | Some("") => Ok(None),
        Some(text) => plain(what, text, max, spaces).map(Some),
    }
}

/// `npdev host deploy --api --json ...`. Every value goes as `--option=value`: a value is never a
/// separate argument, so it cannot be taken for an option whatever it holds. The keys are NOT here.
pub fn build_args(req: &CloudRequest) -> Result<Vec<String>, String> {
    let action = req.action.trim().to_ascii_lowercase();
    if !ACTIONS.contains(&action.as_str()) {
        return Err("the action must be deploy, status, suspend, resume or destroy".to_string());
    }
    let app_dir = plain("the app folder", &req.app_dir, 1024, true)?;
    let mut args: Vec<String> = ["host", "deploy", "--api", "--json"].iter().map(|s| s.to_string()).collect();
    args.push(format!("--app={app_dir}"));
    args.push(format!("--action={action}"));
    if let Some(v) = optional(&req.repo, "the repository address", 300, false)? {
        args.push(format!("--repo={v}"));
    }
    if let Some(v) = optional(&req.github_repo, "the repository name", 100, false)? {
        args.push(format!("--github-repo={v}"));
    }
    if let Some(v) = optional(&req.workspace, "the workspace", 100, false)? {
        args.push(format!("--workspace={v}"));
    }
    if let Some(v) = optional(&req.region, "the region", 50, false)? {
        args.push(format!("--region={v}"));
    }
    if let Some(v) = optional(&req.confirm_name, "the app name", 200, true)? {
        args.push(format!("--confirm-name={v}"));
    }
    if req.public {
        args.push("--public".to_string());
    }
    if req.keep_on_failure {
        args.push("--keep-on-failure".to_string());
    }
    if req.dry_run {
        args.push("--dry-run".to_string());
    }
    Ok(args)
}

// ---------------------------------------------------------------------------------------------
// One at a time per app
// ---------------------------------------------------------------------------------------------

static BUSY: OnceLock<Mutex<HashSet<String>>> = OnceLock::new();

fn busy() -> &'static Mutex<HashSet<String>> {
    BUSY.get_or_init(|| Mutex::new(HashSet::new()))
}

fn busy_key(app_dir: &str) -> String {
    app_dir.trim().trim_end_matches(['\\', '/']).to_lowercase()
}

/// Held for as long as a publish runs for one app; dropping it frees the app.
pub struct Claim(String);

impl Drop for Claim {
    fn drop(&mut self) {
        if let Ok(mut set) = busy().lock() {
            set.remove(&self.0);
        }
    }
}

pub fn claim(app_dir: &str) -> Result<Claim, String> {
    let key = busy_key(app_dir);
    let mut set = busy().lock().expect("lock poisoned");
    if !set.insert(key.clone()) {
        return Err("already running: this app is being published right now".to_string());
    }
    Ok(Claim(key))
}

pub fn is_busy(app_dir: &str) -> bool {
    busy().lock().map(|set| set.contains(&busy_key(app_dir))).unwrap_or(false)
}

// ---------------------------------------------------------------------------------------------
// Running the CLI
// ---------------------------------------------------------------------------------------------

/// A key must never come back out of a child, however it got there. The CLI scrubs what it prints; this
/// is the second wall, on exactly the values this call put in the environment.
fn scrub(text: &str, secrets: &[String]) -> String {
    let mut out = text.to_string();
    for secret in secrets {
        if secret.len() >= 6 {
            out = out.replace(secret.as_str(), "***");
        }
    }
    out
}

/// The CLI's progress lines read `npdev: <text>`; the window shows `<text>`.
fn narration_text(line: &str) -> &str {
    line.strip_prefix("npdev:").map(str::trim_start).unwrap_or(line)
}

/// The CLI's own failure document shape, for a failure that happened before the CLI could speak.
pub fn manager_error_doc(message: &str) -> Value {
    json!({
        "schemaVersion": "npdev-cli-result.v1",
        "command": "host deploy",
        "ok": false,
        "exitCode": 1,
        "error": { "code": "MANAGER_ERROR", "message": message, "fix": "", "details": {} },
    })
}

/// Runs the CLI to its end. `on_line` hears each progress line (without the `npdev: ` prefix) while it
/// runs. The result is the CLI's JSON document -- a refusal (`ok: false`) is an `Ok`; only a CLI that
/// cannot start or prints no document is an `Err`.
///
/// The document is multi-line (`indent=2`), so stdout is read whole; stderr is drained at the same
/// time (a pipe nobody reads stops the child on its next write) and its last lines explain an empty
/// stdout.
pub async fn run_cloud(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    args: &[String],
    env: &[(String, String)],
    mut on_line: impl FnMut(&str) + Send + 'static,
) -> Result<Value, String> {
    let secrets: Vec<String> = env.iter().map(|(_, value)| value.clone()).collect();
    let borrowed: Vec<&str> = args.iter().map(String::as_str).collect();
    let mut command = npdev::build_command(python_exe, npdev_cli, &borrowed, java_home, None);
    for (name, value) in env {
        command.env(name, value);
    }
    let mut argv = vec![python_exe.to_string_lossy().to_string(), npdev_cli.to_string_lossy().to_string()];
    argv.extend(args.iter().cloned());
    runs::note_command(argv, None);
    let sink = runs::sink();
    let mut child = command.spawn().map_err(|e| format!("could not start the publishing command: {e}"))?;
    let mut stdout = child.stdout.take().ok_or("the publishing command has no stdout pipe")?;
    let stderr = child.stderr.take().ok_or("the publishing command has no stderr pipe")?;

    let drain_secrets = secrets.clone();
    let drain = tokio::spawn(async move {
        let mut tail: Vec<String> = Vec::new();
        let mut lines = BufReader::new(stderr).lines();
        while let Ok(Some(line)) = lines.next_line().await {
            let line = scrub(line.trim(), &drain_secrets);
            if line.is_empty() {
                continue;
            }
            sink.stderr(&line);
            on_line(narration_text(&line));
            tail.push(line);
            if tail.len() > 20 {
                tail.remove(0);
            }
        }
        tail
    });

    let mut out = Vec::new();
    let read = stdout.read_to_end(&mut out).await;
    let status = child.wait().await;
    let tail = drain.await.unwrap_or_default();
    read.map_err(|e| format!("could not read the publishing command's answer: {e}"))?;
    let status = status.map_err(|e| format!("could not wait for the publishing command: {e}"))?;
    sink.exit(status.code());

    let text = scrub(&String::from_utf8_lossy(&out), &secrets);
    for line in text.lines() {
        sink.stdout(line);
    }
    if text.trim().is_empty() && tail.iter().any(|l| l.contains("unrecognized arguments")) {
        return Err(
            "the installed NPDev version cannot publish online yet. Install a newer one on the Versions tab, then come back."
                .to_string(),
        );
    }
    npdev::parse_single_json(text.as_bytes(), tail.join("\n").as_bytes(), "host deploy")
}

/// `run_cloud` under the run recorder, so a failed publish shows on Home and "Get help" has its log. A
/// refusal (`ok: false`) is recorded as a failure with the CLI's own message; the document is returned
/// either way.
pub async fn run_recorded(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    args: &[String],
    env: &[(String, String)],
    on_line: impl FnMut(&str) + Send + 'static,
) -> Result<Value, String> {
    let mut document: Option<Value> = None;
    let recorded = runs::recorded(OPERATION, async {
        let doc = run_cloud(python_exe, npdev_cli, java_home, args, env, on_line).await?;
        let verdict = if doc["ok"] == Value::Bool(true) {
            Ok(())
        } else {
            Err(doc["error"]["message"].as_str().unwrap_or("publishing did not finish").to_string())
        };
        document = Some(doc);
        verdict
    })
    .await;
    match (document, recorded) {
        (Some(doc), _) => Ok(doc),
        (None, Err(e)) => Err(e),
        (None, Ok(())) => Err("the publishing command gave no result".to_string()),
    }
}

/// A command that is not a deploy: status, suspend, resume, destroy, or a deploy `--dry-run`. Returns the
/// CLI's document. A real deploy goes through [`start_deploy`].
pub async fn run_once(
    python_exe: &Path,
    npdev_cli: &Path,
    java_home: Option<&str>,
    req: &CloudRequest,
) -> Result<Value, String> {
    let action = req.action.trim().to_ascii_lowercase();
    if action == "deploy" && !req.dry_run {
        return Err("a real deploy starts with host_cloud_deploy_start, not here".to_string());
    }
    let args = build_args(req)?;
    if action != "status" && !req.dry_run && is_busy(&req.app_dir) {
        return Err("already running: this app is being published right now".to_string());
    }
    let env = stored_env()?;
    // Looking (status, plan) is not an operation worth a line in Home's activity; changing something is.
    if action == "status" || req.dry_run {
        run_cloud(python_exe, npdev_cli, java_home, &args, &env, |_| {}).await
    } else {
        run_recorded(python_exe, npdev_cli, java_home, &args, &env, |_| {}).await
    }
}

/// Starts a real deploy and returns at once; progress arrives as `cloud-event` narration and the CLI's
/// document as the one `cloud-event` "done" (see the module comment). `claim` is held until then.
pub fn start_deploy(
    app: AppHandle,
    python_exe: PathBuf,
    npdev_cli: PathBuf,
    java_home: Option<String>,
    mut req: CloudRequest,
    claim: Claim,
) -> Result<(), String> {
    req.action = "deploy".to_string();
    req.dry_run = false;
    let args = build_args(&req)?;
    let env = stored_env()?;
    let app_dir = req.app_dir.trim().to_string();
    tauri::async_runtime::spawn(async move {
        let _claim = claim;
        let line_app = app.clone();
        let line_dir = app_dir.clone();
        let result = run_recorded(&python_exe, &npdev_cli, java_home.as_deref(), &args, &env, move |line| {
            let _ = line_app.emit("cloud-event", json!({ "appDir": line_dir, "kind": "narration", "line": line }));
        })
        .await;
        let doc = result.unwrap_or_else(|message| manager_error_doc(&message));
        let _ = app.emit("cloud-event", json!({ "appDir": app_dir, "kind": "done", "result": doc }));
    });
    Ok(())
}

// ---------------------------------------------------------------------------------------------
// Fake mode (`NPDEV_MANAGER_FAKE=1`): the real documents the CLI printed against the fake providers
// ---------------------------------------------------------------------------------------------

/// `NPDEV_MANAGER_FAKE_CLOUD`: `not-deployed` starts with nothing published; `needs-owner` makes a deploy
/// end with the "choose a workspace" refusal; `manager-error` ends it with a Manager failure.
fn fake_scenario() -> String {
    std::env::var("NPDEV_MANAGER_FAKE_CLOUD").unwrap_or_default()
}

static FAKE_DEPLOYED: OnceLock<AtomicBool> = OnceLock::new();

fn fake_deployed() -> &'static AtomicBool {
    FAKE_DEPLOYED.get_or_init(|| AtomicBool::new(fake_scenario() != "not-deployed"))
}

fn fixture(text: &str) -> Result<Value, String> {
    serde_json::from_str(text).map_err(|e| format!("fixture did not parse: {e}"))
}

fn fake_ok(action: &str) -> Value {
    json!({ "schemaVersion": "npdev-cli-result.v1", "command": "host deploy", "ok": true, "action": action })
}

pub fn fake_run(req: &CloudRequest) -> Result<Value, String> {
    build_args(req)?;
    let action = req.action.trim().to_ascii_lowercase();
    match action.as_str() {
        "status" => {
            if fake_deployed().load(Ordering::SeqCst) {
                fixture(FIXTURE_STATUS)
            } else {
                let mut doc = fake_ok("status");
                doc["deployed"] = Value::Bool(false);
                Ok(doc)
            }
        }
        "deploy" if req.dry_run => fixture(FIXTURE_PLAN),
        "deploy" => Err("a real deploy starts with host_cloud_deploy_start, not here".to_string()),
        "destroy" => {
            if req.confirm_name.as_deref().map(str::trim).unwrap_or("") == "myapp" {
                fake_deployed().store(false, Ordering::SeqCst);
                Ok(fake_ok("destroy"))
            } else {
                fixture(FIXTURE_DESTROY_NAME)
            }
        }
        other => Ok(fake_ok(other)),
    }
}

const FAKE_NARRATION: [&str; 6] = [
    "exported 11 files to the deploy folder",
    "creating the repository myapp on GitHub",
    "putting the code on the repository (git push)",
    "creating the Neon database",
    "creating the Render service (free plan)",
    "waiting for Render to build and start the app (a few minutes)",
];

pub fn start_fake_deploy(app: AppHandle, req: CloudRequest, claim: Claim) -> Result<(), String> {
    let mut req = req;
    req.action = "deploy".to_string();
    build_args(&req)?;
    let app_dir = req.app_dir.trim().to_string();
    tauri::async_runtime::spawn(async move {
        let _claim = claim;
        for line in FAKE_NARRATION {
            let _ = app.emit("cloud-event", json!({ "appDir": app_dir, "kind": "narration", "line": line }));
            tokio::time::sleep(std::time::Duration::from_millis(700)).await;
        }
        let result = match fake_scenario().as_str() {
            "needs-owner" => fixture(FIXTURE_NEEDS_OWNER),
            "manager-error" => Ok(manager_error_doc("the fake Manager was told to fail")),
            _ => {
                fake_deployed().store(true, Ordering::SeqCst);
                fixture(FIXTURE_DONE)
            }
        };
        let doc = result.unwrap_or_else(|message| manager_error_doc(&message));
        let _ = app.emit("cloud-event", json!({ "appDir": app_dir, "kind": "done", "result": doc }));
    });
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;

    fn find_python() -> Option<PathBuf> {
        for name in ["python", "python3"] {
            if std::process::Command::new(name).arg("--version").output().map(|o| o.status.success()).unwrap_or(false) {
                return Some(PathBuf::from(name));
            }
        }
        None
    }

    fn request(action: &str) -> CloudRequest {
        CloudRequest { app_dir: "D:\\My Apps\\shop".into(), action: action.into(), ..CloudRequest::default() }
    }

    fn fake_cli(tag: &str, body: &str) -> (PathBuf, PathBuf) {
        let dir = std::env::temp_dir().join(format!("npdev-cloud-{tag}-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let script = dir.join("fake_npdev_cli.py");
        std::fs::write(&script, body).unwrap();
        (dir, script)
    }

    // ---- the command line ----

    #[test]
    fn the_command_line_carries_every_value_as_option_equals_value_and_no_key() {
        let mut req = request("deploy");
        req.repo = Some(" https://github.com/me/shop.git ".into());
        req.github_repo = Some("shop".into());
        req.workspace = Some("tea-123".into());
        req.region = Some("frankfurt".into());
        req.confirm_name = Some("my shop".into());
        req.public = true;
        req.keep_on_failure = true;
        req.dry_run = true;
        let args = build_args(&req).unwrap();
        assert_eq!(&args[..4], ["host", "deploy", "--api", "--json"]);
        for expected in [
            "--app=D:\\My Apps\\shop",
            "--action=deploy",
            "--repo=https://github.com/me/shop.git",
            "--github-repo=shop",
            "--workspace=tea-123",
            "--region=frankfurt",
            "--confirm-name=my shop",
            "--public",
            "--keep-on-failure",
            "--dry-run",
        ] {
            assert!(args.iter().any(|a| a == expected), "{expected} missing from {args:?}");
        }
        assert!(args.iter().all(|a| a.starts_with("--") || ["host", "deploy"].contains(&a.as_str())), "{args:?}");
    }

    #[test]
    fn blank_optional_fields_are_left_out() {
        let mut req = request("status");
        req.repo = Some("   ".into());
        req.workspace = Some(String::new());
        let args = build_args(&req).unwrap();
        assert_eq!(args.len(), 6, "{args:?}");
    }

    #[test]
    fn a_value_that_could_be_an_option_or_carry_a_line_break_is_refused() {
        for bad in ["--upload-pack=evil", "-x", "has space", "a\nb", "a\u{0}b"] {
            let mut req = request("deploy");
            req.repo = Some(bad.into());
            assert!(build_args(&req).is_err(), "{bad:?} must be refused");
        }
        let mut req = request("destroy");
        req.confirm_name = Some("--yes".into());
        assert!(build_args(&req).is_err());
        req.confirm_name = Some("a\nb".into());
        assert!(build_args(&req).is_err());
        let mut req = request("status");
        req.app_dir = "-C".into();
        assert!(build_args(&req).is_err());
        req.app_dir = String::new();
        assert!(build_args(&req).is_err());
        assert!(build_args(&request("rm -rf")).is_err());
        assert!(build_args(&request("")).is_err());
    }

    #[test]
    fn a_real_deploy_does_not_go_through_run_once() {
        let rt = tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
        let err = rt
            .block_on(run_once(Path::new("python"), Path::new("npdev_cli.py"), None, &request("deploy")))
            .unwrap_err();
        assert!(err.contains("host_cloud_deploy_start"), "{err}");
    }

    // ---- the keys ----

    #[test]
    fn the_provider_names_the_credential_account_and_nothing_else_does() {
        assert_eq!(provider_id(" Render ").unwrap(), "render");
        assert_eq!(provider_id("NEON").unwrap(), "neon");
        assert_eq!(provider_id("github").unwrap(), "github");
        assert!(provider_id("render/../db").is_err());
        assert!(provider_id("").is_err());
        assert_eq!(secrets::account_key(SCOPE, Some(ENV), "render"), "deploy/prod/render");
        assert_eq!(secrets::account_key(SCOPE, Some(ENV), "github"), "deploy/prod/github");
        assert!(secrets::SCOPES.contains(&SCOPE) && secrets::ENVIRONMENTS.contains(&ENV));
        assert_eq!(env_var("render"), "NPDEV_RENDER_API_KEY");
        assert_eq!(env_var("neon"), "NPDEV_NEON_API_KEY");
        assert_eq!(env_var("github"), "NPDEV_GITHUB_TOKEN");
    }

    #[test]
    fn a_pasted_key_is_one_token_and_its_error_never_holds_it() {
        assert_eq!(clean_key("  rnd_abc123\n").unwrap(), "rnd_abc123");
        for bad in ["", "   ", "two words", "line\nbreak", "tab\there", "rnd_secret value"] {
            let err = clean_key(bad).unwrap_err();
            assert!(bad.trim().is_empty() || !err.contains(bad.trim()), "the message must not echo the key: {err}");
        }
        let long = "k".repeat(600);
        let err = clean_key(&long).unwrap_err();
        assert!(!err.contains("kkkk"), "{err}");
    }

    #[test]
    fn scrub_hides_a_key_wherever_it_shows_up_and_ignores_trivial_values() {
        let keys = vec!["rnd_SECRET_VALUE_123".to_string(), "ab".to_string()];
        assert_eq!(scrub("Authorization: Bearer rnd_SECRET_VALUE_123 failed", &keys), "Authorization: Bearer *** failed");
        assert_eq!(scrub("abab", &keys), "abab", "a two-character 'secret' would shred ordinary text");
    }

    // ---- one at a time ----

    #[test]
    fn an_app_is_published_by_one_command_at_a_time() {
        let first = claim("D:\\Apps\\Shop\\").expect("free");
        assert!(is_busy("d:\\apps\\shop"), "the same folder, however it is spelled");
        let err = claim("D:\\Apps\\Shop").err().expect("second claim must be refused");
        assert!(err.starts_with("already running"), "{err}");
        assert!(claim("D:\\Apps\\Other").is_ok(), "another app is not blocked");
        drop(first);
        assert!(!is_busy("D:\\Apps\\Shop"));
        assert!(claim("D:\\Apps\\Shop").is_ok());
    }

    // ---- the process layer: a real child ----

    /// The stand-in CLI: reads the three variables, narrates on stderr, leaks one key on purpose, and
    /// answers with a multi-line JSON document like the real one.
    const FAKE_CLI: &str = "import json, os, sys\n\
        names = ['NPDEV_RENDER_API_KEY', 'NPDEV_NEON_API_KEY', 'NPDEV_GITHUB_TOKEN']\n\
        seen = {n: bool(os.environ.get(n)) for n in names}\n\
        key = os.environ.get('NPDEV_RENDER_API_KEY', '')\n\
        in_argv = any(key and key in a for a in sys.argv)\n\
        print('npdev: creating the repository shop on GitHub', file=sys.stderr)\n\
        print('npdev: creating the Neon database', file=sys.stderr)\n\
        print('git said: token ' + key, file=sys.stderr)\n\
        doc = {'ok': 'refuse' not in ' '.join(sys.argv), 'seen': seen, 'keyInArgv': in_argv, 'leak': 'oops ' + key,\n\
               'argv': sys.argv[1:], 'error': {'code': 'NEEDS_OWNER', 'message': 'choose one workspace'}}\n\
        print(json.dumps(doc, indent=2))\n\
        sys.exit(0 if doc['ok'] else 1)\n";

    #[tokio::test]
    async fn the_keys_reach_the_child_by_its_environment_only_and_never_come_back() {
        let Some(python) = find_python() else {
            eprintln!("SKIPPED: no python on PATH");
            return;
        };
        let (dir, script) = fake_cli("env", FAKE_CLI);
        let args = build_args(&request("status")).unwrap();
        let env = vec![
            ("NPDEV_RENDER_API_KEY".to_string(), "rnd_THE_SECRET_KEY_0123456789".to_string()),
            ("NPDEV_NEON_API_KEY".to_string(), "neon_ANOTHER_SECRET_0123".to_string()),
        ];
        let lines = Arc::new(Mutex::new(Vec::<String>::new()));
        let heard = lines.clone();
        let doc = run_cloud(&python, &script, None, &args, &env, move |line| heard.lock().unwrap().push(line.to_string()))
            .await
            .expect("a multi-line document parses");

        assert_eq!(doc["seen"]["NPDEV_RENDER_API_KEY"], true);
        assert_eq!(doc["seen"]["NPDEV_NEON_API_KEY"], true);
        assert_eq!(doc["seen"]["NPDEV_GITHUB_TOKEN"], false, "a key that is not stored is not invented");
        assert_eq!(doc["keyInArgv"], false, "a key on the command line is readable by every process listing");
        assert!(!args.iter().any(|a| a.contains("THE_SECRET")), "{args:?}");
        assert!(doc["argv"].as_array().unwrap().iter().any(|a| a == "--app=D:\\My Apps\\shop"), "{doc}");

        assert_eq!(doc["leak"], "oops ***", "stdout is scrubbed");
        let heard = lines.lock().unwrap().clone();
        assert_eq!(
            heard.iter().take(2).cloned().collect::<Vec<_>>(),
            ["creating the repository shop on GitHub", "creating the Neon database"],
            "the progress lines arrive in order, without the prefix: {heard:?}"
        );
        assert!(heard.iter().all(|l| !l.contains("THE_SECRET")), "stderr is scrubbed: {heard:?}");
        assert!(heard.iter().any(|l| l.contains("token ***")), "{heard:?}");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn a_refusal_with_a_non_zero_exit_is_a_result_not_an_error() {
        let Some(python) = find_python() else {
            eprintln!("SKIPPED: no python on PATH");
            return;
        };
        let (dir, script) = fake_cli("refuse", FAKE_CLI);
        let mut req = request("status");
        req.workspace = Some("refuse".into());
        let args = build_args(&req).unwrap();
        let doc = run_cloud(&python, &script, None, &args, &[], |_| {}).await.expect("the document, not an Err");
        assert_eq!(doc["ok"], false);
        assert_eq!(doc["error"]["code"], "NEEDS_OWNER");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn a_command_that_prints_nothing_is_an_error_that_says_why() {
        let Some(python) = find_python() else {
            eprintln!("SKIPPED: no python on PATH");
            return;
        };
        let (dir, script) = fake_cli("silent", "import sys\nprint('npdev: boom happened', file=sys.stderr)\nsys.exit(2)\n");
        let err = run_cloud(&python, &script, None, &["host".to_string()], &[], |_| {}).await.unwrap_err();
        assert!(err.contains("no output") && err.contains("boom happened"), "{err}");

        let (dir2, old) = fake_cli(
            "old",
            "import sys\nprint('usage: npdev host deploy ...\\nnpdev: error: unrecognized arguments: --api', file=sys.stderr)\nsys.exit(2)\n",
        );
        let err = run_cloud(&python, &old, None, &["host".to_string()], &[], |_| {}).await.unwrap_err();
        assert!(err.contains("Versions"), "an old install is told to update, not shown a usage dump: {err}");
        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_dir_all(&dir2);
    }

    #[tokio::test]
    async fn a_refused_publish_is_recorded_as_a_failure_and_still_returns_the_document() {
        let _serial = runs::serial_test_guard();
        let Some(python) = find_python() else {
            eprintln!("SKIPPED: no python on PATH");
            return;
        };
        let (dir, script) = fake_cli("recorded", FAKE_CLI);
        let mut req = request("status");
        req.workspace = Some("refuse".into());
        let args = build_args(&req).unwrap();
        let doc = run_recorded(&python, &script, None, &args, &[], |_| {}).await.expect("the document");
        assert_eq!(doc["error"]["code"], "NEEDS_OWNER");
        let record = runs::latest(Some(OPERATION)).expect("the publish was recorded");
        assert!(!record.ok, "a refusal is a failed operation on Home");
        assert_eq!(record.error.as_deref(), Some("choose one workspace"));
        assert!(record.argv.iter().any(|a| a == "--api"), "{:?}", record.argv);
        let _ = std::fs::remove_dir_all(&dir);
    }

    // ---- fake mode ----

    #[test]
    fn the_fake_documents_are_the_real_shapes() {
        let done = fixture(FIXTURE_DONE).unwrap();
        assert_eq!(done["ok"], true);
        assert_eq!(done["status"], "live");
        assert!(done["url"].as_str().unwrap().starts_with("https://"));
        let plan = fixture(FIXTURE_PLAN).unwrap();
        assert_eq!(plan["dryRun"], true);
        assert!(plan["steps"].as_array().unwrap().len() >= 4);
        assert_eq!(fixture(FIXTURE_NEEDS_OWNER).unwrap()["error"]["code"], "NEEDS_OWNER");
        let destroy = fixture(FIXTURE_DESTROY_NAME).unwrap();
        assert_eq!(destroy["error"]["code"], "NAME_MISMATCH");
        assert!(!destroy["error"]["details"]["plan"]["items"].as_array().unwrap().is_empty());
        assert_eq!(fixture(FIXTURE_STATUS).unwrap()["deployed"], true);
        // a fixture is a recording: it must hold no key and no path of the developer's machine
        for text in [FIXTURE_DONE, FIXTURE_PLAN, FIXTURE_NEEDS_OWNER, FIXTURE_DESTROY_NAME, FIXTURE_STATUS] {
            assert!(!text.contains("Users\\dev1m") && !text.contains("TOKEN"), "{text}");
        }
    }

    #[test]
    fn manager_errors_have_the_cli_refusal_shape() {
        let doc = manager_error_doc("could not start");
        assert_eq!(doc["ok"], false);
        assert_eq!(doc["error"]["code"], "MANAGER_ERROR");
        assert_eq!(doc["error"]["message"], "could not start");
        assert!(doc["error"]["details"].is_object());
    }
}
