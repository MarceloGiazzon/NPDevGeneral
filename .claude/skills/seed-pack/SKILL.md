---
name: seed-pack
description: Seed, refresh, redraft or audit a pack's demo/ (or a sample-app / solution meta-pack) with Mockuper through `npdev pack workshop seed`, watch the tracked job cheaply, triage it with seed-audit, and pick the next step (resume, climb-only, redraft, ask the owner for budget). Use for any seed/reseed/refresh/demo/seed-audit work in the PackWorkshop.
---

# Seed a pack with Mockuper, without wasting tokens or quota

Everything about one pack's seed lands in `Definitions/PackWorkshop/seed-ledger.jsonl`; the triage comes from `seed-audit`
(no app, no AI, no network). **One call gives both plus the running jobs:**

```bash
python scripts/ai/seed_status.py                      # jobs + last 8 ledger lines + audit of their packs
python scripts/ai/seed_status.py vet@1.0.0 telemedicine@1.0.0
python scripts/ai/seed_status.py --job <ptrackId>     # one job: state, age, last line, log path
```

Use it instead of `ptrack list` / `tail seed-ledger.jsonl` / separate `seed-audit` calls.

## 1. Before launching

- **Env.** `NPDEV_MOCKUPER_CMD=D:/WorkSpace/Mockuper/.venv/Scripts/mockuper.exe` and `PYTHONIOENCODING=utf-8` are needed.
  If `.claude/settings.json` sets them in `env`, do not repeat them on the command line.
- **Nothing heavy alongside.** No Gradle run (a parallel Gradle starves the per-pack app boot: false "consumer not booted"
  at SECURE) and no cleanup under `Build/generated-finalapps` while a seed job is in `ptrack list`.
- **Sample app (`--app app-X`): check the plan offline before the ~8 min replay.** Once the author dump says NOTHING PENDING (the AI cache is
  complete), `python -B scripts/ai/seed_invariant_check.py app-X` dry-runs the whole app from the cache (no token, no lock, ~10 s) and prints
  `VIOLATED` (a pack invariant, HTTP 422 invariant_failed), `SCHEMA` (date-time/date/enum/maxLength/minimum, 422 schema_validation) and
  `BOND-SCOPE SUSPECT` (a non-admin POST filling another pack's reference, 422 bond_target_not_found: give the table `as {"<table>": {"admin": 1}}`).
  Exit 0 = launch the real seed; 1 = fix the override first; 2 = the cache is incomplete (run the next dump round). It needs `NPDEV_MOCKUPER_CMD`
  and finds the Mockuper project's `providers.yaml` by itself (`--providers FILE` otherwise). Changing a column's `values` in an override changes
  the AI prompts that quote it: expect one more dump round.
- **Which mode** (each pack id is `<packId>@<version>`):

| Situation | Flags |
|---|---|
| No demo/ yet | *(none)* |
| demo/ exists, Mockuper plan changed (stale cache), keep yaml | `--redo --refresh` |
| Drafter/overrides changed, or a D04 `state_fill` RED | `--redo --redraft` |
| demo/ installed, only the climb failed (exit 5, "not booted") | `--climb-only` (0 AI tokens) |
| Cheap pass, no photographs | add `--no-screens` |
| Meta-pack (sample app / solution) | `--app NAME` (budget defaults to 36000) |
| Only the estimate | `--plan-only` (≤ ~1500 tokens) |

- **Budget.** Per-pack default 21600, meta-pack 36000. A bigger `--budget-tokens` is the **owner's decision**; ask with
  the plan's estimate in hand, never raise it on your own.
- **Accounts.** `--accounts <users>` divides the packs up front. A failed pack stays on ITS account. Never retry it on
  another account: that is key rotation, which is forbidden. Moving one needs `--assign PACK@V=USER --assign-why "..."`
  and the owner's order. Limits are per user + model (`mockuper users quota --json`). Never propose a per-account cap.

## 2. Launch: a tracked background job, always

From the **Bash** tool with `run_in_background: true`, through the digest runner (the hook blocks anything else):

```bash
python scripts/ai/run_digest.py --label "seed vet telemedicine refresh" -- \
  python NPDevCli/npdev_cli.py pack workshop seed vet@1.0.0 telemedicine@1.0.0 --redo --refresh --no-screens
```

Then run `python scripts/ai/seed_status.py` once to confirm the job is in ptrack.

## 3. Wait, never poll

- **Do not** loop on `sleep N; ptrack list`. Each poll re-bills the whole context.
- Block once: `ptrack wait <id> --timeout 1800 -n 5` (Bash, `run_in_background`), or a `Monitor` with an until-loop
  on the real log path (`seed_status.py --job <id>` prints it). Pair the background notification with that check:
  a completion notification is not guaranteed to fire.
- A per-pack ladder + AI run takes about 2 to 20 min. A meta-pack takes up to an hour. "running, silent 30m+" in
  `seed_status` means look at the log tail.

## 4. Triage the result

Run `python scripts/ai/seed_status.py <ids>`, then act on each line:

| Ledger / audit | Meaning | Next step |
|---|---|---|
| exit 0, status POPULATED/BROWSED, audit GREEN | done | nothing |
| audit AMBER | minor signals (codes D05, D11...) | report the codes; reseed only if the owner asks |
| audit RED D04 `state_fill` | states not filled | `--redo --redraft` |
| status BROWSED but populate SKIPPED | **NOT done** (cache miss: a false green) | find the missed `batch_tag`; `--redo --refresh` |
| exit 3 | plan refused | read the note (structural error in the draft) |
| exit 5 | climb failed, demo installed | Gradle overlap? then `--climb-only` |
| exit 6 | over the cost gate / spend watch | stop; ask the owner for `--budget-tokens <estimate + margin>` |
| exit 7 | timed out 3x, answers cached | rerun the SAME command on the SAME account. Check the `model` in cache-work first: a resume on another model reuses nothing |
| exit 8 | crashed | read the job log tail (`ptrack tail <id> -n 40`) |
| exit 75 | workshop lock busy | another seed job is running; wait for it |
| populate "Mockuper exited with code 4 ... --cache-only: resposta não está no cache" | stale cache (Mockuper prompt/plan changed) | `--redo --refresh`; for a meta-pack the miss is often in a MEMBER demo |
| "limite diário (RPD/TPD) atingido" | Mockuper's LOCAL counter | probe the provider directly before saying "quota exhausted" |

## 5. Report

One line per pack: `pack@v  status  triage  codes  tokens spent / estimate`. That is the line `seed_status` prints.
Commit seed-related code only when the whole plan is done (`clean-workspace-state` first). The demos live in the
workshop, outside the repo.
