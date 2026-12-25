//! Starter apps: which ones the installed NPDev has (`npdev init --list`), and the guide a starter leaves beside
//! the app it creates. The plain words the New-app screen shows for each are in `ui/apps.js`.

use serde_json::{json, Value};
use std::path::Path;

/// `STARTER.md` is a page of text. Anything far larger is not the guide, and drawing it would freeze the window.
const GUIDE_LIMIT: u64 = 64 * 1024;

/// A starter id New app may ask `init --from` for: `starter-`, then lower-case letters, digits and dashes.
pub fn is_starter_id(id: &str) -> bool {
    id.strip_prefix("starter-")
        .is_some_and(|rest| !rest.is_empty() && rest.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-'))
}

/// The starters in `npdev init --list --json`, as `{id, description}`, in the CLI's own order.
pub fn starters_of(listing: &Value) -> Vec<Value> {
    listing
        .get("samples")
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter_map(|sample| {
            let id = sample.get("name").and_then(Value::as_str).filter(|name| is_starter_id(name))?;
            let description = sample.get("description").and_then(Value::as_str).unwrap_or("");
            Some(json!({ "id": id, "description": description }))
        })
        .collect()
}

/// The guide `init --from <starter>` copied beside the app's model, or `None` for an app without one.
pub fn read_guide(app_dir: &str) -> Option<String> {
    let path = Path::new(app_dir).join("STARTER.md");
    let meta = std::fs::metadata(&path).ok()?;
    if !meta.is_file() || meta.len() > GUIDE_LIMIT {
        return None;
    }
    std::fs::read_to_string(path).ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_starters_are_offered_and_an_odd_name_is_not_one() {
        let listing = json!({ "samples": [
            { "name": "starter-shop", "description": "Small shop." },
            { "name": "canonical-demo", "description": "Reference." },
            { "name": "starter-" },
            { "name": "starter-../x" },
            { "name": "starter-appointments" },
        ]});
        let ids: Vec<String> = starters_of(&listing).iter().map(|s| s["id"].as_str().unwrap().to_string()).collect();
        assert_eq!(ids, ["starter-shop", "starter-appointments"]);
        assert!(starters_of(&json!({ "ok": false })).is_empty());
        assert!(!is_starter_id("12works/gift-idea-tracker") && !is_starter_id("starter-A"));
    }

    #[test]
    fn the_guide_is_read_only_from_an_app_that_has_one() {
        let dir = std::env::temp_dir().join(format!("npdev-guide-test-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let at = dir.to_string_lossy().into_owned();
        assert_eq!(read_guide(&at), None);
        std::fs::write(dir.join("STARTER.md"), "# Shop\n").unwrap();
        assert_eq!(read_guide(&at).as_deref(), Some("# Shop\n"));
        std::fs::write(dir.join("STARTER.md"), "x".repeat(GUIDE_LIMIT as usize + 1)).unwrap();
        assert_eq!(read_guide(&at), None);
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
