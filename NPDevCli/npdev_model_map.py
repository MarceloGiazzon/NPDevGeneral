#!/usr/bin/env python3
"""`npdev model-map bake`: one standalone HTML page (the /model-map page with its scripts and data inside) from a GENERATED
app, so a pack or an app can be looked at without running it: workshop evidence, the NPR catalog, an e-mail attachment.

    npdev model-map bake --app <generated app> --out <file.html> [--pack <pack id>] [--view <x.view.json>] [--compare <file>]

--app   the generated FinalApp root (the folder holding npdev-generated/, e.g. ...\\generated-finalapps\\<name>\\App) or its
        parent (...\\generated-finalapps\\<name>); both are accepted.
--pack  open focused on that pack (pack evidence uses the pack under test); must be a pack id of the model.
--view  a npdev-diagram-view.v1 file to open with (positions, hidden elements, filter).
--compare  another version of the model: a model-graph.json, or a page made by `bake` / "Share as page" (its embedded graph is
        taken). The page opens straight into the comparison (concepts added, removed, changed; breaking or additive). The
        file is validated (schema npdev-model-graph.v1). An app generated before the page knew about comparing has no
        COMPARE_GRAPH line: that is refused, and only when --compare is given.

Same transformation as the page's own "Share as page" (model-map.js standaloneHtml): every
<script src="/npdev-model-map/NAME"></script> is replaced by the file's content, and the marker lines are filled.
The markers are a contract with model-map.html and model-map.js: twin-pair rule model-map-standalone-markers
(//GRAPH_END //BAKED_END //FOCUS_END //COMPARE_END). COMPARE_GRAPH is optional: an app generated before it existed has
no such line, and is still baked as long as nothing is compared. Stdlib only, never reads markdown.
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
MARKERS = (("EMBEDDED_GRAPH", "GRAPH_END"), ("BAKED", "BAKED_END"), ("FOCUS_PACK", "FOCUS_END"), ("COMPARE_GRAPH", "COMPARE_END"))
OPTIONAL_MARKERS = {"COMPARE_GRAPH"}  # absent from pages generated before it existed; required only to carry a value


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
            if name in OPTIONAL_MARKERS and values.get(name) is None:
                continue
            if name in OPTIONAL_MARKERS:
                raise BakeError(f"the page has no '{name} ... //{marker}' line: generate the app again with a current NPDev")
            raise BakeError(f"the page has no '{name} ... //{marker}' line; is it a model-map page?")
        line = f"const {name} = {_js_json(values.get(name))}; //{marker}"
        html = pattern.sub(lambda _m, line=line: line, html, count=1)
    return html


def load_compare_graph(path: Path) -> dict:
    """The other model of a comparison: a model-graph.json, or a baked / shared page (its EMBEDDED_GRAPH line)."""
    path = Path(path)
    if not path.is_file():
        raise BakeError(f"{path} not found")
    text = path.read_text(encoding="utf-8-sig")
    if text.lstrip().startswith("<"):
        prefix, suffix = "const EMBEDDED_GRAPH = ", "; //GRAPH_END"
        # split on "\n" only: splitlines() would also cut at U+2028 inside the one-line JSON
        line = next((l.rstrip("\r") for l in text.split("\n") if l.startswith(prefix)), None)
        if line is None or not line.endswith(suffix):
            raise BakeError(f"{path} has no 'EMBEDDED_GRAPH ... //GRAPH_END' line; is it a model-map page?")
        raw = line[len(prefix):-len(suffix)]
        if raw.strip() == "null":
            raise BakeError(f"{path} is a model-map page without its model inside (an app page); "
                            f"use a page made by `npdev model-map bake` or 'Share as page', or a model-graph.json")
    else:
        raw = text
    try:
        graph = json.loads(raw)
    except ValueError as exc:
        raise BakeError(f"{path} is not valid JSON: {exc}") from exc
    if not isinstance(graph, dict) or graph.get("schema") != GRAPH_SCHEMA:
        raise BakeError(f"{path} is not {GRAPH_SCHEMA}")
    if not isinstance(graph.get("concepts"), list) or not isinstance(graph.get("packs"), list):
        raise BakeError(f"{path} is not a complete {GRAPH_SCHEMA} (concepts and packs are required)")
    return graph


def inline_scripts(html: str, script_dir: Path) -> str:
    def replace(match: re.Match) -> str:
        path = script_dir / match.group(1)
        if not path.is_file():
            raise BakeError(f"{path} not found")
        body = path.read_text(encoding="utf-8")
        body = re.sub(r"</script", r"<\\/script", body, flags=re.I)
        return "<script>\n" + body + "\n</script>"
    return SCRIPT_TAG.sub(replace, html)


def bake(app: Path, out: Path, pack: str | None = None, view_path: Path | None = None,
         compare_path: Path | None = None) -> dict:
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
    other = load_compare_graph(compare_path) if compare_path is not None else None
    html = (resources / PAGE).read_text(encoding="utf-8")
    html = fill_markers(html, {"EMBEDDED_GRAPH": graph, "BAKED": view, "FOCUS_PACK": pack, "COMPARE_GRAPH": other})
    html = inline_scripts(html, resources / SCRIPT_DIR)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(html, encoding="utf-8", newline="\n")
    return {"out": str(out), "bytes": out.stat().st_size, "concepts": len(graph.get("concepts") or []),
            "packs": len(pack_ids), "pack": pack, "view": str(view_path) if view_path else None, "digest": graph.get("digest"),
            "compare": str(compare_path) if compare_path else None,
            "compareDigest": other.get("digest") if other else None}


def add_parser(subparsers) -> None:
    """Wire into npdev_cli.py's top-level subparsers: `npdev model-map bake ...`."""
    model_map = subparsers.add_parser("model-map", help="The model map (diagrams of concepts, references, lifecycles, processes).")
    sub = model_map.add_subparsers(dest="model_map_command")
    bake_p = sub.add_parser("bake", help="Write one standalone HTML page of a generated app's model map (opens in any browser).")
    bake_p.add_argument("--app", required=True, help="Generated FinalApp root (holds npdev-generated/) or its parent.")
    bake_p.add_argument("--out", required=True, help="HTML file to write.")
    bake_p.add_argument("--pack", default=None, help="Open focused on this pack id.")
    bake_p.add_argument("--view", default=None, help="A npdev-diagram-view.v1 file to open with.")
    bake_p.add_argument("--compare", default=None,
                        help="Another version of the model (a model-graph.json or a baked/shared page): the page opens comparing with it.")
    bake_p.add_argument("--json", action="store_true", help="Print the result as JSON.")


def run(args) -> int:
    if getattr(args, "model_map_command", None) != "bake":
        print("usage: npdev model-map bake --app <generated app> --out <file.html> [--pack ID] [--view FILE] [--compare FILE]",
              file=sys.stderr)
        return 2
    try:
        result = bake(Path(args.app).expanduser(), Path(args.out).expanduser(), args.pack,
                      Path(args.view).expanduser() if args.view else None,
                      Path(args.compare).expanduser() if args.compare else None)
    except BakeError as exc:
        print(f"model-map bake: {exc}", file=sys.stderr)
        return 2
    if args.json:
        print(json.dumps(result, indent=2))
    else:
        print(f"wrote {result['out']} ({result['bytes']} bytes, {result['concepts']} concepts"
              f"{', focused on ' + result['pack'] if result['pack'] is not None else ''}"
              f"{', comparing with ' + result['compare'] if result['compare'] else ''})")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="npdev")
    add_parser(parser.add_subparsers(dest="command"))
    return run(parser.parse_args(argv))


if __name__ == "__main__":
    sys.exit(main())
