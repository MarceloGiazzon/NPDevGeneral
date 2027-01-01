# Authoring with AI

NPDev's model is a JSON document with a schema and a semantic validator that rejects an invalid
spec before anything is generated — which makes it a tractable, checkable target for an AI to
author directly. There are three ways to use an AI for this: an AI client with NPDev's tools on your
computer, a plain chat AI you copy from and paste to, and an online chat AI that checks its own work
against NPDev's online service. The last one needs nothing installed: see
[Check a model online](#check-a-model-online-with-nothing-installed).

## With an MCP-capable client (Claude Code, Claude Desktop, ...)

**Claude Code has a plugin.** From a clone of this repository, inside Claude Code run
`/plugin marketplace add <path to the clone>` and then `/plugin install npdev@npdev`, and say what
app you need. It adds two skills (`/npdev:new-app`, `/npdev:run-app`), the MCP tools and a check of
`model.json` after each edit (structure only by default; set `model_check` to `full` or `off` with
`/plugin configure npdev@npdev`). On Linux and macOS also set its Python option to `python3` there.
The edit check needs `bash` (Git Bash on Windows). With the plugin, skip steps 1 to 3 below.

**1. Install.**

```sh
./npdev mcp install --client claude-code       # writes/merges .mcp.json in the current directory
./npdev mcp install --client claude-desktop    # writes/merges your platform's Claude Desktop config
./npdev mcp install --print                    # prints the config block for any other MCP client
```

This resolves the Python interpreter and `NPDevMcp/server.py`'s own absolute path for you — the
two things most likely to be wrong in a hand-written config — and never overwrites an existing
config file: if one is already there, it is parsed, backed up (`<file>.bak-<timestamp>`), and only
the `mcpServers.npdev` key is touched. If parsing the existing file fails, nothing is written; fix
it by hand or use `--print` and paste the block in yourself.

**2. Restart your client.** MCP servers are only discovered at startup.

**3. Confirm the tools are there**, then paste this opening prompt:

> I'm using NPDev, a spec-driven app generator (a JSON model → a real Spring Boot app). You have
> MCP tools available (`npdev_validate`, `npdev_generate`, `npdev_inspect_app`, `npdev_get_schema`,
> and others) — use them instead of guessing at the schema. Call `npdev_core_context` first: it
> returns the authoring contract (the eight questions to ask me before drafting anything, and the
> non-negotiable rules — exactly one `id` field per concept, `renamedFrom` for any rename, start
> with the smallest model that runs), every allowed value, and verified example models. Ask me
> those questions, draft `model.json`, validate it with `npdev_validate` and fix every error
> before generating.

**4. Use it.** Open the generated app's URL, and tell the AI what's wrong or what to add next in
plain language — "members should have a phone number", "two bookings can't share a time slot". It
edits the model, validates, regenerates. You review a running app, not JSON.

## Without MCP (a plain chat, no tool-calling)

Chat-only AI use is real and unserved by the above — not every client can call tools. The loop is
the same in substance, just relayed by hand:

1. Write the authoring context to a file and paste its contents into the chat, then describe
   what you want built:
   ```sh
   ./npdev ai context --output npdev-context.md
   ```
   It is the contract plus a reference of every allowed value and three small verified example
   models (~14 KB), the same prefix NPDev's AI bench measures. `--full` adds the interview and
   tool-loop sections an MCP agent uses; on the bench a one-shot chat passed the same prompts
   without them, at ~25 % fewer tokens.
2. The AI drafts `model.json`. Save it, then run the check yourself:
   ```sh
   ./npdev validate path/to/model.json
   ```
   If it reports shape errors, `./npdev normalize desire-paths path/to/model.json --output
   path/to/model.json` first rewrites the shapes AI authors commonly guess into canonical form and
   lists every fix on stderr -- paste that list back too.
3. Paste the JSON report back to the AI. Each diagnostic carries `path`, `message`, and
   `suggestedFix` (plus `location`, the file and line, when it can be found) — the AI does not need
   MCP to read structured errors, only your copy-paste. For a code it keeps getting wrong,
   `./npdev why <code>` prints a wrong and a fixed model to paste with it.
4. Repeat step 2-3 until `"status": "passed"`, then generate it yourself:
   ```sh
   ./npdev generate app --model path/to/model.json --config path/to/config.json --output <dir>
   ```
   See `docs/YOUR_FIRST_APP.md` for the full build/run steps after that.

**The only difference from the MCP path is who runs the commands.** The contract the AI follows
(the non-negotiables, `renamedFrom`) is identical either way — it lives in one place,
`docs/content/authoring-for-ai.yml` (rendered as `docs/ai/AUTHORING_FOR_AI.md`), served by the
`npdev_core_context` tool in one path and by `npdev ai context` in the other.

## Without MCP, the easy way — npdev ai relay

`npdev ai relay` carries the measured prompt to ANY chat AI in a browser (ChatGPT, Gemini, Claude,
Grok, Kimi, DeepSeek, Google AI Mode, ...) and reads its answer back. No API key and no MCP. The
Manager's **Use a browser AI** screen runs these same commands, so a terminal user and the Manager
send the same text and classify an answer the same way.

```sh
echo "A workshop app with customers, vehicles and work orders" > ask.txt
./npdev ai relay start --intent create --ask-file ask.txt --new-app-name workshop   # prints the prompt: paste it into a NEW chat
./npdev ai relay ingest --code K7Q2 --text-file -                                  # K7Q2 = the code in the prompt; paste the AI's reply, then Ctrl+D (Ctrl+Z, Enter on Windows)
./npdev ai relay apply --code K7Q2 --parent-dir ~/apps                             # create the app (a change names its warnings with --confirm-warning)
./npdev ai relay undo --code K7Q2                                                  # change/fix only: put the previous model back
```

Every answer ends in exactly one outcome and one next step. `READY` comes with a preview in plain
words and is applied with a backup. `NEEDS_FIX`, `TRUNCATED`, `ELIDED`, `BAD_JSON`, `PARTIAL`,
`NO_FILES` and `FILE_LINK_ONLY` come with a short message to paste into the same chat (the errors
one per line). `LIMIT_REACHED` and an AI that repeats the same mistake twice come with a
self-contained prompt for a new chat or another AI. `QUESTIONS`, `STALE_ROUND`, `WRONG_SESSION` and
`PROMPT_ECHO` mean the AI needs the person, or the wrong text was copied.

Nothing is written unless the model passes the validator and, for a change, the authoring gate: a
rename, a removal or a security change the AI did not declare is refused, and each one it did
declare needs the owner's explicit yes (`--confirm-warning <code>`, the codes are in the preview).
A removed kind of record or field also drops a table or a column, and the app's own schema guard then
refuses to start until it gets a separate, itemized acknowledgment of that data (see
`docs/SCHEMA_EVOLUTION.md`, "Acknowledging destructive changes"). The preview says so
(`needsSchemaAcknowledgment`), and the Manager, which cannot give that acknowledgment, shows such an
answer but does not offer to apply it; `relay apply` itself still writes the model, for someone who will
acknowledge the change when they deploy it.
Conversations are kept in the per-user NPDev folder (`ai-relay/<code>/`) and survive restarts:
`relay list`, `relay status --code`, `relay abort --code`; `relay targets` lists the chat AIs it knows, and
`relay stats --csv` prints one row per round (which AI, how many rounds it took, how the answer came
back) -- the rows a calibration run for a chat AI needs, read from the conversations on this computer.
An answer the AI saved as a file works
too: `relay ingest --code K7Q2 --file model.json` (or a `.zip`, which is read in memory and never
extracted).

## No money for an AI? Three paths, in this order

NPDev needs an AI model in one place only: turning a description into a model, or changing a model you
have. A generated app never needs one. If you have no paid budget, try these paths in order; each costs
nothing and each trades something away.

**1. A browser AI, with no key at all.** `npdev ai relay` (above), or the Manager's **Use a browser AI**
screen. You paste the prompt into a chat AI you already use and paste its answer back, so the limits are
those of that chat AI's free plan and there is nothing to install. Everything in the prompt goes to that
chat AI, so describe the app, never real customers or records.

**2. One free Gemini key.** Create the key at <https://aistudio.google.com/apikey> with your own Google
account. A free tier belongs to the account, not to the key, so a second key of the same account adds
nothing. Then:

```sh
./npdev providers add gemini          # hidden prompt; the key goes to the OS vault and is never printed
./npdev providers test gemini         # does the key authenticate?
./npdev ai bind prompter fast         # `fast` is Gemini first, then other free providers you have keys for
```

Google publishes no per-model limits for this tier, and its terms let it train on your prompts, so the
same rule applies: no real data in them (`docs/AI_PROVIDERS.md` has the checked facts and the other free
providers). When the quota runs out the call moves to the next preset of its chain, or fails with the
provider's message; the relay keeps working either way.

**3. A local gateway, for a laboratory only.** A third-party gateway such as FreeLLMAPI stacks several
free tiers behind one local token and speaks the OpenAI protocol, so NPDev can call it like any provider.
NPDev lists it in its catalogue as `freellmapi` (`http://127.0.0.1:3001/v1`, model `auto`) but never
installs, starts or detects it, and no shipped preset or binding uses it: you install and start the
gateway yourself, then add a preset. **NPDev has not run it end to end** (a one-hour pilot is planned),
so treat this path as an experiment, never as part of a build or a seed. The rules that keep it safe:

- Listen on `127.0.0.1` only. The gateway has no multi-user login: never expose it to a network.
- Use throwaway keys, none of them a key you use elsewhere, and revoke them when done.
- The catalogue marks it `synthetic-only` (`"dataUse": "synthetic-only"`): it hides which provider
  answered and some providers' terms call for caution, so only a call that declares its prompt carries
  no real data may use it.
- Never use its automatic route (`auto`) in the benchmark or in a seed: the model that answers changes
  silently, so the numbers measure nothing. When the gateway names the model in the `X-Routed-Via`
  response header, NPDev logs it as `resolvedModel`.

```sh
./npdev ai presets add gateway --provider freellmapi --model auto --max-tokens 4096
./npdev providers add freellmapi      # the gateway's single token, at the hidden prompt
./npdev ai test gateway               # one fixed synthetic word through the gateway
```
## Check a model online, with nothing installed

NPDev's checker is also on the web, free, with no account and no password. It is the same validator
you get with `npdev validate`, so it gives the same errors. It also warns about common mistakes in access
rules and in what the texts promise (codes that start with `LINT_`; see [`PACK_DESIGN.md`](PACK_DESIGN.md)).

**For you: a page.** Open <https://npdev-validator.npdev-app.workers.dev>, paste your `model.json` or
choose the file, and press **Validate**. If your model is split into several files, choose or drop its
whole folder. The check runs inside your browser: your model is not sent anywhere. (If it names a pack on
GitHub, your browser asks GitHub for that pack; see below.)

**For a chat AI: a connector.** Some chat AIs let you add a "custom connector" (also called an MCP
server) in their settings. Call it `Validador NPDev`, give this address, and choose no authentication:

```text
https://npdev-validator.npdev-app.workers.dev/mcp
```

Then ask, for example: "Use NPDev to write a model for a bicycle repair shop, and validate it until it
passes." The AI gets 20 of the 30 MCP tools: the ones that need neither Java nor files of your computer.
It can read the guides and every keyword (`npdev_docs`), look for examples, ready packs and fixes, validate
a model and answer questions about it. A model split into several files goes as `model` (the `model.json`)
plus `files` (the others, by name). When a file is missing, the answer names it. A reusable `pack.json` can be
checked on its own, on the page and by the connector.

Before changing a model that already has an app with data, ask what the change would do: "I want to add a
required field. What happens to the data?" The connector compares the model as it was with the model as it
will be (`npdev_impact`, `npdev_migration_diff`, `npdev_author_diff_gate`) and says whether the change is safe,
needs a default value for old records, or needs a person to decide.

**Packs that live on GitHub.** A model can name a pack by its address, with `from`. The page and the
connector read it by themselves when the repository is public:

```json
"packs": [
  { "from": "git+https://github.com/<owner>/<repo>//<folder>@<tag>" }
]
```

GitHub sees the address of the pack and nothing about your model. A private repository, another host or an
`oci://` address is not read: send that pack's files in `files` and point to them with `$ref`, or validate
on your computer.

Good to know:

- With the connector, the model you are working on goes to the service to be checked. It is not stored
  or logged. If the model is confidential, use the page or your own computer.
- Building and running the app still happens on your computer: the online tools only read and check.
- There are limits: 2 MB for the model with all its files, and 30 validations a minute.
- You can put a copy of the service on your own free Cloudflare account:
  [`NPDevContract/portable-validator/README.md`](../NPDevContract/portable-validator/README.md) says how.
  The same folder has the validator for use inside JavaScript and Python programs.

## Validate from an online AI — npdev validator

This is the same service on your own computer, for when a model must not leave it or when you have no
internet. Most people do not need it: the online one above has nothing to install or keep running.
`npdev validator serve` starts it. It takes the CONTENT of a `model.json`, runs the same
validator as `npdev validate model` and answers with a short report an AI can read: `status`
(`passed`, `warning`, `failed`), the errors first, and a `nextStep` sentence. It listens on
`127.0.0.1` only and needs the fast validator jar (`npdev doctor` / `npdev validator doctor` say if
it is missing; `scripts/runtimehost/sync-runtimehost-libs.ps1 -BuildLocalJars` stages it once).

```sh
./npdev validator doctor     # can it start? fast jar, Java, free port
./npdev validator serve      # page + REST API on http://127.0.0.1:8780 (Ctrl+C stops it)
```

**Path A — a page and a REST call (an AI that can drive a browser, and you).** Open
`http://127.0.0.1:8780/`: paste a model or drop a file and press Validate. An agent can instead
navigate to `/#model=<URL-encoded JSON>` (or `#model64=<base64url>`); the page validates by itself
and the hash never reaches the server. `/?modelUrl=<https link to a raw model.json>` makes the
browser fetch the model itself. The result is available as the console line starting with
`NPDEV_VALIDATION_RESULT`, the `<pre id="npdev-result">` text, the tab title and
`window.npdevLastResult`. An agent that can run JavaScript on that page can call
`fetch('/api/validate', {method: 'POST', body: JSON.stringify(model)})` and read the JSON.
To have an online AI write its own small client, paste this into it:

```text
Write a single self-contained HTML file (no libraries). On load, it POSTs the JSON in the
<script id="model" type="application/json"> tag to http://127.0.0.1:8780/api/validate with
Content-Type text/plain, then prints the response with
console.log("NPDEV_VALIDATION_RESULT " + JSON.stringify(json)) and shows it in <pre id="npdev-result">.
The response format: { status, summary, nextStep, diagnostics[] }.
```

That only closes the loop when the AI is a browser agent (or you paste the result back). For a plain
chat AI use Path B.

**Path B — MCP, for a chat AI that accepts a custom connector.** `./npdev validator serve --mcp`
also serves a read-only MCP endpoint at `/mcp/<secret>` (the secret lives in the Build folder;
`./npdev validator rotate-token` makes a new one). It offers six tools only: `npdev_validate`,
`npdev_core_context`, `npdev_search_examples`, `npdev_search_fix`, `npdev_check_support` and
`npdev_get_schema` — nothing that reads a file path, generates or builds. As online, every `npdev_validate`
answer also carries `LINT_*` diagnostics for access-rule and promise mistakes the validator cannot see (see
[`PACK_DESIGN.md`](PACK_DESIGN.md) § Access rules that bite). Restarting the service keeps the secret; if the
connector answers 404 from the public address, the tunnel is down, not the secret. To reach it from the
internet, run the script below; it prints the connector address to paste into the AI, and while it
runs, anyone who has that link can validate models on your computer. The script never downloads a
tunnel program, so install one yourself. **Use ngrok**: a free account gives you one address that
never changes, so you add the connector once and it keeps working. Sign up at ngrok, install it, run
`ngrok config add-authtoken <your token>` once, then run the script with `-NgrokDomain` and your
free ngrok domain; it remembers the domain, so later runs need no arguments. Without an ngrok
domain the script falls back to a `cloudflared` quick tunnel (no account), whose address changes on
every run, so the connector must be added again each time.

```sh
pwsh -NoProfile -File scripts/ai/Start-ValidatorTunnel.ps1 -NgrokDomain name-1234.ngrok-free.app   # first time only
pwsh -NoProfile -File scripts/ai/Start-ValidatorTunnel.ps1                                         # every run after
```

A model split into several files is accepted: send `{"model": ..., "files": {"fragments/orders.json": ...}}`,
drop its folder on the page, or use the `files` argument of `npdev_validate`. The built-in packs need no
file. A `config.json` is not checked. Limits: 2 MB for all the files together, 50 diagnostics per answer
(20 over MCP; `maxDiagnostics` changes it, up to 500), at most two validations at a time. The
validation journal is off, so a stranger's model never reaches your records (`--capture` turns it
back on). Each call takes about a second.

## Verifying the connection yourself

`npdev mcp install` cannot confirm your GUI client actually loaded the config — that needs a
restart and a human look. What it (and this repo's harness) verify mechanically is that the server
itself is real and answers the MCP handshake: spawn `python NPDevMcp/server.py`, send `initialize`
then `tools/list` over stdio, and get back at least 15 tools. If your client still doesn't see
NPDev's tools after a restart, that split tells you where to look: the server side is proven to
work, so the problem is the client not finding the config file this command wrote.
