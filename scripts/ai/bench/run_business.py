#!/usr/bin/env python3
"""The business tier of the AI bench: six plain-language requests, scored by what the generated app DOES. Stdlib only.

A run is a folder, and every step can be repeated: what exists is not asked again.

  python scripts/ai/bench/run_business.py compose --run <dir>          # the message each request becomes (`ai relay start`)
  NPDEV_AI_USER=<user> python scripts/ai/bench/run_business.py ask --run <dir> --model <m>   # one account, one model
  python scripts/ai/bench/run_business.py ingest --run <dir>           # `ai relay ingest`: model.json, or the next message
  ... ask and ingest again until every case has a model.json (or gave up after --max-rounds)
  python scripts/ai/bench/run_business.py check --run <dir>            # build, boot, try the behaviours, stop
  python scripts/ai/bench/run_business.py score --run <dir> [<dir2>]   # the table, or before and after
  python scripts/ai/bench/run_business.py prove --model <model.json> --case business-001 --out <dir>   # no AI

The path is the product's own: the person's words go to `npdev ai relay start`, the chat AI's answer to
`npdev ai relay ingest`, and only its own complaints go back to the AI. The AI is never told a behaviour result: a
person does not have these checks. `--cli-root` composes and reads with another copy of the repository (a
`git archive <ref>` unpacked outside it), which is how "before" is measured while the text is being changed; apps
are always generated and built by THIS checkout.

`check` reads `<dir>/<case>/bind.json` when the binder guessed a name wrong (see business.py).
"""
from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import os
import shutil
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import business  # noqa: E402
import division  # noqa: E402
import probes  # noqa: E402
import stages  # noqa: E402

REPO_ROOT = stages.REPO_ROOT
CASES_DIR = REPO_ROOT / "NPDevSamples" / "ai-bench" / "business"
MAX_ROUNDS = 3
DEFAULT_CEILING = 18         # a free plan allows about 20 calls a day
EXIT_LATER, EXIT_STOP = 4, 3


def load_cases(only: list | None = None) -> list:
    cases = [json.loads(p.read_text(encoding="utf-8")) for p in sorted(CASES_DIR.glob("business-*.json"))]
    return [c for c in cases if not only or c["id"] in only]


def _read(path: Path):
    return json.loads(path.read_text(encoding="utf-8"))


def _write(path: Path, data) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    text = data if isinstance(data, str) else json.dumps(data, indent=2, ensure_ascii=False)
    path.write_text(text, encoding="utf-8", newline="\n")


def _rounds(folder: Path) -> list:
    return sorted(int(p.name.split("-")[1]) for p in folder.glob("round-*") if (p / "message.txt").exists())


def _relay(args, run: Path, words: list) -> dict:
    root = Path(args.cli_root).resolve() if args.cli_root else REPO_ROOT
    env = dict(os.environ)
    env["NPDEV_AI_CONFIG"] = str(run / "cfg" / "ai.json")    # these conversations stay with the run
    env["NPDEV_BUILD_ROOT"] = str(stages.build_root())
    env["PYTHONDONTWRITEBYTECODE"] = "1"
    done = subprocess.run([sys.executable, str(root / "NPDevCli" / "npdev_cli.py"), "ai", "relay", *words, "--json"],
                          cwd=str(root), env=env, capture_output=True, text=True, encoding="utf-8", timeout=900)
    try:
        return json.loads(done.stdout)
    except ValueError:
        raise SystemExit(f"ai relay {words[0]} failed (exit {done.returncode}): {done.stderr[-1500:]}{done.stdout[-1500:]}")


def _git_head(root: Path) -> str | None:
    done = subprocess.run(["git", "-C", str(root), "rev-parse", "HEAD"], capture_output=True, text=True)
    return done.stdout.strip() if done.returncode == 0 and root == REPO_ROOT else None


# ---------------------------------------------------------------------------------------------
# the conversation
# ---------------------------------------------------------------------------------------------

def cmd_compose(args) -> int:
    run = Path(args.run).resolve()
    for case in load_cases(args.case):
        folder = run / case["id"]
        if (folder / "start.json").exists():
            print(case["id"], "already composed")
            continue
        _write(folder / "ask.txt", case["prompt"] + "\n")
        payload = _relay(args, run, ["start", "--intent", "create", "--ask-file", str(folder / "ask.txt"),
                                     "--new-app-name", case["id"], "--language", case["language"]])
        _write(folder / "start.json", payload)
        _write(folder / "round-1" / "message.txt", payload["prompt"])
        print(case["id"], "code", payload.get("code"), "bytes", payload.get("bytes"),
              "knowledge", str(payload.get("knowledgeSha256"))[:12])
    root = Path(args.cli_root).resolve() if args.cli_root else REPO_ROOT
    _write(run / "run.compose.json", {"cliRoot": str(root), "head": _git_head(root),
                                      "at": datetime.datetime.now().isoformat(timespec="seconds")})
    return 0


def _pending(folder: Path):
    numbers = _rounds(folder)
    if not numbers or (folder / f"round-{numbers[-1]}" / "reply.txt").exists():
        return None
    return numbers[-1]


def _ledger(run: Path) -> list:
    path = run / "calls.jsonl"
    return [json.loads(x) for x in path.read_text(encoding="utf-8").splitlines() if x.strip()] if path.exists() else []


def cmd_ask(args) -> int:
    """One user, one model, no fallback. A quota refusal stops the run for good; a busy model may be waited out."""
    run = Path(args.run).resolve()
    user = os.environ.get("NPDEV_AI_USER", "").strip()
    if not user:
        raise SystemExit("refused: set NPDEV_AI_USER to the one user that pays for this run")
    sys.path.insert(0, str(REPO_ROOT / "NPDevCli"))
    import npdev_ai_client as client
    import npdev_ai_config as aicfg
    import npdev_users as users
    accounts = users.resolve_accounts(None)[0]
    if accounts != [user]:
        raise SystemExit(f"refused: the paying account would be {accounts}, not [{user}]")
    cases = [c["id"] for c in load_cases(args.case)]
    try:
        paid = division.guard(bench_root=stages.build_root() / "ai-bench", run_dir=run, run_id=run.name,
                              model_keys=division.model_keys(args.provider, args.model), cases=cases)
    except division.DivisionRefused as exc:
        print(f"REFUSED: {exc}", file=sys.stderr)
        return division.EXIT_REFUSED
    config = aicfg.load()
    stop, patience = run / "STOP", args.patience
    if args.first_delay:
        time.sleep(args.first_delay)
    queue = list(cases)
    while queue:
        folder = run / queue[0]
        number = _pending(folder)
        if number is None:
            queue.pop(0)
            continue
        if stop.exists():
            print("STOP:", stop.read_text(encoding="utf-8"))
            return EXIT_STOP
        if len(_ledger(run)) >= args.ceiling:
            print("the ceiling of calls for this run is reached:", args.ceiling)
            return EXIT_STOP
        messages = []
        for n in range(1, number):
            messages.append({"role": "user", "content": (folder / f"round-{n}" / "message.txt").read_text(encoding="utf-8")})
            messages.append({"role": "assistant", "content": (folder / f"round-{n}" / "reply.txt").read_text(encoding="utf-8")})
        messages.append({"role": "user", "content": (folder / f"round-{number}" / "message.txt").read_text(encoding="utf-8")})
        record = {"at": datetime.datetime.now().isoformat(timespec="seconds"), "case": queue[0], "round": number,
                  "provider": args.provider, "model": args.model, "account": paid.user}
        try:
            result = client.complete(config, None, messages=messages, provider=args.provider, model=args.model,
                                     max_tokens=args.max_tokens, timeout=900.0, backoff=())
        except Exception as exc:  # noqa: BLE001
            result = {"ok": False, "error": str(exc), "text": ""}
        reply = result.pop("text", "")
        ok = bool(result.get("ok")) and bool(reply.strip())
        record.update(ok=ok, inputTokens=result.get("inputTokens"), outputTokens=result.get("outputTokens"),
                      seconds=result.get("seconds"), error=None if ok else str(result.get("error"))[:600])
        with (run / "calls.jsonl").open("a", encoding="utf-8") as out:
            out.write(json.dumps(record) + "\n")
        if not ok:
            print(queue[0], "round", number, "FAILED:", record["error"][:300], flush=True)
            low = record["error"].lower()
            if "http 429" in low or "resource_exhausted" in low or "quota" in low:
                _write(stop, f"{record['at']} quota refusal: {record['error']}")
                return EXIT_STOP
            if patience <= 0:
                return EXIT_LATER
            patience -= 1
            time.sleep(args.pause)
            continue
        _write(folder / f"round-{number}" / "reply.txt", reply)
        _write(folder / f"round-{number}" / "call.json", result)
        print(queue[0], "round", number, "ok", record["inputTokens"], record["outputTokens"], record["seconds"], "s",
              flush=True)
        queue.pop(0)
    print("calls in this run so far:", len(_ledger(run)))
    return 0


def cmd_ingest(args) -> int:
    run = Path(args.run).resolve()
    for case in load_cases(args.case):
        folder = run / case["id"]
        for number in _rounds(folder) if folder.exists() else []:
            rdir = folder / f"round-{number}"
            if not (rdir / "reply.txt").exists() or (rdir / "ingest.json").exists():
                continue
            code = _read(folder / "start.json")["code"]
            result = _relay(args, run, ["ingest", "--code", code, "--text-file", str(rdir / "reply.txt"),
                                        "--round", str(number)])
            _write(rdir / "ingest.json", result)
            outcome = result.get("outcome")
            print(case["id"], "round", number, outcome, "|", "; ".join(result.get("errorLines") or [])[:300])
            files = {f.get("path"): f.get("content") for f in result.get("files") or [] if f.get("content")}
            if outcome == "READY" and files.get("model.json"):
                _write(folder / "model.json", files["model.json"])
                for extra in ("npdev.lock", "npdev-submission.json"):
                    if files.get(extra):
                        _write(folder / extra, files[extra])
            elif (result.get("next") or {}).get("prompt") and number < args.max_rounds:
                _write(folder / f"round-{number + 1}" / "message.txt", result["next"]["prompt"])
            else:
                print(case["id"], "gave up:", outcome, f"after round {number}")
                # no app is a score, not a gap: every behaviour of the case is missing
                _write(folder / "result.json", {"case": case["id"], "title": case["title"], "failed": "no-model",
                                                "error": f"{outcome} after round {number}", "passed": 0,
                                                "total": len(case["behaviours"]), "behaviours": []})
    return 0


# ---------------------------------------------------------------------------------------------
# the app
# ---------------------------------------------------------------------------------------------

def platform_stamp() -> dict:
    """Which platform built the app: the commit, and what is changed on top of it. The request text and the model
    are only half of a score; a score compared with another one needs both stamps."""
    parts = ["NPDevContract", "NPDevGenerator", "NPDevKernel", "NPDevRuntimeHost"]

    def git(*args) -> str:
        done = subprocess.run(["git", "--no-optional-locks", "-C", str(stages.REPO_ROOT), *args],
                              capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=120)
        return done.stdout if done.returncode == 0 else ""

    changed = [line for line in git("status", "--porcelain", "--", *parts).splitlines() if line.strip()]
    return {"head": git("rev-parse", "HEAD").strip(), "changedFiles": len(changed),
            "diffSha256": hashlib.sha256(git("diff", "HEAD", "--", *parts).encode("utf-8")).hexdigest()[:16]
            if changed else None}


def build_and_check(case: dict, model_dir: Path, model_file: str, work: Path, port: int, override: dict,
                    keep: bool = False, reuse: bool = False) -> dict:
    """validate -> generate -> build -> boot -> behaviours -> stop. The app is removed unless `keep`.
    `reuse` boots the app a `--keep` run left behind (same model) on an empty database: for working on a check."""
    model_text = (model_dir / model_file).read_text(encoding="utf-8")
    model = json.loads(model_text)
    reuse = reuse and stages.find_jar(work / "Output" / "App") is not None
    if reuse:
        shutil.rmtree(work / "Output" / "App" / "data", ignore_errors=True)
    else:
        shutil.rmtree(work, ignore_errors=True)
    paths = stages.write_workspace(work, case["id"], port, model_text)
    if (model_dir / "npdev.lock").exists():
        shutil.copy(model_dir / "npdev.lock", work / "npdev.lock")
    stage_log: list = []
    report = {"case": case["id"], "title": case["title"], "model": str(model_dir / model_file), "stages": stage_log,
              "platform": platform_stamp()}
    for step in () if reuse else (lambda: stages.stage_validate(paths["model"], work),
                                  lambda: stages.stage_generate(paths, work), lambda: stages.stage_build(paths, work)):
        res = step()
        stage_log.append(res.to_json())
        if not res.ok:
            report.update(failed=res.stage, error=res.detail[:3000])
            return report
    manager, employee = business.role_names(model, override)
    identities = {business.MANAGER: manager, business.EMPLOYEE_A: employee, business.EMPLOYEE_B: employee}
    res, running = stages.stage_boot(paths, port, work, 300, None, identities)
    stage_log.append(res.to_json())
    if not res.ok:
        report.update(failed=res.stage, error=res.detail[:3000])
        return report
    try:
        keys = dict(running.user_keys, admin=running.api_key)
        app = open_app(running.base_url, keys, model)
        outcome = business.run_checks(case, app, override)
        outcome["binding"]["roles"] = {"manager": manager, "employee": employee}
        report.update(outcome)
    finally:
        running.stop()
        if not keep:
            shutil.rmtree(work / "Output", ignore_errors=True)
    return report


def open_app(base_url: str, keys: dict, model: dict) -> "business.App":
    admin = keys["admin"]

    def get(path):
        status, body = probes.http_call(base_url, "GET", path, None, admin)
        return body if status == 200 and isinstance(body, dict) else {}

    queries, flows = [], []
    for path in get("/v3/api-docs").get("paths") or {}:
        parts = path.split("/")
        if len(parts) == 4 and parts[2] == "queries":
            queries.append(parts[3])
    flows += [str(f.get("name")) for f in model.get("flows") or [] if f.get("name")]
    manifest = get("/npdev-business-ui/generated-ui-manifest.json")
    concepts = business.concepts_from_metadata(get("/api/admin/runtime/metadata/concepts"),
                                               get("/api/admin/runtime/metadata/fields"), model, manifest)
    return business.App(base_url, keys, concepts, model, manifest, queries, flows)


def _print_report(report: dict) -> None:
    if report.get("failed"):
        print(f"{report['case']}: the app did not get past '{report['failed']}': {report['error'][:600]}")
        return
    print(f"{report['case']}: {report['passed']}/{report['total']} behaviours ({report['unbound']} unbound)")
    for item in report["behaviours"]:
        print(f"  {item['state']:<8}{item['id']:<32}{item['detail'][:230]}")
    for error in report.get("checkerErrors") or []:
        print("  CHECKER ERROR", error)
    print("  binding:", json.dumps(report["binding"], ensure_ascii=False))


def cmd_check(args) -> int:
    run = Path(args.run).resolve()
    work_root = Path(args.work).resolve() if args.work else stages.build_root() / "ai-bench" / "business-work"
    failed = 0
    for case in load_cases(args.case):
        folder = run / case["id"]
        if not (folder / "model.json").exists():
            print(case["id"], "has no model.json")
            continue
        override = _read(folder / "bind.json") if (folder / "bind.json").exists() else {}
        port = args.port or stages.free_port()
        report = build_and_check(case, folder, "model.json", work_root / f"{run.name}-{case['id']}", port, override,
                                 args.keep, args.reuse)
        _write(folder / "result.json", report)
        _print_report(report)
        failed += bool(report.get("failed"))
    return 1 if failed else 0


def cmd_prove(args) -> int:
    """One hand-written (or already answered) model against one case, no AI."""
    case = load_cases([args.case_id])[0]
    model = Path(args.model).resolve()
    out = Path(args.out).resolve()
    out.mkdir(parents=True, exist_ok=True)
    override = _read(Path(args.bind)) if args.bind else {}
    work = stages.build_root() / "ai-bench" / "business-work" / f"prove-{out.name}"
    report = build_and_check(case, model.parent, model.name, work, args.port or stages.free_port(), override, args.keep,
                             args.reuse)
    _write(out / "result.json", report)
    _print_report(report)
    return 1 if report.get("failed") else 0


# ---------------------------------------------------------------------------------------------
# the table
# ---------------------------------------------------------------------------------------------

def summarize(run: Path) -> dict:
    ledger = _ledger(run)
    rows = []
    for case in load_cases():
        folder = run / case["id"]
        rounds = [n for n in (_rounds(folder) if folder.exists() else []) if (folder / f"round-{n}" / "reply.txt").exists()]
        first = _read(folder / "round-1" / "ingest.json").get("outcome") if (folder / "round-1" / "ingest.json").exists() else None
        result = _read(folder / "result.json") if (folder / "result.json").exists() else {}
        declared = None
        if (folder / "npdev-submission.json").exists():
            declared = _read(folder / "npdev-submission.json").get("couldNotExpress")
        calls = [x for x in ledger if x.get("case") == case["id"] and x.get("ok")]
        built = bool(result) and not result.get("failed")
        missed = [x["id"] for x in result.get("behaviours") or [] if x["state"] != "pass"]
        if result and not built:
            missed = [x["id"] for x in case["behaviours"]]
        rows.append({
            "case": case["id"], "title": case["title"], "behaviours": len(case["behaviours"]),
            "answers": len(rounds), "firstOutcome": first, "validFirst": first == "READY",
            "appBuilt": built,
            "passed": result.get("passed", 0), "unbound": result.get("unbound", 0),
            "failed": missed,
            "declaredCouldNotExpress": declared,
            "tokens": sum((x.get("inputTokens") or 0) + (x.get("outputTokens") or 0) for x in calls),
            "scored": bool(result),
        })
    return {"run": str(run), "calls": len(ledger), "callsAnswered": sum(1 for x in ledger if x.get("ok")), "cases": rows}


def cmd_score(args) -> int:
    summaries = [summarize(Path(d).resolve()) for d in args.run]
    for s in summaries:
        _write(Path(s["run"]) / "summary.json", s)
        print(f"\n{s['run']}  (AI calls: {s['callsAnswered']} answered of {s['calls']})")
        print(f"{'case':<14}{'answers':>8}  {'valid 1st':<10}{'app':<5}{'behaviours':<12}{'tokens':>8}  title")
        for r in s["cases"]:
            score = f"{r['passed']}/{r['behaviours']}" if r["scored"] else "not run"
            print(f"{r['case']:<14}{r['answers']:>8}  {str(r['validFirst']):<10}{'yes' if r['appBuilt'] else 'no':<5}"
                  f"{score:<12}{r['tokens']:>8}  {r['title']}")
        done = [r for r in s["cases"] if r["scored"]]
        print(f"TOTAL {sum(r['passed'] for r in done)}/{sum(r['behaviours'] for r in done)} behaviours over "
              f"{len(done)} scored case(s); a case with no app scores 0 of its behaviours")
    if len(summaries) == 2:
        before, after = summaries
        print("\nbehaviour changes (first run -> second run):")
        for a, b in zip(before["cases"], after["cases"]):
            if a["scored"] and b["scored"]:
                now_ok = sorted(set(a["failed"]) - set(b["failed"])) if b["appBuilt"] else []
                broke = sorted(set(b["failed"]) - set(a["failed"])) if a["appBuilt"] else []
                print(f"  {a['case']}: +{', '.join(now_ok) or '-'}  -{', '.join(broke) or '-'}")
    return 0


def cmd_measure(args) -> int:
    """The whole measurement: compose, ask, repair until every case is answered or gave up, build, check, score.
    With --before, the models saved by an earlier run are also built on TODAY's platform (no AI call), so that what
    the text changed can be told from what the platform changed. A stop (busy model, quota) keeps everything saved:
    the same command goes on from there."""
    run = Path(args.run).resolve()
    cmd_compose(args)
    cases = [c["id"] for c in load_cases(args.case)]
    for _ in range(args.max_rounds):
        code = cmd_ask(args)
        if code:
            print("stopped before every case was answered; run the same command again later (exit", code, ")")
            return code
        cmd_ingest(args)
        if not any((run / c).exists() and _pending(run / c) for c in cases):
            break
    cmd_check(args)
    if not args.before:
        return cmd_score(argparse.Namespace(run=[str(run)]))
    before, again = Path(args.before).resolve(), run / "before-models"
    for case in cases:
        for name in ("model.json", "npdev.lock", "bind.json", "npdev-submission.json", "result.json"):
            source = before / case / name
            if source.exists() and (name != "result.json" or _read(source).get("failed") == "no-model"):
                _write(again / case / name, source.read_text(encoding="utf-8"))
    cmd_check(argparse.Namespace(**{**vars(args), "run": str(again)}))
    print("\n=== as measured then -> after")
    cmd_score(argparse.Namespace(run=[str(before), str(run)]))
    print("\n=== the same earlier models on today's platform -> after (only the text differs)")
    cmd_score(argparse.Namespace(run=[str(again), str(run)]))
    return 0


def make_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)
    for name, fn in (("compose", cmd_compose), ("ask", cmd_ask), ("ingest", cmd_ingest), ("check", cmd_check),
                     ("score", cmd_score), ("prove", cmd_prove), ("measure", cmd_measure)):
        p = sub.add_parser(name)
        p.set_defaults(fn=fn)
        if name == "score":
            p.add_argument("--run", nargs="+", required=True)
            continue
        if name == "prove":
            p.add_argument("--model", required=True)
            p.add_argument("--case", dest="case_id", required=True)
            p.add_argument("--out", required=True)
            p.add_argument("--bind")
        else:
            p.add_argument("--run", required=True)
            p.add_argument("--case", action="append", help="only this case id (repeatable)")
        if name in ("compose", "ingest", "measure"):
            p.add_argument("--cli-root", help="another copy of the repository whose `npdev ai relay` to use")
        if name == "measure":
            p.add_argument("--before", help="the run folder to compare with")
        if name in ("ingest", "measure"):
            p.add_argument("--max-rounds", type=int, default=MAX_ROUNDS)
        if name in ("ask", "measure"):
            p.add_argument("--provider", default="gemini")
            p.add_argument("--model", required=True)
            p.add_argument("--ceiling", type=int, default=DEFAULT_CEILING, help="most calls this run folder may make")
            p.add_argument("--patience", type=int, default=0, help="how many times to wait out a busy model")
            p.add_argument("--pause", type=int, default=900)
            p.add_argument("--first-delay", type=int, default=0)
            p.add_argument("--max-tokens", type=int, default=48000)
        if name in ("check", "prove", "measure"):
            p.add_argument("--port", type=int)
            p.add_argument("--keep", action="store_true", help="keep the generated app")
            p.add_argument("--reuse", action="store_true", help="boot the app a --keep run left, without building")
        if name in ("check", "measure"):
            p.add_argument("--work", help="where to build (default <BuildRoot>/ai-bench/business-work)")
    return parser


def main(argv: list | None = None) -> int:
    args = make_parser().parse_args(argv)
    return args.fn(args)


if __name__ == "__main__":
    sys.exit(main())
