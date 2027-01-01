"""The session-aware half of `npdev ai relay`: start a conversation, read an answer, decide what happens next.

npdev_relay.py is only the command-line surface. This module owns the pipeline, so the Manager, the bench
and the tests all go through the same code:

  start()   compose round 1 and open a session (change/fix: remember the model the AI was shown)
  ingest()  text stage (npdev_relay_ingest) -> desire paths -> validation -> [authoring gate]
            -> one outcome + `next` (what the user does next) -> everything saved in the session

Every decision the Manager shows comes out of ingest() as data (`outcome`, `findings`, `next`, `preview`):
the UI decides nothing. Stdlib only.
"""
from __future__ import annotations

import hashlib
import json
import re
import sys
from pathlib import Path

import npdev_desire_paths as desire_paths
import npdev_relay_ingest as ri
import npdev_relay_prompts as rp
import npdev_relay_scrub as scrub
import npdev_relay_session as rs
import npdev_relay_targets as rt
from npdev_ai_config import AiConfigError

# Outcomes whose follow-up is a short text for the SAME chat (the AI can fix them), by compose_same_chat.
SAME_CHAT_OUTCOMES = ("TRUNCATED", "ELIDED", "BAD_JSON", "PARTIAL", "FILE_LINK_ONLY", "NO_FILES", "NEEDS_FIX")
MAX_ERROR_LINES = 20
DUPLICATE_SUFFIX_RE = re.compile(r"\s*\(\d+\)(?=\.[A-Za-z0-9]+$)")  # "model (1).json": a browser's duplicate download


class RelayStageError(AiConfigError):
    """A broken invocation (no such conversation, no model file ...), as opposed to an outcome."""


# --------------------------------------------------------------------------- helpers

def build_knowledge(intent: str | None = None, ask: str | None = None) -> tuple[str, dict]:
    """The compact authoring bundle the bench measures -- exactly what `npdev ai context` prints. A conversation that
    writes a PACK (`intent` "pack") gets the contract's "Writing a pack" section after it; no other intent does.
    `ask` (what the person wants) lets the pack catalog show only the packs that fit it (D-8)."""
    scripts_ai = str(Path(__file__).resolve().parents[1] / "scripts" / "ai")
    if scripts_ai not in sys.path:
        sys.path.insert(0, scripts_ai)
    import build_core_context

    try:
        bundle, manifest = build_core_context.build_bundle(compact=True)
    except (OSError, ValueError) as exc:
        raise AiConfigError(f"cannot build the authoring context: {exc}") from None
    if intent == "pack":
        section = build_core_context.pack_section()
        bundle = bundle.rstrip(chr(10)) + chr(10) * 2 + section
        manifest = dict(manifest, bytes=len(bundle.encode("utf-8")), contentSha256=_sha256(bundle),
                        sections=list(manifest.get("sections") or []) + [
                            {"title": build_core_context.PACK_SECTION_TITLE, "source": "docs/content/authoring-for-ai.json",
                             "bytes": len(section.encode("utf-8"))}])
    return with_pack_catalog(bundle, manifest, ask)


# D-8 (owner 2026-11-21): the Manager picks the few packs that fit the request, because a browser AI cannot search a
# catalog. The directive said "match every part of the request to a pack" until 2027-01-01: the AI then took a record-only
# pack where the request needed more (a product with no price, stock that nothing takes down).
CATALOG_DIRECTIVE = (
    "Use a pack when it already does what the request asks, and do not re-declare its concepts. If the request needs "
    "something the pack does not have (a price, stock that goes down), model that part inline and say so.")
CATALOG_FULL_LIST_MAX = 12   # a catalog this small is shown whole; a bigger one is narrowed by the request
CATALOG_PICK_MAX = 4         # packs chosen for a request; the ones they need come on top
CATALOG_LIMIT_CHARS = 110    # a card's "main limit" is cut to this
CATALOG_COMMON_WORD_MIN = 3   # in a tiny catalog, a word must be in more packs than this to count as common
_STOPWORDS = frozenset(
    "the and for with that this from have has are was were will can all any app apps into onto per their them they our "
    "your you out use used using need needs want make makes made create new one two its not but each every more most "
    "who what when where which how also than then too very just only own".split())


def _words(text: str) -> set[str]:
    """Lower-case word stems of a text: camelCase and punctuation split, plural/-ing endings dropped, short words and
    stop words ignored. Both the request and a pack's text go through it, so a plural never hides a match."""
    spaced = re.sub(r"([a-z0-9])([A-Z])", r"\1 \2", str(text or ""))
    found = set()
    for raw in re.findall(r"[A-Za-z]{3,}", spaced):
        word = raw.lower()
        if word in _STOPWORDS:
            continue
        for tail in ("ing", "es", "s"):
            if word.endswith(tail) and len(word) - len(tail) >= 3:
                word = word[: -len(tail)]
                break
        found.add(word)
    return found


def select_catalog_entries(entries: list[dict], ask: str, limit: int = CATALOG_PICK_MAX) -> list[dict]:
    """`best_catalog_entries` plus every pack a chosen one needs, and what that one needs in turn (a pack's dependencies
    must be imported with it)."""
    return with_needs(best_catalog_entries(entries, ask, limit), entries)


def best_catalog_entries(entries: list[dict], ask: str, limit: int = CATALOG_PICK_MAX) -> list[dict]:
    """The packs of `entries` that fit `ask`, best first, at most `limit`. Deterministic: a word of the request found
    in a pack's id weighs 3, in a concept name 2, in its description or a role name 1; ties break on the id. A word
    that more than a quarter of the packs use ("manager", "keep", "never") tells none of them apart, so it counts only
    in an id or a concept name (REG-414). A pack that drags others in ranks lower, one point for every pack after the
    first (an online store is a poor match for a grooming salon, and it brings eight packs). [] when nothing matches."""
    wanted = _words(ask)
    if not wanted:
        return []
    texts = [(entry,
              _words(entry.get("pack")),
              _words(" ".join(str(c) for c in entry.get("concepts") or [])),
              _words(entry.get("description")),
              _words(" ".join(str(r) for r in entry.get("roles") or []))) for entry in entries]
    used_by: dict[str, int] = {}
    for _entry, *parts in texts:
        for word in wanted & set().union(*parts):
            used_by[word] = used_by.get(word, 0) + 1
    common = {w for w, count in used_by.items() if count > max(CATALOG_COMMON_WORD_MIN, len(entries) // 4)}
    scored = []
    for entry, in_id, in_concepts, in_description, in_roles in texts:
        score = 3 * len(wanted & in_id) + 2 * len(wanted & in_concepts)
        score += len((wanted - common) & in_description) + len((wanted - common) & in_roles)
        if score:
            brought = len(with_needs([entry], entries)) - 1
            scored.append((-(score - max(0, brought - 1)), str(entry["pack"]), entry))
    scored.sort(key=lambda item: item[:2])
    return [entry for _score, _name, entry in scored[:limit]]


def with_needs(picked: list[dict], entries: list[dict]) -> list[dict]:
    """`picked` plus every pack of `entries` they need, and what those need in turn."""
    chosen = list(picked)
    by_id = {str(e["pack"]): e for e in entries}
    for entry in chosen:  # the list grows while it is walked, so a dependency's own dependencies come too
        for needed in entry.get("needs") or []:
            dependency = by_id.get(str(needed))
            if dependency is not None and dependency not in chosen:
                chosen.append(dependency)
    return chosen


CARD_FETCH_TIMEOUT = 5.0
CARD_PATH = "catalog/cards/{id}.json"


def chosen_for_request(catalog: dict | None, ask: str | None) -> list[dict]:
    """The packs the briefing narrows to for `ask` (what `pack_catalog_text` will list), or [] when the whole catalog is
    shown (no request, a small catalog, or nothing fits)."""
    entries = [e for e in (catalog or {}).get("packs") or [] if isinstance(e, dict) and e.get("pack") and e.get("from")]
    if ask and len(entries) > CATALOG_FULL_LIST_MAX:
        return select_catalog_entries(entries, ask)
    return []


def fetch_cards(catalog_url: str, pack_ids: list[str], timeout: float = CARD_FETCH_TIMEOUT) -> dict[str, dict]:
    """The L1 card (catalog/cards/<id>.json beside the catalog index) of every pack that has one. Anonymous HTTPS, never
    raises: a pack whose card cannot be read is simply absent, and the briefing keeps its one-line form for it."""
    import urllib.request
    base = str(catalog_url).rsplit("/", 1)[0]
    cards: dict[str, dict] = {}
    for pack_id in pack_ids:
        url = f"{base}/{CARD_PATH.format(id=pack_id)}"
        try:
            request = urllib.request.Request(url, headers={"User-Agent": "npdev-relay", "Accept": "application/json"})
            with urllib.request.urlopen(request, timeout=timeout) as response:
                card = json.loads(response.read().decode("utf-8"))
        except Exception:  # noqa: BLE001 -- no network, 404, bad JSON: the card is optional
            continue
        if isinstance(card, dict) and card.get("id") == pack_id:
            cards[pack_id] = card
    return cards


def model_fragment(use: str) -> str:
    """A card's `use` line as a piece of the model ROOT, `{"packs":[entry],"provides":{...}}`. A card published before that
    shape carries `provides` INSIDE the pack entry, which the contract forbids -- and an AI copies the card, not the
    contract (2027-01-01: the raw model then failed with "role ... does not declare", although it did). Anything else,
    including a line that is not JSON, is returned as it is."""
    try:
        value = json.loads(use)
    except (TypeError, ValueError):
        return use
    if not isinstance(value, dict) or "packs" in value or not ("from" in value or "$ref" in value):
        return use
    entry = dict(value)
    provides = entry.pop("provides", None)
    fragment = {"packs": [entry]}
    if provides:
        fragment["provides"] = provides
    return json.dumps(fragment, separators=(",", ":"))


def _one_line(text, limit: int) -> str:
    text = " ".join(str(text or "").split())
    return text if len(text) <= limit else text[:limit - 3].rstrip() + "..."


def _role_line(roles) -> str:
    """A card's "employee -> writes X; reads X, Y" lines as "employee writes X": every role reads what it writes."""
    short = []
    for role in roles or []:
        name, _, rights = str(role).partition(" -> ")
        writes = rights.split("; ")[0]
        short.append(f"{name} {writes}".strip())
    return "; ".join(short)


def card_text(card: dict, needed_by: str | None = None) -> str:
    """One L1 card as the few lines a chat AI needs to use the pack without reading it: one sentence, its concepts with
    key fields and states, the roles to bind, the exact piece to add to the model and its main limit. `needed_by` marks a
    pack shown because that one needs it: NPDev adds it by itself (`npdev_relay_complete`), and it can still be imported
    alone, so it keeps its own piece to add."""
    provides = card.get("provides") or {}
    head = f"### {card.get('id')} {card.get('version')} - {card.get('need', '')}".rstrip(" -")
    lines = [head + (f" (comes with {needed_by})" if needed_by else "")]
    concepts = [str(i) for i in provides.get("concepts") or [] if i]
    if concepts:
        lines.append("- concepts: " + "; ".join(concepts))
    roles = _role_line(provides.get("roles"))
    if roles:
        lines.append("- roles (bind them all): " + roles)
    if card.get("requires"):
        lines.append("- brings with it: " + ", ".join(str(r) for r in card["requires"]))
    if card.get("use"):
        lines.append(f"- add to the model root: {model_fragment(card['use'])}")
    limit = str(card.get("limit") or "")
    if limit and not limit.startswith("no limit"):
        lines.append(f"- limit: {_one_line(limit, CATALOG_LIMIT_CHARS)}")
    return "\n".join(lines)


def _entry_card(entry: dict) -> dict:
    """The catalog's own entry in a card's shape, for a pack whose card could not be read."""
    description = re.sub(r"^(Built-in )?NPDev [\w -]*?\b(pack|model|tables)\b:?\s*", "", str(entry.get("description") or ""))
    return {"id": entry["pack"], "version": entry.get("version"), "need": _one_line(description.split(". ")[0], 90).rstrip("."),
            "provides": {"concepts": entry.get("concepts"), "roles": entry.get("roles")},
            "use": json.dumps({"from": entry["from"]}), "requires": entry.get("needs")}


# D-8: what a chat AI must do with a pack besides naming it; the one thing it forgot was binding the roles.
CHOSEN_RULES = (
    "To use a pack, add its \"add to the model root\" line to your model: the `packs` entry goes in your `packs[]` (copy "
    "`from` exactly; a pack not listed here does not exist) and its `provides` is merged into your one `provides`, next to "
    "`packs` and never inside it. Replace every <YourRole> with one of your own roles: every role listed must be bound. "
    "Name a pack's concept `<pack>::<Name>`, exactly as listed, and give it access in a role's `concepts` "
    "(`\"contacts::Address\": [\"read\"]`) or an `access` block. NPDev adds the packs a pack needs.")


def pack_catalog_text(catalog: dict | None, ask: str | None = None, cards: dict[str, dict] | None = None,
                      completes: bool = False) -> str:
    """The "Pack catalog" section of the briefing, made from the NPR catalog's own entries (never typed by hand). "" when
    there is no catalog.

    With `ask` and a catalog bigger than CATALOG_FULL_LIST_MAX, only the packs that fit the request are shown (D-8), one
    entry each (`card_text`). Otherwise, or when nothing fits, the whole catalog, one line a pack. `completes` is true for
    the relay, which adds the packs a pack needs to the answer itself; any other reader must import them."""
    entries = [e for e in (catalog or {}).get("packs") or [] if isinstance(e, dict) and e.get("pack") and e.get("from")]
    if not entries:
        return ""
    if ask and len(entries) > CATALOG_FULL_LIST_MAX:
        best = best_catalog_entries(entries, ask)
        if best:
            return _chosen_section(best, entries, cards or {}, completes)
    repo = str((catalog or {}).get("repository") or "").rstrip("/")
    repo = repo[:-4] if repo.endswith(".git") else repo
    needs_rule = ("NPDev adds the packs a pack needs." if completes else
                  "A pack marked `[also import: ...]` only works when every pack named there is in your `packs[]` too.")
    lines = ["## Pack catalog", "", CATALOG_DIRECTIVE, "",
             "Packs you MAY import (`packs[]`, see the contract above). Copy the `from` coordinate exactly; a pack not "
             "listed here does not exist. " + needs_rule + " The checker enforces three more rules on imported packs: "
             "(1) name a pack's concept exactly as listed after `concepts:`, written `<pack>::<Name>` - never invent one "
             "from the description; (2) every role listed after `roles:` must be bound in your `provides.roleBindings` "
             "(name -> one of your own roles; `provides` is a key of the model itself, never of a `packs[]` entry), all "
             "in the same answer; (3) every imported concept needs an access rule: add it to one of your roles' `concepts` "
             "(`\"concepts\": {\"contacts::Address\": [\"read\"]}`) or give it an `access` block.", ""]
    pattern_ok = []
    for entry in sorted(entries, key=lambda e: str(e["pack"])):
        description = " ".join(str(entry.get("description") or "").split())
        description = re.sub(r"^(Built-in )?NPDev [\w -]*?\b(pack|model|tables)\b:?\s*", "", description)  # boilerplate lead
        description = description.split(". ")[0].rstrip(".")  # the first sentence is the one-liner
        description = _one_line(description, 90)
        regular = repo and entry["from"] == f"git+{repo}.git//packs/{entry['pack']}@{entry['pack']}-{entry.get('version')}"
        pattern_ok.append(bool(regular))
        marks = ""
        # REG-332: `concepts` and `roles` -- the pack's REAL names, so a chat AI neither invents a concept nor misses a
        # role to bind; `needs` -- a pack's own dependencies resolve only beside the model.
        for key, label in (("needs", "also import"), ("concepts", "concepts"), ("roles", "roles")):
            names = [str(n) for n in entry.get(key) or [] if n]
            if names and not (completes and key == "needs"):
                marks += f" [{label}: {', '.join(names)}]"
        tail = marks + ("" if regular else f" -- from: `{entry['from']}`")
        lines.append(f"- {entry['pack']} {entry.get('version')}" + (f" - {description}" if description else "") + tail)
    if any(pattern_ok):
        lines += ["", f"Coordinate: `{{\"from\": \"git+{repo}.git//packs/<id>@<id>-<version>\"}}`"
                      + ("" if all(pattern_ok) else " (except where a line gives its own `from`)")]
    return "\n".join(lines).rstrip("\n") + "\n"


def _chosen_section(best: list[dict], entries: list[dict], cards: dict[str, dict], completes: bool) -> str:
    """The chosen packs and the ones they need, each printed once."""
    chosen = with_needs(best, entries)
    picked = {str(e["pack"]) for e in best}
    rules = CHOSEN_RULES if completes else CHOSEN_RULES.replace(
        "NPDev adds the packs a pack needs.", "A pack that \"brings\" others only works when each of those is in your `packs[]` too.")
    lines = ["## Pack catalog", "",
             f"Packs chosen for this request ({len(entries)} exist; these are the ones that fit it). {CATALOG_DIRECTIVE}", "",
             rules, ""]
    for entry in sorted(chosen, key=lambda e: (str(e["pack"]) not in picked, str(e["pack"]))):
        pack = str(entry["pack"])
        card = dict(cards.get(pack) or _entry_card(entry), requires=entry.get("needs"))
        needed_by = None if pack in picked or not completes else next(
            (str(other["pack"]) for other in chosen if pack in map(str, other.get("needs") or [])), None)
        lines += [card_text(card, needed_by), ""]
    return "\n".join(lines).rstrip("\n") + "\n"


def with_pack_catalog(bundle: str, manifest: dict, ask: str | None = None) -> tuple[str, dict]:
    """The bundle plus the generated catalog section. Offline with nothing cached, or any failure: unchanged (the
    contract then tells the AI to model the concepts itself)."""
    try:
        cli = _cli_module()
        catalog, _meta = cli._load_pack_catalog(cli._pack_catalog_url(None), refresh=True)
    except Exception:  # noqa: BLE001 -- CliError, no network, a broken cache: the briefing just has no list
        return bundle, manifest
    chosen = chosen_for_request(catalog, ask)
    cards = fetch_cards(cli._pack_catalog_url(None), [str(e["pack"]) for e in chosen]) if chosen else {}
    section = pack_catalog_text(catalog, ask, cards, completes=True)
    if not section:
        return bundle, manifest
    text = bundle.rstrip("\n") + "\n\n" + section
    manifest = dict(manifest, bytes=len(text.encode("utf-8")), contentSha256=_sha256(text),
                    sections=list(manifest.get("sections") or []) + [
                        {"title": "Pack catalog", "source": "npdev pack search", "bytes": len(section.encode("utf-8"))}])
    return text, manifest


def find_model_file(app_dir) -> Path:
    """model.json of an app, given the folder the Manager knows it by: the model folder itself, the generated
    `<name>-app` folder (its model sits next to it), or an AppGen output root (`App` beside `Input`)."""
    if not app_dir:
        raise RelayStageError("say which app to change")
    base = Path(app_dir)
    if base.is_file():
        return base
    import npdev_relay_authoring as authoring  # the one resolver check, apply and undo use too

    found = authoring.resolve_model_path(app_dir)
    if found is None:
        raise RelayStageError("the app's model was not found; pick the app again")
    return found


def _read_text(path: Path) -> str:
    try:
        return path.read_text(encoding="utf-8-sig")
    except (OSError, UnicodeDecodeError) as exc:
        raise RelayStageError(f"cannot read {path.name} ({type(exc).__name__})") from None


def _sha256(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _cli_module():
    """npdev_cli, whether this process IS npdev_cli (run as a script) or imported it."""
    main = sys.modules.get("__main__")
    if main is not None and hasattr(main, "run_validate_semantic"):
        return main
    import npdev_cli

    return npdev_cli


def _wrong_session_error(exc: Exception) -> RelayStageError:
    return RelayStageError(str(exc))


def load_session(code: str) -> dict:
    try:
        return rs.load(code)
    except rs.SessionNotFound:
        raise
    except rs.RelaySessionError as exc:
        raise _wrong_session_error(exc) from None


# --------------------------------------------------------------------------- start / prompts

def _profile(target_id: str):
    """The chat AI's profile (its answer budget among other numbers), or None when the list does not know it."""
    try:
        return rt.find(target_id)
    except rt.RelayTargetsError:
        return None


F4_BRIEFING_FILE = "base-f4.txt"  # the f4 briefing round 1 carried, kept so a fresh-chat prompt can carry the same one


def f4_briefing(*, phase: str, intent: str, model_path, model_text: str, profile, size) -> dict:
    """What a phase-f4 change/fix adds to the prompt: {"extra": text, "mode": whole|files|upsert, "chars": int}.

    Every f4 change/fix ALSO carries the `more` text (themes, pages, menu, sample data, theme selection): the AI cannot send
    what it was never told it may. Only a phase other than f4, or a create, is left byte-identical to the measured prompt.

    files   the app is made of several files: show each one the answer may change (the AI cannot edit what it never saw)
            and say how to return them. `chars` is then the LARGEST single file, the one that must fit in an answer.
    upsert  one file, too big to write out whole in one answer (plan T4.2's rule, `wholeFileFits`): ask for
            npdev-elements.json instead of model.json.
    whole   everything else: no file list is added (the model fits in one answer)."""
    out = {"extra": "", "mode": "whole", "chars": len(model_text)}
    if phase != "f4" or intent not in ("change", "fix"):
        return out
    out = _f4_files_or_upsert(out, model_path=model_path, model_text=model_text, profile=profile, size=size)
    more = rp.compose_f4_more(rp.load_f4_prompts())
    import npdev_relay_codepolicy as codepolicy

    code_sentence = codepolicy.briefing(codepolicy.code_mode())  # REG-354: empty for the default (never): the prompt is unchanged
    if code_sentence:
        more = more + "\n\n" + code_sentence
    out["extra"] = out["extra"] + "\n\n" + more if out["extra"] else more
    return out


def _f4_files_or_upsert(out: dict, *, model_path, model_text: str, profile, size) -> dict:
    import npdev_relay_files as files_mod

    try:
        reachable = files_mod.reachable(model_path)
    except files_mod.TreeError:
        return out  # the app cannot be composed here: the validator will say why; the AI is shown what it always was
    others = [rel for rel in reachable[1:] if rel != files_mod.LOCK_FILE]
    p4 = rp.load_f4_prompts()
    if others:
        editable = [rel for rel in others if files_mod.is_supported(rel)]
        folder = Path(model_path).resolve().parent
        texts = {rel: _read_text(folder / rel) for rel in editable}
        if texts:
            out.update(mode="files", chars=max([len(model_text)] + [len(t) for t in texts.values()]),
                       extra=rp.compose_f4_files(p4, texts, [rel for rel in others if rel not in texts]))
        return out
    if profile and not rt.whole_file_fits(profile, len(model_text), 0, size):
        cfg = ri.load_policy()["elements"]
        out.update(mode="upsert", extra=rp.compose_f4_upsert(p4, list(cfg["identityKeys"]), list(cfg["wholeFileOnly"])))
    return out


def start(*, intent: str, ask: str, app_dir=None, new_app_name=None, target: str = "generic",
          language: str = "English", interview: bool = False, phase: str = "mvp", errors: str = "",
          answer_size=None, pack_id=None, from_pack=None) -> dict:
    """Open a session and compose round 1. change/fix need the app (its model is what the AI is shown).

    intent "pack" (P4): the AI writes a reusable pack, not an app. `pack_id` names it; `from_pack` (a pack.json
    path) starts a NEW VERSION of an existing pack and is what the AI is shown as the current pack.

    answer_size: None/"auto" (the default: the prompt is exactly the measured one), "small"/"medium"/"large" or a
    number of characters -- a new app is then asked to start with its core so the answer fits. The returned
    `wholeFileFits` says, for a change or a fix, whether this model can be written out whole in ONE answer."""
    try:
        size = rt.parse_answer_size(answer_size)
    except rt.RelayTargetsError as exc:
        raise RelayStageError(str(exc)) from None
    ask = (ask or "").strip()
    if intent not in rs.INTENTS:
        raise RelayStageError(f"unknown intent {intent!r}")
    if intent == "create" and not ask:
        raise RelayStageError("say what the app should do")
    if intent == "change" and not ask:
        raise RelayStageError("say what should change")
    if intent == "pack" and not ask:
        raise RelayStageError("say what the reusable part should hold")
    model_text = ""
    model_file = None
    pack_base_text = None
    if intent in ("change", "fix"):
        model_file = find_model_file(app_dir)
        model_text = _read_text(model_file)
    if intent == "pack" and from_pack:
        pack_base_text = _read_text(Path(from_pack))
        model_text = pack_base_text  # shown to the AI the way a change shows the current model
    # The text of a failed build or boot goes into a prompt that leaves the computer: scrubbed HERE, whoever the caller is.
    errors, redactions = scrub.scrub_errors(errors, app_dir) if errors else (errors, {})
    bundle, manifest = build_knowledge(intent, ask)
    profile = _profile(target)
    budget = rt.answer_budget(profile, 0, size) if profile else None
    try:
        session = rs.create(intent, ask, target, language, app_dir, phase, interview=interview,
                            new_app_name=new_app_name, base_model_text=model_text if model_text else None,
                            knowledge_sha256=manifest["contentSha256"], answer_size=size,
                            pack_id=pack_id, pack_base_text=pack_base_text)
    except rs.RelaySessionError as exc:
        raise RelayStageError(str(exc)) from None
    if intent == "pack":
        ask = f"Pack id: {pack_id}\n{ask}"
    brief = f4_briefing(phase=phase, intent=intent, model_path=model_file, model_text=model_text, profile=profile, size=size) \
        if model_file is not None else {"extra": "", "mode": "whole", "chars": len(model_text)}
    if brief["extra"]:
        (rs.session_dir(session["code"]) / F4_BRIEFING_FILE).write_text(brief["extra"], encoding="utf-8")
    text = rp.compose_round1(rp.load_prompts(), code=session["code"], intent=intent, ask=ask, language=language,
                             knowledge=bundle, model=model_text, errors=errors, interview=interview,
                             budget=budget if size is not None else None, extra=brief["extra"])
    rs.add_round(session, text, "round1")
    result = {"ok": True, "code": session["code"], "intent": intent, "round": 1,
              "bytes": len(text.encode("utf-8")), "knowledgeSha256": manifest["contentSha256"], "prompt": text,
              "errorRedactions": redactions, "answerBudgetChars": budget}
    if intent in ("change", "fix") and profile:
        # The plan's rule (T4.2): above 60% of the budget the model cannot be rewritten whole in one answer. For an app made
        # of several files (phase f4) the number is the largest single file: a change returns only the files it changed.
        result["modelChars"] = brief["chars"]
        result["wholeFileFits"] = rt.whole_file_fits(profile, brief["chars"], 0, size)
        result["answerMode"] = brief["mode"]  # whole | files | upsert: what the prompt asked the AI to send back
    return result


def stored_prompt(code: str, round_number: int | None = None) -> dict:
    session = load_session(code)
    number = round_number or len(session["rounds"])
    if number < 1 or number > len(session["rounds"]):
        raise RelayStageError("this conversation has no such round")
    path = rs.round_dir(session, number) / "prompt.txt"
    text = _read_text(path)
    return {"ok": True, "code": session["code"], "round": number, "bytes": len(text.encode("utf-8")),
            "promptKind": session["rounds"][number - 1]["promptKind"], "prompt": text, "path": str(path)}


def write_attachment(code: str, round_number: int | None = None) -> dict:
    """The prompt as a file to attach to a chat, kept in the session folder (never in Downloads, where the
    downloads watcher would read it back). `chatMessage` is the one short line to write in the chat beside it.
    The round is recorded as delivered by attachment."""
    found = stored_prompt(code, round_number)
    session = load_session(code)
    target = rs.round_dir(session, found["round"]) / f"npdev-prompt-{session['code']}-{found['round']}.txt"
    target.write_bytes(found["prompt"].encode("utf-8"))
    rs.set_delivery(session, found["round"], "attachment")
    return {"ok": True, "code": session["code"], "round": found["round"], "bytes": found["bytes"], "file": str(target),
            "chatMessage": rp.attachment_message(rp.load_prompts())}


def _targets_error(exc: Exception) -> RelayStageError:
    return RelayStageError(str(exc))


def targets_list() -> dict:
    """The chat AIs this NPDev knows, with where to open each and how much text it takes pasted."""
    try:
        return {"ok": True, "schemaVersion": rt.SCHEMA_VERSION, "targets": rt.profiles()}
    except rt.RelayTargetsError as exc:
        raise _targets_error(exc) from None


def choose_target(code: str, target_id: str) -> dict:
    """The person picked a chat AI in step 2: remember it on the conversation and say whether the latest prompt
    goes into that chat as a plain paste (`fits`) or should be offered as a file to attach. The CLI decides; the
    Manager only draws it."""
    try:
        profile = rt.find(target_id)
    except rt.RelayTargetsError as exc:
        raise _targets_error(exc) from None
    found = stored_prompt(code)
    chars = len(found["prompt"])
    fitting = rt.fits(profile, chars)
    try:
        rs.set_target(code, target_id, chars=chars, fits=fitting)
    except rs.SessionNotFound:
        raise
    except rs.RelaySessionError as exc:
        raise _wrong_session_error(exc) from None
    return {"ok": True, "code": found["code"], "round": found["round"], "target": profile, "chars": chars,
            "fits": fitting, "delivery": "paste" if fitting else "attachment"}


def session_summary(session: dict) -> dict:
    return {"code": session["code"], "intent": session["intent"], "state": session["state"],
            "phase": session["phase"], "target": session["target"], "language": session["language"],
            "appDir": session.get("appDir"), "newAppName": session.get("newAppName"),
            "ask": session.get("ask", ""), "createdAt": session.get("createdAt"), "updatedAt": session.get("updatedAt"),
            "round": len(session["rounds"]), "rounds": session["rounds"], "trail": session.get("trail", [])}


def status(code: str) -> dict:
    session = load_session(code)
    last = None
    for entry in reversed(session["rounds"]):
        path = rs.round_dir(session, entry["round"]) / "result.json"
        if entry.get("outcome") and path.is_file():
            try:
                last = json.loads(path.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                last = None
            break
    return {"ok": True, "session": session_summary(session), "lastResult": last}


def list_sessions() -> dict:
    return {"ok": True, "sessions": [session_summary(s) for s in rs.list_open()]}


CSV_COLUMNS = ("date", "target", "plan", "prompt_id", "intent", "round", "prompt_chars", "paste_ok", "answer_chars", "model_chars", "copy_method",
               "outcome", "findings", "final", "rounds_to_pass", "minutes", "notes")
# How the answer reached the Manager, in the words the calibration log uses. The clipboard watcher cannot tell the AI's Copy
# button from a hand-made selection, so it says "clipboard" and the person corrects the row if it matters.
COPY_METHOD = {"clipboard-watch": "clipboard", "paste": "manual-paste", "drop": "drop", "file-picker": "file", "downloads-watch": "download"}


def _minutes(session: dict):
    try:
        from datetime import datetime
        a = datetime.fromisoformat(str(session.get("createdAt")).replace("Z", "+00:00"))
        b = datetime.fromisoformat(str(session.get("updatedAt")).replace("Z", "+00:00"))
        return round((b - a).total_seconds() / 60, 1)
    except (TypeError, ValueError):
        return None


MAIN_FILES = ("model.json", "pack.json", "npdev-elements.json")
OUTPUT_BUDGET_MARGIN = 0.8   # the share of a measured size that is promised to a prompt (the cut-off sits above it)


def _read_text(path: Path):
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None


def _model_chars(directory: Path, outcome):
    """The characters of the model the chat WROTE -- what `outputBudgetChars` is a limit on -- not the raw answer, whose markers,
    fences and prose are not model.json: the biggest block of the answer as it came back (so a pretty-printing done here
    on the way in never inflates what the chat is credited with). Only an answer that was a model counts: a cut-off one (the
    block is as far as the chat got: an upper bound) or one whose files were read (written whole: a lower bound); prose, a
    refusal or a program written instead of the model measure nothing. None when nothing could be measured."""
    raw = _read_text(directory / "answer-raw.txt")
    if raw is None:
        return None
    if outcome not in CUT_OFF_OUTCOMES:
        try:
            stored = json.loads((directory / "result.json").read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return None
        if not any(f.get("path") in MAIN_FILES for f in stored.get("files") or []):
            return None
    return ri.largest_block_chars(raw) or None


def _round_rows(session: dict) -> list:
    """One calibration-log row per round of a session. Columns this program cannot know (plan, prompt_id, notes) are left blank
    for the person; `paste_ok` is `yes` when an answer came back for a round that was pasted, `attachment` when it went as a file."""
    rounds = session["rounds"]
    passed_at = next((r["round"] for r in rounds if r.get("outcome") == rs.READY_OUTCOME), None)
    state = session.get("state")
    final = "passed" if passed_at else ("abandoned" if state == "abandoned" else "open")
    rows = []
    for entry in rounds:
        number = entry["round"]
        directory = rs.round_dir(session, number)
        raw = _read_text(directory / "answer-raw.txt")
        answer_chars = len(raw) if raw is not None else None
        # CHARACTERS, like `fits()` (a paste limit is a count of characters; a UTF-8 byte count over-reports every accent).
        prompt = _read_text(directory / "prompt.txt")
        prompt_chars = len(prompt) if prompt is not None else None
        codes = []
        try:
            stored = json.loads((directory / "result.json").read_text(encoding="utf-8"))
            codes = sorted({f.get("code") for f in stored.get("findings") or [] if f.get("severity") in ("error", "warning") and f.get("code")})
        except (OSError, ValueError):
            pass
        delivery = entry.get("delivery")
        rows.append({
            "date": str(session.get("createdAt") or "")[:10], "target": session.get("target"), "plan": "", "prompt_id": "",
            "intent": session.get("intent"), "round": number, "prompt_chars": prompt_chars,
            "paste_ok": "attachment" if delivery == "attachment" else ("yes" if entry.get("outcome") else ""),
            "answer_chars": answer_chars,
            "model_chars": _model_chars(directory, entry.get("outcome")) if entry.get("outcome") else None, "copy_method": COPY_METHOD.get(entry.get("answerSource"), ""),
            "outcome": entry.get("outcome") or "", "findings": " ".join(codes), "final": final,
            "rounds_to_pass": passed_at if passed_at else "", "minutes": _minutes(session), "notes": "",
        })
    return rows


def stats() -> dict:
    """What the conversations on this computer say about each chat AI: the log rows for the calibration run (ACCEPTANCE section C),
    and, per target, how many conversations passed, how many rounds they took, the largest prompt that got an answer (in
    characters) and what the answers say about the output limit. Read-only, from the stored sessions; nothing here is sent anywhere.

    The output evidence is in characters of the MODEL (what `outputBudgetChars` means), not of the raw answer:
      largestCompleteModelChars  the biggest model any complete answer carried (READY or not: it was written whole) -- a floor
      smallestCutOffModelChars   the smallest a TRUNCATED/ELIDED answer was before it stopped -- a ceiling (`cutOffAnswers` of them)
      outputEvidence             the number the suggestion rests on: the ceiling when there is one, else the floor; `unstable`
                                 when a complete answer was bigger than a cut-off one (the chat is not consistent)
      suggestedOutputBudgetChars OUTPUT_BUDGET_MARGIN x that number
    `largestReadyAnswer` (the whole raw answer of a READY round) stays for the reader who wants it; it is no longer the base."""
    rows, by_target = [], {}
    for session in rs.list_all():
        session_rows = _round_rows(session)
        rows.extend(session_rows)
        t = by_target.setdefault(session.get("target"), {"target": session.get("target"), "conversations": 0, "passed": 0, "roundsToPass": [],
                                                           "outcomes": {}, "largestPromptWithAnAnswer": 0, "largestReadyAnswer": 0,
                                                           "largestCompleteModelChars": 0, "cutOffAnswers": 0, "cutOffSizes": []})
        if not session["rounds"]:
            continue
        t["conversations"] += 1
        if session_rows and session_rows[0]["final"] == "passed":
            t["passed"] += 1
            t["roundsToPass"].append(session_rows[0]["rounds_to_pass"])
        for row in session_rows:
            if row["outcome"]:
                t["outcomes"][row["outcome"]] = t["outcomes"].get(row["outcome"], 0) + 1
                if row["paste_ok"] == "yes" and row["prompt_chars"]:
                    t["largestPromptWithAnAnswer"] = max(t["largestPromptWithAnAnswer"], row["prompt_chars"])
                if row["outcome"] == rs.READY_OUTCOME and row["answer_chars"]:
                    t["largestReadyAnswer"] = max(t["largestReadyAnswer"], row["answer_chars"])
                if row["outcome"] in CUT_OFF_OUTCOMES:
                    t["cutOffAnswers"] += 1
                    if row["model_chars"]:
                        t["cutOffSizes"].append(row["model_chars"])
                elif row["model_chars"]:
                    t["largestCompleteModelChars"] = max(t["largestCompleteModelChars"], row["model_chars"])
    summary = []
    for t in by_target.values():
        rounds = t.pop("roundsToPass")
        cut_sizes = t.pop("cutOffSizes")
        t["averageRoundsToPass"] = round(sum(rounds) / len(rounds), 2) if rounds else None
        t["passedInTwoRoundsOrFewer"] = sum(1 for r in rounds if r <= 2)
        t["smallestCutOffModelChars"] = min(cut_sizes) if cut_sizes else None
        complete = t["largestCompleteModelChars"] or None
        if t["smallestCutOffModelChars"]:
            evidence = {"basis": "cut-off", "chars": t["smallestCutOffModelChars"],
                        "unstable": bool(complete and complete >= t["smallestCutOffModelChars"])}
        elif complete:
            evidence = {"basis": "largest-complete", "chars": complete, "unstable": False}
        else:
            evidence = None
        t["outputEvidence"] = evidence
        t["suggestedOutputBudgetChars"] = int(evidence["chars"] * OUTPUT_BUDGET_MARGIN) if evidence else None
        summary.append(t)
    summary.sort(key=lambda t: str(t["target"]))
    rows.sort(key=lambda r: (r["date"], str(r["target"]), r["round"]))
    return {"ok": True, "columns": list(CSV_COLUMNS), "rows": rows, "byTarget": summary}


def abort(code: str) -> dict:
    try:
        session = rs.abandon(code)
    except rs.SessionNotFound:
        raise
    except rs.RelaySessionError as exc:
        raise _wrong_session_error(exc) from None
    return {"ok": True, "code": session["code"], "state": session["state"]}


# --------------------------------------------------------------------------- answers from files

def _fence_for(text: str) -> str:
    """A code fence longer than any run of backticks inside `text`, so the block cannot close early."""
    longest = max((len(m) for m in re.findall(r"`+", text)), default=0)
    return "`" * max(3, longest + 1)


def _block(label: str, text: str, language: str = "") -> str:
    fence = _fence_for(text)
    return f"NPDEV-FILE {label}\n{fence}{language}\n{text.strip()}\n{fence}"


def raw_from_files(paths: list[str], code: str, round_number: int, phase: str = "mvp") -> tuple[str, list[dict]]:
    """Turn files the user brought (a model.json the AI let them download, a zip of files ...) into one answer text.

    A file that already carries NPDEV markers is the answer as is. A JSON object without markers becomes one
    block labelled with the file NAME (a browser's " (1)" duplicate suffix removed). A .zip is read in memory
    by npdev_relay_zip (never extracted): each allowed member becomes a block labelled with its path. Other
    text is appended as it is: it may be a copy of the answer saved by the user.
    """
    import npdev_relay_zip as relay_zip

    findings: list[dict] = []
    blocks: list[str] = []
    named = 0
    for item in paths:
        path = Path(item)
        if path.suffix.lower() == ".zip":
            archive = relay_zip.read_zip(path, ri.load_policy(), phase)
            findings.extend(archive["findings"])
            for member in archive["entries"]:
                if member["status"] == "denied" or member["text"] is None:
                    findings.append({"code": "zip-entry-denied", "severity": "warning",
                                     "detail": {"path": member["path"], "reason": member["reason"]}})
                    continue
                language = "json" if member["path"].endswith(".json") else ""
                blocks.append(_block(member["path"], member["text"], language))
                named += 1
            continue
        text = _read_text(path).replace("\r\n", "\n")
        if ri.BEGIN_RE.search(text):
            blocks.append(text)
            continue
        label = DUPLICATE_SUFFIX_RE.sub("", path.name)
        try:
            value = json.loads(text)
        except ValueError:
            value = None
        if isinstance(value, dict) and path.suffix.lower() == ".json":
            blocks.append(_block(label, text, "json"))
            named += 1
        else:
            blocks.append(text)
    if not blocks:
        return "", findings
    if named:
        raw = f"NPDEV-BEGIN {code}-{round_number}\n" + "\n".join(blocks) + f"\nNPDEV-END {code}-{round_number} files={named}\n"
    else:
        raw = "\n".join(blocks)
    return raw, findings


# --------------------------------------------------------------------------- ingest

def stateless_ingest(raw: str, code: str, round_number: int, phase: str) -> dict:
    """No session on disk (the Prompter's paste box): the text stage only, nothing saved. The short same-chat
    follow-up still comes back in `next` -- it needs only the code and the round, not a stored conversation."""
    result = ri.ingest_text(raw, session=code, expected_round=round_number, policy=ri.load_policy(), phase=phase)
    outcome = result["outcome"]
    if outcome in ("PROMPT_ECHO", "WRONG_SESSION", "STALE_ROUND", "QUESTIONS"):
        result["next"] = {"kind": "user-action", "messageId": outcome}
    elif outcome in SAME_CHAT_OUTCOMES:
        errors = "\n".join(_finding_lines(result))
        text = rp.compose_same_chat(rp.load_prompts(), code=code, rnd=round_number + 1, outcome=outcome, errors=errors)
        result["next"] = {"kind": "copy-prompt", "messageId": outcome, "prompt": text}
    return result


def ingest(code: str, raw: str, *, source: str | None = None, round_number: int | None = None,
           pre_findings: list[dict] | None = None) -> dict:
    """Read one answer for an open session and save everything. Raises SessionNotFound when `code` is unknown."""
    session = load_session(code)
    if session.get("state") == "abandoned":
        raise RelayStageError("this conversation was closed")
    if not session["rounds"]:
        raise RelayStageError("this conversation has no prompt yet")
    duplicate = _stored_duplicate(session, raw)
    if duplicate is not None:
        return duplicate
    number = answer_round(session, round_number)
    further = number != (round_number or len(session["rounds"]))   # the round asked for already holds an answer
    result = ri.ingest_text(raw, session=session["code"], expected_round=number, policy=ri.load_policy(),
                            phase=session["phase"])
    _quiet_watch_misfire(source, result)
    for finding in pre_findings or []:
        result["findings"].append(finding)
    if further:   # opened before anything is written: the checks below keep their files in the round's folder
        if result["outcome"] in rs.NOT_AN_ANSWER:
            number = len(session["rounds"])
        else:
            rs.add_answer_round(session)
    if result["outcome"] == ri.PARSED:
        _after_parsed(session, number, result)
    _attach_next(session, number, result)
    _check_going_in_circles(session, number, result)
    rs.record_answer(session, number, raw, result, source)
    nxt = result.get("next") or {}
    if result["outcome"] not in rs.NOT_AN_ANSWER and nxt.get("kind") == "copy-prompt" and nxt.get("prompt"):
        kind = "fresh-chat" if nxt.get("messageId") in ("GOING_IN_CIRCLES", "LIMIT_REACHED") else "same-chat"
        rs.add_round(session, nxt["prompt"], kind)
    return result


def answer_round(session: dict, round_number: int | None = None) -> int:
    """The round the next answer is filed under: the latest (or the one named) while it still waits for one, else a new
    one. WHY (2027-01-01 external AI test): the person asked the same chat for one more change after applying, and the
    answer was stored as that applied round again, over its files."""
    number = round_number or len(session["rounds"])
    if 1 <= number <= len(session["rounds"]) and session["rounds"][number - 1].get("outcome"):
        return len(session["rounds"]) + 1
    return number


WATCH_SOURCES = ("clipboard-watch", "downloads-watch")


def _quiet_watch_misfire(source, result: dict) -> None:
    """A watcher capture that yielded NO usable file is not treated as the AI's answer: it becomes PROMPT_ECHO, which
    the session only logs (rs.NOT_AN_ANSWER) and the Manager's watcher never shows (relay_watch.rs SILENT_OUTCOMES), so
    the round does not move on. WHY (2026-11-20, REG-321 manual round): the person copied an instruction text holding
    `NPDEV-BEGIN <code>-2` with placeholders instead of files; the watcher took it as a cut-off answer, moved the
    conversation to round 3 and the real answer was then refused as old. A pasted or dropped text is still judged and
    shown as before -- the person chose to hand that one over."""
    if source not in WATCH_SOURCES or result.get("files"):
        return
    outcome = result.get("outcome")
    codes = {f.get("code") for f in result.get("findings") or []}
    if "cut-before-files" in codes:
        return  # the AI stopped before its first file: a real failure the person must see
    if outcome in ("TRUNCATED", "ELIDED", "BAD_JSON") and (
            "no-file-read" not in codes or codes & {"unclosed-block", "unbalanced-json", "elision", "file-too-large"}):
        return  # a real answer, cut off or elided inside a real file: shown, so the person can ask for it again
    if outcome in ("TRUNCATED", "ELIDED", "BAD_JSON", "NO_FILES"):  # FILE_LINK_ONLY has its own guidance: kept
        result["findings"].append({"code": "watch-capture-not-an-answer", "severity": "info", "detail": {"was": outcome}})
        result["outcome"] = ri.PROMPT_ECHO


def _stored_duplicate(session: dict, raw: str):
    """The same answer arriving twice (clipboard watcher AND a manual paste) must give the SAME result, not a
    confusing 'previous answer' for the second copy."""
    wanted = _sha256(raw)
    for entry in session["rounds"]:
        if not entry.get("outcome"):
            continue
        directory = rs.round_dir(session, entry["round"])
        try:
            same = _sha256((directory / "answer-raw.txt").read_text(encoding="utf-8")) == wanted
            if same:
                stored = json.loads((directory / "result.json").read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        if same:
            stored.setdefault("findings", []).append({"code": "duplicate-answer", "severity": "info"})
            return stored
    return None


# --------------------------------------------------------------------------- after the text stage

def _after_parsed(session: dict, number: int, result: dict) -> None:
    """PARSED -> desire paths -> validation -> READY / NEEDS_FIX (a missing validator keeps PARSED)."""
    if session.get("intent") == "pack":  # P4.3: a pack has its own checks (npdev_relay_pack.py)
        import npdev_relay_pack as relay_pack

        relay_pack.after_parsed(session, number, result, validate=run_validation, cli=_cli_module())
        if result.get("preview"):
            import npdev_relay_preview_pt as preview_pt

            result["preview"] = preview_pt.localize_preview(result["preview"], session.get("language"))
        return
    _sort_config_proposal(session, result)  # T4.5: what the AI suggested about settings is shown; only a ticked one is applied
    if not _expand_elements(session, number, result):  # T4.2: an element-upsert answer becomes an ordinary model.json
        return
    entry = next((f for f in result["files"] if f["path"] == "model.json" and f["status"] == "allowed"), None)
    if entry is None:
        return
    try:
        model = json.loads(entry["content"])
    except ValueError:
        return
    if not isinstance(model, dict):
        result["outcome"] = "NEEDS_FIX"
        result["errorLines"] = ["the model must be a JSON object - found something else - start from the example"]
        return
    fixed, fixes = desire_paths.fix_model(model)
    result["desirePathFixes"] = fixes
    if fixes:
        text = json.dumps(fixed, indent=2, ensure_ascii=False) + "\n"
        entry["content"], entry["bytes"], entry["sha256"] = text, len(text.encode("utf-8")), _sha256(text)
    fixed = _complete_answer(session, result, entry, fixed)
    import npdev_relay_files as files_mod

    _, unsupported = files_mod.answer_files(result)
    if unsupported:  # allowed by the ingest policy, but nothing here can apply them yet: never accept part of an answer
        import npdev_relay_codepolicy as codepolicy

        code_paths = {f["path"] for f in result["files"] if (f.get("code") or {}).get("kind") in codepolicy.NOT_WRITTEN_YET}
        result["outcome"] = "NEEDS_FIX"
        result["errorLines"] = [
            (f"{path} - this computer accepts code from a browser AI, but Java capabilities and conversion hooks cannot be added to an "
             "app from here yet - send the change without them (a JavaScript page under web/ is fine)") if path in code_paths else
            (f"{path} - NPDev cannot apply this kind of file yet - send only model.json, "
             "npdev-submission.json and the files under fragments/, contexts/, themes/, web/ and seeds/ "
             "(and pages.json, menu.json)") for path in unsupported]
        return
    if not _check_themes(session, result, fixed):  # T4.3: the generator refuses a bad theme for the WHOLE app
        return
    if not _check_pages(session, result, fixed):   # T4.3b: ... and a web file named like a platform file
        return
    if not _check_extensions(session, result, fixed):   # REG-355: a Java class needs a flow naming it and a role, or generation fails closed
        return
    if not _check_seeds(session, result, fixed):   # a seed whose id is not its file name fails generation of the whole app too
        return
    try:
        model_path = _validation_model_path(session, number, result, entry, fixed)
    except files_mod.PackError as exc:  # P2: the answer imports packs NPDev cannot resolve (offline, unknown, unsigned)
        result["outcome"] = "NEEDS_FIX"
        result["errorLines"] = [str(exc)]
        return
    report = run_validation(model_path, rs.round_dir(session, number) / "validation-report.json")
    if report is None:
        result["findings"].append({"code": "validator-unavailable", "severity": "warning"})
        return
    result["validation"] = report
    if report.get("status") == "failed":
        result["outcome"] = "NEEDS_FIX"
        result["errorLines"] = validation_lines(report)
        hint = _role_question(result) or _unbound_roles_hint(model_path, fixed, result["errorLines"])
        result["errorLines"] += [line for line in (hint, _added_pack_note(result)) if line]
        return
    finish_ready(session, number, result, entry)


def _catalog_for_completion():
    """The public pack catalog (fetched, else the cached copy), or None: completing an answer is never why it fails."""
    try:
        cli = _cli_module()
        return cli._load_pack_catalog(cli._pack_catalog_url(None), refresh=True)[0]
    except Exception:  # noqa: BLE001 -- offline with nothing cached: the answer is checked as the AI sent it
        return None


def _complete_answer(session: dict, result: dict, entry: dict, model: dict) -> dict:
    """What NPDev adds to an app answer before anything checks it (npdev_relay_complete): the packs the imported ones
    need, the pack roles the app declares under the same name and, for a new app whose records belong to a person,
    accounts. Each addition is a finding, and the preview says it. Returns the model that goes on."""
    import npdev_relay_authoring as authoring
    import npdev_relay_complete as complete

    create = session.get("intent") == "create"
    others = [f["content"] for f in result["files"] if f.get("status") == "allowed" and isinstance(f.get("content"), str)
              and str(f.get("path")).startswith(("fragments/", "contexts/"))]
    packs = model.get("packs")
    remote = isinstance(packs, list) and any(isinstance(p, dict) and p.get("from") for p in packs)
    catalog = _catalog_for_completion() if remote else None
    completed, findings = model, []
    if catalog is not None:
        current = None if create else authoring.resolve_model_path(session.get("appDir"))
        completed, findings = complete.complete_packs(model, catalog, current.parent if current else None,
                                                      complete.declared_roles(others))
    if create:
        completed, identity, accounts = complete.sign_in(completed, others, catalog, _cli_module().repo_root())
        findings = findings + accounts
        if identity is not None:  # NPDev's own copy of its identity pack, written beside the model like the lock
            result["files"] = [f for f in result["files"] if f.get("path") != complete.IDENTITY_FILE] + [
                {"path": complete.IDENTITY_FILE, "status": "generated", "reason": None, "kind": "json",
                 "labelSource": None, "fenced": False, "repairs": [], "bytes": len(identity.encode("utf-8")),
                 "sha256": _sha256(identity), "content": identity}]
    result["findings"].extend(findings)
    if completed is not model:
        text = json.dumps(completed, indent=2, ensure_ascii=False) + "\n"
        entry["content"], entry["bytes"], entry["sha256"] = text, len(text.encode("utf-8")), _sha256(text)
    return completed


def _added_pack_note(result: dict) -> str | None:
    """A failed answer whose errors name concepts of a pack NPDev added: tell the AI where they came from and that who
    may see them is still to be said. NPDev grants no access by itself."""
    errors = " ".join(str(line) for line in result.get("errorLines") or [])
    added = [f["detail"] for f in result.get("findings") or [] if f.get("code") == "pack-added"
             and f"{f['detail']['pack']}::" in errors]
    if not added:
        return None
    why = "; ".join(f"{d['pack']} (because {d['neededBy']} needs it)" for d in added)
    return (f"packs[] - NPDev added the pack(s) {why}. Their records are yours to open: list each concept in one of your "
            "roles' `concepts` (\"<pack>::<Name>\": [\"read\", \"create\", \"update\"]) - ask the person if you are not "
            "sure who may see them")


def _role_question(result: dict) -> str | None:
    """A failed answer whose imported packs give roles the app has no namesake for: one line naming all of them, and
    saying that which of the app's roles each is belongs to the person. NPDev never picks an administrator."""
    if not any(_UNBOUND_ROLE_MARK in str(line) for line in result.get("errorLines") or []):
        return None
    open_roles: dict[str, list[str]] = {}
    for finding in result.get("findings") or []:
        if finding.get("code") == "pack-role-unbound":
            open_roles.setdefault(finding["detail"]["pack"], []).append(finding["detail"]["role"])
    if not open_roles:
        return None
    listed = "; ".join(f"{pack}: {', '.join(roles)}" for pack, roles in sorted(open_roles.items()))
    return (f"provides.roleBindings - the imported packs give roles your app does not have under the same name ({listed}). "
            "Bind ALL of them to your own roles in this one answer. Which of your roles each one is, is the person's "
            "decision (NPDev does not pick an administrator): ask if you are not sure")


def _add_code_warnings(session: dict, result: dict) -> None:
    """REG-354: every piece of code the machine's setting accepted becomes REQUIRED ticks in the preview (what it does, in words,
    and for a web file that it is public). Apply refuses without them; nothing here writes anything."""
    if not isinstance(result.get("preview"), dict):
        return
    import npdev_relay_codepolicy as codepolicy
    import npdev_relay_preview_pt as preview_pt

    portuguese = preview_pt.is_portuguese(session.get("language"))
    for item in result.get("files") or []:
        code = item.get("code")
        if item.get("status") == "allowed" and isinstance(code, dict) and code.get("kind") in codepolicy.KINDS:
            result["preview"].setdefault("warnings", []).extend(
                codepolicy.warning_lines(item["path"], code["kind"], code.get("patterns") or [], portuguese))


_UNBOUND_ROLE_MARK = "does not declare in provides.roleBindings"


def _unbound_roles_hint(model_path, model: dict, lines: list) -> str | None:
    """The composer refuses ONE unbound pack role per run, so an AI fixes one per round and runs out of rounds (REG-332 stand-in,
    2026-11-19: salesManager, then salesRep, then accountant). When that is the failure, name EVERY role('x') the imported packs
    use that the answer does not bind yet, in one sentence. None when it is not this failure or only one role is missing."""
    if not any(_UNBOUND_ROLE_MARK in str(line) for line in lines):
        return None
    cache = None
    for line in lines:  # the refusal names the cached pack file: <cache>/sha256/<digest>/pack.json
        found = re.match(r"(.*?[\\/]packs)[\\/]sha256[\\/]", str(line))
        if found:
            cache = Path(found.group(1))
            break
    lock_path = Path(model_path).parent / "npdev.lock"
    try:
        lock = json.loads(lock_path.read_text(encoding="utf-8-sig"))
    except (OSError, ValueError):
        return None
    named = set()
    for entry in ((lock.get("packs") or {}) if isinstance(lock, dict) else {}).values():
        source = str((entry or {}).get("sourcePath") or "")
        base = cache if source.startswith("sha256/") else lock_path.parent
        if base is None or not source:
            continue
        try:
            named.update(re.findall(r"role\('([^']+)'\)", (base / source).read_text(encoding="utf-8-sig")))
        except OSError:
            continue
    bound = set(((model.get("provides") or {}).get("roleBindings") or {}))
    missing = sorted(named - bound)
    if len(missing) < 2:
        return None
    return ("the imported packs use these roles and the app binds none of them yet - add ALL of them to provides.roleBindings "
            "in this one answer (each name maps to one of the app's own roles): " + ", ".join(missing))


def _check_themes(session: dict, result: dict, model: dict) -> bool:
    """T4.3: the answer's themes/*.json, and the theme names its model uses, get the generator's own rules BEFORE anything is
    accepted (a theme the generator refuses fails every generation of the app). False when the answer needs a fix."""
    import npdev_relay_authoring as authoring
    import npdev_relay_files as files_mod
    import npdev_relay_themes as themes_mod

    extra, _ = files_mod.answer_files(result)
    sent = {path: text for path, text in extra.items() if themes_mod.is_theme_path(path)}
    base = authoring.resolve_model_path(session.get("appDir")) if session.get("intent") != "create" else None
    proposed = {i["property"]: i["value"] for i in result.get("configProposals") or [] if i.get("status") == "applicable"}
    checked = themes_mod.check(sent, model, base.parent if base else None, proposed=proposed)
    result["findings"].extend(checked["findings"])
    if checked["errors"]:
        result["outcome"] = "NEEDS_FIX"
        result["errorLines"] = checked["errors"]
        return False
    return True


def _config_context(session: dict, result: dict) -> dict:
    """What a proposed value may be checked against: the ids of the themes that exist or arrive with this answer."""
    import npdev_relay_authoring as authoring
    import npdev_relay_themes as themes_mod

    base = authoring.resolve_model_path(session.get("appDir")) if session.get("intent") != "create" else None
    paths = [f["path"] for f in result["files"] if f.get("status") == "allowed" and themes_mod.is_theme_path(f.get("path"))]
    return {"themes": themes_mod.known_ids(base.parent if base else None, paths)}


def _check_pages(session: dict, result: dict, model: dict) -> bool:
    """T4.3b: the answer's web/* files and pages.json get the generator's rules BEFORE anything is accepted (a web file with a
    platform name fails every generation of the app) and the menu entries are checked against the pages. False when the
    answer needs a fix."""
    import npdev_relay_authoring as authoring
    import npdev_relay_files as files_mod
    import npdev_relay_pages as pages_mod

    extra, _ = files_mod.answer_files(result)
    sent = {path: text for path, text in extra.items() if pages_mod.is_page_file(path)}
    if not sent:
        return True
    base = authoring.resolve_model_path(session.get("appDir")) if session.get("intent") != "create" else None
    checked = pages_mod.check(sent, model, base.parent if base else None)
    result["findings"].extend(checked["findings"])
    if checked["errors"]:
        result["outcome"] = "NEEDS_FIX"
        result["errorLines"] = checked["errors"]
        return False
    return True


def _check_extensions(session: dict, result: dict, model: dict) -> bool:
    """REG-355: the answer's extensions/*.java are checked against the platform's extension contract BEFORE anything is accepted:
    the class shape, exactly one flow naming it, a role to bind it to, and no flow naming a class that exists nowhere. False when
    the answer needs a fix."""
    import npdev_relay_authoring as authoring
    import npdev_relay_extensions as extensions_mod
    import npdev_relay_files as files_mod

    extra, _ = files_mod.answer_files(result)
    sent = {path: text for path, text in extra.items() if extensions_mod.is_extension_path(path)}
    fragments = {path: text for path, text in extra.items() if path.startswith("fragments/")}
    if sent and session.get("intent") == "create":
        result["outcome"] = "NEEDS_FIX"
        result["errorLines"] = [f"{path} - a Java class is added to an app that already exists, not to a new one: send the app without "
                                "it (and without the flow that names it); the class can be asked for in the next change" for path in sorted(sent)]
        return False
    base = authoring.resolve_model_path(session.get("appDir")) if session.get("intent") != "create" else None
    checked = extensions_mod.check(sent, model, fragments, base.parent if base else None)
    result["findings"].extend(checked["findings"])
    if checked["errors"]:
        result["outcome"] = "NEEDS_FIX"
        result["errorLines"] = checked["errors"]
        return False
    return True


def _check_seeds(session: dict, result: dict, model: dict) -> bool:
    """The answer's seeds/*.json get the seed schema's and the seed runner's rules BEFORE anything is accepted (an id that is not
    the file name fails every generation of the app; the rest fails when the owner loads the sample data). False when the
    answer needs a fix."""
    import npdev_relay_authoring as authoring
    import npdev_relay_files as files_mod
    import npdev_relay_seeds as seeds_mod

    extra, _ = files_mod.answer_files(result)
    sent = {path: text for path, text in extra.items() if seeds_mod.is_seed_path(path)}
    if not sent:
        return True
    base = authoring.resolve_model_path(session.get("appDir")) if session.get("intent") != "create" else None
    checked = seeds_mod.check(sent, model, base.parent if base else None)
    result["findings"].extend(checked["findings"])
    if checked["errors"]:
        result["outcome"] = "NEEDS_FIX"
        result["errorLines"] = checked["errors"]
        return False
    return True


def _sort_config_proposal(session: dict, result: dict) -> None:
    """T4.5/T4.5b: the answer's npdev-config-proposal.json (phase f4) becomes `result["configProposals"]`, one item per
    change: `suggestion` (you can do that in Settings), `refused` (never from a chat) or `applicable` (an allowlisted knob
    with a valid value: it is APPLIED only when the owner confirms its `confirmCode`, see npdev_relay_apply). Nothing is written
    here, and a malformed proposal never blocks the model it came with (a warning finding, the rest of the answer goes on)."""
    import npdev_relay_config as config_mod

    found = next((f for f in result["files"] if f["path"] == "npdev-config-proposal.json" and f["status"] == "allowed"), None)
    if found is None:
        return
    try:
        proposal = json.loads(found["content"])
    except ValueError:
        proposal = None
    sorted_ = config_mod.evaluate(proposal, context=_config_context(session, result))
    for line in sorted_["errors"]:
        result["findings"].append({"code": "config-proposal-ignored", "severity": "warning", "detail": {"why": line}})
    if sorted_["items"]:
        result["configProposals"] = sorted_["items"]
        for item in sorted_["items"]:
            if item["status"] == "applicable":   # the owner's tick applies it: apply says what it did with it
                result["findings"].append({"code": "config-change-offered", "severity": "info",
                                           "detail": {"property": item["property"], "confirmCode": item["confirmCode"]}})
                continue
            result["findings"].append({"code": "config-not-applied", "severity": "info",
                                       "detail": {"property": item["property"], "status": item["status"], "reason": item["reason"]}})


def _put_file(result: dict, path: str, text: str) -> None:
    """Add or replace the file `path` of the result with `text`, in the same entry shape ingest writes."""
    entry = {"path": path, "status": "allowed", "reason": None, "kind": "json", "labelSource": None, "fenced": False,
             "repairs": [], "bytes": len(text.encode("utf-8")), "sha256": _sha256(text), "content": text}
    files = result["files"]
    for index, item in enumerate(files):
        if item.get("path") == path and item.get("status") == "allowed":
            files[index] = {**item, **{k: entry[k] for k in ("bytes", "sha256", "content")}}
            return
    files.append(entry)


def _merge_expanded_manifest(result: dict, expanded: dict) -> None:
    """What the elements file says about renames and removals of concepts, under whatever npdev-submission.json the AI
    sent: the authoring gate wants them there, and the elements file already says them. The AI's own entries stay."""
    base = _ai_manifest(result) or {}
    manifest = dict(base)
    added = 0
    renames = list(manifest.get("renames") or []) if isinstance(manifest.get("renames"), list) else []
    for item in expanded["manifest"]["renames"]:
        if not any(isinstance(r, dict) and r.get("from") == item["from"] and r.get("to") == item["to"] for r in renames):
            renames.append(item)
            added += 1
    removals = list(manifest.get("deliberateRemovals") or []) if isinstance(manifest.get("deliberateRemovals"), list) else []
    named = {(r if isinstance(r, str) else (r or {}).get("name")) for r in removals}
    for item in expanded["manifest"]["deliberateRemovals"]:
        if item["name"] not in named:
            removals.append({**item, "reason": manifest.get("request") or "removed in npdev-elements.json"})
            added += 1
    if not added:
        return
    manifest["renames"], manifest["deliberateRemovals"] = renames, removals
    _put_file(result, "npdev-submission.json", json.dumps(manifest, indent=2, ensure_ascii=False) + "\n")


def _expand_elements(session: dict, number: int, result: dict) -> bool:
    """T4.2: an answer made of npdev-elements.json (and no model.json) is applied to the model the AI was shown, and the
    full model becomes the answer's model.json -- so desire paths, validation, the authoring gate, the preview, apply and
    undo treat it exactly like a whole-file answer. Returns False when this stage settled the outcome itself (the result
    already says why); True when the pipeline goes on."""
    import npdev_relay_authoring as authoring
    import npdev_relay_elements as elements_mod
    import npdev_relay_files as files_mod

    allowed = [f for f in result["files"] if f["status"] == "allowed"]
    found = next((f for f in allowed if f["path"] == "npdev-elements.json"), None)
    if found is None:
        return True
    if any(f["path"] == "model.json" for f in allowed):  # both sent: the whole model is the clearer statement
        result["findings"].append({"code": "elements-ignored", "severity": "warning", "detail": {"reason": "model-json-also-sent"}})
        return True

    def needs_fix(*lines: str) -> bool:
        result["outcome"], result["errorLines"] = "NEEDS_FIX", list(lines)
        return False

    def base_moved(reason: str) -> bool:  # not the AI's fault: same shape the authoring gate gives
        result["findings"].append({"code": "base-moved", "severity": "warning", "detail": {"reason": reason}})
        result["next"], result["baseMoved"] = {"kind": "user-action", "messageId": "BASE_MOVED"}, True
        return False

    if session.get("intent") == "create":
        return needs_fix("npdev-elements.json - a new app has no model to change element by element - send the complete model.json")
    try:
        elements = json.loads(found["content"])
    except ValueError as exc:
        return needs_fix(f"npdev-elements.json - not valid JSON ({exc}) - send it again")
    model_path = authoring.resolve_model_path(session.get("appDir"))
    if model_path is None or not model_path.is_file():
        return base_moved("app-model-missing")
    base_bytes = model_path.read_bytes()
    if not authoring.model_matches_base(base_bytes, session.get("baseModelSha256")):
        return base_moved("model-changed")  # the app moved on since the AI was shown it: an upsert would land on the wrong base
    try:
        base = json.loads(base_bytes.decode("utf-8-sig"))
    except ValueError:
        return base_moved("app-model-unreadable")
    composed = None
    try:
        if files_mod.is_split(model_path):
            composed = files_mod.compose(model_path)
    except files_mod.TreeError:
        return base_moved("app-model-unreadable")
    carries_change = any(f["path"] not in ("npdev-elements.json", "npdev-submission.json") for f in allowed)
    expanded = elements_mod.expand(base, elements, ri.load_policy(), composed=composed, allow_empty=carries_change)
    result["findings"].extend(expanded["findings"])
    if not expanded["ok"]:
        return needs_fix(*expanded["errors"])
    text = json.dumps(expanded["model"], indent=2, ensure_ascii=False) + "\n"
    _put_file(result, "model.json", text)
    _merge_expanded_manifest(result, expanded)
    result["findings"].append({"code": "elements-expanded", "severity": "info", "detail": dict(expanded["changes"])})
    return True


def _validation_model_path(session: dict, number: int, result: dict, entry: dict, model: dict) -> Path:
    """The model.json the validator reads. Usually the answer's model.json written alone; when the model is split (the
    answer carries fragments, points at some, or the app's own model is made of several files) a folder holding the
    app's current files with the answer's on top, so every `$ref` resolves."""
    import npdev_relay_authoring as authoring
    import npdev_relay_files as files_mod

    extra, _ = files_mod.answer_files(result)
    base = authoring.resolve_model_path(session.get("appDir")) if session.get("intent") != "create" else None
    try:
        packs = bool(files_mod.remote_pack_entries(model))
        split = bool(extra) or packs or authoring.is_split_root(model) or (base is not None and files_mod.is_split(base))
        if split:
            staged = files_mod.stage(base, extra, entry["content"], rs.round_dir(session, number) / "stage")
            if packs:
                lock_text = files_mod.resolve_packs(staged, model)  # PackError goes to the caller: a plain NEEDS_FIX
                if lock_text is not None:
                    result["files"] = [f for f in result["files"] if f.get("path") != files_mod.LOCK_FILE] + [
                        {"path": files_mod.LOCK_FILE, "status": "generated", "content": lock_text,
                         "bytes": len(lock_text.encode("utf-8")), "sha256": _sha256(lock_text)}]
            return staged
    except files_mod.TreeError:
        pass  # cannot be staged: the validator below says what is wrong, as it always has
    directory = rs.round_dir(session, number) / "files"
    directory.mkdir(parents=True, exist_ok=True)
    model_path = directory / "model.json"
    model_path.write_bytes(entry["content"].encode("utf-8"))
    return model_path


def _ai_manifest(result: dict):
    """The AI's light manifest (npdev-submission.json), parsed, or None when it sent none or sent junk."""
    for item in result["files"]:
        if item["path"] == "npdev-submission.json" and item["status"] == "allowed":
            try:
                value = json.loads(item["content"])
            except ValueError:
                return None
            return value if isinstance(value, dict) else None
    return None


def finish_ready(session: dict, number: int, result: dict, model_entry: dict) -> None:
    """The validated model is acceptable on its own. Create is READY after a plain-words preview; change/fix
    also pass the repo's authoring gate (renames, removals and security changes need the AI's manifest and,
    where only the owner can decide, the owner's yes)."""
    import npdev_relay_authoring as authoring
    import npdev_relay_files as files_mod

    work = rs.round_dir(session, number) / "gate"
    extra, _ = files_mod.answer_files(result)
    offers = [(i["property"], i["value"]) for i in result.get("configProposals") or [] if i.get("status") == "applicable"]
    outcome = authoring.evaluate_change(session, model_entry["content"], _ai_manifest(result), work, extra_files=extra,
                                        config_offers=offers)
    result["outcome"] = outcome["outcome"]
    result["findings"].extend(outcome["findings"])
    if outcome["preview"] is not None:
        import npdev_relay_preview_pt as preview_pt  # the sentences in the person's language; codes and params stay

        authoring.add_completion_notes(outcome["preview"], result["findings"])
        result["preview"] = preview_pt.localize_preview(outcome["preview"], session.get("language"))
    if outcome["errors"]:
        result["errorLines"] = list(outcome["errors"])
    _add_code_warnings(session, result)
    if result.get("configProposals"):
        import npdev_relay_preview_pt as preview_pt

        for item in result["configProposals"]:  # `text`: the sentence the Manager shows next to the owner's optional tick
            item["text"] = preview_pt.config_item_text(item, session.get("language"))
    text = outcome.get("candidateModelText")
    if text and text != model_entry["content"]:  # the gate bumped the version: keep what apply will write
        model_entry["content"], model_entry["bytes"], model_entry["sha256"] = text, len(text.encode("utf-8")), _sha256(text)
    if outcome["outcome"] == "PARSED":  # not the AI's fault: base moved, or the gate could not run here
        result["next"] = outcome["next"]
        if outcome.get("baseMoved"):
            result["baseMoved"] = True


def run_validation(model_path: Path, report_path: Path):
    """The standalone Java validator's report as a dict, or None when it cannot run on this machine (no Java,
    no staged jar and no Gradle) -- the AI did nothing wrong then, so that is never a NEEDS_FIX."""
    cli = _cli_module()
    try:
        cli.run_validate_semantic(model_path, report_path, quiet=True)
    except (Exception, SystemExit):  # noqa: BLE001 -- CliError and friends: all mean "could not validate here"
        return None
    try:
        return json.loads(report_path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None


def validation_lines(report: dict) -> list[str]:
    """One line per error: where - what - how to fix it. Same wording the AI sees in the CLI's own loop."""
    lines: list[str] = []
    for diagnostic in report.get("diagnostics") or []:
        if diagnostic.get("severity", "error") != "error":
            continue
        parts = [str(diagnostic.get("path") or ""), str(diagnostic.get("message") or "")]
        if diagnostic.get("hint"):
            parts.append(str(diagnostic["hint"]))
        elif diagnostic.get("suggestedFix"):
            parts.append(str(diagnostic["suggestedFix"]))
        line = " - ".join(p.strip() for p in parts if p and p.strip())
        if line and line not in lines:
            lines.append(line)
    if len(lines) > MAX_ERROR_LINES:
        extra = len(lines) - MAX_ERROR_LINES
        lines = lines[:MAX_ERROR_LINES] + [f"... and {extra} more"]
    return lines


# --------------------------------------------------------------------------- what happens next

def _finding_lines(result: dict) -> list[str]:
    lines = []
    for finding in result.get("findings") or []:
        if finding.get("severity") in ("warning", "error"):
            detail = finding.get("detail")
            lines.append(f"- {finding['code']}" + (f" {json.dumps(detail, ensure_ascii=False)}" if detail else ""))
    return lines


def _error_text(result: dict) -> str:
    lines = list(result.get("errorLines") or [])
    if result["outcome"] != "NEEDS_FIX":
        lines = _finding_lines(result)
    for fix in result.get("desirePathFixes") or []:
        lines.append(f"(NPDev already rewrote {fix.get('path')}: you wrote {json.dumps(fix.get('wrote'))}, "
                     f"the right form is {json.dumps(fix.get('now'))} - write it that way)")
    return "\n".join(lines)


def _fresh_chat(session: dict, number: int, errors: str, budget: int | None = None) -> str:
    bundle, _ = build_knowledge(session.get("intent"), session.get("ask"))
    if session.get("intent") == "pack":
        base = rs.session_dir(session["code"]) / "base-pack.json"
    else:
        base = session.get("baseModelSha256") and rs.session_dir(session["code"]) / "base-model.json"
    model = _read_text(base) if base and base.is_file() else ""
    briefing = rs.session_dir(session["code"]) / F4_BRIEFING_FILE
    extra = _read_text(briefing) if briefing.is_file() else ""  # the phase-f4 briefing round 1 carried (files / upsert)
    return rp.compose_fresh_chat(rp.load_prompts(), code=session["code"], rnd=number + 1, ask=session["ask"],
                                 language=session["language"], knowledge=bundle, model=model, errors=errors,
                                 trail=list(session.get("trail") or []), budget=budget, intent=session.get("intent"),
                                 extra=extra)


def _f4_repair(session: dict):
    """The f4 repair texts for a phase-f4 change/fix (its answer is several files checked as a whole), else None."""
    if session.get("phase") == "f4" and session.get("intent") in ("change", "fix"):
        return rp.load_f4_prompts()
    return None


CUT_OFF_OUTCOMES = ("TRUNCATED", "ELIDED")


def _cutoff_budget(session: dict, result: dict):
    """For a REPEATED cut-off of a NEW app: the smaller number of characters to ask for now, else None.

    The first cut-off keeps the measured follow-up ("send it again complete"): it may have been a fluke, and the format
    contract already lets the AI say "too long" in a sentence. From the second one in a row, the same chat asked for the
    same size would be cut at the same place, so each repeat halves the size (never below MIN_ANSWER_CHARS). A change
    or a fix must return the complete file, so it cannot shrink: `start` reports `wholeFileFits` for those instead."""
    if result["outcome"] not in CUT_OFF_OUTCOMES or session.get("intent") != "create":
        return None
    streak = 0
    for line in reversed(session.get("trail") or []):
        if str(line).split(":", 1)[0] not in CUT_OFF_OUTCOMES:
            break
        streak += 1
    profile = _profile(session.get("target") or "generic")
    if streak == 0 or profile is None:
        return None
    return rt.answer_budget(profile, streak, session.get("answerSize"))


def _attach_next(session: dict, number: int, result: dict) -> None:
    outcome = result["outcome"]
    if result.get("next"):  # already decided by a later stage (the authoring gate)
        return
    if outcome == "READY":
        result["next"] = {"kind": "apply", "messageId": "READY"}
        return
    if outcome in ("PROMPT_ECHO", "WRONG_SESSION", "STALE_ROUND", "QUESTIONS"):
        result["next"] = {"kind": "user-action", "messageId": outcome}
        return
    errors = _error_text(result)
    if outcome == "LIMIT_REACHED":
        fresh = _fresh_chat(session, number, errors)
        result["next"] = {"kind": "copy-prompt", "messageId": "LIMIT_REACHED", "prompt": fresh, "freshChatPrompt": fresh}
        return
    if outcome in SAME_CHAT_OUTCOMES:
        budget = _cutoff_budget(session, result)
        text = rp.compose_same_chat(rp.load_prompts(), code=session["code"], rnd=number + 1, outcome=outcome,
                                    errors=errors, budget=budget, intent=session.get("intent"), p4=_f4_repair(session))
        result["next"] = {"kind": "copy-prompt", "messageId": outcome, "prompt": text,
                          "freshChatPrompt": _fresh_chat(session, number, errors, budget)}
        return
    if outcome == "PARSED":  # text fine, but this machine cannot validate: the Manager's "Java missing" assistant
        result["next"] = {"kind": "user-action", "messageId": "JAVA_MISSING"}


def _check_going_in_circles(session: dict, number: int, result: dict) -> None:
    """The same mistake on two consecutive rounds: stop repeating the same message to the same AI."""
    signature = rs.error_signature(result)
    if signature is None or number < 2 or result["outcome"] in rs.NOT_AN_ANSWER:
        return
    if session["rounds"][number - 2].get("errorSignature") != signature:
        return
    budget = _cutoff_budget(session, result)
    if budget is not None and budget > rt.MIN_ANSWER_CHARS:
        return  # a repeated cut-off is not "the same mistake": the follow-up already asks for something smaller
    result["findings"].append({"code": "going-in-circles", "severity": "warning"})
    fresh = _fresh_chat(session, number, _error_text(result), budget)
    result["next"] = {"kind": "copy-prompt", "messageId": "GOING_IN_CIRCLES", "prompt": fresh, "freshChatPrompt": fresh}
