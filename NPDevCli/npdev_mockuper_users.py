"""`npdev ai users export-mockuper [FILE] [--apply]` -- hand NPDev's users and their keys to Mockuper. Stdlib only.

Mockuper keeps its own users (`users.yaml`) and their keys (`.env.d/<user>.env`) and never reads NPDev's files. This command
writes the one file Mockuper imports (`mockuper users import`, schema mockuper-users-import.v1):

  * every NPDev user, with its profile and e-mail (a label);
  * for each, the keys of the providers Mockuper reads (npdev_ai_keys.MOCKUPER_ENV_VARS), under Mockuper's variable names:
    from the OS key store (`<provider>:<user>`) for a normal user, from Mockuper's own `.env` for a user of the profile
    `seed` (the master account keeps its keys there);
  * `profiles.<p>.active` for a profile with exactly one user. The machine-wide `active` is NOT exported: it would change
    which account every Mockuper run without `--user` pays with.

The file holds keys in plain text, so it is written next to users.json (outside any repository) and refused if it already
exists. `--apply` runs `mockuper users import` on it right away; Mockuper checks everything before writing and blanks the
keys it stored in the file. A key is never printed, logged or put in an error message.
"""
from __future__ import annotations

import json
import os
import re
import shlex
import subprocess
import sys
from pathlib import Path

SCHEMA = "mockuper-users-import.v1"
FILE_NAME = "mockuper-users-import.json"
MOCKUPER_NAME = re.compile(r"[a-z0-9][a-z0-9-]{0,31}")   # Mockuper's rule for user and profile names (files and folders)


class ExportError(Exception):
    """The export cannot be made. Never carries a key."""


def default_path() -> Path:
    import npdev_users

    return npdev_users.path().parent / FILE_NAME


def _check_name(kind: str, name: str) -> None:
    if name == "default" or not MOCKUPER_NAME.fullmatch(name):
        raise ExportError(f"{kind} '{name}' cannot be a Mockuper {kind} (Mockuper needs [a-z0-9][a-z0-9-]{{0,31}}, "
                          "not 'default'); rename it in NPDev first")


def build(users_document: dict, vault_get, env_value) -> tuple[dict, dict[str, list[str]]]:
    """(the import document, user -> the Mockuper variables it carries). `vault_get(key id)` and `env_value(var)` give a key
    or "" / None; neither is ever printed."""
    import npdev_ai_keys as keys
    import npdev_providers as prov

    users = users_document.get("users") or {}
    if not users:
        raise ExportError("there is no NPDev user yet (npdev ai users add <id>)")
    out_users: dict[str, dict] = {}
    carried: dict[str, list[str]] = {}
    for name, entry in sorted(users.items()):
        _check_name("user", name)
        profile = entry.get("profile")
        if profile:
            _check_name("profile", profile)
        master = profile == keys.SEED_PROFILE
        values: dict[str, str] = {}
        for provider, var in keys.MOCKUPER_ENV_VARS.items():
            try:
                value = env_value(var) if master else vault_get(prov.account_key_id(provider, name))
            except Exception as exc:   # a store this machine cannot open: name the entry, never the key
                raise ExportError(f"{name}/{provider}: the key cannot be read ({type(exc).__name__})") from None
            if value:
                values[var] = value
        out_users[name] = {"profile": profile, "email": entry.get("email"), "keys": values}
        carried[name] = sorted(values)
    by_profile: dict[str, list[str]] = {}
    for name, block in out_users.items():
        if block["profile"]:
            by_profile.setdefault(block["profile"], []).append(name)
    document = {
        "schema": SCHEMA,
        "_readme": ["Written by `npdev ai users export-mockuper`. It holds keys in plain text: import it, then it is blanked.",
                    "Import from the Mockuper folder: mockuper users import <this file>"],
        "profiles": {p: {"active": names[0]} for p, names in sorted(by_profile.items()) if len(names) == 1},
        "users": out_users,
    }
    return document, carried


def write_new(path: Path, document: dict) -> None:
    """Create the file; refuse one that exists (it may still hold keys from an earlier export)."""
    path.parent.mkdir(parents=True, exist_ok=True)
    try:
        with open(path, "x", encoding="utf-8") as handle:
            handle.write(json.dumps(document, indent=2, ensure_ascii=False) + "\n")
    except FileExistsError:
        raise ExportError(f"{path} already exists: import or delete it first (it may still hold keys)") from None
    if os.name == "posix":
        path.chmod(0o600)


def mockuper_command(environ=None) -> tuple[list[str], Path]:
    """(the `mockuper` argv, the Mockuper project folder to run it in), from NPDEV_MOCKUPER_CMD / PATH / a checkout beside."""
    import shutil

    import npdev_ai_keys as keys

    environ = os.environ if environ is None else environ
    env_file = keys.mockuper_env_path(environ)
    if env_file is None:
        raise ExportError(f"Mockuper was not found (set {keys.MOCKUPER_CMD_VAR} or {keys.ENV_PATH_VAR})")
    command = (environ.get(keys.MOCKUPER_CMD_VAR) or "").strip()
    argv = [p.strip('"') for p in shlex.split(command, posix=False)] if command else []
    if not argv:
        local = env_file.parent / ".venv" / ("Scripts/mockuper.exe" if os.name == "nt" else "bin/mockuper")
        found = str(local) if local.is_file() else shutil.which("mockuper")
        if not found:
            raise ExportError(f"the mockuper command was not found (set {keys.MOCKUPER_CMD_VAR})")
        argv = [found]
    return argv, env_file.parent


def add_arguments(users_sub) -> None:
    p = users_sub.add_parser("export-mockuper",
                             help="Write the file Mockuper imports (mockuper users import) with every user, its profile, "
                                  "e-mail and the keys Mockuper reads; --apply imports it at once.")
    p.add_argument("file", nargs="?", help=f"Where to write it (default: {FILE_NAME} next to users.json).")
    p.add_argument("--apply", action="store_true",
                   help="Run `mockuper users import` on the file now (Mockuper blanks the keys it stored).")
    p.add_argument("--check", action="store_true", help="With --apply: Mockuper only checks, stores nothing.")
    p.add_argument("--json", action="store_true", help="Answer with JSON.")


def run(args) -> int:
    import npdev_ai_keys as keys
    import npdev_providers as prov
    import npdev_users as users

    try:
        env_file = keys.mockuper_env_path()
        vault = prov.Vault()
        document, carried = build(users.read(), vault.get,
                                  lambda var: keys._env_value(env_file, var) if env_file else "")
        path = Path(args.file) if args.file else default_path()
        write_new(path, document)
        report = {"ok": True, "file": str(path), "users": carried, "applied": False}
        lines = [f"  {name:<16} {len(vs)} key(s): {', '.join(vs) or '-'}" for name, vs in carried.items()]
        lines.append(f"wrote {path} (it holds keys in plain text)")
        if args.apply:
            argv, home = mockuper_command()
            argv = argv + ["users", "import", str(path)] + (["--check"] if args.check else [])
            done = subprocess.run(argv, cwd=home, env={**os.environ, "PYTHONUTF8": "1"},
                                  capture_output=True, text=True, encoding="utf-8", errors="replace")
            report.update(applied=done.returncode == 0, ok=done.returncode == 0, mockuperExit=done.returncode)
            lines += [(done.stdout or "").rstrip(), (done.stderr or "").rstrip()]
            if done.returncode != 0:
                lines.append(f"mockuper users import failed (exit {done.returncode}); {path} still holds the keys")
        else:
            lines.append(f"next, from the Mockuper folder: mockuper users import \"{path}\"")
        print(json.dumps(report, indent=2) if args.json else "\n".join(x for x in lines if x))
        return 0 if report["ok"] else 2
    except (ExportError, users.UserError, prov.ProviderError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
