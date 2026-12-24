#!/usr/bin/env python3
"""Launcher of the NPDev Claude Code plugin: the one place that finds the NPDev clone.

    npdev_plugin.py mcp   [--root DIR]            run NPDevMcp/server.py (stdio MCP server)
    npdev_plugin.py npdev [--root DIR] ARGS...    run the NPDev CLI (NPDevCli/npdev_cli.py) with ARGS
    npdev_plugin.py hook                          PostToolUse event on stdin: check an edited model.json

The hook is silent when the file is fine or is not an NPDev model. Problems go to stderr with exit 2,
which Claude Code shows to Claude. Exit 1 means the check itself could not run (shown to the person only).
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT_MARKERS = ("NPDevCli/npdev_cli.py", "NPDevMcp/server.py", "NPDevContract/schemas/model.schema.json")
MODEL_KEYS_IN_TEXT = re.compile(r'"(?:dslVersion|concepts)"\s*:')
MAX_PROBLEMS = 8
MAX_LINE = 240
# The same report this many times in a row: say so once, then stay quiet, so a check that cannot be
# satisfied never keeps Claude editing the same file.
QUIET_AFTER = 3
FULL_CHECK_TIMEOUT = 150


class RootError(Exception):
    pass


# --- finding NPDev ----------------------------------------------------------------------------------

def is_root(path: Path) -> bool:
    return all((path / marker).is_file() for marker in ROOT_MARKERS)


def setting(value: str | None) -> str:
    """A plugin setting as a usable string: '' when unset, or when Claude Code left the placeholder."""
    text = (value or "").strip().strip("\"'").strip()
    return "" if "${" in text else text


def find_root(explicit: str = "") -> Path:
    """--root, the plugin setting, NPDEV_ROOT (each must be right when given), then walk up from this
    file (the plugin loaded in place from a clone).

    Never from the current folder: that is whatever Claude Code was opened in, and what is found here is
    run, so three marker files in a stranger's repository would be enough to run its code."""
    given = (("--root", explicit),
             ("the plugin setting npdev_root", os.environ.get("CLAUDE_PLUGIN_OPTION_NPDEV_ROOT", "")),
             ("NPDEV_ROOT", os.environ.get("NPDEV_ROOT", "")))
    for source, raw in given:
        value = setting(raw)
        if value:
            path = Path(value).expanduser().resolve()
            if not is_root(path):
                raise RootError(f"{source} is '{value}', which is not an NPDev clone "
                                "(it must contain NPDevCli, NPDevMcp and NPDevContract).")
            return path
    for path in Path(__file__).resolve().parents:
        if is_root(path):
            return path
    raise RootError("NPDev clone not found. Set the plugin option npdev_root to the folder where NPDev "
                    "is cloned (/plugin configure npdev@npdev), or set NPDEV_ROOT.")


# --- the model check --------------------------------------------------------------------------------

def is_npdev_model(path: Path, text: str, data: object) -> bool:
    """`model.json` is a common file name; only speak about NPDev's."""
    if (path.parent / "db.definition.json").is_file():  # `npdev init` writes it beside the model
        return True
    if isinstance(data, dict):
        schema = str(data.get("$schema", "")).replace("\\", "/")
        return "dslVersion" in data or "concepts" in data or schema.endswith("model.schema.json")
    return data is None and bool(MODEL_KEYS_IN_TEXT.search(text))


def syntax_problem(text: str, error: json.JSONDecodeError) -> list[str]:
    lines = text.splitlines()
    line = lines[error.lineno - 1] if 0 < error.lineno <= len(lines) else ""
    start = max(0, error.colno - 41)
    return [f"line {error.lineno}, column {error.colno}: {error.msg}", f"  near: {line[start:start + 80].strip()}"]


def readable_path(data: object, pointer: str) -> str:
    """/concepts/0/fields/2/type -> concepts[0](Invoice).fields[2](total).type"""
    node, out = data, ""
    for part in pointer.split("/")[1:]:
        if re.fullmatch(r"(?:allOf|anyOf|oneOf)\[\d+\]", part):
            continue
        if isinstance(node, list) and part.isdigit():
            index = int(part)
            node = node[index] if index < len(node) else None
            out += f"[{index}]"
            if isinstance(node, dict) and isinstance(node.get("name"), str):
                out += f"({node['name']})"
        else:
            out += ("." if out else "") + part
            node = node.get(part) if isinstance(node, dict) else None
    return out or "(top level)"


def describe(data: object, errors: list[dict]) -> list[str]:
    lines = []
    for error in errors:
        line = f"{readable_path(data, error.get('path', ''))}: {error.get('message', '')}"
        if "allowedValues" in error:
            line += " (" + ", ".join(str(v) for v in error["allowedValues"]) + ")"
        if line not in lines:
            lines.append(line)
    return lines


def structural_problems(root: Path, path: Path, text: str, data: object) -> list[str]:
    """JSON Schema only, stdlib only: no Gradle, no Node, nothing written."""
    cli_dir = str(root / "NPDevCli")
    if cli_dir not in sys.path:
        sys.path.insert(0, cli_dir)
    sys.dont_write_bytecode = True
    import npdev_jsonschema

    schema = json.loads((root / "NPDevContract/schemas/model.schema.json").read_text(encoding="utf-8"))
    errors = npdev_jsonschema.validate(schema, data)
    split = isinstance(data, dict) and ("packs" in data or '"$ref"' in text)
    if not split:
        return describe(data, errors)
    # A split model (or one built from packs) is judged composed, the way the CLI's own structural check
    # does it; composing also finds a missing or broken $ref file.
    import npdev_cli
    try:
        composed = npdev_cli.resolve_split_model(path)
    except npdev_cli.CliError as exc:
        return [str(exc)]
    if not errors:
        return []
    return describe(composed, npdev_cli.drop_composer_names(composed, npdev_jsonschema.validate(schema, composed)))


def full_problems(root: Path, path: Path) -> list[str] | None:
    """The real validator (structure and meaning). None when it could not run."""
    try:
        done = subprocess.run(
            [sys.executable, str(root / "NPDevCli" / "npdev_cli.py"), "validate", "model", str(path), "--json"],
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=FULL_CHECK_TIMEOUT,
            env={**os.environ, "PYTHONUTF8": "1"},
        )
    except (OSError, subprocess.TimeoutExpired):
        return None
    if done.returncode == 0:
        return []
    try:
        report = json.loads(done.stdout)
        lines = [f"{d.get('path') or '(model)'}: {d.get('message', '')}"
                 for d in report["diagnostics"] if d.get("severity") == "error"]
    except (ValueError, KeyError, TypeError, AttributeError):
        return None
    return lines or None


def seen_before(path: Path, problems: list[str]) -> int:
    """How many times in a row exactly these problems were found in this file (1 = first time)."""
    folder = Path(os.environ.get("CLAUDE_PLUGIN_DATA") or Path(tempfile.gettempdir()) / "npdev-claude-plugin")
    state_file = folder / f"check-{hashlib.sha1(str(path).lower().encode('utf-8')).hexdigest()[:16]}.json"
    digest = hashlib.sha1("\n".join(problems).encode("utf-8")).hexdigest()
    try:
        if not problems:
            state_file.unlink(missing_ok=True)
            return 0
        try:
            state = json.loads(state_file.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            state = {}
        count = state.get("count", 0) + 1 if state.get("digest") == digest else 1
        folder.mkdir(parents=True, exist_ok=True)
        state_file.write_text(json.dumps({"digest": digest, "count": count}), encoding="utf-8")
        return count
    except OSError:
        return 1


def check_model(path: Path, mode: str) -> tuple[int, str]:
    """(exit code, message for stderr)."""
    try:
        text = path.read_text(encoding="utf-8-sig")
    except (OSError, UnicodeDecodeError) as exc:
        if (path.parent / "db.definition.json").is_file():
            return 2, f"NPDev: cannot read {path} as UTF-8: {exc}"
        return 0, ""
    try:
        data, broken = json.loads(text), None
    except json.JSONDecodeError as exc:
        data, broken = None, exc
    if not is_npdev_model(path, text, data):
        return 0, ""

    ran = "structure only"
    if broken is not None:
        problems = syntax_problem(text, broken)
        ran = "invalid JSON"
    else:
        try:
            root = find_root()
        except RootError as exc:
            return 1, f"NPDev model check skipped: {exc}"
        problems = full_problems(root, path) if mode == "full" else None
        if problems is None:
            problems = structural_problems(root, path, text, data)
        else:
            ran = "structure and meaning"

    count = seen_before(path, problems)
    if not problems or count > QUIET_AFTER:
        return 0, ""
    if count == QUIET_AFTER:
        return 2, (f"NPDev: {path} has had the same {len(problems)} problem(s) {count} times in a row; this check "
                   "stays quiet until they change. `npdev validate model` gives the authoritative verdict.")
    shown = [line if len(line) <= MAX_LINE else line[:MAX_LINE] + "..." for line in problems[:MAX_PROBLEMS]]
    if len(problems) > MAX_PROBLEMS:
        shown.append(f"... and {len(problems) - MAX_PROBLEMS} more")
    after = ("Then run the full validation (`npdev validate model`)." if ran != "structure and meaning"
             else "Fix them and save again.")
    return 2, "\n".join([f"NPDev: {path} has problems ({ran}):", *(f"- {line}" for line in shown), after])


def run_hook() -> int:
    for stream in (sys.stdin, sys.stderr):
        stream.reconfigure(encoding="utf-8", errors="replace")
    try:
        event = json.loads(sys.stdin.read())
        file_path = event["tool_input"]["file_path"]
    except (ValueError, KeyError, TypeError):
        return 0
    path = Path(str(file_path))
    if path.name.lower() != "model.json":
        return 0
    if not path.is_absolute():
        path = Path(str(event.get("cwd") or ".")) / path
    mode = setting(os.environ.get("CLAUDE_PLUGIN_OPTION_MODEL_CHECK")).lower() or "fast"
    if mode == "off" or not path.is_file():
        return 0
    try:
        code, message = check_model(path, mode)
    except Exception as exc:  # a broken check must never look like a broken model
        code, message = 1, f"NPDev model check could not run: {type(exc).__name__}: {exc}"
    if message:
        print(message, file=sys.stderr)
    return code


# --- MCP server and CLI -----------------------------------------------------------------------------

def take_root(args: list[str]) -> tuple[str, list[str]]:
    """Split a leading `--root DIR` off; everything after belongs to the program being launched."""
    if len(args) >= 2 and args[0] == "--root":
        return args[1], args[2:]
    return "", args


def run_mcp(root: Path) -> None:
    import runpy

    server = root / "NPDevMcp" / "server.py"
    os.environ["NPDEV_ROOT"] = str(root)
    for stream in (sys.stdin, sys.stdout):
        stream.reconfigure(encoding="utf-8")
    sys.argv = [str(server)]
    sys.path.insert(0, str(server.parent))
    sys.dont_write_bytecode = True
    runpy.run_path(str(server), run_name="__main__")  # ends with SystemExit


def main(argv: list[str]) -> int:
    mode, rest = (argv[0], argv[1:]) if argv else ("", [])
    if mode == "hook":
        return run_hook()
    if mode not in ("mcp", "npdev"):
        print(__doc__, file=sys.stderr)
        return 64
    explicit, rest = take_root(rest)
    try:
        root = find_root(explicit)
    except RootError as exc:
        print(f"npdev plugin: {exc}", file=sys.stderr)
        return 1
    if mode == "mcp":
        run_mcp(root)
        return 0
    return subprocess.call([sys.executable, str(root / "NPDevCli" / "npdev_cli.py"), *rest],
                           env={**os.environ, "NPDEV_ROOT": str(root)})


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
