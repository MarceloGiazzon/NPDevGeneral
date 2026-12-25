"""Pack operations for the Manager's "Ready-made parts" screen (P3): ONE JSON document per call, plain-words codes.

The Manager holds no pack logic (owner rule: it is for people who do not know what a lock or a digest is). It asks the CLI:

  npdev pack add --from-catalog <id> --model <m> --json      -> change(...)   adds a part, and the parts it is built
                                                                                  on, and checks the app still validates
  npdev pack update --model <m> --json                       -> change(...)   brings every part up to what the catalog says
  npdev pack list --model <m>                                -> enrich(...)   the lock + `trustUntil` + `latestVersion`

`change` never leaves the app half-changed: model.json and npdev.lock are snapshotted first and put back when the pack is
refused (not trusted, no internet, not in the catalog) OR when the app stops validating with it. The CLI module is passed in
(it may be running as __main__), so there is exactly one copy of the resolver. Stdlib only.
"""
from __future__ import annotations

import argparse
import contextlib
import io
import json
import re
import sys
import tempfile
from pathlib import Path

SCHEMA = "npdev-pack-change.v1"
LOCK = "npdev.lock"
_OFFLINE = ("could not resolve host", "unable to access", "failed to connect", "network is unreachable", "timed out",
            "unknownhost", "name resolution", "could not read from remote", "connection refused", "could not reach",
            "no cached pack catalog")


def _snapshot(model: Path) -> dict:
    lock = model.parent / LOCK
    return {model: model.read_bytes(), lock: lock.read_bytes() if lock.is_file() else None}


def _restore(snapshot: dict) -> None:
    for path, data in snapshot.items():
        if data is None:
            path.unlink(missing_ok=True)
        else:
            path.write_bytes(data)


def _classify(text: str) -> tuple[str, str]:
    """(code, one plain sentence in English). The Manager shows its own translated sentence per code; this one is the
    fallback and what a terminal user reads."""
    lowered = text.lower()
    if "unsigned" in lowered or "unknown_signer" in lowered or "bad_signature" in lowered:
        return "UNTRUSTED", "This part could not be checked and does not come from your catalog. It was not added."
    if any(hint in lowered for hint in _OFFLINE):
        return "OFFLINE", "NPDev could not reach the internet to get this part. Connect and try again."
    if "no pack named" in lowered:
        return "NOT_IN_CATALOG", "That part is not in the catalog."
    return "FAILED", "NPDev could not add this part."


def _first_line(text: str) -> str:
    for line in str(text).splitlines():
        if line.strip():
            return line.strip()[:300]
    return ""


def _validation_lines(report: dict) -> list:
    lines = []
    for diagnostic in (report or {}).get("diagnostics") or []:
        if diagnostic.get("severity", "error") != "error":
            continue
        where = str(diagnostic.get("path") or "")
        if re.match(r"^([A-Za-z]:[\\/]|/)", where):  # a file on this computer means nothing to the person
            where = ""
        message = re.sub(r"^(?:[A-Za-z]:[\\/]|/)\S*\s+/\S*:\s*", "", str(diagnostic.get("message") or ""))  # "<file> /packs: "
        parts = [where, message]
        line = " - ".join(p.strip() for p in parts if p and p.strip())
        if line and line not in lines:
            lines.append(line)
    return lines[:6]


def _validates(cli, model: Path):
    """(True, []) | (False, [lines]) | (None, []) when the validator cannot run here (then the add stands)."""
    with tempfile.TemporaryDirectory() as tmp:
        report_path = Path(tmp) / "report.json"
        try:
            cli.run_validate_semantic(model, report_path, quiet=True)
            report = json.loads(report_path.read_text(encoding="utf-8"))
        except (Exception, SystemExit):  # noqa: BLE001 -- no Java / no Gradle: not the pack's fault
            return None, []
    if report.get("status") == "failed":
        return False, _validation_lines(report)
    return True, []


def _imported_ids(model_path: Path, packs: list, entries: list[dict]) -> set[str]:
    """The ids of the packs a model already imports: by catalog address, by the last folder of any other remote address, or by
    the `pack` name inside a local file. `as` is only the name used in this model, never the pack's identity."""
    by_address = {entry.get("from"): str(entry["pack"]) for entry in entries}
    ids = set()
    for item in packs:
        if not isinstance(item, dict):
            continue
        address, local = item.get("from"), item.get("$ref")
        if isinstance(address, str):
            ids.add(by_address.get(address) or address.rsplit("@", 1)[0].rsplit("/", 1)[-1])
        elif isinstance(local, str):
            try:
                ids.add(str(json.loads((model_path.parent / local).read_text(encoding="utf-8-sig"))["pack"]))
            except (OSError, ValueError, KeyError, TypeError):
                pass   # the resolver says what is wrong with it
    return ids


def add_needs(cli, model_path: Path, pack: str, args: argparse.Namespace) -> list[str]:
    """Import into the model every pack that catalog pack `pack` builds on, directly or not, dependencies first, and return
    their ids. A pack's own packs[] resolves only among the model's imports or beside the model, never from the catalog, so
    without this the add stops at the first one. What the model already has, in any version or place, stays as it is. All or
    nothing: a need the catalog does not hold is refused before the model is written."""
    model_path = Path(model_path).expanduser().resolve()
    if not model_path.is_file():
        return []   # `pack add` itself refuses this, and an unknown pack or a malformed packs[] below
    catalog, _ = cli._load_pack_catalog(cli._pack_catalog_url(getattr(args, "catalog_url", None)),
                                        refresh=not getattr(args, "offline", False))
    entries = [e for e in catalog.get("packs", []) if isinstance(e, dict) and e.get("pack")]
    by_id: dict[str, dict] = {}
    for entry in entries:
        by_id.setdefault(str(entry["pack"]), entry)
    model = cli.read_json(model_path)
    packs = model.get("packs", [])
    if pack not in by_id or not isinstance(packs, list):
        return []
    have = _imported_ids(model_path, packs, entries)
    order: list[str] = []
    visited = {pack}

    def visit(owner: str) -> None:
        for need in map(str, by_id[owner].get("needs") or []):
            if need in visited:
                continue
            visited.add(need)
            if need in have or (model_path.parent / "packs" / need / "pack.json").is_file():
                continue
            if not by_id.get(need, {}).get("from"):
                raise cli.CliError(f"{owner!r} needs the pack {need!r}, which is not in the catalog. Nothing was added.")
            visit(need)
            order.append(need)

    visit(pack)
    if order:
        model["packs"] = [*packs, *({"from": by_id[need]["from"]} for need in order)]
        model_path.write_text(json.dumps(model, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        print(f"added what {pack!r} needs to {model_path}: {', '.join(order)}")
    return order


def change(cli, action: str, args: argparse.Namespace) -> dict:
    """Run `pack add` (action "add") or `pack update` ("update") for the Manager. Returns the document `main` prints."""
    model = Path(args.model).expanduser().resolve()
    pack = getattr(args, "from_catalog", None) or ""
    doc = {"schemaVersion": SCHEMA, "command": f"pack {action}", "action": action, "pack": pack, "ok": False,
           "code": "FAILED", "message": "", "details": []}
    if not model.is_file():
        doc.update(code="NO_MODEL", message="This app has no model.json to change.")
        return doc
    snapshot = _snapshot(model)
    out, err = io.StringIO(), io.StringIO()
    runner = cli.run_pack_add if action == "add" else cli.run_pack_update
    args = argparse.Namespace(**{**vars(args), "managed": True})  # the runner must not come back here
    also_added: list[str] = []
    try:
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            if action == "add" and pack:
                also_added = add_needs(cli, model, pack, args)
            code = runner(args)
    except (cli.CliError, OSError, ValueError, SystemExit) as exc:
        _restore(snapshot)
        doc["code"], doc["message"] = _classify(str(exc))
        doc["details"] = [_first_line(exc)]
        return doc
    if code != 0:
        _restore(snapshot)
        text = out.getvalue() + "\n" + err.getvalue()
        doc["code"], doc["message"] = _classify(text)
        doc["details"] = [_first_line(text)]
        return doc
    valid, lines = _validates(cli, model)
    if valid is False:
        _restore(snapshot)
        doc.update(code="INVALID", message="With this part the app would stop working, so it was not added.",
                   details=lines)
        return doc
    doc.update(ok=True, code="DONE" if snapshot[model] != model.read_bytes() or action == "update" else "ALREADY",
               message="Done.", validated=valid is True)
    if also_added:
        doc["alsoAdded"] = also_added
    if err.getvalue().strip():
        doc["warnings"] = [_first_line(err.getvalue())]
    return doc


def _version_key(version) -> tuple | None:
    match = re.match(r"^\s*v?(\d+)\.(\d+)\.(\d+)", str(version or ""))
    return tuple(int(g) for g in match.groups()) if match else None


def latest_versions(cli) -> dict:
    """{pack id: newest version} from the CACHED catalog only -- listing a lock never touches the network."""
    try:
        wrapper = json.loads(cli._pack_catalog_cache_path().read_text(encoding="utf-8"))
        entries = wrapper["catalog"]["packs"]
    except (OSError, ValueError, KeyError, TypeError):
        return {}
    newest: dict = {}
    for entry in entries:
        key = _version_key(entry.get("version")) if isinstance(entry, dict) else None
        if key and (entry["pack"] not in newest or key > newest[entry["pack"]][0]):
            newest[entry["pack"]] = (key, str(entry["version"]))
    return {pack: version for pack, (_key, version) in newest.items()}


def enrich(cli, packs: dict) -> None:
    """Adds to each entry of `pack list`'s report: `trustUntil` (the date the temporary trust rule that accepted an
    unsigned pack ends) and `latestVersion` (only when the cached catalog has a NEWER version than the locked one)."""
    rules = {str(r["id"]): str(r["until"]) for r in cli._load_pack_trust_defaults()}
    newest = latest_versions(cli)
    for pack_id, entry in (packs or {}).items():
        if not isinstance(entry, dict):
            continue
        accepted = str((entry.get("signature") or {}).get("acceptedBy") or "")
        if accepted.startswith("trust-defaults:") and accepted.split(":", 1)[1] in rules:
            entry["trustUntil"] = rules[accepted.split(":", 1)[1]]
        have, latest = _version_key(entry.get("resolvedVersion")), _version_key(newest.get(pack_id))
        if have and latest and latest > have:
            entry["latestVersion"] = newest[pack_id]


def main(cli, action: str, args: argparse.Namespace) -> int:
    doc = change(cli, action, args)
    print(json.dumps(doc, indent=2, ensure_ascii=False))
    return 0 if doc["ok"] else 2
