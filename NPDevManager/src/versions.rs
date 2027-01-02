//! NPDev itself: tag list (cached, GitHub API is rate-limited unauthenticated), tag-zip download
//! (no git CLONE required -- SPEC.md §6: 7.0 MB vs 49 MB of git history), and the M7 Versions
//! screen's list/remove. Each installed tag is one folder under `state::versions_dir()/<tag>/` --
//! removal is exactly `rm -rf` on that one folder, nothing else, so it is honest about what
//! "remove" means. `install_version` best-effort shells out to `git` once, after unzipping, to
//! stamp the tag onto the installed copy (see `stamp_git_tag_for_setup`) -- this is a separate,
//! narrower use than the "no git required" download path above: it makes `npdev setup`'s
//! existing fast-path detection work for a Manager-installed version, and silently no-ops if git
//! isn't present, so it never turns git into a hard requirement.

use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

use crate::{guard, state};

const REPO: &str = "MarceloGiazzon/NPDevGeneral";
const TAG_CACHE_TTL_SECS: u64 = 60 * 60; // 1 hour -- unauthenticated GitHub API is rate-limited.

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TagInfo {
    pub name: String,
    pub committed_at: String,
}

#[derive(Debug, Deserialize)]
struct GhTag {
    name: String,
    commit: GhTagCommit,
}

#[derive(Debug, Deserialize)]
struct GhTagCommit {
    sha: String,
}

#[derive(Debug, Deserialize)]
struct GhCommit {
    commit: GhCommitInner,
}

#[derive(Debug, Deserialize)]
struct GhCommitInner {
    committer: GhCommitter,
}

#[derive(Debug, Deserialize)]
struct GhCommitter {
    date: String,
}

#[derive(Debug, Serialize, Deserialize)]
struct TagCache {
    fetched_at_epoch_secs: u64,
    tags: Vec<TagInfo>,
}

fn tag_cache_path() -> PathBuf {
    state::manager_home().join("tag-cache.json")
}

fn now_epoch_secs() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or(Duration::ZERO).as_secs()
}

fn read_cache_of_any_age() -> Option<TagCache> {
    let text = std::fs::read_to_string(tag_cache_path()).ok()?;
    serde_json::from_str(&text).ok()
}

fn read_cache() -> Option<TagCache> {
    let cache = read_cache_of_any_age()?;
    if now_epoch_secs().saturating_sub(cache.fetched_at_epoch_secs) < TAG_CACHE_TTL_SECS {
        Some(cache)
    } else {
        None
    }
}

fn write_cache(tags: &[TagInfo]) {
    let cache = TagCache {
        fetched_at_epoch_secs: now_epoch_secs(),
        tags: tags.to_vec(),
    };
    if let Ok(text) = serde_json::to_string_pretty(&cache) {
        let _ = std::fs::create_dir_all(state::manager_home());
        let _ = std::fs::write(tag_cache_path(), text);
    }
}

/// Newest tag first (by commit date -- tag names in this repo are not consistently semver, e.g.
/// `beta1.5` alongside `npdev-official-beta-20260428-062512`, so name-sorting would be wrong).
/// Cached for an hour; pass `force_refresh` to bypass the cache (e.g. a manual "Refresh" button).
pub async fn list_tags(force_refresh: bool) -> Result<Vec<TagInfo>, String> {
    list_tags_with_token(force_refresh, None).await
}

/// A GET to the GitHub API. `token` lifts the 60-requests-per-hour-per-IP limit; only the CI selftest
/// passes one (`selftest.rs`, from `NPDEV_SELFTEST_GITHUB_TOKEN`) -- the app a person runs never reads the
/// environment, so a stale shell token cannot turn a working unauthenticated list into a 401. `bearer_auth`
/// marks the header sensitive: reqwest redacts it from `Debug` output, so it cannot reach a log or an error.
fn github_get(client: &reqwest::Client, url: String, token: Option<&str>) -> reqwest::RequestBuilder {
    let request = client
        .get(url)
        .header("Accept", "application/vnd.github+json")
        .header("X-GitHub-Api-Version", "2022-11-28");
    match token.map(str::trim).filter(|t| !t.is_empty()) {
        Some(t) => request.bearer_auth(t),
        None => request,
    }
}

/// `list_tags` with an optional GitHub token (see `github_get`).
pub async fn list_tags_with_token(force_refresh: bool, token: Option<&str>) -> Result<Vec<TagInfo>, String> {
    if !force_refresh {
        if let Some(cache) = read_cache() {
            return Ok(cache.tags);
        }
    }

    let client = reqwest::Client::builder()
        .user_agent("npdev-manager/0.1")
        .build()
        .map_err(|e| e.to_string())?;

    // Check the STATUS before decoding. GitHub answers a rate-limited caller with HTTP 403 and a
    // perfectly valid JSON object -- {"message": "API rate limit exceeded for <ip>", ...} -- which
    // is simply not a Vec<GhTag>. Decoding first turned that into "tag list response did not parse",
    // a message that sends the reader looking for a schema bug instead of at the actual cause.
    // Found in CI (beta1.12's Manager harness), and a real user behind a shared IP or corporate NAT
    // hits the same 60-requests-per-hour unauthenticated limit.
    let response = github_get(&client, format!("https://api.github.com/repos/{REPO}/tags"), token)
        .send()
        .await
        .map_err(|e| format!("tag list request failed: {e}"))?;
    let status = response.status();
    if !status.is_success() {
        let body = response.text().await.unwrap_or_default();
        let hint = if status.as_u16() == 403 || status.as_u16() == 429 {
            " -- GitHub's unauthenticated API allows 60 requests per hour per IP, and this machine \
             has reached it. It resets within the hour; the version list is cached, so an earlier \
             list may still be shown."
        } else if status.as_u16() == 401 {
            " -- GitHub rejected the token it was given."
        } else {
            ""
        };
        return Err(format!(
            "GitHub returned {status} for the tag list.{hint} Response: {}",
            body.chars().take(200).collect::<String>()
        ));
    }
    let tags: Vec<GhTag> = response
        .json()
        .await
        .map_err(|e| format!("tag list response did not parse: {e}"))?;

    // This monorepo's /tags endpoint returns every tag, including the Manager's OWN release tags
    // (`manager-vX.Y.Z`) -- those are not an NPDev platform version at all, and because they can be
    // newer than the last platform beta, they sorted straight to the top of "pick a version to
    // install" (found live: `manager-v0.3.0` outranking `beta1.20` in the step-3 picker on
    // 2026-09-09). Filtered here, once, so every caller of `list_tags` gets a clean list -- and so
    // excluded tags don't burn a commit-date lookup each, out of the 60/hour unauthenticated budget.
    const NON_PLATFORM_TAG_PREFIXES: &[&str] = &["manager-v"];
    let tags: Vec<GhTag> = tags
        .into_iter()
        .filter(|t| !NON_PLATFORM_TAG_PREFIXES.iter().any(|p| t.name.starts_with(p)))
        .collect();

    let mut infos = Vec::with_capacity(tags.len());
    for tag in tags {
        // One request PER TAG on top of the list request -- 12 tags is 13 calls against a 60/hour
        // unauthenticated budget, which is why this is the step that runs out first. The date is a
        // nicety; the tag name is the thing a user picks. So a failed lookup DEGRADES rather than
        // failing the whole listing: previously one rate-limited commit call made the Manager show
        // no versions at all.
        let committed_at = match github_get(
            &client,
            format!("https://api.github.com/repos/{REPO}/commits/{}", tag.commit.sha),
            token,
        )
        .send()
        .await
        {
            Ok(r) if r.status().is_success() => match r.json::<GhCommit>().await {
                Ok(commit) => commit.commit.committer.date,
                Err(_) => String::new(),
            },
            _ => String::new(),
        };
        infos.push(TagInfo {
            name: tag.name,
            committed_at,
        });
    }
    infos.sort_by(|a, b| b.committed_at.cmp(&a.committed_at));
    write_cache(&infos);
    Ok(infos)
}

pub fn tag_zip_url(tag: &str) -> String {
    format!("https://github.com/{REPO}/archive/refs/tags/{tag}.zip")
}

/// Downloads and unzips a tag into `state::versions_dir()/<tag>/`. No checksum is published for a
/// GitHub source-archive zip (unlike the Adoptium JDK or the Phase 0 I5 runtimehost-libs asset),
/// so this relies on HTTPS transport integrity -- the same trust boundary `git clone` itself has.
pub async fn install_version(
    app_state: &state::AppState,
    tag: &str,
    on_progress: impl Fn(u64, Option<u64>) + Send + 'static,
) -> Result<(), String> {
    // The tag becomes a folder name and part of the download address, so it is checked before either is built.
    listed_tag(tag).await?;
    let dest = state::versions_dir().join(tag);
    if dest.exists() {
        return Err(format!("{tag} is already installed"));
    }
    use futures_util::StreamExt;
    let client = reqwest::Client::builder()
        .user_agent("npdev-manager/0.1")
        .build()
        .map_err(|e| e.to_string())?;
    let response = client
        .get(tag_zip_url(tag))
        .send()
        .await
        .map_err(|e| format!("download failed: {e}"))?;
    if !response.status().is_success() {
        return Err(format!("download failed: HTTP {} for tag {tag}", response.status()));
    }
    let total = response.content_length();

    let tmp_dir = std::env::temp_dir().join("npdev-manager-downloads");
    std::fs::create_dir_all(&tmp_dir).map_err(|e| e.to_string())?;
    let tmp_path = tmp_dir.join(format!("{tag}.zip"));
    let mut file = tokio::fs::File::create(&tmp_path).await.map_err(|e| e.to_string())?;

    let mut downloaded: u64 = 0;
    let mut stream = response.bytes_stream();
    use tokio::io::AsyncWriteExt;
    while let Some(chunk) = stream.next().await {
        let chunk = chunk.map_err(|e| format!("download interrupted: {e}"))?;
        file.write_all(&chunk).await.map_err(|e| e.to_string())?;
        downloaded += chunk.len() as u64;
        on_progress(downloaded, total);
    }
    file.flush().await.map_err(|e| e.to_string())?;
    drop(file);

    std::fs::create_dir_all(&dest).map_err(|e| e.to_string())?;
    {
        let f = std::fs::File::open(&tmp_path).map_err(|e| e.to_string())?;
        let mut zip = zip::ZipArchive::new(f).map_err(|e| format!("bad zip: {e}"))?;
        zip.extract(&dest).map_err(|e| format!("zip extraction failed: {e}"))?;
    }
    let _ = std::fs::remove_file(&tmp_path);

    // GitHub's tag zipball has one top-level dir like "NPDevGeneral-beta1.5/" -- flatten it so
    // `dest/NPDevCli/npdev_cli.py` is a stable path regardless of the archive's own naming.
    let entries: Vec<_> = std::fs::read_dir(&dest)
        .map_err(|e| e.to_string())?
        .filter_map(|e| e.ok())
        .collect();
    if entries.len() == 1 && entries[0].path().is_dir() {
        let inner = entries[0].path();
        for child in std::fs::read_dir(&inner).map_err(|e| e.to_string())? {
            let child = child.map_err(|e| e.to_string())?;
            let target = dest.join(child.file_name());
            std::fs::rename(child.path(), target).map_err(|e| e.to_string())?;
        }
        std::fs::remove_dir(&inner).map_err(|e| e.to_string())?;
    }

    stamp_git_tag_for_setup(&dest, tag).await;

    let mut manager = app_state.manager.lock().expect("lock poisoned");
    manager.versions.push(state::InstalledVersion {
        tag: tag.to_string(),
        installed_at: chrono_now_iso(),
    });
    if manager.current_version.is_none() {
        manager.current_version = Some(tag.to_string());
    }
    manager.save().map_err(|e| e.to_string())?;
    Ok(())
}

/// `npdev setup`'s download-vs-build decision (`_current_git_tag()` in `npdev_cli.py`) is gated
/// on `git describe --tags --exact-match HEAD` -- but `install_version` above unzips a GitHub tag
/// **archive**, which has no `.git` directory at all, so that detection always sees "no tag" and
/// setup always falls back to the ~9-10 min local build, even when a Release asset exists for
/// `tag`. Found live (2026-08-05, I4's container proof: `jarsSource` was "build" despite
/// `beta1.6` having a published asset, confirmed by I3's own direct test that the download path
/// works fine against a real `git clone`). Stamping a minimal local repo here is what lets a
/// Manager-installed version reach the same fast path a real clone gets -- best-effort and
/// entirely silent on any failure: if git isn't on this machine either, `setup` just keeps
/// working exactly the way it already did (a correct, only slower, local build).
async fn stamp_git_tag_for_setup(dest: &Path, tag: &str) {
    async fn run(dest: &Path, args: &[&str]) -> bool {
        let mut cmd = tokio::process::Command::new("git");
        cmd.args(args)
            .current_dir(dest)
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null());
        // Same reasoning as `npdev.rs::build_command` / `runtime::no_window_command`: without
        // this, each of the 5 git calls below flashes its own console window on Windows.
        #[cfg(windows)]
        {
            const CREATE_NO_WINDOW: u32 = 0x0800_0000;
            cmd.creation_flags(CREATE_NO_WINDOW);
        }
        cmd.status()
            .await
            .map(|s| s.success())
            .unwrap_or(false)
    }
    let steps: [&[&str]; 5] = [
        &["init", "--quiet"],
        &["config", "user.email", "npdev-manager@localhost"],
        &["config", "user.name", "npdev-manager"],
        &["add", "-A"],
        &["commit", "--quiet", "-m", "npdev-manager: stamp for setup's tag detection"],
    ];
    for args in steps {
        if !run(dest, args).await {
            return;
        }
    }
    run(dest, &["tag", tag]).await;
}

pub fn chrono_now_iso() -> String {
    // No chrono dependency needed for one timestamp -- SystemTime + a manual RFC3339-ish render.
    let secs = now_epoch_secs();
    humantime_like_iso(secs)
}

/// The same rendering, for a caller that already has the seconds (the Manager's own log, D10).
/// Exposed rather than duplicated: two timestamp formats in one product is how a support bundle
/// becomes hard to read.
pub fn iso_from_unix_seconds(epoch_secs: u64) -> String {
    humantime_like_iso(epoch_secs)
}

fn humantime_like_iso(epoch_secs: u64) -> String {
    // Minimal, dependency-free UTC formatting (days-since-epoch civil calendar, Howard Hinnant's
    // algorithm) -- good enough for a display timestamp in manager.json, not for calendar maths.
    let days = (epoch_secs / 86400) as i64;
    let secs_of_day = epoch_secs % 86400;
    let (h, m, s) = (secs_of_day / 3600, (secs_of_day % 3600) / 60, secs_of_day % 60);
    let z = days + 719468;
    let era = if z >= 0 { z } else { z - 146096 } / 146097;
    let doe = (z - era * 146097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m_num = if mp < 10 { mp + 3 } else { mp - 9 };
    let y_final = if m_num <= 2 { y + 1 } else { y };
    format!("{y_final:04}-{m_num:02}-{d:02}T{h:02}:{m:02}:{s:02}Z")
}

pub fn list_installed_versions(app_state: &state::AppState) -> Vec<state::InstalledVersion> {
    app_state.manager.lock().expect("lock poisoned").versions.clone()
}

pub fn remove_version(app_state: &state::AppState, tag: &str) -> Result<(), String> {
    let mut manager = app_state.manager.lock().expect("lock poisoned");
    if manager.current_version.as_deref() == Some(tag) {
        return Err(format!(
            "{tag} is the current version -- switch to another installed version first"
        ));
    }
    let dir = removable_dir(&state::versions_dir(), &manager.versions, tag)?;
    if dir.exists() {
        std::fs::remove_dir_all(&dir).map_err(|e| e.to_string())?;
    }
    manager.versions.retain(|v| v.tag != tag);
    manager.save().map_err(|e| e.to_string())?;
    Ok(())
}

/// The folder "Remove" may delete: the one of an installed version, never a path the caller composed.
pub fn removable_dir(versions_dir: &Path, installed: &[state::InstalledVersion], tag: &str) -> Result<PathBuf, String> {
    guard::release_tag(tag)?;
    if !installed.iter().any(|v| v.tag == tag) {
        return Err(format!("{tag} is not installed"));
    }
    Ok(versions_dir.join(tag))
}

/// "Download" takes only a version GitHub listed.
fn check_listed(tag: &str, tags: &[TagInfo]) -> Result<(), String> {
    guard::release_tag(tag)?;
    if !tags.iter().any(|t| t.name == tag) {
        return Err(format!("{tag} is not in the list of NPDev versions -- press Refresh and pick one from the list"));
    }
    Ok(())
}

/// `check_listed` against the list the picker was filled from (the cache, however old: asking GitHub again costs one
/// request per tag of an hourly limit), and against a fresh one only when that list does not have the tag.
async fn listed_tag(tag: &str) -> Result<(), String> {
    guard::release_tag(tag)?;
    if let Some(cache) = read_cache_of_any_age() {
        if check_listed(tag, &cache.tags).is_ok() {
            return Ok(());
        }
    }
    check_listed(tag, &list_tags(false).await?)
}

pub fn set_current_version(app_state: &state::AppState, tag: &str) -> Result<(), String> {
    let mut manager = app_state.manager.lock().expect("lock poisoned");
    if !manager.versions.iter().any(|v| v.tag == tag) {
        return Err(format!("{tag} is not installed"));
    }
    manager.current_version = Some(tag.to_string());
    manager.save().map_err(|e| e.to_string())
}

#[cfg(test)]
mod tests {
    use super::{check_listed, github_get, removable_dir, TagInfo};

    const URL: &str = "https://api.github.com/repos/x/y/tags";

    #[test]
    fn remove_takes_only_an_installed_version() {
        let root = std::path::Path::new("versions-root");
        let installed = ["beta1.5", "beta1.6", ".", ".."]
            .map(|tag| crate::state::InstalledVersion { tag: tag.to_string(), installed_at: String::new() });
        assert_eq!(removable_dir(root, &installed, "beta1.5").unwrap(), root.join("beta1.5"));
        for bad in ["beta1.7", "beta1.5.", "", ".", "..", "../x", "..\\..\\Documents", "C:\\Users", "/home"] {
            assert!(removable_dir(root, &installed, bad).is_err(), "{bad:?}");
        }
    }

    #[test]
    fn download_takes_only_a_listed_version() {
        let tags = vec![TagInfo { name: "beta1.5".to_string(), committed_at: String::new() }];
        assert!(check_listed("beta1.5", &tags).is_ok());
        for bad in ["beta1.4", "beta1.5/../../x", ""] {
            assert!(check_listed(bad, &tags).is_err(), "{bad:?}");
        }
    }

    /// The download command itself refuses before it builds a path or an address (no network, nothing written).
    #[tokio::test]
    async fn install_refuses_a_name_that_is_not_a_version() {
        let app_state = crate::state::AppState::new();
        for bad in ["../x", "..\\..\\x", "beta1.5/../../x"] {
            let error = super::install_version(&app_state, bad, |_, _| {}).await.unwrap_err();
            assert!(error.contains("is not a version name"), "{error}");
        }
    }

    #[test]
    fn a_token_becomes_a_sensitive_bearer_header_that_debug_output_does_not_show() {
        let request = github_get(&reqwest::Client::new(), URL.to_string(), Some("  ghs_secret_value  "))
            .build()
            .expect("request builds");
        let auth = request.headers().get("authorization").expect("authorization header");
        assert_eq!(auth.to_str().unwrap(), "Bearer ghs_secret_value", "the token is trimmed");
        assert!(auth.is_sensitive(), "reqwest must redact the header from Debug output");
        assert!(!format!("{request:?}").contains("ghs_secret_value"), "the token leaked into Debug output");
        assert_eq!(request.headers().get("x-github-api-version").unwrap(), "2022-11-28");
        assert_eq!(request.headers().get("accept").unwrap(), "application/vnd.github+json");
    }

    #[test]
    fn no_token_or_a_blank_one_sends_no_authorization_header() {
        for token in [None, Some(""), Some("   ")] {
            let request = github_get(&reqwest::Client::new(), URL.to_string(), token).build().expect("request builds");
            assert!(request.headers().get("authorization").is_none(), "{token:?} must stay anonymous");
        }
    }
}
