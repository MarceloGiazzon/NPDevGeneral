"""`npdev pack new` and `npdev pack lint`: start a reusable part, and ask before publishing what the publish gate will say.

`new` writes the smallest pack that is already publishable: one record type, each person sees and changes only their own.
`lint` does not restate the publish gate's rules (two lists drift apart): it calls `npdev pack push`'s own check
(`npdev_pack_push.check_pack`: secrets, bindings, NPDev-owned fields, size, the version bump, and a probe application the
model validator must accept) against no catalog, or against the clone named with --npr-checkout, and adds the access lint.
Nothing is written to any catalog and nothing is published.
"""
from __future__ import annotations

import json
import re
import tempfile
from pathlib import Path

import npdev_pack_push as push
import npdev_pack_workshop as ws

# the workshop's rule, stricter than pack.schema.json (which also allows '_'): a pack it cannot ingest is a dead end
PACK_ID = ws.PACK_ID
CONCEPT_NAME = re.compile(r"^[A-Z][A-Za-z0-9]*$")


class PackAuthorError(Exception):
    """A refusal the person can act on (exit 1: nothing was checked or written)."""


def _words(pack_id: str) -> list[str]:
    return [part for part in pack_id.split("-") if part]


def skeleton(pack_id: str, *, concept: str | None = None, description: str | None = None, author: str | None = None) -> dict:
    """The pack.json `pack new` writes."""
    if not PACK_ID.match(pack_id or ""):
        raise PackAuthorError(f"'{pack_id}' is not a part name: use small letters, digits and '-', starting with a letter "
                              f"(for example expense-claims)")
    words = _words(pack_id)
    concept = concept or "".join(word[:1].upper() + word[1:] for word in words) + "Item"
    if not CONCEPT_NAME.match(concept):
        raise PackAuthorError(f"'{concept}' is not a record type name: start with a capital letter, letters and digits only")
    title = " ".join(words).capitalize()
    text = description or (f"{title}: a list each signed-in person keeps. A person sees and changes only their own entries; "
                           f"an administrator sees all of them.")
    pack = {"dslVersion": "3.0.0", "pack": pack_id, "version": "1.0.0", "description": text, "category": "other"}
    if author:
        pack["author"] = author
    mine = "$user.roles.contains('ADMIN') || ownerId == $user.id"
    pack["metadata"] = {"summary": text}
    pack["concepts"] = [{
        "name": concept,
        "ui": {"label": title},
        "access": {"read": mine, "write": mine},
        "fields": [
            {"name": "id", "type": "uuid", "id": True, "required": True},
            {"name": "name", "type": "string", "ui": {"label": "Name"}, "required": True, "maxLength": 120},
            # filled with the signed-in person before the access rules run, so a blank create is accepted
            {"name": "ownerId", "type": "string", "ui": {"label": "Owner"}, "defaultExpression": "$user.id", "maxLength": 120},
        ],
    }]
    return pack


def create(pack_id: str, out_dir: Path, **options) -> Path:
    """Write <out_dir>/<pack_id>/pack.json (the layout `pack export` uses). Never overwrites."""
    pack = skeleton(pack_id, **options)
    path = Path(out_dir).expanduser().resolve() / pack_id / "pack.json"
    if path.exists():
        raise PackAuthorError(f"{path} already exists; nothing was written")
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(pack, indent=2) + "\n", encoding="utf-8")
    except OSError as exc:
        raise PackAuthorError(f"cannot write {path}: {exc}") from None
    return path


def lint(cli, target: Path, *, npr_checkout: Path | None = None, validate=None) -> dict:
    """{"ok", "pack", "errors", "warnings", "versionChecked"} -- errors are what the publish gate or the access lint refuse."""
    target = Path(target).expanduser().resolve()
    path = target / "pack.json" if target.is_dir() else target
    if not path.is_file() or path.name != "pack.json":
        raise PackAuthorError(f"{target}: give a pack.json file, or the folder that holds one")
    checkout = Path(npr_checkout).expanduser().resolve() if npr_checkout else None
    if checkout is not None and not checkout.is_dir():
        raise PackAuthorError(f"{checkout} is not a folder (--npr-checkout is your clone of the catalog)")
    if validate is None:
        import npdev_relay_engine as engine

        validate = engine.run_validation
    with tempfile.TemporaryDirectory(prefix="npdev-pack-lint-") as tmp:
        empty = Path(tmp) / "no-catalog"
        pack, _previous, errors, _report = push.check_pack(cli, path.parent, checkout or empty, Path(tmp) / "work", validate)
        errors = list(errors)
    if pack is not None and checkout is not None:
        refusal = push.immutable_problem(cli, path.parent, checkout, pack)
        if refusal:
            errors.append(refusal)
    warnings: list[str] = []
    if pack is not None:
        lint_errors, warnings = ws.lint_pack(path)
        errors += [line for line in lint_errors if line not in errors]
    return {"ok": not errors, "pack": str(path), "errors": errors, "warnings": warnings, "versionChecked": checkout is not None}
