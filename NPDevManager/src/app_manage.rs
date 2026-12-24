//! Rename, duplicate and delete for the apps the Apps screen lists (the commands are in `main.rs`).
//!
//! What belongs to an app, what Delete may remove and what a copy may take are decided here, as plain functions over
//! paths, so they can be tested without a window. The layout is the one `create_app` makes (BUILD-5):
//! `<x>/<name>/<name>` holds the app's design, `<name>-app` beside it is the built app (its `data` folder holds what
//! people typed in) and `ArtifactNP` beside that is the generator's output.
//!
//! A refusal is a code plus the thing it is about. The screen says it in the person's language (`ui/apps.js`).

use std::fs;
use std::path::{Component, Path, PathBuf};

use serde::Serialize;
use serde_json::{json, Value};

use crate::app_backups;

pub const MAX_NAME_CHARS: usize = 64;

/// `<name>` + this, used while a folder is being removed or a copy is being written.
const DELETING_MARK: &str = ".npdev-deleting-";
const COPYING_MARK: &str = ".npdev-copy-";

/// Engines whose data is a file or memory belonging to the app alone. Anything else is a database server.
const EMBEDDED_ENGINES: [&str; 2] = ["H2Local", "InMemory"];

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Refusal {
    pub reason: &'static str,
    pub detail: String,
}

impl Refusal {
    pub fn new(reason: &'static str, detail: impl Into<String>) -> Self {
        Refusal { reason, detail: detail.into() }
    }

    pub fn to_json(&self) -> Value {
        json!({"ok": false, "reason": self.reason, "detail": self.detail})
    }
}

// -------------------------------------------------------------------------------------------
// Paths
// -------------------------------------------------------------------------------------------

/// One spelling of a path for comparing: trailing separators off, and on Windows one slash style and one letter case.
pub fn norm(path: &Path) -> String {
    let text = path.to_string_lossy();
    let trimmed = text.trim_end_matches(['\\', '/']);
    if cfg!(windows) {
        trimmed.replace('/', "\\").to_lowercase()
    } else {
        trimmed.to_string()
    }
}

/// Is `path` the folder `base`, or something inside it?
pub fn is_same_or_inside(path: &Path, base: &Path) -> bool {
    let (p, b) = (norm(path), norm(base));
    let sep = if cfg!(windows) { '\\' } else { '/' };
    !b.is_empty() && (p == b || p.starts_with(&format!("{b}{sep}")))
}

/// What makes two spellings of one folder the same folder: the disk and the file's number on it.
#[cfg(windows)]
fn identity(path: &Path) -> Option<(u64, u64)> {
    use std::os::windows::{fs::OpenOptionsExt, io::AsRawHandle};
    #[repr(C)]
    #[derive(Default)]
    struct FileInformation {
        attributes: u32,
        times: [u32; 6],
        volume: u32,
        size: [u32; 2],
        links: u32,
        index_high: u32,
        index_low: u32,
    }
    #[link(name = "kernel32")]
    extern "system" {
        fn GetFileInformationByHandle(file: *mut std::ffi::c_void, information: *mut FileInformation) -> i32;
    }
    // No access asked for, and FILE_FLAG_BACKUP_SEMANTICS so that a folder can be opened.
    let file = fs::OpenOptions::new().access_mode(0).custom_flags(0x0200_0000).open(path).ok()?;
    let mut information = FileInformation::default();
    // SAFETY: the handle is open while `file` lives, and `FileInformation` is BY_HANDLE_FILE_INFORMATION's layout.
    let done = unsafe { GetFileInformationByHandle(file.as_raw_handle().cast(), &mut information) };
    let number = (u64::from(information.index_high) << 32) | u64::from(information.index_low);
    // Some network file systems answer 0 for every file: that says nothing about which folder this is.
    (done != 0 && number != 0).then_some((u64::from(information.volume), number))
}

#[cfg(unix)]
fn identity(path: &Path) -> Option<(u64, u64)> {
    use std::os::unix::fs::MetadataExt;
    fs::metadata(path).ok().map(|m| (m.dev(), m.ino()))
}

/// The path as given, and as the disk itself spells it (links and junctions followed, long names).
fn spellings(path: &Path) -> Vec<PathBuf> {
    let mut all = vec![path.to_path_buf()];
    if let Ok(real) = fs::canonicalize(path) {
        let text = real.to_string_lossy();
        let plain = match (text.strip_prefix(r"\\?\UNC\"), text.strip_prefix(r"\\?\")) {
            (Some(share), _) => PathBuf::from(format!(r"\\{share}")),
            (None, Some(local)) => PathBuf::from(local),
            (None, None) => real.clone(),
        };
        all.push(plain);
    }
    all
}

pub fn same_folder(a: &Path, b: &Path) -> bool {
    norm(a) == norm(b) || identity(a).is_some_and(|one| identity(b) == Some(one))
}

/// Is `path` the folder `base` or something inside it, however either one is spelled (a shortcut or junction on the
/// way, a short 8.3 name, letter case, a `\\?\` prefix, a network name for a local disk)?
pub fn reaches(base: &Path, path: &Path) -> bool {
    if is_same_or_inside(path, base) {
        return true;
    }
    let Some(wanted) = identity(base) else { return false };
    spellings(path).iter().any(|p| p.ancestors().any(|a| identity(a) == Some(wanted)))
}

/// Windows reads some spellings as ANOTHER folder than the one written: it drops a trailing dot or space, and
/// `shop::$INDEX_ALLOCATION` is `shop`. Device paths are never an app.
fn names_another_folder(path: &Path) -> bool {
    cfg!(windows)
        && path.components().any(|component| match component {
            Component::Normal(name) => {
                let name = name.to_string_lossy();
                name.ends_with('.') || name.ends_with(' ') || name.contains(':')
            }
            Component::Prefix(prefix) => {
                matches!(prefix.kind(), std::path::Prefix::DeviceNS(_) | std::path::Prefix::Verbatim(_))
            }
            _ => false,
        })
}

/// A folder Delete may even consider: absolute, no `..`, at least two names deep (never a drive or `D:\Apps`), and
/// naming the folder it spells.
fn is_deep_enough(path: &Path) -> bool {
    path.is_absolute()
        && !path.components().any(|c| matches!(c, Component::ParentDir))
        && path.components().filter(|c| matches!(c, Component::Normal(_))).count() >= 2
        && !names_another_folder(path)
}

/// The three folders an NPDev checkout has, whatever it is called.
const CHECKOUT_PARTS: [&str; 3] = ["NPDevContract", "NPDevGenerator", "NPDevKernel"];

fn inside_a_checkout(path: &Path) -> bool {
    spellings(path)
        .iter()
        .any(|p| p.ancestors().any(|a| CHECKOUT_PARTS.iter().all(|part| a.join(part).is_dir())))
}

/// A link or a Windows junction. Removing through one would reach a folder that is somewhere else.
pub(crate) fn is_link(path: &Path) -> bool {
    fs::symlink_metadata(path).map(|m| m.file_type().is_symlink()).unwrap_or(false)
}

fn trimmed_path(directory: &str) -> PathBuf {
    PathBuf::from(directory.trim_end_matches(['\\', '/']))
}

fn leaf(path: &Path) -> String {
    path.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default()
}

#[derive(Debug, Clone, PartialEq)]
pub struct Layout {
    pub model_dir: PathBuf,
    pub built_dir: PathBuf,
    /// The app's own wrapper folder, only for the `<x>/<name>/<name>` layout.
    pub wrapper: Option<PathBuf>,
}

pub fn layout_of(directory: &str) -> Layout {
    let model_dir = trimmed_path(directory);
    let built_dir = PathBuf::from(format!("{}-app", model_dir.to_string_lossy()));
    let name = leaf(&model_dir);
    let wrapper = model_dir.parent().filter(|parent| {
        let parent_name = leaf(parent);
        !name.is_empty() && parent_name.to_lowercase() == name.to_lowercase() && parent.parent().is_some()
    });
    Layout { wrapper: wrapper.map(Path::to_path_buf), model_dir, built_dir }
}

pub(crate) fn looks_generated(dir: &Path) -> bool {
    dir.join("_ops").is_dir() || dir.join(".npdev-root").is_file()
}

/// The folders that are an app's, of those that are there: its design, the built app beside it and the generator's
/// output in its own wrapper. The second value is a `<name>-app` that cannot be shown to be the app's.
fn parts_of(layout: &Layout) -> (Vec<(&'static str, PathBuf)>, Option<PathBuf>) {
    let mut parts: Vec<(&'static str, PathBuf)> = vec![("design", layout.model_dir.clone())];
    let mut not_ours = None;
    if layout.built_dir.is_dir() {
        // Beside a folder that is not the app's own wrapper, `<name>-app` must prove it was generated.
        if layout.wrapper.is_some() || looks_generated(&layout.built_dir) {
            parts.push(("built", layout.built_dir.clone()));
        } else {
            not_ours = Some(layout.built_dir.clone());
        }
    }
    let artifact = layout.wrapper.as_ref().map(|w| w.join("ArtifactNP"));
    // An app that is itself called ArtifactNP: the generator's folder name is then its design.
    if let Some(artifact) = artifact.filter(|a| a.is_dir() && !same_folder(a, &layout.model_dir)) {
        parts.push(("artifact", artifact));
    }
    (parts, not_ours)
}

// -------------------------------------------------------------------------------------------
// Names
// -------------------------------------------------------------------------------------------

/// The name shown in the list (Rename). Not a folder name; it is drawn by many screens, so no `<`, `>` or `"`.
pub fn validate_label(name: &str) -> Result<String, Refusal> {
    let name = name.trim();
    if name.is_empty() {
        return Err(Refusal::new("name-empty", ""));
    }
    if name.chars().count() > MAX_NAME_CHARS || name.chars().any(|c| c.is_control() || "<>\"".contains(c)) {
        return Err(Refusal::new("name-invalid", name));
    }
    Ok(name.to_string())
}

/// The least a new app's name must be: one folder name that the system keeps exactly as written.
pub fn creatable_name(name: &str) -> bool {
    !name.trim().is_empty()
        && !name.chars().any(|c| c.is_control() || "<>:\"/\\|?*".contains(c))
        && !name.ends_with(['.', ' '])
        && !name.starts_with(' ')
}

/// A new folder name (Duplicate): one plain folder name, valid on Windows and Linux.
pub fn validate_folder_name(name: &str) -> Result<String, Refusal> {
    let name = validate_label(name)?;
    let reserved = |stem: &str| {
        let stem = stem.to_ascii_uppercase();
        ["CON", "PRN", "AUX", "NUL"].contains(&stem.as_str())
            || ["COM", "LPT"].iter().any(|p| {
                stem.strip_prefix(p).is_some_and(|d| d.len() == 1 && d.chars().all(|c| c.is_ascii_digit()))
            })
    };
    let bad = name.chars().any(|c| "<>:\"/\\|?*".contains(c))
        || name.starts_with('.')
        || name.ends_with('.')
        || name.to_ascii_lowercase().ends_with("-app")
        || name.eq_ignore_ascii_case("ArtifactNP")
        || reserved(name.split('.').next().unwrap_or(""));
    if bad {
        return Err(Refusal::new("name-invalid", name));
    }
    Ok(name)
}

// -------------------------------------------------------------------------------------------
// Delete
// -------------------------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize)]
pub struct PlanItem {
    /// "design" | "built" | "artifact" | "wrapper"
    pub what: &'static str,
    pub path: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DataFolder {
    pub path: String,
    pub files: u64,
    pub bytes: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct ServerDatabase {
    pub engine: String,
    pub host: String,
    pub port: u64,
    pub database: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DeletePlan {
    /// What the person loses, one line each.
    pub items: Vec<PlanItem>,
    pub data_folders: Vec<DataFolder>,
    /// Records kept in a database server are not in any folder, so Delete does not touch them.
    pub server_database: Option<ServerDatabase>,
    /// Folders next to the app that stay.
    pub kept: Vec<String>,
    /// The folder with the backups made in the Manager, when there are any: Delete leaves it.
    pub backups_kept: Option<String>,
    /// Copies an app update saved inside the data folder: they go with it.
    pub update_backups: usize,
    /// The design folder is already gone: only the list entry is removed.
    pub missing: bool,
    /// The folders actually removed. Never sent to the screen as something to send back.
    #[serde(skip)]
    pub targets: Vec<PathBuf>,
}

/// What Delete must never remove, and never remove the folder around.
pub struct Protected {
    /// The person's own places (home, Desktop, Documents, the watched folders...).
    pub folders: Vec<PathBuf>,
    /// Trees nothing inside may be removed from (the NPDev checkout).
    pub trees: Vec<PathBuf>,
    /// The directories of the OTHER apps in the list.
    pub other_apps: Vec<String>,
}

pub fn plan_delete(directory: &str, protected: &Protected) -> Result<DeletePlan, Refusal> {
    let layout = layout_of(directory);
    let model = &layout.model_dir;
    if !is_deep_enough(model) {
        return Err(Refusal::new("unsafe-folder", model.to_string_lossy()));
    }
    let mut plan = DeletePlan {
        items: Vec::new(),
        data_folders: Vec::new(),
        server_database: server_database_of(model),
        kept: Vec::new(),
        backups_kept: None,
        update_backups: 0,
        missing: false,
        targets: Vec::new(),
    };
    if fs::symlink_metadata(model).is_err() {
        plan.missing = true;
        if layout.built_dir.is_dir() {
            plan.kept.push(layout.built_dir.to_string_lossy().to_string());
        }
        return Ok(plan);
    }

    let (parts, not_ours) = parts_of(&layout);
    plan.kept.extend(not_ours.map(|p| p.to_string_lossy().to_string()));

    for (_, path) in &parts {
        if is_link(path) {
            return Err(Refusal::new("linked-folder", path.to_string_lossy()));
        }
    }
    if let Some(wrapper) = &layout.wrapper {
        if is_link(wrapper) {
            return Err(Refusal::new("linked-folder", wrapper.to_string_lossy()));
        }
    }
    if !model.is_dir() || !(model.join("model.json").is_file() || looks_generated(&layout.built_dir)) {
        return Err(Refusal::new("not-an-app", model.to_string_lossy()));
    }

    // The whole wrapper goes only when it holds nothing but this app.
    let mut targets: Vec<PathBuf> = parts.iter().map(|(_, p)| p.clone()).collect();
    if let Some(wrapper) = &layout.wrapper {
        let strangers = strangers_in(wrapper, &targets);
        if strangers.is_empty() && is_deep_enough(wrapper) && !holds_protected(wrapper, protected) {
            targets = vec![wrapper.clone()];
            plan.items.push(PlanItem { what: "wrapper", path: wrapper.to_string_lossy().to_string() });
        } else {
            plan.kept.extend(strangers);
        }
    }
    for (what, path) in &parts {
        plan.items.push(PlanItem { what, path: path.to_string_lossy().to_string() });
    }

    for target in &targets {
        if protected.folders.iter().any(|p| reaches(target, p)) {
            return Err(Refusal::new("protected-folder", target.to_string_lossy()));
        }
        if protected.trees.iter().any(|t| reaches(t, target) || reaches(target, t)) || inside_a_checkout(target) {
            return Err(Refusal::new("inside-npdev", target.to_string_lossy()));
        }
        for other in &protected.other_apps {
            let theirs = layout_of(other);
            // The same app listed twice (another spelling of the same folder) does not stand in its own way.
            if same_folder(&theirs.model_dir, model) {
                continue;
            }
            let theirs = parts_of(&theirs).0;
            if theirs.iter().any(|(_, part)| reaches(target, part)) {
                return Err(Refusal::new("holds-another-app", other.clone()));
            }
            // Removing from inside another app's design or built folder takes part of that app.
            if theirs.iter().any(|(_, part)| reaches(part, target)) {
                return Err(Refusal::new("inside-another-app", other.clone()));
            }
        }
    }

    for dir in [layout.built_dir.join("data"), model.join("data")] {
        if dir.is_dir() && targets.iter().any(|t| is_same_or_inside(&dir, t)) {
            let (files, bytes) = measure(&dir);
            plan.data_folders.push(DataFolder { path: dir.to_string_lossy().to_string(), files, bytes });
        }
    }

    let copies = app_backups::list(directory);
    if copies.iter().any(|b| b.kind == "manual") {
        let manual = app_backups::manual_dir(&layout);
        plan.kept.retain(|p| norm(Path::new(p)) != norm(&manual));
        plan.backups_kept = Some(manual.to_string_lossy().to_string());
    }
    plan.update_backups = copies
        .iter()
        .filter(|b| b.kind == "update" && targets.iter().any(|t| is_same_or_inside(Path::new(&b.path), t)))
        .count();
    plan.targets = targets;
    Ok(plan)
}

fn holds_protected(folder: &Path, protected: &Protected) -> bool {
    protected.folders.iter().any(|p| reaches(folder, p))
        || protected.other_apps.iter().any(|o| reaches(folder, &trimmed_path(o)))
}

/// What the wrapper holds besides the app's own parts.
fn strangers_in(wrapper: &Path, parts: &[PathBuf]) -> Vec<String> {
    let mine: Vec<String> = parts.iter().map(|p| norm(p)).collect();
    let Ok(entries) = fs::read_dir(wrapper) else {
        // Unreadable: nobody can say it holds only the app, so the wrapper itself stays.
        return vec![wrapper.to_string_lossy().to_string()];
    };
    let mut strangers: Vec<String> = entries
        .filter_map(|e| e.ok())
        .map(|e| e.path())
        .filter(|p| !mine.contains(&norm(p)))
        .map(|p| p.to_string_lossy().to_string())
        .collect();
    strangers.sort();
    strangers
}

/// Files and bytes under `dir`, not following links.
pub(crate) fn measure(dir: &Path) -> (u64, u64) {
    let (mut files, mut bytes) = (0, 0);
    let mut queue = vec![dir.to_path_buf()];
    while let Some(next) = queue.pop() {
        let Ok(entries) = fs::read_dir(&next) else { continue };
        for entry in entries.filter_map(|e| e.ok()) {
            let Ok(meta) = fs::symlink_metadata(entry.path()) else { continue };
            if meta.is_dir() {
                queue.push(entry.path());
            } else if meta.is_file() {
                files += 1;
                bytes += meta.len();
            }
        }
    }
    (files, bytes)
}

/// Removes the planned folders. Each is first renamed aside: Windows refuses that while a program holds a file in it,
/// and if any one refuses, the earlier ones are renamed back and nothing is lost. Returns what could not be removed
/// after the point of no return (already renamed, so the app is gone from its place).
pub fn remove_targets(targets: &[PathBuf]) -> Result<Vec<String>, Refusal> {
    remove_with(targets, |from, to| fs::rename(from, to))
}

fn remove_with(
    targets: &[PathBuf],
    mut rename: impl FnMut(&Path, &Path) -> std::io::Result<()>,
) -> Result<Vec<String>, Refusal> {
    let stamp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or_default();
    let mut moved: Vec<(PathBuf, PathBuf)> = Vec::new();
    for target in targets {
        let aside = target.with_file_name(format!("{}{DELETING_MARK}{stamp}", leaf(target)));
        if let Err(error) = rename(target, &aside) {
            let mut stranded = Vec::new();
            for (original, temporary) in moved.iter().rev() {
                if rename(temporary, original).is_err() {
                    stranded.push(temporary.to_string_lossy().to_string());
                }
            }
            if !stranded.is_empty() {
                return Err(Refusal::new("left-aside", stranded.join(", ")));
            }
            return Err(Refusal::new("in-use", format!("{} ({error})", target.to_string_lossy())));
        }
        moved.push((target.clone(), aside));
    }
    let mut left = Vec::new();
    for (_, aside) in moved {
        if remove_tree(&aside).is_err() {
            left.push(aside.to_string_lossy().to_string());
        }
    }
    Ok(left)
}

/// Removes a folder tree without ever going through a link or a junction: a link is removed, its target is not.
/// Read-only files (git writes its objects that way) are made writable first.
pub fn remove_tree(path: &Path) -> std::io::Result<()> {
    let meta = fs::symlink_metadata(path)?;
    if meta.file_type().is_symlink() {
        // A directory link needs remove_dir on Windows, a file link remove_file.
        return fs::remove_dir(path).or_else(|_| fs::remove_file(path));
    }
    if meta.is_dir() {
        for entry in fs::read_dir(path)? {
            remove_tree(&entry?.path())?;
        }
        return fs::remove_dir(path);
    }
    let mut permissions = meta.permissions();
    if permissions.readonly() {
        #[allow(clippy::permissions_set_readonly_false)]
        permissions.set_readonly(false);
        let _ = fs::set_permissions(path, permissions);
    }
    fs::remove_file(path)
}

// -------------------------------------------------------------------------------------------
// Is something else running it?
// -------------------------------------------------------------------------------------------

/// The pids in a `(pid, command line)` listing that name one of the folders (the folder itself or a path inside it;
/// `shop-app` does not match `shop-app2`).
pub fn pids_naming(listing: &[(u32, String)], folders: &[PathBuf]) -> Vec<u32> {
    let fold = |text: &str| if cfg!(windows) { text.replace('/', "\\").to_lowercase() } else { text.to_string() };
    // Both spellings: the list may name a folder through a shortcut while the process names the real one.
    let needles: Vec<String> = folders.iter().flat_map(|f| spellings(f)).map(|f| norm(&f)).filter(|n| !n.is_empty()).collect();
    let ends = |rest: &str| rest.chars().next().is_none_or(|c| matches!(c, '\\' | '/' | '"' | '\'' | ' ' | ';' | ':'));
    listing
        .iter()
        .filter(|(_, command)| {
            let command = fold(command);
            needles.iter().any(|needle| command.match_indices(needle.as_str()).any(|(at, m)| ends(&command[at + m.len()..])))
        })
        .map(|(pid, _)| *pid)
        .collect()
}

/// Every Java process on this computer with its command line (a generated app is a Java process started from its
/// own folder). On Linux the folder it works in is added, because a relative `-jar` names no folder and, unlike
/// Windows, the system lets a folder in use be removed. An empty answer also means "could not look"; on Windows
/// `remove_targets` still refuses a folder in use.
pub fn java_processes() -> Vec<(u32, String)> {
    #[cfg(windows)]
    let mut command = {
        use std::os::windows::process::CommandExt;
        let mut c = std::process::Command::new("powershell");
        c.args([
            "-NoProfile",
            "-NonInteractive",
            "-Command",
            "[Console]::OutputEncoding = [Text.Encoding]::UTF8; Get-CimInstance Win32_Process -Filter \
             \"Name='java.exe' OR Name='javaw.exe'\" | ForEach-Object { \"$($_.ProcessId) $($_.CommandLine)\" }",
        ]);
        c.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
        c
    };
    #[cfg(not(windows))]
    let mut command = {
        let mut c = std::process::Command::new("ps");
        c.args(["-axo", "pid=,command="]);
        c
    };
    let Ok(output) = command.output() else { return Vec::new() };
    String::from_utf8_lossy(&output.stdout)
        .lines()
        .filter_map(|line| {
            let (pid, rest) = line.trim().split_once(char::is_whitespace)?;
            if cfg!(not(windows)) && !rest.contains("java") {
                return None;
            }
            let pid: u32 = pid.parse().ok()?;
            let working_in = if cfg!(target_os = "linux") { fs::read_link(format!("/proc/{pid}/cwd")).ok() } else { None };
            let extra = working_in.map(|d| format!(" \"{}\"", d.to_string_lossy())).unwrap_or_default();
            Some((pid, format!("{rest}{extra}")))
        })
        .collect()
}

// -------------------------------------------------------------------------------------------
// Duplicate
// -------------------------------------------------------------------------------------------

/// Version history, tool caches and key stores: left out wherever they are.
const SKIPPED_ANYWHERE: [&str; 10] =
    [".git", ".npdev-dev", ".gradle", "node_modules", "__pycache__", ".ssh", ".aws", ".gnupg", ".azure", ".kube"];
/// Left out wherever they are, unless the folder is a pack that happens to have that name.
const PRIVATE_FOLDERS: [&str; 3] = ["secrets", "logs", "backups"];
/// Left out only at the top of the design folder: records and build output. (A pack's own `demo/data` is design.)
const SKIPPED_AT_TOP: [&str; 3] = ["data", "build", "ArtifactNP"];
/// Keys, databases, logs, records, spare copies, and archives (which can hold any of these).
const SKIPPED_EXTENSIONS: [&str; 39] = [
    "env", "pem", "key", "p8", "pk8", "p12", "pfx", "ppk", "jks", "keystore", "kdbx", "gpg", "pgp", "asc", "secret",
    "secrets", "token", "db", "db3", "sqlite", "sqlite3", "mdb", "accdb", "dump", "csv", "tsv", "xls", "xlsx", "log",
    "bak", "orig", "old", "swp", "tmp", "zip", "7z", "rar", "tar", "gz",
];
const SKIPPED_NAMES: [&str; 12] = [
    "super_user_key.txt", ".netrc", "_netrc", ".npmrc", ".pypirc", ".pgpass", ".htpasswd", ".git-credentials",
    "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519",
];
/// A file called one of these, whatever its extension.
const SKIPPED_STEMS: [&str; 8] =
    ["secrets", "secret", "credentials", "credential", "token", "api-key", "api_key", "apikey"];

fn private_file(name: &str, in_migrations: bool) -> bool {
    let lower = name.to_ascii_lowercase();
    let (stem, extension) = lower.rsplit_once('.').unwrap_or((lower.as_str(), ""));
    SKIPPED_NAMES.contains(&lower.as_str())
        || SKIPPED_EXTENSIONS.contains(&extension)
        || SKIPPED_STEMS.contains(&stem)
        || lower.starts_with(".env")
        || lower.ends_with('~')
        || lower.ends_with("_key.txt")
        // Spare copies of a settings file carry its password; rotated logs are still logs.
        || [".bak-", ".bak_", ".bak.", ".log."].iter().any(|mark| lower.contains(mark))
        // SQL under `migrations/` is design (conversion hooks); anywhere else it is a dump of records.
        || (extension == "sql" && !in_migrations)
}

/// What a file is, whatever it is called: a database or a private key that was renamed.
fn private_content(path: &Path) -> std::io::Result<bool> {
    use std::io::Read;
    let mut head = Vec::new();
    fs::File::open(path)?.take(64 * 1024).read_to_end(&mut head)?;
    let has = |needle: &[u8]| head.windows(needle.len()).any(|w| w == needle);
    Ok([b"SQLite format 3\0".as_slice(), b"H:2,", b"PGDMP"].iter().any(|magic| head.starts_with(magic))
        || (has(b"-----BEGIN") && has(b"PRIVATE KEY-----")))
}

/// Records copied out of an app: a saved backup, or a folder `npdev db export` wrote.
fn holds_records(folder: &Path, name: &str) -> bool {
    let stamped = ["copy-", "pre-upgrade-"]
        .iter()
        .any(|prefix| name.strip_prefix(prefix).is_some_and(|stamp| !app_backups::made_at(stamp).is_empty()));
    stamped
        || fs::read_to_string(folder.join("manifest.json")).is_ok_and(|text| text.contains("npdev-db-transfer-manifest"))
}

fn left_out_folder(folder: &Path, name: &str, at_top: bool) -> bool {
    let is = |names: &[&str]| names.iter().any(|s| s.eq_ignore_ascii_case(name));
    is(&SKIPPED_ANYWHERE)
        || (is(&PRIVATE_FOLDERS) && !folder.join("pack.json").is_file())
        || holds_records(folder, name)
        || (at_top && (is(&SKIPPED_AT_TOP) || name.to_ascii_lowercase().ends_with("-app")))
}

/// Blanks the passwords a settings file holds. One that cannot be read stops the copy: nobody can say it holds none.
fn scrub_settings_file(path: &Path) -> std::io::Result<()> {
    let Some(mut value) = read_json(path) else {
        let message = format!("{} is not valid JSON, so it may hold a password", path.display());
        return Err(std::io::Error::new(std::io::ErrorKind::InvalidData, message));
    };
    let before = value.clone();
    scrub_secrets(&mut value);
    if value != before {
        write_json(path, &value)?;
    }
    Ok(())
}

fn copy_tree(from: &Path, to: &Path, at_top: bool, in_migrations: bool) -> std::io::Result<()> {
    fs::create_dir_all(to)?;
    for entry in fs::read_dir(from)? {
        let entry = entry?;
        let name = entry.file_name().to_string_lossy().to_string();
        let kind = fs::symlink_metadata(entry.path())?.file_type();
        // A link would make the copy share files with the original.
        if kind.is_symlink() {
            continue;
        }
        if kind.is_dir() {
            if !left_out_folder(&entry.path(), &name, at_top) {
                let migrations = in_migrations || name.eq_ignore_ascii_case("migrations");
                copy_tree(&entry.path(), &to.join(&name), false, migrations)?;
            }
        } else if !private_file(&name, in_migrations) && !private_content(&entry.path())? {
            fs::copy(entry.path(), to.join(&name))?;
            if ["config.json", "db.definition.json"].iter().any(|s| s.eq_ignore_ascii_case(&name)) {
                scrub_settings_file(&to.join(&name))?;
            }
        }
    }
    Ok(())
}

fn read_json(path: &Path) -> Option<Value> {
    let text = fs::read_to_string(path).ok()?;
    serde_json::from_str(text.trim_start_matches('\u{feff}')).ok()
}

fn write_json(path: &Path, value: &Value) -> std::io::Result<()> {
    let text = serde_json::to_string_pretty(value).expect("a JSON value always serializes");
    fs::write(path, format!("{text}\n"))
}

fn server_database_of(model_dir: &Path) -> Option<ServerDatabase> {
    let database = read_json(&model_dir.join("db.definition.json"))?.get("database")?.clone();
    let text = |key: &str| database.get(key).and_then(Value::as_str).unwrap_or("").to_string();
    let engine = text("engine");
    if engine.is_empty() || EMBEDDED_ENGINES.iter().any(|e| e.eq_ignore_ascii_case(&engine)) {
        return None;
    }
    Some(ServerDatabase {
        host: text("host"),
        port: database.get("port").and_then(Value::as_u64).unwrap_or(0),
        database: text("databaseName"),
        engine,
    })
}

/// The database name `npdev init` gives an app of this name (`npdev_engines.database_name_for_app`).
pub fn database_name_for(app_name: &str) -> String {
    let joined: String = app_name.chars().map(|c| if c.is_ascii_alphanumeric() { c } else { ' ' }).collect();
    let name = joined.split_whitespace().collect::<Vec<_>>().join("_").to_ascii_lowercase();
    if name.is_empty() {
        "npdev_app".to_string()
    } else {
        name
    }
}

/// A key (lower case, letters and digits only) whose text value is a password, secret or token. `passwordEnvVar`
/// and friends only NAME a variable, and are kept.
fn is_secret_key(key: &str) -> bool {
    const ENDINGS: [&str; 14] = [
        "password", "passwd", "passphrase", "secret", "token", "apikey", "secretkey", "accesskey", "privatekey",
        "connectionstring", "webhookurl", "authorization", "pwd", "smtppass",
    ];
    key == "pass" || key.starts_with("credential") || ENDINGS.iter().any(|s| key.ends_with(s))
}

/// A password written inside an address or a connection string.
fn carries_a_password(text: &str) -> bool {
    let lower = text.to_ascii_lowercase();
    let in_address = lower.split_once("://").is_some_and(|(_, rest)| {
        let authority = rest.split(['/', '?', ' ']).next().unwrap_or("");
        authority.rsplit_once('@').is_some_and(|(user, _)| user.contains(':'))
    });
    let named = ["password=", "pwd=", "accountkey=", "secret=", "token=", "apikey=", "api_key=", "api-key="];
    in_address || named.iter().any(|mark| lower.contains(mark))
}

fn blank_all(value: &mut Value) {
    match value {
        Value::String(text) => text.clear(),
        Value::Object(map) => map.values_mut().for_each(blank_all),
        Value::Array(items) => items.iter_mut().for_each(blank_all),
        _ => {}
    }
}

/// Blanks every password, secret and token. A custom API key goes back to the scaffold's own `dev-key`.
fn scrub_secrets(value: &mut Value) {
    match value {
        Value::Object(map) => {
            for (key, inner) in map.iter_mut() {
                let plain: String =
                    key.chars().filter(char::is_ascii_alphanumeric).map(|c| c.to_ascii_lowercase()).collect();
                if plain == "apikey" && inner.is_string() {
                    if inner.as_str() != Some("") {
                        *inner = json!("dev-key");
                    }
                } else if (is_secret_key(&plain) && inner.is_string())
                    || ["secret", "secrets", "credential", "credentials"].contains(&plain.as_str())
                {
                    blank_all(inner);
                } else {
                    scrub_secrets(inner);
                }
            }
        }
        Value::Array(items) => items.iter_mut().for_each(scrub_secrets),
        Value::String(text) if carries_a_password(text) => text.clear(),
        _ => {}
    }
}

/// Gives the copy a database of its own. A database server, or a file path written into the definition, would be the
/// ORIGINAL's database: the copy then gets the same built-in one `npdev init` gives a new app. Returns whether that
/// happened.
fn give_own_database(copy: &Path, new_name: &str) -> std::io::Result<bool> {
    let server = server_database_of(copy).is_some();
    let db_path = copy.join("db.definition.json");
    let mut changed = false;
    if let Some(mut definition) = read_json(&db_path) {
        let database = definition.get("database").cloned().unwrap_or_else(|| json!({}));
        let pointed_elsewhere = database.get("jdbcUrl").is_some() || database.get("h2FilePath").is_some();
        changed = server || pointed_elsewhere;
        let in_memory = database.get("engine").and_then(Value::as_str).is_some_and(|e| e.eq_ignore_ascii_case("InMemory"));
        let flag = |key: &str| database.get(key).and_then(Value::as_bool).unwrap_or(true);
        let mut own = json!({
            "engine": if in_memory { "InMemory" } else { "H2Local" },
            "databaseName": database_name_for(new_name),
            "createInternalTables": flag("createInternalTables"),
            "createBusinessTables": flag("createBusinessTables"),
        });
        if !in_memory {
            own["username"] = json!("sa");
            own["password"] = json!("");
        }
        definition["database"] = own;
        let externally_managed = definition
            .get("schemaLifecycle")
            .and_then(|l| l.get("ownership"))
            .and_then(Value::as_str)
            == Some("ExternallyManaged");
        if changed || externally_managed || definition.get("schemaLifecycle").is_none() {
            definition["schemaLifecycle"] = json!({
                "strategy": "KeepExistingIfCompatible",
                "allowDestructiveRecreate": false,
                "destructiveRecreateConfirmation": "",
                "scope": "NpdevOwnedTablesOnly",
            });
        }
        write_json(&db_path, &definition)?;
    }
    let config_path = copy.join("config.json");
    if let Some(mut config) = read_json(&config_path) {
        if let Some(map) = config.as_object_mut() {
            map.remove("database");
            if changed {
                if let Some(trial) = map.get_mut("trialDefaults").and_then(Value::as_object_mut) {
                    trial.insert("databaseMode".into(), json!("h2-local"));
                }
            }
        }
        scrub_secrets(&mut config);
        write_json(&config_path, &config)?;
    }
    Ok(changed)
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CopyInfo {
    /// Where the copy's folder is created (the person adds the name).
    pub parent: String,
    /// Set when the original uses a database server.
    pub server_database: Option<ServerDatabase>,
}

fn copy_parent(layout: &Layout) -> Option<PathBuf> {
    match &layout.wrapper {
        Some(wrapper) => wrapper.parent().map(Path::to_path_buf),
        None => layout.model_dir.parent().map(Path::to_path_buf),
    }
}

pub fn copy_info(directory: &str) -> Result<CopyInfo, Refusal> {
    let layout = layout_of(directory);
    let parent = copy_parent(&layout).filter(|_| layout.model_dir.join("model.json").is_file());
    let parent = parent.ok_or_else(|| Refusal::new("not-an-app", layout.model_dir.to_string_lossy()))?;
    Ok(CopyInfo { parent: parent.to_string_lossy().to_string(), server_database: server_database_of(&layout.model_dir) })
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Duplicate {
    pub name: String,
    pub directory: String,
    pub database_changed: bool,
}

/// Copies the app's design to `<parent>/<new>/<new>`. Records, keys, logs, the built app and the change history are
/// never copied, and the copy never points at the original's database.
pub fn duplicate(directory: &str, new_name: &str) -> Result<Duplicate, Refusal> {
    let name = validate_folder_name(new_name)?;
    let info = copy_info(directory)?;
    let source = layout_of(directory).model_dir;
    let wrapper = Path::new(&info.parent).join(&name);
    if is_same_or_inside(&wrapper, &source) {
        return Err(Refusal::new("target-exists", wrapper.to_string_lossy()));
    }
    // Anything already there, an empty folder or a shortcut to one included, is the person's.
    if fs::symlink_metadata(&wrapper).is_ok() {
        return Err(Refusal::new("target-exists", wrapper.to_string_lossy()));
    }
    let stamp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or_default();
    let staging = Path::new(&info.parent).join(format!("{name}{COPYING_MARK}{stamp}"));
    let written = (|| -> std::io::Result<bool> {
        let model = staging.join(&name);
        copy_tree(&source, &model, true, false)?;
        let changed = give_own_database(&model, &name)?;
        let manifest_path = model.join("manifest.json");
        let mut manifest = read_json(&manifest_path).filter(Value::is_object).unwrap_or_else(|| json!({}));
        manifest["id"] = json!(name);
        manifest["title"] = json!(name);
        write_json(&manifest_path, &manifest)?;
        fs::rename(&staging, &wrapper)?;
        Ok(changed)
    })();
    match written {
        Ok(database_changed) => Ok(Duplicate {
            directory: wrapper.join(&name).to_string_lossy().to_string(),
            name,
            database_changed,
        }),
        Err(error) => {
            let _ = remove_tree(&staging);
            Err(Refusal::new("copy-failed", error.to_string()))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A scratch folder that removes itself. Deep enough for the "never a drive or a top folder" rule.
    struct Scratch(PathBuf);

    impl Scratch {
        fn new(label: &str) -> Self {
            let dir = std::env::temp_dir().join(format!(
                "npdev-app-manage-{label}-{}-{}",
                std::process::id(),
                std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos()
            ));
            fs::create_dir_all(&dir).unwrap();
            Scratch(dir)
        }
    }

    impl Drop for Scratch {
        fn drop(&mut self) {
            let _ = remove_tree(&self.0);
        }
    }

    fn write(path: PathBuf, text: &str) {
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(path, text).unwrap();
    }

    /// `<root>/<name>/<name>` with a built app holding a record, like a Manager app that has been started.
    fn made_app(root: &Path, name: &str) -> String {
        let wrapper = root.join(name);
        let model = wrapper.join(name);
        write(model.join("model.json"), "{\"namespace\":\"x\"}");
        write(model.join("packs/crm/pack.json"), "{}");
        write(wrapper.join(format!("{name}-app/data/{name}.mv.db")), "records");
        write(wrapper.join(format!("{name}-app/_ops/app.pid")), "1");
        write(wrapper.join("ArtifactNP/meta.json"), "{}");
        model.to_string_lossy().to_string()
    }

    fn nothing_protected() -> Protected {
        Protected { folders: Vec::new(), trees: Vec::new(), other_apps: Vec::new() }
    }

    fn link_folder(link: &Path, target: &Path) {
        #[cfg(windows)]
        {
            // A junction needs no administrator rights, unlike a symbolic link.
            let done = std::process::Command::new("cmd").args(["/c", "mklink", "/J"]).arg(link).arg(target).output().unwrap();
            assert!(done.status.success(), "could not make a junction: {}", String::from_utf8_lossy(&done.stderr));
        }
        #[cfg(unix)]
        std::os::unix::fs::symlink(target, link).unwrap();
    }

    #[test]
    fn layout_recognises_the_managers_own_wrapper_only() {
        let nested = layout_of("/apps/shop/shop/");
        assert_eq!(nested.built_dir, PathBuf::from("/apps/shop/shop-app"));
        assert_eq!(nested.wrapper, Some(PathBuf::from("/apps/shop")));
        assert_eq!(layout_of("/apps/shop").wrapper, None, "a flat app shares its parent with others");
    }

    #[test]
    fn delete_removes_the_whole_app_and_says_what_is_in_it() {
        let scratch = Scratch::new("delete");
        let dir = made_app(&scratch.0, "shop");
        let other = made_app(&scratch.0, "other");

        let plan = plan_delete(&dir, &nothing_protected()).unwrap();
        assert_eq!(plan.targets, vec![scratch.0.join("shop")]);
        assert_eq!(plan.data_folders.len(), 1);
        assert_eq!(plan.data_folders[0].files, 1);
        let whats: Vec<&str> = plan.items.iter().map(|i| i.what).collect();
        assert_eq!(whats, vec!["wrapper", "design", "built", "artifact"]);

        assert_eq!(remove_targets(&plan.targets).unwrap(), Vec::<String>::new());
        assert!(!scratch.0.join("shop").exists());
        assert!(Path::new(&other).join("model.json").is_file(), "the neighbouring app is untouched");
        assert!(scratch.0.is_dir());
    }

    #[test]
    fn delete_keeps_a_wrapper_that_holds_something_else() {
        let scratch = Scratch::new("stranger");
        let dir = made_app(&scratch.0, "shop");
        write(scratch.0.join("shop/my-notes.txt"), "mine");

        let plan = plan_delete(&dir, &nothing_protected()).unwrap();
        assert_eq!(plan.kept, vec![scratch.0.join("shop").join("my-notes.txt").to_string_lossy().to_string()]);
        remove_targets(&plan.targets).unwrap();

        assert!(scratch.0.join("shop/my-notes.txt").is_file());
        assert!(!scratch.0.join("shop/shop").exists());
        assert!(!scratch.0.join("shop/shop-app").exists());
    }

    #[test]
    fn a_flat_app_never_takes_a_neighbour_that_was_not_generated() {
        let scratch = Scratch::new("flat");
        write(scratch.0.join("shop/model.json"), "{}");
        write(scratch.0.join("shop-app/holiday.jpg"), "mine");
        write(scratch.0.join("ArtifactNP/shared"), "shared by every flat app");
        let dir = scratch.0.join("shop").to_string_lossy().to_string();

        let plan = plan_delete(&dir, &nothing_protected()).unwrap();
        assert_eq!(plan.targets, vec![scratch.0.join("shop")]);
        assert_eq!(plan.kept, vec![scratch.0.join("shop-app").to_string_lossy().to_string()]);

        fs::create_dir_all(scratch.0.join("shop-app/_ops")).unwrap();
        let generated = plan_delete(&dir, &nothing_protected()).unwrap();
        assert_eq!(generated.targets, vec![scratch.0.join("shop"), scratch.0.join("shop-app")]);
    }

    #[test]
    fn delete_refuses_what_is_not_an_app_and_what_it_must_not_touch() {
        let scratch = Scratch::new("refuse");
        let dir = made_app(&scratch.0, "shop");
        let reason = |directory: &str, protected: Protected| plan_delete(directory, &protected).unwrap_err().reason;

        assert_eq!(reason("relative/shop", nothing_protected()), "unsafe-folder");
        assert_eq!(reason(if cfg!(windows) { "D:\\Apps" } else { "/apps" }, nothing_protected()), "unsafe-folder");
        assert_eq!(reason(&format!("{dir}/../shop"), nothing_protected()), "unsafe-folder");

        write(scratch.0.join("photos/family.jpg"), "x");
        let photos = scratch.0.join("photos").to_string_lossy().to_string();
        assert_eq!(reason(&photos, nothing_protected()), "not-an-app");

        let watched = Protected { folders: vec![PathBuf::from(&dir)], ..nothing_protected() };
        assert_eq!(reason(&dir, watched), "protected-folder");

        let checkout = Protected { trees: vec![scratch.0.clone()], ..nothing_protected() };
        assert_eq!(reason(&dir, checkout), "inside-npdev");

        let nested = Protected { other_apps: vec![format!("{dir}/inner")], ..nothing_protected() };
        assert_eq!(reason(&dir, nested), "holds-another-app");
        assert!(Path::new(&dir).join("model.json").is_file(), "a refusal removes nothing");
    }

    #[test]
    fn delete_never_goes_through_a_link() {
        let scratch = Scratch::new("link");
        let dir = made_app(&scratch.0, "shop");
        let outside = scratch.0.join("elsewhere");
        write(outside.join("precious.txt"), "keep me");

        // A link INSIDE the app is removed; what it points at stays.
        link_folder(&Path::new(&dir).join("shortcut"), &outside);
        let plan = plan_delete(&dir, &nothing_protected()).unwrap();
        remove_targets(&plan.targets).unwrap();
        assert!(!scratch.0.join("shop").exists());
        assert!(outside.join("precious.txt").is_file(), "Delete followed a link out of the app");

        // An app folder that IS a link is refused outright.
        write(outside.join("model.json"), "{}");
        fs::create_dir_all(scratch.0.join("linked")).unwrap();
        link_folder(&scratch.0.join("linked").join("linked"), &outside);
        let linked = scratch.0.join("linked").join("linked").to_string_lossy().to_string();
        assert_eq!(plan_delete(&linked, &nothing_protected()).unwrap_err().reason, "linked-folder");
        assert!(outside.join("precious.txt").is_file());
    }

    #[test]
    fn delete_removes_read_only_files() {
        let scratch = Scratch::new("readonly");
        let dir = made_app(&scratch.0, "shop");
        let object = Path::new(&dir).join(".git/objects/ab");
        write(object.clone(), "git writes these read-only");
        let mut permissions = fs::metadata(&object).unwrap().permissions();
        permissions.set_readonly(true);
        fs::set_permissions(&object, permissions).unwrap();

        let plan = plan_delete(&dir, &nothing_protected()).unwrap();
        assert_eq!(remove_targets(&plan.targets).unwrap(), Vec::<String>::new());
        assert!(!scratch.0.join("shop").exists());
    }

    /// Windows refuses to move a folder with an open file in it: nothing at all may then be removed.
    #[cfg(windows)]
    #[test]
    fn delete_removes_nothing_while_a_file_is_open() {
        use std::os::windows::fs::OpenOptionsExt;
        let scratch = Scratch::new("busy");
        write(scratch.0.join("a/first.txt"), "x");
        write(scratch.0.join("b/held.txt"), "x");
        // No sharing, the way the database file is held by a running app.
        let held = fs::OpenOptions::new().read(true).share_mode(0).open(scratch.0.join("b/held.txt")).unwrap();

        let refused = remove_targets(&[scratch.0.join("a"), scratch.0.join("b")]).unwrap_err();
        assert_eq!(refused.reason, "in-use");
        assert!(scratch.0.join("a/first.txt").is_file(), "the folder moved first was put back");
        drop(held);
    }

    /// The second folder cannot be moved and the first cannot be put back: nothing is removed, and the person is
    /// told where the first one now is.
    #[test]
    fn a_folder_that_cannot_be_put_back_is_named() {
        let scratch = Scratch::new("stranded");
        write(scratch.0.join("a/first.txt"), "x");
        write(scratch.0.join("b/second.txt"), "x");
        let mut calls = 0;
        let refused = remove_with(&[scratch.0.join("a"), scratch.0.join("b")], |from, to| {
            calls += 1;
            if calls == 1 {
                fs::rename(from, to)
            } else {
                Err(std::io::Error::other("held"))
            }
        })
        .unwrap_err();
        assert_eq!(refused.reason, "left-aside");
        assert!(refused.detail.contains(DELETING_MARK), "{}", refused.detail);
    }

    #[test]
    fn a_missing_app_is_only_taken_off_the_list() {
        let scratch = Scratch::new("missing");
        let dir = scratch.0.join("gone/gone").to_string_lossy().to_string();
        let plan = plan_delete(&dir, &nothing_protected()).unwrap();
        assert!(plan.missing);
        assert!(plan.targets.is_empty());
    }

    #[test]
    fn a_running_app_is_recognised_by_its_folder_and_not_by_a_longer_name() {
        let (app, built) = if cfg!(windows) { ("D:\\Apps\\shop\\shop", "D:\\Apps\\shop\\shop-app") } else { ("/apps/shop/shop", "/apps/shop/shop-app") };
        let sep = std::path::MAIN_SEPARATOR;
        let listing = vec![
            (1, format!("java -jar \"{built}{sep}build{sep}libs{sep}FinalExec.jar\"")),
            (2, format!("java -jar {built}2{sep}build{sep}libs{sep}FinalExec.jar")),
            (3, "java -version".to_string()),
        ];
        assert_eq!(pids_naming(&listing, &[PathBuf::from(app), PathBuf::from(built)]), vec![1]);
    }

    #[test]
    fn names_are_checked() {
        for good in ["shop", "Loja do João", "shop-2"] {
            assert!(validate_folder_name(good).is_ok(), "{good}");
        }
        for bad in ["", "  ", "..", ".hidden", "a/b", "a\\b", "con", "LPT1", "x.", "shop-app", "ArtifactNP", "a:b"] {
            assert!(validate_folder_name(bad).is_err(), "{bad:?}");
        }
        assert!(creatable_name("my-app") && creatable_name("Loja do João"));
        for bad in ["shop.", "..", "a/b", "a\\b", "a:b", "shop ", ""] {
            assert!(!creatable_name(bad), "{bad:?}");
        }
        assert!(validate_label("Shop: the new one").is_ok(), "a list name is not a folder name");
        assert!(validate_label(&"x".repeat(MAX_NAME_CHARS + 1)).is_err());
        assert_eq!(database_name_for("My Shop-2"), "my_shop_2");
        assert_eq!(database_name_for("--"), "npdev_app");
    }

    #[test]
    fn a_copy_takes_the_design_and_no_records_keys_or_history() {
        let scratch = Scratch::new("copy");
        let dir = made_app(&scratch.0, "shop");
        let model = Path::new(&dir);
        for left in [".git/config", ".npdev-dev/app.log", "data/x.mv.db", "secrets/api-key.env", "keys.pem",
                     "model.json.bak-1", "SUPER_USER_KEY.txt", "logs/a.txt"] {
            write(model.join(left), "private");
        }
        write(model.join("packs/crm/demo/data/customers.json"), "[]");
        write(model.join("manifest.json"), "{\"id\":\"shop\",\"title\":\"shop\",\"icon\":\"star\"}");

        let made = duplicate(&dir, "shop-copy").unwrap();
        let copy = scratch.0.join("shop-copy").join("shop-copy");
        assert_eq!(made.directory, copy.to_string_lossy().to_string());
        assert!(!made.database_changed);
        assert!(copy.join("model.json").is_file());
        assert!(copy.join("packs/crm/pack.json").is_file());
        assert!(copy.join("packs/crm/demo/data/customers.json").is_file(), "a pack's own data folder is design");
        for left in [".git", ".npdev-dev", "data", "secrets", "keys.pem", "model.json.bak-1", "SUPER_USER_KEY.txt", "logs"] {
            assert!(!copy.join(left).exists(), "{left} was copied");
        }
        assert!(!scratch.0.join("shop-copy/shop-copy-app").exists(), "the built app and its database stay behind");
        let manifest = read_json(&copy.join("manifest.json")).unwrap();
        assert_eq!(manifest["id"], "shop-copy");
        assert_eq!(manifest["icon"], "star");
        assert!(model.join("secrets/api-key.env").is_file(), "the original is untouched");

        assert_eq!(duplicate(&dir, "shop-copy").unwrap_err().reason, "target-exists");
    }

    #[test]
    fn a_copy_of_a_server_app_never_shares_its_database_or_password() {
        let scratch = Scratch::new("server");
        let dir = made_app(&scratch.0, "shop");
        let model = Path::new(&dir);
        write(model.join("db.definition.json"), r#"{"database":{"engine":"Postgres","host":"db.acme","port":5432,
            "databaseName":"shop","username":"boss","password":"hunter2","externallyProvisioned":true,
            "createInternalTables":true,"createBusinessTables":true},
            "schemaLifecycle":{"strategy":"KeepExistingIfCompatible","allowDestructiveRecreate":false,
            "destructiveRecreateConfirmation":"","scope":"NpdevOwnedTablesOnly","ownership":"ExternallyManaged"}}"#);
        write(model.join("config.json"), r#"{"database":{"provider":"postgres","password":"hunter2"},
            "trialDefaults":{"apiKey":"real-key-123","databaseMode":"postgres"}}"#);

        let plan = plan_delete(&dir, &nothing_protected()).unwrap();
        assert_eq!(plan.server_database.as_ref().unwrap().host, "db.acme");
        assert!(copy_info(&dir).unwrap().server_database.is_some());

        let made = duplicate(&dir, "second").unwrap();
        assert!(made.database_changed);
        let copy = Path::new(&made.directory);
        let db = read_json(&copy.join("db.definition.json")).unwrap();
        assert_eq!(db["database"]["engine"], "H2Local");
        assert_eq!(db["database"]["databaseName"], "second");
        assert!(db["database"].get("host").is_none());
        assert!(db["schemaLifecycle"].get("ownership").is_none());
        let config = read_json(&copy.join("config.json")).unwrap();
        assert!(config.get("database").is_none());
        assert_eq!(config["trialDefaults"]["apiKey"], "dev-key");
        for file in ["db.definition.json", "config.json"] {
            let text = fs::read_to_string(copy.join(file)).unwrap();
            assert!(!text.contains("hunter2") && !text.contains("real-key-123"), "{file} carries a secret");
        }
    }

    // ---------------------------------------------------------------------------------------
    // Delete: the same folder spelled another way, and folders that overlap
    // ---------------------------------------------------------------------------------------

    fn reason_of(directory: &str, protected: Protected) -> &'static str {
        plan_delete(directory, &protected).map(|_| "allowed").unwrap_or_else(|r| r.reason)
    }

    #[test]
    fn delete_sees_a_protected_folder_however_it_is_spelled() {
        let scratch = Scratch::new("spelled");
        let dir = made_app(&scratch.0, "shop");
        link_folder(&scratch.0.join("shortcut"), &scratch.0.join("shop"));
        // A watched folder inside the app, spelled through a shortcut.
        let watched = scratch.0.join("shortcut").join("shop").join("packs");
        assert_eq!(reason_of(&dir, Protected { folders: vec![watched], ..nothing_protected() }), "protected-folder");
    }

    #[cfg(windows)]
    #[test]
    fn delete_sees_a_protected_folder_behind_the_long_path_prefix() {
        let scratch = Scratch::new("verbatim");
        let dir = made_app(&scratch.0, "shop");
        let watched = Path::new(&dir).join("packs");
        let verbatim = format!("\\\\?\\{dir}");
        assert_eq!(reason_of(&verbatim, Protected { folders: vec![watched], ..nothing_protected() }), "protected-folder");
    }

    #[test]
    fn delete_refuses_an_npdev_folder_reached_through_a_shortcut() {
        let scratch = Scratch::new("tree");
        made_app(&scratch.0.join("checkout"), "shop");
        link_folder(&scratch.0.join("shortcut"), &scratch.0.join("checkout"));
        let through = scratch.0.join("shortcut").join("shop").join("shop").to_string_lossy().to_string();
        let protected = Protected { trees: vec![scratch.0.join("checkout")], ..nothing_protected() };
        assert_eq!(reason_of(&through, protected), "inside-npdev");
    }

    #[test]
    fn delete_refuses_inside_an_npdev_checkout_nobody_registered() {
        let scratch = Scratch::new("checkout");
        let checkout = scratch.0.join("checkout");
        for part in ["NPDevContract", "NPDevGenerator", "NPDevKernel"] {
            fs::create_dir_all(checkout.join(part)).unwrap();
        }
        let dir = made_app(&checkout.join("NPDevSamples"), "shop");
        assert_eq!(reason_of(&dir, nothing_protected()), "inside-npdev");
    }

    #[test]
    fn delete_sees_another_app_spelled_through_a_shortcut() {
        let scratch = Scratch::new("other");
        let dir = made_app(&scratch.0, "shop");
        made_app(&scratch.0.join("shop").join("shop"), "inner");
        link_folder(&scratch.0.join("shortcut"), &scratch.0.join("shop"));
        let inner = scratch.0.join("shortcut/shop/inner/inner").to_string_lossy().to_string();
        assert_eq!(reason_of(&dir, Protected { other_apps: vec![inner], ..nothing_protected() }), "holds-another-app");
    }

    #[test]
    fn delete_refuses_an_app_that_sits_inside_another_app() {
        let scratch = Scratch::new("inside");
        let outer = made_app(&scratch.0, "shop");
        let inner = made_app(Path::new(&outer), "inner");
        let protected = Protected { other_apps: vec![outer.clone()], ..nothing_protected() };
        assert_eq!(reason_of(&inner, protected), "inside-another-app");

        // A list entry that is really another app's built folder holds that app's records.
        write(scratch.0.join("flat/shop/model.json"), "{}");
        write(scratch.0.join("flat/shop-app/_ops/app.pid"), "1");
        write(scratch.0.join("flat/shop-app/model.json"), "{}");
        let real = scratch.0.join("flat/shop").to_string_lossy().to_string();
        let built = scratch.0.join("flat/shop-app").to_string_lossy().to_string();
        let protected = Protected { other_apps: vec![real], ..nothing_protected() };
        assert_ne!(reason_of(&built, protected), "allowed");
    }

    #[test]
    fn the_same_app_listed_twice_does_not_block_its_own_delete() {
        let scratch = Scratch::new("twice");
        let dir = made_app(&scratch.0, "shop");
        link_folder(&scratch.0.join("shortcut"), &scratch.0.join("shop"));
        let again = scratch.0.join("shortcut").join("shop").to_string_lossy().to_string();
        assert_eq!(reason_of(&dir, Protected { other_apps: vec![again], ..nothing_protected() }), "allowed");
    }

    /// Windows drops a trailing dot or space and reads `::$INDEX_ALLOCATION` as the folder itself, so such a list
    /// entry names a folder other than the one it spells.
    #[cfg(windows)]
    #[test]
    fn delete_refuses_a_name_windows_reads_as_another_folder() {
        let scratch = Scratch::new("dots");
        let dir = made_app(&scratch.0, "shop");
        for odd in [format!("{dir}."), format!("{dir} "), format!("{dir}::$INDEX_ALLOCATION")] {
            assert_eq!(reason_of(&odd, nothing_protected()), "unsafe-folder", "{odd:?}");
        }
        assert!(Path::new(&dir).join("model.json").is_file());
    }

    #[test]
    fn delete_works_for_an_app_named_like_the_generators_folder() {
        let scratch = Scratch::new("artifactname");
        let dir = made_app(&scratch.0, "ArtifactNP");
        write(scratch.0.join("ArtifactNP/my-notes.txt"), "mine");
        let plan = plan_delete(&dir, &nothing_protected()).unwrap();
        assert_eq!(remove_targets(&plan.targets).unwrap(), Vec::<String>::new());
        assert!(!Path::new(&dir).exists());
        assert!(scratch.0.join("ArtifactNP/my-notes.txt").is_file());
    }

    #[test]
    fn delete_keeps_the_backups_of_an_app_named_backups() {
        let scratch = Scratch::new("backupsname");
        let dir = made_app(&scratch.0, "Backups");
        write(scratch.0.join("Backups/Backups-app/build/libs/app.jar"), "jar");
        let copy = app_backups::new_folder(&dir, "2026-12-24T08:00:00Z").unwrap();
        write(copy.join("customers.csv"), "kept");

        let plan = plan_delete(&dir, &nothing_protected()).unwrap();
        remove_targets(&plan.targets).unwrap();
        assert!(!Path::new(&dir).exists());
        assert!(copy.join("customers.csv").is_file(), "Delete said the backup is kept and removed it");
    }

    // ---------------------------------------------------------------------------------------
    // Delete: something is running the app
    // ---------------------------------------------------------------------------------------

    #[test]
    fn a_running_app_is_recognised_when_the_list_spells_its_folder_another_way() {
        let scratch = Scratch::new("runalias");
        made_app(&scratch.0, "shop");
        link_folder(&scratch.0.join("shortcut"), &scratch.0.join("shop"));
        let jar = scratch.0.join("shop").join("shop-app").join("build").join("libs").join("app.jar");
        let listing = vec![(7, format!("java -jar \"{}\"", jar.to_string_lossy()))];
        assert_eq!(pids_naming(&listing, &[scratch.0.join("shortcut").join("shop-app")]), vec![7]);
    }

    /// A process whose command line says nothing about the app, but which works inside it.
    #[cfg(windows)]
    #[test]
    fn delete_removes_nothing_while_a_process_works_in_the_folder() {
        let scratch = Scratch::new("cwd");
        let dir = made_app(&scratch.0, "shop");
        let mut child = std::process::Command::new("ping")
            .args(["-n", "30", "127.0.0.1"])
            .current_dir(scratch.0.join("shop").join("shop-app"))
            .stdout(std::process::Stdio::null())
            .spawn()
            .unwrap();
        std::thread::sleep(std::time::Duration::from_millis(300));

        let plan = plan_delete(&dir, &nothing_protected()).unwrap();
        let refused = remove_targets(&plan.targets);
        let _ = child.kill();
        let _ = child.wait();
        assert_eq!(refused.unwrap_err().reason, "in-use");
        assert!(Path::new(&dir).join("model.json").is_file());
    }

    // ---------------------------------------------------------------------------------------
    // Duplicate
    // ---------------------------------------------------------------------------------------

    #[test]
    fn a_copy_takes_nothing_private_wherever_it_hides() {
        let scratch = Scratch::new("hidden");
        let dir = made_app(&scratch.0, "shop");
        let model = Path::new(&dir);
        let private = [
            ".env.local",
            "packs/crm/.env.production",
            "packs/crm/secrets/key.txt",
            "packs/crm/logs/run.txt",
            "notes/app.log.1",
            "id_rsa",
            "id_ed25519",
            "keys/server.p8",
            "credentials.json",
            "secrets.yaml",
            "api-key.txt",
            ".npmrc",
            ".pgpass",
            "shop.db",
            "old/shop.h2.db",
            "old/data.sqlite3",
            "old/shop.dump",
            "old/dump.sql",
            "exports/customers.csv",
            "copy-20261220T100000Z/customers.txt",
            "backup.zip",
            "config.json.bak-20261224",
            "db.definition.json~",
        ];
        for path in private {
            write(model.join(path), "private");
        }
        // Renamed, but still what it is.
        write(model.join("notes/innocent.txt"), "-----BEGIN RSA PRIVATE KEY-----\nabc\n");
        write(model.join("notes/picture.png"), "SQLite format 3\u{0}rest");
        write(model.join("notes/settings.json"), "H:2,block:3,blockSize:1000");

        let design = [
            "migrations/001-split/convert.sql",
            "packs/crm/demo/data/customers.json",
            "packs/logs/pack.json",
            "packs/secrets/pack.json",
            "notes/readme.txt",
        ];
        for path in design {
            write(model.join(path), "design");
        }

        let made = duplicate(&dir, "second").unwrap();
        let copy = Path::new(&made.directory);
        for path in private.iter().chain(&["notes/innocent.txt", "notes/picture.png", "notes/settings.json"]) {
            assert!(!copy.join(path).exists(), "{path} was copied");
        }
        for path in design {
            assert!(copy.join(path).is_file(), "{path} is part of the design");
        }
    }

    #[test]
    fn a_copy_blanks_every_kind_of_secret_in_the_settings() {
        let scratch = Scratch::new("settings");
        let dir = made_app(&scratch.0, "shop");
        write(
            Path::new(&dir).join("config.json"),
            r#"{"storage":{"secretAccessKey":"LEAK1","access_key":"LEAK2","privateKey":"LEAK3"},
                "mail":{"smtpPass":"LEAK4","passphrase":"LEAK5","api-key":"LEAK6"},
                "links":{"connectionString":"Server=x;Password=LEAK7","url":"https://bob:LEAK8@example.org/x",
                         "jdbcUrl":"jdbc:postgresql://db/x?user=a&password=LEAK9","webhookUrl":"https://hooks/LEAK10"},
                "auth":{"authorization":"Bearer LEAK11","credentials":{"value":"LEAK12"}},
                "kept":{"maxTokens":5,"runtimeUrl":"http://localhost:8080/"}}"#,
        );
        write(Path::new(&dir).join("packs/crm/config.json"), r#"{"password":"LEAK13"}"#);

        let made = duplicate(&dir, "second").unwrap();
        let copy = Path::new(&made.directory);
        for file in ["config.json", "packs/crm/config.json"] {
            let text = fs::read_to_string(copy.join(file)).unwrap();
            assert!(!text.contains("LEAK"), "{file} carries a secret: {text}");
        }
        let kept = read_json(&copy.join("config.json")).unwrap();
        assert_eq!(kept["kept"]["maxTokens"], 5);
        assert_eq!(kept["kept"]["runtimeUrl"], "http://localhost:8080/");
    }

    #[test]
    fn a_copy_is_refused_when_the_settings_cannot_be_read() {
        let scratch = Scratch::new("unreadable");
        let dir = made_app(&scratch.0, "shop");
        write(Path::new(&dir).join("db.definition.json"), "{ \"database\": { \"password\": \"LEAK\", } }");
        assert_eq!(duplicate(&dir, "second").unwrap_err().reason, "copy-failed");
        let left: Vec<String> = fs::read_dir(&scratch.0).unwrap().map(|e| e.unwrap().file_name().to_string_lossy().to_string()).collect();
        assert_eq!(left, vec!["shop".to_string()], "no half copy stays behind");
    }

    #[test]
    fn a_copy_never_takes_the_place_of_something_that_is_there() {
        let scratch = Scratch::new("taken");
        let dir = made_app(&scratch.0, "shop");
        fs::create_dir_all(scratch.0.join("elsewhere")).unwrap();
        link_folder(&scratch.0.join("second"), &scratch.0.join("elsewhere"));
        fs::create_dir_all(scratch.0.join("third")).unwrap();
        assert_eq!(duplicate(&dir, "second").unwrap_err().reason, "target-exists");
        assert_eq!(duplicate(&dir, "third").unwrap_err().reason, "target-exists");
        assert!(is_link(&scratch.0.join("second")), "the person's shortcut was removed");
    }

    /// A file that cannot be read half-way through: the copy is taken back.
    #[cfg(windows)]
    #[test]
    fn a_copy_that_fails_half_way_leaves_nothing() {
        use std::os::windows::fs::OpenOptionsExt;
        let scratch = Scratch::new("halfway");
        let dir = made_app(&scratch.0, "shop");
        write(Path::new(&dir).join("zz/held.txt"), "x");
        let held = fs::OpenOptions::new().read(true).share_mode(0).open(Path::new(&dir).join("zz/held.txt")).unwrap();
        assert_eq!(duplicate(&dir, "second").unwrap_err().reason, "copy-failed");
        let left: Vec<String> = fs::read_dir(&scratch.0).unwrap().map(|e| e.unwrap().file_name().to_string_lossy().to_string()).collect();
        assert_eq!(left, vec!["shop".to_string()]);
        drop(held);
    }

    #[test]
    fn a_copy_never_points_at_the_originals_database_file() {
        let scratch = Scratch::new("h2path");
        let dir = made_app(&scratch.0, "shop");
        write(Path::new(&dir).join("db.definition.json"), r#"{"database":{"engine":"H2Local","username":"sa",
            "password":"","h2FilePath":"D:/shared/shop.mv.db","createInternalTables":true,
            "createBusinessTables":true},"schemaLifecycle":{"strategy":"KeepExistingIfCompatible",
            "allowDestructiveRecreate":false,"destructiveRecreateConfirmation":"","scope":"NpdevOwnedTablesOnly"}}"#);

        let made = duplicate(&dir, "twin").unwrap();
        assert!(made.database_changed);
        let db = read_json(&Path::new(&made.directory).join("db.definition.json")).unwrap();
        assert!(db["database"].get("h2FilePath").is_none());
    }
}
