"""REG-354: what CODE a browser AI may add to an app -- one machine setting, four answers.

`relay.codeFromBrowserAi` (a per-machine setting, never part of an app or a pack):

  never             every piece of code in an answer is quarantined: not accepted, not written, the person is told why.
  pages             JavaScript pages (web/*.js|mjs) and html/svg/css that carry a script are accepted.
  java              only Java: a class bound to a flow (extensions/*.java), plus capabilities and conversion hooks (which the relay
                    sends back, see NOT_WRITTEN_YET). No page script. Rung 4: the class runs in a sandboxed worker, never in the app's JVM.
  all               pages and Java.

When NOTHING is set the machine default decides (`default_mode`, rung 4 / D-R4-9): `all` on a Linux machine where a REAL probe has just
proved that bubblewrap isolates (the same probe the app runs, `PluginBwrapSandbox.probeBinary`), `never` on every other machine --
Windows, macOS, a Linux without bubblewrap or with user namespaces restricted, or a probe that could not run. The owner chose `all`
(2026-12-10), which supersedes D-R4-10 (page scripts stay out of the default): the probe proves the Java worker is contained, NOT a page
script, which runs in the visitor's browser; a page script is still described in words and still needs its two explicit confirmations.

Where the setting is read from, first match wins: the environment variable NPDEV_RELAY_CODE_MODE, then
`<NPDev home>/settings.json` {"relay": {"codeFromBrowserAi": "<mode>"}}. A value that is SET but is a typo, and a settings file that
exists but cannot be read, are `never`: a setting that cannot be read can only ever make the relay stricter. Only "nothing set at all"
(no variable, no file or no such key) falls back to the machine default.

Accepting is never silent. For every accepted file the answer's preview carries a REQUIRED confirmation (`code:<path>`, and for
a web file a second one, `code-public:<path>`, because a file under web/ is served to anyone who has its address), apply refuses
without them, the code is described in words (what it reads, sends, runs) before anyone confirms, and an accepted file is recorded in
`browser-ai-code.json` beside the model with where it came from and its sha256, so it can be listed and removed (`remove_code`).
The scan describes; it never judges: a scan cannot prove code safe, and the text says so.

Java capabilities and conversion hooks are accepted by the RELAY in mode `all`, but nothing writes them into an app yet: the
generator reads such code only through its hash-pinned extension manifest and the model's references (REG-355). Until then an
answer carrying them is sent back with that sentence instead of being half applied.
"""
from __future__ import annotations

import fnmatch
import functools
import hashlib
import json
import os
import re
import subprocess
import sys
from pathlib import Path

MODES = ("never", "pages", "java", "all")
DEFAULT = "never"            # the floor: what an unknown or unreadable setting means, and the default off Linux
MACHINE_DEFAULT_PROVEN = "all"   # the default on a machine whose sandbox the probe proved (owner 2026-12-10; supersedes D-R4-10)
ENV_VAR = "NPDEV_RELAY_CODE_MODE"
SETTING = ("relay", "codeFromBrowserAi")
PROVENANCE_FILE = "browser-ai-code.json"
PROVENANCE_SCHEMA = "npdev-browser-ai-code.v1"

WEB_KINDS = ("js-page", "page-script")        # served to anyone who has the address
KINDS = ("js-page", "page-script", "java-extension", "java-capability", "conversion-hook")
JAVA_KINDS = ("java-extension", "java-capability", "conversion-hook")
# REG-355 wrote the first Java kind: a class bound to a flow (npdev_relay_extensions). A capability or a conversion hook is a
# different platform seam with no hash-pinned manifest of its own yet, so the relay still sends those back.
NOT_WRITTEN_YET = ("java-capability", "conversion-hook")

_POLICY_PATH = Path(__file__).resolve().parent / "relay-ingest-policy.json"


def _scan_policy() -> dict:
    return json.loads(_POLICY_PATH.read_text(encoding="utf-8"))["codeScan"]


# --------------------------------------------------------------------------- the setting

def npdev_home() -> Path:
    """The same rule as npdev_db_server.npdev_home, the Monitor and the Manager's state::home (NPDEV_MANAGER_HOME wins)."""
    override = os.environ.get("NPDEV_MANAGER_HOME")
    if override and override.strip():
        return Path(override).expanduser()
    if os.name == "nt" and os.environ.get("LOCALAPPDATA"):
        return Path(os.environ["LOCALAPPDATA"]) / "NPDev"
    return Path.home() / ".local" / "share" / "npdev"


def settings_path() -> Path:
    return npdev_home() / "settings.json"


def _read_settings() -> dict:
    try:
        data = json.loads(settings_path().read_text(encoding="utf-8-sig"))
    except (OSError, ValueError):
        return {}
    return data if isinstance(data, dict) else {}


def _file_setting():
    """(state, value): `unset` (no file, or no such key -- the machine default decides), `unreadable` (the file exists but cannot be
    read, parsed or is not an object -- stricter: never), or `set` with the raw value of the key."""
    try:
        data = json.loads(settings_path().read_text(encoding="utf-8-sig"))
    except FileNotFoundError:
        return "unset", None
    except (OSError, ValueError):
        return "unreadable", None
    if not isinstance(data, dict):
        return "unreadable", None
    node = data
    for key in SETTING:
        node = node.get(key) if isinstance(node, dict) else None
    return ("unset", None) if node is None else ("set", node)


def code_mode() -> str:
    """never | pages | java | all. The environment variable wins over the file. A value that is set but unknown, and a settings file
    that cannot be read, are `never`; only nothing-set-at-all falls back to the machine default (`default_mode`)."""
    env = (os.environ.get(ENV_VAR) or "").strip().lower()
    if env:
        return env if env in MODES else DEFAULT
    state, node = _file_setting()
    if state == "unreadable":
        return DEFAULT
    if state == "unset":
        return default_mode()
    value = str(node).strip().lower()
    return value if value in MODES else DEFAULT


def where_set() -> str:
    """Which source decided the mode: env | file | default | unreadable (for `npdev ai relay code-mode`)."""
    if (os.environ.get(ENV_VAR) or "").strip():
        return "env"
    state, _ = _file_setting()
    return {"set": "file", "unset": "default"}.get(state, state)


def set_code_mode(mode: str) -> Path:
    """Write the setting into settings.json, keeping every other key. ValueError for a mode that does not exist."""
    mode = (mode or "").strip().lower()
    if mode not in MODES:
        raise ValueError(f"the code setting is one of {', '.join(MODES)} - not {mode!r}")
    path = settings_path()
    data = _read_settings()
    section = data.get(SETTING[0])
    if not isinstance(section, dict):
        section = {}
    section[SETTING[1]] = mode
    data[SETTING[0]] = section
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(json.dumps(data, indent=2) + chr(10), encoding="utf-8")
    os.replace(tmp, path)
    return path


# --------------------------------------------------------------------------- the machine default (rung 4 / D-R4-9)

# Twin of PluginBwrapSandbox (NPDevRuntimeHost: PROBE_SCRIPT, wrap, locateBinary; twin-pair rule relay-bwrap-probe-twin). The relay
# asks the SAME question the app asks at boot, inside the same bubblewrap arguments: is the root read-only, is /home absent, is the
# only network interface loopback? It never trusts an exit code alone to mean "isolated": only a probe that RAN and said yes counts.
_PROBE_SCRIPT = ("touch /npdev-sandbox-probe 2>/dev/null && exit 11; "
                 "[ ! -e /home ] || exit 12; "
                 "[ \"$(wc -l < /proc/net/dev)\" -le 3 ] || exit 13; "
                 "exit 0")
_SYSTEM_DIRECTORIES = ("/usr", "/bin", "/sbin", "/lib", "/lib32", "/lib64", "/libx32")
_SYSTEM_FILES = ("/etc/ld.so.cache", "/etc/localtime")
_PROBE_TIMEOUT_SECONDS = 10


def _bwrap_binary() -> str | None:
    candidates = [os.path.join(d, "bwrap") for d in (os.environ.get("PATH") or "").split(os.pathsep) if d.strip()]
    candidates += ["/usr/bin/bwrap", "/bin/bwrap"]
    for candidate in candidates:
        if os.path.isfile(candidate) and os.access(candidate, os.X_OK):
            return os.path.abspath(candidate)
    return None


def _probe_argv(binary: str) -> list[str]:
    argv = [binary, "--unshare-user", "--unshare-ipc", "--unshare-pid", "--unshare-net", "--unshare-uts",
            "--die-with-parent", "--new-session", "--cap-drop", "ALL", "--dev", "/dev", "--proc", "/proc"]
    for directory in _SYSTEM_DIRECTORIES:
        if os.path.islink(directory):
            argv += ["--symlink", os.readlink(directory), directory]
        elif os.path.isdir(directory):
            argv += ["--ro-bind", directory, directory]
    for file in _SYSTEM_FILES:
        argv += ["--ro-bind-try", file, file]
    argv += ["--ro-bind-try", "/sys/fs/cgroup", "/sys/fs/cgroup", "--remount-ro", "/", "--chdir", "/", "--",
             "/bin/sh", "-c", _PROBE_SCRIPT]
    return argv


@functools.lru_cache(maxsize=1)
def sandbox_probe() -> tuple[bool, str]:
    """(proven, why): did bubblewrap isolate for real on THIS machine, just now? Linux only; run once per process.
    why is one of: proven | not-linux | no-bubblewrap | probe-timeout | probe-could-not-run | probe-failed-exit-<n>.
    Nothing here is a bypass: there is no switch that makes it say yes."""
    if not sys.platform.startswith("linux"):
        return False, "not-linux"
    binary = _bwrap_binary()
    if binary is None:
        return False, "no-bubblewrap"
    try:
        done = subprocess.run(_probe_argv(binary), capture_output=True, text=True, errors="replace", timeout=_PROBE_TIMEOUT_SECONDS,
                              stdin=subprocess.DEVNULL)
    except subprocess.TimeoutExpired:
        return False, "probe-timeout"
    except (OSError, ValueError):
        return False, "probe-could-not-run"
    return (True, "proven") if done.returncode == 0 else (False, f"probe-failed-exit-{done.returncode}")


def default_mode() -> str:
    """What this machine does when NOTHING is set: `all` where the probe proved the sandbox, `never` everywhere else (including a
    probe that could not run or timed out). The owner chose `all` on 2026-12-10, superseding D-R4-10."""
    return MACHINE_DEFAULT_PROVEN if sandbox_probe()[0] else DEFAULT


_WHY = {
    "not-linux": ("this computer is not Linux", "este computador não é Linux"),
    "no-bubblewrap": ("bubblewrap is not installed", "o bubblewrap não está instalado"),
    "probe-timeout": ("the isolation check timed out", "a verificação de isolamento demorou demais"),
    "probe-could-not-run": ("the isolation check could not run", "a verificação de isolamento não pôde rodar"),
}


def why_text(why: str, portuguese: bool = False) -> str:
    en, pt = _WHY.get(why, ("the isolation check did not pass", "a verificação de isolamento não passou"))
    return pt if portuguese else en


# --------------------------------------------------------------------------- what kind of code a path is

def kind_of(path: str, reason: str | None = None) -> str | None:
    """The code kind of a quarantined file: by its path glob, else `page-script` for a page whose text carries a script."""
    for glob, kind in _scan_policy()["kinds"].items():
        if fnmatch.fnmatchcase(path, glob):
            return kind
    if reason and reason.endswith("-has-script"):
        return "page-script"
    return None


def accepts(mode: str, kind: str | None) -> bool:
    if kind not in KINDS:
        return False
    if mode == "all":
        return True
    if mode == "java":
        return kind in JAVA_KINDS
    return mode == "pages" and kind in WEB_KINDS


def scan(text: str, kind: str) -> list[dict]:
    """What the code DOES, as [{id, en, pt}]: only the things that appear. Never a verdict."""
    language = "java" if kind in JAVA_KINDS else "js"
    found = []
    for rule in _scan_policy()["scan"][language]:
        if re.search(rule["regex"], text or "", re.I if language == "js" and rule["id"] == "sign-in-key" else 0):
            found.append({"id": rule["id"], "en": rule["en"], "pt": rule["pt"]})
    return found


def confirmations(path: str, kind: str) -> list[str]:
    """The confirmation codes apply requires before this file is written: `code:<kind>:<tag>` and, for a web file, `code-public:<kind>:<tag>`.
    The tag is a short hash of the path, not the path: the Manager only passes codes made of letters, digits and `_ - : . >`, and an AI
    may name a file anything."""
    tag = hashlib.sha256(path.encode("utf-8")).hexdigest()[:12]
    codes = [f"code:{kind}:{tag}"]
    if kind in WEB_KINDS:
        codes.append(f"code-public:{kind}:{tag}")
    return codes


def warning_lines(path: str, kind: str, found: list[dict], portuguese: bool) -> list[dict]:
    """The preview warnings for one accepted file: each is a REQUIRED tick (needsConfirmation) in the Manager."""
    what = ", ".join(item["pt" if portuguese else "en"] for item in found)
    kind_en = {"js-page": "JavaScript page", "page-script": "page with a script", "java-extension": "Java class for a flow",
               "java-capability": "Java capability", "conversion-hook": "conversion hook"}[kind]
    kind_pt = {"js-page": "página JavaScript", "page-script": "página com script", "java-extension": "classe Java de um fluxo",
               "java-capability": "capacidade em Java", "conversion-hook": "gancho de conversão"}[kind]
    lines = []
    ask = confirmations(path, kind)
    if portuguese:
        doing = f" Ela {what}." if what else " O que ela faz não foi reconhecido pela verificação."
        if kind == "java-extension":
            doing += (" Ela roda em um processo separado do app, com limite de tempo, e só altera dados pelo contexto que o app oferece;"
                      " ao gerar o app a plataforma ainda a confere com a sua própria política de código e pode recusá-la.")
            proven, why = sandbox_probe()
            if not proven:
                doing += (f" Atenção: esta máquina não comprovou um isolamento de rede e de arquivos para esse processo ({why_text(why, True)});"
                          " use só em apps de teste.")
        lines.append({"code": ask[0], "needsConfirmation": True, "params": {"family": "CODE", "path": path, "kind": kind},
                      "text": (f"A IA escreveu código: {path} ({kind_pt}).{doing} Nenhuma verificação prova que um código é seguro: "
                               f"só aceite se você confia nele. Marque para aceitar este arquivo.")})
        if kind in WEB_KINDS:
            lines.append({"code": ask[1], "needsConfirmation": True,
                          "params": {"family": "CODE", "path": path, "kind": kind},
                          "text": (f"{path} fica acessível a qualquer pessoa que tenha o endereço, sem entrar no app. "
                                   f"Marque para confirmar que isso é aceitável.")})
    else:
        doing = f" It {what}." if what else " What it does was not recognised by the check."
        if kind == "java-extension":
            doing += (" It runs in a process separate from the app, with a time limit, and changes data only through the context the app"
                      " offers; when the app is generated the platform checks it again against its own code policy and may refuse it.")
            proven, why = sandbox_probe()
            if not proven:
                doing += (f" Warning: this machine has not proven a network and file isolation for that process ({why_text(why)});"
                          " use it only in test apps.")
        lines.append({"code": ask[0], "needsConfirmation": True, "params": {"family": "CODE", "path": path, "kind": kind},
                      "text": (f"The AI wrote code: {path} ({kind_en}).{doing} No check can prove code safe: accept it only if you "
                               f"trust it. Tick to accept this file.")})
        if kind in WEB_KINDS:
            lines.append({"code": ask[1], "needsConfirmation": True,
                          "params": {"family": "CODE", "path": path, "kind": kind},
                          "text": (f"{path} is served to anyone who has its address, without signing in to the app. "
                                   f"Tick to confirm that is acceptable.")})
    return lines


_BRIEFING_PAGES_HALF = (
    "This computer accepts code. If a request truly needs behaviour that data cannot express, you may send a JavaScript "
    "page (web/<name>.js, or a web page with a script); keep it small and plain and explain in one sentence what it does. "
    "The person must confirm each file before it is added. ")
_BRIEFING_JAVA_HALF = (
    "Server-side logic that a flow's steps cannot express may be "
    "sent as ONE Java class, extensions/<Name>.java, declared exactly as "
    "`public final class <Name> { public Map<String, Object> execute(NPDevProcedureContext ctx) { ... } }` (the context "
    "offers tenantId(), actorId() and saveMany(concept, records); import only java.util.List, Map, Set, Optional, UUID, java.math.BigDecimal and java.time.Instant - no other import, no static or wildcard import, no threads, files, network, reflection or System calls), with a flow in model.json that "
    "names it: {\"untrustedExtensionEntrypoint\": \"extensions/<Name>.java\"} in the flow's metadata and one placeholder "
    "step. The app must declare a role (the class is bound to it). Do not send other Java (capabilities/*) or "
    "conversion hooks: they cannot be added to an app from here.")


def briefing(mode: str) -> str:
    """The sentence a phase-f4 prompt adds when code is accepted on this machine (nothing for `never`: prompts stay byte-identical)."""
    if mode == "pages":
        return ("This computer accepts JavaScript pages. If a request truly needs behaviour a page cannot have without code, you may "
                "send it as web/<name>.js (or a web page with a script), keep it small and plain, and explain in one sentence what it "
                "does. The person must confirm each file before it is added.")
    if mode == "java":
        return ("This computer accepts Java for flows, not JavaScript pages: do not send web/*.js or a page with a script. "
                "The person must confirm each file before it is added. " + _BRIEFING_JAVA_HALF)
    if mode == "all":
        return _BRIEFING_PAGES_HALF + _BRIEFING_JAVA_HALF
    return ""


# --------------------------------------------------------------------------- the record of accepted code

def _sha(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def read_provenance(app_dir) -> list[dict]:
    try:
        data = json.loads((Path(app_dir) / PROVENANCE_FILE).read_text(encoding="utf-8-sig"))
    except (OSError, ValueError):
        return []
    items = data.get("files") if isinstance(data, dict) else None
    return [i for i in items if isinstance(i, dict)] if isinstance(items, list) else []


def provenance_text(app_dir, accepted: list[dict], session_code: str, accepted_at: str) -> str:
    """The new text of browser-ai-code.json: what was already recorded plus this answer's accepted files (a path accepted
    again replaces its old entry). `accepted` is [{path, kind, content, patterns}]."""
    entries = {e.get("path"): e for e in read_provenance(app_dir)}
    for item in accepted:
        entries[item["path"]] = {"path": item["path"], "kind": item["kind"], "origin": "browser-ai", "conversation": session_code,
                                 "acceptedAt": accepted_at, "sha256": _sha(item["content"]),
                                 "scan": [p["id"] for p in item.get("patterns") or []]}
    doc = {"schema": PROVENANCE_SCHEMA, "note": "Code a browser AI wrote and the owner accepted. Remove it with: npdev ai relay remove-code.",
           "files": [entries[k] for k in sorted(entries, key=str)]}
    return json.dumps(doc, indent=2) + chr(10)


def remove_code(app_dir, paths: list[str] | None = None) -> dict:
    """Delete the accepted code files (all of them, or the named ones) and their records. Returns {removed, missing, kept}."""
    root = Path(app_dir)
    entries = read_provenance(root)
    wanted = {p.replace(chr(92), "/") for p in paths} if paths else None
    removed, missing, kept = [], [], []
    java: dict = {}
    for entry in entries:
        rel = str(entry.get("path") or "")
        if wanted is not None and rel not in wanted:
            kept.append(entry)
            continue
        target = (root / rel).resolve()
        try:
            target.relative_to(root.resolve())
        except ValueError:
            kept.append(entry)       # a recorded path that leaves the app is never followed
            continue
        if target.is_file():
            target.unlink()
            removed.append(rel)
        else:
            missing.append(rel)
        if entry.get("kind") == "java-extension":   # REG-355: a class leaves with its manifest entry, or generation fails closed
            import npdev_relay_extensions as extensions_mod

            java[rel] = extensions_mod.forget(root, rel)
    if wanted is not None:
        unknown = sorted(wanted - {str(e.get("path")) for e in entries})
        missing += unknown
    record = root / PROVENANCE_FILE
    if kept:
        record.write_text(json.dumps({"schema": PROVENANCE_SCHEMA, "files": kept}, indent=2) + chr(10), encoding="utf-8")
    elif record.is_file():
        record.unlink()
    out = {"removed": removed, "missing": missing, "kept": [str(e.get("path")) for e in kept]}
    if java:   # per class: manifest removed|absent|none, and the files whose flows still name it (the model is the author's)
        out["javaExtensions"] = java
    return out
