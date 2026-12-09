#!/usr/bin/env python3
"""`npdev pack workshop seed-review` -- the Opus review of a seed, as files (T3 of the complete-seed plan, gate G3).

    npdev pack workshop seed-review select [--batch-size 8] [--again] [--json]
    npdev pack workshop seed-review prompt (--batch N | <id> ...) [--name b01] [--out FILE]
    npdev pack workshop seed-review record <verdicts.json> [--batch NAME] [--reviewer opus-5.5] [--tokens N]
    npdev pack workshop seed-review accept-green [--dry-run]

This module NEVER calls an AI. The session that runs the plan launches the reviewing agent (Opus) with the prompt this module writes, and
hands the agent's JSON answer back to `record`. What lives here is everything around the call that must be exact:

  select        which objects the reviewer reads: RED and AMBER objects, every solution and app, the listed first-release packs, and a
                stable-hash sample of the GREEN packs (rubric.json -> sampling). Only the newest version of each pack; an object whose
                audited run already has a ledger line is not asked again (--again lifts that).
  prompt        the batch prompt, built from rubric.json (criteria, hard failures, verdict rule, defect codes, actions) and the digests of
                `seed-audit` (never the raw requests), plus a short summary of each pack.json and the brief of an app.
  record        validates the answer against the rubric -- fixed schema, one defect code and one action per finding, evidence that is not
                invented, and a verdict that FOLLOWS the scores and the hard failures -- then writes verdict/<stem>-<run>.json and one line
                of ledger.jsonl per object. A bad answer writes nothing and says exactly what to ask the reviewer to fix.
  accept-green  the GREEN packs the sample did not select get a machine PASS line (reviewer machine-green), but only once the sampled
                GREEN reviews prove the audit is trustworthy (rubric.json -> sampling.acceptGreen*).

A third REVISE of the same object is marked `decision: owner` in the ledger: no fourth round. Stdlib only; English/ASCII only.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import npdev_seed_audit as sa

LEDGER_FILE, VERDICT_DIR, BATCH_DIR, RUBRIC_FILE = "ledger.jsonl", "verdict", "batches", "rubric.json"
CRITERIA = ("C1", "C2", "C3", "C4", "C5", "C6", "C7", "C8")
VERDICTS = ("PASS", "REVISE", "REJECT")
SCHEMA_VERSION = "npdev-seed-verdict.v1"
MACHINE_REVIEWER = "machine-green"


class ReviewError(Exception):
    """A refusal with a sentence the author can act on."""


# ---- files --------------------------------------------------------------------------------------------------------------

def quality_dir(root: Path) -> Path:
    return root / sa.SEED_QUALITY


def load_rubric(root: Path) -> dict:
    path = quality_dir(root) / RUBRIC_FILE
    if not path.is_file():
        raise ReviewError(f"no {RUBRIC_FILE} in {quality_dir(root).name}/ (the criteria live there, not in the code)")
    try:
        rubric = json.loads(path.read_text(encoding="utf-8"))
    except ValueError as exc:
        raise ReviewError(f"{RUBRIC_FILE} is not JSON: {exc}")
    for key in ("criteria", "defects", "actions", "limits", "sampling", "verdictRules", "hardFailures"):
        if key not in rubric:
            raise ReviewError(f"{RUBRIC_FILE} lacks '{key}'")
    rubric["_digest"] = hashlib.sha256(path.read_bytes()).hexdigest()[:8]
    return rubric


def load_triage(root: Path) -> list[dict]:
    path = quality_dir(root) / sa.TRIAGE_FILE
    if not path.is_file():
        raise ReviewError(f"no {sa.TRIAGE_FILE}: run `npdev pack workshop seed-audit --all` first")
    return json.loads(path.read_text(encoding="utf-8")).get("objects", [])


def read_ledger(root: Path) -> list[dict]:
    path = quality_dir(root) / LEDGER_FILE
    if not path.is_file():
        return []
    out = []
    for line in path.read_text(encoding="utf-8").splitlines():
        if line.strip():
            try:
                out.append(json.loads(line))
            except ValueError:
                pass
    return out


def append_ledger(root: Path, entries: list[dict]) -> None:
    quality_dir(root).mkdir(parents=True, exist_ok=True)
    with open(quality_dir(root) / LEDGER_FILE, "a", encoding="utf-8", newline="\n") as f:
        for entry in entries:
            f.write(json.dumps(entry, ensure_ascii=False, sort_keys=True) + "\n")


def seed_tokens(root: Path, obj_id: str) -> int | None:
    """Tokens the Mockuper AI spent on this pack, summed from the seed ledger; None when it has no line."""
    path = root / "seed-ledger.jsonl"
    if not path.is_file() or "@" not in obj_id:
        return None
    pack, _, version = obj_id.partition("@")
    total, seen = 0, False
    for line in path.read_text(encoding="utf-8").splitlines():
        try:
            row = json.loads(line)
        except ValueError:
            continue
        if row.get("pack") == pack and row.get("version") == version:
            seen = True
            total += int(row.get("tokens_spent") or 0)
    return total if seen else None


# ---- selection ----------------------------------------------------------------------------------------------------------

def green_sampled(obj_id: str, fraction: float) -> bool:
    return int(hashlib.sha1(obj_id.encode("utf-8")).hexdigest(), 16) % 10000 < int(fraction * 10000)


def reviewed_runs(ledger: list[dict]) -> set[tuple[str, str]]:
    return {(e.get("id"), e.get("run")) for e in ledger}


def always_review(obj: dict, rubric: dict) -> bool:
    sampling = rubric["sampling"]
    return obj["kind"] in sampling.get("alwaysReviewKinds", []) or obj["id"] in sampling.get("alwaysReviewIds", [])


def red_waiting(objects: list[dict], ledger: list[dict]) -> list[str]:
    """RED objects of the newest version that no ledger line covers: they are fixed by the machine first (OVERRIDE/DRAFTER/RESEED), then audited again."""
    done = reviewed_runs(ledger)
    return [o["id"] for o in objects if o["triage"] == "RED" and o.get("latestVersion", True) and (o["id"], o["stamp"]) not in done]


def select_for_review(objects: list[dict], rubric: dict, ledger: list[dict], again: bool = False, include_red: bool = False) -> list[dict]:
    """The objects the reviewer must read, each with the reason it was picked: AMBER first, then solutions and apps, then the GREEN sample.

    RED objects wait for their automatic fix (the plan's D1-D2 step) and reach the reviewer only after it, when the audit is no longer RED;
    include_red lets the reviewer read them anyway (the pilot does, to calibrate the rubric)."""
    done = set() if again else reviewed_runs(ledger)
    picked = []
    for obj in objects:
        if not obj.get("latestVersion", True) or (obj["id"], obj["stamp"]) in done:
            continue
        if obj["triage"] == "RED":
            if not include_red:
                continue
            reason = "red"
        elif obj["triage"] == "AMBER":
            reason = "amber"
        elif always_review(obj, rubric):
            reason = "always"
        elif green_sampled(obj["id"], rubric["sampling"]["greenFraction"]):
            reason = "green-sample"
        else:
            continue
        picked.append({"id": obj["id"], "kind": obj["kind"], "triage": obj["triage"], "stamp": obj["stamp"], "reason": reason})
    order = {"red": 0, "amber": 1, "always": 2, "green-sample": 3}
    picked.sort(key=lambda p: (order[p["reason"]], p["kind"] != "app", p["id"]))
    return picked


def unsampled_green(objects: list[dict], rubric: dict, ledger: list[dict]) -> list[dict]:
    done = reviewed_runs(ledger)
    return [o for o in objects if o["triage"] == "GREEN" and o.get("latestVersion", True) and o["kind"] == "pack"
            and not always_review(o, rubric) and not green_sampled(o["id"], rubric["sampling"]["greenFraction"])
            and (o["id"], o["stamp"]) not in done]


def batches_of(items: list, size: int) -> list[list]:
    return [items[i:i + size] for i in range(0, len(items), size)]


# ---- the prompt ---------------------------------------------------------------------------------------------------------

def summarize_pack(pack: dict) -> dict:
    """A short, stable summary of a pack.json: what the reviewer needs to judge the data, nothing else."""
    out = {"pack": pack.get("pack"), "version": pack.get("version"), "category": pack.get("category"),
           "description": (pack.get("description") or "")[:200]}
    if pack.get("packs"):
        out["members"] = [m.get("pack") if isinstance(m, dict) else m for m in pack["packs"]][:40]
    concepts = []
    for concept in (pack.get("concepts") or [])[:12]:
        fields = [f"{f.get('name')}:{f.get('type')}{'*' if f.get('required') else ''}" for f in (concept.get("fields") or [])[:14]]
        access = json.dumps(concept.get("access") or {})
        concepts.append({"name": concept.get("name"), "fields": fields, "roles": sorted(set(re.findall(r"role\('(\w+)'\)", access)))[:6]})
    if concepts:
        out["concepts"] = concepts
    return out


def find_pack_json(root: Path, obj_id: str) -> Path | None:
    pack, _, version = obj_id.partition("@")
    if not version:
        return None
    found = sorted((root / "packs").glob(f"*/{pack}/{version}/pack.json")) if (root / "packs").is_dir() else []
    return found[0] if found else None


def brief_of(root: Path, obj_id: str) -> dict | None:
    path = quality_dir(root) / "briefs" / f"{sa.brief_name(obj_id.partition('@')[0])}.json"   # apps and solutions have a brief; a pack does not
    return json.loads(path.read_text(encoding="utf-8")) if path.is_file() else None


def load_item(root: Path, obj_id: str, kind: str) -> dict:
    digest_path = quality_dir(root) / sa.DIGEST_DIR / f"{sa.file_stem(obj_id)}.json"
    if not digest_path.is_file():
        raise ReviewError(f"{obj_id}: no digest (run `npdev pack workshop seed-audit {obj_id}` first)")
    item = {"id": obj_id, "kind": kind, "digest": json.loads(digest_path.read_text(encoding="utf-8"))}
    pack_path = find_pack_json(root, obj_id)
    if pack_path:
        try:
            item["pack"] = summarize_pack(json.loads(pack_path.read_text(encoding="utf-8")))
        except ValueError:
            pass
    brief = brief_of(root, obj_id)
    if brief:
        item["brief"] = brief
    return item


def rubric_text(rubric: dict) -> str:
    lim = rubric["limits"]
    lines = ["CRITERIA (score each 0-3; C7 is null for kind \"pack\"):"]
    for code in CRITERIA:
        c = rubric["criteria"][code]
        lines.append(f"  {code} {c['name']} [{'/'.join(c['appliesTo'])}]: {c['definition']}")
    lines.append("SCALE: " + "; ".join(f"{k} = {v}" for k, v in rubric["scale"].items()))
    lines.append("HARD FAILURES (set \"hard\": true on that finding; the verdict must be REJECT):")
    lines += [f"  {h['id']} ({h['defect']}): {h['text']}" for h in rubric["hardFailures"]]
    rules = rubric["verdictRules"]
    lines.append("VERDICT RULE: PASS = " + rules["PASS"] + ". REVISE = " + rules["REVISE"] + ". REJECT = " + rules["REJECT"] + ".")
    lines.append("DEFECT CODES (pick exactly one per finding) and the usual action:")
    lines += [f"  {code} {d['name']} -> {d['default']}" + (f" (or {', '.join(d['alternatives'])})" if d["alternatives"] else "")
              for code, d in sorted(rubric["defects"].items())]
    lines.append("ACTIONS (pick exactly one per finding):")
    lines += [f"  {name}: {text}" for name, text in rubric["actions"].items()]
    lines.append(f"LIMITS: at most {lim['findingsPerObject']} findings per object, most serious first; evidence <= {lim['evidenceChars']} chars; "
                 f"suggestion <= {lim['suggestionChars']}; notes <= {lim['notesChars']}.")
    return "\n".join(lines)


ANSWER_SHAPE = {"id": "<object id exactly as given>", "verdict": "PASS|REVISE|REJECT",
                "scores": {"C1": 2, "C2": 3, "C3": 3, "C4": 1, "C5": 2, "C6": 3, "C7": None, "C8": 3},
                "findings": [{"code": "D06", "table": "<table>", "column": "<column or null>", "hard": False,
                              "evidence": "<a real value copied from the digest>", "fix": "OVERRIDE|RESEED|DRAFTER|MOCKUPER|PACK|BRIEF",
                              "suggestion": "<one concrete line>"}],
                "notes": "<one or two lines>"}


def build_prompt(items: list[dict], rubric: dict) -> str:
    head = [
        "You review the QUALITY of seed data that a program (the Mockuper) generated for Brazilian business apps. The data is in pt_BR; "
        "this prompt is in English. The author of the data is a free AI model; you are the stronger second reader.",
        f"Input: {len(items)} object(s). Each has a machine digest (counts, the signals an automatic audit found, sample rows, chains), "
        "a short summary of the pack, and, for apps, the brief.",
        "RULES:",
        "- Use ONLY what is in the objects below. Do not invent rows. Every finding quotes a real value from the digest in \"evidence\".",
        "- HOW TO READ A DIGEST: a sample row leaves out empty values and bare ids, so an omitted column is empty (\"emptyCols\" lists the "
        "columns a table leaves empty in 80%+ of its rows); \"#\" is the row's own number n in its table (from 0, in creation order) and "
        "\"->Table#n\" is a link to the row of that table whose \"#\" is n; "
        "\"tables\" counts the rows per table (for an app or solution the brief's chain tables come first, 0 = none was made); text is cut "
        "at 36 characters.",
        "- Judge business sense, not only format: a value can be valid and still make no sense (an approver role in free text, a ceiling of null on "
        "every tier, a payment before its invoice). The machine signals are hints, not a verdict.",
        "- Scores are INTEGERS 0-3 (no halves, no decimals): the mean is computed by the recorder, not by you.",
        "- No praise. A PASS may have an empty findings list; REVISE and REJECT need at least one finding.",
        "- Answer with ONLY a JSON array: one element per object, in the input order, no prose, no code fence.",
        "ELEMENT SHAPE:", json.dumps(ANSWER_SHAPE, indent=1), "", rubric_text(rubric), f"RUBRIC VERSION: {rubric['_digest']}", ""]
    body = []
    for n, item in enumerate(items, 1):
        body.append(f"### OBJECT {n}/{len(items)}: {item['id']} (kind: {item['kind']})")
        for key in ("pack", "brief", "digest"):
            if item.get(key) is not None:
                body.append(f"{key}: " + json.dumps(item[key], ensure_ascii=False, separators=(",", ":")))
        body.append("")
    return "\n".join(head + body)


# ---- the answer ---------------------------------------------------------------------------------------------------------

def extract_json_array(text: str):
    text = text.strip()
    fenced = re.search(r"```(?:json)?\s*(.*?)```", text, re.S)
    if fenced:
        text = fenced.group(1).strip()
    start, end = text.find("["), text.rfind("]")
    if start < 0 or end < start:
        raise ReviewError("the answer holds no JSON array")
    try:
        return json.loads(text[start:end + 1])
    except ValueError as exc:
        raise ReviewError(f"the answer is not valid JSON: {exc}")


def scored(scores: dict) -> list[int]:
    return [v for v in scores.values() if isinstance(v, int)]


def expected_verdict(scores: dict, hard: bool, rubric: dict) -> str:
    """The verdict the rubric dictates for these scores; the reviewer cannot argue with the arithmetic."""
    if hard:
        return "REJECT"
    values = scored(scores)
    mean = sum(values) / len(values) if values else 0
    rules = rubric["verdictRules"]
    if mean >= rules["passMean"] and min(values, default=0) >= rules["passMin"]:
        return "PASS"
    return "REVISE" if mean >= rules["reviseMean"] else "REJECT"


def evidence_supported(evidence: str, digest_text: str) -> bool:
    """Is the quoted evidence really in the digest? At least 60% of its words (3+ characters) must be: a paraphrase passes, an invented value does not."""
    words = [w for w in re.findall(r"[\w.,/-]{3,}", evidence.lower())]
    return not words or sum(w in digest_text for w in words) / len(words) >= 0.6


def validate_one(entry, kind: str, rubric: dict, digest_text: str, errors: list[str], warnings: list[str]) -> dict | None:
    lim, name = rubric["limits"], entry.get("id") if isinstance(entry, dict) else "?"
    problems = []
    if entry.get("verdict") not in VERDICTS:
        problems.append(f"verdict '{entry.get('verdict')}' is not one of {'/'.join(VERDICTS)}")
    scores = entry.get("scores")
    if not isinstance(scores, dict) or set(scores) != set(CRITERIA):
        problems.append("scores must have exactly C1..C8")
        scores = {}
    for code in CRITERIA if scores else ():
        value = scores.get(code)
        applies = kind in rubric["criteria"][code]["appliesTo"]
        if not applies and value is not None:
            problems.append(f"{code} must be null for kind {kind}")
        elif applies and (not isinstance(value, int) or isinstance(value, bool) or not 0 <= value <= 3):
            problems.append(f"{code} must be an integer 0-3")
    findings = entry.get("findings")
    if not isinstance(findings, list):
        problems.append("findings must be an array")
        findings = []
    if len(findings) > lim["findingsPerObject"]:
        problems.append(f"{len(findings)} findings, at most {lim['findingsPerObject']}")
    hard = False
    for n, f in enumerate(findings, 1):
        if not isinstance(f, dict):
            problems.append(f"finding {n} is not an object")
            continue
        if f.get("code") not in rubric["defects"]:
            problems.append(f"finding {n}: code '{f.get('code')}' is not a defect code (D01..D12)")
        if f.get("fix") not in rubric["actions"]:
            problems.append(f"finding {n}: fix '{f.get('fix')}' is not one of {'/'.join(rubric['actions'])}")
        evidence, suggestion = f.get("evidence"), f.get("suggestion")
        if not isinstance(evidence, str) or not evidence.strip() or len(evidence) > lim["evidenceChars"]:
            problems.append(f"finding {n}: evidence must be 1-{lim['evidenceChars']} characters")
        elif digest_text and not evidence_supported(evidence, digest_text):
            warnings.append(f"{name}: finding {n} evidence not found in the digest: {evidence[:60]}")
        if not isinstance(suggestion, str) or not suggestion.strip() or len(suggestion) > lim["suggestionChars"]:
            problems.append(f"finding {n}: suggestion must be 1-{lim['suggestionChars']} characters")
        if not isinstance(f.get("table"), str) or not f.get("table"):
            problems.append(f"finding {n}: table is required (use * for the whole object)")
        hard = hard or f.get("hard") is True
    notes = entry.get("notes", "")
    if not isinstance(notes, str) or len(notes) > lim["notesChars"]:
        problems.append(f"notes must be text of at most {lim['notesChars']} characters")
    if entry.get("verdict") in ("REVISE", "REJECT") and not findings:
        problems.append(f"{entry.get('verdict')} without a finding: every REVISE/REJECT needs at least one defect code")
    if not problems and scores:
        want = expected_verdict(scores, hard, rubric)
        if entry["verdict"] != want:
            problems.append(f"verdict {entry['verdict']} does not follow the rubric: the scores"
                            f"{' and the hard failure' if hard else ''} give {want}")
    if problems:
        errors += [f"{name}: {p}" for p in problems]
        return None
    return {"id": entry["id"], "verdict": entry["verdict"], "scores": scores, "findings": findings, "notes": notes, "hard": hard}


def validate_verdicts(text: str, kinds: dict[str, str], rubric: dict, digests: dict[str, str] | None = None,
                      require_all: bool = True) -> tuple[list[dict], list[str], list[str]]:
    """(valid verdicts, errors, warnings) for the reviewer's answer. `kinds` maps each expected object id to its kind."""
    raw = extract_json_array(text)
    if not isinstance(raw, list):
        raise ReviewError("the answer must be a JSON array")
    errors, warnings, good, seen = [], [], [], set()
    for entry in raw:
        if not isinstance(entry, dict) or entry.get("id") not in kinds:
            errors.append(f"unknown object id: {entry.get('id') if isinstance(entry, dict) else entry!r}")
            continue
        if entry["id"] in seen:
            errors.append(f"{entry['id']}: answered twice")
            continue
        seen.add(entry["id"])
        one = validate_one(entry, kinds[entry["id"]], rubric, (digests or {}).get(entry["id"], "").lower(), errors, warnings)
        if one:
            good.append(one)
    if require_all:
        errors += [f"{i}: no answer" for i in kinds if i not in seen]
    return good, errors, warnings


# ---- the record ---------------------------------------------------------------------------------------------------------

def revise_rounds(ledger: list[dict], obj_id: str) -> int:
    return sum(1 for e in ledger if e.get("id") == obj_id and e.get("verdict") == "REVISE")


def ledger_line(obj: dict, v: dict, rubric: dict, reviewer: str, now: datetime, ledger: list[dict], tokens_review: int | None, root: Path,
                warnings: list[str]) -> dict:
    values = scored(v["scores"])
    rounds = revise_rounds(ledger, obj["id"]) + (1 if v["verdict"] == "REVISE" else 0)
    owner = v["verdict"] == "REVISE" and rounds >= rubric["limits"]["reviseRoundsBeforeOwner"]
    return {"at": now.strftime("%Y-%m-%dT%H:%M:%SZ"), "id": obj["id"], "kind": obj["kind"], "run": obj["stamp"], "verdict": v["verdict"],
            "scores": v["scores"], "mean": round(sum(values) / len(values), 2) if values else None,
            "codes": sorted({f["code"] for f in v["findings"]}), "actions": sorted({f["fix"] for f in v["findings"]}),
            "findings": len(v["findings"]), "reviser": reviewer, "tokensReview": tokens_review, "tokensSeed": seed_tokens(root, obj["id"]),
            "reviseRound": rounds, "decision": "owner" if owner else None, "rubric": rubric["_digest"], "warnings": warnings}


def record_verdicts(root: Path, verdicts: list[dict], rubric: dict, reviewer: str, now: datetime, tokens: int | None = None,
                    warnings: list[str] | None = None) -> list[dict]:
    triage = {o["id"]: o for o in load_triage(root)}
    ledger = read_ledger(root)
    lines, share = [], (round(tokens / len(verdicts)) if tokens and verdicts else None)
    (quality_dir(root) / VERDICT_DIR).mkdir(parents=True, exist_ok=True)
    for v in verdicts:
        obj = triage[v["id"]]
        mine = [w for w in (warnings or []) if w.startswith(v["id"] + ":")]
        line = ledger_line(obj, v, rubric, reviewer, now, ledger, share, root, mine)
        path = quality_dir(root) / VERDICT_DIR / f"{sa.file_stem(v['id'])}-{obj['stamp']}.json"
        path.write_text(json.dumps({"schemaVersion": SCHEMA_VERSION, "reviewer": reviewer, "at": line["at"], "run": obj["stamp"], **v},
                                   indent=1, ensure_ascii=False), encoding="utf-8")
        ledger.append(line)
        lines.append(line)
    append_ledger(root, lines)
    return lines


def accept_green(root: Path, rubric: dict, now: datetime, dry_run: bool = False) -> tuple[list[dict], str]:
    """A machine PASS for the GREEN packs the sample skipped, once the reviewed GREEN sample proves the audit (else ReviewError)."""
    ledger, objects = read_ledger(root), load_triage(root)
    sampling = rubric["sampling"]
    green_ids = {o["id"] for o in objects if o["triage"] == "GREEN"}
    sample = [e for e in ledger if e.get("id") in green_ids and e.get("reviser") != MACHINE_REVIEWER]
    latest = {}
    for e in sample:
        latest[e["id"]] = e
    passed = sum(1 for e in latest.values() if e["verdict"] == "PASS")
    if len(latest) < sampling["acceptGreenMinSample"]:
        raise ReviewError(f"only {len(latest)} GREEN object(s) reviewed; {sampling['acceptGreenMinSample']} are needed before the rest is accepted")
    rate = passed / len(latest)
    if rate < sampling["acceptGreenMinPassRate"]:
        raise ReviewError(f"the reviewed GREEN sample passed {rate:.0%} (< {sampling['acceptGreenMinPassRate']:.0%}): "
                          "the audit misses defects; review more of them or fix the audit")
    todo = unsampled_green(objects, rubric, ledger)
    lines = [{"at": now.strftime("%Y-%m-%dT%H:%M:%SZ"), "id": o["id"], "kind": o["kind"], "run": o["stamp"], "verdict": "PASS", "scores": None,
              "mean": None, "codes": [], "actions": [], "findings": 0, "reviser": MACHINE_REVIEWER, "tokensReview": 0,
              "tokensSeed": seed_tokens(root, o["id"]), "reviseRound": 0, "decision": None, "rubric": rubric["_digest"],
              "warnings": [f"GREEN and not sampled; the reviewed GREEN sample passed {passed}/{len(latest)}"]} for o in todo]
    if lines and not dry_run:
        append_ledger(root, lines)
    return lines, f"{len(lines)} GREEN pack(s) accepted by the machine (sample: {passed}/{len(latest)} PASS)"


# ---- the command --------------------------------------------------------------------------------------------------------

def add_arguments(sub) -> None:
    sr = sub.add_parser("seed-review", help="Files around the Opus review of a seed: select what to review, build the prompt from "
                                            "rubric.json, record the validated verdicts in ledger.jsonl. Never calls an AI.")
    sr.add_argument("action", choices=("select", "prompt", "record", "accept-green"))
    sr.add_argument("items", nargs="*", help="prompt: object ids; record: the file with the reviewer's JSON answer ('-' = stdin)")
    sr.add_argument("--batch-size", type=int, default=None, help="objects per prompt (default: rubric limits.batchSize)")
    sr.add_argument("--batch", default=None, help="prompt: the Nth batch of `select` (1-based); record: the batch name the prompt was made under")
    sr.add_argument("--name", default=None, help="prompt: a name for the batch (default b<N>)")
    sr.add_argument("--out", default=None, help="prompt: also write the prompt text to this file")
    sr.add_argument("--reviewer", default="opus-5.5", help="record: who reviewed")
    sr.add_argument("--tokens", type=int, default=None, help="record: tokens the review call spent (split evenly over the objects)")
    sr.add_argument("--again", action="store_true", help="select: include objects whose audited run already has a ledger line")
    sr.add_argument("--include-red", action="store_true", help="select/prompt: also the RED objects (by default they wait for their automatic fix)")
    sr.add_argument("--dry-run", action="store_true", help="accept-green: only say what would be accepted")
    sr.add_argument("--json", action="store_true")
    sr.add_argument("--root", default=None, help="workshop root")


def main(cli, args, command: str) -> int:
    import npdev_pack_workshop as ws
    root = ws.workshop_root(cli, args.root)
    now = datetime.now(timezone.utc)
    try:
        rubric = load_rubric(root)
        size = args.batch_size or rubric["limits"]["batchSize"]
        if args.action == "select":
            objects, ledger = load_triage(root), read_ledger(root)
            picked = select_for_review(objects, rubric, ledger, args.again, args.include_red)
            groups = batches_of(picked, size)
            if args.json:
                print(json.dumps({"batches": groups}, indent=1))
            else:
                reasons = {}
                for p in picked:
                    reasons[p["reason"]] = reasons.get(p["reason"], 0) + 1
                print(f"{len(picked)} object(s) to review in {len(groups)} batch(es) of up to {size}: "
                      + ", ".join(f"{k} {v}" for k, v in sorted(reasons.items())))
                if not args.include_red:
                    print(f"{len(red_waiting(objects, ledger))} RED object(s) wait for their automatic fix first (--include-red to review them now)")
                for n, group in enumerate(groups, 1):
                    print(f"  batch {n}: " + ", ".join(f"{p['id']}[{p['reason']}]" for p in group))
            return 0
        if args.action == "prompt":
            if args.batch:
                groups = batches_of(select_for_review(load_triage(root), rubric, read_ledger(root), args.again, args.include_red), size)
                if not args.batch.isdigit() or not 1 <= int(args.batch) <= len(groups):
                    raise ReviewError(f"--batch must be 1..{len(groups)}")
                chosen = groups[int(args.batch) - 1]
            elif args.items:
                triage = {o["id"]: o for o in load_triage(root)}
                missing = [i for i in args.items if i not in triage]
                if missing:
                    raise ReviewError(f"not in {sa.TRIAGE_FILE}: {', '.join(missing)}")
                chosen = [{"id": i, "kind": triage[i]["kind"], "stamp": triage[i]["stamp"]} for i in args.items]
            else:
                raise ReviewError("name the objects (<id> ...) or a batch (--batch N)")
            items = [load_item(root, c["id"], c["kind"]) for c in chosen]
            text = build_prompt(items, rubric)
            name = args.name or (f"b{int(args.batch):02d}" if args.batch else "adhoc")
            (quality_dir(root) / BATCH_DIR).mkdir(parents=True, exist_ok=True)
            prompt_path = quality_dir(root) / BATCH_DIR / f"{name}.prompt.txt"
            prompt_path.write_text(text, encoding="utf-8")
            (quality_dir(root) / BATCH_DIR / f"{name}.json").write_text(json.dumps(
                {"name": name, "at": now.strftime("%Y-%m-%dT%H:%M:%SZ"), "rubric": rubric["_digest"], "objects": chosen}, indent=1), encoding="utf-8")
            if args.out:
                Path(args.out).write_text(text, encoding="utf-8")
            print(f"batch {name}: {len(items)} object(s), prompt {len(text.encode('utf-8'))} bytes -> {prompt_path}")
            return 0
        if args.action == "record":
            if len(args.items) != 1:
                raise ReviewError("give the file with the reviewer's JSON answer ('-' for stdin)")
            text = sys.stdin.read() if args.items[0] == "-" else Path(args.items[0]).read_text(encoding="utf-8")
            triage = {o["id"]: o for o in load_triage(root)}
            if args.batch:
                path = quality_dir(root) / BATCH_DIR / f"{args.batch}.json"
                if not path.is_file():
                    raise ReviewError(f"no batch '{args.batch}' (the prompt command writes {BATCH_DIR}/<name>.json)")
                expected = {o["id"]: o["kind"] for o in json.loads(path.read_text(encoding="utf-8"))["objects"]}
            else:
                expected = {i: o["kind"] for i, o in triage.items()}
            digests = {}
            for i in expected:
                p = quality_dir(root) / sa.DIGEST_DIR / f"{sa.file_stem(i)}.json"
                digests[i] = p.read_text(encoding="utf-8") if p.is_file() else ""
            verdicts, errors, warnings = validate_verdicts(text, expected, rubric, digests, require_all=bool(args.batch))
            if errors:
                print("refused: the answer does not follow the rubric; nothing was recorded. Send this back to the reviewer:")
                for e in errors:
                    print(f"  - {e}")
                return 2
            lines = record_verdicts(root, verdicts, rubric, args.reviewer, now, args.tokens, warnings)
            for l in lines:
                print(f"  {l['verdict']:6} {l['id']}  mean {l['mean']}  codes {','.join(l['codes']) or '-'}  actions {','.join(l['actions']) or '-'}"
                      + ("  DECISION: owner" if l["decision"] else ""))
            for w in warnings:
                print(f"  warning: {w}")
            print(f"recorded {len(lines)} verdict(s) in {sa.SEED_QUALITY}/{LEDGER_FILE}")
            return 0
        lines, note = accept_green(root, rubric, now, args.dry_run)
        print(note + (" (dry run: nothing written)" if args.dry_run and lines else ""))
        return 0
    except (ReviewError, sa.AuditError) as exc:
        print(f"refused: {exc}")
        return 2
