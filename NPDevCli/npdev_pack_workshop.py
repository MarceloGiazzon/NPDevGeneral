#!/usr/bin/env python3
"""`npdev pack workshop` -- where AI-authored packs arrive, are checked and are promoted (FORM P6).

This file holds INGEST (P6-T2) and TEST (P6-T3: ladder rungs 1-3, rung 4 recorded as not run). `status`, `feedback`
and `promote` land in later tasks and share this layout.

The workshop is layer 2 (definitions), like AppGen/apps: OUTSIDE the repo. Root = `--root`, else $NPDEV_PACK_WORKSHOP,
else `Definitions/PackWorkshop` next to the Build root. Never a hardcoded drive.

    <root>/inbox/<sha12>__<zip name>              immutable copy of every accepted delivery (duplicates found by hash)
    <root>/packs/<area>/<packId>/<version>/       pack.json, handoff.json, example-model.json, probes/*.json
    <root>/batches/<batchId>.json                 one record per batch, one entry per delivery
    <root>/runs/<pack>@<version>/<stamp>/         verdict.json (+ static/compose/validate/access-lint text) from `test`;
                                                  evidence/ built there by `promote` (npdev_pack_evidence)
    <root>/npr-staging/packs/<pack>/<version>/    what `promote --confirm` stages: the pack, probes/, verdict.json, evidence/

Rules (the X0 family: refuse, never guess):
  * a delivery has `batch.json` at its root, valid against NPDevContract/schemas/pack-workshop/batch.schema.json, and
    `packs/<id>/pack.json` + `packs/<id>/handoff.json` (valid against handoff.schema.json) for EVERY pack the batch
    names and for no other. A delivery that predates the convention is taken only with `--legacy <batchId>`, which
    synthesises the batch record and records that no handoff exists.
  * a version, once ingested, is immutable: the same pack@version with different content is refused (bump the version).
  * unzip is hostile-input safe: no absolute or `..` paths, no links, bounded file count and size.
  * the same bytes twice is a no-op ("duplicate"), reported, not an error.
Scripts never read markdown: everything here is JSON.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import time
import zipfile
from datetime import datetime, timezone
from pathlib import Path

from npdev_definitions import definition_dir

ENV_ROOT = "NPDEV_PACK_WORKSHOP"
MAX_FILES = 500
MAX_FILE_BYTES = 5 * 1024 * 1024
MAX_TOTAL_BYTES = 50 * 1024 * 1024
DELIVERY_NAME = re.compile(r"^npdev-packs__(?P<batch>w[0-9]+-[a-z0-9-]+)__(?P<stamp>[0-9]{8}-[0-9]{4})\.zip$")
PACK_ID = re.compile(r"^[a-z][a-z0-9-]*$")
VERSION = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+$")
KNOWN_FILES = ("pack.json", "handoff.json", "example-model.json")
KNOWN_FOLDERS = ("probes", "demo")   # demo/ = identities.json + mockuper.yaml + cache/ (rung 'populated', npdev_pack_populate)


class WorkshopError(Exception):
    """A refusal with a sentence an author (or an AI) can act on."""


def _repo_root() -> Path:
    return Path(__file__).resolve().parents[1]


def _build_root(cli) -> Path:
    return cli._ai_build_root()


def workshop_root(cli, override: str | None = None) -> Path:
    if override:
        return Path(override).expanduser().resolve()
    env = os.environ.get(ENV_ROOT)
    if env and env.strip():
        return Path(env).expanduser().resolve()
    return definition_dir(_build_root(cli).parent, "PackWorkshop")


def _load_schema(name: str) -> dict:
    path = _repo_root() / "NPDevContract" / "schemas" / "pack-workshop" / f"{name}.schema.json"
    return json.loads(path.read_text(encoding="utf-8"))


def _validate(name: str, instance, where: str) -> None:
    import npdev_jsonschema
    schema = _load_schema(name)
    errors = npdev_jsonschema.validate(schema, instance)
    if errors:
        first = errors[0]
        more = f" (+{len(errors) - 1} more)" if len(errors) > 1 else ""
        allowed = _allowed_values(schema, first.get("path") or "")
        # "must be one of the allowed values" alone did not let an AI repair its handoff (2026-11-26 bench: the same
        # wrong checklist answer twice); naming the values does
        hint = f" (allowed: {', '.join(json.dumps(v) for v in allowed)})" if allowed else ""
        raise WorkshopError(f"{where} is not a valid {name}: {first.get('path') or '$'}: {first.get('message')}{hint}{more}")


def _allowed_values(schema: dict, path: str) -> list | None:
    """The enum (or const) of the schema node at a /a/0/b error path, if there is one."""
    node = schema
    for token in [t for t in path.strip("/").split("/") if t]:
        if token.isdigit():
            node = node.get("items") or {}
        else:
            node = (node.get("properties") or {}).get(token) or {}
    if "enum" in node:
        return list(node["enum"])
    return [node["const"]] if "const" in node else None


def _roadmap_areas() -> dict[str, str]:
    path = _repo_root() / "NPDevContract" / "pack-catalog" / "pack-roadmap.json"
    try:
        doc = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}
    return {p["id"]: p.get("area", "") for p in doc.get("packs", []) if isinstance(p, dict) and "id" in p}


def _read_json(zf: zipfile.ZipFile, member: str, where: str):
    try:
        return json.loads(zf.read(member).decode("utf-8"))
    except KeyError:
        raise WorkshopError(f"{where}: '{member}' is missing from the zip")
    except (UnicodeDecodeError, ValueError) as exc:
        raise WorkshopError(f"{where}: '{member}' is not valid JSON ({exc})")


def _check_members(zf: zipfile.ZipFile) -> list[zipfile.ZipInfo]:
    infos = [i for i in zf.infolist() if not i.is_dir()]
    if len(infos) > MAX_FILES:
        raise WorkshopError(f"the zip holds {len(infos)} files; the limit is {MAX_FILES}")
    total = 0
    for info in infos:
        name = info.filename.replace("\\", "/")
        if name.startswith("/") or re.match(r"^[A-Za-z]:", name) or ".." in name.split("/"):
            raise WorkshopError(f"unsafe path in the zip: '{info.filename}' (absolute or '..')")
        mode = info.external_attr >> 16
        if mode and stat.S_ISLNK(mode):
            raise WorkshopError(f"'{info.filename}' is a link; links are not accepted")
        if info.file_size > MAX_FILE_BYTES:
            raise WorkshopError(f"'{info.filename}' is {info.file_size} bytes; the per-file limit is {MAX_FILE_BYTES}")
        total += info.file_size
    if total > MAX_TOTAL_BYTES:
        raise WorkshopError(f"the zip unpacks to {total} bytes; the limit is {MAX_TOTAL_BYTES}")
    return infos


def _pack_members(infos: list[zipfile.ZipInfo]) -> dict[str, list[str]]:
    """pack id -> member names under packs/<id>/ ('/' separators)."""
    found: dict[str, list[str]] = {}
    for info in infos:
        parts = info.filename.replace("\\", "/").split("/")
        if len(parts) >= 3 and parts[0] == "packs":
            found.setdefault(parts[1], []).append("/".join(parts))
    return found


def _legacy_batch(batch_id: str, packs_found: dict[str, list[str]], zf: zipfile.ZipFile, where: str) -> dict:
    entries = []
    for pack_id in sorted(packs_found):
        doc = _read_json(zf, f"packs/{pack_id}/pack.json", where)
        version = str(doc.get("version", ""))
        entries.append({"pack": pack_id, "version": version, "roadmapId": pack_id})
    return {"schemaVersion": "npdev-pack-batch.v1", "batchId": batch_id,
            "author": {"kind": "browser-ai", "model": "unknown (legacy delivery, no batch.json)"},
            "guideVersion": "legacy", "packs": entries}


def _tree_digest(files: dict[str, bytes]) -> str:
    digest = hashlib.sha256()
    for name in sorted(files):
        digest.update(name.encode("utf-8"))
        digest.update(b"\0")
        digest.update(hashlib.sha256(files[name]).digest())
    return digest.hexdigest()


def _existing_digest(folder: Path) -> str:
    files = {str(p.relative_to(folder)).replace("\\", "/"): p.read_bytes() for p in folder.rglob("*") if p.is_file()}
    return _tree_digest(files)


def ingest_zip(root: Path, zip_path: Path, legacy_batch: str | None = None) -> dict:
    """Ingest one zip. Returns a result dict; raises WorkshopError for a refusal (nothing is written then)."""
    data = zip_path.read_bytes()
    sha12 = hashlib.sha256(data).hexdigest()[:12]
    inbox = root / "inbox"
    if inbox.is_dir() and any(p.name.startswith(f"{sha12}__") for p in inbox.iterdir()):
        return {"zip": zip_path.name, "sha12": sha12, "status": "duplicate", "packs": []}

    where = zip_path.name
    try:
        zf = zipfile.ZipFile(zip_path)
    except zipfile.BadZipFile:
        raise WorkshopError(f"{where} is not a zip file")
    with zf:
        infos = _check_members(zf)
        packs_found = _pack_members(infos)
        names = {i.filename.replace("\\", "/") for i in infos}
        warnings: list[str] = []
        if "batch.json" in names:
            batch = _read_json(zf, "batch.json", where)
            _validate("batch", batch, f"{where}: batch.json")
            named = DELIVERY_NAME.match(zip_path.name)
            if named and named.group("batch") != batch["batchId"]:
                warnings.append(f"zip name says batch '{named.group('batch')}' but batch.json says '{batch['batchId']}'")
            if not named:
                warnings.append("zip name does not follow npdev-packs__<batchId>__<YYYYMMDD-HHMM>.zip")
            legacy = False
        elif legacy_batch:
            if not re.match(r"^w[0-9]+-[a-z0-9-]+$", legacy_batch):
                raise WorkshopError(f"--legacy '{legacy_batch}' is not a batch id like w1-modules")
            batch = _legacy_batch(legacy_batch, packs_found, zf, where)
            legacy = True
            warnings.append("legacy delivery: no batch.json and no handoff.json, so the checklist rung cannot be answered")
        else:
            raise WorkshopError(f"{where} has no batch.json at its root. A delivery that predates the convention can be "
                                f"taken with --legacy <batchId>; otherwise ask the authoring AI to follow the guide's 'Delivering' section.")

        declared = {p["pack"] for p in batch["packs"]}
        stray = sorted(set(packs_found) - declared)
        if stray:
            raise WorkshopError(f"{where}: packs/{stray[0]}/ is in the zip but not named in batch.json (named: {sorted(declared)})")

        areas = _roadmap_areas()
        staged: list[dict] = []
        for entry in batch["packs"]:
            pack_id, version = entry["pack"], entry["version"]
            if not PACK_ID.match(pack_id) or not VERSION.match(version):
                raise WorkshopError(f"{where}: '{pack_id}@{version}' is not a valid pack id / version")
            base = f"packs/{pack_id}"
            pack_doc = _read_json(zf, f"{base}/pack.json", where)
            if pack_doc.get("pack") != pack_id or str(pack_doc.get("version")) != version:
                raise WorkshopError(f"{where}: {base}/pack.json says {pack_doc.get('pack')}@{pack_doc.get('version')} "
                                    f"but batch.json says {pack_id}@{version}")
            if not legacy:
                handoff = _read_json(zf, f"{base}/handoff.json", where)
                _validate("handoff", handoff, f"{where}: {base}/handoff.json")
                if handoff["pack"] != pack_id or handoff["version"] != version:
                    raise WorkshopError(f"{where}: {base}/handoff.json is for {handoff['pack']}@{handoff['version']}, "
                                        f"not {pack_id}@{version}")
            files: dict[str, bytes] = {}
            for member in packs_found.get(pack_id, []):
                rel = member[len(base) + 1:]
                top = rel.split("/")[0]
                if top not in KNOWN_FILES and top not in KNOWN_FOLDERS:
                    warnings.append(f"{pack_id}: '{rel}' is not a recognised file and was not kept")
                    continue
                files[rel] = zf.read(member)
            area = areas.get(entry["roadmapId"]) or "unsorted"
            if area == "unsorted":
                warnings.append(f"{pack_id}: roadmapId '{entry['roadmapId']}' is not in pack-roadmap.json; filed under 'unsorted'")
            dest = root / "packs" / area / pack_id / version
            digest = _tree_digest(files)
            if dest.exists() and _existing_digest(dest) != digest:
                raise WorkshopError(f"{pack_id}@{version} is already in the workshop with DIFFERENT content. A published "
                                    f"version is immutable: the authoring AI must bump the version (batch.json 'replaces').")
            staged.append({"pack": pack_id, "version": version, "area": area, "dest": dest, "files": files,
                           "digest": digest, "existed": dest.exists(), "roadmapId": entry["roadmapId"]})

    # Everything checked: only now touch the disk.
    inbox.mkdir(parents=True, exist_ok=True)
    (inbox / f"{sha12}__{zip_path.name}").write_bytes(data)
    results = []
    for item in staged:
        if not item["existed"]:
            for rel, content in item["files"].items():
                target = item["dest"] / rel
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(content)
        results.append({"pack": item["pack"], "version": item["version"], "area": item["area"],
                        "placed": not item["existed"], "path": str(item["dest"]), "status": "delivered"})
    _record_batch(root, batch, sha12, zip_path.name, results, legacy)
    return {"zip": zip_path.name, "sha12": sha12, "status": "ingested", "batchId": batch["batchId"],
            "legacy": legacy, "packs": results, "warnings": warnings}


def _record_batch(root: Path, batch: dict, sha12: str, zip_name: str, packs: list[dict], legacy: bool) -> None:
    folder = root / "batches"
    folder.mkdir(parents=True, exist_ok=True)
    path = folder / f"{batch['batchId']}.json"
    record = json.loads(path.read_text(encoding="utf-8")) if path.exists() else {"batchId": batch["batchId"], "deliveries": []}
    record["deliveries"].append({
        "sha12": sha12, "zip": zip_name, "ingestedAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "legacy": legacy, "author": batch["author"], "guideVersion": batch["guideVersion"],
        "packs": [{k: p[k] for k in ("pack", "version", "area", "status")} for p in packs],
    })
    path.write_text(json.dumps(record, indent=2) + "\n", encoding="utf-8")


# ---------------------------------------------------------------------------------------------------------------
# TEST (P6-T3): the status ladder. Each rung needs the previous one; the first failure stops it and writes
# `feedbackForAi` lines (where - what - how to fix). Rungs: valid -> composes -> secure -> probed (not built yet).
# ---------------------------------------------------------------------------------------------------------------

def _semver(text) -> tuple:
    return tuple(int(x) for x in str(text).split(".")) if VERSION.match(str(text or "")) else ()


def find_pack_dir(root: Path, pack_id: str, version: str | None = None) -> Path | None:
    """packs/<area>/<packId>/<version>/ -- the named version, else the highest one, in any area."""
    candidates = []
    for folder in (root / "packs").glob(f"*/{pack_id}/*"):
        if (folder / "pack.json").is_file() and _semver(folder.name):
            candidates.append((_semver(folder.name), folder))
    if version:
        return next((f for _, f in candidates if f.name == version), None)
    return max(candidates, key=lambda c: c[0])[1] if candidates else None


_EXACT_VERSION = re.compile(r"^\d+\.\d+\.\d+$")


def _with_meta_pins(root: Path, pinned: dict[str, str]) -> dict[str, str]:
    """A meta-pack (no concepts of its own: a solution or a sample app) whose `packs[]` entries carry an EXACT version pins those versions.
    The workshop otherwise resolves every pack to its newest copy, and a sample app is built against the PROMOTED versions: comments@1.0.2
    (rejected) asks for a role the app never declared, so `app-clinic-suite` could not compose (2026-12-07). Ranges (^1.0) stay unpinned."""
    extra: dict[str, str] = {}
    for pack_id, version in list(pinned.items()):
        folder = find_pack_dir(root, pack_id, version)
        if folder is None:
            continue
        try:
            doc = json.loads((folder / "pack.json").read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        if not isinstance(doc, dict) or doc.get("concepts"):
            continue
        for entry in doc.get("packs") or []:
            if isinstance(entry, dict) and isinstance(entry.get("pack"), str) and _EXACT_VERSION.match(str(entry.get("version") or "")):
                extra.setdefault(entry["pack"], entry["version"])
    return {**extra, **pinned}


def make_pack_finder(root: Path, pinned: dict[str, str] | None = None):
    """pack id -> pack.json path: the workshop's newest version first, then the repo's built-in packs.
    `pinned` ({packId: version}) names the exact version of the pack UNDER TEST: testing alpha@1.0.0 while alpha@1.0.1 exists
    must compose 1.0.0, not the newest (wave 4, 2026-11-29: storage-units@1.0.0 was judged on 1.0.1's text)."""
    builtin = _repo_root() / "NPDevContract" / "packs"
    pinned = _with_meta_pins(root, dict(pinned or {}))

    def find(pack_id: str) -> Path | None:
        folder = find_pack_dir(root, pack_id, pinned.get(pack_id))
        if folder:
            return folder / "pack.json"
        path = builtin / pack_id / "pack.json"
        return path if path.is_file() else None
    return find


# typographic punctuation an authoring AI types by habit (a non-breaking hyphen in "tamper-resistant"): English text with the wrong
# glyph, so the advice is "use the ASCII one", never "translate it". Written as escapes: this file stays ASCII.
_ASCII_FOR = {"‐": "-", "‑": "-", "‒": "-", "–": "-", "—": "-", "―": "-",
              "‘": "'", "’": "'", "“": '"', "”": '"', "…": "...", " ": " "}


def _publish_gate_notes(path: Path, raw: str) -> list[str]:
    """What `npdev pack push` refuses and the ladder's own static rung lets through. Warnings here, so a verdict does not
    change; `npdev pack lint` runs the gate itself and reports them as errors. The gate is not loosened to match."""
    import npdev_pack_push
    import npdev_redact

    notes: list[str] = []
    size = path.stat().st_size
    if size > npdev_pack_push.MAX_PACK_BYTES:
        notes.append(f"pack.json - `pack push` refuses it: {size} bytes, a public part must stay under "
                     f"{npdev_pack_push.MAX_PACK_BYTES} - split it into smaller parts")
    # the ladder reads the text with object-valued keys renamed (_scan_text); the gate reads it as written
    redacted, counts = npdev_redact.redact_text(raw, classes=("secret",))
    if counts and not npdev_redact.redact_text(_scan_text(raw), classes=("secret",))[1]:
        hit = [f"line {number}: {before.strip()[:60]}"
               for number, (before, after) in enumerate(zip(raw.splitlines(), redacted.splitlines()), 1) if before != after]
        notes.append(f"pack.json - `pack push` refuses it: it reads a property name as a key or password "
                     f"({'; '.join(hit[:3])}) - rename that property")
    return notes


def lint_pack(path: Path) -> tuple[list[str], list[str]]:
    """Static checks for mistakes the schema validator cannot see (from the authoring guide's validate_pack.py).
    Returns (errors, warnings), each line written as where - what - how to fix."""
    raw = path.read_bytes().decode("utf-8-sig", "replace")
    doc = json.loads(raw)
    if not isinstance(doc, dict):
        return ["pack.json - it must be one JSON object - start from `npdev pack new`"], []
    errors: list[str] = []
    warnings: list[str] = _publish_gate_notes(path, raw)
    first_at: dict[str, int] = {}
    count: dict[str, int] = {}
    for i, ch in enumerate(raw):
        if ord(ch) > 127:
            first_at.setdefault(ch, i)
            count[ch] = count.get(ch, 0) + 1
    for ch, i in list(first_at.items())[:5]:   # one warning per distinct character, so one repair round fixes them all
        near = ascii(raw[max(0, i - 20):i + 10])
        if ch in _ASCII_FOR:
            advice = (f"typographic punctuation, not another language - replace all {count[ch]} with the plain ASCII "
                      f"{_ASCII_FOR[ch]!r}")
        else:
            advice = "everything in a pack is English - translate it (for example 'correction letter (CC-e)')"
        warnings.append(f"pack.json near {near} - non-ASCII character U+{ord(ch):04X}; {advice}")
    concepts = {c["name"]: c for c in doc.get("concepts", []) if isinstance(c, dict) and "name" in c}
    for c in concepts.values():
        access = c.get("access") or {}
        write = access.get("write", "")
        read = access.get("read", "")
        if not access:
            warnings.append(f"{c['name']}.access - the concept has no access rule of its own, so it relies on the consuming app's "
                            f"roles - add access.read / access.write, or open it on purpose with \"true\"")
        # REG-364: a database cascade deletes (nullify rewrites) child rows WITHOUT their own row rules, so a child's
        # access.delete (or a parentField write rule) only guards a direct delete -- guard the parent or use restrict.
        guard = "access.delete" if access.get("delete") else ("the parentField rule in access.write" if "parentField(" in write else "")
        if guard:
            for fld in c.get("fields", []):
                ref = fld.get("reference") if isinstance(fld, dict) else None
                on_delete = (ref or {}).get("onDelete") if isinstance(ref, dict) else None
                if on_delete in ("cascade", "nullify"):
                    warnings.append(f"{c['name']}.access.delete - {guard} is not consulted when {ref.get('target')} is deleted "
                                    f"(onDelete {on_delete}: the database {'deletes' if on_delete == 'cascade' else 'rewrites'} the "
                                    f"{c['name']} rows) - guard {ref.get('target')} with access.delete, or use onDelete restrict")
        for fld in sorted(set(re.findall(r"&&\s*(\w+)\s*==\s*\$user\.id", write))):
            # a field whose own default IS the caller (`defaultExpression: $user.id`) is filled before the row check: a blank create
            # is accepted. Measured on the real runtime 2026-12-03 (helpdesk Ticket.requesterId: a requester who leaves it blank gets
            # 201 and their own id), so this is not an error; a field with no such default stays one.
            declared = next((f for f in c.get("fields", []) if isinstance(f, dict) and f.get("name") == fld), None)
            if declared and str(declared.get("defaultExpression") or "").strip() == "$user.id":
                continue
            if not re.search(rf"\b{fld}\s*==\s*null", write):
                errors.append(f"{c['name']}.access.write - it requires '{fld} == $user.id' but has no '{fld} == null' alternative: "
                              f"the row check runs BEFORE defaults, so a create that leaves {fld} blank is refused - add "
                              f"\"|| role('x') && {fld} == null\"")
        if re.search(r"&&\s*\w+\s*==\s*(\$user\.id|false|true)", read):
            for child in concepts.values():
                for f in child.get("fields", []):
                    if f.get("type") == "reference" and (f.get("reference") or {}).get("target") == c["name"]:
                        if not re.search(r"&&\s*\w+\s*==", (child.get("access") or {}).get("read", "")):
                            warnings.append(f"{child['name']}.access.read - it points to {c['name']} (row-restricted read) but has no row "
                                            f"restriction itself: anyone who may read {child['name']} sees children of rows they cannot "
                                            f"see - copy the owner/flag onto the child, or say so in metadata.reviewNotes")
        for rollup in c.get("rollups", []):
            if "::" not in str(rollup.get("from", "")):
                errors.append(f"{c['name']}.rollups[{rollup.get('field')}].from - '{rollup.get('from')}' is not pack-qualified: it "
                              f"passes alone and fails on composition - write '{doc.get('pack')}::{rollup.get('from')}'")
        fields = {f["name"]: f for f in c.get("fields", []) if "name" in f}
        for f in c.get("fields", []):
            for name in re.findall(r"[A-Za-z_]\w*", f.get("derivedExpression") or ""):
                if name in fields and not fields[name].get("required") and fields[name].get("type") in ("decimal", "integer"):
                    warnings.append(f"{c['name']}.{f['name']}.derivedExpression - it uses the optional number '{name}': a null makes the "
                                    f"result null or an error - make '{name}' required with default 0, or guard it")
    for sentence in str(doc.get("metadata", {}).get("summary", "")).split(". "):
        if re.search(r"separate|isolated|segregat|immutable|append-only|cannot be (edited|deleted)", sentence, re.I):
            warnings.append(f"metadata.summary - it claims '{sentence[:80]}': make sure the model ENFORCES it (access or invariant); "
                            f"if it is only a convention, say so in the summary")
    return errors, warnings


_ROLE_TOKEN = re.compile(r"role\('([A-Za-z0-9_-]+)'\)")
_BUILTIN_PACKS = ("identity", "workspace", "tracing")   # administrator-only concepts; the label lookup never serves them
_INFERRED_LABEL_FIELDS = ("displayName", "fullName", "name", "title", "label", "description", "email", "code")
_TEMPLATE_PLACEHOLDER = re.compile(r"\{\{?\s*([A-Za-z0-9_]+)\s*\}\}?")   # ReferenceLabelSpec.TEMPLATE_PLACEHOLDER


def _template_fields(ref: dict, target_fields: dict[str, dict]) -> list[str]:
    """The placeholders of the reference's `displayTemplate` that the target declares, in order, once each (ReferenceLabelSpec.templateFields)."""
    template = ref.get("displayTemplate")
    if not isinstance(template, str):
        return []
    return list(dict.fromkeys(n for n in _TEMPLATE_PLACEHOLDER.findall(template) if n in target_fields))


def _restricted_label_fields(names: list[str], target_fields: dict[str, dict]) -> list[str]:
    """Of the label fields, those a label-only reader does not get: `sensitive`, or with a read rule of their own."""
    out = []
    for name in names:
        shown = target_fields.get(name, {})
        if shown.get("sensitive") is True or (isinstance(shown.get("access"), dict) and shown["access"].get("read")):
            out.append(name)
    return out


def _read_roles(concept: dict) -> set[str] | None:
    """The role tokens a concept's access.read names; None = open to every signed-in user (no role named)."""
    access = concept.get("access")
    expr = access.get("read") if isinstance(access, dict) else None
    if not isinstance(expr, str) or not expr.strip():
        return None
    tokens = set(_ROLE_TOKEN.findall(expr))
    if "'ADMIN'" in expr:
        tokens.add("ADMIN")
    return tokens or None


def lint_references(packs_dir: Path, pack_id: str) -> tuple[list[str], list[str], list[str]]:
    """reference-reach: for every reference field of `pack_id` in the composed consumer, how a person who may read the source row
    but NOT the target concept sees it. The platform answers with a label-only lookup (the target's display name, nothing else),
    so such a reference is no longer a defect - but the label must be one the author CHOSE and may expose.
    Returns (errors, warnings, notes); notes are for the log only. Approximation on purpose, like the access lint: a read
    expression is reduced to the role tokens it names, and one that names none counts as open to every signed-in user."""
    packs: dict[str, dict] = {}
    for file in sorted(packs_dir.glob("*/pack.json")):
        try:
            doc = json.loads(file.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        packs[str(doc.get("pack") or file.parent.name)] = doc
    index = {(pid, c["name"]): c for pid, doc in packs.items() for c in doc.get("concepts", []) if isinstance(c, dict) and "name" in c}
    errors: list[str] = []
    warnings: list[str] = []
    notes: list[str] = []
    for concept in (packs.get(pack_id) or {}).get("concepts", []):
        if not isinstance(concept, dict):
            continue
        source_roles = _read_roles(concept)
        for fld in concept.get("fields", []):
            ref = fld.get("reference") if isinstance(fld, dict) else None
            if fld.get("type") != "reference" or not isinstance(ref, dict) or not ref.get("target"):
                continue
            target_pack, _, target_name = str(ref["target"]).rpartition("::")
            target_pack = target_pack or pack_id
            if target_pack in _BUILTIN_PACKS:
                continue
            target = index.get((target_pack, target_name))
            if target is None:
                continue
            where = f"{concept['name']}.{fld['name']}"
            target_fields: dict[str, dict] = {}
            chain, link = [], target
            while isinstance(link, dict) and len(chain) < 8:   # a specialization inherits its parent's fields
                chain.append(link)
                parent_pack, _, parent_name = str(link.get("specializes") or "").rpartition("::")
                link = index.get((parent_pack or target_pack, parent_name)) if link.get("specializes") else None
            for member in reversed(chain):
                target_fields.update({f["name"]: f for f in member.get("fields", []) if isinstance(f, dict) and "name" in f})
            declared = ref.get("displayField")
            if declared and declared not in target_fields:
                errors.append(f"{where}.reference.displayField - '{declared}' is not a field of {target_name} (it has "
                              f"{', '.join(sorted(target_fields)[:8])}): the label would fall back to the raw id - name a real field")
                continue
            display_field = declared or next((n for n in _INFERRED_LABEL_FIELDS if n in target_fields), None)
            template_fields = _template_fields(ref, target_fields)
            # what forms the label (ReferenceLabelSpec.labelFields): the template's placeholders, else the one display field
            label_fields = template_fields or ([display_field] if display_field else [])
            shown_text = ", ".join(f"'{n}'" for n in label_fields) or "'the id'"
            if ref.get("linkWithoutRead") is True:   # REG-372: this one field reopens the write-then-label oracle on purpose
                link_restricted = _restricted_label_fields(label_fields, target_fields)
                if link_restricted:
                    warnings.append(f"{where}.reference.linkWithoutRead - its writers may point at ANY {target_name} of the tenant they cannot "
                                    f"read and then see {shown_text}, of which {', '.join(f'{n!r}' for n in link_restricted)} is sensitive or has its "
                                    f"own read rule: choose plain name fields as displayField / displayTemplate")
                else:
                    notes.append(f"{where} -> {target_pack}::{target_name}: linkWithoutRead - its writers may link a {target_name} they "
                                 f"cannot read and see only {shown_text}")
            target_roles = _read_roles(target)
            missing = (source_roles if source_roles is not None else {"every signed-in user"}) - target_roles if target_roles else set()
            if not missing:
                continue
            who = ", ".join(sorted(missing))
            if not declared and not template_fields:
                warnings.append(f"{where}.reference - roles that read {concept['name']} but not {target_name} ({who}) see only a label, "
                                f"and no displayField is declared: add \"displayField\" so the name they see is the one you chose")
                continue
            restricted = _restricted_label_fields(label_fields, target_fields)
            if restricted:
                warnings.append(f"{where}.reference - roles that read {concept['name']} but not {target_name} ({who}) get no label: "
                                f"{', '.join(f'{n!r}' for n in restricted)} is sensitive or has its own read rule - choose plain name fields, or accept the raw id")
            else:
                notes.append(f"{where} -> {target_pack}::{target_name}: {who} see only {shown_text} (label-only lookup)")
    return errors, warnings, notes


def compose_scratch(pack_id: str, scratch: Path, find) -> tuple[Path, list[str], list[str]]:
    """Build a throwaway consumer model around the pack and every pack it depends on.
    Returns (model.json path, composition order, role tokens). Raises WorkshopError for a missing dependency."""
    order: list[str] = []
    seen: set[str] = set()

    def visit(pid: str) -> None:
        if pid in seen:
            return
        seen.add(pid)
        path = find(pid)
        if path is None:
            raise WorkshopError(f"pack.json packs - the pack '{pid}' is needed (directly or through a dependency) but is neither in the "
                                f"workshop nor built in - deliver it first, or remove the dependency")
        for dep in json.loads(path.read_text(encoding="utf-8")).get("packs", []):
            if isinstance(dep, dict) and "pack" in dep:
                visit(dep["pack"])
        order.append(pid)

    visit(pack_id)
    if scratch.exists():
        shutil.rmtree(scratch)
    (scratch / "packs").mkdir(parents=True)
    roles: set[str] = set()
    caps: set[str] = set()
    named_scopes: list[str] = []      # property scopes a composed pack's properties are settable at
    declared_scopes: set[str] = set()   # ... and the ones a composed pack declares itself
    for pid in order:
        text = find(pid).read_text(encoding="utf-8")
        (scratch / "packs" / pid).mkdir()
        (scratch / "packs" / pid / "pack.json").write_text(text, encoding="utf-8")
        roles |= set(re.findall(r"role\('([A-Za-z0-9_-]+)'\)", text))
        doc_for_scopes = json.loads(text)
        for prop in doc_for_scopes.get("properties") or []:
            for scope in (prop.get("settableAt") or []) if isinstance(prop, dict) else []:
                if isinstance(scope, str) and scope not in named_scopes:
                    named_scopes.append(scope)
        declared_scopes |= {s.get("name") for s in doc_for_scopes.get("propertyScopes") or [] if isinstance(s, dict)}
        requires = json.loads(text).get("requires") or {}
        # an AI-written pack is hostile input: a wrong shape is a sentence for the author, never a crash of the ladder
        # (2026-11-26 bench: a model wrote `requires` as a list and test_pack died with AttributeError)
        if not isinstance(requires, dict):
            raise WorkshopError(f"pack.json requires - must be an object like {{\"roles\": [\"agent\"], \"capabilities\": "
                                f"[\"emailSender\"]}}, not a {type(requires).__name__} - packs this pack depends on go in "
                                f"`packs`, not in `requires`")
        for key in ("roles", "capabilities"):
            if not isinstance(requires.get(key, []), list):
                raise WorkshopError(f"pack.json requires.{key} - must be a list of names, not a {type(requires[key]).__name__}")
        roles |= {r for r in requires.get("roles", []) if isinstance(r, str)}
        caps |= {c for c in requires.get("capabilities", []) if isinstance(c, str)}
    target = json.loads(find(pack_id).read_text(encoding="utf-8"))
    model: dict = {"dslVersion": "3.0.0", "version": "1.0", "namespace": "scratch.packcheck",
                   "packs": [{"$ref": f"packs/{pid}/pack.json", "as": pid} for pid in order]}
    if roles:
        model["provides"] = {"roleBindings": {r: r.upper() for r in sorted(roles)}}
        # default-deny (P0-T3): EVERY composed pack's concepts need a grant, not only the target's, or a dependency's
        # concept (contacts::Address) is reported as unruled -- the consumer's fault, not the pack's.
        grants = {}
        for pid in order:
            for c in json.loads(find(pid).read_text(encoding="utf-8")).get("concepts", []):
                if isinstance(c, dict) and "name" in c:
                    grants[f"{pid}::{c['name']}"] = ["read"]
        model["roles"] = [{"name": r.upper(), "concepts": dict(grants)} for r in sorted(roles)]
    if caps:
        model.setdefault("provides", {})["capabilities"] = sorted(caps)
    # A scope a pack's property is settable at but no composed pack declares is the APPLICATION's to declare (a pack that declared it
    # would add a second, pack-qualified root scope to every app that has its own): the consumer declares it, as the push gate's probe
    # (npdev_relay_pack.probe_model) already does -- tracing@2.0.0 was refused here for `tenant` and passed there (REG-370, 2026-12-03).
    host_scopes = [s for s in named_scopes if s not in declared_scopes and "::" not in s]
    if host_scopes:
        model["propertyScopes"] = [{"name": s} for s in host_scopes]
    if not target.get("concepts"):
        # a data-type / capability-only pack cannot validate alone: one probe concept, one field per domainType
        # (open on purpose: once a dependency brings roles, default-deny asks every concept for a rule, and this one belongs to the harness,
        # not to the pack -- wave 8, 2026-11-30: e-signature and boleto had to drop their pack dependencies to compose)
        model["concepts"] = [{"name": "Probe", "ui": {"label": "Probe"}, "access": {"read": "true", "write": "true"}, "fields": [
            {"name": "id", "type": "uuid", "id": True, "required": True, "ui": {"label": "Id"}}]
            + [{"name": "f" + t["name"], "type": "string", "domainType": t["name"], "ui": {"label": t["name"]}}
               for t in target.get("domainTypes", [])]}]
    path = scratch / "model.json"
    path.write_text(json.dumps(model, indent=1), encoding="utf-8")
    return path, order, sorted(roles)


_OBJECT_PROPERTY = re.compile(r'("(?:[^"\\]|\\.)*")(\s*:\s*)(?=[{\[])')


def _scan_text(text: str) -> str:
    """The text the secret scan reads. A JSON property whose value is an object or array (a field NAMED `accessKey`
    holding its definition) is a name, never a secret assignment: rename it for the scan so the shared redaction rule,
    which matches `...key": <value>`, does not flag the NFe 'accessKey' field. Scalar values are untouched."""
    return _OBJECT_PROPERTY.sub(lambda m: m.group(1)[:-1] + '_obj"' + m.group(2), text)


def _default_validate(cli, model_path: Path, report_path: Path):
    """The Java validator's report, or None when this machine cannot run it (nobody's fault, never a rejection)."""
    try:
        cli.run_validate_semantic(model_path, report_path, quiet=True)
    except (Exception, SystemExit):  # noqa: BLE001
        return None
    try:
        return json.loads(report_path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None


def _default_update(cli, model_path: Path) -> tuple[bool, str]:
    """`npdev pack update --allow-unsigned`: resolves the composed packs and writes npdev.lock next to the model."""
    command = [sys.executable, str(Path(cli.__file__).resolve()), "pack", "update", "--model", str(model_path), "--allow-unsigned"]
    done = subprocess.run(command, capture_output=True, text=True)
    # The refusal lists EVERY schema problem of the composed model (3,100 characters for one real pack), and
    # _update_problems needs the whole document, so keep a generous tail rather than the last 1,500 characters.
    return done.returncode == 0, (done.stdout + done.stderr)[-400000:]


def _with_shape_hint(line: str) -> str:
    """A schema message says WHAT is wrong, rarely HOW the pack's author writes it. The bench (2026-11-26) showed a
    model putting `"type": "string"` beside `enumValues` and a `schemaRef` beside an inline `properties` in a capability
    operation, then reading "must be the constant value 'enum'" and "must be valid to one and only one schema" twice
    without fixing either. These two shapes get one sentence of how-to-fix; everything else passes through unchanged."""
    if "must be the constant value 'enum'" in line and "enumValues" not in line:
        return line + " - a property with enumValues is written {\"type\": \"enum\", \"enumValues\": [\"A\", \"B\"]}, never \"type\": \"string\""
    if "property 'enum' is not defined" in line and "enumValues" not in line:
        return line + " - write \"enumValues\" (not \"enum\") together with \"type\": \"enum\""
    if re.search(r"invariants\[\d+\] - property '(unique|uniqueFields|fields|on)' is not defined", line):
        return line + (" - an invariant states a RULE as {\"name\", \"type\", \"expr\", \"message\"}; uniqueness is not an invariant: "
                       "write \"unique\": true on the field, or an index {\"name\": ..., \"fields\": [...], \"unique\": true} in the concept's \"indexes\"")
    if re.search(r"\$\.packs\[\d+\] - property '(concepts|roles|capabilities|domainTypes|packsEntry)' is not defined", line):
        return line + (" - an entry of `packs` is ONLY {\"pack\": \"<id>\", \"version\": \"^2.0\"}: copy the `packsEntry` object of requiredPacks, "
                       "not the whole requiredPacks item")
    if "must be valid to one and only one schema" in line and re.search(r"\.(input|output) - ", line):
        return line + (" - an operation's input/output is EITHER {\"schemaRef\": \"<name>\"} or {\"conceptRef\": \"<Concept>\"} OR an inline "
                       "{\"type\": \"object\", \"properties\": {...}}, never a mix of the two")
    missing = re.search(r"reference target not found: ([a-z][a-z0-9-]*)::(\w+)", line)
    if missing:
        # 2026-11-27 bench (payments): a model pointed `reference` at pix-key::PixKey, a DOMAIN TYPE; told only "point the
        # reference at an existing concept" it put the pack id in `requires` and, a round later, dropped the type. The
        # message cannot know which it is, so the sentence names both readings.
        pack_id, name = missing.groups()
        own = re.search(r"Concept ([a-z][a-z0-9-]*)::\w+", line)
        if own and own.group(1) != pack_id and own.group(1).replace("-", "") == pack_id.replace("-", ""):
            # 2026-11-27 bench (consent-lgpd): the model qualified its OWN concept with the pack id minus the hyphen
            return line + (f" - the pack id is spelled '{own.group(1)}', hyphen included: write the target "
                           f"'{own.group(1)}::{name}'")
        return line + (f" - if '{name}' is a domain type of the pack '{pack_id}' (requiredPacks[].domainTypes), it is not a concept: remove "
                       f"`reference` and write the field {{\"type\": \"string\", \"domainType\": \"{pack_id}::{name}\"}}; if it is a concept, "
                       f"the name after '::' must be spelled exactly as in that pack's `concepts`. A dependency is declared only in `packs`, never in `requires`")
    return line


_MODEL_SCHEMA = Path(__file__).resolve().parent.parent / "NPDevContract" / "schemas" / "model.schema.json"


def _concept_key_errors(pack) -> list[str]:
    """A key the concept schema does not know (`queries` written INSIDE a concept, 2026-11-26 bench, leads) makes the
    model validator answer "must be valid to one and only one schema" plus twelve lines about the OTHER branch of the
    concept's one-of -- true, and no help: the author cannot tell which key is the culprit. The concept's allowed keys
    are read from model.schema.json (never copied here); a key that is a top-level array of the model is told where it
    belongs. Returns [] when the schema is not on this machine or the pack has no concepts to look at."""
    if not isinstance(pack, dict) or not isinstance(pack.get("concepts"), list) or not _MODEL_SCHEMA.is_file():
        return []
    try:
        schema = json.loads(_MODEL_SCHEMA.read_text(encoding="utf-8"))
        allowed = set(schema["$defs"]["concept"]["properties"])
        top_level = set(schema["properties"])
    except (OSError, ValueError, KeyError, TypeError):
        return []
    lines: list[str] = []
    for index, concept in enumerate(pack["concepts"]):
        if not isinstance(concept, dict) or "$ref" in concept:
            continue
        for key in concept:
            if key in allowed:
                continue
            where = f"pack.json concepts[{index}] ({concept.get('name', '?')}) {key}"
            if key in top_level:
                lines.append(f'{where} - "{key}" is not written inside a concept: it is a top-level array of the pack. '
                             f'Move it to the pack\'s own "{key}": [...] and name the concept in each entry ("concept": "{concept.get("name", "<Name>")}")')
            else:
                lines.append(f"{where} - not a concept key; a concept holds only: {', '.join(sorted(allowed))}")
    return lines


_NOT_CONTENT = {"$schema", "dslVersion", "pack", "version", "namespace", "description", "category", "author", "metadata", "packs",
                "schemaVersion", "provides", "modules", "agentAccess", "externalAi"}
_ITEM_NOISE = re.compile(r"^\$\.(\w+)\[\d+\] - (required property '\$ref' not found|must be valid to one and only one schema, but 0 are valid"
                         r"|property '[^']+' is not defined in the schema)")


def _is_item_noise(line: str, explained: set[str]) -> bool:
    """One-of noise, but ONLY for an array the mini validator really explained (`explained` = the keys of its lines): a
    `packs[]` line with its packsEntry hint, or an array it does not read, is a real error and must survive."""
    found = _ITEM_NOISE.match(line)
    return bool(found) and found.group(1) in explained


def _content_shape_errors(pack) -> list[str]:
    """What is REALLY wrong inside the pack's content arrays, one `where - what` line each, read with the mini validator.
    The Java validator reports an item that fails a one-of (every `concepts[]`/`screens[]` item is `$ref` OR inline) as
    "must be valid to one and only one schema, but 0 are valid" followed by one line per property of the BRANCH THE
    AUTHOR DID NOT MEAN (twelve lines for a concept whose only fault was a `queries` key, 2026-11-26 bench). The mini
    validator follows if/then/else, so it names the branch the author wrote. Paths are the PACK's own (pack.json
    `screens[0]...`), not the composed model's, which shift when other packs are composed. [] when it cannot tell."""
    if not isinstance(pack, dict) or not _MODEL_SCHEMA.is_file():
        return []
    try:
        import npdev_jsonschema
        schema = json.loads(_MODEL_SCHEMA.read_text(encoding="utf-8"))
        lines: list[str] = []
        for key, sub in schema["properties"].items():
            if key in _NOT_CONTENT or key not in pack or not isinstance(sub, dict):
                continue
            wrapper = {"$defs": schema.get("$defs", {}), **sub}
            for item in npdev_jsonschema.validate(wrapper, pack[key]):
                parts = [part for part in (item.get("path") or "/").split("/") if part]
                where = "".join(f"[{part}]" if part.isdigit() else f".{part}" for part in parts)
                allowed = item.get("allowedValues")
                hint = f" (allowed: {', '.join(map(str, allowed[:24]))})" if isinstance(allowed, list) and allowed else ""
                lines.append(f"pack.json {key}{where} - {item.get('message')}{hint}")
        return lines[:12]
    except Exception:  # noqa: BLE001 -- a diagnosis is a help; whatever goes wrong, the validator's own lines are still shown
        return []


def _explain_one_of(pack, lines: list[str]) -> list[str]:
    """The validator's lines, with the one-of noise replaced by the real reason when the mini validator can name it."""
    if not any("one and only one schema, but 0 are valid" in line for line in lines):
        return lines
    real = _content_shape_errors(pack)
    if not real:
        return lines
    explained = {found.group(1) for line in real if (found := re.match(r"pack\.json (\w+)", line))}
    return real + [line for line in lines if not _is_item_noise(line, explained)]


def _update_problems(output: str) -> list[str]:
    """Why `npdev pack update` refused a composition, one `where - what - how to fix` line each (the shape of every
    other feedback line). The CLI answers with a JSON document whose `error` lists the schema problems as
    ` - <path>: <path>: <message> Suggested fix: <fix>` lines. The workshop used to keep only the LAST line of the
    text, which is the closing brace, so the authoring AI was told "the dependencies could not be resolved together"
    and nothing else (REG-361). Returns [] when the output is not that document, so the caller can fall back."""
    text = (output or "").strip()
    start = text.find("{")
    error = ""
    if start >= 0:
        try:
            doc = json.loads(text[start:])
            error = str(doc.get("error") or "") if isinstance(doc, dict) else ""
        except ValueError:
            error = ""
    if not error and "Suggested fix:" in text:
        # the document does not parse (cut at the front by a size limit: a four-pack composition refused with 20,000+
        # characters, tasks 2026-11-26, answered "could not be resolved together - }"): the problems are still there as
        # ` - <path>: <path>: <message> Suggested fix: <fix>` after JSON-escaped newlines, so read them from the raw text
        error = text.replace("\\r\\n", "\n").replace("\\n", "\n")
        error = re.sub(r'\\(["\\/])', r"\1", error)   # the other JSON escapes still in the raw text: \" \\ \/
    problems: list[str] = []
    for raw in re.split(r"\r?\n", error):
        raw = raw.strip()
        if not raw.startswith("- "):
            continue
        body = raw[2:].strip()
        m = re.match(r"^(\S+): \1: (.*?)(?: Suggested fix: (.*))?$", body)
        line = " - ".join(part.strip() for part in m.groups() if part and part.strip()) if m else body
        line = _with_shape_hint(line)
        if line and line not in problems:
            problems.append(line)
    if not problems and error.strip():
        # a one-sentence refusal (a version constraint the composition cannot meet, 2026-11-26 bench) is not a list of
        # schema problems: hand it over as it is, minus the scratch model's absolute path, never the old "}" sentence
        sentence = re.sub(r"^\S*model\.json\s+", "", error.strip().splitlines()[0])
        problems.append(f"pack.json packs - {sentence}")
    return problems[:20]


def _diagnostic_lines(report: dict, severity: str = "error") -> list[str]:
    lines: list[str] = []
    for item in report.get("diagnostics") or []:
        if item.get("severity", "error") != severity:
            continue
        parts = [str(item.get("path") or ""), str(item.get("message") or ""), str(item.get("hint") or item.get("suggestedFix") or "")]
        line = _with_shape_hint(" - ".join(p.strip() for p in parts if p.strip()))
        if line and line not in lines:
            lines.append(line)
    return lines


def _step(steps: list, name: str, started: float, result: str, detail: str = "", evidence: str | None = None) -> None:
    entry = {"step": name, "result": result, "seconds": round(time.monotonic() - started, 2)}
    if detail:
        entry["detail"] = detail[:500]
    if evidence:
        entry["evidence"] = evidence
    steps.append(entry)


def _bake_model_map(run: Path, consumer: dict, pack_id: str, steps: list) -> None:
    """The pack's model map (npdev model-map bake) from the consumer the run just generated, into <run>/model-map/.

    Evidence only, never a verdict: a consumer generated by an older generator (no model-graph.json) records nothing, and a
    bake that fails records a skipped step with the reason. The run's result is never changed here."""
    app = Path(consumer["outputRoot"]) / "App"
    graph = app / "npdev-generated" / "src" / "main" / "resources" / "npdev" / "model-graph.json"
    if not graph.is_file():
        return
    started = time.monotonic()
    try:
        import npdev_model_map
        result = npdev_model_map.bake(app, run / "model-map" / "model-map.html", pack=pack_id)
        # the graph itself (tens of KB) travels with the evidence: the public pack pages draw it with ONE shared viewer
        # instead of carrying a 1.7 MB page per pack (REG-370)
        import npdev_pack_evidence
        shutil.copy2(graph, run / "model-map" / npdev_pack_evidence.GRAPH_FILE)
        _step(steps, "model-map", started, "pass", f"{result['concepts']} concept(s) drawn", "model-map/model-map.html")
    except Exception as exc:  # noqa: BLE001 -- evidence must never break a test run
        _step(steps, "model-map", started, "skipped", f"the model map could not be baked: {exc}")


class BootUnavailable(Exception):
    """The consumer cannot be booted here (not built, no time budget, port/Java trouble): rung 4 is skipped, not failed."""


def merge_probe_users(docs: dict[str, dict]) -> tuple[list[dict], str]:
    """The union of every probe file's identities. Returns (users, conflict text or '')."""
    merged: dict[str, dict] = {}
    for doc in docs.values():
        for user in doc["users"]:
            known = merged.get(user["name"])
            if known is not None and known.get("role") != user.get("role"):
                return [], f"identity '{user['name']}' has the role {known.get('role')!r} in one probe file and {user.get('role')!r} in another"
            merged[user["name"]] = user
    return list(merged.values()), ""


def _free_port() -> int:
    import socket
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def _consumer_roles(order: list[str], find, role_names: set[str]) -> list[dict]:
    """Every role the probes use (and every role token the packs name) gets full coarse grants on every composed
    concept: the PACK's own access rules are what the probes then test, so the consumer must not be the gate."""
    grants: dict[str, list[str]] = {}
    for pid in order:
        for concept in json.loads(find(pid).read_text(encoding="utf-8")).get("concepts", []):
            if isinstance(concept, dict) and "name" in concept:
                grants[f"{pid}::{concept['name']}"] = ["read", "create", "update", "delete"]
    return [{"name": name, "concepts": dict(grants)} for name in sorted(role_names)]


def assemble_consumer(cli, run: Path, pack_id: str, order: list[str], find, users: list[dict], example_text: str | None,
                      update=None, version: str | None = None) -> dict:
    """Write run/consumer/definition/ in the AppGen app layout (config.json, model.json, db.definition.json, packs/) --
    the folder `scripts/appgen/Build-NpdevApp.ps1 -AppFolder run/consumer` reads. The model is the pack's own
    example-model.json when it sent one, else the composed scratch model with roles for the probe identities.
    Returns {folder, definition, name, port, outputRoot, packs}."""
    folder = run / "consumer"
    definition = folder / "definition"
    if definition.exists():
        shutil.rmtree(definition)
    shutil.copytree(run / "compose" / "packs", definition / "packs")
    if example_text is not None:
        model = json.loads(example_text)
    else:
        model = json.loads((run / "compose" / "model.json").read_text(encoding="utf-8"))
        role_names = {u["role"] for u in users if u.get("role")} | {r["name"] for r in model.get("roles", [])}
        if role_names:
            model["roles"] = _consumer_roles(order, find, role_names)
    (definition / "model.json").write_text(json.dumps(model, indent=1), encoding="utf-8")
    if len(order) > 1:
        # a pack graph with transitive dependencies needs its own npdev.lock beside THIS model (the generator refuses
        # it otherwise); the lock written for the scratch model in rung 2 belongs to another file.
        ok, text = (update or (lambda path: _default_update(cli, path)))(definition / "model.json")
        if not ok:
            tail = text.strip().splitlines()[-1][:200] if text.strip() else "no reason given"
            raise BootUnavailable(f"npdev pack update could not lock the consumer's packs: {tail}")
    # one consumer per pack VERSION: two versions of one id tested in a row (or side by side) must not share a folder, an
    # H2 file or a port (wave 4, 2026-11-29)
    name = f"packprobe-{pack_id}" + (f"-{version.replace('.', '-')}" if version else "")
    port = _free_port()
    # A sample or solution app (app-*) is browsed again later; any other probe app is rebuilt by its next test.
    out = _build_root(cli) / ("generated-finalapps" if pack_id.startswith("app-") else "Throwaway") / name
    # Regeneration spares `data`, `logs` and `secrets` (the generated-app filesystem contract), so the H2 file of the
    # PREVIOUS test of this pack survived and the next boot was refused ("destructive change(s) requiring an explicit
    # acknowledgment", leads 2026-11-26: contacts_v1 -> contacts_v2). This consumer is a throwaway the workshop owns
    # (its name is packprobe-<pack>-<version>): its data starts empty on every run, as the config's own note promises.
    try:
        shutil.rmtree(out / "App" / "data")
    except FileNotFoundError:
        pass
    except OSError as exc:   # on Windows: the H2 file is still held by a java process of an earlier test of this pack
        raise BootUnavailable(f"the consumer's data folder of the previous test could not be removed ({exc}); a java process of "
                              f"an earlier test of this pack is probably still running -- stop it (App/_ops/Stop-App.ps1) and test again") from exc
    posix = lambda p: str(p).replace("\\", "/")  # noqa: E731 -- the generator reads forward-slash paths on every OS
    config = {
        "configVersion": "1.0",
        "scenario": {"name": name, "description": f"Throwaway consumer for the probes of the workshop pack {pack_id}.",
                     "outputRoot": posix(out)},
        "generator": {"failIfModelMissing": True, "failIfConfigMissing": True, "cleanOutputBeforeGenerate": True,
                      "emitPluginAssets": True, "emitRuntimeAssets": True, "emitUiAssets": True},
        "bootstrap": {"root": posix(_repo_root() / "NPDevRuntimeHost"), "mergeStrategy": "clean-copy"},
        "artifact": {"root": posix(out / "ArtifactNP"), "generatedFolderName": "npdev-generated",
                     "libsFolderName": "libs", "metaFolderName": "npdev-meta"},
        "finalExec": {"root": posix(out / "App"), "deleteBeforeMount": True},
        "database": {"provider": "h2-local", "database": f"npdev_{name.replace('-', '_')}", "resetMode": "reset"},
        "runtime": {"springProfile": "dev,trial", "serverPort": port, "javaArgs": [], "gradleTask": "bootRun"},
        "trialDefaults": {"apiKey": "dev-key", "recommendedProfiles": "dev,trial", "runtimeUrl": f"http://127.0.0.1:{port}/",
                          "databaseMode": "h2-local", "notes": ["workshop probe consumer; wiped on every run"]},
    }
    (definition / "config.json").write_text(json.dumps(config, indent=2), encoding="utf-8")
    (definition / "db.definition.json").write_text(json.dumps({
        "database": {"engine": "H2Local", "databaseName": config["database"]["database"], "username": "sa", "password": "",
                     "createInternalTables": True, "createBusinessTables": True},
        "schemaLifecycle": {"strategy": "KeepExistingIfCompatible", "allowDestructiveRecreate": False,
                            "destructiveRecreateConfirmation": "", "scope": "NpdevOwnedTablesOnly"}}, indent=2), encoding="utf-8")
    return {"folder": folder, "definition": definition, "name": name, "port": port, "outputRoot": out, "packs": len(order)}


def _consumer_invocations(consumer: dict) -> list[dict]:
    """`catalogs.invocations` of the generated consumer's compiled-metadata.json (the exact REST path of every concept)."""
    path = Path(consumer["outputRoot"]) / "App" / "npdev-generated" / "src" / "main" / "resources" / "npdev" / "compiled-metadata.json"
    try:
        return json.loads(path.read_text(encoding="utf-8")).get("catalogs", {}).get("invocations", [])
    except (OSError, ValueError):
        return []


BOOT_BUDGET_SECONDS = 300  # owner rule (2026-11-14): nothing runs longer than 5 minutes; over budget = skipped, never rejected
# Owner decision 2026-12-16: a META-pack consumer (a sample app or a solution, 8 or more packs composed) is allowed 900 s for generate +
# build + start combined. farm-management took ~3.4 min to GENERATE alone and pet-care-network / small-business-erp never reached the
# build inside 300 s, so those apps could not be probed, populated or seeded at all. A single pack stays on the 5-minute rule.
BOOT_BUDGET_META_SECONDS = 900
META_BOOT_MIN_PACKS = 8


def boot_budget_seconds(consumer: dict) -> int:
    """The combined generate + build + start budget of this consumer: 900 s from META_BOOT_MIN_PACKS composed packs, else 300 s."""
    return BOOT_BUDGET_META_SECONDS if int(consumer.get("packs") or 1) >= META_BOOT_MIN_PACKS else BOOT_BUDGET_SECONDS


def _kill_tree(proc: subprocess.Popen) -> None:
    if os.name == "nt":
        subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"], capture_output=True)
    else:
        proc.kill()


def _run_script(script: Path, args: list[str], log: Path, deadline: float, label: str, budget: int = BOOT_BUDGET_SECONDS) -> None:
    """Run one PowerShell script, log to a file, and stop at the shared deadline. Any trouble = BootUnavailable
    (the model passed the validator, so a generator/build/boot failure is not proof that the PACK is wrong)."""
    remaining = deadline - time.monotonic()
    if remaining <= 5:
        raise BootUnavailable(f"the {budget} s budget ran out before '{label}' could start")
    log.parent.mkdir(parents=True, exist_ok=True)
    with log.open("wb") as handle:
        proc = subprocess.Popen(["pwsh", "-NoProfile", "-File", str(script), *args], stdout=handle, stderr=subprocess.STDOUT)
        try:
            code = proc.wait(timeout=remaining)
        except subprocess.TimeoutExpired:
            _kill_tree(proc)
            raise BootUnavailable(f"'{label}' did not finish inside the {budget} s budget (log: {log})")
        except FileNotFoundError:
            raise BootUnavailable("pwsh is not available on this machine")
    if code != 0:
        raise BootUnavailable(f"'{label}' failed with exit code {code} (log: {log})")


def default_boot(cli, consumer: dict, env: dict):
    """Generate, build and start the consumer, all inside boot_budget_seconds(consumer). Returns (base_url, stop) or raises
    BootUnavailable. The probe keys go into App/secrets/api-key.env (which the generated Start-App.ps1 loads and the
    regeneration spares) after generation and before the start."""
    budget = boot_budget_seconds(consumer)
    deadline = time.monotonic() + budget
    logs = consumer["folder"] / "logs"
    out: Path = consumer["outputRoot"]
    # -BuildRoot: the script takes only the app's NAME from the config and ignores scenario.outputRoot, so without it
    # a plain pack's probe app landed in generated-finalapps while this function looked for it in Throwaway.
    _run_script(_repo_root() / "scripts" / "appgen" / "Build-NpdevApp.ps1",
                ["-AppFolder", str(consumer["folder"]), "-BuildRoot", str(out.parent)],
                logs / "generate.log", deadline, "generate", budget)
    ops = out / "App" / "_ops"
    if not ops.is_dir():
        raise BootUnavailable(f"generation finished but {ops} does not exist (log: {logs / 'generate.log'})")
    _run_script(ops / "Build-App.ps1", [], logs / "build.log", deadline, "build", budget)
    secrets = out / "App" / "secrets"
    secrets.mkdir(parents=True, exist_ok=True)
    (secrets / "api-key.env").write_text("".join(f"{name}={value}\n" for name, value in env.items()), encoding="utf-8")

    def stop() -> None:
        try:
            subprocess.run(["pwsh", "-NoProfile", "-File", str(ops / "Stop-App.ps1")], capture_output=True, timeout=60)
        except (OSError, subprocess.TimeoutExpired):
            pass

    try:
        _run_script(ops / "Start-App.ps1", [], logs / "start.log", deadline, "start", budget)
    except BootUnavailable:
        stop()
        raise
    return f"http://127.0.0.1:{consumer['port']}", stop


def _default_exposure(base_url: str, app_dir: Path, users: list[dict], keys: dict[str, str]) -> dict:
    """Rung 4b: scripts/quality/exposure_matrix.py against the booted probe consumer, every probe identity authenticating with its
    static X-Api-Key. Returns {"routes", "matrix", "violations", "warnings"} or {"skipped": reason}. A role that reads what it has no
    business reading is a violation (a system concept readable by anyone, a typed system route that answers); a non-admin reading a
    concept whose NAME merely looks sensitive is a warning, because a pack may legitimately own a `Session` or `Token` concept."""
    import importlib.util
    path = _repo_root() / "scripts" / "quality" / "exposure_matrix.py"
    if not path.is_file():
        return {"skipped": f"{path} is not in this install"}
    spec = importlib.util.spec_from_file_location("npdev_exposure_matrix", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    routes, system_routes, typed_routes = module.discover(app_dir)
    if not routes:
        return {"skipped": f"the generated app has no /api/concepts/<route> to read under {app_dir / 'npdev-generated'}"}
    tokens = {u["name"]: module.ApiKey(keys[u["name"]]) for u in users}
    admins = {u["name"] for u in users if str(u.get("role", "")).upper() == "ADMIN"}
    matrix, violations, warnings = module.scan(base_url, routes, system_routes, typed_routes, list(tokens), tokens, admins, {},
                                               heuristic="warning",
                                               declared_concepts=module.declared_record_concepts(app_dir))
    return {"routes": len(routes), "matrix": matrix, "violations": violations, "warnings": warnings}


def _run_populate(populator, demo: dict, run: Path, base_url: str, keys: dict[str, str]) -> dict:
    try:
        return populator(demo, run, base_url, keys)
    except Exception as exc:   # same rule as the matrix: a broken loader is a skipped rung, never a crash after the app already ran
        return {"result": "skipped", "detail": f"the demo could not be loaded: {type(exc).__name__}: {exc}", "feedback": [], "evidence": None}


def _run_draft(run: Path, pack: dict, probe_docs: list[dict], base_url: str, reader_key: str, fetch=None) -> str:
    """No demo/ yet: save the booted app's /v3/api-docs and write a DRAFT demo/ next to it (run/populate/). Never raises, never touches the pack."""
    try:
        import npdev_pack_demo_draft
        import npdev_pack_populate
        raw = (fetch or npdev_pack_populate.default_fetch)(base_url, reader_key)
        out = run / "populate"
        out.mkdir(parents=True, exist_ok=True)
        (out / "api-docs.json").write_bytes(raw)
        result = npdev_pack_demo_draft.write(out / "demo-draft", pack, probe_docs, json.loads(raw),
                                             npdev_pack_demo_draft.load_dependency_docs(run, pack.get("pack", "")))
        return (f"a draft demo/ for the author is in populate/demo-draft/: {len(result['identities']['identities'])} identities, "
                f"{result['yaml'].count('path: ')} table(s)")
    except Exception as exc:   # a draft is a courtesy: whatever breaks here must not touch the verdict
        return f"no draft demo/ could be written ({type(exc).__name__}: {exc})"


def _run_exposure(matrix, base_url: str, app_dir: Path, users: list[dict], keys: dict[str, str]) -> dict:
    try:
        return matrix(base_url, app_dir, users, keys)
    except Exception as exc:   # a broken tool must show in the verdict as a skipped rung, never crash the ladder after the app already ran
        return {"skipped": f"the matrix could not run: {type(exc).__name__}: {exc}"}


def test_pack(cli, root: Path, pack_id: str, version: str | None = None, *, stamp: str | None = None,
              validate=None, update=None, boot=None, probe_call=None, screens: bool = False, shoot=None,
              derive_probes: bool = True, exposure=None, populate: bool = False, populator=None) -> dict:
    """Run the ladder for one pack. Writes runs/<pack>@<version>/<stamp>/ and returns the verdict dict.
    `validate(model_path, report_path) -> report|None`, `update(model_path) -> (ok, text)` and
    `boot(cli, consumer, env) -> (base_url, stop)` (or raise BootUnavailable) are injectable for tests;
    `probe_call(key, method, path, body) -> (status, payload)` replaces the HTTP client in tests.
    `screens=True` adds rung 5 (screenshots per identity); `shoot(base_url, out_dir, users, keys)` replaces the browser in tests.
    `exposure(base_url, app_dir, users, keys) -> {"routes","matrix","violations","warnings"} | {"skipped": why}` replaces the exposure matrix.
    `derive_probes=False` keeps the old rule that a pack with no probes/*.json cannot reach rung 4 (default: derive them).
    `populate=True` (opt-in, like `screens`) adds the rung between probed and browsed: the pack's demo/ is loaded into the booted
    app by Mockuper (npdev_pack_populate); a pack with no demo/ skips it. `populator(demo, run, base_url, keys) -> {"result", "detail",
    "feedback", "evidence"}` replaces the Mockuper run in tests."""
    folder = find_pack_dir(root, pack_id, version)
    if folder is None:
        raise WorkshopError(f"{pack_id}{'@' + version if version else ''} is not in the workshop ({root}); ingest it first")
    version = folder.name
    stamp = stamp or datetime.now(timezone.utc).strftime("%Y%m%d-%H%M%S")
    run = root / "runs" / f"{pack_id}@{version}" / stamp
    run.mkdir(parents=True, exist_ok=True)
    validate = validate or (lambda model, report: _default_validate(cli, model, report))
    update = update or (lambda model: _default_update(cli, model))
    pack_path = folder / "pack.json"
    text = pack_path.read_text(encoding="utf-8")
    steps: list[dict] = []
    feedback: list[str] = []

    def finish(final: str) -> dict:
        verdict = {"schemaVersion": "npdev-pack-verdict.v1", "pack": pack_id, "version": version, "status": final, "steps": steps}
        if feedback:
            verdict["feedbackForAi"] = feedback
        _validate("verdict", verdict, "the verdict")
        (run / "verdict.json").write_text(json.dumps(verdict, indent=2) + "\n", encoding="utf-8")
        verdict["_run"] = str(run)
        return verdict

    # rung 1: valid -- pack.schema.json + the relay's static checks (id, secrets, NPDev-owned fields, bindings)
    started = time.monotonic()
    import npdev_relay_pack
    try:
        pack = json.loads(text)
    except ValueError as exc:
        _step(steps, "static", started, "fail", f"pack.json is not valid JSON ({exc})")
        feedback.append("pack.json - it is not valid JSON - fix the syntax and resend the whole file")
        return finish("rejected")
    lines = npdev_relay_pack.static_errors(pack, pack_id, _scan_text(text))
    lines.extend(line for line in _concept_key_errors(pack) if line not in lines)
    handoff_path = folder / "handoff.json"
    if handoff_path.is_file():
        handoff = json.loads(handoff_path.read_text(encoding="utf-8"))
        unanswered = [c["id"] for c in handoff.get("checklist", []) if c.get("answer") == "no"]
        if unanswered:
            lines.append(f"handoff.json checklist - answered 'no' for {', '.join(unanswered)} - fix the pack until the answer is yes")
    import npdev_pack_populate
    lines.extend(npdev_pack_populate.static_problems(folder))   # a demo/ that cannot work is a delivery defect, whether or not --populate runs it
    (run / "static.txt").write_text("\n".join(lines) + ("\n" if lines else ""), encoding="utf-8")
    if lines:
        _step(steps, "static", started, "fail", f"{len(lines)} problem(s)", "static.txt")
        feedback.extend(lines)
        return finish("rejected")
    _step(steps, "static", started, "pass")
    status = "valid"

    # rung 2: composes -- the pack and its dependencies in a throwaway consumer, validated by the model validator
    started = time.monotonic()
    try:
        model_path, order, roles = compose_scratch(pack_id, run / "compose", make_pack_finder(root, {pack_id: version}))
    except WorkshopError as exc:
        (run / "compose.txt").write_text(str(exc) + "\n", encoding="utf-8")
        _step(steps, "compose", started, "fail", str(exc), "compose.txt")
        feedback.append(str(exc))
        return finish("rejected")
    log = [f"composed: {order}", f"role tokens: {roles}"]
    if len(order) > 1:
        ok, output = update(model_path)
        log.append("pack update: " + ("ok" if ok else output))
        if not ok:
            (run / "compose.txt").write_text("\n".join(log) + "\n", encoding="utf-8")
            _step(steps, "compose", started, "fail", "npdev pack update refused the composition", "compose.txt")
            problems = _explain_one_of(pack, _update_problems(output))
            if problems:
                feedback.extend(problems)
            else:
                tail = output.strip().splitlines()[-1][:300] if output.strip() else ""
                feedback.append("pack.json packs - the dependencies could not be resolved together" + (f" - {tail}" if tail else ""))
            return finish("rejected")
    report = validate(model_path, run / "validate.json")
    if report is None:
        log.append("the model validator is not available on this machine; nothing was decided")
        (run / "compose.txt").write_text("\n".join(log) + "\n", encoding="utf-8")
        _step(steps, "compose", started, "skipped", "the model validator cannot run on this machine (no Java/jar/Gradle)", "compose.txt")
        return finish(status)
    errors = _explain_one_of(pack, _diagnostic_lines(report))
    warns = _diagnostic_lines(report, "warning")
    (run / "validate.txt").write_text("\n".join([f"status: {report.get('status')}"] + [f"error: {e}" for e in errors]
                                                + [f"warning: {w}" for w in warns]) + "\n", encoding="utf-8")
    (run / "compose.txt").write_text("\n".join(log) + "\n", encoding="utf-8")
    if report.get("status") == "failed" or errors:
        _step(steps, "compose", started, "fail", f"{len(errors)} validator error(s)", "validate.txt")
        feedback.extend(errors[:20] or ["an application importing this pack does not validate"])
        # the lint often names the exact fix for what the validator only reports as 'unknown concept'
        feedback.extend(line for line in lint_pack(pack_path)[0] if line not in feedback)
        return finish("rejected")
    _step(steps, "compose", started, "pass", f"with {', '.join(o for o in order if o != pack_id) or 'no dependencies'}")
    status = "composes"

    # rung 3: secure -- the access lint (errors fail; warnings are reported, never silently dropped)
    started = time.monotonic()
    lint_errors, lint_warnings = lint_pack(pack_path)
    reach_errors, reach_warnings, reach_notes = lint_references(run / "compose" / "packs", pack_id)   # reference-reach
    lint_errors += reach_errors
    lint_warnings += reach_warnings
    (run / "access-lint.txt").write_text("\n".join([f"error: {e}" for e in lint_errors] + [f"warning: {w}" for w in lint_warnings]
                                                   + [f"note: {n}" for n in reach_notes]) + "\n", encoding="utf-8")
    if lint_errors:
        _step(steps, "access-lint", started, "fail", f"{len(lint_errors)} error(s), {len(lint_warnings)} warning(s)", "access-lint.txt")
        feedback.extend(lint_errors)
        return finish("rejected")
    _step(steps, "access-lint", started, "pass", f"{len(lint_warnings)} warning(s)" if lint_warnings else "")
    status = "secure"
    feedback.extend(f"(warning) {w}" for w in lint_warnings)

    # rung 4: probed -- the pack's declarative probes run against a booted consumer. Anything that stops the rung
    # from being CLIMBED (no probes, no boot on this machine) is recorded as skipped, never as a rejection.
    # rung 5 (opt-in, `screens=True`): while that same consumer is up, one screenshot pass per identity (npdev_pack_screens).
    started = time.monotonic()
    import npdev_pack_probe
    probe_files = sorted((folder / "probes").glob("*.json"))
    # A SOLUTION (a meta-pack of packs, no concept of its own) has no probes and no demo/: its members carry both. With --populate its
    # members' demos are replayed against the app that holds them all (npdev_pack_solution_demo); the rung needs no probe to climb.
    solution_demo, solution_note = None, ""
    if populate:
        import npdev_pack_solution_demo
        try:
            solution_demo = npdev_pack_solution_demo.load_solution_demo(folder, make_pack_finder(root, {pack_id: version}))
        except npdev_pack_solution_demo.SolutionDemoUnavailable as exc:
            solution_note = f"the solution's members cannot be replayed: {exc}"
    # A pack that delivered no probes gets the ones its own declarations imply (npdev_pack_probe_derive), so 'probed'
    # no longer depends on the authoring AI writing them. They are never mixed with AI-written probes.
    derived_docs: dict[str, dict] = {}
    derived_skipped: list[str] = []
    if not probe_files and derive_probes:
        import npdev_pack_probe_derive
        finder = make_pack_finder(root, {pack_id: version})
        composed = {pid: json.loads(finder(pid).read_text(encoding="utf-8")) for pid in order}
        derived_docs, derived_skipped = npdev_pack_probe_derive.derive(pack_id, composed[pack_id], composed)
    if not probe_files and not derived_docs and not screens and solution_demo is None:
        _step(steps, "behavior-probes", started, "skipped",
              "the pack delivered no probes/*.json and none could be derived from its declarations"
              + (f" ({'; '.join(derived_skipped[:3])})" if derived_skipped else ""))
        if populate:
            _step(steps, "populate", started, "skipped",
                  solution_note or "the pack did not reach 'probed', and the demo is only loaded into a probed pack")
        return finish(status)
    docs: dict[str, dict] = {}
    shape: list[str] = []
    for path in probe_files:
        try:
            doc = json.loads(path.read_text(encoding="utf-8"))
        except ValueError as exc:
            shape.append(f"probes/{path.name} - it is not valid JSON ({exc}) - fix the syntax")
            continue
        problems = npdev_pack_probe.check_shape(doc)
        if not problems and doc["pack"] != pack_id:
            problems = [f"probe pack - it says '{doc['pack']}' but lives in the pack '{pack_id}' - write \"pack\": \"{pack_id}\""]
        shape.extend(f"probes/{path.name}: {line}" if not line.startswith("probes/") else line for line in problems)
        docs[path.name] = doc
    if shape:
        _step(steps, "behavior-probes", started, "fail", f"{len(shape)} problem(s) in the probe files")
        feedback.extend(shape)
        return finish("rejected")
    derived_names: set[str] = set()
    if not docs and derived_docs:
        docs.update(derived_docs)
        derived_names = set(derived_docs)
    users, conflict = merge_probe_users(docs)
    if conflict:
        _step(steps, "behavior-probes", started, "fail", conflict)
        feedback.append(f"probes - {conflict} - give each identity one role across all probe files")
        return finish("rejected")
    if not docs and screens:   # screens were asked for a pack that sent no probes: identities come from the roles the pack names
        import npdev_pack_screens
        users = npdev_pack_screens.default_users(roles)
    demo = (solution_demo or npdev_pack_populate.load_demo(folder)) if populate else None
    reader = None
    if demo is not None:
        users, clash = npdev_pack_populate.merge_users(users, demo)
        if clash:
            _step(steps, "populate", started, "fail", clash)
            feedback.append(f"demo/{npdev_pack_populate.IDENTITIES_FILE} - {clash} - rename the demo identity or give it the same role")
            return finish("rejected")
        reader = dict(npdev_pack_populate.READER)   # reads counts and /v3/api-docs; it is in the app's keys, not in the identities photographed
    elif populate and docs:
        reader = dict(npdev_pack_populate.READER)   # no demo/ yet: the same reader fetches /v3/api-docs so a draft demo/ can be written
    app_users = users + [reader] if reader else users
    example_path = folder / "example-model.json"
    try:
        consumer = assemble_consumer(cli, run, pack_id, order, make_pack_finder(root, {pack_id: version}), app_users,
                                     example_path.read_text(encoding="utf-8") if example_path.is_file() else None, update=update,
                                     version=version)
    except BootUnavailable as exc:
        _step(steps, "behavior-probes", started, "skipped", f"the consumer could not be assembled: {exc}")
        if populate:
            _step(steps, "populate", time.monotonic(), "skipped", "the consumer could not be assembled, so there is no app to fill")
        if screens:
            _step(steps, "screens", time.monotonic(), "skipped", "the consumer could not be assembled, so there is nothing to photograph")
        return finish(status)
    keys = npdev_pack_probe.new_keys(app_users)
    keys_value = npdev_pack_probe.api_keys_env(app_users, keys)
    env = {"NPDEV_AUTH_API_KEYS": keys_value, "NPDEV_AUTH_APIKEYS": keys_value}
    boot = boot or default_boot
    try:
        base_url, stop = boot(cli, consumer, env)
        _bake_model_map(run, consumer, pack_id, steps)
    except BootUnavailable as exc:
        _bake_model_map(run, consumer, pack_id, steps)
        _step(steps, "behavior-probes", started, "skipped", f"the consumer was assembled but not booted: {exc}", "consumer")
        if populate:
            _step(steps, "populate", time.monotonic(), "skipped", "the consumer was not booted, so there is no app to fill")
        if screens:
            _step(steps, "screens", time.monotonic(), "skipped", "the consumer was not booted, so there is nothing to photograph")
        return finish(status)
    results: dict[str, list[dict]] = {}
    shots: dict | None = None
    screens_note = ""
    screens_started = time.monotonic()
    populated: dict | None = None
    drafted: str | None = None
    populate_started = time.monotonic()
    inconclusive: list[str] = []
    try:
        if derived_names:
            import npdev_pack_probe_derive
            invocations = _consumer_invocations(consumer)
            for name in sorted(derived_names):
                why = npdev_pack_probe_derive.resolve_paths(docs[name], invocations)
                if why:
                    inconclusive.append(f"{name}: {why}")
                    docs.pop(name)
            (run / "derived-probes").mkdir(exist_ok=True)
            for name, doc in docs.items():
                (run / "derived-probes" / name).write_text(json.dumps(doc, indent=2) + "\n", encoding="utf-8")
        for name, doc in docs.items():
            results[name] = npdev_pack_probe.run_probe(base_url, doc, keys, probe_call)
        for name in sorted(derived_names & set(results)):
            # A derived probe whose POSITIVE step failed could not build a valid row (an invariant or a rule the
            # declaration does not show): that says nothing about the pack, so it is inconclusive, never a rejection.
            refusals = npdev_pack_probe_derive.OUTSIDER_STATUSES
            rows, plan = results[name], docs[name]["steps"]
            if any(not row["ok"] and step["expect"]["status"] != refusals for row, step in zip(rows, plan)):
                first = next(row for row, step in zip(rows, plan) if not row["ok"] and step["expect"]["status"] != refusals)
                inconclusive.append(f"{name}: {first['name']} - {first['detail']}")
                results.pop(name)
                docs.pop(name)
        probes_ok = all(r["ok"] for rows in results.values() for r in rows)
        exposed = None
        if demo is not None and (docs or solution_demo is not None) and probes_ok:   # before the matrix, so the matrix and the screens read an app WITH data
            populate_started = time.monotonic()
            populated = _run_populate(populator or npdev_pack_populate.populate, demo, run, base_url, keys)
        elif populate and demo is None and docs and probes_ok:
            drafted = _run_draft(run, pack, list(docs.values()), base_url, keys[npdev_pack_populate.READER["name"]])
        exposure_started = time.monotonic()
        if docs and probes_ok and (populated or {}).get("result") != "fail":   # while the app is still up, and after the probes left rows behind for the matrix to count
            exposed = _run_exposure(exposure or _default_exposure, base_url, Path(consumer["outputRoot"]) / "App", users, keys)
        if screens and probes_ok and (populated or {}).get("result") != "fail" and not (exposed or {}).get("violations"):
            import npdev_pack_screens
            try:
                shots = npdev_pack_screens.capture(base_url, users, keys, run / "screens", f"{pack_id}@{version}", shoot=shoot)
            except npdev_pack_screens.ScreensUnavailable as exc:
                screens_note = str(exc)
    finally:
        stop()
    failed = [(file, r) for file, rows in results.items() for r in rows if not r["ok"]]
    total = sum(len(rows) for rows in results.values())
    if docs:
        (run / "probes.json").write_text(json.dumps(results, indent=2) + "\n", encoding="utf-8")
        if failed:
            _step(steps, "behavior-probes", started, "fail", f"{len(failed)} of {total} step(s) failed", "probes.json")
            feedback.extend((f"derived probe {file} step '{r['name']}' (as {r['as']}) - {r['detail']} - the probe was derived from the pack's own "
                             f"access rules, so either the rule admits a role it should not or it refuses one it should admit")
                            if file in derived_names else
                            f"probes/{file} step '{r['name']}' (as {r['as']}) - {r['detail']} - fix the pack's rules or the probe's expectation"
                            for file, r in failed[:20])
            return finish("rejected")
        feedback.extend(f"(warning) derived probe inconclusive, so it proves nothing either way: {line}" for line in inconclusive)
        feedback.extend(f"(warning) no probe could be derived for {line}" for line in derived_skipped)
        _step(steps, "behavior-probes", started, "pass",
              f"{len(docs)} probe file(s), {total} step(s)" + (f" -- DERIVED from the pack's declarations; {len(inconclusive)} inconclusive, "
                                                                f"{len(derived_skipped)} concept(s) not derivable" if derived_names else ""),
              "probes.json")
        status = "probed"
        if populate:
            if populated is None:
                _step(steps, "populate", populate_started, "skipped",
                      "the pack has no demo/ folder, so there is no demo data to load" + (f" ({drafted})" if drafted else ""))
            else:
                feedback.extend(populated["feedback"])
                _step(steps, "populate", populate_started, populated["result"], populated["detail"], populated.get("evidence"))
                if populated["result"] == "fail":
                    return finish("rejected")
                if populated["result"] == "pass":
                    status = "populated"
        if exposed is None or "skipped" in exposed:
            _step(steps, "exposure-matrix", exposure_started, "skipped", (exposed or {}).get("skipped", "the probes did not pass, so nothing was read"))
        else:
            (run / "exposure-matrix.json").write_text(json.dumps({k: exposed[k] for k in ("matrix", "violations", "warnings")}, indent=2) + "\n",
                                                      encoding="utf-8")
            feedback.extend(f"(warning) exposure matrix - {line} - fine if that role is meant to read it, otherwise tighten the concept's access.read"
                            for line in exposed["warnings"])
            if exposed["violations"]:
                _step(steps, "exposure-matrix", exposure_started, "fail", f"{len(exposed['violations'])} violation(s)", "exposure-matrix.json")
                feedback.extend(f"exposure matrix - {line} - a role must never read what it has no business reading: tighten the pack's access.read "
                                f"rules so that role is refused" for line in exposed["violations"][:20])
                return finish("rejected")
            _step(steps, "exposure-matrix", exposure_started, "pass",
                  f"{exposed['routes']} concept route(s) read as {len(users)} identit{'y' if len(users) == 1 else 'ies'}, no role reads a system concept",
                  "exposure-matrix.json")
    else:
        _step(steps, "behavior-probes", started, "skipped",
              ("the probes derived from the pack's declarations were all inconclusive (" + "; ".join(inconclusive[:2]) + ")") if inconclusive
              else "the pack delivered no probes/*.json, so it cannot reach 'probed'")
        if populate and populated is not None:   # a solution: its members carry the probes, the solution carries the replay of their demos
            feedback.extend(populated["feedback"])
            _step(steps, "populate", populate_started, populated["result"], populated["detail"], populated.get("evidence"))
            if populated["result"] == "fail":
                return finish("rejected")
            if populated["result"] == "pass":
                status = "populated"
        elif populate:
            _step(steps, "populate", populate_started, "skipped",
                  solution_note or "the pack did not reach 'probed', and the demo is only loaded into a probed pack")
    if screens:
        if shots is None:
            _step(steps, "screens", screens_started, "skipped", f"no screenshots were taken: {screens_note}")
        else:
            detail = f"{shots['shots']} screenshot(s) for {shots['identities']} identit{'y' if shots['identities'] == 1 else 'ies'}"
            if shots["consoleErrors"]:
                detail += f"; {len(shots['consoleErrors'])} console error(s) (see manifest.json)"
            if status in ("probed", "populated"):
                status = "browsed"
            else:
                detail += "; the rung 'browsed' is not claimed because the pack is not 'probed'"
            _step(steps, "screens", screens_started, "pass", detail, shots["gallery"])
    verdict = finish(status)
    if status in ("probed", "populated", "browsed"):
        _tidy_after_pass(root, run, pack_id, consumer)
    return verdict


def _tidy_after_pass(root: Path, run: Path, pack_id: str, consumer: dict) -> None:
    """A passing test leaves nothing its next run does not rebuild. The probe app goes (NPDEV_KEEP_PROBE_APP=1 keeps
    it), and so do older runs of the same kind for this pack version, except those the seed ledger names."""
    if not pack_id.startswith("app-") and os.environ.get("NPDEV_KEEP_PROBE_APP", "") != "1":
        shutil.rmtree(consumer["outputRoot"], ignore_errors=True)

    def kind(path: Path) -> tuple:
        return tuple((path / name).is_dir() for name in ("populate", "screens", "evidence"))

    ledger = root / "seed-ledger.jsonl"
    named = ledger.read_text(encoding="utf-8", errors="replace") if ledger.is_file() else ""
    for older in run.parent.iterdir():
        if (older.name < run.name and (older / "verdict.json").is_file() and kind(older) == kind(run)
                and older.name not in named):
            shutil.rmtree(older, ignore_errors=True)


# ---------------------------------------------------------------------------------------------------------------
# STATUS / FEEDBACK / PROMOTE (P6-T5)
# ---------------------------------------------------------------------------------------------------------------

RUNGS = ("delivered", "valid", "composes", "secure", "probed", "populated", "browsed", "reviewed", "published")
STEP_REACHES = (("static", "valid"), ("compose", "composes"), ("access-lint", "secure"), ("behavior-probes", "probed"),
                ("populate", "populated"), ("screens", "browsed"), ("owner-review", "reviewed"), ("publish", "published"))
OPTIONAL_STEPS = ("populate",)   # a pack with no demo/ never climbs it; skipping it must not hide a later rung that passed


def latest_verdict(root: Path, pack_id: str, version: str) -> tuple[dict, str] | None:
    """(verdict, stamp) of the newest run of pack@version, or None when it was never tested."""
    runs = root / "runs" / f"{pack_id}@{version}"
    stamps = sorted(p.name for p in runs.iterdir() if (p / "verdict.json").is_file()) if runs.is_dir() else []
    if not stamps:
        return None
    return json.loads((runs / stamps[-1] / "verdict.json").read_text(encoding="utf-8")), stamps[-1]


def highest_rung(verdict: dict | None) -> str:
    """The highest rung CLIMBED, also for a rejected verdict (whose `status` only says 'rejected')."""
    if verdict is None:
        return "delivered"
    if verdict["status"] != "rejected":
        return verdict["status"]
    reached = "delivered"
    passed = {s["step"] for s in verdict["steps"] if s["result"] == "pass"}
    for step, rung in STEP_REACHES:
        if step in passed:
            reached = rung
        elif step not in OPTIONAL_STEPS:
            break
    return reached


def failed_step(verdict: dict | None) -> str:
    if verdict is None:
        return ""
    return next((s["step"] for s in verdict["steps"] if s["result"] == "fail"), "")


def list_workshop_packs(root: Path, batch: str | None = None) -> list[tuple[str, str, str]]:
    """[(pack, version, area)], for one batch (from batches/<id>.json) or for everything in packs/."""
    if batch:
        record = root / "batches" / f"{batch}.json"
        if not record.is_file():
            raise WorkshopError(f"batch '{batch}' is unknown (no {record}); ingest its zip first")
        seen: dict[tuple[str, str], str] = {}
        for delivery in json.loads(record.read_text(encoding="utf-8")).get("deliveries", []):
            for p in delivery.get("packs", []):
                seen[(p["pack"], p["version"])] = p.get("area", "")
        return sorted((pack, version, area) for (pack, version), area in seen.items())
    found = []
    for pack_json in sorted((root / "packs").glob("*/*/*/pack.json")):
        version_dir = pack_json.parent
        found.append((version_dir.parent.name, version_dir.name, version_dir.parent.parent.name))
    return found


def status_rows(root: Path, batch: str | None = None) -> list[dict]:
    rows = []
    for pack, version, area in list_workshop_packs(root, batch):
        found = latest_verdict(root, pack, version)
        verdict, stamp = found if found else (None, "")
        rejected = bool(verdict and verdict["status"] == "rejected")
        rows.append({"pack": pack, "version": version, "area": area, "rung": highest_rung(verdict), "rejected": rejected,
                     "stoppedAt": failed_step(verdict) if rejected else "", "stamp": stamp,
                     "firstFeedback": (verdict or {}).get("feedbackForAi", [""])[0] if rejected else ""})
    return rows


def format_status(rows: list[dict]) -> str:
    if not rows:
        return "(no packs)"
    width = max(len(f"{r['pack']}@{r['version']}") for r in rows)
    lines = [f"{'PACK':{width}}  {'HIGHEST RUNG':12}  STOPPED AT / NOTE"]
    for r in rows:
        note = f"REJECTED at {r['stoppedAt']}: {r['firstFeedback'][:90]}" if r["rejected"] else ("not tested yet" if not r["stamp"] else "")
        lines.append(f"{r['pack'] + '@' + r['version']:{width}}  {r['rung']:12}  {note}")
    return "\n".join(lines)


def feedback_text(root: Path, batch: str) -> str:
    """One paste-ready text for the authoring AI: what to fix per pack, and which packs need nothing."""
    today = datetime.now(timezone.utc).strftime("%Y-%m-%d")
    lines = [f"Feedback on your batch {batch} ({today}). Fix only what is listed; send each fixed pack again with a HIGHER version "
             f"(a delivered version is immutable) in a new zip that follows the guide's 'Delivering' section.", ""]
    listed = list_workshop_packs(root, batch)
    newest = {}
    for pack, version, _ in listed:
        newest[pack] = max(newest.get(pack, ()), _semver(version))
    for pack, version, _ in listed:
        if _semver(version) < newest[pack]:
            continue  # a later version of this pack was delivered: the AI already fixed this one
        found = latest_verdict(root, pack, version)
        if found is None:
            lines += [f"## {pack}@{version}: not tested yet", ""]
            continue
        verdict, _stamp = found
        fixes = [f for f in verdict.get("feedbackForAi", []) if not f.startswith("(warning)")]
        warnings = [f[len("(warning) "):] for f in verdict.get("feedbackForAi", []) if f.startswith("(warning)")]
        if verdict["status"] == "rejected":
            lines.append(f"## {pack}@{version}: REJECTED at {failed_step(verdict)} (reached: {highest_rung(verdict)})")
            lines += [f"- {f}" for f in fixes]
        else:
            lines.append(f"## {pack}@{version}: {verdict['status'].upper()} - no fix required")
        if warnings:
            lines.append("Advice (not blocking):")
            lines += [f"- {w}" for w in warnings]
        lines.append("")
    return "\n".join(lines).rstrip() + "\n"


def write_feedback(root: Path, batch: str) -> tuple[Path, str]:
    text = feedback_text(root, batch)
    folder = root / "feedback"
    folder.mkdir(parents=True, exist_ok=True)
    path = folder / f"{batch}__{datetime.now(timezone.utc).strftime('%Y%m%d')}.md"
    path.write_text(text, encoding="utf-8")
    return path, text


REVIEWERS = ("owner", "machine")


def declares_no_concepts(folder: Path) -> bool:
    """A pack made only of domain types, rules, capabilities or functions has no concept and so no row to probe: the
    ladder skips 'behavior-probes' for it by design (owner, 2026-11-29: 'a pack does not need concepts')."""
    try:
        pack = json.loads((folder / "pack.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return False
    return isinstance(pack, dict) and not pack.get("concepts")


def promote_pack(root: Path, pack_id: str, version: str, confirm: bool, reviewer: str = "owner",
                 build_root: Path | None = None) -> dict:
    """Confirmed promotion: stage the pack in the NPR layout under <root>/npr-staging/ and record WHO reviewed it
    (`reviewer`: the owner, or the machine when the owner delegated the review, 2026-11-29).
    The staged folder is scanned for anything private (npdev_pack_scrub): this machine's paths are rewritten, a secret or a
    real e-mail address refuses the promotion. `build_root` only names the Build root in those rewritten paths.
    NEVER publishes: pushing to the public NPR is a separate act that always asks the owner."""
    if reviewer not in REVIEWERS:
        raise WorkshopError(f"the reviewer is one of {', '.join(REVIEWERS)}, not '{reviewer}'")
    folder = find_pack_dir(root, pack_id, version)
    if folder is None:
        raise WorkshopError(f"{pack_id}@{version} is not in the workshop; ingest it first")
    found = latest_verdict(root, pack_id, version)
    rung = highest_rung(found[0] if found else None)
    needed = "secure" if declares_no_concepts(folder) else "probed"   # nothing to probe in a pack without concepts
    if found is None or found[0]["status"] == "rejected" or RUNGS.index(rung) < RUNGS.index(needed):
        raise WorkshopError(f"{pack_id}@{version} has only reached '{rung}'; promotion needs '{needed}' (run `npdev pack workshop test` "
                            f"and fix what it reports -- no pack with concepts goes out without probes)")
    import npdev_pack_evidence
    try:
        # built BEFORE the confirmation question, so the owner reads what the run proved before confirming it
        evidence = npdev_pack_evidence.build(root, pack_id, version, folder)
    except LookupError as exc:
        raise WorkshopError(f"{exc}; run `npdev pack workshop test {pack_id}@{version}` first") from None
    if not confirm:
        raise WorkshopError(f"{pack_id}@{version} reached '{rung}' and can be promoted, but promotion records a review: "
                            f"read the evidence ({evidence['page']}: {evidence['summary']['line']}) and the rules sheet "
                            f"(scripts/pack-repo/generate-pack-rules-sheet.py), then re-run with --confirm "
                            f"(--by machine when the owner delegated the review)")
    verdict, _ = found
    stage = root / "npr-staging" / "packs" / pack_id / version
    if stage.exists():
        shutil.rmtree(stage)
    stage.mkdir(parents=True)
    for name in KNOWN_FILES:
        if (folder / name).is_file():
            shutil.copy2(folder / name, stage / name)
    for name in KNOWN_FOLDERS:   # probes/ and demo/ travel with the pack
        if (folder / name).is_dir():
            shutil.copytree(folder / name, stage / name)
    shutil.copytree(evidence["folder"], stage / npdev_pack_evidence.EVIDENCE_DIR)
    stamp = datetime.now(timezone.utc).strftime("%Y%m%d-%H%M%S")
    steps = [s for s in verdict["steps"] if s["step"] not in ("owner-review", "publish")]
    who = ("promoted by machine: the owner delegated the review, and the machine read the verdict, the exposure matrix and the rules"
           if reviewer == "machine" else "owner confirmed with --confirm")
    steps.append({"step": "owner-review", "result": "pass", "detail": f"{who}; {evidence['summary']['line']}",
                  "evidence": f"{npdev_pack_evidence.EVIDENCE_DIR}/evidence.html"})
    steps.append({"step": "publish", "result": "skipped", "detail": "staged only; publishing to the public NPR is a separate owner act"})
    reviewed = {"schemaVersion": "npdev-pack-verdict.v1", "pack": pack_id, "version": version, "status": "reviewed", "steps": steps}
    _validate("verdict", reviewed, "the promoted verdict")
    verdict_text = json.dumps(reviewed, indent=2) + "\n"
    (stage / "verdict.json").write_text(verdict_text, encoding="utf-8")
    # what is staged is what the public repo will show: rewrite this machine's paths, refuse on anything else private
    import npdev_pack_scrub
    scrub = npdev_pack_scrub.scan_folder(stage, {"workshop-root": root, "build-root": build_root}, fix=True,
                                         label=f"{pack_id}/{version}")
    if scrub["findings"]:
        shutil.rmtree(stage)
        raise WorkshopError(f"{pack_id}@{version} was NOT staged: its folder holds something private.\n"
                            f"{npdev_pack_scrub.format_report(scrub, limit=10)}\n"
                            f"fix the source (a secret or an e-mail is never edited by the tool) and promote again")
    run = root / "runs" / f"{pack_id}@{version}" / stamp
    run.mkdir(parents=True, exist_ok=True)
    (run / "verdict.json").write_text(verdict_text, encoding="utf-8")
    return {"pack": pack_id, "version": version, "status": "reviewed", "staging": str(stage), "run": str(run),
            "evidence": str(stage / npdev_pack_evidence.EVIDENCE_DIR / "evidence.html"), "summary": evidence["summary"]["line"],
            "scrub": {"files": scrub["files"], "localPathsRewritten": scrub["fixedPaths"], "filesRewritten": scrub["fixedFiles"]}}

def downloads_dir(override: str | None) -> Path:
    return Path(override).expanduser() if override else Path.home() / "Downloads"


def add_arguments(parser: argparse.ArgumentParser) -> None:
    sub = parser.add_subparsers(dest="workshop_command")
    ingest = sub.add_parser("ingest", help="Take AI-delivered pack zips into the workshop (hash, dedupe, validate, place).")
    ingest.add_argument("zips", nargs="*", help="zip file(s) to ingest")
    ingest.add_argument("--downloads", action="store_true",
                        help="also sweep npdev-packs__*.zip from the Downloads folder")
    ingest.add_argument("--downloads-dir", default=None, help="Downloads folder to sweep (default: the user's Downloads)")
    ingest.add_argument("--legacy", default=None, metavar="BATCH_ID",
                        help="take a delivery that has no batch.json, as this batch id (e.g. w1-modules)")
    ingest.add_argument("--root", default=None, help=f"workshop root (default: ${ENV_ROOT}, else Definitions/PackWorkshop next to the Build root)")
    ingest.add_argument("--json", action="store_true")
    test = sub.add_parser("test", help="Run the status ladder (valid, composes, secure) on one workshop pack; writes runs/.../verdict.json.")
    test.add_argument("pack", help="<packId> or <packId>@<version> (default: the highest version in the workshop)")
    test.add_argument("--root", default=None, help=f"workshop root (default: ${ENV_ROOT}, else Definitions/PackWorkshop next to the Build root)")
    test.add_argument("--screens", action="store_true",
                      help="also photograph the booted consumer, one pass per identity (needs node and the ScrapForAI engine; "
                           "writes <run>/screens/gallery.html; 'browsed' needs the pack to be 'probed' first)")
    test.add_argument("--populate", action="store_true",
                      help="load the pack's demo/ into the booted throwaway app with Mockuper (offline, --cache-only; the app on this "
                           "machine is the only target ever sent to). This is the explicit request to run `mockuper --apply`; "
                           "needs `mockuper` on PATH or NPDEV_MOCKUPER_CMD; a pack with no demo/ skips the rung 'populated'")
    test.add_argument("--json", action="store_true")
    status = sub.add_parser("status", help="Table of workshop packs x highest rung reached.")
    status.add_argument("--batch", default=None, help="only the packs of this batch id")
    status.add_argument("--root", default=None, help="workshop root")
    status.add_argument("--json", action="store_true")
    feedback = sub.add_parser("feedback", help="One paste-ready text for the authoring AI, from the latest verdicts of a batch.")
    feedback.add_argument("batch", help="batch id, e.g. w1-modules")
    feedback.add_argument("--root", default=None, help="workshop root")
    promote = sub.add_parser("promote", help="After a review of a probed pack (or a secure pack with no concepts): stage it for the NPR (never publishes).")
    promote.add_argument("pack", help="<packId>@<version>")
    promote.add_argument("--confirm", action="store_true", help="the reviewer has read the evidence and the rules sheet and says yes")
    promote.add_argument("--by", choices=REVIEWERS, default="owner",
                         help="who reviewed: the owner (default) or the machine, when the owner delegated the review (recorded in the verdict)")
    promote.add_argument("--root", default=None, help="workshop root")
    promote.add_argument("--json", action="store_true")
    scan = sub.add_parser("scan", help="Scan the staged packs for anything private before they are pushed to the public NPR "
                                       "(secrets, real e-mails, this machine's paths, screenshot metadata); --fix rewrites the paths.")
    scan.add_argument("pack", nargs="?", default=None, help="<packId> or <packId>@<version> (default: every staged pack)")
    scan.add_argument("--latest", action="store_true", help="only the highest staged version of each pack (what the public pages show)")
    scan.add_argument("--fix", action="store_true",
                      help="rewrite this machine's paths in the staged copies (build output -> <build-root>, workshop -> <workshop-root>, "
                           "anything else -> <local-path>); secrets, e-mails and forbidden files are never edited")
    scan.add_argument("--root", default=None, help="workshop root")
    scan.add_argument("--json", action="store_true")
    site = sub.add_parser("site", help="Build the public pack pages (catalogue, one page per pack version with its model map, evidence, "
                                       "seeds and screenshots, one shared viewer) from the staged packs. Refuses while anything private is staged; never publishes.")
    site.add_argument("--out", required=True, help="folder to build (new or empty, or one this command made before)")
    site.add_argument("--assets-from", required=True, dest="assets_from",
                      help="a GENERATED app (or its resources folder) made by a current NPDev: its /model-map page and scripts become the shared viewer")
    site.add_argument("--only", nargs="+", default=None, metavar="PACK",
                      help="build just these pack ids (every staged version of each; the privacy scan covers exactly them): a first "
                           "publish of a few packs. An id that is not staged is refused")
    site.add_argument("--root", default=None, help="workshop root")
    site.add_argument("--json", action="store_true")
    import npdev_pack_slice
    npdev_pack_slice.add_arguments(sub)
    import npdev_pack_seed
    npdev_pack_seed.add_arguments(sub)
    import npdev_seed_audit
    npdev_seed_audit.add_arguments(sub)
    import npdev_seed_review
    npdev_seed_review.add_arguments(sub)
    import npdev_seed_coverage
    npdev_seed_coverage.add_arguments(sub)
    import npdev_status_board
    npdev_status_board.add_arguments(sub)


def main(cli, args: argparse.Namespace) -> int:
    command = getattr(args, "workshop_command", None)
    for stream in (sys.stdout, sys.stderr):
        # feedback quotes the pack's own text; a character the Windows console code page lacks (U+2011 in a real
        # audit-log description, 2026-11-26) crashed `test` AFTER the ladder had run: print a '?', never crash
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(errors="replace")
    if command == "test":
        return _main_test(cli, args)
    if command in ("status", "feedback", "promote"):
        return _main_t5(cli, args, command)
    if command == "scan":
        return _main_scan(cli, args)
    if command == "site":
        return _main_site(cli, args)
    if command in ("slice", "take", "trials"):
        import npdev_pack_slice
        return npdev_pack_slice.main(cli, args, command)
    if command == "seed":
        import npdev_pack_seed
        return npdev_pack_seed.main(cli, args, command)
    if command == "seed-audit":
        import npdev_seed_audit
        return npdev_seed_audit.main(cli, args, command)
    if command == "seed-review":
        import npdev_seed_review
        return npdev_seed_review.main(cli, args, command)
    if command == "seed-coverage":
        import npdev_seed_coverage
        return npdev_seed_coverage.main(cli, args, command)
    if command == "status-board":
        import npdev_status_board
        return npdev_status_board.main(cli, args, command)
    if command != "ingest":
        print("usage: npdev pack workshop ingest [<zip> ...] [--downloads] | test <packId>[@version] | status [--batch id] | feedback <batch> | promote <pack>@<version> --confirm | scan [<pack>[@version]] [--latest] [--fix] | site --out <dir> --assets-from <app> [--only <pack> ...] | slice <packId> | take <answer> | trials | seed <pack>@<version> [--plan-only] | seed --unseeded | seed --summary | seed-audit <pack>@<version>|--all | seed-review select|prompt|record|accept-green | seed-coverage | status-board [--out <dir>] [--local-links]", file=sys.stderr)
        return 2
    root = workshop_root(cli, args.root)
    zips = [Path(z) for z in args.zips]
    if args.downloads:
        zips += sorted(downloads_dir(args.downloads_dir).glob("npdev-packs__*.zip"))
    if not zips:
        print("nothing to ingest: give a zip path or --downloads", file=sys.stderr)
        return 2
    outcomes, failed = [], False
    for zip_path in zips:
        try:
            outcomes.append(ingest_zip(root, zip_path, args.legacy))
        except WorkshopError as exc:
            failed = True
            outcomes.append({"zip": zip_path.name, "status": "refused", "reason": str(exc), "packs": []})
        except OSError as exc:
            failed = True
            outcomes.append({"zip": zip_path.name, "status": "refused", "reason": f"cannot read: {exc}", "packs": []})
    if args.json:
        print(json.dumps({"root": str(root), "results": outcomes}, indent=2))
    else:
        print(f"workshop: {root}")
        for out in outcomes:
            line = f"  {out['status'].upper():9} {out['zip']}"
            if out["status"] == "ingested":
                placed = sum(1 for p in out["packs"] if p["placed"])
                line += f"  batch {out['batchId']}: {len(out['packs'])} pack(s), {placed} new"
            print(line)
            for pack in out["packs"]:
                print(f"      {pack['pack']}@{pack['version']} -> {pack['area']}{'' if pack['placed'] else ' (already there, identical)'}")
            for warning in out.get("warnings", []):
                print(f"      note: {warning}")
            if out["status"] == "refused":
                print(f"      why:  {out['reason']}")
    return 1 if failed else 0


def _main_test(cli, args: argparse.Namespace) -> int:
    root = workshop_root(cli, args.root)
    pack_id, _, version = args.pack.partition("@")
    try:
        verdict = test_pack(cli, root, pack_id, version or None, screens=args.screens, populate=args.populate)
    except WorkshopError as exc:
        print(f"refused: {exc}", file=sys.stderr)
        return 2
    if args.json:
        print(json.dumps(verdict, indent=2))
    else:
        print(f"{verdict['pack']}@{verdict['version']}: {verdict['status'].upper()}   ({verdict['_run']})")
        for step in verdict["steps"]:
            print(f"  {step['result'].upper():8} {step['step']:16} {step.get('seconds', 0):6.1f}s  {step.get('detail', '')}")
        for line in verdict.get("feedbackForAi", []):
            print(f"  feedback: {line}")
    return 1 if verdict["status"] == "rejected" else 0


def _main_site(cli, args: argparse.Namespace) -> int:
    """`npdev pack workshop site`: exit 0 built, 2 refused (nothing staged, something private staged, stale viewer assets)."""
    import npdev_pack_site
    root = workshop_root(cli, args.root)
    try:
        result = npdev_pack_site.build(root / "npr-staging" / "packs", Path(args.out).expanduser(), Path(args.assets_from).expanduser(),
                                       only=args.only)
    except npdev_pack_site.SiteError as exc:
        print(f"refused: {exc}", file=sys.stderr)
        return 2
    print(json.dumps(result, indent=2) if args.json else
          f"site built at {result['out']}: {result['packs']} pack(s), {result['versions']} version page(s), {result['graphs']} model map(s), "
          f"{result['screens']} screenshot(s), {result['files']} file(s), {result['bytes'] / 1048576:.1f} MB\n"
          f"(open it through a web server, not file://: the viewer reads its graphs from the same site; nothing was published)\n"
          f"to publish: put this folder at site/ of the public pack repo and add the Pages workflow "
          f"{Path(npdev_pack_site.ASSET_SOURCE / 'pages-workflow.yml')} as .github/workflows/pages.yml (the push is yours)"
          + ("" if result["sharesPacked"] else
             "\nnote: the viewer's assets come from an app generated before packed-loader.js existed, so its Share as page writes the "
             "plain 1.9 MB page; generate an app again with a current NPDev for the packed one"))
    return 0


def _main_scan(cli, args: argparse.Namespace) -> int:
    """`npdev pack workshop scan`: exit 0 clean, 1 something private is left, 2 refused (nothing staged to scan)."""
    import npdev_pack_scrub
    root = workshop_root(cli, args.root)
    pack_id, _, version = (args.pack or "").partition("@")
    packs_dir = root / "npr-staging" / "packs"
    if not npdev_pack_scrub.staged_versions(packs_dir, pack_id or None, version or None, args.latest):
        print(f"refused: nothing staged to scan in {packs_dir}"
              f"{f' for {args.pack}' if args.pack else ''}; `npdev pack workshop promote` stages a pack", file=sys.stderr)
        return 2
    result = npdev_pack_scrub.scan_staging(packs_dir, pack_id or None, version or None, args.latest, fix=args.fix,
                                           known={"workshop-root": root, "build-root": _build_root(cli)})
    print(json.dumps(result, indent=2) if args.json else npdev_pack_scrub.format_report(result))
    return 1 if result["findings"] else 0


def _main_t5(cli, args: argparse.Namespace, command: str) -> int:
    root = workshop_root(cli, args.root)
    try:
        if command == "status":
            rows = status_rows(root, args.batch)
            print(json.dumps(rows, indent=2) if args.json else format_status(rows))
        elif command == "feedback":
            path, text = write_feedback(root, args.batch)
            print(text)
            print(f"(saved: {path})", file=sys.stderr)
        else:
            pack_id, _, version = args.pack.partition("@")
            if not version:
                raise WorkshopError("promote needs <packId>@<version> (a promotion is for one exact version)")
            result = promote_pack(root, pack_id, version, args.confirm, args.by, build_root=_build_root(cli))
            rewritten = result["scrub"]["localPathsRewritten"]
            print(json.dumps(result, indent=2) if args.json else
                  f"{pack_id}@{version}: REVIEWED ({'promoted by machine' if args.by == 'machine' else 'by the owner'}), staged at {result['staging']}\n"
                  f"  evidence: {result['summary']}\n  page:     {result['evidence']}\n"
                  + (f"  scrub:    {rewritten} local path(s) rewritten in {result['scrub']['filesRewritten']} file(s); nothing else private found\n"
                     if rewritten else "  scrub:    nothing private found\n")
                  + "(nothing was published; pushing to the public NPR is a separate owner act)")
    except WorkshopError as exc:
        print(f"refused: {exc}", file=sys.stderr)
        return 2
    return 0
