//! Apps screen: "Backups". Two kinds of copy exist for an app, and this module adds no third way of making one:
//!
//!   * "manual": made here with `npdev db export`, the command the Data screen already runs. It is kept in the app's
//!     own folder but outside `data/`, so neither Reset nor regeneration removes it, and Delete leaves it;
//!   * "update": what an app update saved in `<app>/data/backups/pre-upgrade-<UTC>` (npdev_app_upgrade.py).
//!
//! Nothing is restored here, and nothing is removed except from a copy this module just started: NPDev's own tables,
//! and the whole copy when it could not be finished.

use std::{
    fs,
    path::{Path, PathBuf},
};

use serde::Serialize;
use serde_json::Value;

use crate::app_manage::{self, Layout, Refusal};

const MANUAL_PREFIX: &str = "copy-";
const UPDATE_PREFIX: &str = "pre-upgrade-";

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Backup {
    /// "manual" | "update"
    pub kind: &'static str,
    pub path: String,
    /// "2026-12-24T08:00:00Z", or "" when the folder name carries no time.
    pub made_at: String,
    pub files: u64,
    pub bytes: u64,
}

/// Where the copies made here live.
pub fn manual_dir(layout: &Layout) -> PathBuf {
    match &layout.wrapper {
        // An app that is itself called "Backups" already has a folder of that name: its design, which Delete removes.
        Some(wrapper) => {
            let taken = layout.model_dir.file_name().is_some_and(|n| n.eq_ignore_ascii_case("Backups"));
            wrapper.join(if taken { "Record-Backups" } else { "Backups" })
        }
        None => {
            let mut name = layout.model_dir.file_name().unwrap_or_default().to_os_string();
            name.push("-backups");
            layout.model_dir.with_file_name(name)
        }
    }
}

/// Every copy there is for the app, newest first.
pub fn list(directory: &str) -> Vec<Backup> {
    let layout = app_manage::layout_of(directory);
    let mut found = Vec::new();
    collect(&manual_dir(&layout), MANUAL_PREFIX, "manual", &mut found);
    // A `<name>-app` beside a folder that is not the app's own must prove it was generated.
    if layout.wrapper.is_some() || app_manage::looks_generated(&layout.built_dir) {
        collect(&layout.built_dir.join("data").join("backups"), UPDATE_PREFIX, "update", &mut found);
    }
    found.sort_by(|a, b| b.made_at.cmp(&a.made_at).then_with(|| b.path.cmp(&a.path)));
    found
}

fn collect(dir: &Path, prefix: &str, kind: &'static str, out: &mut Vec<Backup>) {
    let Ok(entries) = fs::read_dir(dir) else { return };
    for entry in entries.filter_map(|e| e.ok()) {
        let name = entry.file_name().to_string_lossy().to_string();
        let Some(stamp) = name.strip_prefix(prefix) else { continue };
        if !fs::symlink_metadata(entry.path()).is_ok_and(|m| m.is_dir()) {
            continue;
        }
        let (files, bytes) = app_manage::measure(&entry.path());
        out.push(Backup {
            kind,
            path: entry.path().to_string_lossy().to_string(),
            made_at: made_at(stamp),
            files,
            bytes,
        });
    }
}

/// "20261224T080000Z" (or "...Z-2") -> "2026-12-24T08:00:00Z"; anything else -> "".
pub fn made_at(stamp: &str) -> String {
    let b = stamp.as_bytes();
    let shaped = b.len() >= 16
        && b[..8].iter().all(u8::is_ascii_digit)
        && b[8] == b'T'
        && b[9..15].iter().all(u8::is_ascii_digit)
        && b[15] == b'Z';
    if !shaped {
        return String::new();
    }
    format!(
        "{}-{}-{}T{}:{}:{}Z",
        &stamp[..4],
        &stamp[4..6],
        &stamp[6..8],
        &stamp[9..11],
        &stamp[11..13],
        &stamp[13..15]
    )
}

fn has_jar(app: &Path) -> bool {
    fs::read_dir(app.join("build").join("libs")).is_ok_and(|entries| {
        entries.filter_map(|e| e.ok()).any(|e| {
            let name = e.file_name().to_string_lossy().to_lowercase();
            name.ends_with(".jar") && !name.ends_with("-plain.jar")
        })
    })
}

/// The folder `npdev db export` / `db import` must be pointed at. The list keeps an app's model folder, and those
/// commands look for the built jar and `_ops` -- which live in `<name>-app`. A folder that has its own jar stays.
pub fn built_app_for(directory: &str) -> String {
    if has_jar(Path::new(directory)) {
        return directory.to_string();
    }
    let layout = app_manage::layout_of(directory);
    let trusted = layout.wrapper.is_some() || app_manage::looks_generated(&layout.built_dir);
    if trusted && has_jar(&layout.built_dir) {
        return layout.built_dir.to_string_lossy().to_string();
    }
    directory.to_string()
}

/// Is there a built app to copy the records from?
pub fn can_back_up(directory: &str) -> bool {
    has_jar(Path::new(&built_app_for(directory)))
}

/// Creates the empty folder for a new copy. `now_iso` is "2026-12-24T08:00:00Z".
pub fn new_folder(directory: &str, now_iso: &str) -> Result<PathBuf, Refusal> {
    let layout = app_manage::layout_of(directory);
    if !layout.model_dir.is_dir() {
        return Err(Refusal::new("not-an-app", layout.model_dir.to_string_lossy()));
    }
    if !can_back_up(directory) {
        return Err(Refusal::new("not-built", directory));
    }
    let root = manual_dir(&layout);
    if app_manage::is_link(&root) {
        return Err(Refusal::new("linked-folder", root.to_string_lossy()));
    }
    let failed = |e: std::io::Error| Refusal::new("backup-failed", e.to_string());
    fs::create_dir_all(&root).map_err(failed)?;
    let stamp: String = now_iso.chars().filter(char::is_ascii_alphanumeric).collect();
    let mut folder = root.join(format!("{MANUAL_PREFIX}{stamp}"));
    let mut n = 2;
    loop {
        match fs::create_dir(&folder) {
            Ok(()) => return Ok(folder),
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists && n < 100 => {
                folder = root.join(format!("{MANUAL_PREFIX}{stamp}-{n}"));
                n += 1;
            }
            Err(e) => return Err(failed(e)),
        }
    }
}

/// The counters behind auto-numbered fields: the one `npdev_` table whose rows are the app's. Records brought back
/// without them would be numbered again from 1.
const COUNTERS: &str = "npdev_sequence_counter";

/// `npdev db export --scope business` also writes NPDev's and Flyway's own tables. Bringing those back fails on the
/// rows already there, before all of the person's own tables are in, so a copy keeps only the app's records.
fn drop_internal_tables(folder: &Path) -> std::io::Result<()> {
    let manifest_path = folder.join("manifest.json");
    if !manifest_path.is_file() {
        return Ok(());
    }
    let mut manifest: Value = serde_json::from_str(&fs::read_to_string(&manifest_path)?)?;
    let mut dropped = Vec::new();
    if let Some(tables) = manifest.get_mut("tables").and_then(Value::as_array_mut) {
        tables.retain(|table| {
            let name = table["table"].as_str().unwrap_or_default();
            let lower = name.to_ascii_lowercase();
            let internal = lower == "flyway_schema_history" || (lower.starts_with("npdev_") && lower != COUNTERS);
            if internal {
                dropped.push(name.to_string());
            }
            !internal
        });
    }
    for name in &dropped {
        fs::remove_file(folder.join(format!("{name}.csv")))?;
    }
    fs::write(&manifest_path, serde_json::to_string_pretty(&manifest)?)
}

/// After the export. A copy that has records and whose export succeeded stays. Anything else is removed, so a half
/// copy never sits in the list looking like a good one. Call it only with a folder `new_folder` returned.
pub fn settle(folder: &Path, exported: bool) -> Result<(), &'static str> {
    let exported = exported && drop_internal_tables(folder).is_ok();
    let records = fs::read_dir(folder).is_ok_and(|entries| {
        entries.filter_map(|e| e.ok()).any(|e| {
            let name = e.file_name().to_string_lossy().to_ascii_lowercase();
            name != "manifest.json" && name != format!("{COUNTERS}.csv")
        })
    });
    if exported && records {
        return Ok(());
    }
    let _ = app_manage::remove_tree(folder);
    // An empty Backups folder would keep Delete from removing the app's own folder. `remove_dir` takes only empty ones.
    if let Some(root) = folder.parent() {
        let _ = fs::remove_dir(root);
    }
    Err(if exported { "nothing-to-copy" } else { "backup-failed" })
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Scratch(PathBuf);

    impl Scratch {
        fn new(label: &str) -> Scratch {
            let stamp = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos();
            let dir = std::env::temp_dir().join(format!("npdev-backups-{label}-{stamp}"));
            fs::create_dir_all(&dir).unwrap();
            Scratch(dir)
        }

        fn file(&self, relative: &str) -> PathBuf {
            let path = relative.split('/').fold(self.0.clone(), |p, part| p.join(part));
            fs::create_dir_all(path.parent().unwrap()).unwrap();
            fs::write(&path, "x").unwrap();
            path
        }

        /// `<scratch>/shop/shop`, the layout the Manager gives a new app.
        fn app(&self) -> String {
            self.file("shop/shop/model.json");
            self.0.join("shop").join("shop").to_string_lossy().to_string()
        }
    }

    impl Drop for Scratch {
        fn drop(&mut self) {
            let _ = app_manage::remove_tree(&self.0);
        }
    }

    #[test]
    fn export_and_import_are_pointed_at_the_built_app() {
        let scratch = Scratch::new("built");
        let model = scratch.app();
        assert_eq!(built_app_for(&model), model, "nothing built yet: left alone, the CLI says what is wrong");
        assert!(!can_back_up(&model));
        scratch.file("shop/shop-app/build/libs/shop-plain.jar");
        assert!(!can_back_up(&model), "the plain jar is not the app");
        scratch.file("shop/shop-app/build/libs/shop.jar");
        let built = scratch.0.join("shop").join("shop-app").to_string_lossy().to_string();
        assert_eq!(app_manage::norm(Path::new(&built_app_for(&model))), app_manage::norm(Path::new(&built)));
        assert_eq!(built_app_for(&built), built, "a folder with its own jar stays");
    }

    #[test]
    fn a_flat_app_does_not_read_a_neighbour_that_was_not_generated() {
        let scratch = Scratch::new("flat");
        scratch.file("work/shop/model.json");
        scratch.file("work/shop-app/build/libs/other.jar");
        scratch.file("work/shop-app/data/backups/pre-upgrade-20260101T000000Z/a.txt");
        let model = scratch.0.join("work").join("shop").to_string_lossy().to_string();
        assert_eq!(built_app_for(&model), model);
        assert!(list(&model).is_empty());
    }

    #[test]
    fn both_kinds_are_listed_newest_first() {
        let scratch = Scratch::new("list");
        let model = scratch.app();
        scratch.file("shop/Backups/copy-20261220T100000Z/widgets.csv");
        scratch.file("shop/Backups/notes.txt");
        scratch.file("shop/shop-app/data/backups/pre-upgrade-20261222T090000Z/code/app.jar");
        let found = list(&model);
        assert_eq!(found.iter().map(|b| b.kind).collect::<Vec<_>>(), ["update", "manual"]);
        assert_eq!(found[0].made_at, "2026-12-22T09:00:00Z");
        assert_eq!((found[1].files, found[1].bytes), (1, 1));
    }

    #[test]
    fn a_new_copy_gets_its_own_folder_and_a_failed_or_empty_one_is_removed() {
        let scratch = Scratch::new("new");
        let model = scratch.app();
        assert_eq!(new_folder(&model, "2026-12-24T08:00:00Z").unwrap_err().reason, "not-built");
        scratch.file("shop/shop-app/build/libs/shop.jar");
        let first = new_folder(&model, "2026-12-24T08:00:00Z").unwrap();
        let second = new_folder(&model, "2026-12-24T08:00:00Z").unwrap();
        assert_ne!(first, second);
        assert_eq!(made_at(second.file_name().unwrap().to_str().unwrap().strip_prefix(MANUAL_PREFIX).unwrap()), "2026-12-24T08:00:00Z");
        assert_eq!(settle(&first, true), Err("nothing-to-copy"));
        assert!(!first.exists());
        fs::write(second.join("half.csv"), "x").unwrap();
        assert_eq!(settle(&second, false), Err("backup-failed"));
        assert!(!second.exists());
        assert!(!second.parent().unwrap().exists(), "no empty Backups folder is left behind");
        let third = new_folder(&model, "2026-12-24T09:00:00Z").unwrap();
        fs::write(third.join("widgets.csv"), "x").unwrap();
        assert_eq!(settle(&third, true), Ok(()));
        assert!(third.exists());
    }

    #[test]
    fn a_copy_holds_the_apps_records_and_none_of_npdevs_own_tables() {
        let scratch = Scratch::new("internal");
        for name in ["customers.csv", "flyway_schema_history.csv", "npdev_schema_history.csv"] {
            scratch.file(&format!("copy/{name}"));
        }
        let folder = scratch.0.join("copy");
        fs::write(
            folder.join("manifest.json"),
            r#"{"format":"csv","tables":[{"table":"customers"},{"table":"flyway_schema_history"},
                {"table":"NPDEV_SCHEMA_HISTORY"}]}"#,
        )
        .unwrap();
        assert_eq!(settle(&folder, true), Ok(()));
        let manifest = fs::read_to_string(folder.join("manifest.json")).unwrap();
        assert!(manifest.contains("customers"));
        assert!(!manifest.to_lowercase().contains("schema_history"), "{manifest}");
        assert!(folder.join("customers.csv").is_file());
        assert!(!folder.join("flyway_schema_history.csv").exists());
        assert!(!folder.join("npdev_schema_history.csv").exists());

        // Nothing of the person's own left: that is not a backup.
        let empty = scratch.0.join("only-internal");
        scratch.file("only-internal/flyway_schema_history.csv");
        fs::write(empty.join("manifest.json"), r#"{"tables":[{"table":"flyway_schema_history"}]}"#).unwrap();
        assert_eq!(settle(&empty, true), Err("nothing-to-copy"));
        assert!(!empty.exists());
    }

    #[test]
    fn a_copy_keeps_the_auto_numbering_counters_which_alone_are_not_a_copy() {
        let scratch = Scratch::new("counters");
        for name in ["invoices.csv", "npdev_sequence_counter.csv"] {
            scratch.file(&format!("copy/{name}"));
        }
        let folder = scratch.0.join("copy");
        fs::write(folder.join("manifest.json"), r#"{"tables":[{"table":"invoices"},{"table":"npdev_sequence_counter"}]}"#)
            .unwrap();
        assert_eq!(settle(&folder, true), Ok(()));
        assert!(folder.join("npdev_sequence_counter.csv").is_file());
        assert!(fs::read_to_string(folder.join("manifest.json")).unwrap().contains("npdev_sequence_counter"));

        let bare = scratch.0.join("bare");
        scratch.file("bare/npdev_sequence_counter.csv");
        fs::write(bare.join("manifest.json"), r#"{"tables":[{"table":"npdev_sequence_counter"}]}"#).unwrap();
        assert_eq!(settle(&bare, true), Err("nothing-to-copy"));
    }

    #[test]
    fn delete_keeps_the_copies_made_here_and_says_so() {
        let scratch = Scratch::new("delete");
        let model = scratch.app();
        scratch.file("shop/shop-app/_ops/Start-App.ps1");
        scratch.file("shop/shop-app/data/backups/pre-upgrade-20261222T090000Z/a.txt");
        let copy = scratch.file("shop/Backups/copy-20261220T100000Z/widgets.csv");
        let protection = app_manage::Protected { folders: Vec::new(), trees: Vec::new(), other_apps: Vec::new() };
        let plan = app_manage::plan_delete(&model, &protection).unwrap();
        let backups = scratch.0.join("shop").join("Backups");
        assert_eq!(plan.backups_kept.as_deref().map(|p| app_manage::norm(Path::new(p))), Some(app_manage::norm(&backups)));
        assert!(plan.kept.is_empty(), "the copies are said once, not twice: {:?}", plan.kept);
        assert_eq!(plan.update_backups, 1);
        app_manage::remove_targets(&plan.targets).unwrap();
        assert!(copy.is_file());
        assert!(!scratch.0.join("shop").join("shop-app").exists());
    }
}
