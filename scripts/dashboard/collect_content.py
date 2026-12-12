"""Content collector: the two curated pillars, philosophy (03) and capabilities & FAQ (02).

Loads ledger/dashboard/philosophy.yml and capabilities.yml (the validator already checked them) and adds what only a
script can know:
  * every FAQ gets `proof`: {state, files, missing}
      pending   the answer is not written yet (answer is null)
      proven    every file listed in provenBy exists in the repo
      unproven  an answer exists but a provenBy file is missing (or none is listed); `missing` names them
  * `capabilities.coverage[facet]` = {nodes, covered, pct}: the share of the facet's tree nodes whose `exists` is
    present or partial. It is a COVERAGE of the tree, never a readiness.
  * every axiom gets `boundaries`: [{id, title}] resolved from ledger/boundaries (boundaryRefs -> the boundary's title).
Philosophy carries no percentage anywhere.
"""

from __future__ import annotations

import collect_ledger as cl
from dashboard_common import load_yaml

COVERED = ("present", "partial")


def proof_for(faq: dict, repo) -> dict:
    if faq.get("answer") is None:
        return {"state": "pending", "files": [], "missing": []}
    listed = [str(p) for p in faq.get("provenBy") or []]
    files = [p for p in listed if (repo / p.split("#", 1)[0]).exists()]
    missing = [p for p in listed if p not in files]
    state = "proven" if listed and not missing else "unproven"
    return {"state": state, "files": files, "missing": missing}


def _walk(nodes, repo, counts):
    for n in nodes:
        counts["nodes"] += 1
        if n.get("exists") in COVERED:
            counts["covered"] += 1
        _walk(n.get("children") or [], repo, counts)


def owner_question_criteria(repo) -> list[dict]:
    """ledger/dashboard/owner-questions.yml as criterion definitions (verifier kind owner-question, weight 0, never blocking).
    The validator checked the file; a missing or broken file yields no questions, never an exception."""
    doc = load_yaml(repo / "ledger" / "dashboard" / "owner-questions.yml")
    out = []
    for q in (doc.get("questions") if isinstance(doc, dict) else None) or []:
        if not isinstance(q, dict) or not q.get("id") or not q.get("facet") or not q.get("question"):
            continue
        c = {"id": q["id"], "facet": q["facet"], "title": " ".join(str(q["question"]).split()), "weight": 0, "blocking": False,
             "actor": "ai", "verifier": {"kind": "owner-question"}, "oq": q}
        if q.get("questionPt"):
            c["titlePt"] = " ".join(str(q["questionPt"]).split())
        out.append(c)
    return out


def collect(ctx) -> dict:
    repo = ctx["repo"]
    base = repo / "ledger" / "dashboard"
    caps, phil = load_yaml(base / "capabilities.yml"), load_yaml(base / "philosophy.yml")
    if not isinstance(caps, dict) or not isinstance(phil, dict):
        return {"pending": [], "subsystems": [], "philosophy": [], "philosophyApproved": None,
                "capabilities": {"quickFaqs": [], "facets": [], "coverage": {}}, "ok": False,
                "error": "ledger/dashboard/philosophy.yml or capabilities.yml missing or invalid"}
    coverage = {}
    for facet in caps.get("facets", []):
        counts = {"nodes": 0, "covered": 0}
        _walk(facet.get("nodes") or [], repo, counts)
        for f in facet.get("faq") or []:
            f["proof"] = proof_for(f, repo)
        counts["pct"] = None if counts["nodes"] == 0 else int(round(100 * counts["covered"] / counts["nodes"]))
        coverage[facet["facet"]] = counts
    caps["coverage"] = coverage
    titles = {str(b.get("id")): " ".join(str(b.get("title", "")).split()) for b in cl.load_boundaries(repo)}
    axioms = phil.get("axioms") or []
    for a in axioms:
        a["boundaries"] = [{"id": r, "title": titles.get(r, "")} for r in a.get("boundaryRefs") or []]
    return {"pending": [], "subsystems": [], "philosophy": axioms, "philosophyApproved": phil.get("ownerApproved"),
            "capabilities": caps, "ok": True}
