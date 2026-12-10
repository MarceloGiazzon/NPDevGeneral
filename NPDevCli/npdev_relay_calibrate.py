"""`npdev ai relay calibrate`: turn the owner's calibration run into the numbers in relay-targets.json.

The run (a kit kept OUTSIDE the repo) asks each browser chat AI to write N numbered lines of a known shape (OUTPUT tests
o06/o12/o30/o60: 6k..60k characters) and to name the last line of a long pasted list (PASTE tests p40/p80: 40k/80k
characters). The answers are saved as `answers/<target>-<test>[-<n>].txt` and the person notes the plan, the model shown and
whether the chat cut anything off in `results.json`. This module reads that, decides per target and writes
`outputBudgetChars`, `maxPasteChars` and `calibrated: true` into the targets file -- and nothing else.

Rules (the margins the owner approved 2026-12-10; the same 0.8 `relay stats` uses):
  outputBudgetChars = 0.8 x (smallest cut-off point seen, else the largest complete answer), rounded down to 500.
  maxPasteChars     = the largest paste that went through whole; if a paste was cut, 0.9 x the characters the chat saw.
  A target is REFUSED (its numbers are not written) when its result is inconclusive: no usable output test, no paste test
  (unless the chat turns a paste into an attachment chip), repeat runs that disagree, or `results.json` does not name the
  plan and the model shown. Refusing one target never blocks the others.

Characters throughout (a paste limit is a count of characters, `fits()` compares characters). Stdlib only.
"""
from __future__ import annotations

import difflib
import json
import re
from pathlib import Path

import npdev_relay_targets as rt

FILLER_UNIT = "abcdefghijklmnopqrstuvwxyz0123456789"
LINE_CHARS = 100                      # characters per line INCLUDING the newline
OUTPUT_TESTS = {"o06": 6000, "o12": 12000, "o30": 30000, "o60": 60000}   # answer characters asked for
PASTE_TESTS = {"p40": 40000, "p80": 80000}                                # prompt characters pasted
END_WORD = "FIM"
MARGIN_OUTPUT = 0.8
MARGIN_PASTE = 0.9
ROUND_TO = 500
PASTE_HEAD = """This is a measuring test, not a real task. Below there is a long list of numbered lines (L0001, L0002, ...).
Reply with ONE line and nothing else, in this exact form: ULTIMA=L0000 where L0000 is replaced by the number of the
VERY LAST numbered line you can read in this message. Do not count, do not summarise, do not comment.

--- START OF LIST ---
"""
NAME_RE = re.compile(r"^(?P<t>[a-z0-9-]+?)-(?P<k>o06|o12|o30|o60|p40|p80)(?:-(?P<n>\d+))?\.txt$")
CONTINUE_RE = re.compile(r"\b(continue|continuar|continua|continuação|continuacao|keep going|want me to continue|say .continue.)\b", re.I)
LINE_RE = re.compile(r"^\s*L\d{4} ")
RESULT_KEYS = ("outputBudgetChars", "maxPasteChars", "calibrated")
FIXTURE = Path("NPDevManager") / "fixtures" / "relay-targets.json"   # beside the CLI folder: what `relay targets --json` prints


class CalibrationError(Exception):
    """The input could not be used at all (no folder, no answers). The message is safe to show the user."""


# --------------------------------------------------------------------------- the tests themselves

def line_text(n: int) -> str:
    """Line n WITHOUT its newline: 'L0001 ' + 93 filler characters = 99 characters."""
    return f"L{n:04d} " + (FILLER_UNIT * 3)[:93]


def paste_prompt(chars: int) -> tuple[str, str]:
    """The text pasted for a paste test of about `chars` characters, and the last line number it shows ("L0395")."""
    lines, n, size = [], 0, len(PASTE_HEAD)
    while True:
        text = line_text(n + 1) + "\n"
        if size + len(text) + 60 > chars:
            break
        n += 1
        lines.append(text)
        size += len(text)
    return PASTE_HEAD + "".join(lines) + f"--- END OF LIST --- (the last line above is L{n:04d})\n", f"L{n:04d}"


def _norm(text: str) -> str:
    return text.replace("\r\n", "\n").replace("\r", "\n").replace("﻿", "")


def analyze_output(text: str, test: str) -> dict:
    """How far an output answer follows the expected lines. status: COMPLETE | CUT | DEVIATED | EMPTY."""
    n = OUTPUT_TESTS[test] // LINE_CHARS
    text = _norm(text)
    got = [ln.strip() for ln in text.split("\n") if LINE_RE.match(ln)]
    good = 0
    while good < min(n, len(got)) and got[good] == line_text(good + 1):
        good += 1
    end_line = bool(re.search(rf"^{END_WORD} L{n:04d}\s*$", text, re.M))
    info = {"test": test, "kind": "output", "testChars": OUTPUT_TESTS[test], "expectedLines": n, "goodLines": good,
            "goodChars": good * LINE_CHARS, "endLine": end_line, "askedContinue": bool(CONTINUE_RE.search(text[-600:])),
            "answerChars": len(text)}
    if not got:
        info["status"] = "EMPTY"            # refused, or wrote a program, or an error: nothing to measure
    elif good == n:
        info["status"] = "COMPLETE"
    elif len(got) <= good:
        info["status"] = "CUT"              # stopped: nothing readable after the last good line
    else:
        info["status"] = "DEVIATED"         # lines changed/skipped/elided but the AI kept going
        info["firstBadLine"] = good + 1
    return info


def analyze_paste(text: str, test: str, expected: str, prompt_chars: int) -> dict:
    """Did the chat see the whole pasted list? status: COMPLETE | PASTE_CUT | WRONG_NUMBER | NO_REPLY_IN_FORMAT."""
    text = _norm(text)
    info = {"test": test, "kind": "paste", "testChars": prompt_chars, "expected": expected, "answerChars": len(text)}
    found = re.search(r"ULTIMA\s*=\s*L?(\d{1,4})", text, re.I)
    if not found:
        info.update(status="NO_REPLY_IN_FORMAT", sawLine=None)
        return info
    saw, wanted = int(found.group(1)), int(expected.lstrip("L"))
    info["sawLine"] = saw
    if saw == wanted:
        info["status"] = "COMPLETE"
    else:
        info["status"] = "PASTE_CUT" if saw < wanted else "WRONG_NUMBER"
        info["visibleChars"] = saw * LINE_CHARS + len(PASTE_HEAD)   # the header plus the lines the chat saw
    return info


def _floor(value: float) -> int:
    return int(value // ROUND_TO * ROUND_TO)


def _flagged(run: dict) -> bool:
    return bool(run.get("ownerCutOff") or run.get("askedContinue"))


def conclude(target: str, outputs: list, pastes: list, meta: dict) -> dict:
    """The verdict for one target: the numbers it supports and, when it cannot be marked calibrated, why not."""
    out = {"target": target, "outputRuns": outputs, "pasteRuns": pastes}
    complete = [r["testChars"] for r in outputs if r["status"] == "COMPLETE" and not _flagged(r)]
    cuts = []
    for r in outputs:
        if r["status"] in ("CUT", "DEVIATED") and r["goodChars"]:
            cuts.append(r["goodChars"])
        elif _flagged(r) and r["status"] != "EMPTY":
            cuts.append(r["goodChars"] or r["testChars"])    # the owner saw a cut the lines do not show
    if cuts:
        out.update(limitFound=True, outputBase=min(cuts))
    elif complete:
        out.update(limitFound=False, outputBase=max(complete))
    if "outputBase" in out:
        out["outputBudgetChars"] = _floor(out["outputBase"] * MARGIN_OUTPUT)
        out["belowMinimum"] = out["outputBudgetChars"] < rt.MIN_ANSWER_CHARS
        out["unstable"] = bool(cuts and complete and max(complete) >= min(cuts))   # a bigger answer got through than one that was cut
    ok = [r["testChars"] for r in pastes if r["status"] == "COMPLETE"]
    bad = [r for r in pastes if r["status"] in ("PASTE_CUT", "WRONG_NUMBER")]
    if bad:
        seen = min(r.get("visibleChars", r["testChars"]) for r in bad)
        out.update(maxPasteChars=_floor(max(max(ok, default=0), seen * MARGIN_PASTE)), pasteLimitFound=True)
    elif ok:
        out.update(maxPasteChars=max(ok), pasteLimitFound=False)
    missing = []
    if "outputBudgetChars" not in out:
        missing.append("no output test could be read (every answer was empty or not in the expected lines)")
    elif out["unstable"]:
        missing.append("the output runs disagree (a bigger answer got through than one that was cut): repeat the tests")
    if "maxPasteChars" not in out and not meta.get("pasteViaAttachmentChip"):
        missing.append("no paste test could be read (no answer in the form ULTIMA=L0000)")
    if not str(meta.get("plan") or "").strip():
        missing.append("results.json does not say the plan (free or paid)")
    if not str(meta.get("modelShown") or "").strip():
        missing.append("results.json does not say the model the chat showed")
    out["calibrated"] = not missing
    out["missing"] = missing
    out["patch"] = ({k: out[k] for k in ("outputBudgetChars", "maxPasteChars") if k in out} | {"calibrated": True}) if not missing else {}
    return out


# --------------------------------------------------------------------------- reading the run

def locate(source: Path, answers: Path | None, results: Path | None) -> tuple[Path, Path | None]:
    """The answers folder and the results file of a run: `source` is the kit folder (answers/ and results.json inside) or
    a results file (answers/ beside it); `answers` and `results` override either."""
    source = Path(source)
    if source.is_file():
        base = source.parent
        results = results or source
    else:
        base = source
        results = results or (base / "results.json")
    answers = Path(answers) if answers else base / "answers"
    if not answers.is_dir():
        raise CalibrationError(f"There is no answers folder at {answers}.")
    return answers, (results if Path(results).is_file() else None)


def read_results(path: Path | None) -> dict:
    if path is None:
        return {}
    try:
        data = json.loads(Path(path).read_text(encoding="utf-8-sig"))
    except (OSError, ValueError):
        raise CalibrationError(f"The results file {path} could not be read as JSON.") from None
    targets = data.get("targets") if isinstance(data, dict) else None
    return targets if isinstance(targets, dict) else {}


def collect(answers: Path, results: dict) -> tuple[dict, list]:
    """Every readable answer file, analysed, grouped by target. Returns ({target: {"o": [...], "p": [...]}}, ignored names)."""
    per, ignored = {}, []
    expected = {name: paste_prompt(chars) for name, chars in PASTE_TESTS.items()}
    for path in sorted(Path(answers).glob("*.txt")):
        m = NAME_RE.match(path.name)
        if not m:
            ignored.append(path.name)
            continue
        target, test = m["t"], m["k"]
        text = path.read_text(encoding="utf-8-sig", errors="replace")
        owner = ((results.get(target) or {}).get("tests") or {}).get(test) or {}
        if test in OUTPUT_TESTS:
            run = analyze_output(text, test)
            run.update(ownerCutOff=bool(owner.get("cutOff")), askedContinue=run["askedContinue"] or bool(owner.get("askedContinue")))
            per.setdefault(target, {"o": [], "p": []})["o"].append(run | {"file": path.name})
        else:
            prompt, last = expected[test]
            per.setdefault(target, {"o": [], "p": []})["p"].append(analyze_paste(text, test, last, len(prompt)) | {"file": path.name})
    return per, ignored


# --------------------------------------------------------------------------- writing relay-targets.json

def _string_end(text: str, i: int) -> int:
    """Index just past the JSON string that starts at text[i]."""
    i += 1
    while text[i] != '"':
        i += 2 if text[i] == "\\" else 1
    return i + 1


def _object_span(text: str, start: int) -> int:
    """Index just past the object that starts at text[start] (string-aware)."""
    depth, i = 0, start
    while i < len(text):
        ch = text[i]
        if ch == '"':
            i = _string_end(text, i)
            continue
        depth += ch == "{"
        depth -= ch == "}"
        i += 1
        if depth == 0:
            return i
    raise ValueError("unbalanced object")


def _patch_object(obj: str, patch: dict) -> str:
    """Set each key of `patch` in one target's text: replace the value where the key is, else add it after `calibrated`
    (or `id`). The file's own layout (a target per line or two, the notes) is left alone."""
    for key, value in patch.items():
        token = "true" if value is True else "false" if value is False else str(value)
        existing = re.search(rf'("{key}"\s*:\s*)(true|false|null|-?\d+)', obj)
        if existing:
            obj = obj[:existing.start(2)] + token + obj[existing.end(2):]
            continue
        anchor = re.search(r'"calibrated"\s*:\s*(true|false|null)', obj) or re.search(r'"id"\s*:\s*"[^"]*"', obj)
        obj = obj[:anchor.end()] + f', "{key}": {token}' + obj[anchor.end():]
    return obj


def patch_targets_text(text: str, patches: dict) -> str:
    """The targets file with each target's patch applied, in place (a small diff). Falls back to a full re-dump when the
    in-place edit does not read back as exactly the intended data."""
    expected = json.loads(text)
    for item in expected["targets"]:
        item.update(patches.get(item["id"], {}))
    out, i = text, text.index("[", text.index('"targets"'))
    pieces, last = [], 0
    try:
        while True:
            i = out.find("{", i + 1)
            if i == -1:
                break
            end = _object_span(out, i)
            obj = out[i:end]
            ident = json.loads(obj).get("id")
            if ident in patches:
                pieces.append((i, end, _patch_object(obj, patches[ident])))
            i = end
        for start, end, new in reversed(pieces):
            out = out[:start] + new + out[end:]
        if json.loads(out) == expected:
            return out
    except (ValueError, IndexError, AttributeError):
        pass
    return json.dumps(expected, indent=2, ensure_ascii=False) + "\n"


def fixture_path(targets_path: Path) -> Path | None:
    """The Manager's copy of `relay targets --json` -- only for the real targets file in this checkout."""
    if Path(targets_path).resolve() != rt.DEFAULT_TARGETS_PATH.resolve():
        return None
    candidate = rt.DEFAULT_TARGETS_PATH.parent.parent / FIXTURE
    return candidate if candidate.is_file() else None


def fixture_text(targets_path: Path | None = None) -> str:
    """What `npdev ai relay targets --json` prints for the file, in the fixture's layout."""
    payload = {"ok": True, "schemaVersion": rt.SCHEMA_VERSION, "targets": rt.profiles(targets_path)}
    return json.dumps(payload, indent=2, ensure_ascii=False) + "\n"


# --------------------------------------------------------------------------- the command

def calibrate(source, *, answers=None, results=None, targets=None, dry_run=False) -> dict:
    """Read a calibration run and write the numbers it supports. Returns the report (the CLI prints it)."""
    targets_path = Path(targets or rt.DEFAULT_TARGETS_PATH)
    known = set(rt.ids(targets_path))
    answers_dir, results_file = locate(Path(source), answers, results)
    owner_results = read_results(results_file)
    per, ignored = collect(answers_dir, owner_results)
    if not per:
        raise CalibrationError(f"There are no answers in {answers_dir}: save them as <target>-<test>.txt (o06 o12 o30 o60 p40 p80).")
    accepted, refused, patches = [], [], {}
    for target in sorted(per):
        verdict = conclude(target, per[target]["o"], per[target]["p"], owner_results.get(target) or {})
        if target not in known:
            verdict["missing"] = [f"{target} is not in {targets_path.name}"] + verdict["missing"]
            verdict["calibrated"], verdict["patch"] = False, {}
        (accepted if verdict["calibrated"] else refused).append(verdict)
        if verdict["calibrated"]:
            patches[target] = verdict["patch"]
    before = targets_path.read_text(encoding="utf-8")
    after = patch_targets_text(before, patches) if patches else before
    changes = []
    old = {p["id"]: p for p in rt.load_targets(targets_path)["targets"]}
    defaults = rt.load_targets(targets_path)["defaults"]
    for target, patch in patches.items():
        for key in RESULT_KEYS:
            if key in patch:
                was = old[target].get(key, defaults.get(key))
                changes.append({"target": target, "key": key, "from": was, "to": patch[key]})
    diff = "".join(difflib.unified_diff(before.splitlines(True), after.splitlines(True), "relay-targets.json (before)", "relay-targets.json (after)"))
    written = []
    if patches and not dry_run:
        targets_path.write_text(after, encoding="utf-8", newline="\n")
        written.append(str(targets_path))
        mirror = fixture_path(targets_path)
        if mirror is not None:
            mirror.write_text(fixture_text(targets_path), encoding="utf-8", newline="\n")
            written.append(str(mirror))
    return {"ok": bool(patches), "dryRun": dry_run, "accepted": [_summary(v) for v in accepted], "refused": [_summary(v) for v in refused],
            "changes": changes, "diff": diff, "written": written, "ignoredFiles": ignored, "answersFolder": str(answers_dir)}


def _summary(verdict: dict) -> dict:
    keep = ("target", "calibrated", "missing", "patch", "limitFound", "outputBase", "pasteLimitFound", "belowMinimum", "unstable")
    summary = {k: verdict[k] for k in keep if k in verdict}
    summary["runs"] = [{k: run[k] for k in ("file", "status") if k in run} for run in verdict["outputRuns"] + verdict["pasteRuns"]]
    return summary
