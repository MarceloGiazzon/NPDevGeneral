#!/usr/bin/env python3
"""`npdev model-map bake`: one standalone HTML page (the /model-map page with its scripts and data inside) from a GENERATED
app, so a pack or an app can be looked at without running it: workshop evidence, the NPR catalog, an e-mail attachment.

    npdev model-map bake --app <generated app> --out <file.html> [--pack <pack id>] [--view <x.view.json>]

--app   the generated FinalApp root (the folder holding npdev-generated/, e.g. ...\\generated-finalapps\\<name>\\App) or its
        parent (...\\generated-finalapps\\<name>); both are accepted.
--pack  open focused on that pack (pack evidence uses the pack under test); must be a pack id of the model.
--view  a npdev-diagram-view.v1 file to open with (positions, hidden elements, filter).

Same transformation as the page's own "Share as page" (model-map.js standaloneHtml): every
<script src="/npdev-model-map/NAME"></script> is replaced by the file's content, and the three marker lines are filled.
The markers are a contract with model-map.html and model-map.js: twin-pair rule model-map-standalone-markers
(//GRAPH_END //BAKED_END //FOCUS_END). Stdlib only, never reads markdown.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

GRAPH_SCHEMA = "npdev-model-graph.v1"
VIEW_SCHEMA = "npdev-diagram-view.v1"
RESOURCES = Path("npdev-generated") / "src" / "main" / "resources"
PAGE = Path("static") / "model-map.html"
SCRIPT_DIR = Path("static") / "npdev-model-map"
GRAPH = Path("npdev") / "model-graph.json"
SCRIPT_TAG = re.compile(r'<script src="/npdev-model-map/([A-Za-z0-9._-]+)"></script>')
MARKERS = (("EMBEDDED_GRAPH", "GRAPH_END"), ("BAKED", "BAKED_END"), ("FOCUS_PACK", "FOCUS_END"))


class BakeError(Exception):
    """A user-facing problem (bad path, missing file, unknown pack): printed, exit code 2."""


def resources_of(app: Path) -> Path:
    for candidate in (app / RESOURCES, app / "App" / RESOURCES):
        if (candidate / PAGE).is_file():
            return candidate
    raise BakeError(f"{app} is not a generated app with a model map: {RESOURCES / PAGE} not found "
                    f"(generate the app again with a current NPDev)")


def _js_json(value) -> str:
    """One line of JSON that is safe inside a <script> element."""
    return json.dumps(value, ensure_ascii=False, separators=(",", ":")).replace("<", "\\u003c")


def fill_markers(html: str, values: dict) -> str:
    for name, marker in MARKERS:
        pattern = re.compile(r"^const " + name + r" = .*; //" + marker + r"$", re.M)
        if not pattern.search(html):
            raise BakeError(f"the page has no '{name} ... //{marker}' line; is it a model-map page?")
        line = f"const {name} = {_js_json(values.get(name))}; //{marker}"
        html = pattern.sub(lambda _m, line=line: line, html, count=1)
    return html


def inline_scripts(html: str, script_dir: Path) -> str:
    def replace(match: re.Match) -> str:
        path = script_dir / match.group(1)
        if not path.is_file():
            raise BakeError(f"{path} not found")
        body = path.read_text(encoding="utf-8")
        body = re.sub(r"</script", r"<\\/script", body, flags=re.I)
        return "<script>\n" + body + "\n</script>"
    return SCRIPT_TAG.sub(replace, html)


def bake(app: Path, out: Path, pack: str | None = None, view_path: Path | None = None) -> dict:
    resources = resources_of(app)
    graph_file = resources / GRAPH
    if not graph_file.is_file():
        raise BakeError(f"{graph_file} not found (generate the app again with a current NPDev)")
    graph = json.loads(graph_file.read_text(encoding="utf-8"))
    if graph.get("schema") != GRAPH_SCHEMA:
        raise BakeError(f"{graph_file} is not {GRAPH_SCHEMA}")
    pack_ids = [p.get("id") for p in graph.get("packs") or []]
    if pack is not None and pack not in pack_ids:
        raise BakeError(f"pack '{pack}' is not in this model; packs: {', '.join(p or '(app)' for p in pack_ids)}")
    view = None
    if view_path is not None:
        view = json.loads(Path(view_path).read_text(encoding="utf-8"))
        if not isinstance(view, dict) or view.get("schema") != VIEW_SCHEMA:
            raise BakeError(f"{view_path} is not a {VIEW_SCHEMA} file")
    html = (resources / PAGE).read_text(encoding="utf-8")
    html = fill_markers(html, {"EMBEDDED_GRAPH": graph, "BAKED": view, "FOCUS_PACK": pack})
    html = inline_scripts(html, resources / SCRIPT_DIR)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(html, encoding="utf-8", newline="\n")
    return {"out": str(out), "bytes": out.stat().st_size, "concepts": len(graph.get("concepts") or []),
            "packs": len(pack_ids), "pack": pack, "view": str(view_path) if view_path else None, "digest": graph.get("digest")}


def add_parser(subparsers) -> None:
    """Wire into npdev_cli.py's top-level subparsers: `npdev model-map bake ...`."""
    model_map = subparsers.add_parser("model-map", help="The model map (diagrams of concepts, references, lifecycles, processes).")
    sub = model_map.add_subparsers(dest="model_map_command")
    bake_p = sub.add_parser("bake", help="Write one standalone HTML page of a generated app's model map (opens in any browser).")
    bake_p.add_argument("--app", required=True, help="Generated FinalApp root (holds npdev-generated/) or its parent.")
    bake_p.add_argument("--out", required=True, help="HTML file to write.")
    bake_p.add_argument("--pack", default=None, help="Open focused on this pack id.")
    bake_p.add_argument("--view", default=None, help="A npdev-diagram-view.v1 file to open with.")
    bake_p.add_argument("--json", action="store_true", help="Print the result as JSON.")


def run(args) -> int:
    if getattr(args, "model_map_command", None) != "bake":
        print("usage: npdev model-map bake --app <generated app> --out <file.html> [--pack ID] [--view FILE]", file=sys.stderr)
        return 2
    try:
        result = bake(Path(args.app).expanduser(), Path(args.out).expanduser(), args.pack,
                      Path(args.view).expanduser() if args.view else None)
    except BakeError as exc:
        print(f"model-map bake: {exc}", file=sys.stderr)
        return 2
    if args.json:
        print(json.dumps(result, indent=2))
    else:
        print(f"wrote {result['out']} ({result['bytes']} bytes, {result['concepts']} concepts"
              f"{', focused on ' + result['pack'] if result['pack'] is not None else ''})")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="npdev")
    add_parser(parser.add_subparsers(dest="command"))
    return run(parser.parse_args(argv))


if __name__ == "__main__":
    sys.exit(main())
