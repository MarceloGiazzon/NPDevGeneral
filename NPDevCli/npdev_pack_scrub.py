"""Pre-publish scan of a pack's staged folder: nothing private may leave in the public pack repo.

`npdev pack workshop promote` stages a pack (pack.json, probes/, verdict.json, evidence/ with logs and screenshots) under
<workshop>/npr-staging/packs/<pack>/<version>/. Pushing that folder to the public NPR publishes every byte of it, so this
module looks for what must not travel, BEFORE the push:

  secret          a credential shape (token, key, password value, private key) -- the rules are redaction-rules.json
  email           a real e-mail address (RFC 2606 example names are fine)
  unix-user-home  /home/<name> or /Users/<name>
  local-path      a drive-letter path (build output, workshop runs): this machine's layout, and the portable-tooling check
                  rejects it anyway. Fixed by rewriting (`fix=True`): known roots become <build-root> / <workshop-root>
                  with the tail kept, any other path becomes <local-path>
  web-address     a web address in the demo rows (populate/) that is not an example.* one: the row generator invents them, so
                  some belong to a real site. Fixed by rewriting too: www.shop.com.br becomes shop-com-br.example.com, the
                  same everywhere
  png-metadata    a text/EXIF chunk inside a screenshot
  forbidden-file  a key store, a database, an .env, a private key file by NAME

Secrets, e-mails and forbidden files are NEVER edited by this module: a person decides. A report never contains the matched
text (it would copy the secret into the report): rule, file, line and nothing else.

What this CANNOT see: the pixels of a screenshot (no OCR). The workshop photographs a throw-away app filled with synthetic
identities, so that is by construction, not by proof -- say so wherever a clean report is quoted.

All patterns live in pack-scrub-policy.json and redaction-rules.json; stdlib only, no markdown read.
"""

from __future__ import annotations

import fnmatch
import json
import os
import re
from pathlib import Path

import npdev_redact

POLICY_PATH = Path(__file__).resolve().parent / "pack-scrub-policy.json"
VERSION_DIR = re.compile(r"^\d+\.\d+\.\d+$")
PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
DEMO_ROWS = re.compile(r"(?:^|/)populate/")
WEB_HOST = re.compile(r"(?i)(?<=http://|ttps://)(?:www\.)?([a-z0-9-]+(?:\.[a-z0-9-]+)+)")
LOOPBACK = "127.0.0.1"   # the app under test, in the records of its own load

_cache: dict | None = None


def load_policy(path: Path = POLICY_PATH) -> dict:
    """The policy with its regexes compiled (raises ValueError for a pattern that does not compile)."""
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    return {
        "text": {ext.lower() for ext in data["textExtensions"]},
        "png_chunks": set(data["pngTextChunks"]),
        "forbidden": [name.lower() for name in data["forbiddenFileNames"]],
        "classes": tuple(data["redaction"]["classes"]),
        "skip_rules": set(data["redaction"]["skipRules"]),
        "kv_rule": data["keyValue"]["rule"],
        "kv_ignore": re.compile(data["keyValue"]["ignoreValuePattern"]),
        "email_rule": data["emails"]["rule"],
        "email_ok": re.compile(data["emails"]["allowedDomainPattern"]),
        "path_rule": data["localPath"]["rule"],
        "path_rx": re.compile(data["localPath"]["pattern"]),
        "path_trim": data["localPath"]["trimTrailing"],
        "path_roots": {r["id"]: r["mask"] for r in data["localPath"]["knownRoots"]},
        "path_other": data["localPath"]["otherMask"],
    }


def _policy() -> dict:
    global _cache
    if _cache is None:
        _cache = load_policy()
    return _cache


def _norm(path_text: str) -> str:
    """A path as it sits in text (plain, or inside a JSON string with doubled backslashes) -> forward slashes."""
    return path_text.replace("\\\\", "/").replace("\\", "/")


def _split_trailing(token: str, trim: str) -> tuple[str, str]:
    body = token.rstrip(trim)
    return body, token[len(body):]


def _mask_for(body: str, roots: list[tuple[str, str]], other: str) -> str:
    norm = _norm(body)
    low = norm.lower()
    for mask, root in roots:
        if low == root or low.startswith(root + "/"):
            return mask + norm[len(root):]
    return other


def _known_roots(known: dict | None) -> list[tuple[str, str]]:
    """[(mask, normalised lower-case root)], longest root first, from {root id: Path}."""
    p = _policy()
    out = []
    for rid, path in (known or {}).items():
        if path is None or rid not in p["path_roots"]:
            continue
        out.append((p["path_roots"][rid], _norm(str(path)).rstrip("/").lower()))
    return sorted(out, key=lambda item: -len(item[1]))


def rewrite_paths(text: str, known: dict | None = None) -> tuple[str, int]:
    """Replace every drive-letter path in `text`. `known` = {"build-root": Path, "workshop-root": Path}. Returns (text, count)."""
    p = _policy()
    roots = _known_roots(known)
    count = 0

    def sub(match: re.Match) -> str:
        nonlocal count
        body, tail = _split_trailing(match.group(0), p["path_trim"])
        if not body:
            return match.group(0)
        count += 1
        return _mask_for(body, roots, p["path_other"]) + tail

    return p["path_rx"].sub(sub, text), count


def _real_host(match: re.Match) -> bool:
    return match.group(1) != LOOPBACK and not _policy()["email_ok"].search(match.group(1))


def rewrite_web_addresses(text: str) -> tuple[str, int]:
    """Point every web address that is not an example.* one at a name nobody owns, keeping different hosts different."""
    count = 0

    def sub(match: re.Match) -> str:
        nonlocal count
        if not _real_host(match):
            return match.group(0)
        count += 1
        return match.group(1).replace(".", "-") + ".example.com"

    return WEB_HOST.sub(sub, text), count


def _line(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


def scan_text(text: str, rel: str) -> list[dict]:
    """Findings in one text. Each is {file, line, rule, fixable}; never the matched text."""
    p = _policy()
    found: list[dict] = []
    for rid, cls, _mask, rx in npdev_redact_rules():
        if cls not in p["classes"] or rid in p["skip_rules"]:
            continue
        for m in rx.finditer(text):
            value = m.group("secret")
            if rid == p["kv_rule"] and p["kv_ignore"].match(value.strip()):
                continue
            if rid == p["email_rule"] and p["email_ok"].search(value.rsplit("@", 1)[-1]):
                continue
            found.append({"file": rel, "line": _line(text, m.start("secret")), "rule": rid, "fixable": False})
    for m in p["path_rx"].finditer(text):
        if _split_trailing(m.group(0), p["path_trim"])[0]:
            found.append({"file": rel, "line": _line(text, m.start()), "rule": p["path_rule"], "fixable": True})
    if DEMO_ROWS.search(rel):
        found += [{"file": rel, "line": _line(text, m.start()), "rule": "web-address", "fixable": True}
                  for m in WEB_HOST.finditer(text) if _real_host(m)]
    return found


_rules_cache: list | None = None


def npdev_redact_rules() -> list:
    global _rules_cache
    if _rules_cache is None:
        _rules_cache = npdev_redact.load_rules()["compiled"]
    return _rules_cache


def png_text_chunks(path: Path, wanted: set[str]) -> list[str]:
    """Names of the text/EXIF chunks a PNG carries (reads chunk headers only, never the pixel data)."""
    names: list[str] = []
    try:
        with open(path, "rb") as handle:
            if handle.read(8) != PNG_SIGNATURE:
                return names
            while True:
                header = handle.read(8)
                if len(header) < 8:
                    break
                size = int.from_bytes(header[:4], "big")
                kind = header[4:8].decode("ascii", "replace")
                if kind in wanted:
                    names.append(kind)
                if kind == "IEND":
                    break
                handle.seek(size + 4, os.SEEK_CUR)
    except OSError:
        pass
    return names


def scan_folder(folder: Path, known: dict | None = None, fix: bool = False, label: str | None = None) -> dict:
    """Scan (and with fix=True, repair the fixable findings of) one staged folder.

    -> {"folder", "files", "fixedFiles", "fixedPaths", "fixedAddresses", "unscanned": {ext: n}, "findings": [...]}  (findings
    AFTER the fix)."""
    p = _policy()
    folder = Path(folder)
    prefix = f"{label}/" if label else ""
    findings: list[dict] = []
    files = fixed_files = fixed_paths = fixed_addresses = 0
    unscanned: dict[str, int] = {}
    for dirpath, dirnames, filenames in os.walk(folder):
        dirnames.sort()
        for name in sorted(filenames):
            path = Path(dirpath) / name
            rel = prefix + path.relative_to(folder).as_posix()
            files += 1
            low = name.lower()
            if any(fnmatch.fnmatch(low, pattern) for pattern in p["forbidden"]):
                findings.append({"file": rel, "line": 0, "rule": "forbidden-file", "fixable": False})
                continue
            ext = path.suffix.lower()
            if ext == ".png":
                findings += [{"file": rel, "line": 0, "rule": "png-metadata", "fixable": False, "chunk": kind}
                             for kind in png_text_chunks(path, p["png_chunks"])]
                continue
            if ext not in p["text"]:
                unscanned[ext or "(none)"] = unscanned.get(ext or "(none)", 0) + 1
                continue
            raw = path.read_bytes()
            try:
                text = raw.decode("utf-8")
            except UnicodeDecodeError:
                text = raw.decode("utf-8", "replace")
                fixable_here = False
            else:
                fixable_here = True
            if fix and fixable_here:
                new, count = rewrite_paths(text, known)
                new, addresses = rewrite_web_addresses(new) if DEMO_ROWS.search(rel) else (new, 0)
                if count or addresses:
                    path.write_bytes(new.encode("utf-8"))
                    text = new
                    fixed_files += 1
                    fixed_paths += count
                    fixed_addresses += addresses
            findings += scan_text(text, rel)
    return {"folder": str(folder), "versions": 1, "files": files, "fixedFiles": fixed_files, "fixedPaths": fixed_paths,
            "fixedAddresses": fixed_addresses, "unscanned": dict(sorted(unscanned.items())), "byRule": _count_by_rule(findings), "findings": findings}


def _count_by_rule(findings: list[dict]) -> dict:
    by_rule: dict[str, int] = {}
    for item in findings:
        by_rule[item["rule"]] = by_rule.get(item["rule"], 0) + 1
    return dict(sorted(by_rule.items()))


def _version_key(version: str) -> tuple:
    return tuple(int(part) for part in version.split("."))


def staged_versions(packs_dir: Path, pack: str | None = None, version: str | None = None, latest_only: bool = False,
                    only: "list[str] | tuple[str, ...] | None" = None):
    """[(pack id, version, folder)] under <workshop>/npr-staging/packs, oldest version first within a pack.
    `only`: keep just these pack ids (all their versions); the public site uses it for a first publish of a few packs."""
    out = []
    packs_dir = Path(packs_dir)
    if not packs_dir.is_dir():
        return out
    for pack_dir in sorted(p for p in packs_dir.iterdir() if p.is_dir()):
        if pack and pack_dir.name != pack:
            continue
        if only is not None and pack_dir.name not in only:
            continue
        versions = sorted((v.name for v in pack_dir.iterdir() if v.is_dir() and VERSION_DIR.match(v.name)), key=_version_key)
        if version:
            versions = [v for v in versions if v == version]
        elif latest_only and versions:
            versions = versions[-1:]
        out += [(pack_dir.name, v, pack_dir / v) for v in versions]
    return out


def scan_staging(packs_dir: Path, pack: str | None = None, version: str | None = None, latest_only: bool = False,
                 fix: bool = False, known: dict | None = None, only: "list[str] | tuple[str, ...] | None" = None) -> dict:
    """Scan every staged pack version selected. -> {"versions": n, "files": n, "findings": [...], "byRule": {...}, ...}."""
    selected = staged_versions(packs_dir, pack, version, latest_only, only)
    findings: list[dict] = []
    files = fixed_files = fixed_paths = fixed_addresses = 0
    unscanned: dict[str, int] = {}
    for pack_id, ver, folder in selected:
        one = scan_folder(folder, known, fix, f"{pack_id}/{ver}")
        findings += one["findings"]
        files += one["files"]
        fixed_files += one["fixedFiles"]
        fixed_paths += one["fixedPaths"]
        fixed_addresses += one["fixedAddresses"]
        for ext, n in one["unscanned"].items():
            unscanned[ext] = unscanned.get(ext, 0) + n
    return {"versions": len(selected), "files": files, "fixedFiles": fixed_files, "fixedPaths": fixed_paths,
            "fixedAddresses": fixed_addresses, "unscanned": dict(sorted(unscanned.items())), "byRule": _count_by_rule(findings), "findings": findings}


def format_report(result: dict, limit: int = 40) -> str:
    """The human report: counts first, then the first `limit` findings (rule, file:line), never matched text."""
    lines = [f"scanned {result['versions']} staged version(s), {result['files']} file(s)"]
    fixed = [f"{result[key]} {what}" for key, what in (("fixedPaths", "local path(s)"), ("fixedAddresses", "web address(es)"))
             if result.get(key)]
    if fixed:
        lines.append(f"fixed: {' and '.join(fixed)} rewritten in {result['fixedFiles']} file(s)")
    if result.get("unscanned"):
        lines.append("not scanned (no text rule applies): " + ", ".join(f"{ext} x{n}" for ext, n in result["unscanned"].items()))
    if not result["findings"]:
        lines.append("CLEAN: nothing private found (screenshot pixels are not read: no OCR)")
        return "\n".join(lines)
    lines.append("FOUND: " + ", ".join(f"{rule} x{n}" for rule, n in result["byRule"].items()))
    for item in result["findings"][:limit]:
        where = f"{item['file']}:{item['line']}" if item["line"] else item["file"]
        lines.append(f"  {item['rule']:15} {where}{'  (fixable: --fix)' if item['fixable'] else ''}")
    if len(result["findings"]) > limit:
        lines.append(f"  ... and {len(result['findings']) - limit} more (--json lists all)")
    return "\n".join(lines)
