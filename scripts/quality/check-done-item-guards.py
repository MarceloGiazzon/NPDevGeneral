#!/usr/bin/env python3
"""R11 core mechanism: a ledger `status: DONE` claim must name a guard, and the guard must RESOLVE.

WHY THIS EXISTS
----------------
Measured on the strategy-2026-08-12 audit's own numbers: 178/178 tracked items were DONE, 154 claimed
`verification: VERIFIED_LIVE`, and nothing anywhere re-tested any of them. `ledger/README.md` already
grew an optional `guard: {kind, ref, asserts, provenRed}` field (31e39f22, this session) so a DONE
claim COULD name a test/script/manual proof instead of just asserting one -- but the field was, and
without this checker still would be, purely decorative: nothing verified a `guard.ref` pointed at
something real, and nothing required a DONE item to carry one at all. A guard nobody checks is exactly
the same failure mode `check-ledger-status-reverse-freshness.py`'s own docstring names for the status
field itself: a claim that only looks like evidence.

THE LEDGER (owner policy 2026-12-22)
-----------------------------------
Open work is one file per item, ledger/items/<ID>.yml. A closed item (DONE, WONTFIX, OBSOLETE) is one line
in ledger/closed.yml whose `proof` is its guard as "<kind>:<ref>" (scripts/quality/ledger_closed.py); the
full text is history, kept beside the repo. R1-R4 read both, so closing an item does not drop its guard.

THE RULE (five parts)
-----------------------
R1  COVERAGE.  Every `status: DONE` item must have a `guard:` block (a `proof` on its closed line), UNLESS its id is in the frozen
    `legacy` list (`scripts/policy/done-item-guard-policy.json`) -- the DONE-without-guard items that
    predate this checker.
R2  RESOLUTION.  Every item that DOES carry a `guard:` block -- DONE, PARTIAL or OPEN alike, because a
    stale ref is a bug regardless of the item's status -- must have its `ref` actually RESOLVE:
      - kind: test    -> the file exists; if `#method` is given, that identifier must exist as a real
                          method DECLARATION (not a substring of a longer identifier, not a bare
                          mention in a comment or call site), and for a `.java` file it must be
                          annotated `@Test`/`@ParameterizedTest`/`@RepeatedTest`/`@TestFactory`/
                          `@TestTemplate` -- citing a private helper the test happens to call is not
                          the same claim as citing the test itself.
      - kind: script   -> at least one concrete anchor is found: a repo-rooted `.py`/`.ps1`/`.sh` path,
                          a fully-qualified Java test class (package AND simple name both verified
                          against the real file's path, not simple-name-only), or a Gradle task path
                          (`:Module:sub:task`, its module directory verified to exist). A bare mention
                          of the word "gradlew" with no specific task or class is NOT an anchor -- the
                          wrapper trivially exists in any checkout and proves nothing about the claim.
      - kind: manual   -> best-effort: any repo-rooted path mentioned (scripts/, NPDevContract/, ...)
                          must exist. Bare filenames and app-relative paths (`_ops\\Run-FinalApp.ps1`,
                          a per-app path that is emitted at generation time and never lives in this
                          repo) are not checked -- see HONEST LIMIT below.
R3  HONESTY.  A `legacy` entry whose item no longer NEEDS the exemption (the item file is gone, its
    status is no longer DONE, or it has since gained a real guard) is stale and must be removed --
    with `frozenCount` lowered in the same commit -- exactly `check-doc-inventory.py`'s R3.
R5  LEDGER SHAPE.  ledger/items/ holds OPEN and PARTIAL items only (a closed one there is a finding,
    printed with the line that replaces it), each at most `openItemMaxBytes` (LF bytes); a closed line's
    note is at most 200 characters; an id lives in one place.
R4  HISTORY-ANCHORED RATCHET.  R1 says the legacy list is "shrink-only", but comparing the CURRENT
    `legacy.ids` against the CURRENT `frozenCount` -- both declared in the same file, in the same
    commit -- cannot actually detect a new id added in that same commit: nothing pins either value to
    a point in git history. Proven by direct reproduction (independent review, 2026-08-14): add a
    brand-new `status: DONE`, no-`guard:` ledger item; add its id to `legacy.ids`; bump `frozenCount`
    to match -- R1/R2/R3 alone report zero findings. R4 closes this by comparing `legacy.ids` against
    its value at `git merge-base HEAD origin/main` (mirrors `check-pack-diff-gate.py`'s own established
    mechanism for the identical "did THIS branch's own diff do something it shouldn't" question). Any
    id present now but absent at the merge-base must have been an ALREADY-`DONE`-and-ALREADY-guardless
    item AT the merge-base (a real, honest documentation of pre-existing debt) -- an id whose ledger
    item did not exist at the merge-base at all, or existed but was not yet `DONE`, or already had a
    guard, is newly-manufactured debt laundered through the freeze list and FAILS. `frozenCount` is
    also required to equal `len(legacy.ids)` exactly, so the ceiling can never be pre-raised
    independent of the ids actually declared. REG-296 (X0 rule): this repo commits straight to
    `main` and CI runs on push to `main`, where origin/main == HEAD, so the merge-base WAS HEAD and a
    laundered id committed in the pushed commit was its own baseline -- R4 passed vacuously. The
    baseline now comes from `resolve_baseline()` (twin of `check-pack-diff-gate.py`'s): `--base <rev>`
    (default env NPDEV_BASELINE_REV, which ai-knowledge-gate.yml exports as the push's `before` sha;
    all-zeros = not given), else the merge-base with `@{push}` / `origin/main` that differs from HEAD.
    No baseline, or a baseline that IS HEAD, is a blocking finding unless `--no-baseline-ok` is given
    (run-ai-knowledge-gate.ps1 passes it only outside CI, where a fully-pushed tree's uncommitted edits
    against HEAD are a real comparison; with no baseline at all R4 is then skipped, loudly).

HONEST LIMIT -- kind: manual guards
------------------------------------
A manual guard is, by definition, a human reproduction recipe -- "boot an app and curl it", "read a
CodeQL alert list". Most legitimate manual guards name NO repo file at all (measured against the real
ledger: 11 of 18 today). This checker cannot tell "no file needed" from "the file reference was
silently dropped", so it only holds a manual guard to the same bar as a hyperlink checker: IF it names
something that looks like a repo-rooted path, that path must exist. It does not require one to be
present, and it does not chase paths through `_ops\\` or bare filenames that are known to be per-app
generated artifacts (they never live in this repo's tree by design -- OperationalRunbookEmitter writes
them at generation time).

HONEST LIMIT -- kind: test method-declaration matching
---------------------------------------------------------
The Java declaration/annotation scan is a regex heuristic, not a parser -- documented in the same
spirit as `check-ledger-status-reverse-freshness.py`'s own "HONEST LIMIT" section. It can, in principle,
be fooled by a comment line that happens to read like `SomeType methodName(` immediately following a
real `@Test` block for an unrelated method; in practice this has not been observed against the real
corpus and the annotation-adjacency requirement (skipping only blank lines and other `@`-annotations)
makes a false match require a specifically crafted comment in a specific position, not an accident.

CALIBRATE BEFORE TRUSTING IT
------------------------------
    python scripts/quality/check-done-item-guards.py --calibrate

USAGE
-----
    python scripts/quality/check-done-item-guards.py             # exit 1 on any finding
    python scripts/quality/check-done-item-guards.py --calibrate  # self-test, exit 1 on failure
"""
from __future__ import annotations

import argparse
import bisect
import glob
import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

import yaml

# REG-144: exact arithmetic from this file's own location, never a walk looking for a directory NAME.
REPO_ROOT = Path(__file__).resolve().parents[2]
POLICY_REL_PATH = "scripts/policy/done-item-guard-policy.json"
POLICY_PATH = REPO_ROOT / POLICY_REL_PATH
LEDGER_ITEMS_DIR = REPO_ROOT / "ledger" / "items"
DEFAULT_OPEN_ITEM_MAX_BYTES = 2048

sys.path.insert(0, str(Path(__file__).resolve().parent))
from generate_open_items import load_items  # noqa: E402  (reuses the one ledger schema validator)
import ledger_closed  # noqa: E402  (the one reader/writer of ledger/closed.yml)
from ledger_closed import (MANUAL_PATH_TOKEN_RE, REPO_TOP_LEVEL_DIRS, TEST_REF_RE,  # noqa: E402
                           script_anchors)

# What a guard.ref is matched against (REPO_TOP_LEVEL_DIRS, TEST_REF_RE, MANUAL_PATH_TOKEN_RE and the
# script anchors) is defined in ledger_closed.py, so a closed line's `proof` keeps exactly what is checked.
# 2026-08-23: MANUAL_PATH_TOKEN_RE once listed code extensions only, so a guard naming a
# .json/.yml/.md/.mustache/.html file was never resolved (EDIT-12's manifest was deleted unnoticed).

# JUnit test-method annotations recognized by resolve_test's .java declaration scan.
JAVA_TEST_ANNOTATIONS = ("@Test", "@ParameterizedTest", "@RepeatedTest", "@TestFactory", "@TestTemplate")


ITEM_PATH_RE = re.compile(r"^ledger/items/([A-Za-z0-9._-]+)\.yml$")


def _exists(rel: str, root: Path) -> bool:
    """A guard may cite another item's file; once that item closes, its line in ledger/closed.yml is the record."""
    if (root / rel).exists():
        return True
    item = ITEM_PATH_RE.match(rel)
    return bool(item) and any(e["id"] == item.group(1) for e in ledger_closed.load_entries(root / "ledger"))


def _method_declaration_test_annotation_verdict(content: str, method: str) -> bool | None:
    """True: `method` is declared and a JUnit test annotation sits directly above it (skipping only
    blank lines and other `@`-annotations). False: a declaration was found but is NOT test-annotated
    (reads as a private helper). None: no declaration-shaped occurrence of `method` exists at all
    (renamed, removed, or only ever mentioned as a bare word/call site/comment).

    Matches against the FULL file content (not line-by-line) so a parameter list that wraps across
    multiple lines -- ordinary, common Java style, e.g. several `@TempDir Path` parameters -- is still
    found. `[^;{]` already matches newlines (a negated character class isn't `.`, so it needs no
    DOTALL), bounded to a generous-but-finite width so a single stray unmatched `(` can't scan the
    rest of the file looking for a `;`/`{`. `^` stays anchored to real line starts via MULTILINE, so
    this still requires the declaration's own line (not some unrelated earlier line) to start it."""
    lines = content.splitlines()
    line_starts = []
    offset = 0
    for line in lines:
        line_starts.append(offset)
        offset += len(line) + 1  # +1 for the '\n' splitlines() strips
    decl_re = re.compile(
        r"^[ \t]*(?:(?:public|private|protected|static|final|synchronized|abstract|default)\s+)*"
        r"[\w$.<>\[\]]+\s+" + re.escape(method) + r"\s*\([^;{]{0,4000}?\)",
        re.MULTILINE,
    )
    found_decl = False
    for m in decl_re.finditer(content):
        found_decl = True
        start_line_idx = bisect.bisect_right(line_starts, m.start()) - 1
        j = start_line_idx - 1
        while j >= 0 and (lines[j].strip() == "" or lines[j].strip().startswith("@")):
            if any(re.match(r"^\s*" + re.escape(ann) + r"\b", lines[j]) for ann in JAVA_TEST_ANNOTATIONS):
                return True
            j -= 1
    return False if found_decl else None


def resolve_test(ref: str, root: Path) -> tuple[bool, str]:
    m = TEST_REF_RE.match(ref.strip())
    path = (m.group(1) if m else ref).strip()
    method = m.group(2) if m else None
    if not path or not _exists(path, root):
        return False, f"guard.ref path does not exist: '{path}'"
    if not method:
        return True, "ok (no #method to verify)"

    content = (root / path).read_text(encoding="utf-8", errors="replace")
    if path.endswith(".java"):
        verdict = _method_declaration_test_annotation_verdict(content, method)
        if verdict is True:
            return True, "ok"
        if verdict is False:
            return False, (
                f"'{method}' is declared in {path} but is not annotated "
                f"@Test/@ParameterizedTest/@RepeatedTest/@TestFactory/@TestTemplate -- it reads as a "
                f"private helper, not the test method itself"
            )
        return False, f"'{method}' -- no method declaration found in {path} (renamed, removed, or never existed)"

    # Non-Java (e.g. a .test.ts file): no Java-shaped annotation check applies. Still closes the
    # original substring bug via a real identifier-boundary match.
    if not re.search(r"\b" + re.escape(method) + r"\b", content):
        return False, f"'{method}' not found as a whole identifier in {path}"
    return True, "ok (non-Java file -- identifier-boundary match only, no test-annotation check)"


def _java_class_file_matches(root: Path, fqcn: str) -> bool:
    """Verifies BOTH the simple class name AND its full package path against the real file location
    -- a guard citing a real class's simple name under the WRONG package must not resolve true."""
    parts = fqcn.split(".")
    class_name = parts[-1]
    package_suffix = "/".join(parts[:-1])
    target_suffix = f"{package_suffix}/{class_name}.java" if package_suffix else f"{class_name}.java"
    for candidate in glob.glob(str(root / "**" / f"{class_name}.java"), recursive=True):
        rel = Path(candidate).relative_to(root).as_posix()
        if rel.endswith(target_suffix):
            return True
    return False


def _gradle_module_dir_exists(root: Path, task_path: str) -> bool:
    # ":NPDevContract:dsl:test" -> module segments are every colon-segment except the last (the task).
    segments = [s for s in task_path.split(":") if s]
    module_segments = segments[:-1]
    if not module_segments:
        return False
    return root.joinpath(*module_segments).is_dir()


def resolve_script(ref: str, root: Path) -> tuple[bool, str]:
    anchors = script_anchors(ref)
    if not anchors:
        return False, (
            "no resolvable anchor (a repo-rooted .py/.ps1/.sh path, a fully-qualified test class, or "
            "a Gradle task path like ':NPDevContract:dsl:test') found in guard.ref -- a bare mention "
            "of 'gradlew' with no specific task or class proves nothing (the wrapper trivially exists "
            "in any checkout); a script guard must name something this checker can verify, or it "
            "should be kind: manual instead"
        )
    problems = []
    for kind, val in anchors:
        if kind == "file" and not _exists(val, root):
            problems.append(f"missing file: {val}")
        elif kind == "class" and not _java_class_file_matches(root, val):
            problems.append(f"no .java file at the claimed package path for class: {val}")
        elif kind == "gradle-task":
            if not _gradle_module_dir_exists(root, val):
                problems.append(f"Gradle task '{val}' names a module directory that does not exist")
            elif not (_exists("gradlew", root) or _exists("gradlew.bat", root)):
                problems.append("no gradlew wrapper at repo root")
    if problems:
        return False, "; ".join(problems)
    return True, "ok"


def resolve_manual(ref: str, root: Path) -> tuple[bool, str]:
    checked = 0
    problems = []
    for token in set(MANUAL_PATH_TOKEN_RE.findall(ref)):
        normalized = token.replace("\\", "/")
        if not normalized.startswith(REPO_TOP_LEVEL_DIRS):
            continue  # bare filename or app-relative path -- see HONEST LIMIT
        checked += 1
        if not _exists(normalized, root):
            problems.append(f"missing: {normalized}")
    if problems:
        return False, "; ".join(sorted(problems))
    return True, f"ok ({checked} repo-rooted anchor(s) checked)"


def resolve_guard(guard: dict, root: Path) -> tuple[bool, str]:
    kind = guard.get("kind")
    ref = guard.get("ref", "")
    if kind == "test":
        return resolve_test(ref, root)
    if kind in ("script", "local"):
        # "local" is a synonym for "script" that emerged during the 2026-09 roadmap sweep (a guard
        # whose ref is a literal local generate/build/test command, e.g. Build-AppGenApp.ps1 +
        # a gradle test invocation) -- same resolution, kept as a distinct kind so the YAML signals
        # "run this locally to reproduce", not "verify by reading the file".
        return resolve_script(ref, root)
    if kind in ("manual", "validate"):
        # "validate" is a synonym for "manual" that emerged during the 2026-09 WmsOffice sweep (a
        # guard whose ref is a repo-rooted file -- often a template -- whose CONTENT the item's own
        # `asserts` text describes; resolution here is still existence-only, same honest limit as
        # "manual", not a content/substring check).
        return resolve_manual(ref, root)
    if kind == "live":
        # Same best-effort resolution as "manual" -- a live/browser/API-session proof's ref is
        # prose (job ids, HTTP verbs, log excerpts), essentially never a repo-rooted path, so this
        # tolerates "no anchor" exactly like manual does. Kept as a distinct kind (not folded into
        # "manual") so the YAML itself signals "proven by a live run", not "verify this by hand".
        return resolve_manual(ref, root)
    return False, f"unknown guard.kind '{kind}'"


def load_policy(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


# --------------------------------------------------------------------------------------------------
# R4: history-anchored ratchet
# --------------------------------------------------------------------------------------------------

def resolve_merge_base(root: Path, base_ref: str = "origin/main") -> str | None:
    """Raw `git merge-base HEAD <base_ref>` (best-effort fetch first), or None. Used only by
    calibrate()'s fixtures -- main() resolves its baseline with resolve_baseline() (REG-296), which
    refuses a baseline that IS HEAD instead of passing vacuously."""
    try:
        subprocess.run(["git", "fetch", "origin", "main"], cwd=str(root),
                        capture_output=True, text=True, timeout=60)
        result = subprocess.run(["git", "merge-base", "HEAD", base_ref], cwd=str(root),
                                 capture_output=True, text=True, timeout=30)
    except (OSError, subprocess.TimeoutExpired):
        return None
    if result.returncode != 0:
        return None
    return result.stdout.strip() or None


ZERO_SHA_RE = re.compile(r"^0+$")


def _git_out(root: Path, *args: str) -> str | None:
    try:
        result = subprocess.run(["git", *args], cwd=str(root), capture_output=True, text=True, timeout=60)
    except (OSError, subprocess.TimeoutExpired):
        return None
    if result.returncode != 0:
        return None
    return result.stdout.strip() or None


def resolve_baseline(root: Path, explicit_base: str | None) -> tuple[str | None, str | None, str]:
    """(baseline sha or None, HEAD sha or None, how it was chosen). REG-296 -- twin of
    check-pack-diff-gate.py's resolve_baseline(); keep the two in step."""
    head = _git_out(root, "rev-parse", "HEAD")
    explicit = (explicit_base or "").strip()
    if explicit and not ZERO_SHA_RE.match(explicit):
        base = _git_out(root, "merge-base", "HEAD", explicit)
        if base is None:
            return None, head, f"--base {explicit} does not resolve to a commit sharing history with HEAD"
        return base, head, f"merge-base with --base {explicit[:12]}"
    _git_out(root, "fetch", "origin", "main")
    saw_head = False
    for ref in ("@{push}", "origin/main"):
        base = _git_out(root, "merge-base", "HEAD", ref)
        if base is None:
            continue
        if base != head:
            return base, head, f"merge-base with {ref}"
        saw_head = True
    if saw_head:
        return head, head, "every candidate baseline (@{push}, origin/main) IS HEAD"
    return None, head, "no baseline resolvable (no --base, no @{push}, no origin/main)"


def git_show(root: Path, rev: str, rel_path: str) -> str | None:
    """Content of `rel_path` at `rev`, or None if it did not exist there (or git itself is
    unavailable) -- `check-pack-diff-gate.py`'s `content_at()`, generalized to any path."""
    try:
        result = subprocess.run(["git", "show", f"{rev}:{rel_path}"], cwd=str(root),
                                 capture_output=True, encoding="utf-8", errors="replace", timeout=30)
    except (OSError, subprocess.TimeoutExpired):
        return None
    if result.returncode != 0:
        return None
    return result.stdout


def load_ledger(ledger_dir: Path) -> list[dict]:
    """Open item files plus closed lines, as one list; an id in both places does not validate."""
    items = load_items(ledger_dir)
    closed = ledger_closed.load_closed(ledger_dir)
    both = sorted({i["id"] for i in items} & {c["id"] for c in closed})
    if both:
        raise ValueError(f"id(s) both in ledger/items/ and ledger/closed.yml: {', '.join(both)}")
    return items + closed


def check_ledger_shape(root: Path, max_open_bytes: int) -> list[str]:
    """R5: ledger/items/ holds open work only, each item small; closed items are one short line each."""
    findings: list[str] = []
    ledger = root / "ledger"
    for path in sorted((ledger / "items").glob("*.yml")):
        raw = path.read_bytes().replace(b"\r\n", b"\n")
        item = yaml.safe_load(raw.decode("utf-8")) or {}
        if item.get("status") in ledger_closed.CLOSED_STATUSES:
            try:
                line = ledger_closed.format_line(ledger_closed.entry_from_item(item))
            except (KeyError, ValueError) as exc:
                line = f"(no line can be built until the item validates: {exc})"
            findings.append(
                f"CLOSED ITEM IN items/: {path.stem} is status: {item['status']}. Copy the whole file to "
                f"History/ledger/{path.stem}.yml (beside the repo), add this line to ledger/closed.yml and "
                f"delete the file:\n      {line}")
        elif len(raw) > max_open_bytes:
            findings.append(
                f"OPEN ITEM TOO LARGE: {path.stem} is {len(raw)} bytes, the limit is {max_open_bytes}. Keep the "
                f"problem, what done means and who acts; put the investigation notes in "
                f"History/ledger/{path.stem}.before-shrink.yml (beside the repo).")
    for entry in ledger_closed.load_entries(ledger):
        if len(entry["note"]) > ledger_closed.NOTE_MAX_CHARS:
            findings.append(f"NOTE TOO LONG: {entry['id']} has {len(entry['note'])} characters in ledger/closed.yml, "
                            f"the limit is {ledger_closed.NOTE_MAX_CHARS}.")
    return findings


def _item_at(root: Path, rev: str, item_id: str) -> dict | None:
    """`item_id` as it was at `rev`: its item file, else its closed line, else None. Raises on bad YAML."""
    raw = git_show(root, rev, f"ledger/items/{item_id}.yml")
    if raw is not None:
        return yaml.safe_load(raw) or {}
    closed = git_show(root, rev, "ledger/closed.yml")
    if closed is not None:
        for entry in ledger_closed.parse(closed, f"ledger/closed.yml@{rev[:12]}"):
            if entry["id"] == item_id:
                return ledger_closed.as_item(entry)
    return None


def check_history_anchored_ratchet(policy: dict, root: Path, merge_base: str | None) -> list[str]:
    """R4. See this module's docstring for the full rationale -- in short: R1's "shrink-only" claim
    about legacy.ids is only true if something outside the file being edited anchors it. This compares
    the current legacy.ids against their value at the merge-base with origin/main, and requires every
    id added since then to have already been a guard-less DONE item AT that merge-base (real,
    pre-existing debt) rather than newly manufactured in the same commit that freezes it."""
    findings: list[str] = []
    current_ids = set(policy["legacy"]["ids"])
    frozen = policy["legacy"]["frozenCount"]

    if frozen != len(current_ids):
        findings.append(
            f"frozenCount ({frozen}) does not equal legacy.ids' actual length ({len(current_ids)}) -- "
            f"they must match exactly, so the ceiling can never be pre-raised independent of the ids "
            f"actually declared."
        )

    if merge_base is None:
        return findings  # R4 skipped this run -- see resolve_merge_base()'s docstring; not a failure.

    baseline_raw = git_show(root, merge_base, POLICY_REL_PATH)
    baseline_ids: set[str] = set()
    if baseline_raw is not None:
        try:
            baseline_ids = set(json.loads(baseline_raw).get("legacy", {}).get("ids", []))
        except json.JSONDecodeError:
            findings.append(
                f"the policy file at merge-base {merge_base[:12]} is not valid JSON -- cannot verify "
                f"the history-anchored ratchet (R4)"
            )
            return findings

    for item_id in sorted(current_ids - baseline_ids):
        try:
            item_at_base = _item_at(root, merge_base, item_id)
        except (yaml.YAMLError, ValueError):
            findings.append(
                f"RATCHET VIOLATION (R4): '{item_id}' -- its ledger entry at the merge-base does not "
                f"parse, so it cannot be verified as pre-existing debt."
            )
            continue
        if item_at_base is None:
            findings.append(
                f"RATCHET VIOLATION (R4): '{item_id}' was added to legacy.ids, but it had no item file and no "
                f"closed line at the merge-base with origin/main ({merge_base[:12]}) -- a brand-new item cannot "
                f"be grandfathered into legacy; give it a real guard instead."
            )
            continue
        if item_at_base.get("status") != "DONE":
            findings.append(
                f"RATCHET VIOLATION (R4): '{item_id}' was added to legacy.ids, but at the merge-base "
                f"its status was '{item_at_base.get('status')}', not DONE -- only an item that was "
                f"ALREADY a guard-less DONE item before this branch started may be backfilled into "
                f"legacy; this looks like newly-manufactured debt, not documented old debt."
            )
        elif item_at_base.get("guard"):
            findings.append(
                f"RATCHET VIOLATION (R4): '{item_id}' was added to legacy.ids, but at the merge-base "
                f"it already had a guard: block -- it never needed the exemption."
            )
        # else: legitimately pre-existing guard-less DONE debt -- fine to freeze now.

    return findings


def evaluate(items: list[dict], policy: dict, root: Path, merge_base: str | None) -> list[str]:
    """Pure -- `root`/`merge_base` are injected so calibration can point them at a fake tree/history."""
    findings: list[str] = []
    legacy_ids = set(policy["legacy"]["ids"])
    frozen = policy["legacy"]["frozenCount"]

    done_no_guard = [i["id"] for i in items if i.get("status") == "DONE" and not i.get("guard")]
    by_id = {i["id"]: i for i in items}

    # R1 -- coverage: a DONE item with no guard must be in the frozen legacy set.
    matched_legacy = 0
    for item_id in done_no_guard:
        if item_id in legacy_ids:
            matched_legacy += 1
            continue
        findings.append(
            f"NO GUARD: {item_id} is status: DONE with no guard: block (no proof on its closed line) "
            f"and is not in the frozen legacy list (scripts/policy/done-item-guard-policy.json). Add a real guard (see "
            f"ledger/README.md's schema) -- the legacy list is shrink-only, so a new DONE item "
            f"cannot be grandfathered into it."
        )
    if matched_legacy > frozen:
        findings.append(
            f"RATCHET BROKEN: {matched_legacy} legacy DONE-without-guard item(s) present but "
            f"frozenCount is {frozen}. The legacy list may only shrink."
        )

    # R3 -- honesty: a legacy id that no longer needs the exemption is stale.
    for item_id in sorted(legacy_ids):
        item = by_id.get(item_id)
        if item is None:
            findings.append(f"STALE legacy entry: {item_id} -- no item file and no closed line exists "
                             f"any more. Remove it and lower frozenCount in the same commit.")
        elif item.get("status") != "DONE":
            findings.append(f"STALE legacy entry: {item_id} is status: {item.get('status')}, not "
                             f"DONE any more -- only DONE items need this exemption. Remove it and "
                             f"lower frozenCount in the same commit.")
        elif item.get("guard"):
            findings.append(f"STALE legacy entry: {item_id} now has a guard: block -- it no longer "
                             f"needs the exemption. Remove it and lower frozenCount in the same "
                             f"commit.")

    # R2 -- resolution: every guard, on any item, must actually resolve.
    for item in items:
        guard = item.get("guard")
        if not guard:
            continue
        ok, msg = resolve_guard(guard, root)
        if not ok:
            findings.append(
                f"UNRESOLVABLE GUARD: {item['id']} ({item.get('status')}, guard.kind={guard.get('kind')}): "
                f"{msg} -- guard.ref='{guard.get('ref')}'"
            )

    # R4 -- history-anchored ratchet (see its own docstring).
    findings.extend(check_history_anchored_ratchet(policy, root, merge_base))

    return findings


# --------------------------------------------------------------------------------------------------
# Calibration
# --------------------------------------------------------------------------------------------------

def _init_git_fixture(root: Path) -> None:
    """A disposable, hermetic git repo for R4's calibration controls -- explicit -c flags so it never
    depends on (or is broken by) the running machine's global git config (user identity, gpgsign)."""
    def run(*args: str) -> None:
        subprocess.run(["git", *args], cwd=str(root), check=True, capture_output=True, text=True)
    run("init", "-q")
    run("-c", "commit.gpgsign=false", "-c", "user.email=calibrate@example.com",
        "-c", "user.name=calibrate", "commit", "--allow-empty", "-q", "-m", "init")


def _git_commit_all(root: Path, message: str) -> None:
    subprocess.run(["git", "add", "-A"], cwd=str(root), check=True, capture_output=True, text=True)
    subprocess.run(["git", "-c", "commit.gpgsign=false", "-c", "user.email=calibrate@example.com",
                     "-c", "user.name=calibrate", "commit", "-q", "-m", message],
                    cwd=str(root), check=True, capture_output=True, text=True)


def calibrate() -> int:
    ok = True

    def report(label: str, fired: bool, expect_fire: bool) -> None:
        nonlocal ok
        passed = fired == expect_fire
        ok = ok and passed
        print(f"  [{'PASS' if passed else 'FAIL'}] {label} ({'fired' if fired else 'silent'})")

    with tempfile.TemporaryDirectory() as td:
        root = Path(td)
        (root / "scripts" / "quality").mkdir(parents=True)
        (root / "scripts" / "quality" / "real-check.py").write_text("# real\n", encoding="utf-8")
        (root / "NPDevContract" / "dsl" / "src" / "test").mkdir(parents=True)
        test_file = root / "NPDevContract" / "dsl" / "src" / "test" / "RealTest.java"
        test_file.write_text(
            "class RealTest {\n"
            "  @Test\n"
            "  void realMethod() {}\n"
            "\n"
            "  void realMethodExtra() {}\n"  # substring trap: must NOT match a guard for 'realMethod'
            "\n"
            "  void privateHelperMethod() {}\n"  # declared, but no @Test above it
            "}\n",
            encoding="utf-8",
        )
        (root / "NPDevContract" / "dsl").mkdir(parents=True, exist_ok=True)
        (root / "NPDevKernel" / "kernel").mkdir(parents=True, exist_ok=True)
        (root / "gradlew").write_text("#!/bin/sh\n", encoding="utf-8")

        base_policy = {"legacy": {"frozenCount": 1, "ids": ["ZZZ-OLD"]}}

        def items_with(*extra):
            base = [{"id": "ZZZ-OLD", "status": "DONE", "guard": None}]
            return base + list(extra)

        def ev(items, policy):
            return evaluate(items, policy, root, merge_base=None)  # R4 not under test in this block

        print("Calibration -- guard coverage (R1):")
        report("a NEW DONE item with no guard and not in legacy MUST fire",
               bool(ev(items_with({"id": "ZZZ-NEW", "status": "DONE", "guard": None}), base_policy)),
               True)
        report("the frozen legacy DONE-without-guard item alone MUST stay quiet",
               bool(ev(items_with(), base_policy)),
               False)
        report("a DONE item WITH a resolvable guard MUST stay quiet",
               bool(ev(items_with({
                   "id": "ZZZ-GOOD", "status": "DONE",
                   "guard": {"kind": "script", "ref": "scripts/quality/real-check.py",
                              "asserts": "x", "provenRed": False},
               }), base_policy)),
               False)

        print("Calibration -- guard resolution (R2):")
        report("kind: test with a real path + real @Test method MUST stay quiet",
               bool(ev(items_with({
                   "id": "ZZZ-T1", "status": "OPEN",
                   "guard": {"kind": "test",
                              "ref": "NPDevContract/dsl/src/test/RealTest.java#realMethod",
                              "asserts": "x", "provenRed": True},
               }), base_policy)),
               False)
        report("kind: test with a RENAMED method MUST fire",
               bool(ev(items_with({
                   "id": "ZZZ-T2", "status": "OPEN",
                   "guard": {"kind": "test",
                              "ref": "NPDevContract/dsl/src/test/RealTest.java#goneMethod",
                              "asserts": "x", "provenRed": True},
               }), base_policy)),
               True)
        report("kind: test with a DELETED file MUST fire",
               bool(ev(items_with({
                   "id": "ZZZ-T3", "status": "OPEN",
                   "guard": {"kind": "test", "ref": "NPDevContract/dsl/src/test/Gone.java",
                              "asserts": "x", "provenRed": True},
               }), base_policy)),
               True)
        report("kind: test citing a SUBSTRING of a longer real method name MUST fire "
               "(reviewer issue #2: 'realMethod' must not match inside 'realMethodExtra')",
               bool(ev(items_with({
                   "id": "ZZZ-T4", "status": "OPEN",
                   "guard": {"kind": "test", "ref": "NPDevContract/dsl/src/test/RealTest.java#realMethod",
                              "asserts": "x", "provenRed": True},
               }), {"legacy": {"frozenCount": 1, "ids": ["ZZZ-OLD"]}})),
               False)  # realMethod itself IS real and @Test-annotated -- sanity check, must stay quiet
        report("kind: test citing a DECLARED-BUT-NOT-@Test method (private helper) MUST fire "
               "(reviewer issue #2: confirm @Test-annotated, not just present)",
               bool(ev(items_with({
                   "id": "ZZZ-T5", "status": "OPEN",
                   "guard": {"kind": "test",
                              "ref": "NPDevContract/dsl/src/test/RealTest.java#privateHelperMethod",
                              "asserts": "x", "provenRed": True},
               }), base_policy)),
               True)
        report("kind: script naming a real repo script MUST stay quiet",
               bool(ev(items_with({
                   "id": "ZZZ-S1", "status": "OPEN",
                   "guard": {"kind": "script", "ref": "python scripts/quality/real-check.py",
                              "asserts": "x", "provenRed": False},
               }), base_policy)),
               False)
        report("kind: script naming a DELETED repo script MUST fire",
               bool(ev(items_with({
                   "id": "ZZZ-S2", "status": "OPEN",
                   "guard": {"kind": "script", "ref": "python scripts/quality/gone-check.py",
                              "asserts": "x", "provenRed": False},
               }), base_policy)),
               True)
        report("kind: script with NO resolvable anchor at all MUST fire",
               bool(ev(items_with({
                   "id": "ZZZ-S3", "status": "OPEN",
                   "guard": {"kind": "script", "ref": "run the thing and look at it",
                              "asserts": "x", "provenRed": False},
               }), base_policy)),
               True)
        report("kind: script whose ref is bare prose mentioning 'gradlew' with no task/class MUST "
               "fire (reviewer issue #4: gradlew alone proves nothing)",
               bool(ev(items_with({
                   "id": "ZZZ-S4", "status": "OPEN",
                   "guard": {"kind": "script", "ref": "just run gradlew and see what happens",
                              "asserts": "x", "provenRed": False},
               }), base_policy)),
               True)
        report("kind: script with a real Gradle task path (module dir exists) MUST stay quiet",
               bool(ev(items_with({
                   "id": "ZZZ-S5", "status": "OPEN",
                   "guard": {"kind": "script", "ref": "./gradlew :NPDevKernel:kernel:test",
                              "asserts": "x", "provenRed": False},
               }), base_policy)),
               False)
        report("kind: script with a Gradle task path naming a NONEXISTENT module MUST fire",
               bool(ev(items_with({
                   "id": "ZZZ-S6", "status": "OPEN",
                   "guard": {"kind": "script", "ref": "./gradlew :NPDevNoSuchModule:test",
                              "asserts": "x", "provenRed": False},
               }), base_policy)),
               True)
        report("kind: script citing a real class's simple name under the WRONG package MUST fire "
               "(reviewer issue #3: package qualifier must match, not just the simple name)",
               bool(ev(items_with({
                   "id": "ZZZ-S7", "status": "OPEN",
                   "guard": {"kind": "script", "ref": "gradlew --tests wrong.pkg.RealTest",
                              "asserts": "x", "provenRed": False},
               }), base_policy)),
               True)
        report("kind: manual with no repo-rooted path token MUST stay quiet (the common, legitimate case)",
               bool(ev(items_with({
                   "id": "ZZZ-M1", "status": "OPEN",
                   "guard": {"kind": "manual",
                              "ref": "curl -H 'X-Api-Key: dev-key' /api/anything, then check Start-App.ps1",
                              "asserts": "x", "provenRed": True},
               }), base_policy)),
               False)
        report("kind: manual naming a real repo-rooted path MUST stay quiet",
               bool(ev(items_with({
                   "id": "ZZZ-M2", "status": "OPEN",
                   "guard": {"kind": "manual", "ref": "run scripts/quality/real-check.py by hand",
                              "asserts": "x", "provenRed": True},
               }), base_policy)),
               False)
        report("kind: manual naming a MISSING repo-rooted path MUST fire",
               bool(ev(items_with({
                   "id": "ZZZ-M3", "status": "OPEN",
                   "guard": {"kind": "manual", "ref": "run scripts/quality/gone-check.py by hand",
                              "asserts": "x", "provenRed": True},
               }), base_policy)),
               True)
        report("kind: manual naming a MISSING repo-rooted .json MUST fire "
               "(2026-08-23: .json was outside MANUAL_PATH_TOKEN_RE, so this guard resolved to "
               "zero anchors and passed silently -- EDIT-12's real blind spot)",
               bool(ev(items_with({
                   "id": "ZZZ-M4", "status": "OPEN",
                   "guard": {"kind": "manual", "ref": "scripts/policy/gone-manifest.json",
                              "asserts": "x", "provenRed": True},
               }), base_policy)),
               True)

        print("Calibration -- honesty (R3):")
        report("a legacy id whose item file no longer exists MUST fire",
               bool(ev([], {"legacy": {"frozenCount": 1, "ids": ["ZZZ-GHOST"]}})),
               True)
        report("a legacy id whose item is no longer DONE MUST fire",
               bool(ev([{"id": "ZZZ-REOPEN", "status": "OPEN", "guard": None}],
                       {"legacy": {"frozenCount": 1, "ids": ["ZZZ-REOPEN"]}})),
               True)
        report("a legacy id that has since gained a guard MUST fire",
               bool(ev([{"id": "ZZZ-GUARDED", "status": "DONE",
                          "guard": {"kind": "script", "ref": "scripts/quality/real-check.py",
                                    "asserts": "x", "provenRed": False}}],
                       {"legacy": {"frozenCount": 1, "ids": ["ZZZ-GUARDED"]}})),
               True)
        report("RATCHET BROKEN: more legacy-matched items than frozenCount MUST fire",
               bool(ev(
                   [{"id": "ZZZ-A", "status": "DONE", "guard": None},
                    {"id": "ZZZ-B", "status": "DONE", "guard": None}],
                   {"legacy": {"frozenCount": 1, "ids": ["ZZZ-A", "ZZZ-B"]}})),
               True)

    print("Calibration -- closed lines and ledger shape (R5):")
    with tempfile.TemporaryDirectory() as td:
        root = Path(td)
        (root / "ledger" / "items").mkdir(parents=True)
        (root / "scripts" / "quality").mkdir(parents=True)
        (root / "scripts" / "quality" / "real-check.py").write_text("# real\n", encoding="utf-8")
        nothing = {"legacy": {"frozenCount": 0, "ids": []}}

        def closed_line(note: str = "a fix", proof: str | None = "script:scripts/quality/real-check.py") -> list:
            text = ledger_closed.format_line({"id": "ZZZ-C1", "closed": "2026-01-01", "status": "DONE",
                                              "note": note, "proof": proof})
            (root / "ledger" / "closed.yml").write_text(text + "\n", encoding="utf-8")
            return ledger_closed.load_closed(root / "ledger")

        report("a DONE line with a resolvable proof MUST stay quiet",
               bool(evaluate(closed_line(), nothing, root, None)), False)
        report("a DONE line with no proof, not in legacy, MUST fire",
               bool(evaluate(closed_line(proof=None), nothing, root, None)), True)
        report("a DONE line whose proof names a DELETED script MUST fire",
               bool(evaluate(closed_line(proof="script:scripts/quality/gone.py"), nothing, root, None)), True)
        closed_line()

        def citing(ref: str) -> list:
            return evaluate([{"id": "ZZZ-G", "status": "OPEN", "guard": {"kind": "manual", "ref": ref}}],
                            nothing, root, None)

        report("a guard citing the item file of a CLOSED id MUST stay quiet", bool(citing("ledger/items/ZZZ-C1.yml")), False)
        report("a guard citing an item that exists nowhere MUST fire", bool(citing("ledger/items/ZZZ-NONE.yml")), True)
        item = root / "ledger" / "items" / "ZZZ-S.yml"

        def shape(status: str, detail: str) -> list:
            item.write_text(f"id: ZZZ-S\ntitle: t\nstatus: {status}\nclosed: 2026-01-01\ndetail: {detail}\n",
                            encoding="utf-8")
            return check_ledger_shape(root, 200)

        report("a small OPEN item file MUST stay quiet", bool(shape("OPEN", "short")), False)
        report("a DONE item left in items/ MUST fire", bool(shape("DONE", "short")), True)
        report("a WONTFIX item left in items/ MUST fire", bool(shape("WONTFIX", "short")), True)
        report("an OPEN item over the size limit MUST fire", bool(shape("OPEN", "x" * 300)), True)
        item.unlink()
        closed_line(note="n" * (ledger_closed.NOTE_MAX_CHARS + 1))
        report("a closed note over the length limit MUST fire", bool(check_ledger_shape(root, 200)), True)

    print("Calibration -- history-anchored ratchet (R4), against a REAL disposable git repo:")
    with tempfile.TemporaryDirectory() as td:
        root = Path(td)
        (root / "ledger" / "items").mkdir(parents=True)
        (root / "scripts" / "policy").mkdir(parents=True)
        policy_path = root / POLICY_REL_PATH

        # Baseline commit ("origin/main"): one pre-existing guard-less DONE item, correctly frozen,
        # plus one item that is guard-less DONE but NOT yet in legacy (a forgotten, legitimate
        # backfill candidate for later).
        (root / "ledger" / "items" / "OLD-1.yml").write_text("id: OLD-1\nstatus: DONE\n", encoding="utf-8")
        (root / "ledger" / "items" / "OLD-2.yml").write_text("id: OLD-2\nstatus: DONE\n", encoding="utf-8")
        policy_path.write_text(json.dumps({"legacy": {"frozenCount": 1, "ids": ["OLD-1"]}}), encoding="utf-8")
        (root / "ledger" / "closed.yml").write_text(
            'OLD-3: {closed: 2026-01-01, status: DONE, note: "old, no proof \u2014 \u201d"}\n', encoding="utf-8")
        _init_git_fixture(root)
        _git_commit_all(root, "baseline")
        subprocess.run(["git", "branch", "origin/main"], cwd=str(root), check=True,
                        capture_output=True, text=True)

        merge_base = resolve_merge_base(root)
        if merge_base is None:
            print("  [FAIL] could not resolve a merge-base in the disposable git fixture -- the R4 "
                  "calibration itself is broken, not just untested")
            ok = False
        else:
            def r4(policy: dict) -> list[str]:
                return check_history_anchored_ratchet(policy, root, merge_base)

            # --- Reviewer's exact reproduction: a brand-new item, never seen before, laundered
            # through legacy in the very commit that creates it.
            (root / "ledger" / "items" / "NEW-1.yml").write_text("id: NEW-1\nstatus: DONE\n", encoding="utf-8")
            attack_policy = {"legacy": {"frozenCount": 2, "ids": ["OLD-1", "NEW-1"]}}
            report("REVIEWER'S ATTACK: a brand-new DONE-without-guard item grandfathered into "
                   "legacy in the same commit that creates it MUST fire",
                   bool(r4(attack_policy)), True)

            # --- A legitimate late backfill: OLD-2 really was already guard-less DONE at the
            # merge-base, just missed by the initial freeze -- adding it later is honest.
            legit_policy = {"legacy": {"frozenCount": 2, "ids": ["OLD-1", "OLD-2"]}}
            report("a legitimate backfill of an item that WAS ALREADY guard-less DONE at the "
                   "merge-base MUST stay quiet",
                   bool(r4(legit_policy)), False)

            report("a legitimate backfill of a closed LINE that was already proof-less at the merge-base "
                   "MUST stay quiet",
                   bool(r4({"legacy": {"frozenCount": 2, "ids": ["OLD-1", "OLD-3"]}})), False)

            # --- An item that existed at merge-base but was OPEN there, marked DONE-without-guard
            # and immediately frozen in the same branch: still an attack, just less obvious than a
            # brand-new file.
            (root / "ledger" / "items" / "WASOPEN-1.yml").write_text(
                "id: WASOPEN-1\nstatus: OPEN\n", encoding="utf-8")
            _git_commit_all(root, "add WASOPEN-1 as OPEN (still before the 'attack' edit)")
            wasopen_attack_policy = {"legacy": {"frozenCount": 2, "ids": ["OLD-1", "WASOPEN-1"]}}
            report("an item that was OPEN (not DONE) at the merge-base, frozen into legacy anyway, "
                   "MUST fire",
                   bool(r4(wasopen_attack_policy)), True)

            # --- frozenCount lying about the ids count, with no id-set change at all.
            mismatch_policy = {"legacy": {"frozenCount": 5, "ids": ["OLD-1"]}}
            report("frozenCount not equal to len(legacy.ids) MUST fire even with no id added",
                   bool(r4(mismatch_policy)), True)

            report("check_history_anchored_ratchet(None) adds nothing itself (main() owns the "
                   "REG-296 no-baseline refusal)",
                   bool(check_history_anchored_ratchet(attack_policy, root, None)), False)

    print("\nCalibration -- against the REAL ledger and policy:")
    try:
        real_items = load_ledger(REPO_ROOT / "ledger")
    except ValueError as exc:
        print(f"  FAIL: real ledger does not even validate: {exc}")
        return 1
    real_policy = load_policy(POLICY_PATH)
    real_merge_base = resolve_merge_base(REPO_ROOT)
    print(f"  real merge-base with origin/main: {real_merge_base[:12] if real_merge_base else '(unresolved)'}")
    real_findings = evaluate(real_items, real_policy, REPO_ROOT, real_merge_base)
    real_findings += check_ledger_shape(REPO_ROOT, real_policy.get("openItemMaxBytes", DEFAULT_OPEN_ITEM_MAX_BYTES))
    report("real repo (must be clean, or the ratchet is already violated)", bool(real_findings), False)
    if real_findings:
        for f in real_findings[:5]:
            print(f"    {f}")

    if not ok:
        print("\nFAIL: at least one control did not behave as required.", file=sys.stderr)
        return 1
    print("\nOK: all controls behave correctly.")
    return 0


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--calibrate", action="store_true", help="run the required controls and exit")
    parser.add_argument("--base", default=os.environ.get("NPDEV_BASELINE_REV") or None,
                        help="R4 baseline revision (default: env NPDEV_BASELINE_REV; CI passes the push's "
                             "`before` sha). An all-zeros sha counts as not given.")
    parser.add_argument("--no-baseline-ok", action="store_true",
                        help="R4: do not fail when no baseline resolves or the only one IS HEAD (local runs only)")
    args = parser.parse_args(argv)

    if args.calibrate:
        print("Calibrating check-done-item-guards:")
        return calibrate()

    try:
        items = load_ledger(REPO_ROOT / "ledger")
    except ValueError as exc:
        print(f"error: ledger does not validate: {exc}", file=sys.stderr)
        return 2

    policy = load_policy(POLICY_PATH)
    merge_base, head, how = resolve_baseline(REPO_ROOT, args.base)
    baseline_refusal = None
    if merge_base is None or merge_base == head:
        if args.no_baseline_ok:
            how = f"{how} -- allowed by --no-baseline-ok" + ("" if merge_base else "; R4 SKIPPED")
        else:
            baseline_refusal = (
                f"NO BASELINE (R4): {how}. Comparing the freeze list against HEAD itself cannot see an id "
                f"laundered in the commit being checked (REG-296). Pass --base <rev> (CI exports "
                f"NPDEV_BASELINE_REV), or --no-baseline-ok for a local run.")
            merge_base = None
    findings = evaluate(items, policy, REPO_ROOT, merge_base)
    findings += check_ledger_shape(REPO_ROOT, policy.get("openItemMaxBytes", DEFAULT_OPEN_ITEM_MAX_BYTES))
    if baseline_refusal:
        findings.append(baseline_refusal)

    done = sum(1 for i in items if i.get("status") == "DONE")
    guarded = sum(1 for i in items if i.get("guard"))
    frozen = policy["legacy"]["frozenCount"]
    print("Falsifiable-DONE guard and ledger shape check (scripts/policy/done-item-guard-policy.json)")
    print(f"  ledger items: {len(items)} | DONE: {done} | with guard: {guarded} | "
          f"legacy frozen at: {frozen} (may only shrink)")
    print(f"  R4 history anchor: {merge_base[:12] if merge_base else 'NONE'} ({how})")
    for f in findings:
        print(f"  {f}")
    print(f"\n{len(findings)} blocking finding(s).")
    return 1 if findings else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
