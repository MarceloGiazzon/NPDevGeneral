"""What `npdev_docs` serves: NPDev explained, in sections small enough for a chat AI.

The texts are docs/content/*.json (the data the published guides are generated from) and the DSL keyword reference, rendered in
memory from the schema. No markdown file is read. The online service (NPDevContract/portable-validator/cloudflare) ships the same
library, and its check.py compares its answers with the ones given here.
"""
from __future__ import annotations

import importlib.util
import json
import re
from pathlib import Path
from typing import Any

REPO = Path(__file__).resolve().parents[1]
ONLINE_DOCS = "https://github.com/MarceloGiazzon/NPDevGeneral/blob/main/docs/"
KEYWORDS = "keywords"
GUIDES = (  # id, file in docs/content, what it answers
    ("overview", "readme", "What NPDev is, the problem it solves, what you can build, its honest limits, the command line"),
    ("concepts", "npdev-concepts-deep-dive", "How NPDev thinks: concept, flow, capability, panel, event, reference, procedure, pack"),
    ("features", "npdev-feature-guide", "What an app gets, feature by feature, and when to use each one"),
    ("manual", "npdev-user-manual", "From nothing to a running app: folders, setup, commands, the files of an app, troubleshooting"),
    ("getting-started", "getting-started", "The first hour with the command line"),
    ("first-app", "your-first-app", "A first app, step by step"),
    ("with-ai", "authoring-with-ai", "Writing models with an AI, with and without MCP"),
)
EXCERPT, SECTION_MAX = 1800, 24000


def _blocks(value: Any) -> str:
    if isinstance(value, str):
        return value
    return "\n".join(b["text"] if b["type"] == "prose" else f"```{b.get('lang') or ''}\n{b['text']}\n```" for b in value)


def _clean(text: str) -> str:
    """Without status badges and the ruler that ends a section on the web page."""
    return re.sub(r"(\n\s*---\s*)+$", "", re.sub(r"^\[!\[.*\n+", "", text.strip(), flags=re.MULTILINE)).strip()


def _guide(guide_id: str, name: str, about: str) -> dict[str, Any]:
    doc = json.loads((REPO / "docs" / "content" / f"{name}.json").read_text(encoding="utf-8"))
    sections = [{"id": f"{guide_id}/0", "title": "Introduction", "text": _clean(_blocks(doc["preamble"]))}]
    for part in doc["sections"]:
        text = _clean(_blocks(part["blocks"] if "blocks" in part else part["body"]))
        if part["level"] <= 2:
            sections.append({"id": f"{guide_id}/{len(sections)}", "title": re.sub(r"^\d+\. ", "", part["title"]), "text": text})
        else:  # a sub-heading belongs to the section above it: "What it is" alone says nothing
            sections[-1]["text"] = (sections[-1]["text"] + f"\n\n### {part['title']}\n\n{text}").strip()
    return {"id": guide_id, "about": about, "sections": [s for s in sections if s["text"]]}


def _keywords() -> dict[str, Any]:
    path = REPO / "scripts" / "docs" / "generate_dsl_keyword_reference.py"
    spec = importlib.util.spec_from_file_location("npdev_keyword_reference", path)
    renderer = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(renderer)
    text = renderer.render(*renderer.load_schemas(), renderer.load_meanings())
    sections = []
    for part in re.split(r"^### ", text, flags=re.MULTILINE)[1:]:
        title, _, body = part.partition("\n")
        title = title.strip().strip("`")
        body = re.sub(r"\]\(#[^)]*\)", "]", re.split(r"^## ", body, flags=re.MULTILINE)[0]).strip()
        sections.append({"id": f"{KEYWORDS}/{title.replace(' ', '-')}", "title": title, "text": body})
    return {"id": KEYWORDS, "about": "Every keyword of model.json and pack.json, by object kind: meaning, type, required, allowed values",
            "sections": sections}


def build() -> list[dict[str, Any]]:
    return [*(_guide(*guide) for guide in GUIDES), _keywords()]


_library: list[dict[str, Any]] | None = None


def library() -> list[dict[str, Any]]:
    global _library
    if _library is None:
        _library = build()
    return _library


def _contents(guide: dict[str, Any]) -> str:
    if guide["id"] == KEYWORDS:
        return ", ".join(s["id"].split("/", 1)[1] for s in guide["sections"])
    return "\n".join(f"- {s['id']}: {s['title']}" for s in guide["sections"])


def answer(guides: list[dict[str, Any]], arguments: dict[str, Any]) -> tuple[str, bool]:
    """(text, is it an error). Twin: `docs` in NPDevContract/portable-validator/cloudflare/knowledge.js."""
    topic, query = str(arguments.get("topic") or "").strip().lower(), str(arguments.get("query") or "").strip()
    if topic:
        for guide in guides:
            if topic == guide["id"]:
                return f"# {guide['id']}: {guide['about']}\n\nAsk for one of these as `topic`:\n\n{_contents(guide)}", False
            for section in guide["sections"]:
                if section["id"].lower() == topic or (guide["id"] == KEYWORDS and section["title"].lower() == topic):
                    text = section["text"]
                    cut = "\n\n(cut here: the section is longer)" if len(text) > SECTION_MAX else ""
                    return f"# {section['title']} ({section['id']})\n\n{text[:SECTION_MAX]}{cut}", False
        return f"no topic '{topic}'. Call npdev_docs with no arguments for the list, or with `query`.", True
    if query:
        terms = [t for t in "".join(c.lower() if c.isalnum() else " " for c in query).split() if len(t) > 1]
        scored = []
        for guide in guides:
            for section in guide["sections"]:
                title, text = section["title"].lower(), section["text"].lower()
                counts = [min(text.count(t), 5) + 6 * title.count(t) for t in terms]
                if any(counts):
                    scored.append((sum(1 for c in counts if c), sum(counts), section))
        scored.sort(key=lambda hit: hit[:2], reverse=True)
        limit = max(1, min(int(arguments.get("limit") or 3), 10))
        if not scored:
            return f"Nothing about '{query}' in the guides. Try other words (the guides are in English), or npdev_check_support.", False
        parts = []
        for _, _, section in scored[:limit]:
            text = section["text"]
            more = f"\n\n(more: topic \"{section['id']}\")" if len(text) > EXCERPT else ""
            parts.append(f"# {section['title']} ({section['id']})\n\n{text[:EXCERPT]}{more}")
        return "\n\n---\n\n".join(parts), False
    overview = guides[0]["sections"]
    listing = "\n\n".join(f"## {g['id']}: {g['about']}\n\n{_contents(g)}" for g in guides)
    return (f"{overview[0]['text']}\n\n{overview[1]['text']}\n\n# The guides\n\nCall npdev_docs again with `topic` (for example "
            f"\"concepts/1\" or \"keywords/flow\") or with `query`. More, on the web: {ONLINE_DOCS}README.md\n\n{listing}"), False
