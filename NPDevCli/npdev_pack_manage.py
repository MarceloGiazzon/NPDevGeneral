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
import hashlib
import io
import json
import re
import sys
import tempfile
from pathlib import Path

SCHEMA = "npdev-pack-change.v1"
LOCK = "npdev.lock"
# the token PackRoleBindingRewriter substitutes; an app that does not bind it is refused
_ROLE_TOKEN = re.compile(r"""role\(\s*['"]([A-Za-z][A-Za-z0-9_]*)['"]\s*\)""")
_PLATFORM_PACKS = {"identity", "workspace", "tracing"}  # platform-owned: super-user only by construction, never granted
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


class MissingNeed(Exception):
    """The catalog does not hold a pack that `owner` needs."""

    def __init__(self, owner: str, need: str):
        super().__init__(f"{owner!r} needs the pack {need!r}, which is not in the catalog")
        self.owner, self.need = owner, need


def needed_packs(pack: str, by_id: dict, have, local=lambda need: False) -> list[str]:
    """Every pack that catalog pack `pack` builds on, directly or not, dependencies first, leaving out what `have` already
    names and what `local(id)` finds beside the model. Raises MissingNeed. Shared by `pack add` and the browser-AI relay."""
    order: list[str] = []
    visited = {pack}

    def visit(owner: str) -> None:
        for need in map(str, by_id[owner].get("needs") or []):
            if need in visited:
                continue
            visited.add(need)
            if need in have or local(need):
                continue
            if not by_id.get(need, {}).get("from"):
                raise MissingNeed(owner, need)
            visit(need)
            order.append(need)

    visit(pack)
    return order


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
    try:
        order = needed_packs(pack, by_id, have, lambda need: (model_path.parent / "packs" / need / "pack.json").is_file())
    except MissingNeed as exc:
        raise cli.CliError(f"{exc}. Nothing was added.") from None
    if order:
        model["packs"] = [*packs, *({"from": by_id[need]["from"]} for need in order)]
        model_path.write_text(json.dumps(model, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        print(f"added what {pack!r} needs to {model_path}: {', '.join(order)}")
    return order


def locked_packs(cli, model_path: Path) -> dict:
    """{pack id: entry} of the app's npdev.lock ({} when there is none)."""
    lock = Path(model_path).expanduser().resolve().parent / LOCK
    return cli._read_lock_entries_from_text(lock.read_text(encoding="utf-8") if lock.is_file() else None)


def _strings(value):
    if isinstance(value, str):
        yield value
    elif isinstance(value, (dict, list)):
        for child in value.values() if isinstance(value, dict) else value:
            yield from _strings(child)


def _part_names(model_path: Path, model: dict, entries: dict) -> dict:
    """{pack id: the prefix its concepts carry in this app} for the parts the app renamed with `as`."""
    names: dict = {}
    for item in model.get("packs") or []:
        if not isinstance(item, dict) or not item.get("as"):
            continue
        address, local = item.get("from"), item.get("$ref")
        for pack_id, entry in entries.items():
            if (address and address == entry.get("from")) or (
                    local and (model_path.parent / str(local)).resolve()
                    == (model_path.parent / str(entry.get("sourcePath") or "")).resolve()):
                names[pack_id] = str(item["as"])
    return names


def _locked_parts(cli, model_path: Path, entries: dict) -> dict:
    """{pack id: its pack.json} for every lock entry whose file is here."""
    parts: dict = {}
    for pack_id, entry in entries.items():
        source = cli._resolve_pack_source_path(model_path, str(entry.get("sourcePath") or ""), str(entry.get("from") or ""))
        if source.is_file():
            parts[pack_id] = cli.read_json(source)
    return parts


EDITED_IN_PLACE = "edited where it lies"


def _edited_in_place(cli, model_path: Path, entry: dict) -> bool:
    """A part of the app's own (no `from`) whose pack.json is no longer what the lock recorded."""
    digest = str(entry.get("digest") or "")
    if entry.get("from") or not digest:
        return False
    source = cli._resolve_pack_source_path(model_path, str(entry.get("sourcePath") or ""), "")
    return source.is_file() and "sha256:" + hashlib.sha256(source.read_bytes()).hexdigest() != digest


def concepts_now(cli, model_path: Path) -> dict:
    """What the locked parts hold before an add or update: {pack id: {concept names}}, None for a part that cannot be
    read (nothing of it is then called new), EDITED_IN_PLACE when what it held is gone."""
    model_path = Path(model_path).expanduser().resolve()
    entries = locked_packs(cli, model_path)
    parts = _locked_parts(cli, model_path, entries)
    return {pack_id: EDITED_IN_PLACE if _edited_in_place(cli, model_path, entry)
            else {str(c.get("name")) for c in parts[pack_id].get("concepts") or []} if pack_id in parts else None
            for pack_id, entry in entries.items()}


def bind_roles(cli, model_path: Path, before: dict, grant: bool = True) -> dict:
    """After a pack add or update, write into model.json what the app must say for its parts to compose:
    `provides.roleBindings` for every role('x') a locked part names (the app's own role of that name, else ADMIN) and
    `provides.roles` for what a part requires. `before` = concepts_now() from before the change. Returns what was written
    ({} = nothing).

    What anyone could read before does not change: an app with no roles[] never gets one (that would switch default deny on
    for its own concepts), and in an app with roles only the NEW concepts that have no access rule are granted."""
    model_path = Path(model_path).expanduser().resolve()
    entries = locked_packs(cli, model_path)
    parts = _locked_parts(cli, model_path, entries)
    if not parts:
        return {}

    model = cli.read_json(model_path)
    try:
        composed = cli.resolve_split_model(model_path)  # roles may be declared in a fragment
    except cli.CliError:
        composed = model
    spelled = {str(r["name"]).lower(): str(r["name"]) for r in composed.get("roles") or []
               if isinstance(r, dict) and r.get("name")}
    admin = spelled.get("admin", "ADMIN")
    provides = model.get("provides") or {}
    bindings = dict(provides.get("roleBindings") or {})
    tokens = {pack_id: {t for text in _strings(doc) for t in _ROLE_TOKEN.findall(text)} for pack_id, doc in parts.items()}
    bound = {t: spelled.get(t.lower(), admin) for t in sorted(set().union(*tokens.values())) if not bindings.get(t)}
    declared = [str(r) for r in provides.get("roles") or []]
    required = [str(r) for doc in parts.values() for r in (doc.get("requires") or {}).get("roles") or []]
    provided = [r for r in dict.fromkeys(required) if r not in declared]
    result: dict = {}
    if bound or provided:
        provides = model.setdefault("provides", {})
        if bound:
            provides["roleBindings"] = {**bindings, **bound}
            result["rolesBound"] = bound
        if provided:
            provides["roles"] = [*declared, *provided]
            result["rolesProvided"] = provided

    named = {str(concept).lower() for role in composed.get("roles") or [] if isinstance(role, dict)
             for concept in role.get("concepts") or {}}  # fragments included: what already has a grant
    granted = _grant_new_concepts(model_path, model, entries, parts, before, named, spelled, {**bindings, **bound},
                                  tokens) if grant else {}
    if granted:
        result["conceptsGranted"] = granted
    if result:
        model_path.write_text(json.dumps(model, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    return result


def _grant_new_concepts(model_path, model, entries, parts, before, named, spelled, bindings, tokens) -> dict:
    """In an app that declares roles, a concept with no access rule and no grant is refused (default deny). Give the new
    ones to the administrator, and `read` to the app's roles that their parts were bound to. {role: [concepts]}."""
    roles = model.get("roles", [])
    if not spelled or not isinstance(roles, list):
        return {}
    prefixes = _part_names(model_path, model, entries)
    new, concepts = [], []
    for pack_id in parts:
        had = before.get(pack_id, set())  # a part that was not there had nothing
        if had is None or pack_id in _PLATFORM_PACKS:
            continue
        for concept in parts[pack_id].get("concepts") or []:
            name = f"{prefixes.get(pack_id, pack_id)}::{concept.get('name')}"
            ruled = any((concept.get("access") or {}).get(key) for key in ("read", "write", "delete"))
            unreachable = not (concept.get("system") or ruled or name.lower() in named)
            # Of a file edited where it lies, only what nobody can reach: an app with roles is refused as it stands, so
            # granting it changes nothing anyone could read before.
            if had == EDITED_IN_PLACE:
                if not unreachable:
                    continue
            elif str(concept.get("name")) in had:
                continue
            new.append(pack_id)  # it brought something: the app's roles bound to it may read the new records
            if unreachable:
                concepts.append(name)
    if not concepts:
        return {}
    admin = spelled.get("admin", "ADMIN")
    readers = {bindings[t] for pack_id in new for t in tokens[pack_id] if bindings.get(t)}
    grants = [(admin, ["read", "create", "update", "delete"])]
    grants += [(spelled[r.lower()], ["read"]) for r in sorted(readers) if r.lower() in spelled and r.lower() != "admin"]
    granted: dict = {}
    for name, operations in grants:
        role = next((r for r in roles if isinstance(r, dict) and str(r.get("name", "")).lower() == name.lower()), None)
        if role is None:
            if name.lower() in spelled:
                continue  # declared in a fragment: a second entry would be a duplicate role
            role = {"name": name}
            model.setdefault("roles", roles).append(role)
        role.setdefault("concepts", {}).update({concept: list(operations) for concept in concepts})
        granted[name] = list(concepts)
    return granted


_SELF_CONNECTED = ("persistence", "eventBus", "notification")  # NPDev connects these in every app by itself


def _connected_capabilities(cli, model_path: Path, parts: dict) -> set:
    """The capability names the app can really call: NPDev's own, one declared with an adapter, or one config.json binds."""
    try:
        composed = cli.resolve_split_model(model_path)
    except cli.CliError:
        composed = cli.read_json(model_path)
    names = set(_SELF_CONNECTED)
    for doc in [composed, *parts.values()]:
        names |= {str(c.get("name")).split("::")[-1] for c in doc.get("capabilities") or []
                  if isinstance(c, dict) and c.get("adapter")}
    try:
        config = json.loads((model_path.parent / "config.json").read_text(encoding="utf-8-sig"))
        names |= {str(name).split("::")[-1] for name in config.get("adapters") or {}}
    except (OSError, ValueError, AttributeError, TypeError):
        pass
    return names


def provide_capabilities(cli, model_path: Path, accepted: set) -> tuple[list, list, list]:
    """Writes `provides.capabilities` for what the locked parts require: what is connected already, and what the person
    accepted with --provides. Returns (written, of those not connected, missing); nothing is written if any is missing."""
    model_path = Path(model_path).expanduser().resolve()
    parts = _locked_parts(cli, model_path, locked_packs(cli, model_path))
    required = [str(c) for doc in parts.values() for c in (doc.get("requires") or {}).get("capabilities") or []]
    if not required:
        return [], [], []
    model = cli.read_json(model_path)
    declared = [str(c) for c in (model.get("provides") or {}).get("capabilities") or []]
    needed = [c for c in dict.fromkeys(required) if c not in declared]
    connected = _connected_capabilities(cli, model_path, parts)
    missing = [c for c in needed if c not in connected and c not in accepted]
    if missing or not needed:
        return [], [], missing
    model.setdefault("provides", {})["capabilities"] = [*declared, *needed]
    model_path.write_text(json.dumps(model, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    return needed, [c for c in needed if c not in connected], []


def after_resolve(cli, model_path: Path, before: dict, accepted: set, grant: bool = True) -> dict:
    """What the app must say for the parts now locked: connections first (a refusal writes nothing), then roles.
    {"missing": [...]} is a refusal."""
    provided, unconnected, missing = provide_capabilities(cli, model_path, accepted)
    if missing:
        return {"missing": missing}
    result = bind_roles(cli, model_path, before, grant)
    if provided:
        result["capabilitiesProvided"] = provided
    if unconnected:
        result["notConnected"] = unconnected
    return result


def _connection_lines(action: str, args: argparse.Namespace, missing: list) -> list:
    """Why a part was refused and the exact command that adds it anyway."""
    pack = getattr(args, "from_catalog", None)
    command = f"npdev pack {action}" + (f" --from-catalog {pack}" if action == "add" and pack else "") \
              + f' --model "{args.model}" ' + " ".join(f"--provides {name}" for name in missing)
    return [f"It needs {', '.join(repr(n) for n in missing)}: a connection to an outside service that this app does not "
            f"have. Nothing was changed.",
            f"To have it anyway and connect the service afterwards (anything that calls it fails until then): {command}"]


def finish_text(cli, action: str, args: argparse.Namespace, snapshot: dict, before: dict) -> int:
    """The terminal form of what `change` does after the resolve. Returns the exit code."""
    outcome = after_resolve(cli, Path(args.model), before, set(getattr(args, "provides", None) or ()),
                            grant=action == "add" or bool(before))
    if outcome.get("missing"):
        _restore(snapshot)
        for line in _connection_lines(action, args, outcome["missing"]):
            print("npdev: " + line, file=sys.stderr)
        return 2
    for line in describe_binding(outcome):
        print(line)
    return 0


def describe_binding(written: dict) -> list:
    """What `after_resolve` wrote, one plain line each."""
    lines = [f"the part names the role '{token}': it is now {role} (to give it to other people, change "
             f"provides.roleBindings in model.json)" for token, role in (written.get("rolesBound") or {}).items()]
    lines += [f"provides.roles in model.json now names '{role}', which the part requires"
              for role in written.get("rolesProvided") or []]
    lines += [f"{role} now has access to: {', '.join(concepts)} (see roles[] in model.json)"
              for role, concepts in (written.get("conceptsGranted") or {}).items()]
    unconnected = written.get("notConnected") or []
    lines += [f"'{name}' is NOT connected: anything that calls it fails until an adapter is set for it (the part's "
              f"description says which service it expects)" if name in unconnected else
              f"provides.capabilities in model.json now names '{name}', which the app already has connected"
              for name in written.get("capabilitiesProvided") or []]
    return lines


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
    bound: dict = {}
    try:
        before = concepts_now(cli, model)
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            if action == "add" and pack:
                also_added = add_needs(cli, model, pack, args)
            code = runner(args)
        if code == 0 and (pack or action == "update"):
            bound = after_resolve(cli, model, before, set(getattr(args, "provides", None) or ()),
                                  grant=action == "add" or bool(before))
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
    if bound.get("missing"):
        _restore(snapshot)
        # INVALID is the code the Manager already words; `needsConnection` says which kind of invalid.
        doc.update(code="INVALID", needsConnection=bound["missing"],
                   message="This needs a connection to an outside service your app does not have yet. Nothing was changed.",
                   details=_connection_lines(action, args, bound["missing"]))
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
    doc.update(bound)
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
