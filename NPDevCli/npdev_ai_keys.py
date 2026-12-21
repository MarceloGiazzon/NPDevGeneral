"""`npdev ai users import [FILE]` -- store many provider keys at once from one JSON file. Stdlib only.

The file (schema npdev-keys-import.v1) has one block per user, provider id -> key:

    {"schema": "npdev-keys-import.v1",
     "users": {"pack-builder": {"gemini": "AIza...", "groq": "gsk_..."},
               "seeder":       {"_store": "mockuper-env", "groq": "gsk_..."}}}

  * A user must already exist (`npdev ai users add`); a provider must be in the catalogue and take a key (one exception:
    the providers only Mockuper reads, MOCKUPER_ONLY, are accepted without being in the catalogue, in either store).
  * Where a key goes: the OS key store, exactly like `npdev ai users key` (the default), or, with "_store": "mockuper-env",
    a line of Mockuper's own `.env` -- the seeder's (master) keys. A user in the key store lends its keys, Mockuper-only ones
    included, to a seed account (`pack workshop seed --accounts`), which runs Mockuper under that user's own quota.
  * Empty values and placeholders (PASTE..., <...>) are skipped, so a template can be filled in little by little.
  * Everything is checked BEFORE anything is stored: one bad entry stores nothing. The same key text for two users of one
    provider is refused (a free quota belongs to an account; a key copied between users adds none).
  * Each stored key is read back. When every entry went in, the imported keys are blanked in the file (set to "" again)
    unless --no-wipe, so a plain-text copy does not stay around.
  * A key is never printed, logged or put in an error message.

`--template` writes an empty file for the users that exist (the profile `seed` goes to the Mockuper `.env`);
`--add-missing` adds to a file you already have the empty slots for providers and users that are new since; `--check`
validates and stores nothing. The default file is `keys-import.json` next to users.json, outside any repository.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shlex
import shutil
import sys
from pathlib import Path

SCHEMA = "npdev-keys-import.v1"
FILE_NAME = "keys-import.json"
STORE_VAULT, STORE_MOCKUPER = "vault", "mockuper-env"
SEED_PROFILE = "seed"   # the profile whose users keep their keys where Mockuper reads them
MOCKUPER_ENV_VARS = {   # provider id -> the variable Mockuper's providers.yaml reads (`api_key_env`)
    "gemini": "GEMINI_API_KEY", "groq": "GROQ_API_KEY", "nvidia": "NVIDIA_API_KEY",
    "openrouter": "OPENROUTER_API_KEY", "zai": "ZAI_API_KEY", "sambanova": "SAMBANOVA_API_KEY",
    "requesty": "REQUESTY_API_KEY", "gonka": "GONKA_API_KEY",
    "cohere": "COHERE_API_KEY",
    # paid at the provider: Mockuper calls them only after `mockuper paid enable` (its own confirmed opt-in).
    # Mistral is here since 2026-12-20 (no free API: HTTP 402 / code 2314); Inception left on 2026-12-21 (its API ends 2026-12-28).
    "cerebras": "CEREBRAS_API_KEY", "deepseek": "DEEPSEEK_API_KEY", "openai": "OPENAI_API_KEY", "anthropic": "ANTHROPIC_API_KEY",
    "mistral": "MISTRAL_API_KEY",
}
# Providers only Mockuper reads: not in NPDev's catalogue (so no vault key, no `npdev ai` preset), valid only in a
# "_store": "mockuper-env" block. id -> where to sign up. Add one here AND to MOCKUPER_ENV_VARS.
MOCKUPER_ONLY = {"sambanova": "https://cloud.sambanova.ai"}
# Providers NPDev dropped from its catalogue: an old import file may still carry their slot. An empty slot is skipped (so
# the file keeps working); a filled one is refused with the reason instead of "unknown provider". id -> why.
RETIRED = {"inception": "its API ends on 2026-12-28"}
PLACEHOLDER = re.compile(r"^(paste|your|change|replace|xxx+|todo|<|\.\.\.|\()", re.IGNORECASE)
UNSAFE_IN_ENV = re.compile(r"""[\s"'#=$`\\]""")
MIN_KEY_LENGTH = 8
ENV_PATH_VAR = "NPDEV_MOCKUPER_ENV"
MOCKUPER_CMD_VAR = "NPDEV_MOCKUPER_CMD"


class KeysImportError(Exception):
    """The file cannot be read or is not the expected shape. Never carries a key."""


# ---- where things are ---------------------------------------------------------------------------------------------------

def default_path() -> Path:
    import npdev_users

    return npdev_users.path().parent / FILE_NAME


def mockuper_env_path(environ=None, which=shutil.which, start: Path | None = None) -> Path | None:
    """Mockuper's `.env`: NPDEV_MOCKUPER_ENV, else the folder of the Mockuper project that NPDEV_MOCKUPER_CMD (or the
    `mockuper` on PATH) belongs to, else a Mockuper checkout next to this repository (the folders above it, one level down) --
    always found by its CONTENTS (pyproject.toml beside src/mockuper), never by a folder name."""
    environ = os.environ if environ is None else environ
    explicit = (environ.get(ENV_PATH_VAR) or "").strip()
    if explicit:
        return Path(explicit)
    command = (environ.get(MOCKUPER_CMD_VAR) or "").strip()
    parts = shlex.split(command, posix=False) if command else []
    first = parts[0].strip('"') if parts else (which("mockuper") or "")
    if first:
        for parent in Path(first).resolve().parents:
            if _is_mockuper_project(parent):
                return parent / ".env"
        return None
    for ancestor in (start or Path(__file__).resolve()).parents[:4]:   # a checkout beside this one: found by contents, never by name
        try:
            for child in sorted(ancestor.iterdir())[:300]:
                if child.is_dir() and _is_mockuper_project(child):
                    return child / ".env"
        except OSError:
            continue
    return None


def _is_mockuper_project(folder: Path) -> bool:
    return (folder / "pyproject.toml").is_file() and (folder / "src" / "mockuper").is_dir()


# ---- the file -----------------------------------------------------------------------------------------------------------

def load_spec(path: Path) -> dict:
    try:
        spec = json.loads(path.read_text(encoding="utf-8-sig"))
    except FileNotFoundError:
        raise KeysImportError(f"{path} does not exist (npdev ai users import --template writes an empty one)") from None
    except (OSError, ValueError) as exc:
        raise KeysImportError(f"{path} is not readable JSON: {exc}") from None
    if not isinstance(spec, dict) or spec.get("schema") != SCHEMA:
        raise KeysImportError(f"{path} is not an {SCHEMA} file (its \"schema\" must be \"{SCHEMA}\")")
    if not isinstance(spec.get("users"), dict) or not spec["users"]:
        raise KeysImportError("the file has no \"users\" block (user id -> {provider: key})")
    return spec


def _write_json(path: Path, data: dict) -> None:
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    os.replace(tmp, path)


# ---- checking -----------------------------------------------------------------------------------------------------------

def plan(spec: dict, users_document: dict, get_provider, env_path: Path | None) -> tuple[list[dict], list[str], int]:
    """(entries to store, errors, number of empty values skipped). Nothing is stored here."""
    entries: list[dict] = []
    errors: list[str] = []
    skipped = 0
    known = users_document.get("users") or {}
    for user, block in spec["users"].items():
        if not isinstance(block, dict):
            errors.append(f"{user}: must be an object {{provider: key}}")
            continue
        if user not in known:
            errors.append(f"{user}: no such user (create it first: npdev ai users add {user})")
            continue
        store = block.get("_store", STORE_VAULT)
        if store not in (STORE_VAULT, STORE_MOCKUPER):
            errors.append(f"{user}: _store must be \"{STORE_VAULT}\" or \"{STORE_MOCKUPER}\", not {store!r}")
            continue
        if store == STORE_MOCKUPER and env_path is None:
            errors.append(f"{user}: Mockuper's .env was not found (set {ENV_PATH_VAR}, or {MOCKUPER_CMD_VAR}, or put `mockuper` on PATH)")
            continue
        for provider, value in block.items():
            if provider.startswith("_"):
                if provider != "_store" and not provider.startswith(("_note", "_comment")):
                    errors.append(f"{user}: unknown setting {provider} (only _store, and _note*/_comment* texts)")
                continue
            where = f"{user}/{provider}"
            if provider in RETIRED:
                if value is None or (isinstance(value, str) and (not value.strip() or PLACEHOLDER.match(value.strip()))):
                    skipped += 1
                else:
                    errors.append(f"{where}: {provider} is retired ({RETIRED[provider]}); delete its line from the file")
                continue
            try:
                if provider in MOCKUPER_ONLY:
                    entry = {"keyEnvVar": MOCKUPER_ENV_VARS[provider]}   # not in the catalogue: only Mockuper reads it
                else:
                    entry = get_provider(provider)
            except Exception as exc:   # ProviderError: unknown provider (its message names the known ones)
                errors.append(f"{where}: {exc}")
                continue
            if not entry.get("keyEnvVar"):
                errors.append(f"{where}: {provider} needs no key")
                continue
            if store == STORE_MOCKUPER and provider not in MOCKUPER_ENV_VARS:
                errors.append(f"{where}: Mockuper has no {provider} provider, so a key there would never be read")
                continue
            if value is None or (isinstance(value, str) and (not value.strip() or PLACEHOLDER.match(value.strip()))):
                skipped += 1
                continue
            if not isinstance(value, str):
                errors.append(f"{where}: the key must be a string")
                continue
            key = value.strip()
            if len(key) < MIN_KEY_LENGTH or any(c.isspace() for c in key):
                errors.append(f"{where}: not a key (shorter than {MIN_KEY_LENGTH} characters, or it has spaces inside)")
                continue
            if store == STORE_MOCKUPER and UNSAFE_IN_ENV.search(key):
                errors.append(f"{where}: the key has a character a .env line cannot hold safely")
                continue
            entries.append({"user": user, "provider": provider, "key": key, "store": store})
    by_key: dict[tuple[str, str], list[str]] = {}
    for e in entries:
        by_key.setdefault((e["provider"], e["key"]), []).append(e["user"])
    for (provider, _), owners in by_key.items():
        if len(owners) > 1:
            errors.append(f"{provider}: the same key is given to {', '.join(owners)}; each user needs the key of its OWN account")
    return entries, errors, skipped


# ---- storing ------------------------------------------------------------------------------------------------------------

def update_env_file(path: Path, values: dict[str, str]) -> dict[str, bool]:
    """Put `VAR=value` lines into a .env file: replace a line of the same variable, else append. Other lines, comments and the
    file's line endings are kept. {variable: it already had a value}."""
    raw = path.read_bytes().decode("utf-8") if path.is_file() else ""
    newline = "\r\n" if "\r\n" in raw else "\n"
    lines = raw.replace("\r\n", "\n").split("\n")
    if lines and lines[-1] == "":
        lines.pop()
    had: dict[str, bool] = {}
    for var, key in values.items():
        pattern = re.compile(rf"^\s*(export\s+)?{re.escape(var)}\s*=(.*)$")
        at = next((i for i, line in enumerate(lines) if pattern.match(line)), None)
        if at is None:
            lines.append(f"{var}={key}")
            had[var] = False
        else:
            had[var] = bool(pattern.match(lines[at]).group(2).strip().strip("\"'"))
            lines[at] = f"{var}={key}"
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_bytes((newline.join(lines) + newline).encode("utf-8"))
    os.replace(tmp, path)
    return had


def store(entries: list[dict], vault, account_key_id, env_path: Path | None, skip_existing: bool) -> tuple[list[dict], list[dict], list[str]]:
    """(stored rows, kept rows, errors). A vault key is read back and compared; a failure names the entry, never the key."""
    stored: list[dict] = []
    kept: list[dict] = []
    errors: list[str] = []
    present = set(vault.ids())
    for e in (x for x in entries if x["store"] == STORE_VAULT):
        key_id = account_key_id(e["provider"], e["user"])
        row = {"user": e["user"], "provider": e["provider"], "store": STORE_VAULT, "replaced": key_id in present}
        if row["replaced"] and skip_existing:
            kept.append(row)
            continue
        try:
            vault.set(key_id, e["key"])
            if vault.get(key_id) != e["key"]:
                raise RuntimeError("the key read back from the store is not the one just stored")
        except Exception as exc:   # ProviderError / VaultUnavailable / a broken store: say which entry, never the key
            errors.append(f"{e['user']}/{e['provider']}: not stored ({type(exc).__name__}: {exc})")
            continue
        stored.append(row)
    env_entries = [x for x in entries if x["store"] == STORE_MOCKUPER]
    if env_entries and env_path is not None:
        _store_env(env_entries, env_path, skip_existing, stored, kept, errors)
    return stored, kept, errors


def _env_value(path: Path, var: str) -> str:
    """The value a .env file gives `var` ("" when the file or the line is missing)."""
    if not path.is_file():
        return ""
    m = re.search(rf"(?m)^\s*(?:export\s+)?{re.escape(var)}\s*=(.*)$", path.read_text(encoding="utf-8"))
    return m.group(1).strip().strip("\"'") if m else ""


def _store_env(entries: list[dict], path: Path, skip_existing: bool, stored: list[dict], kept: list[dict], errors: list[str]) -> None:
    """The entries of the Mockuper store: one .env write for all of them. Mockuper has ONE key per provider (the seeder's)."""
    values: dict[str, str] = {}
    rows: list[dict] = []
    for e in entries:
        var = MOCKUPER_ENV_VARS[e["provider"]]
        row = {"user": e["user"], "provider": e["provider"], "store": STORE_MOCKUPER, "replaced": bool(_env_value(path, var))}
        if row["replaced"] and skip_existing:
            kept.append(row)
        else:
            values[var] = e["key"]
            rows.append(row)
    if not values:
        return
    try:
        update_env_file(path, values)
    except OSError as exc:
        errors.append(f"Mockuper .env: not written ({type(exc).__name__})")
        return
    stored.extend(rows)


def blank_file(path: Path, imported: list[dict]) -> None:
    """Set every imported key to "" in the file, keeping its structure and notes."""
    data = json.loads(path.read_text(encoding="utf-8-sig"))
    for e in imported:
        block = data["users"].get(e["user"])
        if isinstance(block, dict) and e["provider"] in block:
            block[e["provider"]] = ""
    _write_json(path, data)


# ---- the template -------------------------------------------------------------------------------------------------------

def build_template(users_document: dict, catalogue: list[dict]) -> dict:
    """An empty import file for the users that exist: free providers first, then paid; the seed profile's users get only the
    providers Mockuper can read and the Mockuper store."""
    order = {"free": 0, "paid": 1}
    providers = sorted((p for p in catalogue if p.get("keyEnvVar")), key=lambda p: (order.get(p.get("kind"), 2), p["id"]))
    users = {}
    signup = {p["id"]: p.get("signupUrl") for p in providers}
    for name, entry in sorted((users_document.get("users") or {}).items()):
        if entry.get("profile") == SEED_PROFILE:
            slots = {p["id"]: "" for p in providers if p["id"] in MOCKUPER_ENV_VARS}
            slots.update({pid: "" for pid in MOCKUPER_ONLY if pid not in slots})
            users[name] = {"_store": STORE_MOCKUPER, **slots}
            for pid, url in MOCKUPER_ONLY.items():
                signup.setdefault(pid, url)
        else:
            users[name] = {p["id"]: "" for p in providers}
    return {"schema": SCHEMA,
            "_readme": ["Fill in the keys, save, then run: npdev ai users import",
                        "One key per user and provider, from THAT user's own account (a copied key adds no quota).",
                        "Leave a value as \"\" to skip it. Imported keys are blanked in this file afterwards.",
                        "\"_store\": \"mockuper-env\" writes the key to Mockuper's .env instead of the NPDev key store."],
            "_signup": signup,
            "users": users}


def add_missing_slots(path: Path, template: dict) -> list[str]:
    """Add to an existing file the slots a fresh template has and it lacks (a provider added to the catalogue since, a new
    user) and return their names. Nothing already in the file changes: no key, no note, no `_store`."""
    data = json.loads(path.read_text(encoding="utf-8-sig"))
    users_block = data.setdefault("users", {})
    added: list[str] = []
    for name, block in template["users"].items():
        mine = users_block.setdefault(name, {})
        for slot, value in block.items():
            if slot not in mine:
                mine[slot] = value
                added.append(f"{name}/{slot}")
    signup = data.setdefault("_signup", {})
    for provider, url in template["_signup"].items():
        signup.setdefault(provider, url)
    if added:
        _write_json(path, data)
    return added


# ---- the command --------------------------------------------------------------------------------------------------------

def add_arguments(users_sub) -> None:
    """Register `ai users import` on the `users` sub-parsers (dest="ai_action", the caller's)."""
    p = users_sub.add_parser("import", help="Store many provider keys at once from one JSON file (npdev ai users import "
                                            "--template writes an empty one for your users).")
    p.add_argument("file", nargs="?", help=f"The JSON file (default: {FILE_NAME} next to users.json).")
    p.add_argument("--check", action="store_true", help="Validate only: store nothing, change no file.")
    p.add_argument("--template", action="store_true", help="Write an empty file for the users that exist and stop.")
    p.add_argument("--add-missing", action="store_true",
                   help="Add to the existing file the slots for providers and users that are new, changing nothing already in it.")
    p.add_argument("--no-wipe", action="store_true", help="Leave the keys in the file afterwards (default: blank them).")
    p.add_argument("--skip-existing", action="store_true", help="Keep a key already stored for that user and provider.")
    p.add_argument("--mockuper-env", help="Mockuper's .env (default: found from NPDEV_MOCKUPER_CMD or PATH).")
    p.add_argument("--json", action="store_true", help="Answer with JSON (the Manager reads this).")


def _emit(args, payload: dict, text: str) -> int:
    print(json.dumps(payload, indent=2) if getattr(args, "json", False) else text)
    return 0 if payload.get("ok") else 2


def _format(report: dict) -> str:
    lines = []
    for row in report["stored"]:
        lines.append(f"{'replaced' if row['replaced'] else 'stored':<9}{row['user']:<16}{row['provider']:<12}({row['store']})")
    for row in report["kept"]:
        lines.append(f"{'kept':<9}{row['user']:<16}{row['provider']:<12}({row['store']}, already there)")
    lines += [f"error    {e}" for e in report["errors"]]
    head = "check only: nothing was stored" if report["check"] else f"stored {len(report['stored'])} key(s)"
    lines.append(f"{head}; {report['skipped']} empty value(s) skipped; {len(report['errors'])} error(s)"
                 + ("; the imported keys were blanked in the file" if report["wiped"] else ""))
    return "\n".join(lines)


def run(args) -> int:
    import npdev_providers as prov
    import npdev_users as users

    try:
        document = users.read()
        catalogue = prov.load_catalogue()
        if args.add_missing:
            target = Path(args.file) if args.file else default_path()
            if not document.get("users"):
                raise KeysImportError("there is no user yet (npdev ai users add <id>)")
            load_spec(target)   # the same checks as an import: it exists, it is JSON, it is this schema
            added = add_missing_slots(target, build_template(document, catalogue))
            return _emit(args, {"ok": True, "added": added, "file": str(target)},
                         f"added {len(added)} empty slot(s) to {target}" + (": " + ", ".join(added) if added else " (nothing was missing)"))
        if args.template:
            target = Path(args.file) if args.file else default_path()
            if target.exists():
                raise KeysImportError(f"{target} already exists: fill it in, or move it away first")
            if not document.get("users"):
                raise KeysImportError("there is no user yet (npdev ai users add <id>)")
            target.parent.mkdir(parents=True, exist_ok=True)
            _write_json(target, build_template(document, catalogue))
            return _emit(args, {"ok": True, "template": str(target)}, f"wrote an empty key file for {len(document['users'])} user(s): {target}\n"
                         "fill it in, then: npdev ai users import")
        path = Path(args.file) if args.file else default_path()
        env_path = Path(args.mockuper_env) if args.mockuper_env else mockuper_env_path()
        spec = load_spec(path)
        entries, errors, skipped = plan(spec, document, lambda pid: prov.get_provider(pid, catalogue), env_path)
        report = {"ok": not errors, "check": bool(args.check), "file": str(path), "stored": [], "kept": [], "skipped": skipped,
                  "errors": errors, "wiped": False}
        if errors or args.check:
            return _emit(args, report, _format(report))
        stored, kept, store_errors = store(entries, prov.Vault(), prov.account_key_id, env_path, bool(args.skip_existing))
        report.update(stored=stored, kept=kept, errors=store_errors, ok=not store_errors)
        if not store_errors and not args.no_wipe and stored:
            blank_file(path, [{"user": r["user"], "provider": r["provider"]} for r in stored])
            report["wiped"] = True
        return _emit(args, report, _format(report))
    except (KeysImportError, users.UserError, prov.ProviderError) as exc:
        if getattr(args, "json", False):
            return _emit(args, {"ok": False, "errors": [str(exc)]}, "")
        print(f"error: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":   # `python npdev_ai_keys.py ...` without the umbrella CLI
    parser = argparse.ArgumentParser(prog="npdev ai users import")
    sub = parser.add_subparsers(dest="ai_action", required=True)
    add_arguments(sub)
    sys.exit(run(parser.parse_args()))
