"""`npdev pack workshop site`: the public pack pages (REG-370) -- one folder of static files, built from the staged packs.

What the site shows, per pack version (all four are mandatory, owner 2026-12-02): the model map, the evidence, the seeds
and the screenshots. Layout of the folder it writes (every link is relative, so the folder works from a project Pages
site, a sub-folder or a local web server alike):

    index.html                     the catalogue: one row per pack, filter box, latest version, what was proved
    viewer.html + assets/          ONE shared model-map viewer (the generator's own page and scripts, plus graph-from-url.js)
    p/<pack>/<version>/index.html  that version's page: the workshop's evidence page (npdev_pack_evidence.render) with a
                                   link to the map, "what changed since <previous>", the seeds and the version list
    p/<pack>/<version>/            model-graph.json, evidence.json, probe-plan.json, exposure-matrix.json, test-verdict.json,
                                   pack.json, seeds.json (when there is something), populate/ (demo load), screens/ (LATEST only)

No page per pack carries the 1.7 MB map: the map is data (model-graph.json, tens of KB) drawn by the one viewer; with the
viewer opened as `viewer.html?graph=<path>&compare=<path>` (npdev-model-graph.v1 documents of THIS site only).

`--only <pack> ...` builds just those packs (every staged version of each), for a first publish of a few; the folder is meant to
live at site/ of the public repo and be deployed by the Pages workflow template pack-site/pages-workflow.yml (GitHub Actions, no
branch). The build REFUSES while the staged folders hold anything private (npdev_pack_scrub: secrets, real e-mails, local paths,
screenshot metadata) -- nothing reaches the site that `npdev pack workshop scan` would flag. It never publishes: the folder is
the thing the owner pushes. The viewer comes from a GENERATED app (the generator is the only producer of that page and of its
strings), so `--assets-from` names one; an app generated before the viewer hooks existed is refused.

Stdlib only; no markdown read; byte-stable (no clock, sorted everywhere).
"""

from __future__ import annotations

import html
import json
import shutil
from pathlib import Path
from urllib.parse import quote

import npdev_model_map
import npdev_pack_evidence
import npdev_pack_scrub

SITE_MARKER = ".npdev-pack-site"
ASSET_SOURCE = Path(__file__).resolve().parent / "pack-site"
SCRIPT_TAG_OLD = 'src="/npdev-model-map/'
SCRIPT_TAG_NEW = 'src="assets/'
MODEL_MAP_TAG = '<script src="assets/model-map.js"></script>'
HOOK_TAG = '<script src="assets/graph-from-url.js"></script>'
# elk.bundled.js (EPL-2.0) is the one script on the site that is not NPDev's: its licence, and the file that says where its source
# is, are published beside it
ELK_VENDOR = Path(__file__).resolve().parents[1] / "NPDevGenerator/generator/src/main/resources/npdev-vendor/elkjs"
ELK_NOTICES = {"LICENSE.md": "elk.bundled.LICENSE.md", "VERSION.json": "elk.bundled.VERSION.json"}
DESCRIPTION_CHARS = 170
DEMO_FILES = ("identities.json", "mockuper.yaml")   # the small, readable part of a pack's demo/ (its cache/ stays out)

_CSS = """
:root{color-scheme:light dark;--fg:#1d1d1f;--muted:#6e6e73;--line:#d2d2d7;--bg:#fff;--card:#f5f5f7;--ok:#1a7f37;--link:#0a58ca}
@media (prefers-color-scheme:dark){:root{--fg:#f5f5f7;--muted:#a1a1a6;--line:#3a3a3c;--bg:#161618;--card:#1f1f22;--ok:#3fb950;--link:#6ea8fe}}
body{margin:0;font:15px/1.5 system-ui,sans-serif;color:var(--fg);background:var(--bg)}
main{max-width:1100px;margin:0 auto;padding:24px 16px 64px}
h1{margin:0 0 4px}.muted{color:var(--muted)}a{color:var(--link)}
input{font:inherit;padding:8px 10px;width:min(100%,420px);border:1px solid var(--line);border-radius:8px;background:var(--card);color:var(--fg)}
table{border-collapse:collapse;width:100%;margin-top:14px}th,td{text-align:left;padding:7px 10px;border-bottom:1px solid var(--line);vertical-align:top}
th{font-size:12px;text-transform:uppercase;letter-spacing:.04em;color:var(--muted)}td.num{text-align:right;white-space:nowrap}
.versions a{margin-right:8px;white-space:nowrap}
"""

_FILTER_JS = """
(function(){var q=document.getElementById('q'),rows=[].slice.call(document.querySelectorAll('tbody tr')),n=document.getElementById('shown');
function run(){var t=q.value.trim().toLowerCase(),c=0;rows.forEach(function(r){var ok=!t||r.getAttribute('data-find').indexOf(t)>=0;r.hidden=!ok;if(ok)c++});n.textContent=c}
q.addEventListener('input',run);run()})();
"""


class SiteError(Exception):
    """A user-facing refusal: printed, exit code 2."""


def _e(value) -> str:
    return html.escape(str(value), quote=True)


def _load(path: Path):
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None


def assets_resources(path: Path) -> Path:
    """The resources folder of a generated app (or of its ArtifactNP) that holds static/model-map.html."""
    path = Path(path)
    if (path / npdev_model_map.PAGE).is_file():
        return path
    try:
        return npdev_model_map.resources_of(path)
    except npdev_model_map.BakeError as exc:
        raise SiteError(str(exc)) from None


def viewer_html(page: str) -> str:
    """viewer.html: the generator's /model-map page with its scripts under assets/ and the hook script before model-map.js."""
    if SCRIPT_TAG_OLD not in page:
        raise SiteError("the page has no /npdev-model-map/ script tags; is it a model-map page?")
    out = page.replace(SCRIPT_TAG_OLD, SCRIPT_TAG_NEW)
    if out.count(MODEL_MAP_TAG) != 1:
        raise SiteError("the page does not load assets/model-map.js exactly once")
    return out.replace(MODEL_MAP_TAG, HOOK_TAG + "\n" + MODEL_MAP_TAG)


def _prepare_out(out: Path) -> None:
    out = Path(out)
    if out.exists():
        if not out.is_dir():
            raise SiteError(f"{out} is not a folder")
        if any(out.iterdir()) and not (out / SITE_MARKER).is_file():
            raise SiteError(f"{out} is not empty and was not made by this command (no {SITE_MARKER}); choose an empty or new folder")
        for child in out.iterdir():
            shutil.rmtree(child) if child.is_dir() else child.unlink()
    out.mkdir(parents=True, exist_ok=True)
    (out / SITE_MARKER).write_text("npdev pack workshop site: this folder is rebuilt from scratch on every run\n", encoding="utf-8")


def _viewer_href(prefix: str, pack_id: str, version: str, previous: str | None) -> str:
    """viewer.html?graph=...: paths are relative to viewer.html (the site root), `prefix` gets the reader there."""
    here = f"p/{quote(pack_id)}/{quote(version)}/model-graph.json"
    href = f"{prefix}viewer.html?graph={quote(here, safe='')}&pack={quote(pack_id)}"
    if previous:
        before = f"p/{quote(pack_id)}/{quote(previous)}/model-graph.json"
        href += f"&compare={quote(before, safe='')}&compareName={quote(pack_id + '@' + previous, safe='')}"
    return href


def _seed_rows(pack: dict) -> list[dict]:
    rows = []
    for seed in pack.get("seeds") or []:
        if not isinstance(seed, dict):
            continue
        data = seed.get("data")
        if isinstance(seed.get("count"), int):
            amount = f"{seed['count']} generated"
        elif seed.get("repeatOver"):
            amount = f"one per {seed['repeatOver']}"
        else:
            amount = "1"
        rows.append({"concept": seed.get("concept", ""), "rows": amount, "alias": seed.get("alias", ""),
                     "fields": sorted(data) if isinstance(data, dict) else []})
    return rows


def _seeds_section(rows: list[dict], demo_files: list[str], demo_extra: int, seeds_file: bool) -> str:
    out = ["<h2>Seeds</h2>"]
    if not rows and not demo_files:
        out.append("<p class=muted>This pack declares no seeds and ships no demo data.</p>")
        return "\n".join(out)
    if rows:
        out.append("<p>First-boot rows the pack declares (<a href='seeds.json'>seeds.json</a>):</p>")
        out.append("<table><tr><th>concept</th><th>rows</th><th>fields</th></tr>")
        for row in rows:
            alias = f" <span class=muted>as {_e(row['alias'])}</span>" if row["alias"] else ""
            fields = ", ".join(row["fields"][:10]) + (" ..." if len(row["fields"]) > 10 else "")
            out.append(f"<tr><td><code>{_e(row['concept'])}</code>{alias}</td><td>{_e(row['rows'])}</td><td>{_e(fields)}</td></tr>")
        out.append("</table>")
    if demo_files:
        links = ", ".join(f"<a href='demo/{_e(name)}'>{_e(name)}</a>" for name in demo_files)
        extra = f" (and {demo_extra} cached answer file(s), not published)" if demo_extra else ""
        out.append(f"<p>Demo data the pack ships for Mockuper: {links}{extra}.</p>")
    if seeds_file and not rows:
        out.append("<p class=muted>The list of demo files is in <a href='seeds.json'>seeds.json</a>.</p>")
    return "\n".join(out)


def _depends_html(pack: dict, available: dict[str, list[str]]) -> str:
    """'Depends on: ...' for the packs this version composes with: a link to the newest version of each one that is on THIS site,
    the plain name (and 'not on this site') for one that is not. The range is the pack's own text (`^1.0`)."""
    items = []
    for dep in pack.get("packs") or []:
        if not isinstance(dep, dict) or not dep.get("pack"):
            continue
        name, rng = str(dep["pack"]), str(dep.get("version") or "")
        label = f"{_e(name)} <span class=muted>{_e(rng)}</span>".rstrip()
        if available.get(name):
            items.append(f"<a href='../../{quote(name)}/{quote(available[name][-1])}/index.html'>{label}</a>")
        else:
            items.append(f"{label} <span class=muted>(not on this site)</span>")
    return ("<p>Depends on: " + ", ".join(items) + ".</p>") if items else ""


def _version_dir_files(folder: Path, dest: Path, latest: bool) -> dict:
    """Copy what the page links to. Returns the facts the page and the index need."""
    evidence = folder / "evidence"
    dest.mkdir(parents=True, exist_ok=True)
    facts = {"graph": False, "screens": 0, "evidence": evidence.is_dir(), "raw": []}
    for name in ("pack.json",):
        if (folder / name).is_file():
            shutil.copy2(folder / name, dest / name)
            facts["raw"].append(name)
    for name in ("evidence.json", "probe-plan.json", "exposure-matrix.json", "test-verdict.json", npdev_pack_evidence.APP_RUN_FILE):
        if (evidence / name).is_file():
            shutil.copy2(evidence / name, dest / name)
            facts["raw"].append(name)
    graph = evidence / "model-map" / npdev_pack_evidence.GRAPH_FILE
    if graph.is_file():
        shutil.copy2(graph, dest / npdev_pack_evidence.GRAPH_FILE)
        facts["graph"] = True
        facts["raw"].append(npdev_pack_evidence.GRAPH_FILE)
    if (evidence / "populate").is_dir():
        shutil.copytree(evidence / "populate", dest / "populate", dirs_exist_ok=True)
    if latest and (evidence / "screens").is_dir():
        shutil.copytree(evidence / "screens", dest / "screens", dirs_exist_ok=True)
        facts["screens"] = sum(1 for p in (dest / "screens").iterdir() if p.suffix.lower() == ".png")
    return facts


def _write_version(pack_id: str, version: str, versions: list[str], index: int, folder: Path, site: Path,
                   available: dict[str, list[str]] | None = None) -> dict:
    latest = index == len(versions) - 1
    dest = site / "p" / pack_id / version
    facts = _version_dir_files(folder, dest, latest)
    pack = _load(folder / "pack.json") or {}
    previous = next((v for v in reversed(versions[:index]) if (site / "p" / pack_id / v / npdev_pack_evidence.GRAPH_FILE).is_file()), None)

    rows = _seed_rows(pack)
    demo_dir = folder / "demo"
    demo_files = []
    demo_extra = 0
    if demo_dir.is_dir():
        for name in DEMO_FILES:
            if (demo_dir / name).is_file():
                (dest / "demo").mkdir(exist_ok=True)
                shutil.copy2(demo_dir / name, dest / "demo" / name)
                demo_files.append(name)
        demo_extra = sum(1 for p in demo_dir.rglob("*") if p.is_file()) - len(demo_files)
    seeds_file = bool(rows or demo_files)
    if seeds_file:
        (dest / "seeds.json").write_text(json.dumps({"declared": rows, "demo": demo_files}, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        facts["raw"].append("seeds.json")

    nav = ["<p class=muted><a href='../../../index.html'>All packs</a> · versions: "]
    nav.append(" · ".join(f"<b>{_e(v)}</b>" if v == version else f"<a href='../{quote(v)}/index.html'>{_e(v)}</a>" for v in versions))
    nav.append("</p>")
    nav.append(_depends_html(pack, available or {}))
    if facts["graph"]:
        map_links = [f"<a href=\"{_e(_viewer_href('../../../', pack_id, version, None))}\">Open the model map</a>"]
        if previous:
            map_links.append(f"<a href=\"{_e(_viewer_href('../../../', pack_id, version, previous))}\">what changed since {_e(previous)}</a>")
        map_html = ("<p>" + " · ".join(map_links) + ": this pack's concepts, references, lifecycles and processes, drawn from its own "
                    "definition (the pack under test is in focus, its dependencies are grey). The comparison lists what a consumer of the "
                    "older version would break on, and suggests the version increment.</p>")
    else:
        map_html = "<p class=muted>This version has no model map: it declares no concepts, or its map was never drawn.</p>"
    last = versions[-1]
    screens_note = (f"Screenshots are kept for the latest version only: <a href='../{quote(last)}/index.html'>{_e(last)}</a>."
                    if not latest else None)
    raw = "<h2>Raw files</h2><ul>" + "".join(f"<li><a href='{_e(n)}'>{_e(n)}</a></li>" for n in facts["raw"]) + "</ul>"
    seeds = _seeds_section(rows, demo_files, demo_extra, seeds_file)

    ev = _load(dest / "evidence.json") or {}
    verdict = _load(dest / "test-verdict.json")
    plan = _load(dest / "probe-plan.json")
    summary = ev.get("summary")
    if not (facts["evidence"] and isinstance(verdict, dict) and isinstance(plan, list) and isinstance(summary, dict)):
        page = (f"<!doctype html><html lang=en><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>"
                f"<title>{_e(pack_id)}@{_e(version)}</title><style>{_CSS}</style><main><h1>{_e(pack_id)}@{_e(version)}</h1>{''.join(nav)}"
                f"<p class=muted>No evidence was staged for this version.</p>{map_html}{seeds}{raw}</main></html>\n")
    else:
        shots = []
        if latest:
            manifest = _load(dest / "screens" / "manifest.json") or []
            shots = [row for row in manifest if isinstance(row, dict) and "file" in row]
        demo = _load(dest / "populate" / "summary.json")
        page = npdev_pack_evidence.render(
            pack_id, version, str(ev.get("run", "")), str(pack.get("description", "")), verdict, plan, _load(dest / "exposure-matrix.json"),
            shots, [], summary, demo if isinstance(demo, dict) else None, False,
            map_html=map_html, screens_note=screens_note, header_html="".join(nav), extra_html=seeds, raw_html=raw)
    (dest / "index.html").write_text(page, encoding="utf-8", newline="\n")
    return {"version": version, "graph": facts["graph"], "screens": facts["screens"], "previous": previous,
            "line": (summary or {}).get("line", ""), "rung": (summary or {}).get("rung", ""), "concepts": len(pack.get("concepts") or []),
            "description": str(pack.get("description", "")), "category": str(pack.get("category", ""))}


def _index_html(rows: list[dict]) -> str:
    body = []
    for row in rows:
        last = row["versions"][-1]
        text = " ".join([row["id"], last["category"], last["description"], last["line"]]).lower()
        links = " ".join(f"<a href='p/{quote(row['id'])}/{quote(v['version'])}/index.html'>{_e(v['version'])}</a>" for v in row["versions"])
        desc = last["description"].strip().replace("\n", " ")
        desc = desc if len(desc) <= DESCRIPTION_CHARS else desc[:DESCRIPTION_CHARS - 1].rstrip() + "…"
        map_cell = (f"<a href=\"{_e(_viewer_href('', row['id'], last['version'], last['previous']))}\">map</a>"
                    if last["graph"] else "<span class=muted>none</span>")
        body.append(f"<tr data-find=\"{_e(text)}\"><td><a href='p/{quote(row['id'])}/{quote(last['version'])}/index.html'><b>{_e(row['id'])}</b></a>"
                    f"<div class=muted>{_e(desc)}</div></td><td class=versions>{links}</td>"
                    f"<td class=num>{last['concepts']}</td><td>{map_cell}</td><td class=num>{last['screens']}</td>"
                    f"<td>{_e(last['rung'])}<div class=muted>{_e(last['line'])}</div></td></tr>")
    return ("<!doctype html><html lang=en><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>"
            "<title>NPDev packs</title><link rel=stylesheet href='assets/site.css'><main><h1>NPDev packs</h1>"
            f"<p class=muted>{len(rows)} packs. Each version has its model map, its evidence, its seeds and (the latest) its screenshots. "
            "<span id=shown></span> shown.</p><input id=q type=search placeholder='Filter: a name, an area, a word from the description' "
            "aria-label='Filter packs'><table><thead><tr><th>pack</th><th>versions</th><th>concepts</th><th>map</th><th>screens</th>"
            "<th>proved</th></tr></thead><tbody>" + "".join(body) + f"</tbody></table></main><script src='assets/filter.js'></script></html>\n")


def build(packs_dir: Path, out: Path, assets_from: Path, only: list[str] | None = None) -> dict:
    """Build the site folder from <workshop>/npr-staging/packs. Raises SiteError for anything that must stop the build.
    `only`: build just these pack ids (every staged version of each, so the comparison with the previous version stays); the
    privacy scan then covers exactly those packs. An id that is not staged is a refusal, never a silently smaller site."""
    packs_dir = Path(packs_dir)
    only = list(dict.fromkeys(only)) if only else None
    if only is not None:
        known = {pack_id for pack_id, _, _ in npdev_pack_scrub.staged_versions(packs_dir)}
        unknown = [pack_id for pack_id in only if pack_id not in known]
        if unknown:
            raise SiteError(f"not staged: {', '.join(unknown)} (staged: {len(known)} pack(s); `npdev pack workshop status` lists them)")
    staged = npdev_pack_scrub.staged_versions(packs_dir, only=only)
    if not staged:
        raise SiteError(f"nothing staged in {packs_dir}; `npdev pack workshop promote` stages a pack")
    scan = npdev_pack_scrub.scan_staging(packs_dir, only=only)
    if scan["findings"]:
        raise SiteError("the staged packs hold something private, so no site was built:\n"
                        + npdev_pack_scrub.format_report(scan, limit=10) + "\nfix it (`npdev pack workshop scan --fix` rewrites paths)")
    resources = assets_resources(assets_from)
    scripts = resources / npdev_model_map.SCRIPT_DIR
    page = (resources / npdev_model_map.PAGE).read_text(encoding="utf-8")
    if not scripts.is_dir() or "NPDevGraphSource" not in (scripts / "model-map.js").read_text(encoding="utf-8"):
        raise SiteError(f"{resources} was generated before the viewer hooks existed (no NPDevGraphSource in model-map.js); "
                        f"generate an app again with a current NPDev and name that one")
    viewer = viewer_html(page)
    missing = [name for name in ELK_NOTICES if not (ELK_VENDOR / name).is_file()]
    if missing:
        raise SiteError(f"the site ships elk.bundled.js, and its licence notice is not where it should be: {ELK_VENDOR} "
                        f"has no {', '.join(missing)}")

    _prepare_out(out)
    out = Path(out)
    shutil.copytree(scripts, out / "assets")
    for name, published in ELK_NOTICES.items():
        shutil.copy2(ELK_VENDOR / name, out / "assets" / published)
    shutil.copy2(ASSET_SOURCE / "graph-from-url.js", out / "assets" / "graph-from-url.js")
    (out / "assets" / "site.css").write_text(_CSS.strip() + "\n", encoding="utf-8", newline="\n")
    (out / "assets" / "filter.js").write_text(_FILTER_JS.strip() + "\n", encoding="utf-8", newline="\n")
    (out / "viewer.html").write_text(viewer, encoding="utf-8", newline="\n")

    by_pack: dict[str, list] = {}
    for pack_id, version, folder in staged:
        by_pack.setdefault(pack_id, []).append((version, folder))
    available = {pack_id: [v for v, _ in items] for pack_id, items in by_pack.items()}
    rows = []
    for pack_id in sorted(by_pack):
        versions = [v for v, _ in by_pack[pack_id]]
        infos = [_write_version(pack_id, version, versions, i, folder, out, available) for i, (version, folder) in enumerate(by_pack[pack_id])]
        rows.append({"id": pack_id, "versions": infos})
    (out / "index.html").write_text(_index_html(rows), encoding="utf-8", newline="\n")

    files = [p for p in out.rglob("*") if p.is_file()]
    return {"out": str(out), "packs": len(rows), "versions": len(staged),
            "sharesPacked": (scripts / npdev_model_map.PACKED_LOADER).is_file(),   # False: the viewer's Share as page writes the plain 1.9 MB page
            "graphs": sum(1 for r in rows for v in r["versions"] if v["graph"]),
            "screens": sum(v["screens"] for r in rows for v in r["versions"]),
            "files": len(files), "bytes": sum(p.stat().st_size for p in files)}
