#!/usr/bin/env python3
"""THM-1: every NPDev theme is valid DATA and meets its contrast floor.

A theme is JSON (schema npdev-theme.v1, NPDevContract/themes/theme.schema.json): 13 hex colours, two font
lists from a safe character set, a radius and an elevation. It never contains CSS. This checker is the
stdlib-Python twin of `validate()` in NPDevContract/themes/theme-engine.js (the engine the Manager and
every generated app run), so a theme that fails here would have failed in the user's window.

What it checks
--------------
1. Every built-in (NPDevContract/themes/*.json) and every seasonal test theme
   (NPDevSamples/themes/seasons/*.json): file name == `<id>.json`, structure, and WCAG 2.2 contrast
   (text 4.5:1, control edges 3:1, high-contrast 7:1). A failure NAMES THE PAIR, e.g.
   `npdev-light.json: colors: textMuted on bg is 3.1:1, needs 4.5:1`.
2. The nine built-in ids are all present (a deleted theme would silently shrink the gallery).
3. `NPDevManager/ui/tokens.css` defaults (`--t-*`) equal `npdev-dark.json` -- the window must look right
   before any script runs, and "Dark" is the default theme (owner decision D1).
4. The engine's own unit test (`theme-engine.test.cjs`) passes under Node; SKIPPED with the reason when
   Node is absent (never a silent pass).

The two byte-identical twins (theme-engine.js, a11y.css in the Manager) are pinned by twin-pair rules in
scripts/quality/twin-pair-registry.json, checked by check-twin-pair-consistency.py.

5. THM-10, the public catalogue repo (github.com/MarceloGiazzon/npdev-themes): with `--catalogue <repo>` the
   same `validate()` runs over `<repo>/themes/*.json` (each must also be self-contained, carry version, author
   and license, and not reuse a built-in id) and `<repo>/index.json` must equal what `build_index()` computes
   from those files -- sha256 over the raw file bytes. `--write-index` regenerates it. The catalogue's CI
   checks this repo out beside it and runs exactly this script, so there is one checker, not a copy.

Usage:  python scripts/quality/check-themes.py [--self-test]
        python scripts/quality/check-themes.py --catalogue <repo-dir> [--write-index]
Exit 0 = every theme valid; 1 = at least one failure (each named).
"""

from __future__ import annotations

import hashlib
import json
import re
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
THEMES_DIR = ROOT / "NPDevContract" / "themes"
SEASONS_DIR = ROOT / "NPDevSamples" / "themes" / "seasons"
TOKENS_CSS = ROOT / "NPDevManager" / "ui" / "tokens.css"
SHELL_CSS = ROOT / "NPDevGenerator" / "generator" / "src" / "main" / "resources" / "npdev-templates" / "shell.css.mustache"

# The validator lives in NPDevCli (REG-323 T4.3): the relay checks a browser AI's theme with it BEFORE writing it, so one
# module serves both callers. The four-place key rule (theme-allowed-keys-four-place) now names that module.
sys.path.insert(0, str(ROOT / "NPDevCli"))
from npdev_theme_validate import ALLOWED_KEYS, BUILT_IN_IDS, validate  # noqa: E402,F401  (ALLOWED_KEYS: re-exported)


def theme_files() -> list[Path]:
    files = [p for p in sorted(THEMES_DIR.glob("*.json")) if p.name != "theme.schema.json"]
    files += sorted(SEASONS_DIR.glob("*.json"))
    return files


def check_all_themes() -> list[str]:
    failures: list[str] = []
    seen: set[str] = set()
    for path in theme_files():
        try:
            theme = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError) as exc:
            failures.append(f"{path.name}: unreadable ({exc})")
            continue
        tid = str(theme.get("id")) if isinstance(theme, dict) else "?"
        if path.name != f"{tid}.json":
            failures.append(f"{path.name}: file name must be <id>.json (id is {tid!r})")
        if tid in seen:
            failures.append(f"{path.name}: duplicate theme id {tid!r}")
        seen.add(tid)
        strict = tid == "high-contrast"
        for err in validate(theme, strict=strict):
            failures.append(f"{path.name}: {err}")
    missing = BUILT_IN_IDS - seen
    if missing:
        failures.append(f"built-in themes missing: {sorted(missing)}")
    return failures


# C4 (UI review 2026-12-09): the default shell derives three colours from whatever theme is active instead of hard-coding
# them, so the claim "every built-in theme keeps its contrast" has to be re-proved whenever the formula changes. The
# formulas are read from the shell's token block (one source), so editing a percentage in the CSS re-runs this sweep.
DERIVED_FORMULAS = {
    # token: (mixed-in colour var, base colour var) -- `color-mix(in srgb, <first> N%, <second>)`
    "--np-grid-head-bg": ("--np-text", "--np-surface"),
    "--np-grid-head-text": ("--np-text", "--np-surface"),
    "--np-page-head-bg": ("--np-accent", "--np-surface"),
}
DERIVED_FLOOR = 4.5
# The active sidebar link: label = the accent pulled N% toward the body text, over a row tinted with the accent (M% over the surface).
NAV_ACTIVE_RULE = re.compile(r"\.npdev-shell-sidebar a\.active \{\s*background: color-mix\(in srgb, var\(--np-accent\) (\d+)%, transparent\);"
                             r"\s*color: color-mix\(in srgb, var\(--np-accent\) (\d+)%, var\(--np-text\)\);")


def _srgb_lin(channel: int) -> float:
    c = channel / 255
    return c / 12.92 if c <= 0.03928 else ((c + 0.055) / 1.055) ** 2.4


def _luminance(hex_color: str) -> float:
    n = int(hex_color[1:], 16)
    return 0.2126 * _srgb_lin((n >> 16) & 255) + 0.7152 * _srgb_lin((n >> 8) & 255) + 0.0722 * _srgb_lin(n & 255)


def _ratio(a: str, b: str) -> float:
    la, lb = _luminance(a), _luminance(b)
    return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)


def _mix(top: str, base: str, weight: float) -> str:
    """CSS `color-mix(in srgb, top W%, base)`: a straight mix of the sRGB bytes."""
    a, b = int(top[1:], 16), int(base[1:], 16)
    return "#%02x%02x%02x" % tuple(round(((a >> s) & 255) * weight + ((b >> s) & 255) * (1 - weight)) for s in (16, 8, 0))


def derived_percentages(shell_css: str) -> tuple[dict[str, float], list[str]]:
    percentages: dict[str, float] = {}
    failures: list[str] = []
    for token, (top, base) in DERIVED_FORMULAS.items():
        match = re.search(re.escape(token) + r":\s*color-mix\(in srgb,\s*var\((--np-[a-z-]+)\)\s+(\d+(?:\.\d+)?)%,\s*var\((--np-[a-z-]+)\)\)\s*;",
                          shell_css)
        if not match:
            failures.append(f"shell.css.mustache: {token} is no longer `color-mix(in srgb, var({top}) N%, var({base}))` -- "
                            f"re-prove the contrast of the new formula here before changing its shape")
        elif (match.group(1), match.group(3)) != (top, base):
            failures.append(f"shell.css.mustache: {token} mixes {match.group(1)} over {match.group(3)}, expected {top} over {base}")
        else:
            percentages[token] = float(match.group(2)) / 100
    return percentages, failures


def check_derived_tokens(shell_css: str | None = None) -> list[str]:
    """Table head text on head, and text / muted text / accent on the page-header band, over every colour set (light and
    dark) of every built-in theme: >= 4.5:1, computed from the formulas the shell CSS really declares."""
    if shell_css is None:
        if not SHELL_CSS.exists():
            return [f"{SHELL_CSS.relative_to(ROOT)} does not exist"]
        shell_css = SHELL_CSS.read_text(encoding="utf-8")
    percentages, failures = derived_percentages(shell_css)
    nav = NAV_ACTIVE_RULE.search(shell_css)
    if percentages and not nav:
        failures.append("shell.css.mustache: the `.npdev-shell-sidebar a.active` rule is no longer an accent tint with a label of "
                        "`color-mix(in srgb, var(--np-accent) N%, var(--np-text))` -- re-prove its contrast here before changing its shape")
    if failures:
        return failures
    for path in sorted(THEMES_DIR.glob("*.json")):
        if path.name == "theme.schema.json":
            continue
        theme = json.loads(path.read_text(encoding="utf-8"))
        if theme.get("id") not in BUILT_IN_IDS:
            continue
        sets = [("colors", theme["colors"])]
        if theme.get("darkColors"):
            sets.append(("darkColors", theme["darkColors"]))
        for set_name, c in sets:
            head = _mix(c["text"], c["surface"], percentages["--np-grid-head-bg"])
            head_text = _mix(c["text"], c["surface"], percentages["--np-grid-head-text"])
            band = _mix(c["accent"], c["surface"], percentages["--np-page-head-bg"])
            nav_bg = _mix(c["accent"], c["surface"], int(nav.group(1)) / 100)
            nav_fg = _mix(c["accent"], c["text"], int(nav.group(2)) / 100)
            for label, fg, bg in (("table head text on head", head_text, head), ("text on page-header band", c["text"], band),
                                  ("active sidebar link label on its tinted row", nav_fg, nav_bg),
                                  ("muted text on page-header band", c["textMuted"], band),
                                  ("accent on page-header band", c["accent"], band)):
                ratio = _ratio(fg, bg)
                if ratio < DERIVED_FLOOR:
                    failures.append(f"{path.name}: {set_name}: derived {label} ({fg} on {bg}) is {ratio:.2f}:1, needs {DERIVED_FLOOR}:1")
    return failures


INDEX_SCHEMA = "npdev-theme-index.v1"
SWATCH_TOKENS = ["bg", "surface", "accent", "text", "positive"]
CATALOGUE_REQUIRED = ["version", "author", "license"]


def build_index(themes_dir: Path) -> dict:
    """The catalogue index: one entry per themes/<id>.json, sorted by id, sha256 over the RAW bytes (what the
    Manager downloads and hashes before it imports anything)."""
    entries = []
    for path in sorted(themes_dir.glob("*.json")):
        raw = path.read_bytes()
        theme = json.loads(raw.decode("utf-8"))
        colors = theme.get("colors") or {}
        entry = {
            "id": theme["id"], "name": theme["name"], "names": theme.get("names") or {},
            "version": theme.get("version", ""), "author": theme.get("author", ""),
            "license": theme.get("license", ""), "colorScheme": theme["colorScheme"],
            "swatches": [colors.get(t, "") for t in SWATCH_TOKENS],
            "file": f"themes/{path.name}", "sha256": hashlib.sha256(raw).hexdigest(),
        }
        entries.append(entry)
    return {"schema": INDEX_SCHEMA, "themes": entries}


def index_text(index: dict) -> str:
    return json.dumps(index, indent=2, ensure_ascii=False) + "\n"


def check_catalogue(repo: Path, write_index: bool) -> list[str]:
    themes_dir = repo / "themes"
    if not themes_dir.is_dir():
        return [f"{themes_dir} does not exist"]
    failures: list[str] = []
    seen: set[str] = set()
    for path in sorted(themes_dir.glob("*.json")):
        try:
            theme = json.loads(path.read_bytes().decode("utf-8"))
        except (OSError, ValueError) as exc:
            failures.append(f"{path.name}: unreadable ({exc})")
            continue
        tid = str(theme.get("id")) if isinstance(theme, dict) else "?"
        if path.name != f"{tid}.json":
            failures.append(f"{path.name}: file name must be <id>.json (id is {tid!r})")
        if tid in seen:
            failures.append(f"{path.name}: duplicate theme id {tid!r}")
        seen.add(tid)
        if tid in BUILT_IN_IDS:
            failures.append(f"{path.name}: {tid!r} is a built-in NPDev theme id; the Manager refuses to replace it")
        if isinstance(theme, dict):
            if theme.get("basedOn"):
                failures.append(f"{path.name}: catalogue themes must be self-contained (no basedOn)")
            for key in CATALOGUE_REQUIRED:
                if not theme.get(key):
                    failures.append(f"{path.name}: {key} is required in a catalogue theme")
        for err in validate(theme):
            failures.append(f"{path.name}: {err}")
    if failures:
        return failures
    wanted = index_text(build_index(themes_dir))
    index_path = repo / "index.json"
    if write_index:
        index_path.write_bytes(wanted.encode("utf-8"))
        print(f"  wrote {index_path} ({len(seen)} themes)")
        return []
    if not index_path.exists():
        return ["index.json does not exist (run with --write-index)"]
    if index_path.read_bytes().decode("utf-8") != wanted:
        return ["index.json is stale: it does not match themes/*.json (run with --write-index)"]
    print(f"  index.json matches {len(seen)} theme files (sha256 over raw bytes)")
    return []


def check_tokens_css_defaults() -> list[str]:
    if not TOKENS_CSS.exists():
        return [f"{TOKENS_CSS.relative_to(ROOT)} does not exist"]
    css = TOKENS_CSS.read_text(encoding="utf-8")
    dark = json.loads((THEMES_DIR / "npdev-dark.json").read_text(encoding="utf-8"))["colors"]
    names = {"bg": "--t-bg", "surface": "--t-surface", "surfaceRaised": "--t-surface-raised",
             "border": "--t-border", "borderStrong": "--t-border-strong", "text": "--t-text",
             "textMuted": "--t-text-muted", "accent": "--t-accent", "onAccent": "--t-on-accent",
             "positive": "--t-positive", "negative": "--t-negative", "warning": "--t-warning", "info": "--t-info"}
    failures = []
    for token, var in names.items():
        match = re.search(re.escape(var) + r":\s*(#[0-9a-fA-F]{6})\s*;", css)
        if not match:
            failures.append(f"tokens.css: default for {var} not found")
        elif match.group(1).lower() != dark[token].lower():
            failures.append(f"tokens.css: {var} is {match.group(1)} but npdev-dark.json says {dark[token]} "
                            f"(the pre-script look must equal the default theme)")
    return failures


def check_engine_test() -> list[str]:
    node = shutil.which("node")
    test = THEMES_DIR / "theme-engine.test.cjs"
    if not node:
        print("  SKIPPED theme-engine.test.cjs -- Node is not on PATH (the Python twin above still ran)")
        return []
    proc = subprocess.run([node, str(test)], capture_output=True, text=True, timeout=120)
    if proc.returncode != 0:
        return [f"theme-engine.test.cjs failed: {(proc.stdout + proc.stderr).strip()[:600]}"]
    print(f"  {proc.stdout.strip()}")
    return []


def self_test() -> bool:
    """The checker must catch what it claims to: a planted low-contrast pair, a CSS-injecting value, a
    wrong file/id, and must NAME the pair."""
    base = json.loads((THEMES_DIR / "npdev-light.json").read_text(encoding="utf-8"))
    if validate(base):
        print(f"SELF-TEST FAILED: the real npdev-light theme does not validate: {validate(base)}")
        return False
    low = json.loads(json.dumps(base))
    low["colors"]["textMuted"] = "#bbbbbb"
    errs = validate(low)
    if not any(e.startswith("colors: textMuted on bg is") for e in errs):
        print(f"SELF-TEST FAILED: a planted low-contrast pair was not named: {errs}")
        return False
    hostile = json.loads(json.dumps(base))
    hostile["colors"]["bg"] = "red; background:url(https://evil.example/x)"
    hostile["typography"] = {"fontUi": "x; } body { display:none"}
    errs = validate(hostile)
    if not (any("colors.bg" in e for e in errs) and any("fontUi" in e for e in errs)):
        print(f"SELF-TEST FAILED: hostile values were not refused: {errs}")
        return False
    hc = json.loads((THEMES_DIR / "high-contrast.json").read_text(encoding="utf-8"))
    if validate(hc, strict=True):
        print(f"SELF-TEST FAILED: high-contrast fails its own 7:1 floor: {validate(hc, strict=True)}")
        return False
    if not validate(base, strict=True):
        print("SELF-TEST FAILED: npdev-light should NOT meet the 7:1 floor, so strict mode is not strict")
        return False
    planted = (SHELL_CSS.read_text(encoding="utf-8") if SHELL_CSS.exists() else "").replace(
        "--np-grid-head-text: color-mix(in srgb, var(--np-text) 80%", "--np-grid-head-text: color-mix(in srgb, var(--np-text) 40%")
    if check_derived_tokens("") == [] or not any("table head text on head" in e for e in check_derived_tokens(planted)):
        print("SELF-TEST FAILED: a weakened derived-token formula was not named by the C4 sweep")
        return False
    print("Self-test: low contrast is named by pair, hostile CSS is refused, strict mode is strict, a weak derived formula is named -- OK")
    return True


def main() -> int:
    if not self_test():
        return 1
    if "--self-test" in sys.argv:
        return 0
    if "--catalogue" in sys.argv:
        repo = Path(sys.argv[sys.argv.index("--catalogue") + 1]).resolve()
        print(f"Theme catalogue check (THM-10): {repo}")
        failures = check_catalogue(repo, "--write-index" in sys.argv)
        if failures:
            print(f"\nFAILED: {len(failures)} problem(s):")
            for f in failures:
                print(f"  - {f}")
            return 1
        print("OK: every catalogue theme is valid data and the index matches.")
        return 0
    print("Theme check (THM-1):")
    failures: list[str] = []
    failures += check_all_themes()
    print(f"  {len(theme_files())} theme files checked (structure + contrast)")
    failures += check_tokens_css_defaults()
    failures += check_derived_tokens()
    print("  derived default-shell tokens (table head, page-header band): contrast swept over every built-in colour set")
    failures += check_engine_test()
    if failures:
        print(f"\nFAILED: {len(failures)} problem(s):")
        for f in failures:
            print(f"  - {f}")
        return 1
    print("OK: every theme is valid data and meets its contrast floor.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
