# AI providers: how NPDev knows, reaches and pays for an AI model

Every NPDev feature that calls an AI model uses one configuration, one key store and one client:

| Feature | Uses |
|---|---|
| the Manager's Prompter, Scrap assistant | `npdev ai complete` / `npdev ai generate-routine` |
| the authoring benchmark (`scripts/ai/bench`), the external review, `npdev tester` | the same client |
| a generated app (`externalAi` prompts, the Telegram/WhatsApp assistant) | the `external-ai-http` adapter, built from the same catalogue |

No feature ships a key, and nothing sends a prompt until you configure a provider that has a key, or a
local LLM that needs none.

## The configuration: providers, models, presets, bindings

Two files, one schema (`schemas/ai/ai-config.schema.json`, `npdev-ai-config.v1`):

- **Shipped catalogue:** `NPDevCli/ai-providers.json`, which lists what NPDev knows. It holds providers
  (endpoint, protocol, auth style, key variable), curated models with prices in USD per million tokens,
  the default presets and which feature uses which preset.
- **Your overlay:** `~/.config/NPDev/ai.json`. On Linux this honours `$XDG_CONFIG_HOME/NPDev/`; on
  Windows it is `%APPDATA%\NPDev\ai.json`. `NPDEV_AI_CONFIG` overrides the path. It holds your own
  providers, models and presets, plus field-by-field changes to shipped entries. Your entry always
  wins, and `disabled: true` hides an entry without deleting it. The overlay lives on your machine and
  never goes in a repository.

Neither file ever holds a key.

| Term | Meaning |
|---|---|
| provider | an endpoint plus one of three protocols: `openai-chat`, `anthropic-messages`, `gemini-native` |
| model | a provider's model, with its price, context size and effort levels |
| preset | a provider, a model, an effort and a token limit, optionally followed by fallback presets tried in order |
| binding | the presets a feature uses (`prompter`, `scrap-assistant`, `bench`, `review`, `tester`, `app:<name>`) |

Edit it with `npdev ai` (`providers`, `models`, `presets`, `bind`, `reset`, `validate`), or in the
Manager's **AI Providers** tab, which runs the same commands. `npdev ai detect` finds local LLM servers
(Ollama, LM Studio, llama.cpp, vLLM, Jan), and `npdev ai detect --add` records them as keyless local
providers. `npdev ai models refresh <provider>` reads a provider's own model list.

Adding an OpenAI-compatible provider, such as a self-hosted server, needs no code: add it to your
overlay. A provider speaking a fourth protocol needs a client in `npdev_ai_client.py` **and** in
`ExternalAiCatalogue.PROTOCOLS`. Twin-pair rule `ai-protocols-three-place` fails the gate when one of
those three places lacks a protocol id that another one has.

## Providers NPDev ships

Checked against each provider's own pages, and by calling its public endpoints, on 2026-12-06. Limits and free
model lists change without notice: `npdev ai models refresh <provider>` is the truth for model ids, and a figure
older than a month deserves a second look.

| Provider | Kind | Key | What is free | Generated apps |
|---|---|---|---|---|
| `gemini` | free | yes | Google's free-tier models (`gemini-4-hydrogen`, the `3.8`/`3.6` flash and the flash-lite models). Google publishes no per-model limits, and the free tier may train on your prompts | yes |
| `groq` | free | yes | `gpt-oss-120b`, `gpt-oss-20b`, `qwen3.8-27b`, with per-minute and per-day token limits | yes |
| `nvidia` | free | yes | the developer tier; a model that `/models` lists can still answer 404 for your account. A key needs a verified phone number, and the forum shows verification failing for several countries (help@build.nvidia.com does it by hand) | yes |
| `openrouter` | free | yes | only model ids ending `:free` | yes |
| `zai` | free | yes | GLM-4.7-Flash, GLM-4.5-Flash and GLM-4.6V-Flash; an id not ending `-flash` is billed | yes |
| `cohere` | free | yes | a trial key: 1,000 calls a month, and Cohere forbids production use of it | no |
| `requesty` | free | yes | four chat models priced at zero (`nvidia/nemotron-3.5-lightning-30b-a3b`, `nvidia/nemotron-3-ultra-550b-a55b`, `nvidia/nemotron-3-nano-omni-30b-a3b-reasoning`, `google/gemma-4-31b-it`) sharing 200 requests a day per organization, "free for now"; no card. Any other id is billed. `google/gemma-4-31b-it` is the last door of the `fast` fallback chain (preset `fast-requesty`) | no |
| `gonka` | free | yes | at least 1M tokens a month on the 1st (unused ones expire; the broker may change or end it), a verified mobile number and no card. The network hosts that run the models are separate parties | no |
| `kilo` | free | no | one model, the alias `kilo-auto/free`, which Kilo itself rotates over its current free models (200 requests an hour per IP). Every free Kilo model may train on prompts, so it takes synthetic data only | no |
| `freellmapi` | free | yes | a third-party gateway YOU run on `127.0.0.1:3001` that stacks several free tiers behind one local token; NPDev never installs, starts or detects it, and no shipped preset or binding uses it. Which provider answers is the gateway's choice, so it takes synthetic data only, and its route `auto` is never a fair arm of a benchmark. NPDev has not run it end to end (a pilot is planned) | no |
| `ollama` | local | no | your own machine | yes |
| `anthropic`, `openai`, `cerebras`, `mistral` | paid | yes | nothing: a paid opt-in is needed. Cerebras ended its free tier in July 2026 (a one-time $5 credit, with a card, valid 30 days). Mistral has no free API: its Free mode includes only Vibe usage, and an API call answers HTTP 402 (code 2314, "You need a subscription to access this API") until pay-as-you-go credit or a paid plan exists; the old Experiment plan is no longer documented (checked 2026-12-20). NPDev does not use Mistral (owner, 2026-12-20) | yes |
| `deepseek` | paid | yes | nothing | no |

A provider that needs no key (`kilo`) is never in a shipped binding or fallback chain: a prompt leaves your machine
only for a provider you keyed. It is marked `"dataUse": "synthetic-only"`, and that is enforced, not advice: only the
`bench` feature, or a call that passes `--synthetic-data` (or `synthetic=True` in code), may reach it, and a binding of
any other feature to it (directly or through a fallback) is a catalogue error. The same rule applies to a keyless hosted
provider you add yourself. NPDev calls only the alias `kilo-auto/free`, never a concrete `:free` id, because Kilo's
free ids vanish without notice (one added on 2026-12-06 was gone a day later); the model that actually answered is
logged as `resolvedModel` in the usage record (the body's `model`, or, when a router names it in a response header such as
`X-Routed-Via: <platform>/<model>`, that header: it wins). Give the alias at least 1024 output tokens: it may route to a reasoning
model that spends a small limit before writing anything. Do not make it the last target of a chain: a 429 without
rate-limit headers would be waited out for about 15 minutes.

### Does the provider train on your prompts?

Every provider in the catalogue carries `trainsOnPrompts`: `true` when its own terms say it uses prompts (Google's free
tier and Kilo's free models: Kilo's own model list marks every free model
`mayTrainOnYourPrompts`), `false` when they say it does not (the paid Anthropic and OpenAI APIs, and anything
on your own machine), and `"unknown"` when NPDev has not read a clear answer. **Treat `"unknown"` as `true`.** A
provider you add yourself and leave without the field is `"unknown"`, except a local one, which is `false`. The Manager
shows it as a small chip on each KEYS row and lists, under each feature in USES, the providers its fallback chain
reaches that are known to train. The catalogue records what a provider's terms say, not what it does: re-read the terms
before you send anything personal, and send nothing private to a provider marked `true` or `"unknown"`.

### Free tiers NPDev does not ship

| Service | Why it is not in the catalogue |
|---|---|
| Cloudflare Workers AI (10,000 Neurons a day) | The URL carries your account id, `https://api.cloudflare.com/client/v4/accounts/<ACCOUNT_ID>/ai/v1` with a bearer token, so no shipped entry can be complete. Add it to your `ai.json` as an `openai-chat` provider, then `npdev ai models refresh cloudflare` |
| OVHcloud AI Endpoints | Documents 2 anonymous requests a minute per IP and model, but on 2026-12-06 its answers carried `x-ratelimit-limit-year: 1` and refused every model after its first answer, until the end of the year |
| SambaNova | A one-time credit, not a recurring free tier |
| Hugging Face, GitHub Models, Ollama Cloud | The free plans ended in 2026 |

## Keys

`npdev providers` owns the keys. It keeps them in the OS store: DPAPI on Windows, the Secret Service
(desktop keyring) on Linux. Each key is found in this order:

1. the environment variable named by the provider's `keyEnvVar`, for example
   `NPDEV_EXTERNALAI_GEMINI_API_KEY` (CI or a one-off override);
2. the OS store (`npdev providers add <id>`, or **Add key…** in the Manager).

A second account of the same provider uses `<VAR>_<ACCOUNT>` and the store entry `<id>:<account>`. No
command prints a key back. Listings say only where a key would come from: `env`, `vault`, `missing` or
`none-needed`.

## Users and profiles: one set of keys per user

A **profile** is a TYPE of user, defined by what that kind of user is for: `pack`, `app`, `check`, `seed`, `tester`, and
whatever else you need. It holds the AI **roles** (a feature name: `bench`, `prompter`, `scrap-assistant`, `review`,
`tester`) whose work that kind of user pays for, and may carry a default working mode.

A **user** is one person or account: a display name, an e-mail, its own provider keys and, optionally, a working mode.
A user belongs to ONE profile, or to none -- a **generic** user holds no role and is used only when you choose it. Keys
belong to users, never to profiles, and every user has its own usage record, so two kinds of work never draw on the same
free quota by accident. A machine that builds packs and apps works well with four profiles and one user each:

| Profile | For | Roles | Its user's keys live in |
|---|---|---|---|
| `pack` | authoring packs; the bench | `bench` | the OS store |
| `app` | building apps; the prompter and the scrap assistant | `prompter`, `scrap-assistant` | the OS store |
| `check` | review and test calls | `review`, `tester` | the OS store |
| `seed` | Mockuper, which writes the demo data | none (Mockuper is another program) | Mockuper's `.env` |

```
npdev ai profiles add <profile> [--name N] [--purpose "..."] [--mode M]   # a type of user
npdev ai profiles set <profile> [--name N] [--purpose "..."] [--mode M | --clear-mode]
npdev ai profiles remove <profile> [--detach]    # refused while it has users; --detach makes them generic
npdev ai profiles assign <profile> <role>        # the keys of that profile's users pay for the role
npdev ai profiles unassign <role>                # hands the role back to the main key
npdev ai users add <user> [--profile <p>] [--email <e>] [--key <provider>]...   # hidden prompt for each key
npdev ai users set <user> [--name N] [--email <e> | --clear-email] [--profile <p> | --generic] [--mode M | --clear-mode]
npdev ai users key <user> <provider>             # stores or replaces one key of an existing user
npdev ai users import [file] [--check] [--template] [--add-missing] [--no-wipe] [--skip-existing]   # many keys at once from one JSON file
npdev ai users remove <user>                     # its stored keys stay in the OS store
npdev ai users use <user>                        # every call on this machine uses it (NPDEV_AI_USER overrides, per shell)
npdev ai users report [--key-hint]               # every user and profile: services, where each key comes from, models
npdev ai usage --by user                         # per user: calls, success rate, seconds, retries, time spent waiting
```

**Many keys at once.** `npdev ai users import --template` writes an empty `keys-import.json` (next to `users.json`, outside
any repository) with one block per user and one slot per provider; `NPDevCli/ai-keys-import.sample.json` is a sample for four
users. Fill in the keys, then `npdev ai users import`: every entry is checked first (an unknown user or provider, a placeholder
or a key that looks wrong stores nothing, and the same key text for two users of one provider is refused, because a free quota
belongs to the account), each key is stored in the OS store and read back, and the imported keys are blanked in the file
(`--no-wipe` keeps them). A user block with `"_store": "mockuper-env"` (the `seed` profile in the template) writes the
keys to Mockuper's `.env`, where the seeder's keys live (that block also takes `sambanova`, which only Mockuper reads and
which is not in the catalogue above). When the catalogue gains a provider, `npdev ai users import --add-missing` adds its empty
slot to the file you already have, changing nothing in it. No key is ever printed.

A call picks its key in this order: the account named on the call, the active user, the users of the profile that holds
the call's role, the account of the AI preset, and last the provider's main key. One call is paid by exactly one account
(see **One task, one account** below): a profile with several users cannot pay for its role until the person picks one
(`NPDEV_AI_USER=<user>`, `npdev ai users use <user>` or `--account <user>`), and a user past its quota never hands the
call to another user. An active user that does not exist is an error and never falls back to the main key, which
would spend somebody else's quota; the same holds for a role whose profile has no user yet. **A role held by a profile
whose users have no key for any provider in the chain fails** (a target without a key is skipped, and when every target
is skipped the call stops with a message naming the provider and the account, and the command to store the key);
`npdev ai profiles unassign <role>` hands the role back to the main key.

**In the Manager**, the AI screen (**AI SETUP**) is kept light: the long explanation is folded under *How this works*, and
there are two main tabs, **USERS** and **KEYS**, that share one user selector (MODELS, PRESETS and USES sit under
*ADVANCED*). USERS shows a button for the main key and one for each user (with its profile and how many keys it has
saved), then ONE card for the picked user: profile, e-mail, the providers it has a key for and what it is used for, with
the next step as the main button (**Add a key…**, or **Manage keys…** once it has one). **Edit** and **New user** open a
form that closes on Save or Cancel; a new user needs only a name (its id is made from it; the id and the working mode
are under *More options*). The profiles (types of user) are folded under *Profiles*. The Manager may do everything
`npdev ai users` and `npdev ai profiles` do, except show a key back. KEYS lists the providers for the picked user with
one main button per row (**Add key…** / **Replace key…**, **Get a key**, **Test**) and **Remove key** under *More*; they
act on that user's own key only, and a paid provider says so in plain words. Providers the picked user already has a key for
come first; paid providers with no key are hidden until **Show paid providers** is pressed. The Manager reads `npdev ai users report` and
writes keys through `npdev providers add|remove|test --account <user>`, the same vault entry `npdev ai users key` writes.
Finding local AIs, adding your own provider and **Use in a generated app** (offered only for the main key) are folded
under *More* in the KEYS form.

`npdev ai users report` never prints a key. With `--key-hint` it adds the first four and the last four characters of
each stored key (`AIza ..... x9Qz`), only for a key of 24 or more characters, so that two keys of one provider can be
told apart. The hint is off by default, and the Manager never asks for it. Mockuper has the same listing for the
`seed` user: `mockuper providers profiles [--mostrar-chave]`.

The log (`ai-usage.jsonl`) records, per call, the account that paid, the seconds it took, how many times it was
retried and how long it waited for a limit to lift, never a prompt. `npdev ai usage --by user` summarises it.

A free tier is limited per account (or project), not per key: a second key of the same account shares the same
quota. So each user is one person with its own accounts: its **e-mail** is a label (never a password) naming
the account it signs up with at every provider, `users report` shows it beside the user, and NPDev refuses the
same e-mail on two users. A key stored for a user must come from that user's own account; read each
provider's terms before opening several accounts at one provider.

### One task, one account

Several users exist so that DIFFERENT work has its own quota, never so that one piece of work can be stretched across
several free quotas. Providers read the second as abuse of the free plan, and it is wrong whatever the provider says
(owner rule, 2026-12-08 for the seeder, widened to every AI call and to the bench on 2026-12-20).

1. **One call, one account.** The account that pays is fixed before the call. A call that fails, hits a daily limit or
   gets a 429 is never retried on another user's account; the code has no path that reads another account's key after
   a failure (`NPDevCli/tests/test_users.py`, `test_a_quota_error_never_hands_the_call_to_another_users_account`).
   Moving to another MODEL or another PROVIDER with the same user is fine.
2. **One run, one user.** A batch (a bench run, a seed batch) uses one user from its first call to its last. Pick it
   before the run starts: `NPDEV_AI_USER=<user>`, and look first with `npdev ai users report` and
   `npdev ai usage --by user` which user still has quota (looking is not reacting: the choice is made before any call).
3. **Similar work for the same model stays on one account.** Tasks of a similar nature and context sent to the same model
   are never split across accounts to multiply a quota. Dividing work between users is a plan made up front, by model or
   by kind of work (user A: model X on the authoring cases; user B: model Y, or the review cases), written before the first call.
4. **A move is the owner's order.** One task moves to another user only when the owner says so, one task at a time,
   with the reason written down (the seeder's `--assign PACK=USER --assign-why "..."` is the model of it).
5. **A profile with several users does not pay by itself.** `resolve_accounts` refuses it with the way out in the message,
   so the choice is never silent.
6. **The bench checks the plan before its first call.** The division of rule 3 is a file, `<BuildRoot>/ai-bench/division.json`
   (`npdev-bench-division.v1`: `batch`, `assignments[{model, cases, user, why}]`, `exceptions[]`), and
   `scripts/ai/bench/division.py` is the check that `run_bench.py run`, `relay_f4_arm.py` and the part-5 runner call
   before any model call. It resolves the paying user exactly as the client does (`NPDEV_AI_USER`, else the machine's
   active user, else the owner of the `bench` role) and **refuses the run (exit 2)** when there is no plan, the model or
   a case is not in it, the user differs from the plan, the run folder already ran as another user, or another run of the
   same model and cases ran as another user. It prints `DIVISION: <model> -> <user> (batch ...)`, writes `run.json` in the
   run folder and stamps `account` on every cell. An owner's move of ONE run is
   `--assign MODEL=USER --assign-why "reason"` (appended to `exceptions`, the reason is mandatory). A model name in the
   plan is `provider:model` or the bare model id; only the first model of a failover chain is checked (the account is the
   same for the whole chain). `--dry-run` and the fake, local and Claude CLI backends pay no account and need no plan.
   Tests: `scripts/ai/bench/test_division.py`.

## Spending

- A **paid** provider or model is refused unless the calling feature has opted in, with
  `npdev ai spend allow-paid <feature>` or the **Paid** box in the Manager's Uses view. A direct
  `npdev ai complete` or `test` call can opt in with `--allow-paid` instead.
- Under a **monthly cap** -- **$10 by default**; change it with `npdev ai spend cap <usd>`, or `off` for
  no cap -- a paid call is refused once this month's estimate reaches the cap. A paid model with no
  known price is also refused, because the cap could not be enforced for it.
- Every call is appended to the **usage log** (`ai-usage.jsonl` next to your `ai.json`;
  `NPDEV_AI_USAGE_LOG` overrides the path). The log records the feature, provider, model, tokens,
  estimated USD and time, never a prompt. `npdev ai usage` summarises it.

## Generated apps

- A model opts in with `externalAi`: `egress` plus `vendors`. Every vendor must be a catalogue provider
  marked `appVendor`, or one of the model's own `externalAi.providers` (below). An unknown id is a
  validation error that names the known ones. A prompt on a
  local LLM server (`ollama`) validates with a warning, because a deployed app reaches it only if the
  server runs on the app's own host.
- A prompt (`externalAi.prompts[]`) names either a `vendor` (optionally with a `model`) or a catalogue
  preset such as `fast` or `claude` (the model field is still spelled `profile`, here and in `agentAccess`, and
  `npdev.externalai.prompt.<prompt>.profile` below: in a model it always names a preset, never a user profile).
  The generator resolves a preset to its provider, model and
  effort, and that provider must still be listed in `vendors`. A preset's fallback list is not used:
  an app calls one vendor per prompt. `effort` (`low` / `medium` / `high`) overrides the preset's. It
  is sent only to a vendor that has such a setting (Anthropic) and dropped for the others. The audit
  row of each call records the preset and the effort.
- The `external-ai-http` jar bundles the shipped catalogue as `npdev/ai-providers.json`. The app builds
  one vendor profile per app vendor from it and calls the catalogue's default model unless a prompt
  names one. Your overlay is **not** bundled: a generated app sees only shipped providers, plus the
  ones its own model declares.
- **An app's own endpoint** (owner decision D4: the operator vouches for it), such as a company gateway
  or a self-hosted OpenAI-compatible server, is declared in the model, so the app stays reproducible from
  its model alone:

  ```json
  "externalAi": { "egress": "apiEnabled", "vendors": ["acme-gw"], "providers": [
    { "id": "acme-gw", "protocol": "openai-chat", "baseUrl": "https://ai.acme.example/v1",
      "defaultModel": "acme-large", "price": { "in": 0.5, "out": 1.5 } } ] }
  ```

  `protocol` is `openai-chat`, `anthropic-messages` or `gemini-native`. `baseUrl` must be https, or
  plain http only to a loopback host, and must not carry a query, a fragment or credentials. The id may
  not be any shipped catalogue id. The key is always `NPDEV_EXTERNALAI_<ID>_API_KEY` (here
  `NPDEV_EXTERNALAI_ACME_GW_API_KEY`), and `needsKey: false` makes the provider keyless. There is no
  field to name a key variable, so a model cannot aim its endpoint at another provider's key or at any
  other secret. `price` is USD per million tokens for every model of the provider. A provider declared
  in your own `ai.json` with the same id lends its stored key to `run-env` and the Manager's Start.
- **Keys.** The app reads the same `NPDEV_EXTERNALAI_<ID>_API_KEY` variables, with
  `NPDEV_EXTERNALAI_PROVIDER=http` selecting the real adapter. Without it the app answers from an
  offline stand-in. Two ways to get them in:
  - **On your machine, no key file.** The Manager's **Start** button (`npdev monitor ops run-finalapp`)
    passes the keys of the app's own vendors from your key store into the app's process. From a
    terminal: `npdev providers run-env --app <dir> -- pwsh -File <dir>/_ops/Start-App.ps1` (vendors
    default to the app's `externalAi.vendors`, read from its compiled model; `--provider <id>` names
    them instead). Only names are printed or logged, never a key.
  - **Anywhere else (a server, a service, Docker):** `_ops` loads `<app>/secrets/agent-proxy.env`. Write
    its managed block with `npdev providers export-env --app <dir> --provider <id>...`, or with the
    button in the Monitor inspector's **AI providers** section. The file is loaded after the store
    keys, so a line in it wins.

  The inspector section shows, per vendor, where the app's key will come from
  (`npdev ai app --app-dir <dir> --model <model.json>`).
- **Operator properties:**
  - `npdev.externalai.http.<id>.model` and `.apiKeyEnvVar` override the model and the key variable.
  - `npdev.externalai.price.<id>.inputUsdPerMTok` and `.outputUsdPerMTok` override the catalogue
    price. Each call is otherwise priced for the model it used. The price feeds
    `externalAi.limits.monthlyCostCapUsd`.
  - `npdev.externalai.prompt.<prompt>.profile` (a preset), `.model` and `.effort` change one prompt per call,
    without regenerating. They apply only when the model declares them in `properties[]` (type
    `string`, with the `settableAt` scopes an operator may use). Set them through `/api/properties`,
    for example per tenant. A preset replaces the vendor, the model and the effort, and an `effort`
    override still wins over it. A `model` override keeps the vendor. An unset, null or blank value
    leaves the compiled prompt alone. The vendor must still be in `externalAi.vendors`. An unknown
    preset, a preset set together with a model, or an effort other than `low` / `medium` / `high`
    denies the call (`EXTERNAL_AI_OVERRIDE_INVALID`) rather than falling back. The audit row records
    the vendor, model and effort actually used, and an `overridden` list.
- **The chat assistant** uses `NPDEV_AGENT_VENDOR` if set. Otherwise it uses the catalogue preset
  named in `agentAccess.assistant.profile`. Failing both, it uses the model's first `externalAi.vendors`
  entry (`gemini` when the model lists none). Its model is `NPDEV_AGENT_MODEL`, else the preset's model
  (only when the preset's vendor is the one in use), else the vendor's catalogue default model.
  `agentAccess.assistant.effort`, or the preset's effort, is sent where the vendor supports it.

An app's own budget (`externalAi.limits`) is enforced inside the app and is separate from the developer
spend guard above.

## Where the code is

| Concern | File |
|---|---|
| catalogue + overlay, merge and validation | `NPDevCli/npdev_ai_config.py` |
| the one client: protocols, failover, retry, spend guard, usage log | `NPDevCli/npdev_ai_client.py` |
| `npdev ai` commands | `NPDevCli/npdev_ai.py` |
| local LLM discovery | `NPDevCli/npdev_ai_discovery.py` |
| key store, `export-env`, `npdev ai app` status | `NPDevCli/npdev_providers.py` |
| generated-app vendor profiles | `NPDevKernel/adapters/external-ai-http/.../ExternalAiCatalogue.java` |
| validation of `externalAi.vendors` | `NPDevContract/dsl/.../validation/ExternalAiValidation.java` |
| the Manager tab | `NPDevManager/ui/providers.js` (calls `ai_command` / `providers_*` in `src/main.rs`) |
