//! The checks a command makes on its own arguments. The window draws text from catalogs, model servers and other
//! people's app folders, so a command never trusts what the page sends: it checks it here before it opens, reads,
//! removes or downloads anything.

use std::path::{Component, Path, PathBuf, Prefix};

/// What "open this file" may open: the reports, logs and notes the screens link to. Nothing Windows would run.
const OPENABLE: [&str; 4] = ["txt", "log", "json", "md"];

/// A path on this computer's drives: absolute, and neither a network path nor a device path.
pub fn local_path(path: &str) -> Result<PathBuf, String> {
    let refused = || format!("{path} is not a full path on this computer (network paths are not accepted)");
    let parsed = Path::new(path);
    if !parsed.is_absolute() {
        return Err(refused());
    }
    if cfg!(windows) {
        let mut parts = parsed.components();
        let on_a_drive = matches!(parts.next(), Some(Component::Prefix(p))
            if matches!(p.kind(), Prefix::Disk(_) | Prefix::VerbatimDisk(_)));
        // A ':' after the drive letter names a hidden data stream, never a file or a folder.
        if !on_a_drive || parts.any(|c| matches!(c, Component::Normal(n) if n.to_string_lossy().contains(':'))) {
            return Err(refused());
        }
    }
    Ok(parsed.to_path_buf())
}

/// What "open this folder" may open: a folder that exists here. Opening a file can start a program.
pub fn existing_folder(path: &str) -> Result<PathBuf, String> {
    let folder = local_path(path)?;
    if !folder.is_dir() {
        return Err(format!("{path} is not a folder on this computer"));
    }
    Ok(folder)
}

fn has_extension(path: &Path, allowed: &[&str]) -> bool {
    path.extension().and_then(|e| e.to_str()).is_some_and(|e| allowed.iter().any(|a| e.eq_ignore_ascii_case(a)))
}

/// What "open this file" may open: a report, a log or a note -- never a program or a script.
pub fn openable_file(path: &str) -> Result<PathBuf, String> {
    let file = local_path(path)?;
    let real = std::fs::canonicalize(&file).map_err(|e| format!("could not open {path}: {e}"))?;
    // Both names: Windows picks the program from the one it is given, and a link can point at something else.
    if !real.is_file() || !has_extension(&file, &OPENABLE) || !has_extension(&real, &OPENABLE) {
        return Err(format!("{path} is not a report or log file (.{})", OPENABLE.join(", .")));
    }
    Ok(file)
}

/// A web address for the system browser: `http` or `https` only, returned in its normalised (percent-encoded) form,
/// so a quote or a space in it cannot become a second argument of the browser.
pub fn web_url(url: &str) -> Result<String, String> {
    let parsed = reqwest::Url::parse(url).map_err(|_| format!("not a web address: {url}"))?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return Err(format!("only http and https addresses are opened, not {}:", parsed.scheme()));
    }
    Ok(parsed.into())
}

/// Whether the address is this computer, by name: `localhost` or `127.0.0.1`.
pub fn is_this_computer(url: &str) -> bool {
    reqwest::Url::parse(url).is_ok_and(|u| {
        matches!(u.scheme(), "http" | "https") && matches!(u.host_str(), Some("localhost" | "127.0.0.1"))
    })
}

/// A release tag as this project writes them. It becomes a folder name and a piece of a download address.
pub fn release_tag(tag: &str) -> Result<(), String> {
    let plain = !tag.is_empty()
        && tag.len() <= 100
        && tag.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-'))
        && !tag.starts_with(['.', '-'])
        && !tag.ends_with('.')
        && !tag.contains("..");
    if !plain {
        return Err(format!("{tag:?} is not a version name"));
    }
    Ok(())
}

/// A `.json` file that really is inside `root` (links and `..` resolved first).
pub fn json_inside(path: &str, root: &Path) -> Result<PathBuf, String> {
    let file = local_path(path)?;
    let real = std::fs::canonicalize(&file).map_err(|e| format!("could not read {path}: {e}"))?;
    let inside = std::fs::canonicalize(root).is_ok_and(|root| real.starts_with(root));
    if !inside || !has_extension(&real, &["json"]) {
        return Err(format!("{path} is not a report under {}", root.display()));
    }
    Ok(real)
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    /// A fresh folder under the system temp folder, removed by the test that made it.
    pub(crate) fn scratch(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("npdev-guard-{}-{name}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    pub(crate) fn file(dir: &Path, name: &str) -> String {
        let path = name.split('/').fold(dir.to_path_buf(), |p, part| p.join(part));
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        std::fs::write(&path, "{}").unwrap();
        path.to_string_lossy().into_owned()
    }

    #[test]
    fn only_web_addresses_reach_the_browser() {
        for bad in [
            "file:///C:/Windows/System32/calc.exe", "C:\\Windows\\System32\\calc.exe", "\\\\server\\share\\x.cmd",
            "javascript:alert(1)", "ms-msdt:/id", "mailto:someone@example.com", "localhost:8080", "calc.exe", "",
        ] {
            assert!(web_url(bad).is_err(), "{bad:?} must be refused");
        }
        for same in [
            "http://localhost:8080/model-map.html#npdev-key=a%2Bb",
            "https://github.com/x/y/issues/new?title=A%20b&body=c",
        ] {
            assert_eq!(web_url(same).unwrap(), same);
        }
        let quoted = web_url("https://example.com/a\" --flag=\"b").unwrap();
        assert!(!quoted.contains('"') && !quoted.contains(' '), "{quoted}");
    }

    #[test]
    fn open_folder_takes_only_a_folder_that_exists_on_this_computer() {
        let dir = scratch("folder");
        let script = file(&dir, "run.cmd");
        assert_eq!(existing_folder(&dir.to_string_lossy()).unwrap(), dir);
        assert!(existing_folder(&script).is_err(), "a file is not a folder");
        assert!(existing_folder(&dir.join("missing").to_string_lossy()).is_err());
        assert!(existing_folder(".").is_err(), "a relative path depends on where the Manager started");
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[cfg(windows)]
    #[test]
    fn a_network_or_device_path_is_not_a_local_path() {
        for bad in [
            "\\\\server\\share\\a", "//server/share/a", "\\\\?\\UNC\\server\\share", "\\\\.\\pipe\\x", "C:relative",
            "C:\\a\\file.cmd:hidden.txt",
        ] {
            assert!(local_path(bad).is_err(), "{bad}");
        }
        for good in ["C:\\Users\\x\\my apps", "D:/Build/digest-logs/a.log", "\\\\?\\C:\\Users\\x"] {
            assert!(local_path(good).is_ok(), "{good}");
        }
    }

    #[test]
    fn open_file_takes_reports_and_logs_but_never_a_program() {
        let dir = scratch("openfile");
        for good in ["FIRST_ADMIN.txt", "job.log", "truth-rollup.json", "notes.MD"] {
            assert!(openable_file(&file(&dir, good)).is_ok(), "{good}");
        }
        for bad in ["a.cmd", "a.bat", "a.exe", "a.hta", "a.ps1", "a.lnk", "a.vbs", "a.js", "a.html", "noextension"] {
            assert!(openable_file(&file(&dir, bad)).is_err(), "{bad}");
        }
        assert!(openable_file(&dir.to_string_lossy()).is_err(), "a folder is not a file");
        assert!(openable_file(&dir.join("missing.txt").to_string_lossy()).is_err());
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn only_this_computer_counts_as_this_computer() {
        for yes in ["http://localhost:8080", "http://127.0.0.1:8092/", "https://LOCALHOST:8443"] {
            assert!(is_this_computer(yes), "{yes}");
        }
        for no in [
            "http://example.com", "http://localhost.example.com:8080", "http://127.0.0.1.example.com",
            "http://localhost:80@example.com/", "https://192.168.1.5:8080", "file:///localhost", "localhost:8080",
        ] {
            assert!(!is_this_computer(no), "{no}");
        }
    }

    #[test]
    fn a_release_tag_cannot_name_another_folder_or_address() {
        for good in ["beta1.5", "beta1.22", "npdev-official-beta-20260428-062512", "v0_1"] {
            assert!(release_tag(good).is_ok(), "{good}");
        }
        for bad in [
            "", ".", "..", "../x", "a/b", "a\\b", "C:\\Users", "/etc", "x..y", "-x", ".x", "beta1.5.", "a b",
            "a?x=1", "a#b", "%2e%2e",
        ] {
            assert!(release_tag(bad).is_err(), "{bad:?}");
        }
    }

    #[test]
    fn a_report_is_read_only_from_inside_its_root() {
        let dir = scratch("jsonroot");
        let root = dir.join("evals");
        let inside = file(&root, "run-1/results.json");
        let outside = file(&dir, "secret.json");
        let not_json = file(&root, "run-1/api-key.env");
        assert!(json_inside(&inside, &root).is_ok());
        let climbing = root.join("..").join("secret.json").to_string_lossy().into_owned();
        for bad in [outside, climbing, not_json] {
            assert!(json_inside(&bad, &root).is_err(), "{bad}");
        }
        assert!(json_inside(&inside, &dir.join("no-such-root")).is_err());
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
