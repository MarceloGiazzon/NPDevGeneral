"""Composer for relay prompts: pure functions over relay-prompts.json (next to this file).

The knowledge text is the SAME compact bundle `npdev ai context` prints: get it with
    sys.path.insert(0, <repo>/scripts/ai); import build_core_context
    bundle, manifest = build_core_context.build_bundle(compact=True)
(exactly what npdev_ai._run_context does) and record manifest["contentSha256"] in the session.

Round 1 always carries the knowledge. A same-chat follow-up never does (the chat already has it). A
fresh-chat follow-up carries the SLIM knowledge (the bundle without golden examples), like the
bench's stateless repair (scripts/ai/bench/author.py, slim_knowledge / stateless_repair_messages).

A CHANGE round 1 (the model already exists and travels in the prompt) drops four sections of the bundle that
teach how to START an app (golden examples, totals/reports/reactions, the published-pack guide and the pack
catalog): -30% of the prompt, measured 2026-12-17 on three asks (theme, theme+page+menu+sample data, a new
field) with 6 of 6 answers READY in round 1 and no invariant lost. create, fix and pack keep the whole bundle
(not measured). See trim_for_change.
"""
from __future__ import annotations

import json
import re
from pathlib import Path
from string import Template

DEFAULT_PROMPTS_PATH = Path(__file__).resolve().parent / "relay-prompts.json"
GOLDEN_MARKER = "\n## Golden example:"   # same marker as scripts/ai/bench/author.py
ERRORS_CAP = 6000                        # same clip budget as the bench's _clip()


def load_prompts(path: Path | None = None) -> dict:
    return json.loads(Path(path or DEFAULT_PROMPTS_PATH).read_text(encoding="utf-8"))


DEFAULT_F4_PROMPTS_PATH = Path(__file__).resolve().parent / "relay-prompts-f4.json"


def load_f4_prompts(path: Path | None = None) -> dict:
    """The extra text of a phase-f4 change/fix. A separate file so relay-prompts.json (bench-measured) never changes."""
    return json.loads(Path(path or DEFAULT_F4_PROMPTS_PATH).read_text(encoding="utf-8"))


def _fence_for(text: str) -> str:
    longest = max((len(run) for run in re.findall(r"`+", text)), default=0)
    return "`" * max(3, longest + 1)


def compose_f4_files(p4: dict, files: dict, locked: list | None = None) -> str:
    """The briefing for an app made of several files: every file the AI may change, shown as it is now.
    files: {relative path: text}, in the order to show. locked: the other files of the app (not changeable here)."""
    listing = "\n\n".join(f"File {rel}:\n{_fence_for(text)}json\n{text.strip()}\n{_fence_for(text)}" for rel, text in files.items())
    names = _t(p4["filesLocked"], names=", ".join(locked)) if locked else ""
    return _t(p4["files"], listing=listing, locked=names)


def compose_f4_upsert(p4: dict, keys: list, whole_only: list) -> str:
    """The briefing for a model too big to send back whole: answer with npdev-elements.json instead of model.json."""
    return _t(p4["upsert"], keys=", ".join(keys), wholeOnly=", ".join(whole_only))


def compose_f4_more(p4: dict) -> str:
    """The files an f4 answer may carry besides the model (themes, pages, menu, seeds, theme selection), with examples that
    tests/test_relay_prompts_f4.py runs through the real checkers, and the lists read from the ingest policy."""
    import npdev_relay_seeds as seeds_mod

    seed_cfg = seeds_mod.load_policy()
    shown = {f"{key}Example": json.dumps(value, ensure_ascii=False) for key, value in p4["examples"].items()}
    return _t(p4["more"], generators=", ".join(seed_cfg["generators"]), maxRecords=f"{seed_cfg['maxExpandedRecords']:,}", **shown)


def attachment_message(p: dict) -> str:
    """The one short line to write in the chat next to an attached prompt file (the file carries everything else)."""
    return p["attachmentMessage"]


def slim(knowledge: str) -> str:
    return knowledge[: knowledge.index(GOLDEN_MARKER)].rstrip() + "\n" if GOLDEN_MARKER in knowledge else knowledge


# `## ` sections of the knowledge bundle that a change to an EXISTING model does not use: they teach how to start an
# app. Heading prefixes, so "## Golden example: <name>" matches every golden example.
CHANGE_DROP_SECTIONS = ("## Golden example:", "## Totals, reports and reactions", "## Use a published pack", "## Pack catalog")


def trim_for_change(knowledge: str) -> str:
    """The bundle without the CHANGE_DROP_SECTIONS: each one runs from its heading line up to (not including) the next
    `# `/`## ` heading or the closing `=== ` line. Everything else, the model itself included, is untouched, so nothing
    the AI must keep is hidden (unlike the graph summary, which made it delete invariants it could not see)."""
    kept, skipping = [], False
    for line in knowledge.splitlines(keepends=True):
        if re.match(r"(#{1,2} |=== )", line):
            skipping = line.startswith(CHANGE_DROP_SECTIONS)
        if not skipping:
            kept.append(line)
    return "".join(kept)


def clip(text: str) -> str:
    text = text.strip()
    return text if len(text) <= ERRORS_CAP else text[:3000] + "\n...[truncated]...\n" + text[-2800:]


def _t(template: str, **values) -> str:
    return Template(template).substitute(**values)


def _language(p: dict, values: dict, pack: bool = False) -> str:
    """The language block. For any language but English it also asks for the sentences of npdev-submission.json (assumptions, security
    changes, what could not be expressed) in that language: the Manager shows them inside a sentence of its own, and an English line in
    a Portuguese frame reads as a mistake. English prompts stay byte-identical to the measured ones."""
    text = _t(p["pack"]["language"] if pack else p["language"], **values)
    if str(values.get("language", "")).strip().lower() != "english" and p.get("languageSubmission"):
        text += " " + _t(p["languageSubmission"], **values)
    return text


def _wrap(p: dict, code: str, rnd: int, body: str) -> str:
    return "\n\n".join([_t(p["header"], code=code, round=rnd), body.strip(), _t(p["footer"], code=code, round=rnd)]) + "\n"


def compose_round1(p: dict, *, code: str, intent: str, ask: str, language: str, knowledge: str,
                   model: str = "", errors: str = "", interview: bool = False, budget: int | None = None,
                   extra: str = "") -> str:
    """intent: create | change | fix. model: the current model.json text (change/fix).

    budget: characters of model.json to ask for. None (the default) adds NOTHING, so the prompt stays byte-identical
    to the one the bench measured. Only a NEW app can be asked to start small: a change or a fix must return the
    complete file, so a size limit there would contradict the format contract.
    extra: the phase-f4 briefing (compose_f4_files / compose_f4_upsert), appended last. Empty (the default) adds NOTHING."""
    if intent == "change":
        knowledge = trim_for_change(knowledge)
    values = dict(code=code, round=1, language=language, ask=ask.strip(), model=model.strip(),
                  errors=clip(errors), files_expected=2, knowledge=knowledge.strip())
    if intent == "pack":
        # A pack conversation swaps the format contract (pack.json, not model.json) and adds the pack rules after the
        # shared authoring knowledge; the language, interview and knowledge parts are the same ones an app gets.
        parts = [
            _t(p["pack"]["formatContract"], **values),
            _language(p, values, pack=True),
            _t(p["interview"]["on" if interview else "off"], **values),
            _t(p["knowledgeHeading"], **values),
            _t(p["intent"]["pack"], **values),
            _t(p["pack"]["rules"], **values),
        ]
        return _wrap(p, code, 1, "\n\n".join(parts))
    parts = [
        _t(p["formatContract"], **values),
        _language(p, values),
        _t(p["interview"]["on" if interview else "off"], **values),
        _t(p["knowledgeHeading"], **values),
        _t(p["intent"][intent], **values),
    ]
    if budget and intent == "create":
        parts.append(_t(p["sizeLimit"], budget=budget, **values))
    if extra.strip() and intent in ("change", "fix"):
        parts.append(extra.strip())
    return _wrap(p, code, 1, "\n\n".join(parts))


F4_FILES_EXPECTED = "<the number of files you send>"   # the measured text says files=2, which is wrong for a several-file f4 answer
F4_REPAIR_OUTCOMES = ("NEEDS_FIX", "PARTIAL", "BAD_JSON", "ELIDED", "TRUNCATED")


def compose_same_chat(p: dict, *, code: str, rnd: int, outcome: str, errors: str = "",
                      budget: int | None = None, intent: str | None = None, p4: dict | None = None) -> str | None:
    """The short follow-up for the same chat, or None when the outcome needs the USER, not the AI
    (QUESTIONS, LIMIT_REACHED, STALE_ROUND, WRONG_SESSION, PROMPT_ECHO, READY).

    budget: given only for a REPEATED cut-off of a new app (TRUNCATED/ELIDED): asking the same chat for the same
    size again would be cut at the same place, so the follow-up asks for a smaller core instead.

    p4: given for a phase-f4 change/fix (relay-prompts-f4.json). Its answer is several files checked as a whole, so a follow-up
    must say "send every file again" (`repair`), and PARTIAL's measured text, which tells the AI to send only the model and the
    manifest, is replaced by `repairPartial`. Without p4 nothing changes: every other phase keeps the measured text."""
    if p4 and outcome in F4_REPAIR_OUTCOMES and intent != "pack" and not (budget and outcome in ("TRUNCATED", "ELIDED")):
        if outcome == "PARTIAL":
            return _wrap(p, code, rnd, _t(p4["repairPartial"], code=code, round=rnd, errors=clip(errors), files=F4_FILES_EXPECTED))
        base = p["sameChat"][outcome]
        return _wrap(p, code, rnd, _t(base, code=code, round=rnd, errors=clip(errors), files_expected=F4_FILES_EXPECTED) + "\n\n" + p4["repair"])
    if budget and outcome in ("TRUNCATED", "ELIDED"):
        return _wrap(p, code, rnd, _t(p["smaller"], code=code, round=rnd, budget=budget, files_expected=2))
    template = (p["pack"]["sameChat"].get(outcome) if intent == "pack" else None) or p["sameChat"].get(outcome)
    if template is None or outcome.startswith("_"):
        return None
    return _wrap(p, code, rnd, _t(template, code=code, round=rnd, errors=clip(errors), files_expected=2))


def compose_fresh_chat(p: dict, *, code: str, rnd: int, ask: str, language: str, knowledge: str, model: str,
                       errors: str, trail: list[str], budget: int | None = None, intent: str | None = None,
                       extra: str = "") -> str:
    """Self-contained prompt for a NEW chat or ANOTHER AI (LIMIT_REACHED, the AI going in circles).
    budget: only after repeated cut-offs of a new app -- the same size limit as `compose_round1`.
    extra: the same phase-f4 briefing the first round carried (empty adds NOTHING)."""
    values = dict(code=code, round=rnd, language=language, ask=ask.strip(), model=model.strip(),
                  errors=clip(errors), files_expected=2, knowledge=slim(knowledge).strip(),
                  trail="\n".join(f"- {t}" for t in trail) or "- (none)")
    if intent == "pack":
        parts = [
            _t(p["pack"]["formatContract"], **values),
            _language(p, values, pack=True),
            _t(p["interview"]["off"], **values),
            _t(p["knowledgeHeading"], **values),
            _t(p["pack"]["freshChat"], **values),
            _t(p["pack"]["rules"], **values),
        ]
    else:
        parts = [
            _t(p["formatContract"], **values),
            _language(p, values),
            _t(p["interview"]["off"], **values),
            _t(p["knowledgeHeading"], **values),
            _t(p["freshChat"], **values),
        ]
    if budget:
        parts.append(_t(p["sizeLimit"], budget=budget, **values))
    if extra.strip() and intent != "pack":
        parts.append(extra.strip())
    return _wrap(p, code, rnd, "\n\n".join(parts))
