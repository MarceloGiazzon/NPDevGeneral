#!/usr/bin/env python3
"""Validate the dashboard's curated data -- REFERENCE implementation (copy to scripts/dashboard/validate_dashboard_data.py).

    python scripts/dashboard/validate_dashboard_data.py [--repo DIR] [--data-dir DIR] [--schemas-dir DIR] [--surface-report]

Checks ledger/dashboard/{facets,philosophy,capabilities}.yml and ledger/dashboard/milestones/*.yml against
schemas/dashboard/*.schema.json, then the cross-references a schema cannot see: facet ids, node and faq ids, files that
must exist (sources, evidence, provenBy, workflows, commands), invented capabilities that must never be claimed, and
drive letters (the aiKnowledge portable-tooling check fails the build on them).

Exit 0 = clean (warnings may be printed), 1 = at least one error. Stdlib + PyYAML + jsonschema (both already used in the repo).
--surface-report prints how the surface rules spread the ledger items over the facets, and the surfaces that fell back.
"""

from __future__ import annotations

import argparse
import collections
import datetime as dt
import json
import re
import sys
from pathlib import Path

import yaml
from jsonschema import Draft202012Validator

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "quality"))
import ledger_closed  # noqa: E402

REPO_DEFAULT = Path(__file__).resolve().parents[2]  # scripts/dashboard/<this> -> repo root (arithmetic, never a name)

FORBIDDEN = [  # invented by the first prototype; NONE of these exists in NPDev
    "@NpdevHook", "@NpdevEndpoint", "extensions/java", "backend-solo", "npdev widget new", "widget-sdk",
    "@npdev/", "Render.com", "Fly.io", "browser sandbox", "Linux sandbox in the browser",
]
DRIVE_LETTER = re.compile(r"(?<![A-Za-z0-9])[A-Za-z]:[\\/]")
SCHEMA_FILES = {
    "facets": "facets.schema.json",
    "philosophy": "philosophy.schema.json",
    "capabilities": "capabilities.schema.json",
    "milestone": "milestone.schema.json",
    "ownerQuestions": "owner-questions.schema.json",
}


class Report:
    def __init__(self):
        self.errors: list[str] = []
        self.warnings: list[str] = []

    def err(self, where: str, msg: str):
        self.errors.append(f"ERROR   {where}: {msg}")

    def warn(self, where: str, msg: str):
        self.warnings.append(f"WARNING {where}: {msg}")


def jsonable(value):
    """YAML turns 2026-12-11 into a date object; schemas expect strings."""
    if isinstance(value, (dt.date, dt.datetime)):
        return value.isoformat()
    if isinstance(value, dict):
        return {k: jsonable(v) for k, v in value.items()}
    if isinstance(value, list):
        return [jsonable(v) for v in value]
    return value


def load_yaml(path: Path, rep: Report):
    if not path.is_file():
        rep.err(path.name, "file missing")
        return None
    text = path.read_text(encoding="utf-8")
    for n, line in enumerate(text.splitlines(), 1):
        if DRIVE_LETTER.search(line) and not line.lstrip().startswith("#"):
            rep.err(f"{path.name}:{n}", "drive letter in data (portable-tooling check would fail)")
    try:
        return jsonable(yaml.safe_load(text))
    except yaml.YAMLError as exc:
        rep.err(path.name, f"invalid YAML: {exc}")
        return None


def schema_check(doc, schema_path: Path, name: str, rep: Report):
    schema = json.loads(schema_path.read_text(encoding="utf-8"))
    for e in sorted(Draft202012Validator(schema).iter_errors(doc), key=lambda e: list(e.path)):
        loc = "/".join(str(p) for p in e.path) or "(root)"
        rep.err(name, f"schema: {loc}: {e.message[:300]}")


def must_exist(repo: Path, rel: str, where: str, rep: Report, warn_only: bool = False):
    if DRIVE_LETTER.search(rel):
        rep.err(where, f"absolute path not allowed: {rel}")
        return
    if not (repo / rel).exists():
        (rep.warn if warn_only else rep.err)(where, f"path does not exist: {rel}")


def check_facets(doc, rep: Report) -> set[str]:
    ids = [f["id"] for f in doc["facets"]]
    for fid, n in collections.Counter(ids).items():
        if n > 1:
            rep.err("facets.yml", f"duplicate facet id {fid}")
    idx = sorted(f["index"] for f in doc["facets"])
    if idx != list(range(1, len(idx) + 1)):
        rep.err("facets.yml", f"indexes must be 1..{len(idx)} with no gaps, got {idx}")
    lenses = {l["id"] for l in doc["lenses"]}
    for f in doc["facets"]:
        if f["lens"] not in lenses:
            rep.err("facets.yml", f"facet {f['id']}: unknown lens {f['lens']}")
    fset = set(ids)
    for r in doc["surfaceRules"]:
        if r["facet"] not in fset:
            rep.err("facets.yml", f"surface rule {r['match']!r}: unknown facet {r['facet']}")
        try:
            re.compile(r["match"])
        except re.error as exc:
            rep.err("facets.yml", f"surface rule {r['match']!r}: bad regex: {exc}")
    if doc["fallbackFacet"] not in fset:
        rep.err("facets.yml", f"unknown fallbackFacet {doc['fallbackFacet']}")
    for a, b in doc.get("links", []):
        for x in (a, b):
            if x not in fset:
                rep.err("facets.yml", f"link names unknown facet {x}")
    return fset


def walk_nodes(nodes, depth=2):
    for n in nodes or []:
        yield n, depth
        yield from walk_nodes(n.get("children"), depth + 1)


def scan_forbidden(text: str, where: str, rep: Report):
    low = text.lower()
    for bad in FORBIDDEN:
        if bad.lower() in low:
            rep.err(where, f"claims an invented capability: {bad!r}")


def check_capabilities(doc, facets: set[str], repo: Path, rep: Report) -> tuple[set[str], set[str]]:
    node_ids, faq_ids = [], []
    seen_facets = collections.Counter(f["facet"] for f in doc["facets"])
    for fid, n in seen_facets.items():
        if fid not in facets:
            rep.err("capabilities.yml", f"unknown facet {fid}")
        if n > 1:
            rep.err("capabilities.yml", f"facet {fid} listed {n} times")
    for fid in facets - set(seen_facets):
        rep.warn("capabilities.yml", f"facet {fid} has no capability tree")

    def check_faq(faq, where):
        faq_ids.append(faq["id"])
        w = f"capabilities.yml {faq['id']}"
        text = " ".join([faq.get("answer") or "", faq.get("answerPt") or "", faq.get("snippet") or ""]
                        + faq.get("steps", []) + faq.get("options", []))
        scan_forbidden(text, w, rep)
        if faq.get("answer") is not None and not faq.get("provenBy"):
            rep.err(w, "an answer without provenBy is not allowed")
        if faq.get("snippet") and not faq.get("provenBy"):
            rep.err(w, "a snippet must be copied from a file listed in provenBy")
        for p in faq.get("provenBy", []):
            must_exist(repo, p, w, rep)
        for p in faq.get("answerSources", []):
            must_exist(repo, p, w, rep, warn_only=True)

    for f in doc["facets"]:
        for faq in f.get("faq", []):
            check_faq(faq, f["facet"])
        facet_nodes = set()
        for node, depth in walk_nodes(f["nodes"]):
            node_ids.append(node["id"])
            facet_nodes.add(node["id"])
            w = f"capabilities.yml {node['id']}"
            if depth > 4:
                rep.err(w, f"depth L{depth} is deeper than L4")
            if node.get("exists") in ("present", "partial") and not node.get("evidence"):
                rep.err(w, f"exists: {node['exists']} needs evidence")
            for p in node.get("evidence", []):
                must_exist(repo, p, w, rep)
            scan_forbidden(" ".join([node.get("title", ""), node.get("subtitle", "")]), w, rep)
        for faq in f.get("faq", []):
            if faq.get("node") and faq["node"] not in facet_nodes:
                rep.err(f"capabilities.yml {faq['id']}", f"node {faq['node']!r} is not a node of facet {f['facet']}")
    for name, ids in (("node", node_ids), ("faq", faq_ids)):
        for i, n in collections.Counter(ids).items():
            if n > 1:
                rep.err("capabilities.yml", f"duplicate {name} id {i}")
    fq = set(faq_ids)
    for q in doc.get("quickFaqs", []):
        if q["faq"] not in fq:
            rep.err("capabilities.yml", f"quickFaq {q['label']!r} points to unknown faq {q['faq']}")
    return set(node_ids), fq


def check_philosophy(doc, facets: set[str], repo: Path, rep: Report):
    codes = collections.Counter(a["code"] for a in doc["axioms"])
    for c, n in codes.items():
        if n > 1:
            rep.err("philosophy.yml", f"duplicate code {c}")
    bounds = {p.stem for p in (repo / "ledger" / "boundaries").glob("*.yml")}
    for a in doc["axioms"]:
        w = f"philosophy.yml {a['id']}"
        for fid in a["relatedFacets"]:
            if fid not in facets:
                rep.err(w, f"unknown facet {fid}")
        for p in a["sources"]:
            must_exist(repo, p, w, rep)
        for b in a.get("boundaryRefs", []):
            if b not in bounds:
                rep.err(w, f"unknown boundary {b}")
        scan_forbidden(" ".join([a["answer"], a["headline"]] + a["bullets"]), w, rep)
    if doc.get("ownerApproved") is None:
        rep.warn("philosophy.yml", "ownerApproved is null: the page shows a DRAFT ribbon")


def check_milestone(doc, name: str, facets: set[str], nodes: set[str], repo: Path, rep: Report):
    ids = collections.Counter(c["id"] for c in doc["criteria"])
    for i, n in ids.items():
        if n > 1:
            rep.err(name, f"duplicate criterion id {i}")
    items = {p.stem for p in (repo / "ledger" / "items").glob("*.yml")}
    items |= {e["id"] for e in ledger_closed.load_entries(repo / "ledger")}
    cadence_file = repo / "scripts" / "quality" / "verification-cadence.json"
    gate_ids = {g["id"] for g in json.loads(cadence_file.read_text(encoding="utf-8")).get("checks", [])} if cadence_file.is_file() else set()
    workflows = {p.name for p in (repo / ".github" / "workflows").glob("*.yml")}
    per_facet = collections.Counter()
    for c in doc["criteria"]:
        w = f"{name} {c['id']}"
        per_facet[c["facet"]] += 1
        if c["facet"] not in facets:
            rep.err(w, f"unknown facet {c['facet']}")
        if c.get("node") and c["node"] not in nodes:
            rep.err(w, f"unknown capabilities node {c['node']}")
        v = c["verifier"]
        k = v["kind"]
        if k == "ci-workflow" and v["workflow"] not in workflows:
            rep.err(w, f"no such workflow .github/workflows/{v['workflow']}")
        elif k == "gate-cadence":
            for g in v["gates"]:
                if g not in gate_ids:
                    rep.err(w, f"gate {g} is not an id in scripts/quality/verification-cadence.json")
        elif k == "ledger-item" and v["id"] not in items:
            rep.err(w, f"no such ledger item {v['id']}")
        elif k == "ledger" and v["where"].get("facet") and v["where"]["facet"] not in facets:
            rep.err(w, f"ledger.where.facet unknown: {v['where']['facet']}")
        elif k == "file-exists":
            for p in v["paths"]:
                must_exist(repo, p, w, rep, warn_only=True)  # a missing file is a legitimate 'unmet', not a data error
        elif k == "json-metric" and not re.match(r"^\{(build|repo)\}/", v["file"]):
            rep.err(w, "json-metric file must start with {build}/ or {repo}/")
        elif k == "command":
            argv = v["argv"]
            if argv[0] != "python" or len(argv) < 2 or not argv[1].startswith("scripts/quality/"):
                rep.err(w, "command must be: python scripts/quality/<script>.py [args]")
            else:
                must_exist(repo, argv[1], w, rep)
        elif k == "manual" and v["judgedBy"] == "ai" and v["state"] == "unknown":
            rep.warn(w, "an AI-judged manual criterion should carry a real state, not unknown")
    for fid in facets - set(per_facet):
        rep.warn(name, f"facet {fid} has no criterion: its readiness will show as 'no data'")


def surface_report(repo: Path, facets_doc: dict):
    rules = [(re.compile(r["match"]), r["facet"]) for r in facets_doc["surfaceRules"]]
    per, fell = collections.Counter(), collections.Counter()
    for p in (repo / "ledger" / "items").glob("*.yml"):
        it = yaml.safe_load(p.read_text(encoding="utf-8")) or {}
        s = " ".join(str(it.get("surface") or "").split()).lower()
        facet = it.get("facet")
        if not facet:
            facet = next((f for rx, f in rules if rx.search(s)), None)
            if facet is None:
                facet = facets_doc["fallbackFacet"]
                fell[s[:80]] += 1
        per[facet] += 1
    total = sum(per.values())
    print(f"ledger items: {total}")
    for f, n in per.most_common():
        print(f"  {f:15} {n:4}")
    print(f"fell back to {facets_doc['fallbackFacet']}: {sum(fell.values())} ({len(fell)} distinct surfaces); top 25:")
    for s, n in fell.most_common(25):
        print(f"  {n:3}  {s}")


def check_owner_questions(doc, facets: set[str], repo: Path, rep: Report):
    seen = set()
    for q in doc["questions"]:
        w = f"owner-questions.yml {q['id']}"
        if q["id"] in seen:
            rep.err(w, "duplicate id")
        seen.add(q["id"])
        if q["facet"] not in facets:
            rep.err(w, f"unknown facet {q['facet']}")
        ans = q.get("answer")
        if ans:
            if not ans.get("evidence"):
                rep.warn(w, "the answer lists no evidence")
            for p in ans.get("evidence", []):
                if not p.startswith("https://") and not (repo / p.split("#", 1)[0]).exists():
                    rep.err(w, f"evidence file missing: {p}")
        elif q.get("recheck"):
            rep.warn(w, "recheck is true but the question has no answer yet")


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--repo", default=str(REPO_DEFAULT))
    ap.add_argument("--data-dir", default=None, help="default: <repo>/ledger/dashboard")
    ap.add_argument("--schemas-dir", default=None, help="default: <repo>/schemas/dashboard")
    ap.add_argument("--surface-report", action="store_true")
    a = ap.parse_args(argv)
    repo = Path(a.repo).resolve()
    data = Path(a.data_dir) if a.data_dir else repo / "ledger" / "dashboard"
    schemas = Path(a.schemas_dir) if a.schemas_dir else repo / "schemas" / "dashboard"
    rep = Report()

    docs = {}
    for key, fname in (("facets", "facets.yml"), ("philosophy", "philosophy.yml"), ("capabilities", "capabilities.yml"),
                       ("ownerQuestions", "owner-questions.yml")):
        docs[key] = load_yaml(data / fname, rep)
        if docs[key] is not None:
            schema_check(docs[key], schemas / SCHEMA_FILES[key], fname, rep)
    milestones = {}
    for p in sorted((data / "milestones").glob("*.yml")):
        milestones[p.name] = load_yaml(p, rep)
        if milestones[p.name] is not None:
            schema_check(milestones[p.name], schemas / SCHEMA_FILES["milestone"], f"milestones/{p.name}", rep)
    if not milestones:
        rep.err("milestones/", "no milestone file")

    if not rep.errors:  # cross-references only make sense on schema-valid documents
        facets = check_facets(docs["facets"], rep)
        nodes, _faqs = check_capabilities(docs["capabilities"], facets, repo, rep)
        check_philosophy(docs["philosophy"], facets, repo, rep)
        check_owner_questions(docs["ownerQuestions"], facets, repo, rep)
        for name, m in milestones.items():
            check_milestone(m, f"milestones/{name}", facets, nodes, repo, rep)

    for line in rep.warnings + rep.errors:
        print(line)
    if a.surface_report and docs.get("facets"):
        surface_report(repo, docs["facets"])
    print(f"validate_dashboard_data: {len(rep.errors)} error(s), {len(rep.warnings)} warning(s)")
    return 1 if rep.errors else 0


if __name__ == "__main__":
    sys.exit(main())
