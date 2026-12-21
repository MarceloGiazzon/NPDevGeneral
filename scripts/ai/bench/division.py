"""Bench division plan -- ONE TASK, ONE ACCOUNT, written up front (owner, 2026-12-20; docs/AI_PROVIDERS.md).

A bench run is paid by exactly one account, chosen BEFORE the run. Similar tasks for the same model never go to
several accounts, and a quota that ran out never moves a run to another user. Dividing work between users is a plan
written up front, by model, in `<BuildRoot>/ai-bench/division.json`:

    {"schema": "npdev-bench-division.v1", "batch": "c5-gem4", "madeAt": "2026-12-21T06:00:00",
     "assignments": [{"model": "openrouter:google/gemma-4-26b-a4b-it:free", "cases": ["n-sales", "n-intake"],
                      "user": "pack-builder", "why": "one weak model, one account, the whole batch"}],
     "exceptions": []}

`guard()` runs BEFORE the first model call of a run. It resolves the paying user the way the AI client does
(`npdev_users.resolve_accounts("bench")`: NPDEV_AI_USER, else the machine's active user, else the owner of the `bench`
role), finds the plan row of the model and REFUSES (the runner exits 2) when there is no plan, the model or a case is
not in it, or the user differs from the plan. It also refuses to continue a run folder under another user and to start
a second run of the same model and cases under a different user. A passing run writes `run.json` in its folder
(runId, model, user, cases, plan hash) and the runner stamps `account` on every cell.

The owner can move ONE run to another user with `--assign MODEL=USER --assign-why "reason"`: it appends a line to
`exceptions` (append-only, the reason is mandatory). It is never an agent's call. Stdlib only.
"""
from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import os
import sys
from dataclasses import dataclass
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[3]
SCHEMA = "npdev-bench-division.v1"
PLAN_NAME = "division.json"
RUN_FILE = "run.json"
RUN_SCHEMA = "npdev-bench-run.v1"
FEATURE = "bench"
EXIT_REFUSED = 2


class DivisionRefused(Exception):
    """The run must not start: the message says which rule it breaks and what the owner can do."""


@dataclass(frozen=True)
class Division:
    user: str            # the account that pays for this whole run
    model: str           # the model as the plan names it
    batch: str
    why: str             # why this user was resolved (active user / role owner)
    plan_sha256: str


def _users():
    sys.path.insert(0, str(REPO_ROOT / "NPDevCli"))
    import npdev_users
    return npdev_users


def plan_path(bench_root: Path) -> Path:
    return Path(bench_root) / PLAN_NAME


def _now() -> str:
    return datetime.datetime.now().isoformat(timespec="seconds")


def _text(value, where: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise DivisionRefused(f"{PLAN_NAME}: {where} must be a non-empty string")
    return value.strip()


def load_plan(path: Path) -> tuple[dict, str]:
    """(plan, sha256 of the file's bytes). Refuses a missing, malformed or self-contradicting plan."""
    path = Path(path)
    if not path.is_file():
        raise DivisionRefused(
            f"no division plan at {path}. A bench run is paid by ONE account chosen before the run: write the plan "
            f"(schema {SCHEMA}: batch, madeAt, assignments[{{model, cases, user, why}}], exceptions[]) and run again")
    raw = path.read_bytes()
    try:
        plan = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise DivisionRefused(f"{path}: not valid JSON ({exc})") from None
    if not isinstance(plan, dict) or plan.get("schema") != SCHEMA:
        raise DivisionRefused(f"{path}: schema must be {SCHEMA!r}")
    _text(plan.get("batch"), "batch")
    rows = plan.get("assignments")
    if not isinstance(rows, list) or not rows:
        raise DivisionRefused(f"{path}: assignments must be a non-empty list")
    owner_of: dict[str, str] = {}
    for i, row in enumerate(rows):
        where = f"assignments[{i}]"
        if not isinstance(row, dict):
            raise DivisionRefused(f"{PLAN_NAME}: {where} must be an object")
        model, user = _text(row.get("model"), f"{where}.model"), _text(row.get("user"), f"{where}.user").lower()
        _text(row.get("why"), f"{where}.why")
        cases = row.get("cases")
        if not isinstance(cases, list) or not cases or not all(isinstance(c, str) and c.strip() for c in cases):
            raise DivisionRefused(f"{PLAN_NAME}: {where}.cases must be a non-empty list of case ids (or [\"*\"])")
        if owner_of.setdefault(model, user) != user:
            raise DivisionRefused(
                f"{PLAN_NAME}: model {model!r} is split between users {owner_of[model]!r} and {user!r}. "
                f"The same model on similar tasks goes to ONE account (ONE TASK, ONE ACCOUNT)")
    if not isinstance(plan.get("exceptions", []), list):
        raise DivisionRefused(f"{PLAN_NAME}: exceptions must be a list")
    return plan, hashlib.sha256(raw).hexdigest()


def _covers(row_cases: list[str], wanted: list[str]) -> list[str]:
    """The wanted case ids the row does NOT cover."""
    return [] if "*" in row_cases else [c for c in wanted if c not in row_cases]


def _read_run(folder: Path) -> dict | None:
    try:
        data = json.loads((folder / RUN_FILE).read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return None
    return data if isinstance(data, dict) else None


def _other_runs(bench_root: Path, run_dir: Path):
    """run.json of every other run folder under the bench root (a run folder sits one or two levels down)."""
    seen = set()
    for pattern in (f"*/{RUN_FILE}", f"*/*/{RUN_FILE}"):
        for found in sorted(Path(bench_root).glob(pattern)):
            folder = found.parent
            if folder.resolve() == Path(run_dir).resolve() or folder in seen:
                continue
            seen.add(folder)
            data = _read_run(folder)
            if data and data.get("schema") == RUN_SCHEMA:
                yield folder, data


def _exception_for(plan: dict, run_id: str, model: str, user: str) -> dict | None:
    for item in plan.get("exceptions", []):
        if (isinstance(item, dict) and item.get("run") == run_id and item.get("model") == model
                and str(item.get("to", "")).lower() == user and str(item.get("why", "")).strip()):
            return item
    return None


def guard(*, bench_root: Path, run_dir: Path, run_id: str, model_keys: list[str], cases: list[str],
          feature: str = FEATURE, document: dict | None = None, environ=None) -> Division:
    """Refuse (DivisionRefused) unless the user that WILL pay is the one the plan names for this model and these cases.
    `model_keys` are the spellings the runner knows for the model ("provider:model" and the bare id); the plan row may
    use any of them. On success writes run.json in `run_dir` and returns the Division (use `.user` to stamp cells)."""
    plan, sha = load_plan(plan_path(bench_root))
    users = _users()
    try:
        accounts, why = users.resolve_accounts(feature, document=document, environ=environ)
    except users.UserError as exc:
        raise DivisionRefused(str(exc)) from None
    if not accounts:
        raise DivisionRefused(
            f"no account resolved for the {feature!r} role: nobody would be named as the payer. Choose the user BEFORE "
            f"the run (NPDEV_AI_USER=<user>, or `npdev ai users use <user>`)")
    user = accounts[0].lower()
    rows = [r for r in plan["assignments"] if r["model"] in model_keys]
    if not rows:
        raise DivisionRefused(
            f"model {' / '.join(model_keys)} is not in the division plan (batch {plan['batch']!r}). Add it, with its "
            f"user and cases, before the run")
    model, planned = rows[0]["model"], rows[0]["user"].lower()
    uncovered = [c for c in cases if all(_covers(r["cases"], [c]) for r in rows)]
    if uncovered:
        raise DivisionRefused(f"cases {', '.join(uncovered)} of model {model} are not in the division plan "
                              f"(batch {plan['batch']!r}); a run does not start outside the plan")
    exception = _exception_for(plan, run_id, model, user)
    if user != planned and not exception:
        raise DivisionRefused(
            f"the plan gives model {model} to user {planned!r} (batch {plan['batch']!r}), but this run would be paid by "
            f"{user!r} ({why}). A quota that ran out never moves a run to another account; only the owner moves one, "
            f"with --assign {model}={user} --assign-why \"reason\"")
    mine = _read_run(run_dir)
    if mine and str(mine.get("user", "")).lower() != user and not exception:
        raise DivisionRefused(
            f"run {run_id} already ran as {mine.get('user')!r}; continuing it as {user!r} would split one run between "
            f"two accounts. Resume it as {mine.get('user')!r}")
    if not exception:
        for folder, data in _other_runs(bench_root, run_dir):
            other = str(data.get("user", "")).lower()
            shared = [c for c in cases if "*" in data.get("cases", []) or c in data.get("cases", [])]
            if data.get("model") == model and other != user and shared:
                raise DivisionRefused(
                    f"{folder.name} already ran model {model} on the same cases ({', '.join(shared)}) as {other!r}; "
                    f"a second run on {user!r} would spread similar tasks over two accounts")
    Path(run_dir).mkdir(parents=True, exist_ok=True)
    record = {"schema": RUN_SCHEMA, "runId": run_id, "model": model, "user": user, "cases": sorted(cases),
              "batch": plan["batch"], "planSha256": sha, "resolvedBy": why, "writtenAt": _now(),
              **({"exception": exception} if exception else {})}
    (Path(run_dir) / RUN_FILE).write_text(json.dumps(record, indent=2), encoding="utf-8")
    print(f"DIVISION: {model} -> {user} (batch {plan['batch']}: {rows[0]['why']})", flush=True)
    return Division(user=user, model=model, batch=plan["batch"], why=why, plan_sha256=sha)


def add_exception(bench_root: Path, *, run_id: str, model: str, to_user: str, why: str) -> dict:
    """The owner's override for ONE run: appends {run, model, from, to, why, at} to `exceptions` (never edits or
    removes a line) and returns it. Refuses an empty reason, an unknown model, and a user that already owns the model."""
    if not (why or "").strip():
        raise DivisionRefused("--assign needs --assign-why \"reason\": moving a run to another account is the owner's "
                              "decision and is written down")
    path = plan_path(bench_root)
    plan, _ = load_plan(path)
    rows = [r for r in plan["assignments"] if r["model"] == model]
    if not rows:
        raise DivisionRefused(f"--assign: model {model!r} is not in the plan (its spelling must match a row's `model`)")
    to_user = to_user.strip().lower()
    if not to_user:
        raise DivisionRefused("--assign needs MODEL=USER")
    item = {"run": run_id, "model": model, "from": rows[0]["user"].lower(), "to": to_user, "why": why.strip(), "at": _now()}
    plan.setdefault("exceptions", []).append(item)
    tmp = path.with_suffix(".json.tmp")
    tmp.write_text(json.dumps(plan, indent=2), encoding="utf-8")
    os.replace(tmp, path)
    return item


def add_arguments(ap: argparse.ArgumentParser) -> None:
    ap.add_argument("--assign", metavar="MODEL=USER",
                    help="OWNER ONLY: move THIS run's model to another user than the division plan says (appended to "
                         "division.json exceptions; needs --assign-why). Never a reaction to a quota that ran out")
    ap.add_argument("--assign-why", metavar="TEXT", help="the written reason for --assign")


def apply_assign(args, bench_root: Path, run_id: str) -> None:
    """Handle --assign (append the exception) BEFORE guard(). No-op without it."""
    spec = getattr(args, "assign", None)
    if not spec:
        return
    model, sep, user = spec.rpartition("=")
    if not sep or not model.strip() or not user.strip():
        raise DivisionRefused("--assign takes MODEL=USER, e.g. --assign openrouter:google/gemma-4-26b-a4b-it:free=checker")
    item = add_exception(bench_root, run_id=run_id, model=model.strip(), to_user=user, why=getattr(args, "assign_why", None) or "")
    print(f"DIVISION EXCEPTION written: run {run_id}: {item['model']} {item['from']} -> {item['to']} ({item['why']})", flush=True)


def stamp(result: dict, division: Division | None) -> dict:
    """Put the paying account on a cell/result (no-op when the run was not guarded, e.g. --dry-run)."""
    if division is not None:
        result["account"] = division.user
    return result


def model_keys(provider_id: str | None, model: str | None) -> list[str]:
    """The spellings of a model a plan row may use: "provider:model" and the bare model id."""
    keys = []
    if provider_id and model:
        keys.append(f"{provider_id}:{model}")
    if model:
        keys.append(model)
    return keys
