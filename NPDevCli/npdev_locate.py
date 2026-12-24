"""Where a validator diagnostic is: file, line, column and a snippet with a caret.

The Java validator names a node by path inside the COMPOSED model (`$ref` fragments spliced, packs and modules merged):
`$.concepts[0].fields[1].type` for a schema error, `concepts[Customer].fields[id]` for a semantic one. This module
rebuilds that composition keeping every node's file and position. The rule everywhere: never a wrong location -- when
the node cannot be identified for certain, the location is left out (or, when the enclosing element IS certain, points
at it and says `"precision": "enclosing"`). Stdlib only; no Java change.
"""

from __future__ import annotations

import bisect
import json
import os
import re
from json.decoder import scanstring
from pathlib import Path

import npdev_jsonschema

SCHEMAS = Path(__file__).resolve().parent.parent / "NPDevContract" / "schemas"
_UNKNOWN = object()
MAX_DEPTH = 200
MAX_INCLUDE_DEPTH = 32
MAX_FILES = 512
SNIPPET_WIDTH = 100
NON_ERROR_SNIPPETS = 10

# pack/context keys that are not model arrays (`fragments` is composed on its own, after the pack's own arrays)
_NOT_CONTENT = frozenset({"packs", "modules", "requires", "migrations", "imports", "fragments", "private",
                          "extensionPoints"})
# kinds whose `name` a pack does NOT qualify (ModelSourceResolver.mergeQualifiedNonConceptArrays)
_UNQUALIFIED = frozenset({"experiences", "sequences", "screens", "seeds", "fieldConventions"})

_WS = re.compile(r"[ \t\r\n]*")
_NUMBER = re.compile(r"-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?")


class JsonSyntax(Exception):
    def __init__(self, message: str, offset: int):
        super().__init__(message)
        self.offset = offset


class Doc:
    def __init__(self, path: Path, text: str):
        self.path = path
        self.text = text
        self.starts = [0] + [m.end() for m in re.finditer("\n", text)]
        self.root: Node | None = None
        self.error: JsonSyntax | None = None

    def line_col(self, offset: int) -> tuple[int, int]:
        offset = max(0, min(offset, len(self.text)))
        line = bisect.bisect_right(self.starts, offset) - 1
        return line + 1, offset - self.starts[line] + 1

    def line_text(self, line: int) -> str:
        start = self.starts[line - 1]
        end = self.starts[line] - 1 if line < len(self.starts) else len(self.text)
        return self.text[start:end].rstrip("\r")


class Node:
    __slots__ = ("doc", "start", "end", "value", "keys")

    def __init__(self, doc: Doc | None, start: int, end: int, value, keys=None):
        self.doc, self.start, self.end, self.value, self.keys = doc, start, end, value, keys

    def get(self, key: str):
        return self.value.get(key) if isinstance(self.value, dict) else None

    def text_of(self, key: str) -> str | None:
        child = self.get(key)
        return child.value if child is not None and isinstance(child.value, str) else None


def parse_document(doc: Doc) -> Node:
    """A position-keeping JSON reader. Raises JsonSyntax. Content after the first value is ignored (as Jackson does)."""
    text = doc.text

    def ws(i: int) -> int:
        return _WS.match(text, i).end()

    def string(i: int) -> tuple[str, int]:
        try:
            return scanstring(text, i + 1)
        except (ValueError, IndexError) as exc:
            raise JsonSyntax(getattr(exc, "msg", "bad string"), getattr(exc, "pos", i)) from None

    def value(i: int, depth: int) -> Node:
        if depth > MAX_DEPTH:
            raise JsonSyntax("nesting too deep", i)
        i = ws(i)
        if i >= len(text):
            raise JsonSyntax("unexpected end of file", i)
        ch = text[i]
        if ch == "{":
            members: dict = {}
            keys: dict = {}
            j = ws(i + 1)
            if text[j:j + 1] == "}":
                return Node(doc, i, j + 1, members, keys)
            while True:
                if text[j:j + 1] != '"':
                    raise JsonSyntax("expected a property name in double quotes", j)
                name, after = string(j)
                keys[name] = j
                k = ws(after)
                if text[k:k + 1] != ":":
                    raise JsonSyntax("expected ':' after the property name", k)
                child = value(k + 1, depth + 1)
                members[name] = child
                k = ws(child.end)
                if text[k:k + 1] == "}":
                    return Node(doc, i, k + 1, members, keys)
                if text[k:k + 1] != ",":
                    raise JsonSyntax("expected ',' or '}'", k)
                j = ws(k + 1)
        if ch == "[":
            items: list = []
            j = ws(i + 1)
            if text[j:j + 1] == "]":
                return Node(doc, i, j + 1, items)
            while True:
                child = value(j, depth + 1)
                items.append(child)
                k = ws(child.end)
                if text[k:k + 1] == "]":
                    return Node(doc, i, k + 1, items)
                if text[k:k + 1] != ",":
                    raise JsonSyntax("expected ',' or ']'", k)
                j = k + 1
        if ch == '"':
            s, end = string(i)
            return Node(doc, i, end, s)
        for word, val in (("true", True), ("false", False), ("null", None)):
            if text.startswith(word, i):
                return Node(doc, i, i + len(word), val)
        number = _NUMBER.match(text, i)
        if number:
            raw = number.group()
            return Node(doc, i, number.end(), float(raw) if any(c in raw for c in ".eE") else int(raw))
        raise JsonSyntax("unexpected character", i)

    return value(0, 0)


class Entry:
    __slots__ = ("node", "qualifier")

    def __init__(self, node: Node, qualifier: str | None):
        self.node, self.qualifier = node, qualifier

    def full_name(self) -> str | None:
        name = self.node.text_of("name")
        if name is None:
            return None
        return f"{self.qualifier}::{name}" if self.qualifier else name


class Composition:
    """The composed model as lists of entries that remember their file.

    order="java" reproduces ModelSourceResolver (admin experience last, pack dependencies before dependents);
    order="python" reproduces npdev_cli.resolve_split_model (what `validate --structural-only` checks).
    """

    def __init__(self, model_path: Path, order: str = "java"):
        self.path = Path(model_path).resolve()
        self.root_dir = self.path.parent
        self.order = order
        self.docs: dict[Path, Doc] = {}
        self.arrays: dict[str, list[Entry]] = {}
        self.root_count: dict[str, int] = {}
        self.broken_at: dict[str, int] = {}
        self.contributors: dict[str, int] = {}
        self.incomplete = False   # some contribution could not be read (missing file, remote pack)
        self.dependencies = False  # a pack depends on another: pack-contributed indices must also show the defect
        self.schema_checked: list[Node] = []   # pack/context files, in the order Java validates each one alone
        self._invalid = _UNKNOWN
        self.root = self._load(self.path)
        if self.root is not None and isinstance(self.root.value, dict):
            self._compose()

    # ------------------------------------------------------------------ files
    def _load(self, path: Path) -> Node | None:
        doc = self.docs.get(path)
        if doc is None:
            if len(self.docs) >= MAX_FILES:
                return None
            try:
                text = path.read_bytes().decode("utf-8-sig")
            except (OSError, UnicodeDecodeError):
                return None
            doc = self.docs[path] = Doc(path, text)
            try:
                doc.root = parse_document(doc)
            except JsonSyntax as exc:
                doc.error = exc
        return doc.root

    def _target(self, ref: str, referencing: Path) -> Path | None:
        """The file a $ref names, only when it stays inside the model's directory (the resolver's own rule, and it
        keeps a diagnostic from quoting an unrelated file)."""
        ref = ref.replace("\\", "/")
        if re.match(r"^[a-zA-Z][a-zA-Z0-9+.-]*:", ref) or os.path.isabs(ref):
            return None
        try:
            target = (referencing.parent / ref).resolve()
        except OSError:
            return None
        return target if self.root_dir in target.parents else None

    def _splice(self, key: str, node: Node, referencing: Path, out: list, stack: tuple) -> None:
        if not isinstance(node.value, list):
            return
        for item in node.value:
            ref = item.text_of("$ref") if isinstance(item.value, dict) and len(item.value) == 1 else None
            if ref is None:
                out.append(item)
                continue
            target = self._target(ref, referencing)
            child = None
            if target is not None and target not in stack and len(stack) < MAX_INCLUDE_DEPTH:
                child = self._load(target)
            if child is None:
                self.incomplete = True
                self.broken_at.setdefault(key, len(out))
                out.append(item)
                continue
            inner = child.get(key)
            if inner is not None and isinstance(inner.value, list):
                self._splice(key, inner, target, out, stack + (target,))
            else:
                out.append(child)

    # ------------------------------------------------------------------ composition
    def _compose(self) -> None:
        root = self.root
        for key, node in root.value.items():
            if key not in ("packs", "modules") and isinstance(node.value, list):
                items: list = []
                self._splice(key, node, self.path, items, (self.path,))
                self.arrays[key] = [Entry(n, None) for n in items]
                self.root_count[key] = len(items)

        admin = None
        root_pages: list = []
        experiences = self.arrays.get("experiences", [])
        for entry in experiences:
            if entry.node.get("admin") is not None:
                admin = entry
                pages = entry.node.get("admin").get("pages")
                if pages is not None:
                    self._splice("guidePages", pages, entry.node.doc.path, root_pages, (self.path,))
                break
        if admin is not None and self.order == "java":
            experiences.remove(admin)
            self.root_count["experiences"] = len(experiences)

        pack_pages: list = []
        self._packs(pack_pages)
        self._modules(pack_pages)

        if admin is None and not pack_pages:
            return
        pages = root_pages + [e.node for e in pack_pages]
        if admin is None:
            block = Node(None, 0, 0, {"pages": Node(None, 0, 0, pages)}, {})
            admin = Entry(Node(None, 0, 0, {"admin": block}, {}), None)
        else:
            old_block = admin.node.get("admin")
            block_value = dict(old_block.value) if isinstance(old_block.value, dict) else {}
            old_pages = block_value.get("pages")
            if pages or old_pages is not None:
                anchor = old_pages or old_block
                block_value["pages"] = Node(anchor.doc, anchor.start, anchor.end, pages)
            keys = dict(old_block.keys or {})
            block = Node(old_block.doc, old_block.start, old_block.end, block_value, keys)
            value = dict(admin.node.value)
            value["admin"] = block
            replaced = Entry(Node(admin.node.doc, admin.node.start, admin.node.end, value, admin.node.keys),
                             admin.qualifier)
            if self.order != "java":
                entries = self.arrays["experiences"]
                entries[entries.index(admin)] = replaced
                return
            admin = replaced
        self.arrays.setdefault("experiences", []).append(admin)

    def _packs(self, pack_pages: list) -> None:
        packs = self.root.get("packs")
        if packs is None or not isinstance(packs.value, list):
            return
        seen: set = set()
        pending: list = []
        for entry in packs.value:
            ref = entry.text_of("$ref")
            target = self._target(ref, self.path) if ref else None
            content = self._load(target) if target else None
            if content is None or not isinstance(content.value, dict):
                self.incomplete = True
                continue
            pending.append((target, content, entry.text_of("as") or content.text_of("pack")))
            self.schema_checked.append(content)
        aliases = {target: qualifier for target, _content, qualifier in pending}
        ids: dict = {}

        def add(target: Path, content: Node, depth: int) -> None:
            """Java merges a pack's dependencies before the pack itself (post-order, declaration order)."""
            if target in seen or depth > MAX_INCLUDE_DEPTH:
                return
            seen.add(target)
            qualifier = aliases.get(target) or content.text_of("pack")
            if target not in aliases and ids.setdefault(content.text_of("pack"), target) != target:
                self.incomplete = True   # two files for one pack id: version selection picks, not this module
            dependencies = content.get("packs")
            if self.order == "java" and dependencies is not None and isinstance(dependencies.value, list):
                for dependency in dependencies.value:
                    self.dependencies = True
                    ref = dependency.text_of("$ref")
                    child_path = self._target(ref, target) if ref else None
                    child = self._load(child_path) if child_path else None
                    if child is None or not isinstance(child.value, dict):
                        self.incomplete = True
                    else:
                        if child not in self.schema_checked:
                            self.schema_checked.append(child)
                        add(child_path, child, depth + 1)
            self._contribute(content, target, qualifier, pack_pages)

        for target, content, _qualifier in pending:
            add(target, content, 0)

    def _modules(self, pack_pages: list) -> None:
        modules = self.root.get("modules")
        if modules is None or not isinstance(modules.value, list):
            return
        for entry in modules.value:
            ref = entry.text_of("$ref")
            target = self._target(ref, self.path) if ref else None
            content = self._load(target) if target else None
            if content is None or not isinstance(content.value, dict):
                self.incomplete = True
                continue
            self.schema_checked.append(content)
            self._contribute(content, target, entry.text_of("name"), pack_pages)

    def _contribute(self, content: Node, path: Path, qualifier: str | None, pack_pages: list) -> None:
        collected: dict[str, list] = {}
        files = [(content, path)]
        fragments = content.get("fragments")
        for entry in fragments.value if fragments is not None and isinstance(fragments.value, list) else []:
            ref = entry.text_of("$ref")
            target = self._target(ref, path) if ref else None
            fragment = self._load(target) if target else None
            if fragment is None or not isinstance(fragment.value, dict):
                self.incomplete = True
            else:
                files.append((fragment, target))
        for source, source_path in files:
            for key, node in source.value.items():
                if key not in _NOT_CONTENT and isinstance(node.value, list):
                    self._splice(key, node, source_path, collected.setdefault(key, []), (path, source_path))
        for key, items in collected.items():
            if key == "experiences":
                for item in items:
                    admin = item.get("admin")
                    pages = admin.get("pages") if admin is not None else None
                    if pages is not None:
                        found: list = []
                        self._splice("guidePages", pages, item.doc.path, found, (path,))
                        pack_pages.extend(Entry(n, qualifier) for n in found)
                items = [i for i in items if i.get("admin") is None]
            if not items:
                continue
            self.contributors[key] = self.contributors.get(key, 0) + 1
            target = self.arrays.setdefault(key, [])
            self.root_count.setdefault(key, 0)
            for item in items:
                screen = key == "screens" and (item.get("admin") is not None or item.get("panel") is not None)
                target.append(Entry(item, qualifier if screen or key not in _UNQUALIFIED else None))

    # ------------------------------------------------------------------ per-file schema stage
    def invalid_file(self):
        """Java checks every pack/context file alone (pack.schema.json) before it checks the composed model, and reports
        paths RELATIVE TO THAT FILE. Returns (node, [error path, ...]) of the first failing file, None when all pass, or
        _UNKNOWN when this cannot be decided here."""
        if self._invalid is not _UNKNOWN or not self.schema_checked:
            return self._invalid if self.schema_checked else None
        try:
            schema = _pack_schema()
            result = None
            for node in self.schema_checked:
                errors = npdev_jsonschema.validate(schema, _plain(node))
                if errors:
                    result = (node, [pointer_segments(e.get("path") or "/") for e in errors])
                    break
        except (OSError, ValueError, KeyError, RecursionError, npdev_jsonschema.UnsupportedSchema):
            return _UNKNOWN
        self._invalid = result
        return result

    # ------------------------------------------------------------------ index trust
    def index_certain(self, key: str, index: int) -> bool:
        if key in self.broken_at and index > self.broken_at[key]:
            return False
        if key == "propertyScopes" and self.contributors.get(key):
            return False   # a pack scope is inserted in front of the model's root scope
        if index < self.root_count.get(key, 0) and not (key == "experiences" and self.order == "java"
                                                        and self.incomplete):
            return True
        return not self.incomplete


def _plain(node: Node):
    if isinstance(node.value, dict):
        return {k: _plain(v) for k, v in node.value.items()}
    if isinstance(node.value, list):
        return [_plain(v) for v in node.value]
    return node.value


def _pack_schema() -> dict:
    """pack.schema.json with model.schema.json's definitions inlined (the stdlib validator follows local $ref only)."""
    def local(node, from_model: bool):
        if isinstance(node, dict):
            out = {}
            for key, value in node.items():
                if key == "$ref" and isinstance(value, str) and (
                        value.startswith("model.schema.json#/$defs/") or (from_model and value.startswith("#/$defs/"))):
                    out[key] = "#/$defs/model:" + value.split("#/$defs/", 1)[1]
                else:
                    out[key] = local(value, from_model)
            return out
        if isinstance(node, list):
            return [local(v, from_model) for v in node]
        return node

    pack = json.loads((SCHEMAS / "pack.schema.json").read_text(encoding="utf-8"))
    model = json.loads((SCHEMAS / "model.schema.json").read_text(encoding="utf-8"))
    merged = local(pack, False)
    merged["$defs"] = {**merged.get("$defs", {}),
                       **{f"model:{name}": local(value, True) for name, value in model.get("$defs", {}).items()}}
    return merged


# ---------------------------------------------------------------------- paths
def parse_path(path: str) -> list[tuple[str, object]] | None:
    """`$.a[0].b['c d']` or `concepts[Name].fields[x]` -> [("k", "a"), ("i", 0), ...]; None when unreadable."""
    text = path.strip()
    if text.startswith("$"):
        text = text[1:]
    segments: list = []
    i = 0
    while i < len(text):
        if text[i] == ".":
            i += 1
            continue
        if text[i] == "[":
            depth, j = 1, i + 1
            while j < len(text) and depth:
                depth += {"[": 1, "]": -1}.get(text[j], 0)
                j += 1
            if depth:
                return None
            inner = text[i + 1:j - 1]
            if inner.isdigit():
                segments.append(("i", int(inner)))
            elif len(inner) >= 2 and inner[0] == "'" and inner[-1] == "'":
                segments.append(("k", inner[1:-1].replace("\\'", "'")))
            else:
                segments.append(("n", inner))
            i = j
            continue
        match = re.compile(r"[^.\[]+").match(text, i)
        segments.append(("k", match.group()))
        i = match.end()
    return segments


def pointer_segments(pointer: str) -> list[tuple[str, object]]:
    out: list = []
    for part in pointer.split("/"):
        if part:
            part = part.replace("~1", "/").replace("~0", "~")
            out.append(("i", int(part)) if part.isdigit() else ("k", part))
    return out


class Target:
    """A node to point at: `offset` inside `node.doc`; `exact` False = the enclosing element."""

    def __init__(self, node: Node, offset: int | None = None, exact: bool = True):
        self.node, self.exact = node, exact
        self.offset = node.start if offset is None else offset


def _anchor(node: Node) -> int:
    """Where to point for "this object": its `name` when it spans lines (a lone `{` identifies nothing)."""
    if isinstance(node.value, dict) and node.doc is not None and "name" in (node.keys or {}):
        if "\n" in node.doc.text[node.start:node.end]:
            return node.keys["name"]
    return node.start


def _step(node: Node, segment: tuple, duplicate: bool):
    """The child `segment` names, plus the offset of the key that led there (objects only)."""
    kind, key = segment
    if kind == "k" and isinstance(node.value, dict):
        child = node.value.get(key)
        return child, (node.keys or {}).get(key)
    if kind == "i" and isinstance(node.value, list):
        return (node.value[key], None) if key < len(node.value) else (None, None)
    if kind == "n":
        if isinstance(node.value, dict):   # e.g. properties keyed by name
            return node.value.get(key), (node.keys or {}).get(key)
        if isinstance(node.value, list):
            found = [c for c in node.value if c.text_of("name") == key or c.value == key]
            if not found:   # an invariant without a name is called by its type
                found = [c for c in node.value if c.text_of("type") == key]
            if len(found) == 1:
                return found[0], None
            if duplicate and len(found) > 1:
                return found[1], None
    return None, None


def _walk(node: Node, segments: list, duplicate: bool = False) -> tuple[Node, int | None, int]:
    """(deepest node reached, its key offset, segments NOT reached)."""
    key_offset = None
    for done, segment in enumerate(segments):
        child, offset = _step(node, segment, duplicate)
        if child is None or child.doc is None:
            return node, key_offset, len(segments) - done
        node, key_offset = child, offset
    return node, key_offset, 0


def _type_name(value) -> str:
    if isinstance(value, bool):
        return "boolean"
    if value is None:
        return "null"
    return {dict: "object", list: "array", str: "string", int: "integer", float: "number"}.get(type(value), "")


def _schema_focus(node: Node, code: str, key: str | None, message: str) -> Target | None:
    """Does `node` show the defect the schema message describes? A Target on the precise spot, or None."""
    if code.endswith("additionalproperties"):
        if isinstance(node.value, dict) and key in node.value:
            return Target(node, node.keys[key])
        return None
    if code.endswith("required"):
        if isinstance(node.value, dict) and key is not None and key not in node.value:
            return Target(node, _anchor(node))
        return None
    if code.endswith("enum"):
        listed = re.search(r"\[.*\]", message, re.S)
        try:
            allowed = json.loads(listed.group()) if listed else None
        except ValueError:
            allowed = None
        if allowed is not None and (isinstance(node.value, (dict, list)) or node.value in allowed):
            return None
        return Target(node)
    if code.endswith("_type"):
        wanted = re.search(r"(\w+) found, \w+ expected", message)
        if wanted and _type_name(node.value) != wanted.group(1):
            return None
        return Target(node, _anchor(node) if isinstance(node.value, dict) else None)
    if code.endswith("pattern") and not isinstance(node.value, str):
        return None
    return Target(node, _anchor(node) if isinstance(node.value, dict) else None)


def _quoted(message: str) -> str | None:
    found = re.search(r"'([^']*)'", message)
    return found.group(1) if found else None


def _locate_indexed(comp: Composition, segments: list, code: str, key: str | None, message: str) -> Target | None:
    """A schema path (`$.concepts[2]...`)."""
    root = comp.root
    if root is None:
        return None
    if not segments:
        return _schema_focus(root, code, key, message) or Target(root, _anchor(root), exact=False)
    name = segments[0][1]
    entries = comp.arrays.get(name) if segments[0][0] == "k" else None
    if entries is not None and len(segments) > 1 and segments[1][0] == "i":
        index, rest = segments[1][1], segments[2:]
        if not comp.index_certain(name, index) or index >= len(entries) or entries[index].node.doc is None:
            return None
        node, _offset, missing = _walk(entries[index].node, rest)
        focus = None if missing else _schema_focus(node, code, key, message)
        if focus is not None:
            return focus
        if comp.dependencies and index >= comp.root_count.get(name, 0):
            return None   # merged through a dependency graph: only trust an element that shows the defect
        return Target(node, _anchor(node), exact=not (missing or code.endswith("additionalproperties")))
    node, key_offset, missing = _walk(root, segments)
    if missing:
        return Target(node, key_offset, exact=False)
    focus = _schema_focus(node, code, key, message)
    if focus is None:
        return Target(node, key_offset)
    if key_offset is not None and focus.offset == node.start and isinstance(node.value, (dict, list)):
        focus.offset = key_offset
    return focus


_UNRESOLVED = re.compile(
    r"(?:not found|unknown (?:field|concept|flow|invariant|role|query|panel|capability|procedure|event|reference)"
    r"(?: target)?|is not a field)\s*[:]?\s+'?([A-Za-z_][\w.:]*?)'?(?=$|[\s,;)]|\s--)")


def _refine(target: Target, message: str) -> Target:
    """Move the caret from the element to the unresolved name inside it, when that name appears exactly once."""
    found = _UNRESOLVED.search(message)
    node = target.node
    if found is None or node.doc is None:
        return target
    token = found.group(1).rstrip(".")
    word = re.compile(r"(?<![\w.:])" + re.escape(token) + r"(?![\w:])")
    equal: list = []
    containing: list = []
    stack = [node]
    while stack:
        current = stack.pop()
        if isinstance(current.value, dict):
            stack.extend(current.value.values())
        elif isinstance(current.value, list):
            stack.extend(current.value)
        elif isinstance(current.value, str):
            if current.value == token:
                equal.append(current)
            elif word.search(current.value):
                containing.append(current)
    if len(equal) == 1 and equal[0].doc is not None:
        return Target(equal[0], equal[0].start, target.exact)
    if not equal and len(containing) == 1 and containing[0].doc is not None:
        string = containing[0]
        hits = list(word.finditer(string.doc.text, string.start, string.end))
        if len(hits) == 1:
            return Target(string, hits[0].start(), target.exact)
    return target


def _locate_named(comp: Composition, segments: list, code: str) -> Target | None:
    """A semantic path (`concepts[Name].fields[x]`, `conversions[0].claims[1]`)."""
    if len(segments) < 2 or segments[0][0] != "k":
        return None
    key = segments[0][1]
    entries = comp.arrays.get(key)
    if not entries:
        return None
    duplicate = code.startswith("duplicate_")
    kind, wanted = segments[1]
    if kind == "i":
        if wanted >= len(entries) or not comp.index_certain(key, wanted):
            return None
        entry = entries[wanted]
    else:
        found = [e for e in entries if e.full_name() == wanted]
        if len(found) == 1:
            entry = found[0]
        elif duplicate and len(found) > 1:
            entry = found[1]
        else:
            return None
    if entry.node.doc is None:
        return None
    node, _offset, missing = _walk(entry.node, segments[2:], duplicate)
    return Target(node, _anchor(node) if isinstance(node.value, dict) else None, exact=not missing)


_PREFIXES = {
    "Panel": "screens", "Screen": "screens", "AutoPanel": "screens", "Document screen": "screens", "Query": "queries",
    "Experience": "experiences", "Sequence": "sequences", "Domain type": "domainTypes", "Role": "roles",
    "Concept": "concepts", "Flow": "flows",
}
_PREFIX = re.compile(r"^(" + "|".join(_PREFIXES) + r") ([^\s:'\"]+(?:::[^\s:'\"]+)*)(?=[\s:])")
_INDEXED = re.compile(r"^(Import|Seed)\[(\d+)\]")
# resolver errors carry their own file and pointer: "<file> <pointer>: message"
_FILE_POINTER = re.compile(r"(?:^|\bat )((?:[A-Za-z]:[\\/]|/)[^\r\n]*?\.json) (\$?(?:/[^:\s]*)?):? ")
_PARSE_ERROR = re.compile(r"Unexpected|Unrecognized|was expecting|end-of-input|end of input|Illegal|Invalid numeric",
                          re.I)


_DUPLICATE_TOP = re.compile(r"^Duplicate (concept|capability|event) name: (\S+)")
_DUPLICATE_MEMBER = re.compile(
    r"^(Concept|Capability|Event) (\S+) declares duplicate (field|invariant|event|operation|payload field) (\S+)")
_MEMBER_ARRAYS = {"field": "fields", "invariant": "invariants", "event": "events", "operation": "operations",
                  "payload field": "payload"}


def _from_duplicate(comp: Composition, message: str) -> Target | None:
    """`CONFLICT_DUPLICATE_MEMBER: ...` (the resolver's duplicate errors): point at the second declaration."""
    message = message.split(": ", 1)[1] if message.startswith("CONFLICT_DUPLICATE_MEMBER: ") else message
    top = _DUPLICATE_TOP.match(message)
    if top:
        key = {"concept": "concepts", "capability": "capabilities", "event": "events"}[top.group(1)]
        return _locate_named(comp, [("k", key), ("n", top.group(2))], "duplicate_name")
    member = _DUPLICATE_MEMBER.match(message)
    if member:
        key = {"Concept": "concepts", "Capability": "capabilities", "Event": "events"}[member.group(1)]
        segments = [("k", key), ("n", member.group(2)), ("k", _MEMBER_ARRAYS[member.group(3)]),
                    ("n", member.group(4).rstrip(".:"))]
        return _locate_named(comp, segments, "duplicate_name")
    return None


def _from_message(comp: Composition, message: str, code: str) -> Target | None:
    """Diagnostics with no usable path: read the element out of the message, only when the name is unique."""
    if message.startswith(("CONFLICT_DUPLICATE_MEMBER", "Duplicate ")):
        return _from_duplicate(comp, message)
    message = re.sub(r"^[a-z][a-z_]+:(?=[A-Z])", "", message)   # "unresolvable_join_path:Query X: ..."
    indexed = _INDEXED.match(message)
    if indexed:
        key = "dataImports" if indexed.group(1) == "Import" else "seeds"
        return _locate_named(comp, [("k", key), ("i", int(indexed.group(2)))], code)
    prefix = _PREFIX.match(message)
    if prefix:
        return _locate_named(comp, [("k", _PREFIXES[prefix.group(1)]), ("n", prefix.group(2))], code)
    return None


def _from_structural_error(comp: Composition, message: str) -> Target | None:
    syntax = [d for d in comp.docs.values() if d.error is not None]
    if syntax and _PARSE_ERROR.search(message):
        doc = syntax[0]
        return Target(Node(doc, doc.error.offset, doc.error.offset, None))
    located = _FILE_POINTER.search(message)
    if located:
        try:
            path = Path(located.group(1)).resolve()
        except OSError:
            return None
        if path not in comp.docs and comp.root_dir not in path.parents:
            return None
        node = comp._load(path)
        if node is None:
            return None
        node, key_offset, missing = _walk(node, pointer_segments(located.group(2).lstrip("$")))
        return Target(node, key_offset if key_offset is not None else _anchor(node), exact=not missing)
    root = comp.root
    if root is None or not isinstance(root.value, dict):
        return None
    if message.startswith("Missing/blank required field: "):
        name = message.split(": ", 1)[1].split()[0]
        child = root.get(name)
        return Target(child) if child is not None else Target(root, root.start)
    if "dslVersion" in message and root.get("dslVersion") is not None:
        return Target(root.get("dslVersion"))
    return None


def find_target(comp: Composition, diagnostic: dict) -> Target | None:
    code = str(diagnostic.get("code") or "")
    message = str(diagnostic.get("message") or "")
    path = str(diagnostic.get("path") or "")
    root_doc = comp.docs.get(comp.path)
    if root_doc is not None and root_doc.error is not None:   # nothing else can be right until it parses
        return Target(Node(root_doc, root_doc.error.offset, root_doc.error.offset, None))
    if path.startswith("$"):
        segments = parse_path(path)
        if segments is None:
            return None
        key = _quoted(message) if code.endswith(("additionalproperties", "required")) else None
        if comp.order == "java":
            failing = comp.invalid_file()
            if failing is _UNKNOWN:
                return None
            if failing is not None:   # a pack/context file failed alone: the path is inside that file, or unknown
                node, error_paths = failing
                if not any(segments[:len(p)] == p for p in error_paths):
                    return None
                found, _offset, missing = _walk(node, segments)
                return None if missing else _schema_focus(found, code, key, message)
        return _locate_indexed(comp, segments, code, key, message)
    if path:
        segments = parse_path(path)
        target = _locate_named(comp, segments, code) if segments else None
    elif code == "STRUCTURAL_ERROR":
        return _from_structural_error(comp, message)
    else:
        target = _from_message(comp, message, code)
    return _refine(target, message) if target is not None else None


# ---------------------------------------------------------------------- output
def snippet(doc: Doc, offset: int) -> str:
    line, column = doc.line_col(offset)
    text = doc.line_text(line).replace("\t", " ")
    caret = column - 1
    if len(text) > SNIPPET_WIDTH:
        start = max(0, min(caret - SNIPPET_WIDTH // 2, len(text) - SNIPPET_WIDTH))
        lead = "..." if start else ""
        tail = "..." if start + SNIPPET_WIDTH < len(text) else ""
        text, caret = lead + text[start:start + SNIPPET_WIDTH] + tail, caret - start + len(lead)
    gutter = str(line)
    return f"{gutter} | {text}\n{' ' * len(gutter)} | {' ' * caret}^"


def _relative(path: Path, base: Path) -> str:
    try:
        return Path(os.path.relpath(path, base)).as_posix()
    except ValueError:   # another drive
        return str(path)


def location_of(comp: Composition, target: Target, with_snippet: bool = True) -> dict | None:
    doc = target.node.doc
    if doc is None:
        return None
    line, column = doc.line_col(target.offset)
    location = {"file": _relative(doc.path, comp.root_dir), "line": line, "column": column}
    if not target.exact:
        location["precision"] = "enclosing"
    if with_snippet:
        location["snippet"] = snippet(doc, target.offset)
    return location


def add_locations(report: dict, model_path: Path) -> int:
    """Set diagnostic["location"] wherever the node is certain. Returns how many were set."""
    diagnostics = [d for d in (report.get("diagnostics") or []) if isinstance(d, dict)]
    if not diagnostics:
        return 0
    comp = Composition(model_path, order="java")
    added = non_errors = 0
    for diagnostic in diagnostics:
        target = find_target(comp, diagnostic)
        if target is None:
            continue
        error = diagnostic.get("severity", "error") == "error"
        non_errors += 0 if error else 1
        location = location_of(comp, target, error or non_errors <= NON_ERROR_SNIPPETS)
        if location:
            diagnostic["location"] = location
            added += 1
    return added


def syntax_diagnostics(model_path: Path) -> list[dict]:
    """A diagnostic per model file that is not valid JSON; [] when every file parses (or cannot be read)."""
    try:
        comp = Composition(model_path, order="python")
    except (OSError, ValueError, RecursionError):
        return []
    out = []
    for doc in comp.docs.values():
        if doc.error is None:
            continue
        target = Target(Node(doc, doc.error.offset, doc.error.offset, None))
        out.append({"severity": "error", "code": "STRUCTURAL_ERROR", "message": f"invalid JSON: {doc.error}",
                    "location": location_of(comp, target)})
    return out


_AJV_CODES = {"additionalProperties": ("json_schema_additionalproperties", "additionalProperty"),
              "required": ("json_schema_required", "missingProperty"),
              "type": ("json_schema_type", None), "pattern": ("json_schema_pattern", None)}


def ajv_diagnostics(errors: list, model_path: Path) -> list[dict]:
    """The `--structural-only` validator's errors ({path, keyword, message, params}) with their locations."""
    comp = Composition(model_path, order="python")
    out = []
    for error in errors:
        if not isinstance(error, dict):
            continue
        keyword = str(error.get("keyword") or "")
        code, param = _AJV_CODES.get(keyword, (f"json_schema_{keyword.lower()}", None))
        params = error.get("params") if isinstance(error.get("params"), dict) else {}
        key = params.get(param) if param else None
        message = str(error.get("message") or "")
        if key:
            message = f"{message}: '{key}'"
        pointer = str(error.get("path") or "/")
        segments = pointer_segments(pointer)
        dotted = "$" + "".join(f"[{v}]" if k == "i" else f".{v}" for k, v in segments)
        entry = {"severity": "error", "code": code, "path": dotted, "message": message}
        target = _locate_indexed(comp, segments, code, key, "") if keyword != "enum" else _locate_indexed(
            comp, segments, "json_schema_value", None, "")
        location = location_of(comp, target) if target is not None else None
        if location:
            entry["location"] = location
        out.append(entry)
    return out


def format_location(location: dict, indent: str = "  ") -> list[str]:
    """`at file:line:column` plus the snippet, for a terminal."""
    near = " (the element that contains it)" if location.get("precision") == "enclosing" else ""
    lines = [f"{indent}at {location['file']}:{location['line']}:{location['column']}{near}"]
    for row in str(location.get("snippet") or "").splitlines():
        lines.append(f"{indent}  {row}")
    return lines
