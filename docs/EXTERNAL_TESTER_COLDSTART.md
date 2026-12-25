# NPDev — External Tester Cold-Start Kit (REG-13 / REG-14 / REG-17)

> **Purpose.** A self-contained brief to hand an **independent, project-blind agent** (a fresh AI
> tool, or a person who has never seen NPDev) so it can run the three usability/reproduction tests
> that were first run in July 2026 (REG-13, REG-14 and REG-17 are DONE); the kit stays valid for repeating them with a new outsider. Copy the "Brief to paste" section below
> verbatim into a *fresh* agent session — one with **no** prior NPDev context.
>
> **Why independence is the whole point.** Every app NPDev has produced was built by the author or an
> AI they supervised. The claim "a non-engineer / a stranger can author an app from the docs" was
> unvalidated before those runs. The *friction* the outsider hits **is the result** — do not coach them, do not
> pre-load them with project knowledge, do not let them ask the author for help. A warmed-up agent
> that already knows the project proves nothing.
>
> **Automated runner (REG-234):** `npdev tester` drives this same brief through a genuinely
> independent agent — the Anthropic API directly (Tool Runner), not Claude Code, inside a disposable
> Docker container that clones the public repo itself — so it never auto-loads this repo's own
> CLAUDE.md the way any Claude Code session would. `NPDevCli/independent_tester/brief.json` is the
> machine-readable mirror of the "Brief to paste" section below; keep the two in sync by hand if you
> edit either. Manual, cost-incurring (`npdev tester --dry-run` previews the run for free) — see
> `run_tester()`'s docstring in `NPDevCli/npdev_cli.py` for the full design. The Anthropic key is the
> one stored with `npdev providers add anthropic`; spending it needs `--allow-paid` (or
> `npdev ai spend allow-paid tester`), unless `NPDEV_TESTER_ANTHROPIC_API_KEY` is set explicitly. The
> model is the first Anthropic profile bound to `tester` (`npdev ai bind tester claude`), else the
> catalogue's Anthropic default.

---

## What this closes

| Item | The claim being tested | Definition of Done |
|---|---|---|
| **REG-13** (LNCH-18) | A non-author can take an app from description → running FinalApp using the MCP toolbox + docs. | A friction log from an independent agent that authored an app it was never shown how to build. |
| **REG-14** (LNCH-22) | A newcomer can build the tutorial app from `docs/` **alone** (no AI assistance). | A friction log from following `docs/TUTORIAL_FIRST_APP.md` + the generated DSL reference with no help. |
| **REG-17** | A third party can reproduce the verification on hardware the author doesn't control. | The agent clones, builds, and runs the quality gates on its own machine (Linux ideally), logging every question it had to ask. **Now unblocked** — CI is green (REG-10) and the build is cross-platform (REG-11), so a clean clone can build. |

**Run all three in one session with the same independent agent** — they share setup and the friction
log format. Do not merge them with a project-aware session.

---

## Materials to give the agent (and nothing else)

The machine needs Java 17+, Python 3 and Git. Task C also needs PowerShell 7 for the quality gates;
whether the agent finds that out is part of the test, so do not install it in advance.

**Prepare the clone before the agent starts** (step zero, from the repository root; on Windows type
`.\npdev.bat` for `./npdev`):

```sh
./npdev setup                                     # builds NPDev's jars and the MCP tools' search index
python scripts/docs/generate_dsl_reference.py     # writes ../Build/docs/DSL_REFERENCE.md
./npdev mcp install --client claude-code          # writes .mcp.json in the current folder
```

For another AI client use `--client claude-desktop`, or `--print` and paste the block into its settings.
Start the agent from the folder that holds `.mcp.json` and check that the `npdev_*` tools are listed.

Point the agent at the repo and these files **only** — resist adding context:

- `../Build/docs/DSL_REFERENCE.md` — the model DSL reference. **Generated, not committed**: it is
  rendered from `model.schema.json` into the `Build` folder next to the clone, so it is not under
  `docs/`. Treat it as a fixed document for the rest of the session.
- `docs/TUTORIAL_FIRST_APP.md` — the guided first-app tutorial (REG-14's subject).
- `docs/GETTING_STARTED.md` — orientation.
- The MCP toolbox (`NPDevMcp` server: `npdev_search_examples`, `npdev_search_fix`,
  `npdev_check_support`, the validate→fix→generate loop) — for REG-13's AI-authoring path.
- `docs/maintainers/NON_AUTHOR_FRICTION_LOG_TEMPLATE.md` — the structured friction log to fill in.

**Do NOT give them:** this file, the open-items register, the LNCH-1 plans, the retrospective, or any
"here's how it really works" summary. If they can't find it in the four docs above + the tool output,
that gap **is** a finding.

---

## Brief to paste into the fresh agent

> You are evaluating a low-code platform called NPDev that you have never seen. Your job is to be an
> honest first-time user and record exactly where you get stuck — the friction is the deliverable, not
> a working app. Do three things, in order, and keep a running friction log using the template at
> `docs/maintainers/NON_AUTHOR_FRICTION_LOG_TEMPLATE.md` (one entry per point of confusion, dead end, or
> assumption you had to make):
>
> **Task A — Author an app with the tools (REG-13).** Using only the NPDev MCP tools and the docs in
> `docs/`, take this app from description to a running FinalApp: *"a simple issue tracker — issues have
> a title, description, status (open/closed), and an assignee; users can create, list, edit, and close
> issues."* Do not read the platform's source, plans, or internal notes. When something is unclear, log
> it and make your best guess rather than asking anyone.
>
> **Task B — Build the tutorial from docs alone (REG-14).** Follow `docs/TUTORIAL_FIRST_APP.md` and
> the DSL reference (`../Build/docs/DSL_REFERENCE.md`, next to the clone) to build the tutorial app
> **without** using the MCP tools to fill gaps — docs only. Log every place the docs were ambiguous,
> wrong, out of date, or assumed knowledge you didn't have.
>
> **Task C — Reproduce the verification (REG-17).** Clone the repo fresh onto your own machine
> (Linux/macOS if you have it — that's the real test), and get the quality gates to run. Start from
> the docs; log every question you had to ask, every command that didn't work first try, every
> platform assumption you hit. You do NOT need every gate green — you need an honest record of what a
> stranger on unknown hardware runs into.
>
> Deliver: the three friction logs. Do not summarize them as "it went fine" — specific friction points
> only. If a task was genuinely frictionless end to end, say exactly which steps and why.

---

## After the run

Feed the friction logs back as **new, dated ledger items** under `ledger/items/` (one per real
finding; `ledger/items/*.yml` is the schema'd source of truth — the old markdown registers,
`docs/LAUNCH_READINESS_GAPS.md` and `docs/NPDEV_OPEN_ITEMS_REGISTER.md`, were removed 2026-08-11 and
git history keeps them). Do not silently fix them mid-session; the record of what a stranger hit is
the value. (REG-13, REG-14 and REG-17 are already DONE; record a repeat run as new evidence.)

*Companion: `docs/maintainers/NON_AUTHOR_FRICTION_LOG_TEMPLATE.md` (the log format).*
