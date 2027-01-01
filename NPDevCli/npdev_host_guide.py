"""Step-by-step hosting guides (`npdev host guide`, and the Manager's Share screen).

The guides are DATA: `scripts/policy/hosting-guides.json`, every text in English and Portuguese. This
module only finds a guide, fills in the placeholders (`{app}`, `{exportDir}`, `{port}`) and renders it as
terminal text or as one self-contained HTML page. It decides nothing about hosting: whether a target is
free, needs a card or sleeps is in `hosting-targets.json` and stays there.

A target with no hand-written guide gets a generic one built from that file, marked `not-proven`, so a
person is never told "there is no guide" and never led to believe NPDev ran something it did not.
"""

from __future__ import annotations

import html
import json
import locale
import os
import re
import tempfile
import textwrap
from pathlib import Path
from typing import Any

import npdev_host

LANGS = ("en", "pt")
GUIDES_SCHEMA = "npdev-hosting-guides.v1"
PLACEHOLDERS = ("app", "exportDir", "port")
_PLACEHOLDER_RE = re.compile(r"\{(" + "|".join(PLACEHOLDERS) + r")\}")


def guides_path() -> Path:
    return npdev_host._repo_root() / "scripts" / "policy" / "hosting-guides.json"


def load_guides() -> dict:
    path = guides_path()
    if not path.is_file():
        return {"schemaVersion": GUIDES_SCHEMA, "guides": [], "commonNote": {}}
    return json.loads(path.read_bytes().decode("utf-8"))


# ---------------------------------------------------------------------------------------------
# language, context, placeholders
# ---------------------------------------------------------------------------------------------

def pick_language(requested: str | None = None) -> str:
    """`--lang`, else NPDEV_LANG, else the machine's language, else English."""
    if requested in LANGS:
        return requested
    chosen = os.environ.get("NPDEV_LANG", "").strip().lower()
    if chosen:  # an explicit choice decides: "en" must win on a Portuguese machine
        return "pt" if chosen.startswith("pt") else "en"
    candidates = [os.environ.get("LC_ALL"), os.environ.get("LANG")]
    try:
        candidates.append(locale.getlocale()[0])
    except (ValueError, TypeError):
        pass
    for value in candidates:
        if value and value.lower().startswith("pt"):
            return "pt"
    return "en"


def guide_context(app_dir: Path | None) -> dict:
    """What the placeholders stand for. Without an app they stay visible as `<app-folder>` so a
    person reading the guide before generating anything sees what to replace."""
    if app_dir is None:
        return {"app": "<app-folder>", "exportDir": "<app-folder>-deploy", "port": "<app-port>"}
    app_dir = Path(app_dir)
    port: Any = "<app-port>"
    plan_path = app_dir / "_ops" / "resolved-db-plan.json"
    if plan_path.is_file():
        try:
            port = json.loads(plan_path.read_bytes().decode("utf-8")).get("serverPort") or port
        except (ValueError, OSError):
            pass
    return {"app": str(app_dir), "exportDir": str(app_dir) + "-deploy", "port": str(port)}


def fill(text: str, context: dict) -> str:
    return _PLACEHOLDER_RE.sub(lambda m: str(context[m.group(1)]), text)


def localized(value: Any, lang: str) -> str:
    """A `{en, pt}` object -> the text for `lang` (English when that language is missing)."""
    if isinstance(value, dict):
        return value.get(lang) or value.get("en") or ""
    return value or ""


# ---------------------------------------------------------------------------------------------
# finding a guide
# ---------------------------------------------------------------------------------------------

def _t(en: str, pt: str) -> dict:
    return {"en": en, "pt": pt}


def generic_guide(target: dict) -> dict:
    """A guide for a target nobody wrote one for, made only of what hosting-targets.json says."""
    tid = target["id"]
    label = target.get("label") or tid
    rung = int(target.get("rung") or 0)
    verification = target.get("verification") or {}
    checked = verification.get("checkedAt")
    needs_card = target.get("needsCard")
    if needs_card is True:
        card = _t("Signing up asks for a card. NPDev does not type card data for you: you decide.",
                  "O cadastro pede cartão. O NPDev não digita dados de cartão por você: a decisão é sua.")
    elif needs_card is False:
        card = _t("No card needed, according to the provider's own pages (read " + str(checked) + "). If a screen "
                  "asks for one anyway, stop there.",
                  "Sem cartão, segundo as páginas do próprio provedor (lidas em " + str(checked) + "). Se uma tela "
                  "pedir mesmo assim, pare ali.")
    else:
        card = _t("Whether this needs a card is not confirmed. If a screen asks for a card or shows an amount "
                  "to pay, stop there.",
                  "Não está confirmado se isto pede cartão. Se uma tela pedir cartão ou mostrar um valor a pagar, "
                  "pare ali.")

    steps: list[dict] = []
    sources = [s for s in (verification.get("sources") or []) if isinstance(s, str) and s.startswith("https://")]
    if sources:
        steps.append({
            "id": "read",
            "title": _t("Read the provider's own pages first", "Ler primeiro as páginas do próprio provedor"),
            "body": _t("These are the pages NPDev read for this target. Prices, limits and sign-up screens change; "
                       "the provider's pages win over this guide.",
                       "Estas são as páginas que o NPDev leu para este destino. Preços, limites e telas de cadastro "
                       "mudam; as páginas do provedor valem mais que este guia."),
            "links": [{"label": _t(s.split("/")[2], s.split("/")[2]), "url": s} for s in sources],
        })

    plan_cmd = f"npdev host plan --app \"{{app}}\" --rung {rung} --yes"
    if rung >= 3:
        plan_cmd = f"npdev host plan --app \"{{app}}\" --rung {rung} --target {tid} --yes"
    elif rung == 1 and tid != "cloudflared":
        plan_cmd += f" --provider {tid}"
    steps.append({
        "id": "plan",
        "title": _t("Choose this target for the app", "Escolher este destino para o app"),
        "body": _t("The engine is fixed when the app is generated; the command refuses, writing nothing, if "
                   "this target needs another one.",
                   "O motor é fixado quando o app é gerado; o comando recusa, sem gravar nada, se este destino "
                   "precisar de outro."),
        "commands": [plan_cmd],
    })

    if rung >= 4:
        steps.append({
            "id": "deploy",
            "title": _t("Send the app to the server", "Enviar o app para o servidor"),
            "body": _t("Needs a server with Docker and Compose v2 and key-based SSH login. Run it with --dry-run "
                       "first: it prints what would be sent and touches nothing. The section \"First time on an "
                       "Oracle Cloud Always Free VM\" in docs/HOSTING.md (in the NPDev folder) walks through the "
                       "account and the VM.",
                       "Precisa de um servidor com Docker e Compose v2 e login SSH por chave. Rode antes com "
                       "--dry-run: ele imprime o que seria enviado e não toca em nada. A seção \"First time on an "
                       "Oracle Cloud Always Free VM\" do docs/HOSTING.md (na pasta do NPDev) explica a conta e a "
                       "VM."),
            "commands": ["npdev host deploy --app \"{app}\" --ssh <user>@<server> --dry-run",
                         "npdev host deploy --app \"{app}\" --ssh <user>@<server>"],
        })
    elif rung == 3:
        steps.append({
            "id": "deploy",
            "title": _t("Make the files the host builds from", "Criar os arquivos de que o host constrói"),
            "body": _t("`host deploy` writes the host's manifest; `host export` writes a clean folder to turn "
                       "into the Git repository the host connects to. Nothing secret is written. Creating the "
                       "account and connecting the repository happen on the provider's site: NPDev has no "
                       "recorded run of those screens for this target. The manifest names every value the host "
                       "needs; one of them, NPDEV_AUTH_MFA_SECRET_KEY, encrypts two-step sign-in secrets. Make it "
                       "ONCE (`openssl rand -base64 32`, or `python -c \"import base64,secrets;"
                       "print(base64.b64encode(secrets.token_bytes(32)).decode())\"`) and paste the same value "
                       "every time: a new key cannot read what the old one encrypted.",
                       "`host deploy` grava o manifesto do host; `host export` grava uma pasta limpa para virar o "
                       "repositório Git ao qual o host se conecta. Nada secreto é gravado. Criar a conta e "
                       "conectar o repositório acontece no site do provedor: o NPDev não tem execução registrada "
                       "dessas telas para este destino. O manifesto nomeia cada valor de que o host precisa; um "
                       "deles, NPDEV_AUTH_MFA_SECRET_KEY, criptografa os segredos do login em duas etapas. Gere "
                       "UMA vez só (`openssl rand -base64 32`, ou `python -c \"import base64,secrets;"
                       "print(base64.b64encode(secrets.token_bytes(32)).decode())\"`) e cole sempre o mesmo "
                       "valor: uma chave nova não consegue ler o que a antiga criptografou."),
            "commands": ["npdev host deploy --app \"{app}\"", "npdev host export --app \"{app}\" --out \"{exportDir}\""],
        })
    else:
        # A tunnel ends https before the app: without the setting, the `dev` profile refuses every save (REG-407).
        steps.append({
            "id": "start",
            "title": _t("Start the app so visitors can save", "Iniciar o app para os visitantes conseguirem salvar"),
            "body": _t("Stop it if it is running, then start it with this setting, in the same PowerShell window. Without "
                       "it the pages open but saving answers \"Invalid CORS request\".",
                       "Pare o app se ele estiver rodando e inicie com este ajuste, na mesma janela do PowerShell. Sem "
                       "ele as páginas abrem, mas salvar responde \"Invalid CORS request\"."),
            "commands": ["& \"{app}\\_ops\\Stop-App.ps1\"", "$env:SERVER_FORWARD_HEADERS_STRATEGY = \"framework\"",
                         "& \"{app}\\_ops\\Start-App.ps1\""],
        })
        share = "npdev host share --app \"{app}\"" + (f" --provider {tid}" if rung == 1 and tid != "cloudflared" else "")
        steps.append({
            "id": "share",
            "title": _t("Open the way in", "Abrir o caminho de entrada"),
            "body": _t("`host share` checks the app first and says what blocks it. `host down` closes it again.",
                       "`host share` confere o app antes e diz o que o bloqueia. `host down` fecha de novo."),
            "commands": [share, "npdev host down --app \"{app}\""],
        })

    steps.append({
        "id": "check",
        "title": _t("Check it from the outside", "Conferir de fora"),
        "body": _t("Run it against the address the provider gave you. A free host that sleeps cannot be woken by "
                   "the check: open the address in a browser first.",
                   "Rode contra o endereço que o provedor deu. Um host grátis que dorme não é acordado pela "
                   "conferência: abra antes o endereço num navegador."),
        "commands": ["npdev host check --app \"{app}\" --target https://<address>"],
    })

    return {
        "id": "generic-" + tid,
        "kind": "generic",
        "generic": True,
        "targets": [tid],
        "status": {
            "level": "not-proven",
            "date": None,
            "note": _t("NPDev has not run these steps on the real provider and does not describe the provider's own "
                       "account screens. Only the NPDev commands are listed here.",
                       "O NPDev não executou estes passos no provedor de verdade e não descreve as telas de conta "
                       "do próprio provedor. Aqui só estão os comandos do NPDev."),
        },
        "title": _t("Put the app online on " + label, "Colocar o app no ar em " + label),
        "summary": _t("NPDev's commands for " + label + ", and where to read the provider's own pages. This guide "
                      "does not describe the provider's screens.",
                      "Os comandos do NPDev para " + label + ", e onde ler as páginas do próprio provedor. Este "
                      "guia não descreve as telas do provedor."),
        "card": card,
        "steps": steps,
    }


def all_guides(doc: dict | None = None, targets: list[dict] | None = None) -> list[dict]:
    """The hand-written guides, then a generic one for every target that has none."""
    doc = doc if doc is not None else load_guides()
    targets = targets if targets is not None else npdev_host.load_targets().get("targets", [])
    guides = list(doc.get("guides", []))
    covered = {t for g in guides for t in g.get("targets", [])}
    for target in targets:
        if target["id"] not in covered:
            guides.append(generic_guide(target))
    return guides


def find_guide(key: str, doc: dict | None = None, targets: list[dict] | None = None) -> dict | None:
    """By guide id (`cloudflare-named`) or by target id (`render-neon`, `ngrok`...)."""
    guides = all_guides(doc, targets)
    for guide in guides:
        if guide["id"] == key:
            return guide
    for guide in guides:
        if key in guide.get("targets", []):
            return guide
    return None


def target_key_from_definition(definition: dict | None) -> str | None:
    """Which target an app's host.definition.json chose: the provider at rung 1, the shared ingress at
    rung 2, the named target from rung 3. Rung 0 (private) has nothing to put online."""
    if not definition:
        return None
    rung = definition.get("rung")
    if rung == 1:
        return (definition.get("reachableBy") or {}).get("provider") or "cloudflared"
    if rung == 2:
        return "shared-ingress"
    if isinstance(rung, int) and rung >= 3:
        return definition.get("target")
    return None


# ---------------------------------------------------------------------------------------------
# resolving one guide into one language
# ---------------------------------------------------------------------------------------------

def resolve_guide(guide: dict, lang: str, context: dict, doc: dict | None = None) -> dict:
    doc = doc if doc is not None else load_guides()

    def text(value: Any) -> str:
        return fill(localized(value, lang), context)

    steps = []
    for number, step in enumerate(guide.get("steps", []), start=1):
        steps.append({
            "n": number,
            "id": step.get("id"),
            "title": text(step.get("title")),
            "body": text(step.get("body")),
            "commands": [fill(c, context) for c in step.get("commands", [])],
            "snippets": [fill(c, context) for c in step.get("snippets", [])],
            "links": [{"label": text(l.get("label")), "url": l["url"]} for l in step.get("links", [])],
            "fields": [{"name": f["name"], "value": text(f.get("value"))} for f in step.get("fields", [])],
            "warn": text(step.get("warn")) if step.get("warn") else "",
        })
    status = guide.get("status") or {}
    return {
        "id": guide["id"],
        "kind": guide.get("kind"),
        "targets": list(guide.get("targets", [])),
        "lang": lang,
        "title": text(guide.get("title")),
        "summary": text(guide.get("summary")),
        "card": text(guide.get("card")),
        "status": {"level": status.get("level"), "date": status.get("date"), "note": text(status.get("note"))},
        "commonNote": text((doc or {}).get("commonNote")),
        "steps": steps,
        "limits": [text(item) for item in guide.get("limits", [])],
        "troubleshooting": [{"problem": text(i.get("problem")), "fix": text(i.get("fix"))}
                            for i in guide.get("troubleshooting", [])],
    }


_STATUS_WORDS = {
    "en": {"proven": "Proven by NPDev on the real provider", "docs-checked": "Provider's documentation read",
           "not-proven": "Not run by NPDev"},
    "pt": {"proven": "Provado pelo NPDev no provedor de verdade", "docs-checked": "Documentação do provedor lida",
           "not-proven": "Não executado pelo NPDev"},
}
_UI = {
    "en": {"steps": "Steps", "limits": "Limits you should know", "trouble": "If something goes wrong",
           "values": "Values to type", "copy": "Copy", "copied": "Copied", "done": "Done", "guide": "Guide",
           "card": "About a card", "language": "Language", "step": "Step", "of": "of", "date": "on"},
    "pt": {"steps": "Passos", "limits": "Limites que você deve conhecer", "trouble": "Se algo der errado",
           "values": "Valores a digitar", "copy": "Copiar", "copied": "Copiado", "done": "Feito", "guide": "Guia",
           "card": "Sobre cartão", "language": "Idioma", "step": "Passo", "of": "de", "date": "em"},
}


def status_line(resolved: dict) -> str:
    lang = resolved["lang"]
    level = resolved["status"]["level"]
    word = _STATUS_WORDS[lang].get(level, level or "")
    date = resolved["status"].get("date")
    return f"{word}" + (f" ({_UI[lang]['date']} {date})" if date else "")


# ---------------------------------------------------------------------------------------------
# terminal text
# ---------------------------------------------------------------------------------------------

def render_text(resolved: dict, width: int = 92) -> str:
    lang = resolved["lang"]
    ui = _UI[lang]
    out: list[str] = []

    def para(text: str, indent: str = "") -> None:
        for line in text.split("\n"):
            out.extend(textwrap.wrap(line, width=width, initial_indent=indent, subsequent_indent=indent) or [""])

    out.append(resolved["title"])
    out.append("=" * min(len(resolved["title"]), width))
    out.append(status_line(resolved))
    if resolved["status"]["note"]:
        para(resolved["status"]["note"])
    out.append("")
    para(resolved["summary"])
    out.append("")
    out.append(f"{ui['card']}:")
    para(resolved["card"], "  ")
    if resolved["commonNote"]:
        out.append("")
        para(resolved["commonNote"])
    total = len(resolved["steps"])
    for step in resolved["steps"]:
        out.append("")
        out.append(f"{ui['step']} {step['n']} {ui['of']} {total} - {step['title']}")
        para(step["body"], "  ")
        for link in step["links"]:
            out.append(f"  -> {link['label']}: {link['url']}")
        if step["fields"]:
            out.append(f"  {ui['values']}:")
            for f in step["fields"]:
                out.append(f"    {f['name']} = {f['value']}")
        for snippet in step["snippets"]:
            out.append("")
            out.extend("    " + line for line in snippet.split("\n"))
            out.append("")
        for command in step["commands"]:
            for i, line in enumerate(command.split("\n")):
                out.append(("  $ " if i == 0 else "    ") + line)
        if step["warn"]:
            para("! " + step["warn"], "  ")
    if resolved["limits"]:
        out.append("")
        out.append(f"{ui['limits']}:")
        for item in resolved["limits"]:
            para("- " + item, "  ")
    if resolved["troubleshooting"]:
        out.append("")
        out.append(f"{ui['trouble']}:")
        for item in resolved["troubleshooting"]:
            para("- " + item["problem"], "  ")
            para(item["fix"], "    ")
    return "\n".join(out) + "\n"


# ---------------------------------------------------------------------------------------------
# one self-contained HTML page (both languages, a switch, copy buttons)
# ---------------------------------------------------------------------------------------------

_E = html.escape

_CSS = """
:root{color-scheme:light dark;--bg:#fff;--fg:#1c2530;--muted:#5b6672;--line:#d5dbe2;--accent:#0b5fff;--warn:#8a4b00;--warnbg:#fff4e0;--cardbg:#eef4ff;--code:#f3f5f7}
@media (prefers-color-scheme:dark){:root{--bg:#14181d;--fg:#e6eaee;--muted:#9aa5b1;--line:#2c343d;--accent:#7fb0ff;--warn:#ffcf8a;--warnbg:#2e2412;--cardbg:#16233a;--code:#1d242c}}
body{margin:0;background:var(--bg);color:var(--fg);font:16px/1.55 system-ui,-apple-system,Segoe UI,sans-serif}
main{max-width:50rem;margin:0 auto;padding:1.5rem 1.25rem 4rem}
h1{font-size:1.5rem;margin:.2rem 0 .4rem}h2{font-size:1.1rem;margin:2rem 0 .6rem}
.top{display:flex;justify-content:space-between;align-items:center;gap:1rem;color:var(--muted);font-size:.9rem}
.badge{display:inline-block;border:1px solid var(--line);border-radius:999px;padding:.1rem .7rem;font-size:.85rem}
.card{background:var(--cardbg);border-radius:8px;padding:.7rem 1rem;margin:1rem 0}
.step{border:1px solid var(--line);border-radius:8px;padding:.9rem 1.1rem;margin:1rem 0}
.step h3{margin:0 0 .4rem;font-size:1.05rem}.step label{display:flex;gap:.6rem;align-items:flex-start;font-weight:600}
.step input[type=checkbox]{margin-top:.35rem;width:1.1rem;height:1.1rem}
.step p{margin:.4rem 0}
.cmd{position:relative;margin:.5rem 0}
pre{background:var(--code);border-radius:6px;padding:.6rem 4.5rem .6rem .8rem;overflow:auto;margin:0;font:13px/1.45 ui-monospace,Consolas,monospace;white-space:pre-wrap;word-break:break-all}
button{font:inherit;cursor:pointer;border:1px solid var(--line);background:var(--bg);color:var(--fg);border-radius:6px;padding:.2rem .7rem}
.cmd button{position:absolute;top:.35rem;right:.4rem;font-size:.8rem}
.warn{background:var(--warnbg);color:var(--warn);border-radius:6px;padding:.5rem .8rem;margin:.6rem 0}
.fields{width:100%;border-collapse:collapse;margin:.5rem 0;font-size:.92rem}.fields td{border-top:1px solid var(--line);padding:.35rem .5rem;vertical-align:top}
.fields td:first-child{font:13px ui-monospace,Consolas,monospace;white-space:nowrap}
a{color:var(--accent)}ul{padding-left:1.2rem}
[hidden]{display:none!important}
"""

_JS = """
(function(){
  var lang = document.documentElement.dataset.lang;
  function apply(l){
    document.documentElement.lang = l;
    document.querySelectorAll('[data-pane]').forEach(function(p){ p.hidden = p.dataset.pane !== l; });
    document.querySelectorAll('[data-switch]').forEach(function(b){ b.setAttribute('aria-pressed', String(b.dataset.switch === l)); });
  }
  apply(lang);
  document.querySelectorAll('[data-switch]').forEach(function(b){ b.addEventListener('click', function(){ apply(b.dataset.switch); }); });
  document.addEventListener('click', function(ev){
    var b = ev.target.closest('[data-copy]'); if(!b) return;
    var text = b.parentNode.querySelector('pre').textContent;
    var done = function(){ var old = b.textContent; b.textContent = b.dataset.copied; setTimeout(function(){ b.textContent = old; }, 1200); };
    if (navigator.clipboard && navigator.clipboard.writeText) { navigator.clipboard.writeText(text).then(done, function(){}); }
    else { var t = document.createElement('textarea'); t.value = text; document.body.appendChild(t); t.select(); try{ document.execCommand('copy'); done(); }catch(e){} document.body.removeChild(t); }
  });
})();
"""


def _html_pane(resolved: dict) -> str:
    lang = resolved["lang"]
    ui = _UI[lang]
    parts: list[str] = [f'<section data-pane="{lang}" lang="{lang}">']
    parts.append(f"<h1>{_E(resolved['title'])}</h1>")
    parts.append(f'<p><span class="badge">{_E(status_line(resolved))}</span></p>')
    if resolved["status"]["note"]:
        parts.append(f'<p class="muted">{_E(resolved["status"]["note"])}</p>')
    parts.append(f"<p>{_E(resolved['summary'])}</p>")
    parts.append(f'<div class="card"><strong>{_E(ui["card"])}.</strong> {_E(resolved["card"])}</div>')
    if resolved["commonNote"]:
        parts.append(f"<p>{_E(resolved['commonNote'])}</p>")
    parts.append(f"<h2>{_E(ui['steps'])}</h2>")
    total = len(resolved["steps"])
    for step in resolved["steps"]:
        parts.append('<div class="step">')
        parts.append(f'<label><input type="checkbox" aria-label="{_E(ui["done"])}"> '
                     f'<span>{_E(ui["step"])} {step["n"]} {_E(ui["of"])} {total} &mdash; {_E(step["title"])}</span></label>')
        if step["body"]:
            parts.append(f"<p>{_E(step['body'])}</p>")
        for link in step["links"]:
            parts.append(f'<p><a href="{_E(link["url"], quote=True)}" target="_blank" rel="noopener noreferrer">'
                         f'{_E(link["label"])} &#8599;</a></p>')
        if step["fields"]:
            parts.append(f"<p>{_E(ui['values'])}:</p><table class=\"fields\">")
            for f in step["fields"]:
                parts.append(f"<tr><td>{_E(f['name'])}</td><td>{_E(f['value'])}</td></tr>")
            parts.append("</table>")
        for command in step["snippets"] + step["commands"]:
            parts.append(f'<div class="cmd"><pre>{_E(command)}</pre>'
                         f'<button type="button" data-copy data-copied="{_E(ui["copied"], quote=True)}">{_E(ui["copy"])}</button></div>')
        if step["warn"]:
            parts.append(f'<div class="warn">{_E(step["warn"])}</div>')
        parts.append("</div>")
    if resolved["limits"]:
        parts.append(f"<h2>{_E(ui['limits'])}</h2><ul>" + "".join(f"<li>{_E(i)}</li>" for i in resolved["limits"]) + "</ul>")
    if resolved["troubleshooting"]:
        parts.append(f"<h2>{_E(ui['trouble'])}</h2><ul>" + "".join(
            f"<li><strong>{_E(i['problem'])}</strong><br>{_E(i['fix'])}</li>" for i in resolved["troubleshooting"]) + "</ul>")
    parts.append("</section>")
    return "\n".join(parts)


def render_html(guide: dict, context: dict, lang: str, doc: dict | None = None) -> str:
    """Both languages in one file, a switch between them, the chosen one showing first."""
    panes = [resolve_guide(guide, code, context, doc) for code in LANGS]
    title = next(p["title"] for p in panes if p["lang"] == lang)
    switch = "".join(
        f'<button type="button" data-switch="{code}" aria-pressed="false">{code.upper()}</button> ' for code in LANGS)
    return (
        "<!DOCTYPE html>\n"
        f'<html lang="{lang}" data-lang="{lang}"><head><meta charset="utf-8">'
        '<meta name="viewport" content="width=device-width, initial-scale=1">'
        "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; "
        "script-src 'unsafe-inline'\">"
        f"<title>{_E(title)}</title><style>{_CSS}</style></head><body><main>"
        f'<div class="top"><span>NPDev &middot; {_E(_UI[lang]["guide"])}</span><span>{switch}</span></div>'
        + "\n".join(_html_pane(p) for p in panes)
        + f"</main><script>{_JS}</script></body></html>\n"
    )


def default_html_path(guide_id: str, app_dir: Path | None) -> Path:
    name = f"hosting-guide-{guide_id}.html"
    if app_dir is not None and (Path(app_dir) / "_ops").is_dir():
        return Path(app_dir) / "_ops" / name
    return Path(tempfile.gettempdir()) / "npdev" / name


# ---------------------------------------------------------------------------------------------
# validation (used by the tests; a guide that breaks these must not ship)
# ---------------------------------------------------------------------------------------------

_SECRET_SHAPES = (re.compile(r"npg_[A-Za-z0-9]{6,}"), re.compile(r"\b[0-9a-f]{40,}\b"),
                  re.compile(r"postgres(?:ql)?://[^\s:@/]+:[^\s@/]+@"))


def _texts_of(guide: dict):
    yield "title", guide.get("title")
    yield "summary", guide.get("summary")
    yield "card", guide.get("card")
    yield "status.note", (guide.get("status") or {}).get("note")
    for item in guide.get("limits", []):
        yield "limits", item
    for item in guide.get("troubleshooting", []):
        yield "troubleshooting.problem", item.get("problem")
        yield "troubleshooting.fix", item.get("fix")
    for step in guide.get("steps", []):
        yield f"step {step.get('id')}.title", step.get("title")
        yield f"step {step.get('id')}.body", step.get("body")
        if step.get("warn"):
            yield f"step {step.get('id')}.warn", step.get("warn")
        for link in step.get("links", []):
            yield f"step {step.get('id')}.link", link.get("label")
        for f in step.get("fields", []):
            yield f"step {step.get('id')}.field {f.get('name')}", f.get("value")


def validate_guides(doc: dict, target_ids: set[str]) -> list[str]:
    errors: list[str] = []
    if doc.get("schemaVersion") != GUIDES_SCHEMA:
        errors.append(f"schemaVersion must be {GUIDES_SCHEMA}")
    for lang in LANGS:
        if not ((doc.get("commonNote") or {}).get(lang) or "").strip():
            errors.append(f"commonNote lacks {lang}")
    seen: set[str] = set()
    for guide in doc.get("guides", []):
        gid = guide.get("id")
        if not gid or gid in seen:
            errors.append(f"guide id missing or repeated: {gid!r}")
        seen.add(gid)
        if (guide.get("status") or {}).get("level") not in ("proven", "docs-checked"):
            errors.append(f"{gid}: status.level must be proven or docs-checked (not-proven is for generic guides)")
        if not (guide.get("status") or {}).get("date"):
            errors.append(f"{gid}: status.date is required")
        for target in guide.get("targets", []):
            if target not in target_ids:
                errors.append(f"{gid}: unknown target {target!r}")
        step_ids: set[str] = set()
        for step in guide.get("steps", []):
            sid = step.get("id")
            if not sid or sid in step_ids:
                errors.append(f"{gid}: step id missing or repeated: {sid!r}")
            step_ids.add(sid)
            for link in step.get("links", []):
                if not str(link.get("url", "")).startswith("https://"):
                    errors.append(f"{gid}/{sid}: link is not https: {link.get('url')!r}")
            for command in step.get("commands", []) + step.get("snippets", []):
                if not isinstance(command, str) or not command.strip():
                    errors.append(f"{gid}/{sid}: empty command")
        for where, value in _texts_of(guide):
            if not isinstance(value, dict):
                errors.append(f"{gid}: {where} is not a {{en, pt}} object")
                continue
            for lang in LANGS:
                if not (value.get(lang) or "").strip():
                    errors.append(f"{gid}: {where} lacks {lang}")
            for lang in LANGS:
                for shape in _SECRET_SHAPES:
                    if shape.search(value.get(lang) or ""):
                        errors.append(f"{gid}: {where} ({lang}) looks like it holds a secret")
        for step in guide.get("steps", []):
            for command in step.get("commands", []) + step.get("snippets", []):
                for shape in _SECRET_SHAPES:
                    if shape.search(command):
                        errors.append(f"{gid}/{step.get('id')}: a command looks like it holds a secret")
                for unknown in re.findall(r"\{(\w+)\}", command):
                    if unknown not in PLACEHOLDERS:
                        errors.append(f"{gid}/{step.get('id')}: unknown placeholder {{{unknown}}}")
    return errors
