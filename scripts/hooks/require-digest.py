#!/usr/bin/env python3
"""PreToolUse hook: refuse expensive commands that are not wrapped in the digest runner.

Wired in .claude/settings.json:

    "hooks": {
      "PreToolUse": [
        { "matcher": "Bash|PowerShell",
          "hooks": [ { "type": "command",
                       "command": "python scripts/hooks/require-digest.py" } ] }
      ]
    }

Why a hook and not a line in CLAUDE.md
-------------------------------------
A rule written as prose in CLAUDE.md is billed on every one of ~60,000 requests a
fortnight AND still fails, because it relies on an agent recalling it while under
load.  This hook is billed nothing and cannot forget.  That asymmetry is the
whole argument: a rule a machine can check belongs in a machine, not in a prompt.

What it does
------------
Reads the harness JSON on stdin, looks at the command, and exits 2 (which blocks
the call and shows stderr to the agent) when the command matches a declared
expensive pattern without going through scripts/ai/run_digest.py.

Everything it knows lives in scripts/policy/output-digest-policy.json under
`enforcement` -- add a command family there, never here.

A second, softer list, `warnCommands`, only WARNS (exit 0, JSON on stdout) -- for long-running commands that
are not worth blocking.  `enforcement.warnMode` (warn | block | off) or $NPDEV_DIGEST_WARN tunes it.

A THIRD rule, `enforcement.tracker`: a long run started with the PowerShell tool is BLOCKED (exit 2) inside an
agent session.  ptrack -- the owner's "never be blind on a long process" tracker -- hooks only the Bash tool, so a
PowerShell launch is invisible to the owner and dies silently with the session (2026-11-24).  "Long run" = a
background call, or a declared expensive / warn / longRunCommands program.  Only applies when $CLAUDECODE is set and
a ptrack executable exists on the machine.  scripts/ai/run_digest.py enforces the same thing from the other side
(it refuses an untracked long run whatever tool started it), so neither layer is the only one.

A FOURTH rule, `enforcement.pipedDigest` (2026-12-21): the Bash tool is WARNED (or blocked, `mode`) when it pipes the
digest runner's output into another program (`run_digest.py ... | tail`).  A pipeline's exit code is the last stage's,
and the Bash tool and ptrack both report that one, so a failed run read "exit 0".  The runner prints its own verdict;
the pipe never helps.  $NPDEV_DIGEST_PIPE=warn|block|off tunes it for one shell.

Escape hatches, in order of preference:
  * add -DryRun / -ListOnly / --help  (declared in exemptSubstrings)
  * set NPDEV_DIGEST_BYPASS=1         (deliberate, visible, per-shell)
  * set NPDEV_TRACKER_BYPASS=1        (the tracker rule only; the owner's call, never an agent's habit)

Fails OPEN.  A hook that blocks work because it itself broke is worse than no
hook, so any unexpected error exits 0 and lets the command through.
"""
from __future__ import annotations

import json
import os
import re
import shlex
import sys
from pathlib import Path

POLICY = Path(__file__).resolve().parents[1] / "policy" / "output-digest-policy.json"


# AIP-5 (5.1): match the PROGRAM each simple command runs, never a word that merely appears in its
# arguments. The earlier rule (strip quotes and heredocs, then substring-match what is left) still
# blocked `grep Build-NpdevApp ...` and `ls digest-logs/...gradlew...log`: a command that names a gate
# runs nothing. Launchers are looked through -- `env`, `sudo`, `VAR=x`, PowerShell's `&`, `pwsh -File`,
# `python -m`, and the command string of `bash -c` / `pwsh -Command`, which is checked recursively.
WRAPPERS = {"env", "sudo", "time", "nice", "nohup", "exec", "command", "xargs", "timeout", "&", ".", "call",
            "start", "start-process", "invoke-expression", "iex"}
INTERPRETERS = {"python", "python3", "py", "pwsh", "powershell", "bash", "sh", "zsh", "node", "cmd", "uv"}
STRING_FLAGS = {"-c", "-command", "/c", "/k"}
SCRIPT_FLAGS = {"-file", "-f", "-m"}
FLAGS_WITH_VALUE = {"-executionpolicy", "-ep", "-workingdirectory", "-wd", "-x", "-w", "-inputformat",
                    "-outputformat", "-filepath", "run"}
ASSIGNMENT = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*=")


def split_commands(text: str) -> list[str]:
    """Simple commands, split on ; & | newlines and ( ) outside quotes."""
    parts, current, quote = [], [], None
    for ch in text:
        if quote:
            current.append(ch)
            if ch == quote:
                quote = None
        elif ch in "'\"":
            quote = ch
            current.append(ch)
        elif ch in ";&|\n()":
            parts.append("".join(current))
            current = []
            if ch == "&":
                current.append(" & ")  # PowerShell's call operator also starts a command
        else:
            current.append(ch)
    parts.append("".join(current))
    return [p for p in (part.strip() for part in parts) if p and p != "&"]


def tokens(segment: str) -> list[str]:
    try:
        return shlex.split(segment, posix=True)
    except ValueError:
        return segment.split()


def name(token: str) -> str:
    base = re.split(r"[\\/]", token)[-1].lower()
    return base[:-4] if base.endswith(".exe") else base


def programs(command: str, depth: int = 0) -> list[list[str]]:
    """For each simple command: the words from the program actually run onwards (lowercased)."""
    found = []
    for segment in split_commands(command):
        words = tokens(segment)
        i = 0
        while i < len(words):
            word, low = words[i], name(words[i])
            if ASSIGNMENT.match(word) or low in WRAPPERS:
                i += 1
                if low == "timeout" and i < len(words) and re.match(r"^[0-9.]+[smhd]?$", words[i]):
                    i += 1
                continue
            if low in INTERPRETERS:
                i += 1
                nested = None
                while i < len(words) and (words[i].startswith("-") or words[i].lower() in ("/c", "/k", "run")):
                    flag = words[i].lower()
                    if flag in STRING_FLAGS and i + 1 < len(words):
                        nested = " ".join(words[i + 1:])
                        break
                    if flag in SCRIPT_FLAGS:
                        i += 1
                        break
                    i += 2 if flag in FLAGS_WITH_VALUE else 1
                if nested is not None:
                    if depth < 3:
                        found.extend(programs(nested, depth + 1))
                    i = len(words)
                    break
                if i >= len(words):
                    break  # a bare interpreter: nothing it names runs
            break
        if i < len(words):
            found.append([w.lower() for w in words[i:]])
    return found


def first_expensive(command: str, patterns: list[str]) -> str | None:
    """The first declared pattern a program in `command` runs. A one-word pattern matches the
    program's own name or path; `npm test` matches the program and its next word."""
    bare = re.sub(r"<<-?\s*'?([A-Za-z_][A-Za-z0-9_]*)'?\n.*?\n\1\b", " ", command, flags=re.S)  # heredoc bodies
    for words in programs(bare):
        for pattern in patterns:
            want = pattern.lower().split()
            if len(words) >= len(want) and want[0] in words[0] and words[1:len(want)] == want[1:]:
                return pattern
    return None


def pipelines(command: str) -> list[list[str]]:
    """The command as a list of pipelines, each a list of stage texts (split on a single `|` or `|&`).

    Pipelines are separated by ; && || & and newlines, all outside quotes. A `&` that belongs to a redirection (`2>&1`,
    `>&2`, `&>file`) is NOT a separator. Quoting is tracked the way split_commands() does; heredoc bodies are dropped
    first, because they are text, not commands."""
    text = re.sub(r"<<-?\s*'?([A-Za-z_][A-Za-z0-9_]*)'?\n.*?\n\1\b", " ", command, flags=re.S)
    result: list[list[str]] = []
    stages: list[str] = []
    current: list[str] = []
    quote = None

    def end_stage() -> None:
        stages.append("".join(current).strip())
        current.clear()

    def end_pipeline() -> None:
        end_stage()
        result.append([s for s in stages if s])
        stages.clear()

    i = 0
    while i < len(text):
        ch = text[i]
        nxt = text[i + 1] if i + 1 < len(text) else ""
        prev = text[i - 1] if i else ""
        if quote:
            current.append(ch)
            if ch == quote:
                quote = None
        elif ch in "'\"":
            quote = ch
            current.append(ch)
        elif ch == "|" and nxt == "|":
            end_pipeline()
            i += 1
        elif ch == "|":
            end_stage()
            if nxt == "&":
                i += 1  # `|&` pipes stderr too: still a pipe
        elif ch == "&" and nxt == "&":
            end_pipeline()
            i += 1
        elif ch == "&" and (prev in "<>" or nxt == ">"):
            current.append(ch)  # a redirection, not a separator
        elif ch in ";&\n":
            end_pipeline()
        else:
            current.append(ch)
        i += 1
    end_pipeline()
    return [p for p in result if p]


def runs_digest_runner(stage: str, runner: str) -> bool:
    """True when this one pipeline stage RUNS the digest runner (python scripts/ai/run_digest.py ...).
    A stage that merely names it (`grep run_digest.py`) does not."""
    return any(re.split(r"[\\/]", words[0])[-1] == runner.lower() for words in programs(stage))


def pipes_digest_runner(command: str, runner: str, depth: int = 0) -> bool:
    """True when `command` pipes the runner's output onwards: some stage BEFORE the last of a pipeline runs it. The
    command string of a `bash -c '...'` stage is a command of its own and is looked through (the pipe may be inside)."""
    for stages in pipelines(command):
        if any(runs_digest_runner(s, runner) for s in stages[:-1]):
            return True
        if depth < 3:
            for stage in stages:
                words = tokens(stage)
                for i, word in enumerate(words[:-1]):
                    if name(word) in ("bash", "sh", "zsh") and words[i + 1].lower() == "-c" and i + 2 < len(words):
                        if pipes_digest_runner(words[i + 2], runner, depth + 1):
                            return True
    return False


def piped_digest(tool: str, command: str, enforce: dict, env: dict) -> tuple[str, str] | None:
    """(mode, text) when the Bash tool is told to PIPE the digest runner's output into another program, else None.

    Why (2026-12-21): a pipeline's exit code is the LAST stage's, and both the Bash tool and ptrack report that one.
    `python scripts/ai/run_digest.py -- node check.mjs | tail -30` said "exit 0" while the check printed 549/557
    passed. run_digest.py prints its own verdict, so the pipe never helps and it hides the one number that matters.
    Only the Bash tool: a PowerShell pipeline leaves the native program's code in $LASTEXITCODE.
    Pure (env injected) so it is tested without a shell. Mode: policy `pipedDigest.mode`, overridden by the variable
    named in `pipedDigest.modeEnv`; warn (default) | block | off."""
    rule = enforce.get("pipedDigest") or {}
    if not rule or tool != "Bash":
        return None
    mode = (env.get(rule.get("modeEnv") or "NPDEV_DIGEST_PIPE") or rule.get("mode") or "warn").strip().lower()
    mode = mode if mode in ("warn", "block", "off") else "warn"
    if mode == "off":
        return None
    low = command.lower()
    if any(q.lower() in low for q in rule.get("quickSubstrings", [])):
        return None
    runner = rule.get("runner") or "run_digest.py"
    if pipes_digest_runner(command, runner):
        return mode, str(rule.get("message") or "Do not pipe the digest runner: a pipe hides its exit code.")
    return None


def ptrack_installed() -> bool:
    """True when a ptrack executable exists on this machine (twin: tracker_installed() in scripts/ai/run_digest.py).
    Without one there is nothing to be invisible to, so the tracker rule stays off."""
    import shutil
    if shutil.which("ptrack"):
        return True
    local = os.environ.get("LOCALAPPDATA")
    found = [Path(local) / "Programs" / "ptrack" / "ptrack.exe"] if local else []
    found.append(Path.home() / ".local" / "bin" / "ptrack")
    return any(p.is_file() for p in found)


def tracker_refusal(tool: str, tool_input: dict, command: str, enforce: dict, env: dict,
                    installed: bool | None = None) -> str | None:
    """The block message when a LONG run is started with a shell tool ptrack does not watch, else None.

    Pure on purpose (env and `installed` are injected) so the rule is unit-tested without a machine that has ptrack."""
    tracker = enforce.get("tracker") or {}
    if not tracker or tool != tracker.get("blockedTool"):
        return None
    if not env.get(tracker.get("appliesWhen") or "CLAUDECODE"):
        return None  # a human at a terminal, or CI: not an agent session
    if env.get(tracker.get("bypassEnv") or "NPDEV_TRACKER_BYPASS"):
        return None
    if not (ptrack_installed() if installed is None else installed):
        return None
    low = command.lower()
    if any(q.lower() in low for q in tracker.get("quickSubstrings", [])):
        return None
    patterns = [*enforce.get("expensiveCommands", []), *enforce.get("warnCommands", []), *tracker.get("longRunCommands", [])]
    why = "run_in_background" if tool_input.get("run_in_background") is True else first_expensive(command, patterns)
    if not why:
        return None
    return (f"BLOCKED: '{why}' is a long run started with the {tool} tool, and ptrack watches only the "
            f"{tracker.get('launchTool', 'Bash')} tool.\n\n{tracker.get('hookMessage', '')}\n\n"
            f"(policy: scripts/policy/output-digest-policy.json -> enforcement.tracker)\n")


def warn_mode(enforce: dict) -> str:
    """`warn` (default: the command runs, the agent is told), `block` (treated like expensiveCommands) or `off`.
    $NPDEV_DIGEST_WARN overrides the policy's enforcement.warnMode for one shell."""
    mode = (os.environ.get("NPDEV_DIGEST_WARN") or enforce.get("warnMode") or "warn").strip().lower()
    return mode if mode in ("warn", "block", "off") else "warn"


def warn(enforce: dict, hit: str) -> None:
    """Let the command run, but say so: `systemMessage` is what the user sees, `additionalContext` is what the
    agent is told before the tool runs. Exit code stays 0."""
    tell(str(enforce.get("warnMessage") or "'{hit}' can run for minutes; prefer scripts/ai/run_digest.py.").replace("{hit}", hit))


def tell(text: str) -> None:
    """The warning channel itself: the user sees `systemMessage`, the agent gets `additionalContext`. Exit stays 0."""
    sys.stdout.write(json.dumps({"systemMessage": text,
                                 "hookSpecificOutput": {"hookEventName": "PreToolUse", "additionalContext": text}}))
    sys.stdout.flush()


def main() -> int:
    if os.environ.get("NPDEV_DIGEST_BYPASS"):
        return 0

    try:
        payload = json.load(sys.stdin)
    except Exception:
        return 0  # fail open

    tool = payload.get("tool_name") or ""
    if tool not in ("Bash", "PowerShell"):
        return 0

    tool_input = payload.get("tool_input") or {}
    command = str(tool_input.get("command") or "")
    if not command.strip():
        return 0

    try:
        policy = json.loads(POLICY.read_text(encoding="utf-8"))
        enforce = policy["enforcement"]
    except Exception:
        return 0  # fail open

    # Before the exemptions below: run_digest.py is on that list, and a digest-wrapped gate is exactly the long run
    # that must not be started from PowerShell.
    refusal = tracker_refusal(tool, tool_input, command, enforce, os.environ)
    if refusal:
        sys.stderr.write(refusal)
        return 2

    # Also before the exemptions: run_digest.py is exempt there, and a PIPED digest run is the thing to catch.
    piped = piped_digest(tool, command, enforce, os.environ)
    if piped:
        mode, text = piped
        if mode == "block":
            sys.stderr.write(f"BLOCKED: {text}\n\n(policy: scripts/policy/output-digest-policy.json -> enforcement.pipedDigest)\n")
            return 2
        tell(text)
        return 0

    for ok in enforce.get("exemptSubstrings", []):
        if ok.lower() in command.lower():
            return 0

    hit = first_expensive(command, enforce.get("expensiveCommands", []))
    if not hit:
        mode = warn_mode(enforce)
        soft = first_expensive(command, enforce.get("warnCommands", [])) if mode != "off" else None
        if not soft:
            return 0
        if mode == "warn":
            warn(enforce, soft)
            return 0
        hit = soft  # warnMode "block": a warnCommands hit is treated like an expensive one

    # Blocked. stderr is what the agent is shown.
    sys.stderr.write(
        f"BLOCKED: '{hit}' is a declared expensive command and is not wrapped in the "
        f"digest runner.\n\n{enforce['message']}\n\n"
        f"(policy: scripts/policy/output-digest-policy.json -> enforcement)\n"
    )
    return 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception:
        sys.exit(0)  # fail open, always
