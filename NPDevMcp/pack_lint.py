"""Static lint for mistakes in model/pack JSON that the schema and semantic validators cannot see.

Pure functions over a parsed model (or wrapped pack) -- no I/O. The validation service appends these
diagnostics to the validator's own report, so an AI authoring a pack through the hosted validator is
told about them in the same answer. Every rule exists because a delivered pack really had the defect
(browser-AI wave 1, 2026-11-12); `docs/PACK_DESIGN.md` states the rules in prose.

Codes:
  LINT_OWNER_WRITE_NO_BLANK  (warning) own-record write rule, and nothing lets a create leave an owner field blank
  LINT_CHILD_LESS_RESTRICTED (warning) child readable by roles that cannot read its row-restricted parent
  LINT_DERIVED_OPTIONAL      (warning) derivedExpression over an optional number
  LINT_UNENFORCED_PROMISE    (warning) summary promises isolation/immutability with nothing enforcing it
  LINT_CASCADE_BYPASSES_RULE (warning) child guarded by access.delete / a parentField write rule sits under an onDelete cascade or nullify
  LINT_NON_ENGLISH           (warning) non-ASCII text (everything in a model is English; a label's own translations are not)

A model in several files: with `files` and `main`, the lint also reads what the author's own {"$ref": "file.json"} entries
name, and says which file a finding is about. What `packs` and `modules` bring is never read.
"""

from __future__ import annotations

import json
import re
from typing import Any

_OWNER_WRITE = re.compile(r"&&\s*(\w+)\s*==\s*\$user\.id")
_FILLS_OWNER = ("$user.id", "$user.actorId", "parentField(")  # a default that is the caller, or what the parent names
_ROW_RESTRICTED = re.compile(r"&&\s*\w+\s*==\s*(\$user\.id|false|true)")
_ROW_FILTER = re.compile(r"&&\s*\w+\s*==")
_IDENT = re.compile(r"[A-Za-z_]\w*")
_PROMISE = re.compile(r"separate|isolated|segregat|immutable|append-only|cannot be (edited|deleted)", re.I)
_NUMERIC = ("decimal", "integer")
_ROLE_TEST = re.compile(r"\s*\$user\.roles\.contains\(\s*(?:role\(\s*(?:'([^'\"]*)'|\"([^'\"]*)\")\s*\)|'([^'\"]*)'|\"([^'\"]*)\")\s*\)\s*")
_LABEL_KEYS = ("label", "shortLabel", "actionLabel")  # schema: localizableLabel
_LOCALE_TAG = re.compile(r"[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*")
_NOT_A_LOCAL_FILE = re.compile(r"[A-Za-z][A-Za-z0-9+.-]*:|[\\/]")
_END = object()


def _diag(severity: str, code: str, path: str, message: str, fix: str) -> dict:
    return {"severity": severity, "code": code, "path": path, "message": message, "suggestedFix": fix,
            "layer": "lint"}


def _named_file(item: Any, folder: str) -> "str | None":
    """The file a {"$ref": "x.json"} entry names, as a path from the model's folder; None when it names none."""
    if not isinstance(item, dict) or list(item) != ["$ref"]:
        return None
    ref = item["$ref"]
    if not isinstance(ref, str) or not ref.lower().endswith(".json") or _NOT_A_LOCAL_FILE.match(ref):
        return None
    out: "list[str]" = []
    for part in (folder + ref).replace("\\", "/").split("/"):
        if part == "..":
            if not out:
                return None
            out.pop()
        elif part not in ("", "."):
            out.append(part)
    return "/".join(out)


def _fragment(files: dict, path: "str | None") -> "dict | None":
    """What a file of the author holds; None when it did not come, is no JSON object or is a pack."""
    def refuse(name: str) -> None:
        raise ValueError(name)

    text = files.get(path) if path else None
    try:
        content = json.loads(text, parse_constant=refuse) if isinstance(text, str) else None
    except (ValueError, RecursionError):
        return None
    return content if isinstance(content, dict) and not isinstance(content.get("pack"), str) else None


def _spliced(items: list, key: str, files: dict, main: str, origin: dict) -> list:
    """`items` with the $ref entries replaced as the DSL composes them: a file with a list of the same name gives its entries
    (their own $refs count from its folder), any other file is one entry. A file is read once, so a cycle ends."""
    out: list = []
    seen = {main}
    waiting = [(iter(items), main[:main.rfind("/") + 1], "")]
    while waiting:
        entries, folder, source = waiting[-1]
        item = next(entries, _END)
        if item is _END:
            waiting.pop()
            continue
        path = _named_file(item, folder)
        content = None if path in seen else _fragment(files, path)
        if content is None:
            out.append(item)
            if source and isinstance(item, dict):
                origin[id(item)] = source
            continue
        seen.add(path)
        if isinstance(content.get(key), list):
            waiting.append((iter(content[key]), path[:path.rfind("/") + 1], path))
        else:
            out.append(content)
            origin[id(content)] = path
    return out


def _with_fragments(model: dict, files: "dict | None", main: str) -> "tuple[dict, dict]":
    """(the model with the author's own files put in, the file of each entry that came from one, by id())."""
    origin: dict = {}
    if not isinstance(files, dict) or not files:
        return model, origin
    whole = dict(model)
    for key, value in model.items():
        if key not in ("packs", "modules") and isinstance(value, list):
            whole[key] = _spliced(value, key, files, main, origin)
    back = model.get("backOffice")
    if isinstance(back, dict) and isinstance(back.get("pages"), list):
        whole["backOffice"] = dict(back, pages=_spliced(back["pages"], "guidePages", files, main, origin))
    return whole, origin


def _concepts(model: dict) -> "list[dict]":
    raw = model.get("concepts")
    return [c for c in raw if isinstance(c, dict) and isinstance(c.get("name"), str)] if isinstance(raw, list) else []


def _fields(concept: dict) -> "list[dict]":
    raw = concept.get("fields")
    return [f for f in raw if isinstance(f, dict) and isinstance(f.get("name"), str)] if isinstance(raw, list) else []


def _access(concept: dict, key: str) -> str:
    acc = concept.get("access")
    value = acc.get(key) if isinstance(acc, dict) else None
    return value if isinstance(value, str) else ""


def _filled_by_default(field: dict) -> bool:
    """Every create path puts a field's own default in before the row check (a literal `default` wins over the expression)."""
    expression = field.get("defaultExpression")
    return field.get("default") is None and isinstance(expression, str) and any(one in expression for one in _FILLS_OWNER)


def _owner_write(concept: dict, out: list) -> None:
    """One own-record field that a create may leave blank is enough: the others then name somebody who is set later (a courier,
    a merchant), and "== null" for them would open every unassigned row to that role."""
    write = _access(concept, "write")
    declared = {f["name"]: f for f in _fields(concept)}
    owners = sorted(set(_OWNER_WRITE.findall(write)))
    if any(_filled_by_default(declared.get(fld, {})) or re.search(rf"\b{re.escape(fld)}\s*==\s*null", write)
           for fld in owners):
        return
    for fld in owners:
        if fld not in declared and "specializes" in concept:
            continue  # an inherited field: its default cannot be read here
        out.append(_diag(
            "warning", "LINT_OWNER_WRITE_NO_BLANK", f"/concepts/{concept['name']}/access/write",
            f"{concept['name']}.access.write requires '{fld} == $user.id', and nothing lets a create leave {fld} blank: {fld} "
            f"has no defaultExpression $user.id and the rule has no '{fld} == null', so such a create is refused.",
            f"If that role creates its own records, give {fld} defaultExpression $user.id. If somebody else sets {fld} "
            f"afterwards, nothing is wrong. Adding '{fld} == null' also lets the role change rows that have no {fld}."))


def _terms(rule: str, operator: str) -> "list[str]":
    """The parts of a rule between the `operator`s that stand outside brackets and quotes."""
    parts: "list[str]" = []
    depth, quote, start, at = 0, "", 0, 0
    while at < len(rule):
        ch = rule[at]
        if quote:
            if ch == "\\":
                at += 1
            elif ch == quote:
                quote = ""
        elif ch in "'\"":
            quote = ch
        elif ch in "([":
            depth += 1
        elif ch in ")]":
            depth -= 1
        elif depth == 0 and rule.startswith(operator, at):
            parts.append(rule[start:at])
            start = at = at + len(operator)
            continue
        at += 1
    parts.append(rule[start:])
    return parts


def _role(term: str) -> "str | None":
    """The role that a term asks for and nothing else, else None."""
    found = _ROLE_TEST.fullmatch(term)
    if not found:
        return None
    logical, logical_too, plain, plain_too = found.groups()
    if plain is None and plain_too is None:
        return "role " + (logical if logical is not None else logical_too)
    return plain if plain is not None else plain_too


def _shows_no_hidden_row(parent_read: str, child_read: str) -> bool:
    """True when every way of reading the child goes through a role that reads every row of the parent."""
    if not child_read or "?" in parent_read + child_read:  # a ternary or ?? binds looser than ||
        return False
    every_row = {_role(term) for term in _terms(parent_read, "||")} - {None}
    return all(any(_role(part) in every_row for part in _terms(term, "&&")) for term in _terms(child_read, "||"))


def _children(model: dict, concept: dict, out: list) -> None:
    if not _ROW_RESTRICTED.search(_access(concept, "read")):
        return
    for child in _concepts(model):
        for fld in _fields(child):
            ref = fld.get("reference")
            if fld.get("type") != "reference" or not isinstance(ref, dict) or ref.get("target") != concept["name"]:
                continue
            if _ROW_FILTER.search(_access(child, "read")) \
                    or _shows_no_hidden_row(_access(concept, "read"), _access(child, "read")):
                continue
            out.append(_diag(
                "warning", "LINT_CHILD_LESS_RESTRICTED", f"/concepts/{child['name']}/access/read",
                f"{child['name']} points to {concept['name']}, whose read rule restricts rows, but {child['name']} has no row "
                f"restriction of its own: anyone who may read {child['name']} sees children of rows they cannot see.",
                f"Copy the restricting field (owner login or flag) onto {child['name']} and use it in its access.read, "
                f"or state the limit in metadata.reviewNotes."))


def _derived(concept: dict, out: list) -> None:
    fields = {f["name"]: f for f in _fields(concept)}
    for fld in fields.values():
        expr = fld.get("derivedExpression")
        if not isinstance(expr, str):
            continue
        for name in dict.fromkeys(_IDENT.findall(expr)):
            used = fields.get(name)
            if used and not used.get("required") and used.get("type") in _NUMERIC and "default" not in used \
                    and "defaultExpression" not in used:
                out.append(_diag(
                    "warning", "LINT_DERIVED_OPTIONAL", f"/concepts/{concept['name']}/fields/{fld['name']}",
                    f"{concept['name']}.{fld['name']} derivedExpression uses optional number '{name}': an empty value makes "
                    f"the result null or an error.",
                    f"Make '{name}' required with default 0, or guard the expression."))


def _cascade(model: dict, concept: dict, out: list) -> None:
    """REG-364: a database cascade deletes (nullify rewrites) child rows WITHOUT their own row rules. A parent with its
    own access.delete is the fix this finding asks for: who may delete the parent decides for its children too."""
    guard = "access.delete" if _access(concept, "delete") else (
        "the parentField rule in access.write" if "parentField(" in _access(concept, "write") else "")
    if not guard:
        return
    guarded = [c.get("name") for c in _concepts(model) if _access(c, "delete")]
    for fld in _fields(concept):
        ref = fld.get("reference")
        on_delete = ref.get("onDelete") if isinstance(ref, dict) else None
        if on_delete in ("cascade", "nullify") and ref.get("target") not in guarded:
            target = ref.get("target")
            out.append(_diag(
                "warning", "LINT_CASCADE_BYPASSES_RULE", f"/concepts/{concept['name']}/fields/{fld['name']}",
                f"{concept['name']}: {guard} is not consulted when {target} is deleted (onDelete {on_delete}: the database "
                f"{'deletes' if on_delete == 'cascade' else 'rewrites'} the {concept['name']} rows).",
                f"Guard {target} with access.delete, or use onDelete restrict."))


def _promise(model: dict, out: list) -> None:
    meta = model.get("metadata")
    summary = meta.get("summary") if isinstance(meta, dict) else None
    if not isinstance(summary, str):
        return
    for sentence in summary.split(". "):
        if _PROMISE.search(sentence):
            out.append(_diag(
                "warning", "LINT_UNENFORCED_PROMISE", "/metadata/summary",
                f"The summary claims '{sentence[:80]}'. Make sure an access rule, invariant or terminal lifecycle state "
                f"enforces it; a reviewNotes sentence does not.",
                "Enforce it in the model, or reword the summary to say what the model really does."))
            return


def _translations(key: "str | None", value: dict) -> "set[str]":
    """The entries of a translated label that hold another language: {"default": "Refund", "pt-BR": ...}."""
    if key not in _LABEL_KEYS or not isinstance(value.get("default"), str):
        return set()
    return {tag for tag, said in value.items()
            if isinstance(said, str) and _LOCALE_TAG.fullmatch(tag) and tag.split("-")[0].lower() != "en"}


def _language(model: Any, origin: dict, out: list) -> None:
    def walk(value: Any, path: str, key: "str | None", source: str) -> bool:
        source = origin.get(id(value), source)
        if isinstance(value, str):
            for ch in value:
                if ord(ch) > 127:
                    out.append(_diag(
                        "warning", "LINT_NON_ENGLISH", path or "/",
                        f"Non-ASCII character U+{ord(ch):04X} in '{value[:60]}'. Everything in a model is English and "
                        f"unaccented." + (f" (in {source})" if source else ""),
                        "Translate it (for example 'correction letter (CC-e)', 'refund'). Only a label holds another language, "
                        "beside the English one: {\"default\": \"Refund\", \"pt-BR\": \"Reembolso\"}."))
                    return True
        elif isinstance(value, dict):
            translated = _translations(key, value)
            for name, item in value.items():
                if name not in translated and walk(item, f"{path}/{name}", name, source):
                    return True
        elif isinstance(value, list):
            for index, item in enumerate(value):
                if walk(item, f"{path}/{index}", None, source):
                    return True
        return False

    walk(model, "", None, "")


def lint_model(model: Any, files: "dict[str, str] | None" = None, main: str = "model.json") -> "list[dict]":
    """All lint diagnostics for one parsed model, in a stable order. Never raises on odd shapes. `files`: for a model in
    several files, each one's text under its path from the model's folder; `main` is the model among them."""
    if not isinstance(model, dict):
        return []
    model, origin = _with_fragments(model, files, main)
    out: "list[dict]" = []
    for concept in _concepts(model):
        _owner_write(concept, out)
        _children(model, concept, out)
        _derived(concept, out)
        _cascade(model, concept, out)
    _promise(model, out)
    if origin:
        where: dict = {}
        for concept in _concepts(model):
            where.setdefault(concept["name"], origin.get(id(concept)))
        for finding in out:
            parts = finding["path"].split("/")
            if len(parts) > 2 and parts[1] == "concepts" and where.get(parts[2]):
                finding["message"] += f" (in {where[parts[2]]})"
    _language(model, origin, out)
    return out


def merge_into_report(report: dict, diagnostics: "list[dict]") -> dict:
    """Return a copy of a validation report with the lint diagnostics appended and the summary/status recomputed."""
    if not diagnostics:
        return report
    merged = dict(report)
    merged["diagnostics"] = [d for d in (report.get("diagnostics") or []) if isinstance(d, dict)] + diagnostics
    summary = dict(report.get("summary") if isinstance(report.get("summary"), dict) else {})
    summary["errors"] = int(summary.get("errors", 0) or 0) + sum(1 for d in diagnostics if d["severity"] == "error")
    summary["warnings"] = int(summary.get("warnings", 0) or 0) + sum(1 for d in diagnostics if d["severity"] == "warning")
    merged["summary"] = summary
    merged["status"] = "failed" if summary["errors"] else ("warning" if summary["warnings"] else "passed")
    return merged
