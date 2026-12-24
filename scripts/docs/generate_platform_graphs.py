#!/usr/bin/env python3
"""Renders the platform-understanding pages for contributors ("Inside NPDev"): two self-contained HTML files, written to
the Build root (generated output is never committed; docs/BUILD_OUTPUT_LOCATION_POLICY.md).

  platform_graphs.html  three data-driven graphs
    * Checks: every check script joined to the paths that trigger it, the run-*.ps1 / CI workflow that hosts it and the
      twin-pair rules whose files live in the same area ("I touched X: what fails and why?").
    * Modules, ports, adapters: Gradle projects and their dependencies, the RuntimeHost template, and every kernel port
      interface with the classes that implement it.
    * Durable flow lifecycle: the FlowInstanceStatus state machine and the FlowStepDefinition step kinds.
  pipeline_graph.html   "idea -> running app": the six stages, their entry classes, methods, scripts and seams.

Sources are code, JSON and PowerShell only -- NEVER a .md file (scripts/quality/check-no-markdown-reads.py):

  scripts/quality/verification-cadence.json, twin-pair-registry.json, run-*.ps1, scripts/hygiene/*.ps1,
  scripts/policy/gate-classification-policy.json, kernel-adapter-compatibility-matrix.json,
  .github/workflows/*.yml                                -> the checks graph
  NPDevKernel/settings.gradle, NPDevGenerator/settings.gradle, every build.gradle, kernel/ports/*.java,
  adapters/*/src/main/java                               -> the modules graph
  NPDevKernel/kernel/.../FlowInstanceStatus.java, FlowStepDefinition.java + scripts/policy/flow-lifecycle-edges.json
                                                         -> the flow graph (nodes from the enums, edges curated)
  scripts/policy/pipeline-stages.json                    -> the pipeline page

The two curated files cite SYMBOLS, never line numbers. `--check` (and scripts/quality/check-graph-sources.py, which
calls it) fails when a curated state or step kind disagrees with its Java enum, a cited method has gone, or a pipeline
file or symbol no longer exists -- so the curated data cannot drift silently. The output carries no date: a re-render of
unchanged inputs is byte-identical.

Usage:
    python scripts/docs/generate_platform_graphs.py            # write both pages into <Build>/docs-graphs
    python scripts/docs/generate_platform_graphs.py --out DIR  # write them elsewhere
    python scripts/docs/generate_platform_graphs.py --check    # verify the curated data only (no output)
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts" / "ai"))
from npdev_ai_common import build_root  # noqa: E402

FLOW_EDGES = "scripts/policy/flow-lifecycle-edges.json"
PIPELINE_STAGES = "scripts/policy/pipeline-stages.json"


def check_root(root: Path) -> Path:
    """The repo root is identified by CONTENTS (REG-144), never by its directory name."""
    if not all((root / d).is_dir() for d in ("NPDevContract", "NPDevGenerator", "NPDevKernel")):
        raise SystemExit(f"{root} is not an NPDev checkout (needs NPDevContract + NPDevGenerator + NPDevKernel)")
    return root


def rel(root: Path, p: Path) -> str:
    return p.relative_to(root).as_posix()


def load_json(p: Path):
    return json.loads(p.read_text(encoding="utf-8"))


# ---------------------------------------------------------------- graph 1: gates
def area_of(path_or_glob: str) -> str:
    """Collapse a path/glob to a coarse 'change area' (first one or two segments)."""
    s = path_or_glob.replace("\\", "/").lstrip("./")
    parts = [x for x in s.split("/") if x]
    if not parts:
        return "(root)"
    first = parts[0]
    if any(ch in first for ch in "*?["):
        return "(any)"
    if first in ("scripts", "docs", "NPDevKernel", "NPDevContract", "NPDevGenerator") and len(parts) > 1 \
            and not any(ch in parts[1] for ch in "*?[") and "." not in parts[1]:
        return f"{first}/{parts[1]}"
    if "." in first and len(parts) == 1:
        return "(root files)"
    return first


def extract_gates(root: Path) -> dict:
    q = root / "scripts" / "quality"
    cadence = {c["id"]: c for c in load_json(q / "verification-cadence.json")["checks"]}
    classif = load_json(root / "scripts/policy/gate-classification-policy.json")["classifications"]
    twin = load_json(q / "twin-pair-registry.json")["rules"]

    check_files = sorted(q.glob("check-*.py")) + sorted((root / "scripts/hygiene").glob("check-*.ps1")) \
        + sorted(q.glob("check-*.mjs"))
    runner_files = sorted(q.glob("run-*.ps1")) + sorted((root / "scripts/hygiene").glob("run-*.ps1"))
    runner_text = {rel(root, r): r.read_text(encoding="utf-8", errors="replace") for r in runner_files}
    workflows = sorted((root / ".github/workflows").glob("*.yml"))
    wf_text = {rel(root, w): w.read_text(encoding="utf-8", errors="replace") for w in workflows}

    nodes, edges = [], []
    areas: dict[str, set] = defaultdict(set)

    def add_edge(a, b, kind, **kw):
        edges.append({"from": a, "to": b, "kind": kind, **kw})

    # cadence ids are often the script stem; index by stem for the join
    cad_by_stem = {}
    for cid, c in cadence.items():
        for tok in (c.get("run") or []):
            m = re.search(r"([\w.-]+)\.(py|ps1|mjs)$", str(tok))
            if m:
                cad_by_stem.setdefault(m.group(1), cid)
        cad_by_stem.setdefault(cid, cid)

    hosted_count = 0
    for f in check_files:
        name = f.name
        stem = f.stem
        nid = f"check:{name}"
        cad = cadence.get(cad_by_stem.get(stem, ""), None)
        cls = classif.get(name, {})
        runners = [r for r, t in runner_text.items() if name in t]
        wfs = [w for w, t in wf_text.items() if name in t]
        if runners:
            hosted_count += 1
        nodes.append({
            "id": nid, "type": "check", "label": name, "file": rel(root, f),
            "tier": cad.get("tier") if cad else None,
            "level": cad.get("level") if cad else None,
            "protects": cad.get("protects") if cad else None,
            "costSeconds": cad.get("costSeconds") if cad else None,
            "description": (cad or {}).get("description") or cls.get("reason"),
            "classification": cls.get("classification"),
            "inCadence": bool(cad), "hostedBy": runners, "workflows": wfs,
            "orphan": not runners and not wfs and not cad,
        })
        for r in runners:
            add_edge(nid, f"runner:{r}", "hosted-by")
        for w in wfs:
            add_edge(nid, f"workflow:{w}", "ci")
        for trig in ((cad or {}).get("triggers") or []):
            a = area_of(trig)
            areas[a].add(trig)
            add_edge(f"area:{a}", nid, "triggers", glob=trig)

    # cadence entries that are not check-* scripts (gates, suites)
    known = {n["label"] for n in nodes}
    for cid, c in cadence.items():
        run = " ".join(map(str, (c.get("run") or [])))
        if any(k in run for k in known):
            continue
        twin_node = next((n for n in nodes if n["type"] == "check" and n["label"].rsplit(".", 1)[0] == cid), None)
        if twin_node is not None:  # cadence id == script stem but `run` names a wrapper
            twin_node.update(inCadence=True, tier=c.get("tier"), level=c.get("level"),
                             protects=c.get("protects"), costSeconds=c.get("costSeconds"),
                             description=c.get("description") or twin_node.get("description"), orphan=False)
            for trig in (c.get("triggers") or []):
                a = area_of(trig)
                areas[a].add(trig)
                add_edge(f"area:{a}", twin_node["id"], "triggers", glob=trig)
            continue
        nid = f"gate:{cid}"
        nodes.append({"id": nid, "type": "gate", "label": cid, "tier": c.get("tier"), "level": c.get("level"),
                      "protects": c.get("protects"), "costSeconds": c.get("costSeconds"),
                      "description": c.get("description"), "run": run, "invokedBy": c.get("invokedBy")})
        for trig in (c.get("triggers") or []):
            a = area_of(trig)
            areas[a].add(trig)
            add_edge(f"area:{a}", nid, "triggers", glob=trig)

    for r in runner_text:
        nodes.append({"id": f"runner:{r}", "type": "runner", "label": Path(r).name, "file": r})
    for w in wf_text:
        nodes.append({"id": f"workflow:{w}", "type": "workflow", "label": Path(w).name, "file": w})

    # twin-pair rules: rule -> areas of its files; rule -> the twin-pair checker
    tp_check = "check:check-twin-pair-consistency.py"
    for rule in twin:
        files = rule.get("files") or ([rule["listFile"]] if rule.get("listFile") else [])
        flat = []
        for f in files:
            flat.append(f if isinstance(f, str) else f.get("path") or f.get("file") or json.dumps(f))
        nid = f"twin:{rule['id']}"
        nodes.append({"id": nid, "type": "twin-rule", "label": rule["id"], "kind": rule["kind"],
                      "citedBy": rule.get("citedBy"), "description": rule.get("description"),
                      "files": flat, "trackedFields": rule.get("trackedFields")})
        add_edge(nid, tp_check, "enforced-by")
        for a in sorted({area_of(f) for f in flat}):
            areas[a].update(x for x in flat if area_of(x) == a)
            add_edge(f"area:{a}", nid, "twin-file")

    for a, globs in sorted(areas.items()):
        nodes.append({"id": f"area:{a}", "type": "area", "label": a, "globs": sorted(globs)})

    # drop edges to runners/workflows that are not nodes (should not happen) and dedupe
    ids = {n["id"] for n in nodes}
    seen, clean = set(), []
    for e in edges:
        k = (e["from"], e["to"], e["kind"])
        if e["from"] in ids and e["to"] in ids and k not in seen:
            seen.add(k)
            clean.append(e)

    checks = [n for n in nodes if n["type"] == "check"]
    stats = {
        "checkScripts": len(checks),
        "inCadenceRegistry": sum(1 for n in checks if n["inCadence"]),
        "cadenceEntries": len(cadence),
        "hostedByARunner": hosted_count,
        "notHostedAnywhere": [n["label"] for n in checks if n["orphan"]],
        "classified": sum(1 for n in checks if n["classification"]),
        "twinPairRules": len(twin),
        "runners": len(runner_text),
    }
    return {"graph": "gates", "nodes": nodes, "edges": clean, "stats": stats}


# ---------------------------------------------------------------- graph 2: modules, ports, adapters
PROJ_DEP = re.compile(r"^\s*(\w+)\s*(?:\(\s*)?project\(\s*['\"](:[\w:-]+)['\"]\s*\)", re.M)
INCLUDE = re.compile(r"^\s*include\s+['\"]([\w:-]+)['\"]", re.M)
PROJDIR = re.compile(r"project\(\s*['\"](:[\w:-]+)['\"]\s*\)\.projectDir\s*=\s*file\(\s*['\"]([^'\"]+)['\"]")
IMPLEMENTS = re.compile(r"\bclass\s+(\w+)[^{;]*?\bimplements\s+([\w<>,.\s]+?)\s*\{", re.S)
# an anonymous implementation: `new Port<T>(args) {` -- a real implementer with no class name of its own
ANONYMOUS = re.compile(r"\bnew\s+(\w+)\s*(?:<[^<>]*>)?\s*\([^()]*\)\s*\{")


def gradle_projects(settings: Path) -> dict[str, Path]:
    t = settings.read_text(encoding="utf-8")
    base = settings.parent
    out = {}
    for inc in INCLUDE.findall(t):
        out[":" + inc.lstrip(":")] = base / inc.replace(":", "/")
    for p, d in PROJDIR.findall(t):
        out[p] = (base / d).resolve()
    return out


def module_key(root: Path, d: Path) -> str:
    try:
        return rel(root, d.resolve())
    except ValueError:
        return str(d)


def extract_modules(root: Path) -> dict:
    nodes, edges = {}, []
    builds = [root / "NPDevKernel/settings.gradle", root / "NPDevGenerator/settings.gradle"]
    for s in builds:
        if not s.is_file():
            continue
        for proj, d in gradle_projects(s).items():
            key = module_key(root, d)
            bf = d / "build.gradle"
            if not bf.is_file():
                continue
            kind = "adapter" if "/adapters/" in key else "module"
            nodes.setdefault(key, {"id": key, "type": kind, "label": key.split("/")[-1], "path": key,
                                   "gradle": {}})
            nodes[key]["gradle"][rel(root, s)] = proj
            projmap = gradle_projects(s)
            for conf, dep in PROJ_DEP.findall(bf.read_text(encoding="utf-8")):
                if dep not in projmap:
                    continue
                tgt = module_key(root, projmap[dep])
                edges.append({"from": key, "to": tgt, "kind": "depends", "configuration": conf})

    # RuntimeHost template consumes staged jars, not project deps
    nodes["NPDevRuntimeHost"] = {"id": "NPDevRuntimeHost", "type": "template", "label": "NPDevRuntimeHost",
                                 "path": "NPDevRuntimeHost",
                                 "note": "copied into every FinalApp; consumes staged jars (fileTree npdevRuntimeHostLibsDir) via sync-runtimehost-libs.ps1"}
    edges.append({"from": "NPDevRuntimeHost", "to": "NPDevKernel/kernel", "kind": "staged-jars"})
    edges.append({"from": "NPDevRuntimeHost", "to": "NPDevContract/dsl", "kind": "staged-jars"})
    edges.append({"from": "NPDevGenerator/generator", "to": "NPDevRuntimeHost", "kind": "copies-template"})

    # ports
    ports_dir = root / "NPDevKernel/kernel/src/main/java/com/npdev/kernel/ports"
    port_names = set()
    for f in sorted(ports_dir.glob("*.java")):
        t = f.read_text(encoding="utf-8", errors="replace")
        m = re.search(r"\bpublic\s+(?:sealed\s+)?(interface|record|class|enum|final class|abstract class)\s+(\w+)", t)
        if not m:
            continue
        kind = m.group(1).split()[-1]
        if kind != "interface":
            continue  # payload records/classes are not ports
        port_names.add(m.group(2))
        nodes[f"port:{m.group(2)}"] = {"id": f"port:{m.group(2)}", "type": "port", "label": m.group(2),
                                       "file": rel(root, f)}
    for pn in sorted(port_names):
        edges.append({"from": f"port:{pn}", "to": "NPDevKernel/kernel", "kind": "declared-in"})
    # port-extends-port (EventStore extends EventReadStore, ...): a sub-port's implementers cover the base
    port_parent = defaultdict(set)
    for f in sorted(ports_dir.glob("*.java")):
        t = f.read_text(encoding="utf-8", errors="replace")
        m = re.search(r"\binterface\s+(\w+)[^{]*?\bextends\s+([\w<>,.\s]+?)\s*\{", t, re.S)
        if m and m.group(1) in port_names:
            for base in re.split(r"\s*,\s*", re.sub(r"<[^>]*>", "", m.group(2))):
                base = base.strip().split(".")[-1]
                if base in port_names:
                    port_parent[m.group(1)].add(base)
                    edges.append({"from": f"port:{m.group(1)}", "to": f"port:{base}", "kind": "extends"})

    # adapters implementing ports
    impl_count = defaultdict(int)
    for ad in sorted((root / "NPDevKernel/adapters").iterdir()):
        src = ad / "src/main/java"
        if not src.is_dir():
            continue
        key = rel(root, ad)
        for f in sorted(src.rglob("*.java")):
            t = f.read_text(encoding="utf-8", errors="replace")
            for cls, impls in IMPLEMENTS.findall(t):
                for iface in re.split(r"\s*,\s*", re.sub(r"<[^>]*>", "", impls)):
                    iface = iface.strip().split(".")[-1]
                    if iface in port_names:
                        edges.append({"from": key, "to": f"port:{iface}", "kind": "implements", "class": cls,
                                      "file": rel(root, f)})
                        impl_count[iface] += 1
            for iface in sorted(set(ANONYMOUS.findall(t)) & port_names):
                edges.append({"from": key, "to": f"port:{iface}", "kind": "implements", "class": "(anonymous)",
                              "file": rel(root, f)})
                impl_count[iface] += 1
    # ports implemented outside the adapters (kernel defaults, RuntimeHost template)
    owners = [("NPDevKernel/kernel", root / "NPDevKernel/kernel/src/main/java")]
    owners += [("NPDevRuntimeHost", p) for p in sorted((root / "NPDevRuntimeHost").glob("**/src/main/java"))]
    for owner, src in owners:
        for f in sorted(src.rglob("*.java")):
            if "/ports/" in f.as_posix():
                continue
            t = f.read_text(encoding="utf-8", errors="replace")
            for cls, impls in IMPLEMENTS.findall(t):
                for iface in re.split(r"\s*,\s*", re.sub(r"<[^>]*>", "", impls)):
                    iface = iface.strip().split(".")[-1]
                    if iface in port_names:
                        edges.append({"from": owner, "to": f"port:{iface}", "kind": "implements", "class": cls,
                                      "file": rel(root, f)})
                        impl_count[iface] += 1
            for iface in sorted(set(ANONYMOUS.findall(t)) & port_names):
                edges.append({"from": owner, "to": f"port:{iface}", "kind": "implements", "class": "(anonymous)",
                              "file": rel(root, f)})
                impl_count[iface] += 1
    for sub, bases in port_parent.items():
        for b in sorted(bases):
            impl_count[b] += impl_count[sub]
    # pair families: x-inproc / x-postgres / x-http ...
    fam = defaultdict(list)
    for k, n in nodes.items():
        if n["type"] == "adapter":
            base, _, flavour = n["label"].rpartition("-")
            if base:
                fam[base].append(flavour)
                n["family"], n["flavour"] = base, flavour
    matrix = load_json(root / "scripts/policy/kernel-adapter-compatibility-matrix.json")
    supported = {a for row in matrix.get("compatibilityMatrix", []) for a in row.get("supportedAdapters", [])}
    for n in nodes.values():
        if n["type"] == "adapter":
            n["inCompatibilityMatrix"] = n["label"] in supported

    ids = set(nodes)
    seen, clean = set(), []
    for e in edges:
        k = (e["from"], e["to"], e["kind"])
        if e["from"] in ids and e["to"] in ids and k not in seen and e["from"] != e["to"]:
            seen.add(k)
            clean.append(e)
    stats = {
        "modules": sum(1 for n in nodes.values() if n["type"] == "module"),
        "adapters": sum(1 for n in nodes.values() if n["type"] == "adapter"),
        "ports": len(port_names),
        "portsWithNoNamedImplementer": sorted(p for p in port_names if impl_count[p] == 0),
        "adapterFamilies": {k: sorted(v) for k, v in sorted(fam.items())},
    }
    return {"graph": "modules", "nodes": list(nodes.values()), "edges": clean, "stats": stats}


# ---------------------------------------------------------------- graph 3: flow lifecycle
def java_enum(path: Path, enum_name: str) -> list[str]:
    t = re.sub(r"/\*.*?\*/|//[^\n]*", "", path.read_text(encoding="utf-8"), flags=re.S)
    m = re.search(r"enum\s+" + enum_name + r"\s*\{(.*?)(;|\})", t, re.S)
    if not m:
        raise SystemExit(f"enum {enum_name} not found in {path}")
    body = re.sub(r"/\*.*?\*/|//[^\n]*", "", m.group(1), flags=re.S)
    return [x.strip() for x in body.split(",") if re.fullmatch(r"\s*[A-Z_]+\s*", x)]


def extract_flows(root: Path) -> dict:
    status_f = next(root.glob("NPDevKernel/kernel/src/main/java/**/execution/FlowInstanceStatus.java"))
    step_f = next(p for p in root.glob("NPDevKernel/kernel/src/main/java/**/FlowStepDefinition.java"))
    statuses = java_enum(status_f, "FlowInstanceStatus")
    kinds = java_enum(step_f, "Type")
    curated = load_json(root / FLOW_EDGES)
    cur_states = {s for t in curated["transitions"] for s in (t["from"], t["to"])} - {"(start)"}
    problems = []
    if cur_states != set(statuses):
        problems.append(f"curated states {sorted(cur_states)} != enum {sorted(statuses)}")
    if set(curated["stepKinds"]) != set(kinds):
        problems.append(f"curated step kinds {sorted(curated['stepKinds'])} != enum {sorted(kinds)}")
    # Verify every cited method still exists somewhere in the kernel (the anti-drift that replaces FLOWS.md line numbers)
    kernel_src = root / "NPDevKernel/kernel/src/main/java"
    corpus = "\n".join(p.read_text(encoding="utf-8", errors="replace") for p in sorted(kernel_src.rglob("*.java")))
    for t in curated["transitions"]:
        for meth in t.get("methods", []):
            if not re.search(r"\b" + re.escape(meth) + r"\s*\(", corpus):
                problems.append(f"method {meth} cited by {t['from']}->{t['to']} not found in kernel")
    terminal = curated.get("terminal", [])
    nodes = [{"id": "(start)", "type": "start", "label": "start"}] + [
        {"id": s, "type": "status", "label": s, "terminal": s in terminal,
         "note": curated.get("statusNotes", {}).get(s)} for s in statuses]
    return {"graph": "flows", "nodes": nodes, "edges": curated["transitions"],
            "stepKinds": [{"id": k, **curated.get("stepKindNotes", {}).get(k, {})} for k in kinds],
            "sources": {"statusEnum": rel(root, status_f), "stepEnum": rel(root, step_f)},
            "stepKindBridge": curated.get("stepKindBridge"),
            "stats": {"statuses": len(statuses), "stepKinds": len(kinds)}, "problems": problems}



# ---------------------------------------------------------------- pipeline page: anti-drift
def verify_pipeline(root: Path, data: dict) -> list[str]:
    """Every file a stage cites must exist and, where a symbol is cited, contain it (as a whole word)."""
    problems: list[str] = []
    seen_ids: set[str] = set()
    for st in data.get("stages", []):
        sid = st.get("id", "?")
        if sid in seen_ids:
            problems.append(f"pipeline stage id {sid} is duplicated")
        seen_ids.add(sid)
        cites = [(f"stage {sid} entry", st.get("entryFile"), st.get("entryClass", "").rsplit(".", 1)[-1])]
        cites += [(f"stage {sid} method {m.get('name')}", m.get("file"), m.get("symbol")) for m in st.get("methods", [])]
        for what, path, symbol in cites:
            if not path:
                problems.append(f"{what}: no file")
                continue
            f = root / path
            if not f.is_file():
                problems.append(f"{what}: file {path} does not exist")
            elif symbol and not re.search(r"(?<![\w-])" + re.escape(symbol) + r"(?![\w-])",
                                          f.read_text(encoding="utf-8", errors="replace")):
                problems.append(f"{what}: symbol {symbol} not found in {path}")
    for seam in data.get("seams", []):
        for end in seam.get("between", []):
            if end not in seen_ids:
                problems.append(f"seam {seam.get('name')} names unknown stage {end}")
    return problems


# ---------------------------------------------------------------------- pages
PAGE_PLATFORM = r"""<!DOCTYPE html>
<html lang="en" data-theme="dark">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>NPDev platform graphs</title>
<style>
:root{--bg:#0e1116;--panel:#161b22;--panel-2:#1c232d;--line:#2a333f;--text:#e6edf3;--muted:#8b98a8;
--accent:#4c8dff;--accent-soft:rgba(76,141,255,.14);--ok:#5bd1a0;--warn:#f0b35a;--bad:#ff7b72;--op:#c792ea;
--radius:10px;--mono:ui-monospace,"Cascadia Code",Consolas,monospace;--sans:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}
html[data-theme=light]{--bg:#f6f8fb;--panel:#fff;--panel-2:#eef2f7;--line:#d8e0ea;--text:#1b2430;--muted:#5c6b7d;--accent-soft:rgba(76,141,255,.10);--accent:#1d5bc9;--ok:#0b6e4a;--warn:#8a5300;--bad:#b3261e;--op:#7a3aa8}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--text);font:14px/1.5 var(--sans)}
header{display:flex;gap:16px;align-items:center;padding:14px 22px;border-bottom:1px solid var(--line);position:sticky;top:0;background:var(--bg);z-index:5}
header h1{font-size:16px;margin:0 12px 0 0}
nav button,.btn{background:var(--panel);color:var(--text);border:1px solid var(--line);border-radius:999px;padding:6px 14px;cursor:pointer;font:inherit}
nav button[aria-selected=true]{background:var(--accent-soft);border-color:var(--accent);color:var(--accent)}
.spacer{flex:1}.muted{color:var(--muted)}code,.mono{font-family:var(--mono);font-size:12.5px}
main{padding:20px 22px;max-width:1400px;margin:0 auto}section{display:none}section.on{display:block}
.lead{color:var(--muted);max-width:900px;margin:0 0 16px}
.card{background:var(--panel);border:1px solid var(--line);border-radius:var(--radius);padding:14px 16px;margin-bottom:12px}
.row{display:flex;gap:14px;flex-wrap:wrap}.grow{flex:1;min-width:280px}
input[type=search]{width:100%;padding:10px 12px;border-radius:8px;border:1px solid var(--line);background:var(--panel-2);color:var(--text);font:14px var(--mono)}
.chip{display:inline-block;padding:1px 8px;border-radius:999px;border:1px solid var(--line);font-size:12px;margin:2px 4px 2px 0;background:var(--panel-2)}
.t0{border-color:var(--ok);color:var(--ok)}.t1{border-color:var(--accent);color:var(--accent)}.t2{border-color:var(--warn);color:var(--warn)}.t3{border-color:var(--bad);color:var(--bad)}
table{border-collapse:collapse;width:100%}th,td{text-align:left;padding:6px 8px;border-bottom:1px solid var(--line);vertical-align:top}
.sort{all:unset;cursor:pointer}.sort:focus-visible{outline:2px solid var(--accent);outline-offset:2px}
#flowSvg [tabindex]:focus{outline:none}#flowSvg g[tabindex]:focus-visible rect{stroke:var(--accent);stroke-width:3}#flowSvg path[tabindex]:focus-visible{stroke:var(--accent);stroke-opacity:.45}
th{color:var(--muted);font-weight:600;position:sticky;top:58px;background:var(--bg)}
td.desc{color:var(--muted);max-width:560px}
@media (max-width:1000px){th,td{overflow-wrap:anywhere}td.desc{max-width:none}header{flex-wrap:wrap;gap:8px 16px;padding:10px 14px}th{position:static}}
.stat{display:inline-block;margin-right:22px}.stat b{font-size:20px;display:block}
.areas button{margin:3px}.areas button.on{background:var(--accent-soft);border-color:var(--accent)}
.ports{display:grid;grid-template-columns:repeat(auto-fill,minmax(300px,1fr));gap:10px}
h2{font-size:1.17em}#pathOut h2,#areaOut h2{font-size:1em}.port h3{overflow-wrap:anywhere;margin:0 0 6px;font:600 13px var(--mono)}.port.none{border-style:dashed}.card .mono,.card .muted{overflow-wrap:anywhere}.port{min-width:0}.chip{max-width:100%;overflow-wrap:anywhere}
.fl-inproc{border-color:var(--ok)}.fl-postgres{border-color:var(--accent)}.fl-host{border-color:var(--op)}.fl-kernel{border-color:var(--warn)}
svg text{fill:var(--text);font:12px var(--sans)}svg .lbl{fill:var(--muted);font-size:11px}
.edge{fill:none;stroke:var(--muted);stroke-width:1.5}.edge.operator{stroke:var(--op);stroke-dasharray:5 4}
.edge.hl{stroke:var(--accent);stroke-width:3}.node rect{fill:var(--panel);stroke:var(--line);stroke-width:1.5}
.node.terminal rect{stroke:var(--bad)}.node.hl rect{stroke:var(--accent);stroke-width:3}
#flowInfo{min-height:90px}
.http{display:inline-block;min-width:52px;font:600 11px var(--mono)}.GET{color:var(--ok)}.POST{color:var(--accent)}.PUT,.PATCH{color:var(--warn)}.DELETE{color:var(--bad)}
select{background:var(--panel-2);color:var(--text);border:1px solid var(--line);border-radius:8px;padding:8px 10px;font:14px var(--mono)}
.warn{color:var(--warn)}
</style>
</head>
<body>
<header>
 <h1>NPDev platform graphs</h1>
 <nav role="tablist">
  <button role="tab" data-tab="gates" aria-selected="true">Checks: what protects what</button>
  <button role="tab" data-tab="modules">Modules, ports, adapters</button>
  <button role="tab" data-tab="flows">Durable flow lifecycle</button>
 </nav>
 <span class="spacer"></span>
 <a class="btn" href="pipeline_graph.html">Idea → running app ↗</a>
 <button class="btn" id="theme">Theme</button>
</header>
<main>

<section id="gates" class="on">
 <p class="lead">Every check script in the repo, joined to the paths that trigger it (verification-cadence.json),
 the runner that hosts it (run-*.ps1 text), CI workflows, and the twin-pair rules whose files live in an area.
 Type a path you changed: you get the checks that care and the twin files that must move with it.</p>
 <div class="card"><div id="gStats"></div></div>
 <div class="card">
  <label for="path" class="muted">I touched…</label>
  <input type="search" id="path" placeholder="e.g. NPDevContract/schemas/model.schema.json  or  NPDevManager/ui/app.css">
  <div id="pathOut" style="margin-top:12px"></div>
 </div>
 <div class="card"><div class="muted" style="margin-bottom:6px">Or pick an area</div><div class="areas" id="areas"></div><div id="areaOut"></div></div>
 <div class="card"><h2 style="margin-top:0;font-size:1.17em">All check scripts</h2>
  <input type="search" id="checkFilter" placeholder="filter by name, runner, description">
  <table id="checks"><thead><tr><th data-k="label"><button type="button" class="sort">Check</button></th><th data-k="tier"><button type="button" class="sort">Tier</button></th><th data-k="level"><button type="button" class="sort">Level</button></th><th data-k="classification"><button type="button" class="sort">Class</button></th><th data-k="costSeconds"><button type="button" class="sort">Cost s</button></th><th data-k="hostedBy"><button type="button" class="sort">Hosted by</button></th><th>What it protects</th></tr></thead><tbody></tbody></table>
 </div>
</section>

<section id="modules">
 <p class="lead">Gradle projects and their project dependencies (settings.gradle + build.gradle), the RuntimeHost
 template that consumes staged jars, and every kernel port interface with the classes that implement it
 (adapters, kernel defaults, RuntimeHost). Dashed cards: no named class implements the port.</p>
 <div class="card"><div id="mStats"></div></div>
 <div class="card"><h2 style="margin-top:0">Module dependencies</h2><svg id="modSvg" width="100%" height="260" viewBox="0 0 1000 260"></svg>
  <div class="muted">Solid: Gradle project dependency (production configurations). Dashed: staged jars / template copy. Test-only edges hidden.</div></div>
 <div class="card"><input type="search" id="portFilter" placeholder="filter ports or adapters (e.g. postgres, Event, mail)"></div>
 <div class="ports" id="ports"></div>
</section>

<section id="flows">
 <p class="lead">The six FlowInstanceStatus values and every transition, runtime (solid) and SUPERUSER operator
 action (dashed). Nodes come from the Java enum; edges are curated with method names and re-verified by the
 extractor. Click an arrow or a state.</p>
 <div class="row">
  <div class="card grow" style="flex:2"><svg id="flowSvg" width="100%" viewBox="0 0 960 440"></svg></div>
  <div class="card grow" id="flowInfo" aria-live="polite"><span class="muted">Click a state or an arrow.</span></div>
 </div>
 <div class="card"><h2 style="margin-top:0">Step kinds (FlowStepDefinition.Type)</h2><table id="steps"><thead><tr><th>Kind</th><th>Compiled step type → kind (flow-compiled bridge)</th><th>What it does</th><th>Moves status</th></tr></thead><tbody></tbody></table></div>
</section>
</main>
<script>
const G = __GATES__, M = __MODULES__, F = __FLOWS__;
const $ = s => document.querySelector(s), esc = s => String(s ?? "").replace(/[&<>"]/g, c => ({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;"}[c]));
document.querySelectorAll("nav button").forEach(b => b.onclick = () => {
  document.querySelectorAll("nav button").forEach(x => x.setAttribute("aria-selected", x === b));
  document.querySelectorAll("section").forEach(s => s.classList.toggle("on", s.id === b.dataset.tab));
  location.hash = b.dataset.tab;
});
if (location.hash) { const b = document.querySelector(`nav button[data-tab="${location.hash.slice(1)}"]`); b && b.click(); }
$("#theme").onclick = () => { const h = document.documentElement; h.dataset.theme = h.dataset.theme === "dark" ? "light" : "dark"; };
const stat = (n, l) => `<span class="stat"><b>${n}</b><span class="muted">${l}</span></span>`;
const tierChip = t => t ? `<span class="chip ${t.toLowerCase()}">${t}</span>` : `<span class="chip">—</span>`;

/* ---------- gates ---------- */
const byId = Object.fromEntries(G.nodes.map(n => [n.id, n]));
const out = id => G.edges.filter(e => e.from === id), inn = id => G.edges.filter(e => e.to === id);
const s = G.stats;
$("#gStats").innerHTML = stat(s.checkScripts, "check scripts") + stat(s.cadenceEntries, "cadence entries") +
  stat(s.hostedByARunner, "hosted by a run-*.ps1") + stat(s.twinPairRules, "twin-pair rules") + stat(s.runners, "runners") +
  (s.notHostedAnywhere.length ? `<div class="warn">Not hosted by any runner or workflow: ${s.notHostedAnywhere.map(esc).join(", ")}</div>` : "");
function globRe(g) {
  let r = "", i = 0; g = g.replace(/\\/g, "/");
  while (i < g.length) { const c = g[i];
    if (c === "*" && g[i+1] === "*") { r += ".*"; i += 2; if (g[i] === "/") i++; continue; }
    if (c === "*") r += "[^/]*"; else if (c === "?") r += "[^/]"; else r += c.replace(/[.+^${}()|[\]\\]/g, "\\$&"); i++; }
  return new RegExp("^" + r + "$", "i");
}
function checkRow(n, why) {
  return `<tr><td class="mono">${esc(n.label)}${n.type === "gate" ? ' <span class="chip">gate</span>' : ""}</td><td>${tierChip(n.tier)}</td><td>${esc(n.level || "")}</td>
  <td>${esc(n.classification || "")}</td><td>${n.costSeconds ?? ""}</td><td class="mono">${(n.hostedBy || [n.invokedBy]).filter(Boolean).map(h => esc(h.split("/").pop())).join("<br>")}</td>
  <td class="desc">${why ? `<b>${esc(why)}</b><br>` : ""}${esc(n.description || "")}</td></tr>`;
}
function report(checks, twins) {
  let h = "";
  if (checks.length) h += `<h2>Checks that trigger (${checks.length})</h2><table><tbody>${checks.map(([n, why]) => checkRow(n, why)).join("")}</tbody></table>`;
  if (twins.length) h += `<h2>Twin-pair rules involving these files (${twins.length}) — enforced by check-twin-pair-consistency.py</h2>` +
    twins.map(t => `<div class="card"><b class="mono">${esc(t.label)}</b> <span class="chip">${esc(t.kind)}</span>${t.citedBy ? ` <span class="chip">${esc(t.citedBy)}</span>` : ""}
     <div class="muted">${esc(t.description)}</div><div class="mono" style="margin-top:6px">${(t.files || []).map(esc).join("<br>")}</div></div>`).join("");
  return h || `<span class="muted">No registered check or twin rule names this path. The touched module's own tests still apply, and python scripts/quality/select_checks.py is the authoritative answer.</span>`;
}
$("#path").oninput = e => {
  const p = e.target.value.trim().replace(/\\/g, "/").replace(/^\.\//, "");
  if (!p) { $("#pathOut").innerHTML = ""; return; }
  const checks = [], seen = new Set();
  G.edges.filter(x => x.kind === "triggers").forEach(x => { if (globRe(x.glob).test(p) && !seen.has(x.to)) { seen.add(x.to); checks.push([byId[x.to], "trigger: " + x.glob]); } });
  const twins = G.nodes.filter(n => n.type === "twin-rule" && (n.files || []).some(f => { const ff = f.replace(/\\/g, "/"); return ff === p || globRe(ff).test(p) || ff.endsWith("/" + p); }));
  $("#pathOut").innerHTML = report(checks, twins);
};
const areas = G.nodes.filter(n => n.type === "area").sort((a, b) => a.label.localeCompare(b.label));
$("#areas").innerHTML = areas.map(a => `<button class="btn" data-id="${esc(a.id)}">${esc(a.label)} <span class="muted">${out(a.id).length}</span></button>`).join("");
$("#areas").onclick = e => { const b = e.target.closest("button"); if (!b) return;
  document.querySelectorAll(".areas button").forEach(x => x.classList.toggle("on", x === b));
  const es = out(b.dataset.id);
  const checks = es.filter(x => x.kind === "triggers").map(x => [byId[x.to], "trigger: " + x.glob]);
  const twins = es.filter(x => x.kind === "twin-file").map(x => byId[x.to]);
  $("#areaOut").innerHTML = report(checks, twins);
};
let sortK = "tier", sortDir = 1;
function drawChecks() {
  const f = $("#checkFilter").value.toLowerCase();
  const rows = G.nodes.filter(n => n.type === "check" || n.type === "gate")
    .filter(n => !f || JSON.stringify(n).toLowerCase().includes(f))
    .sort((a, b) => String(a[sortK] ?? "~").localeCompare(String(b[sortK] ?? "~"), undefined, {numeric: true}) * sortDir);
  $("#checks tbody").innerHTML = rows.map(n => checkRow(n)).join("");
}
$("#checkFilter").oninput = drawChecks;
function markSort() { document.querySelectorAll("#checks th[data-k]").forEach(t => t.dataset.k === sortK ? t.setAttribute("aria-sort", sortDir > 0 ? "ascending" : "descending") : t.removeAttribute("aria-sort")); }
document.querySelectorAll("#checks th[data-k]").forEach(th => th.onclick = () => { sortDir = sortK === th.dataset.k ? -sortDir : 1; sortK = th.dataset.k; drawChecks(); markSort(); });
markSort();
drawChecks();

/* ---------- modules ---------- */
const ms = M.stats;
$("#mStats").innerHTML = stat(ms.modules, "Gradle modules") + stat(ms.adapters, "adapters") + stat(ms.ports, "port interfaces") +
  stat(Object.keys(ms.adapterFamilies).length, "adapter families") +
  (ms.portsWithNoNamedImplementer.length ? `<div class="warn">No named implementing class (lambda/anonymous, or contract-only): ${ms.portsWithNoNamedImplementer.map(esc).join(", ")}</div>` : "");
(function drawModules() {
  const pos = {"NPDevContract/dsl": [120, 60], "NPDevKernel/core": [120, 190], "NPDevKernel/kernel": [420, 125],
    "NPDevGenerator/generator": [420, 30], "NPDevGenerator/tools/npdev-cli": [720, 30], "NPDevRuntimeHost": [720, 190], "adapters": [720, 125]};
  const mods = M.nodes.filter(n => n.type !== "port" && n.type !== "adapter");
  let h = `<defs><marker id="ar" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto"><path d="M0,0L10,5L0,10z" fill="currentColor"/></marker></defs>`;
  const P = id => pos[id] || (M.nodes.find(n => n.id === id)?.type === "adapter" ? pos.adapters : null);
  const prod = new Set(["implementation", "api", "compileOnly", "runtimeOnly"]);
  const drawn = new Set();
  M.edges.filter(e => (e.kind === "depends" && prod.has(e.configuration)) || e.kind === "staged-jars" || e.kind === "copies-template").forEach(e => {
    const a = P(e.from), b = P(e.to); if (!a || !b || a === b) return;
    const k = a + "|" + b; if (drawn.has(k)) return; drawn.add(k);
    h += `<line x1="${a[0]+80}" y1="${a[1]+20}" x2="${b[0]+80}" y2="${b[1]+20}" class="edge" style="color:var(--muted)" marker-end="url(#ar)" ${e.kind !== "depends" ? 'stroke-dasharray="6 4"' : ""}/>`;
  });
  mods.forEach(n => { const p = pos[n.id]; if (!p) return;
    h += `<g class="node"><rect x="${p[0]}" y="${p[1]}" width="160" height="40" rx="8"/><text x="${p[0]+80}" y="${p[1]+25}" text-anchor="middle">${esc(n.id.split("/").pop())}</text></g>`; });
  const p = pos.adapters; h += `<g class="node"><rect x="${p[0]}" y="${p[1]}" width="160" height="40" rx="8"/><text x="${p[0]+80}" y="${p[1]+25}" text-anchor="middle">${ms.adapters} adapters</text></g>`;
  $("#modSvg").innerHTML = h;
})();
const ports = M.nodes.filter(n => n.type === "port");
function flav(from) { const n = M.nodes.find(x => x.id === from);
  if (!n) return ""; if (n.type === "adapter") return n.flavour === "inproc" ? "fl-inproc" : n.flavour === "postgres" ? "fl-postgres" : "";
  return from === "NPDevRuntimeHost" ? "fl-host" : "fl-kernel"; }
function drawPorts() {
  const f = $("#portFilter").value.toLowerCase();
  $("#ports").innerHTML = ports.map(p => {
    const impl = M.edges.filter(e => e.to === p.id && e.kind === "implements");
    const ext = M.edges.filter(e => e.from === p.id && e.kind === "extends").map(e => e.to.slice(5));
    const sub = M.edges.filter(e => e.to === p.id && e.kind === "extends").map(e => e.from.slice(5));
    const txt = (p.label + impl.map(e => e.from + e.class).join(" ")).toLowerCase();
    if (f && !txt.includes(f)) return "";
    const none = !impl.length && !sub.length;
    return `<div class="card port ${none ? "none" : ""}"><h3>${esc(p.label)}</h3>
      ${ext.length ? `<div class="muted">extends ${ext.map(esc).join(", ")}</div>` : ""}
      ${sub.length ? `<div class="muted">extended by ${sub.map(esc).join(", ")}</div>` : ""}
      ${impl.map(e => `<span class="chip ${flav(e.from)}" title="${esc(e.file)}">${esc(e.from.split("/").pop())} · ${esc(e.class)}</span>`).join("")}
      ${none ? '<span class="muted">no named implementer</span>' : ""}</div>`;
  }).join("");
}
$("#portFilter").oninput = drawPorts; drawPorts();

/* ---------- flows ---------- */
const FP = {"(start)": [10, 200], RUNNING: [250, 200], WAITING_EVENT: [520, 70], COMPLETED: [520, 360], FAILED: [520, 215], FAILED_PERMANENT: [790, 330], STUCK: [790, 70]};
const W = 150, H = 42;
function flowSvg() {
  let h = `<defs><marker id="fa" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto"><path d="M0,0L10,5L0,10z" fill="#8b98a8"/></marker></defs>`;
  const pairCount = {};
  F.edges.forEach((e, i) => {
    const a = FP[e.from], b = FP[e.to]; const op = e.actor === "operator";
    const key = [e.from, e.to].sort().join("|"); const k = pairCount[key] = (pairCount[key] || 0) + 1;
    let d;
    if (e.from === e.to) { const x = a[0] + W/2, y = a[1]; d = `M${x-20},${y} C${x-50},${y-70} ${x+50},${y-70} ${x+20},${y}`; }
    else { const x1 = a[0]+W/2, y1 = a[1]+H/2, x2 = b[0]+W/2, y2 = b[1]+H/2;
      const dx = x2-x1, dy = y2-y1, len = Math.hypot(dx, dy); const bend = (k === 1 ? 0.12 : -0.22) * len * (e.from < e.to ? 1 : -1);
      const mx = (x1+x2)/2 - dy/len*bend, my = (y1+y2)/2 + dx/len*bend;
      const t = (px, py, tx, ty) => { const vx = tx-px, vy = ty-py; const sx = Math.abs(vx) ? (W/2+4)/Math.abs(vx) : 1e9, sy = Math.abs(vy) ? (H/2+4)/Math.abs(vy) : 1e9; const s2 = Math.min(sx, sy); return [px+vx*s2, py+vy*s2]; };
      const [sx, sy] = t(x1, y1, mx, my), [ex, ey] = t(x2, y2, mx, my);
      d = `M${sx},${sy} Q${mx},${my} ${ex},${ey}`; }
    h += `<path d="${d}" class="edge ${op ? "operator" : ""}" data-i="${i}" marker-end="url(#fa)"/>`;
    h += `<path d="${d}" stroke="transparent" stroke-width="14" fill="none" data-i="${i}" style="cursor:pointer" tabindex="0" role="button" aria-label="${esc(e.from)} to ${esc(e.to)}: ${esc(e.trigger)}"/>`;
  });
  F.nodes.forEach(n => { const p = FP[n.id]; if (!p) return;
    h += `<g class="node ${n.terminal ? "terminal" : ""}" data-n="${esc(n.id)}" style="cursor:pointer" tabindex="0" role="button" aria-label="state ${esc(n.id)}"><rect x="${p[0]}" y="${p[1]}" width="${W}" height="${H}" rx="${n.id === "(start)" ? 21 : 8}"/>
      <text x="${p[0] + W/2}" y="${p[1]+26}" text-anchor="middle">${esc(n.label)}</text></g>`; });
  $("#flowSvg").innerHTML = h;
}
flowSvg();
$("#flowSvg").onkeydown = e => { if (e.key !== "Enter" && e.key !== " ") return; e.preventDefault(); e.target.dispatchEvent(new MouseEvent("click", {bubbles: true})); };
function hl(pred) { document.querySelectorAll("#flowSvg path.edge").forEach(p => p.classList.toggle("hl", pred(F.edges[p.dataset.i]))); }
$("#flowSvg").onclick = e => {
  const i = e.target.dataset?.i; const g = e.target.closest("g[data-n]");
  if (i !== undefined) { const t = F.edges[i]; hl(x => x === t);
    $("#flowInfo").innerHTML = `<h2 style="margin-top:0">${esc(t.from)} → ${esc(t.to)}</h2><p>${esc(t.trigger)}</p><p><span class="chip">${esc(t.actor)}</span></p><div class="mono">${t.methods.map(esc).join("()<br>")}()</div>`; }
  else if (g) { const id = g.dataset.n, n = F.nodes.find(x => x.id === id); hl(x => x.from === id || x.to === id);
    const outs = F.edges.filter(x => x.from === id && x.to !== id), ins = F.edges.filter(x => x.to === id && x.from !== id);
    $("#flowInfo").innerHTML = `<h2 style="margin-top:0">${esc(id)}</h2>${n.terminal ? '<span class="chip t3">terminal</span>' : ""}<p class="muted">${esc(n.note || "")}</p>
      <b>Leaves to</b><br>${outs.map(x => `${esc(x.to)} <span class="muted">— ${esc(x.trigger)}</span>`).join("<br>") || "—"}<br><br><b>Reached from</b><br>${ins.map(x => `${esc(x.from)} <span class="muted">— ${esc(x.trigger)}</span>`).join("<br>") || "—"}`; }
};
$("#steps tbody").innerHTML = F.stepKinds.map(k => `<tr><td class="mono">${esc(k.id)}</td><td class="mono">${esc(k.dsl || "")}</td><td>${esc(k.what || "")}</td><td class="mono">${esc(k.moves || "")}</td></tr>`).join("");

</script>
</body>
</html>
"""



PAGE_PIPELINE = """<!DOCTYPE html>
<html lang="en" data-theme="dark">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>__TITLE__</title>
<style>
:root {
  --bg: #0e1116; --panel: #161b22; --panel-2: #1c232d; --line: #2a333f;
  --text: #e6edf3; --muted: #8b98a8; --accent: #4c8dff; --accent-soft: rgba(76,141,255,.14);
  --java: #ff9d54; --script: #5bd1a0; --template: #c792ea; --artifact: #6fb3ff;
  --radius: 12px; --dur: .18s; --ease: cubic-bezier(.2,.7,.3,1);
  --mono: ui-monospace, "Cascadia Code", "JetBrains Mono", Consolas, monospace;
  --sans: system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
}
html[data-theme="light"] {
  --bg: #f6f8fb; --panel: #ffffff; --panel-2: #eef2f7; --line: #d8e0ea;
  --text: #1b2430; --muted: #5c6b7d; --accent-soft: rgba(76,141,255,.10);
  --accent: #1d5bc9; --java: #8a4200; --script: #085c3e; --template: #66279c; --artifact: #0a5291;
}
* { box-sizing: border-box; }
body { margin: 0; background: var(--bg); color: var(--text); font-family: var(--sans);
  line-height: 1.5; -webkit-font-smoothing: antialiased; }
.wrap { max-width: 1040px; margin: 0 auto; padding: 32px 20px 80px; }
header.top { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px;
  flex-wrap: wrap; margin-bottom: 8px; }
h1 { font-size: 26px; font-weight: 650; margin: 0 0 4px; letter-spacing: -.01em; }
.sub { color: var(--muted); font-size: 13px; margin: 0; }
.controls { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; }
.search { background: var(--panel); border: 1px solid var(--line); color: var(--text);
  border-radius: 999px; padding: 8px 14px; font-size: 13px; width: 220px; outline: none;
  transition: border-color var(--dur) var(--ease), box-shadow var(--dur) var(--ease); }
.search:focus { border-color: var(--accent); box-shadow: 0 0 0 3px var(--accent-soft); }
.btn { background: var(--panel); border: 1px solid var(--line); color: var(--text);
  border-radius: 999px; padding: 8px 14px; font-size: 13px; cursor: pointer;
  transition: background var(--dur) var(--ease), border-color var(--dur) var(--ease); }
.btn:hover { border-color: var(--accent); }
.legend { display: flex; gap: 14px; flex-wrap: wrap; margin: 20px 0 10px; font-size: 12px; color: var(--muted); }
.legend span { display: inline-flex; align-items: center; gap: 6px; }
.dot { width: 9px; height: 9px; border-radius: 3px; display: inline-block; }
.pipeline { position: relative; margin-top: 18px; }
.stage { position: relative; background: var(--panel); border: 1px solid var(--line);
  border-radius: var(--radius); padding: 18px 20px; margin: 0 0 6px 0;
  transition: border-color var(--dur) var(--ease), transform var(--dur) var(--ease); }
.stage:hover { border-color: #38506e; }
.stage.open { border-color: var(--accent); }
.stage-head { display: flex; align-items: center; gap: 14px; cursor: pointer; user-select: none; }
.num { flex: 0 0 auto; width: 34px; height: 34px; border-radius: 10px; background: var(--accent-soft);
  color: var(--accent); font-weight: 700; display: grid; place-items: center; font-size: 15px; }
.stage-title { flex: 1 1 auto; min-width: 0; }
.stage-title .label { font-size: 16px; font-weight: 600; }
.stage-title .st-sub { font-size: 12.5px; color: var(--muted); }
.chev { flex: 0 0 auto; color: var(--muted); transition: transform var(--dur) var(--ease); font-size: 13px; }
.stage.open .chev { transform: rotate(90deg); }
.cls { font-family: var(--mono); font-size: 12px; color: var(--accent); margin-top: 10px;
  word-break: break-all; }
.artifacts { display: flex; gap: 10px; flex-wrap: wrap; margin-top: 12px; }
.chip { font-size: 12px; border: 1px dashed var(--line); border-radius: 8px; padding: 7px 10px;
  background: var(--panel-2); color: var(--muted); flex: 1 1 280px; min-width: 0; }
.chip b { color: var(--text); font-weight: 600; letter-spacing: .03em; font-size: 10.5px;
  text-transform: uppercase; display: block; margin-bottom: 2px; }
.methods { max-height: 0; overflow: hidden; visibility: hidden; transition: max-height .28s var(--ease), visibility .28s; }
.stage.open .methods { max-height: 2400px; visibility: visible; }
.methods-inner { padding-top: 14px; margin-top: 14px; border-top: 1px solid var(--line);
  display: grid; gap: 8px; }
.method { display: grid; grid-template-columns: 76px 1fr; gap: 12px; align-items: start;
  background: var(--panel-2); border: 1px solid var(--line); border-radius: 9px; padding: 10px 12px; }
.kind { font-size: 10px; font-weight: 700; text-transform: uppercase; letter-spacing: .04em;
  padding: 3px 0; text-align: center; border-radius: 6px; align-self: start; }
.kind.java { color: var(--java); background: color-mix(in srgb, var(--java) 16%, transparent); }
.kind.script { color: var(--script); background: color-mix(in srgb, var(--script) 16%, transparent); }
.kind.template { color: var(--template); background: color-mix(in srgb, var(--template) 16%, transparent); }
.kind.artifact { color: var(--artifact); background: color-mix(in srgb, var(--artifact) 16%, transparent); }
.m-name { font-family: var(--mono); font-size: 12.5px; font-weight: 600; }
.m-role { font-size: 12.5px; color: var(--muted); margin-top: 2px; }
.m-file { font-family: var(--mono); font-size: 11px; color: var(--accent); margin-top: 5px;
  cursor: pointer; display: inline-block; word-break: break-all;
  background: none; border: 0; padding: 0; text-align: left; }
.stage-head:focus-visible { outline: 2px solid var(--accent); outline-offset: 4px; border-radius: 8px; }
.stage, .seam { overflow-wrap: anywhere; }
.m-file:hover { text-decoration: underline; }
.m-file.copied { color: var(--script); }
.connector { display: flex; align-items: center; gap: 10px; padding: 4px 0 4px 17px; }
.connector .rail { width: 2px; height: 26px; background: linear-gradient(var(--line), var(--accent)); }
.flow-art { font-size: 11.5px; color: var(--muted); font-style: italic; }
.seam { margin: 4px 0 4px 34px; font-size: 12px; background: color-mix(in srgb, var(--java) 9%, var(--panel));
  border: 1px solid color-mix(in srgb, var(--java) 30%, var(--line)); border-left: 3px solid var(--java);
  border-radius: 8px; padding: 8px 12px; }
.seam b { color: var(--java); }
.m-sym { font-family: var(--mono); font-size: 11px; color: var(--muted); margin-left: 8px; }
.fail { margin-top: 10px; font-size: 12.5px; color: var(--muted); border-left: 3px solid var(--java); padding-left: 10px; }
.fail b { color: var(--text); }
.hidden { display: none !important; }
footer { margin-top: 40px; color: var(--muted); font-size: 11.5px; text-align: center; }
mark { background: color-mix(in srgb, var(--accent) 35%, transparent); color: inherit; border-radius: 3px; }
</style>
</head>
<body>
<main class="wrap">
  <header class="top">
    <div>
      <h1>__TITLE__</h1>
      <p class="sub">__SUBTITLE__</p>
    </div>
    <div class="controls">
      <input class="search" id="q" type="search" placeholder="Filter classes & methods…" aria-label="Filter">
      <button class="btn" id="expandAll">Expand all</button>
      <button class="btn" id="themeBtn">Light</button>
    </div>
  </header>

  <div class="legend">
    <span><i class="dot" style="background:var(--java)"></i> Java</span>
    <span><i class="dot" style="background:var(--script)"></i> Script</span>
    <span><i class="dot" style="background:var(--template)"></i> Template</span>
    <span><i class="dot" style="background:var(--artifact)"></i> Artifact</span>
    <span style="margin-left:auto">Click a stage to expand · click a path to copy</span>
  </div>

  <div class="pipeline" id="pipeline"></div>
  <footer>__FOOTER__</footer>
</main>

<script id="data" type="application/json">__DATA__</script>
<script>
const DATA = JSON.parse(document.getElementById('data').textContent);
const pipe = document.getElementById('pipeline');
const esc = s => (s==null?'':String(s)).replace(/[&<>"]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));

function seamsBetween(a, b){ return (DATA.seams||[]).filter(s => s.between && s.between[0]===a && s.between[1]===b); }

function render(){
  pipe.innerHTML = '';
  DATA.stages.forEach((st, i) => {
    const el = document.createElement('div');
    el.className = 'stage'; el.dataset.id = st.id;
    const methods = (st.methods||[]).map(m => `
      <div class="method" data-text="${esc((m.name+' '+m.role+' '+(m.file||'')+' '+(m.symbol||'')).toLowerCase())}">
        <span class="kind ${esc(m.kind||'java')}">${esc(m.kind||'java')}</span>
        <div>
          <div class="m-name">${esc(m.name)}</div>
          <div class="m-role">${esc(m.role)}</div>
          ${m.file?`<button type="button" class="m-file" title="Copy this path" data-copy="${esc(m.file)}">${esc(m.file)}</button>`:''}${m.symbol?`<span class="m-sym">${esc(m.symbol)}</span>`:''}
        </div>
      </div>`).join('');
    el.innerHTML = `
      <div class="stage-head" role="button" tabindex="0" aria-expanded="false">
        <div class="num">${esc((st.label||'').split('·')[0].trim()||i+1)}</div>
        <div class="stage-title">
          <div class="label">${esc(st.label)}</div>
          <div class="st-sub">${esc(st.subtitle||'')}</div>
        </div>
        <div class="chev">▶</div>
      </div>
      <div class="cls">${esc(st.entryClass)} &nbsp;<button type="button" class="m-file" title="Copy this path" data-copy="${esc(st.entryFile)}">${esc(st.entryFile)}</button></div>
      <div class="artifacts">
        <div class="chip"><b>in</b>${esc(st.inputArtifact)}</div>
        <div class="chip"><b>out</b>${esc(st.outputArtifact)}</div>
      </div>
      <div class="methods"><div class="methods-inner">${methods}</div>
        ${st.whenItFails?`<div class="fail"><b>When this stage fails</b> — ${esc(st.whenItFails)}</div>`:''}</div>`;
    const head = el.querySelector('.stage-head');
    head.addEventListener('click', () => { el.classList.toggle('open'); head.setAttribute('aria-expanded', el.classList.contains('open')); });
    head.addEventListener('keydown', e => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); head.click(); } });
    pipe.appendChild(el);

    const next = DATA.stages[i+1];
    if (next){
      const conn = document.createElement('div');
      conn.className = 'connector';
      conn.innerHTML = `<div class="rail"></div><div class="flow-art">→ ${esc(next.subtitle||next.label)}</div>`;
      pipe.appendChild(conn);
      seamsBetween(st.id, next.id).forEach(s => {
        const se = document.createElement('div');
        se.className = 'seam';
        se.innerHTML = `<b>⟳ ${esc(s.name)}</b> — ${esc(s.detail)}`;
        pipe.appendChild(se);
      });
    }
  });
  // seams that span non-adjacent stages: append once after the pipeline
  (DATA.seams||[]).filter(s => !s.between || Math.abs(DATA.stages.findIndex(x=>x.id===s.between[0]) - DATA.stages.findIndex(x=>x.id===s.between[1])) > 1).forEach(s => {
    const se = document.createElement('div');
    se.className = 'seam'; se.style.marginLeft = '34px';
    se.innerHTML = `<b>⟳ ${esc(s.name)}</b> — ${esc(s.detail)}`;
    pipe.appendChild(se);
  });
}

render();

// copy-to-clipboard on file anchors
pipe.addEventListener('click', e => {
  const t = e.target.closest('.m-file'); if(!t) return;
  e.stopPropagation();
  navigator.clipboard?.writeText(t.dataset.copy || t.textContent).then(() => {
    t.classList.add('copied'); const o = t.textContent; t.textContent = 'copied ✓';
    setTimeout(() => { t.textContent = o; t.classList.remove('copied'); }, 900);
  });
});

// filter
document.getElementById('q').addEventListener('input', e => {
  const q = e.target.value.trim().toLowerCase();
  document.querySelectorAll('.stage').forEach(st => {
    let any = !q;
    st.querySelectorAll('.method').forEach(m => {
      const hit = !q || (m.dataset.text||'').includes(q);
      m.classList.toggle('hidden', !hit); any = any || hit;
    });
    const clsHit = !q || st.querySelector('.cls').textContent.toLowerCase().includes(q) || st.querySelector('.label').textContent.toLowerCase().includes(q);
    st.classList.toggle('hidden', !(any || clsHit));
    if(q && (any || clsHit)) { st.classList.add('open'); st.querySelector('.stage-head').setAttribute('aria-expanded', 'true'); }
  });
});

// expand all
let allOpen = false;
document.getElementById('expandAll').addEventListener('click', e => {
  allOpen = !allOpen;
  document.querySelectorAll('.stage').forEach(s => { s.classList.toggle('open', allOpen); s.querySelector('.stage-head').setAttribute('aria-expanded', allOpen); });
  e.target.textContent = allOpen ? 'Collapse all' : 'Expand all';
});

// theme toggle
document.getElementById('themeBtn').addEventListener('click', e => {
  const r = document.documentElement, dark = r.getAttribute('data-theme')==='dark';
  r.setAttribute('data-theme', dark ? 'light' : 'dark');
  e.target.textContent = dark ? 'Dark' : 'Light';
});
</script>
</body>
</html>
"""



def render_platform(root: Path) -> tuple[str, list[str]]:
    flows = extract_flows(root)
    graphs = {"__GATES__": extract_gates(root), "__MODULES__": extract_modules(root), "__FLOWS__": flows}
    page = PAGE_PLATFORM
    for token, g in graphs.items():
        page = page.replace(token, json.dumps(g, ensure_ascii=False).replace("</", "<\\/"))
    return page, flows["problems"]


def render_pipeline(root: Path) -> tuple[str, list[str]]:
    data = load_json(root / PIPELINE_STAGES)
    problems = verify_pipeline(root, data)
    page = (PAGE_PIPELINE
            .replace("__TITLE__", html.escape(data.get("title", "NPDev pipeline")))
            .replace("__SUBTITLE__", html.escape(data.get("subtitle", "")))
            .replace("__FOOTER__", html.escape(
                f"Data-driven from {PIPELINE_STAGES}; symbols are re-verified against the sources on every run "
                "(python scripts/docs/generate_platform_graphs.py --check)"))
            .replace("__DATA__", json.dumps(data, ensure_ascii=False).replace("</", "<\\/")))
    return page, problems


def verify_sources(root: Path) -> list[str]:
    """Every problem in the curated data (flow edges and pipeline stages); empty = nothing has drifted."""
    return extract_flows(root)["problems"] + verify_pipeline(root, load_json(root / PIPELINE_STAGES))


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--out", type=Path, default=None, help="output directory (default: <Build root>/docs-graphs)")
    ap.add_argument("--check", action="store_true", help="verify the curated data against the sources; write nothing")
    a = ap.parse_args(argv)
    root = check_root(ROOT)
    if a.check:
        problems = verify_sources(root)
        for p in problems:
            print(f"PROBLEM: {p}")
        print("graph sources: " + (f"{len(problems)} problem(s)" if problems else "OK"))
        return 1 if problems else 0
    out = a.out or (build_root() / "docs-graphs")
    out.mkdir(parents=True, exist_ok=True)
    rc = 0
    for name, fn in (("platform_graphs.html", render_platform), ("pipeline_graph.html", render_pipeline)):
        page, problems = fn(root)
        (out / name).write_text(page, encoding="utf-8", newline="\n")
        print(f"wrote {out / name} ({len(page) // 1024} KB)")
        for p in problems:
            print(f"  PROBLEM: {p}")
            rc = 1
    return rc


if __name__ == "__main__":
    sys.exit(main())
