"""What the browser-AI relay adds to an answer by itself, before anything checks it (2027-01-01 external AI test: the AI
listed packs without what they need, bound no role, and the app it got signed people in with API keys).

  complete_packs   the packs the imported ones need, and the pack roles the app already declares under the same name
  sign_in          for a new app whose records belong to a person ($user.id): the identity pack, so people sign in with
                   a username and a password

Nothing is guessed. A pack role with no namesake stays unbound (the person decides which role it is; an administrator is
never picked for them), a need the catalog does not hold leaves the answer as the AI sent it, and everything added comes
back as a finding. Stdlib only.
"""
from __future__ import annotations

import copy
import json
import re
from pathlib import Path

import npdev_pack_manage as pack_manage

IDENTITY = "identity"
IDENTITY_FILE = "packs/identity/pack.json"     # where the platform's own identity pack is written, beside model.json
ACCOUNTS_CODE = "accounts-sign-in"             # apply reads it: this new app signs people in with accounts
_PERSON = re.compile(r"\$user\.(id|username)\b")
_NOWHERE = Path("no-app-yet") / "model.json"   # a new app has no folder yet: its packs are only those it names


def _finding(code: str, severity: str = "info", **detail) -> dict:
    return {"code": code, "severity": severity, "detail": detail} if detail else {"code": code, "severity": severity}


def _entries(catalog) -> list[dict]:
    return [e for e in (catalog or {}).get("packs") or [] if isinstance(e, dict) and e.get("pack")]


def imported_ids(model: dict, model_dir: Path | None, catalog=None) -> set[str]:
    """The ids of the packs `model` imports (by catalog address, by folder name, or by a local file's `pack`)."""
    packs = model.get("packs")
    if not isinstance(packs, list):
        return set()
    where = (model_dir / "model.json") if model_dir else _NOWHERE
    return pack_manage._imported_ids(where, packs, _entries(catalog))


def declared_roles(texts) -> list[str]:
    """The role names the answer's other model files (fragments, contexts) declare."""
    names = []
    for text in texts:
        try:
            value = json.loads(text)
        except ValueError:
            continue
        for role in (value.get("roles") if isinstance(value, dict) else None) or []:
            if isinstance(role, dict) and isinstance(role.get("name"), str):
                names.append(role["name"])
    return names


def _role_names(model: dict, more_roles) -> dict:
    names = [r.get("name") for r in model.get("roles") or [] if isinstance(r, dict)] + list(more_roles)
    return {str(name).lower(): str(name) for name in names if isinstance(name, str) and name}


def complete_packs(model: dict, catalog: dict, model_dir: Path | None = None, more_roles=()) -> tuple[dict, list]:
    """(the model, findings). The very same object when nothing was added.

    `pack-added` for a pack another one needs, `pack-role-bound` for a pack role the app declares under the same name,
    `pack-role-unbound` for one it does not. `more_roles` are role names the app declares outside model.json."""
    if not isinstance(model.get("packs"), list):
        return model, []
    by_id: dict[str, dict] = {}
    for entry in _entries(catalog):
        by_id.setdefault(str(entry["pack"]), entry)
    have = imported_ids(model, model_dir, catalog)

    def beside(need: str) -> bool:
        return model_dir is not None and (model_dir / "packs" / need / "pack.json").is_file()

    added: list[str] = []
    try:
        for pack in sorted(have & set(by_id)):
            added += pack_manage.needed_packs(pack, by_id, have | set(added), beside)
    except pack_manage.MissingNeed:
        return model, []   # the catalog cannot complete it: the resolver says what is missing, as it always did

    findings = []
    for need in added:
        owner = next(p for p in sorted(have) + added if need in map(str, by_id.get(p, {}).get("needs") or []))
        findings.append(_finding("pack-added", pack=need, neededBy=owner))

    provides = model.get("provides", {})
    bindings = provides.get("roleBindings", {}) if isinstance(provides, dict) else None
    new_bindings: dict[str, str] = {}
    if isinstance(bindings, dict):
        spelled, seen = _role_names(model, more_roles), set(bindings)
        for pack in sorted(have | set(added)):
            for role in map(str, by_id.get(pack, {}).get("roles") or []):
                if role in seen:
                    continue
                seen.add(role)
                if role.lower() in spelled:
                    new_bindings[role] = spelled[role.lower()]
                    findings.append(_finding("pack-role-bound", pack=pack, role=role, appRole=spelled[role.lower()]))
                else:
                    findings.append(_finding("pack-role-unbound", "warning", pack=pack, role=role))
    if not added and not new_bindings:
        return model, findings
    out = copy.deepcopy(model)
    out["packs"] = [*out["packs"], *({"from": by_id[need]["from"]} for need in added)]
    if new_bindings:
        out.setdefault("provides", {})["roleBindings"] = {**bindings, **new_bindings}
    return out, findings


def _builtin_pack(repo: Path, pack: str) -> str | None:
    """The text of the platform's own copy of a pack, or None when it has none (or the id is not a folder name)."""
    if not re.match(r"^[a-z][a-z0-9_-]*$", pack):
        return None
    try:
        return (repo / "NPDevContract" / "packs" / pack / "pack.json").read_text(encoding="utf-8")
    except OSError:
        return None


def sign_in(model: dict, other_texts, catalog, repo: Path) -> tuple[dict, str | None, list]:
    """(the model, the identity pack's text to write beside it or None, findings) for a NEW app.

    Records that belong to a person (`$user.id` in the model, in its other files, or in a pack it imports) need people
    who can be told apart: accounts. Accounts need the identity pack, which holds the password store."""
    imports = imported_ids(model, None, catalog)
    own = [json.dumps(model, ensure_ascii=False), *other_texts]
    of_packs = (_builtin_pack(repo, pack) or "" for pack in imports - {IDENTITY})
    if not any(_PERSON.search(text) for text in own) and not any(_PERSON.search(text) for text in of_packs):
        return model, None, []
    findings = [_finding(ACCOUNTS_CODE)]
    if IDENTITY in imports:
        return model, None, findings
    text = _builtin_pack(repo, IDENTITY)
    packs = model.get("packs", [])
    if text is None or not isinstance(packs, list):
        return model, None, []   # nothing to add it from: the app keeps signing in as before
    out = copy.deepcopy(model)
    if not any(isinstance(p, dict) and p.get("$ref") == IDENTITY_FILE for p in packs):
        out["packs"] = [*packs, {"$ref": IDENTITY_FILE, "as": IDENTITY}]
    return out, text, findings
