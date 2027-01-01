"""`npdev ai providers|models|presets|bind|bindings|reset|validate` -- read and edit the AI configuration.

Every edit goes to the user's overlay (npdev_ai_config.mine_path()), never to the shipped catalogue, and is
validated against the merged view before the file is replaced: a change that would leave a preset
pointing at nothing is refused. The Manager's AI Providers tab drives these same commands with --json.
Keys are not handled here -- `npdev providers add|remove` owns them.
"""
from __future__ import annotations

import json
import os
import sys
from pathlib import Path

import npdev_ai_config as aicfg
from npdev_ai_config import AiConfigError


def _kv_pairs(values: list[str] | None, flag: str) -> dict:
    out = {}
    for item in values or []:
        name, sep, value = item.partition("=")
        if not sep or not name.strip():
            raise AiConfigError(f"{flag} expects name=value, got {item!r}")
        out[name.strip()] = value.strip()
    return out


def _csv(value: str | None) -> list[str] | None:
    return None if value is None else [v.strip() for v in value.split(",") if v.strip()]


def _model_key(text: str) -> tuple[str, str]:
    provider, sep, model = text.partition("/")
    if not sep or not provider or not model:
        raise AiConfigError(f"a model is named <provider>/<model>, got {text!r}")
    return provider, model


def _origin(config, section: str, key) -> dict:
    found = config.origin.get((section, key)) or {"source": "shipped", "overrides": {}}
    return {"source": found["source"], "overrides": found["overrides"]}


# --------------------------------------------------------------------------- listings

def provider_rows(config, key_sources: dict | None = None) -> list[dict]:
    rows = []
    for pid, entry in sorted(config.providers.items()):
        row = {**entry, **_origin(config, "providers", pid), "disabled": bool(entry.get("disabled")),
               "models": len(config.models_of(pid)), "trainsOnPrompts": config.trains_on_prompts(pid)}
        if key_sources is not None:
            row["keySource"] = key_sources.get(pid, "missing" if entry.get("needsKey") else "none-needed")
        rows.append(row)
    return rows


def model_rows(config, provider_id: str | None = None, include_inactive: bool = False) -> list[dict]:
    rows = []
    for (pid, mid), entry in sorted(config.models.items()):
        if provider_id and pid != provider_id:
            continue
        if not include_inactive and not aicfg.model_active(entry):
            continue
        rows.append({**entry, **_origin(config, "models", (pid, mid)), "active": aicfg.model_active(entry),
                     "paid": config.is_paid(pid, mid) if pid in config.providers and
                     not config.providers[pid].get("disabled") else None})
    return rows


def preset_rows(config) -> list[dict]:
    return [{**entry, **_origin(config, "presets", name), "problem": config.preset_problem(name)}
            for name, entry in sorted(config.presets.items())]


def binding_rows(config) -> list[dict]:
    return [{"feature": feature, "presets": names, **_origin(config, "bindings", feature)}
            for feature, names in sorted(config.bindings.items())]


def _key_sources() -> dict:
    """provider id -> env | vault | missing | none-needed, read without touching any key."""
    import npdev_providers

    try:
        listing = npdev_providers.list_providers(npdev_providers.Vault())
    except Exception:  # noqa: BLE001 -- a listing must still answer when the store index is unreadable
        return {}
    return {row["id"]: row["keySource"] for row in listing["providers"]}


# --------------------------------------------------------------------------- edits

def edit_provider(document: dict, args) -> dict:
    entry = {"id": args.id}
    for flag, name in (("name", "name"), ("kind", "kind"), ("protocol", "protocol"), ("base_url", "baseUrl"),
                       ("auth_style", "authStyle"), ("default_model", "defaultModel"), ("signup_url", "signupUrl"),
                       ("notes", "notes")):
        value = getattr(args, flag, None)
        if value is not None:
            entry[name] = value
    if getattr(args, "auth_style", None) is not None:
        entry["needsKey"] = args.auth_style != "none"
        entry["keyEnvVar"] = aicfg.key_env_var(args.id) if entry["needsKey"] else None
    if getattr(args, "app_vendor", None) is not None:
        entry["appVendor"] = args.app_vendor
    if getattr(args, "model_in_path", None) is not None:
        entry["modelInPath"] = args.model_in_path
    headers = _kv_pairs(getattr(args, "header", None), "--header")
    if headers:
        entry["extraHeaders"] = headers
    params = _kv_pairs(getattr(args, "query", None), "--query")
    if params:
        entry["queryParams"] = params
    return aicfg.upsert_mine(document, "providers", entry)


def edit_model(document: dict, args) -> dict:
    entry = {"provider": args.provider, "id": args.model}
    for flag, name in (("name", "name"), ("context_tokens", "contextTokens"), ("max_output_tokens", "maxOutputTokens"),
                       ("notes", "notes")):
        value = getattr(args, flag, None)
        if value is not None:
            entry[name] = value
    levels = _csv(getattr(args, "effort_levels", None))
    if levels is not None:
        entry["effortLevels"] = levels
    if getattr(args, "price_in", None) is not None or getattr(args, "price_out", None) is not None:
        entry["price"] = {"in": args.price_in, "out": args.price_out}
    entry.setdefault("enabled", True)
    return aicfg.upsert_mine(document, "models", entry)


def edit_preset(document: dict, args) -> dict:
    entry = {"name": args.name}
    for flag, name in (("description", "description"), ("provider", "provider"), ("model", "model"),
                       ("account", "account"), ("effort", "effort"), ("max_tokens", "maxTokens"),
                       ("temperature", "temperature")):
        value = getattr(args, flag, None)
        if value is not None:
            entry[name] = value
    fallback = _csv(getattr(args, "fallback", None))
    if fallback is not None:
        entry["fallback"] = fallback
    return aicfg.upsert_mine(document, "presets", entry)


def _require_provider(config, provider_id: str) -> None:
    """Known at all (a disabled provider can still be changed or re-enabled)."""
    if provider_id not in config.providers:
        config.provider(provider_id)  # raises with the list of known ids


def set_disabled(document: dict, config, section: str, key, disabled: bool) -> dict:
    if section == "providers":
        _require_provider(config, key)
        entry = {"id": key}
    elif section == "models":
        if key not in config.models:
            raise AiConfigError(f"unknown model {key[0]}/{key[1]}")
        return aicfg.upsert_mine(document, section, {"provider": key[0], "id": key[1], "enabled": not disabled})
    else:
        config.preset(key)
        entry = {"name": key}
    entry["disabled"] = disabled
    return aicfg.upsert_mine(document, section, entry)


def remove_preset(document: dict, config, name: str) -> dict:
    """A preset of your own is deleted; a shipped one can only be disabled (it comes back with every release)."""
    config.preset(name)
    if config.origin.get(("presets", name), {}).get("source") in ("shipped", "overridden"):
        raise AiConfigError(f"{name!r} is a shipped preset: use `npdev ai presets disable {name}` instead")
    aicfg.reset_mine(document, "presets", name)
    return document


def bind(document: dict, config, feature: str, presets: list[str]) -> dict:
    aicfg.check_feature(feature)
    if not presets:
        raise AiConfigError("bind needs at least one preset")
    for name in presets:
        config.preset(name)
    document.setdefault("bindings", {})[feature] = presets
    return document


# --------------------------------------------------------------------------- CLI

def add_arguments(ai_sub) -> None:
    def json_flag(p):
        p.add_argument("--json", action="store_true", help="Answer with JSON (the Manager reads this).")

    providers = ai_sub.add_parser("providers", help="List, add or change AI providers (endpoints).")
    json_flag(providers)
    psub = providers.add_subparsers(dest="ai_action")
    for verb in ("add", "set"):
        p = psub.add_parser(verb, help=("Add your own provider (custom endpoint)." if verb == "add"
                                        else "Change fields of a provider (a shipped one is overridden)."))
        p.add_argument("id")
        p.add_argument("--name")
        p.add_argument("--kind", choices=["free", "local", "paid"])
        p.add_argument("--protocol")
        p.add_argument("--base-url")
        p.add_argument("--auth-style", choices=["bearer", "x-api-key", "x-goog-api-key", "api-key", "none"])
        p.add_argument("--default-model")
        p.add_argument("--signup-url")
        p.add_argument("--notes")
        p.add_argument("--header", action="append", metavar="NAME=VALUE", help="Fixed non-secret header (repeatable).")
        p.add_argument("--query", action="append", metavar="NAME=VALUE", help="Fixed non-secret query parameter.")
        p.add_argument("--app-vendor", action=argparse_bool(), default=None)
        p.add_argument("--model-in-path", action=argparse_bool(), default=None)
        json_flag(p)
    for verb in ("disable", "enable"):
        p = psub.add_parser(verb, help=f"{verb.capitalize()} a provider.")
        p.add_argument("id")
        json_flag(p)

    models = ai_sub.add_parser("models", help="List or change the models of the providers.")
    models.add_argument("--provider", dest="provider_filter", metavar="ID", help="Only this provider's models.")
    models.add_argument("--all", action="store_true", help="Include disabled and retired models.")
    json_flag(models)
    msub = models.add_subparsers(dest="ai_action")
    for verb in ("add", "set"):
        p = msub.add_parser(verb, help="Add a model to a provider, or change its facts.")
        p.add_argument("provider")
        p.add_argument("model")
        p.add_argument("--name")
        p.add_argument("--context-tokens", type=int)
        p.add_argument("--max-output-tokens", type=int)
        p.add_argument("--effort-levels", help="Comma-separated levels it accepts; empty for none.")
        p.add_argument("--price-in", type=float, help="USD per million input tokens.")
        p.add_argument("--price-out", type=float, help="USD per million output tokens.")
        p.add_argument("--notes")
        json_flag(p)
    refresh = msub.add_parser("refresh", help="Ask the provider's server for its model list: new ones are "
                                              "recorded (not enabled), vanished ones marked retired.")
    refresh.add_argument("provider")
    refresh.add_argument("--only", help="Record only new model ids containing this text.")
    refresh.add_argument("--account")
    json_flag(refresh)
    for verb in ("disable", "enable"):
        p = msub.add_parser(verb, help=f"{verb.capitalize()} a model.")
        p.add_argument("provider")
        p.add_argument("model")
        json_flag(p)

    presets = ai_sub.add_parser("presets", help="List or change presets (provider + model + effort).")
    json_flag(presets)
    prsub = presets.add_subparsers(dest="ai_action")
    for verb in ("add", "set"):
        p = prsub.add_parser(verb, help="Add a preset, or change one (a shipped one is overridden).")
        p.add_argument("name")
        p.add_argument("--description")
        p.add_argument("--provider")
        p.add_argument("--model")
        p.add_argument("--account", help="Which stored key of the provider (<provider>:<account>).")
        p.add_argument("--effort", choices=list(aicfg.EFFORT_LEVELS))
        p.add_argument("--max-tokens", type=int)
        p.add_argument("--temperature", type=float)
        p.add_argument("--fallback", help="Comma-separated preset names, tried in order.")
        json_flag(p)
    for verb in ("disable", "enable", "remove"):
        p = prsub.add_parser(verb, help=f"{verb.capitalize()} a preset.")
        p.add_argument("name")
        json_flag(p)

    detect = ai_sub.add_parser("detect", help="Find local LLM servers (Ollama, LM Studio, llama.cpp, vLLM, Jan) "
                                              "on this machine, or on --host, and list their models.")
    detect.add_argument("--host", action="append", help="Also probe this host (repeatable). Default: loopback only.")
    detect.add_argument("--add", action="store_true", help="Record what was found as keyless local providers, "
                                                           "and point the offline preset at it.")
    detect.add_argument("--pick", action="append", metavar="PROVIDER/MODEL", help="With --add: only these models.")
    detect.add_argument("--timeout", type=float, default=1.0)
    json_flag(detect)

    app = ai_sub.add_parser("app", help="A generated app's AI vendors (externalAi.vendors) and whether it "
                                        "will find a key for each. Never shows a key.")
    app.add_argument("--app-dir", required=True, help="The generated app (the folder holding secrets/).")
    app.add_argument("--model", required=True, help="The app's model.json.")
    json_flag(app)

    bindings = ai_sub.add_parser("bindings", help="Which presets each feature uses.")
    json_flag(bindings)
    bind_p = ai_sub.add_parser("bind", help="Set the presets a feature uses, in failover order.")
    bind_p.add_argument("feature", help=f"{', '.join(aicfg.FEATURES)}, or app:<name>")
    bind_p.add_argument("presets", help="Comma-separated preset names.")
    json_flag(bind_p)

    reset = ai_sub.add_parser("reset", help="Return an entry (or some fields) to the shipped value.")
    reset.add_argument("section", choices=["provider", "model", "preset", "binding"])
    reset.add_argument("key", help="provider id, <provider>/<model>, preset name, or feature")
    reset.add_argument("--field", action="append", help="Only this field (repeatable).")
    json_flag(reset)

    validate = ai_sub.add_parser("validate", help="Check the shipped catalogue and your overlay together.")
    json_flag(validate)

    context = ai_sub.add_parser("context", help="The authoring context to paste into a chat AI that has no MCP "
                                                "tools: contract, value reference, golden models. Compact by default.")
    context.add_argument("--full", action="store_true", help="Same as --detail full: the full bundle (adds the interview "
                                                             "and tool-loop sections an MCP agent uses), ~25 %% larger.")
    context.add_argument("--detail", choices=["lean", "standard", "full", "auto"], help="How much to teach: lean = a one-shot simple "
                                                                                 "CRUD app (about a fifth of standard), standard = "
                                                                                 "the default, full = everything, auto = pick from "
                                                                                 "--ask-file's text.")
    context.add_argument("--ask-file", help="With --detail auto: what the user wants ('-' = stdin).")
    context.add_argument("--with-catalog", metavar="AREA", help="Also append the public pack catalog (one line per reusable pack, and "
                                                                "the `from` to copy) of this area (sales, finance, people, ...; 'all' = "
                                                                "every area), so the AI reuses a pack instead of re-modelling it. Needs the "
                                                                "network once; the catalog is cached.")
    context.add_argument("--output", help="Write it to this file instead of stdout.")
    json_flag(context)

    def target_flags(p):
        p.add_argument("--preset")
        p.add_argument("--feature", help=f"Resolve through the feature's binding ({', '.join(aicfg.FEATURES)}, app:<name>).")
        p.add_argument("--provider")
        p.add_argument("--model", help="With --provider (default: the provider's defaultModel).")
        p.add_argument("--effort", choices=list(aicfg.EFFORT_LEVELS), help="Override the preset's effort for this run.")
        p.add_argument("--max-tokens", type=int)
        p.add_argument("--account", help="Use this stored key of the provider (<provider>:<account>).")
        p.add_argument("--allow-paid", action="store_true", help="Permit a paid call for this direct run.")
        p.add_argument("--synthetic-data", action="store_true",
                       help="Say the prompt carries no real data: lets a synthetic-only provider (keyless Kilo) answer it.")
        p.add_argument("--timeout", type=float, default=120.0)
        json_flag(p)

    complete = ai_sub.add_parser("complete", help="Send a prompt through ONE client (failover, retry, spend "
                                                  "guard, usage log). The key never leaves this process.")
    target_flags(complete)
    complete.add_argument("--prompt-file", required=True, help="The prompt ('-' = stdin). A file, not argv: "
                                                               "a prompt on a command line shows in process listings.")
    complete.add_argument("--system-file")
    complete.add_argument("--json-schema", metavar="FILE", help="Ask for one JSON value valid against this schema.")

    test = ai_sub.add_parser("test", help="Send a one-word prompt through a preset (and its fallbacks).")
    test.add_argument("preset")
    test.add_argument("--allow-paid", action="store_true")
    test.add_argument("--timeout", type=float, default=60.0)
    json_flag(test)

    usage = ai_sub.add_parser("usage", help="What the AI calls cost: calls, tokens and estimated USD, never prompts.")
    usage.add_argument("--since", help="ISO date (default: the start of this month, UTC).")
    usage.add_argument("--by", choices=("feature", "user"), default="feature",
                       help="feature (default): calls and USD per feature; user: each user's performance "
                            "(calls, success rate, seconds, retries, time spent waiting on limits).")
    json_flag(usage)

    spend = ai_sub.add_parser("spend", help="The spend guard: which features may make paid calls, monthly cap.")
    json_flag(spend)
    ssub = spend.add_subparsers(dest="ai_action")
    allow = ssub.add_parser("allow-paid", help="Let a feature make paid calls (--off to take it back).")
    allow.add_argument("feature")
    allow.add_argument("--off", action="store_true")
    json_flag(allow)
    cap = ssub.add_parser("cap", help="Monthly USD cap across all paid calls (default $10; 'off' means no cap).")
    cap.add_argument("usd")
    json_flag(cap)

    import npdev_relay  # `npdev ai relay ...`: the browser-chat engine (prompt, ingest)
    npdev_relay.add_arguments(ai_sub)

    users = ai_sub.add_parser("users", help="Users: who uses NPDev and whose keys pay for which AI work. Without a "
                                            "subcommand: list them with the profile each one belongs to.")
    json_flag(users)
    usub = users.add_subparsers(dest="ai_action")
    p = usub.add_parser("add", help="Create a user and, right away, store its provider keys (hidden prompt). "
                                    "Without --key, a terminal asks which providers to store a key for.")
    p.add_argument("id", help="Letters, digits, '-' or '_' (also the key account name).")
    p.add_argument("--name", help="Display name.")
    p.add_argument("--email", help="The e-mail this user signs up with at every provider (a label, never a "
                                   "password; no two users may share one).")
    p.add_argument("--profile", help="The profile (type of user) this user belongs to. Without it the user is generic.")
    p.add_argument("--mode", help="How this user works now (business, commercial, qa or technical).")
    p.add_argument("--theme", help="The Manager theme this user sees (a theme id from the Manager's Appearance screen).")
    p.add_argument("--language", help="The Manager language this user sees (two letters: en, pt).")
    p.add_argument("--key", action="append", metavar="PROVIDER",
                   help="Store this user's key for PROVIDER (repeatable), e.g. --key gemini --key groq.")
    json_flag(p)
    p = usub.add_parser("set", help="Change a user: name, e-mail, profile, working mode. Only what you give changes.")
    p.add_argument("id")
    p.add_argument("--name", help="Display name.")
    p.add_argument("--email", help="name@domain (a label; no two users may share one).")
    p.add_argument("--clear-email", action="store_true", help="Remove the stored e-mail.")
    p.add_argument("--profile", help="Attach the user to this profile.")
    p.add_argument("--generic", action="store_true", help="Detach the user from its profile (no profile: no roles).")
    p.add_argument("--mode", help="How this user works now: business (default), commercial, qa or technical. Emphasis "
                                  "only: it changes what an AI review checks, never what is allowed. (NPDEV_MODE "
                                  "overrides it for one shell.)")
    p.add_argument("--clear-mode", action="store_true", help="Back to the profile's mode, then the default.")
    p.add_argument("--theme", help="The Manager theme this user sees (a theme id from the Manager's Appearance screen).")
    p.add_argument("--clear-theme", action="store_true", help="Back to the theme the window already has.")
    p.add_argument("--language", help="The Manager language this user sees (two letters: en, pt).")
    p.add_argument("--clear-language", action="store_true", help="Back to the language the window already has.")
    json_flag(p)
    p = usub.add_parser("key", help="Store or replace one provider key of an existing user (hidden prompt).")
    p.add_argument("id")
    p.add_argument("provider")
    json_flag(p)
    import npdev_ai_keys  # `npdev ai users import`: many keys at once from one JSON file
    npdev_ai_keys.add_arguments(usub)
    import npdev_mockuper_users  # `npdev ai users export-mockuper`: the users and keys Mockuper imports
    npdev_mockuper_users.add_arguments(usub)
    p = usub.add_parser("report", help="Every user with its profile and the services (providers) it has a key for, "
                                       "where each key comes from, and the models behind them.")
    p.add_argument("--key-hint", action="store_true",
                   help="Also show the first and last four characters of each stored key (off unless asked; never for "
                        "a key shorter than 24 characters).")
    json_flag(p)
    p = usub.add_parser("remove", help="Delete a user and the provider keys stored for it (a later user with the "
                                       "same id must not inherit another account's keys).")
    p.add_argument("id")
    p.add_argument("--keep-keys", action="store_true", help="Leave the user's stored keys in the key store.")
    json_flag(p)
    p = usub.add_parser("use", help="Make a user the active one: every AI call on this machine uses its keys. "
                                    f"({'NPDEV_AI_USER'} overrides it for one shell.)")
    p.add_argument("id")
    json_flag(p)
    p = usub.add_parser("anonymous", help="No active user: the roles decide, otherwise the main key.")
    json_flag(p)

    profiles = ai_sub.add_parser("profiles", help="Profiles: the TYPES of user (pack, app, check, seed, tester, ...) "
                                                  "and the AI work each one pays for. Without a subcommand: list them.")
    json_flag(profiles)
    pfsub = profiles.add_subparsers(dest="ai_action")
    p = pfsub.add_parser("add", help="Create a profile, defined by its purpose.")
    p.add_argument("id", help="Letters, digits, '-' or '_'.")
    p.add_argument("--name", help="Display name.")
    p.add_argument("--purpose", help="What this kind of user is for, in one sentence.")
    p.add_argument("--mode", help="The working mode its users start from (business, commercial, qa or technical).")
    json_flag(p)
    p = pfsub.add_parser("set", help="Change a profile. Only what you give changes.")
    p.add_argument("id")
    p.add_argument("--name", help="Display name.")
    p.add_argument("--purpose", help="What this kind of user is for ('' removes it).")
    p.add_argument("--mode", help="The working mode its users start from.")
    p.add_argument("--clear-mode", action="store_true", help="Remove the profile's mode.")
    json_flag(p)
    p = pfsub.add_parser("remove", help="Delete a profile. Its users must be moved first, or --detach makes them generic.")
    p.add_argument("id")
    p.add_argument("--detach", action="store_true", help="Make the profile's users generic instead of refusing.")
    json_flag(p)
    p = pfsub.add_parser("assign", help="Give a role (a feature: bench, review, ...) to a profile: the keys of its users pay for that work.")
    p.add_argument("id")
    p.add_argument("role")
    json_flag(p)
    p = pfsub.add_parser("unassign", help="Take a role away from whichever profile holds it.")
    p.add_argument("role")
    json_flag(p)


def argparse_bool():
    import argparse

    return argparse.BooleanOptionalAction


COMMANDS = ("providers", "models", "presets", "bindings", "bind", "reset", "validate", "complete", "test",
            "usage", "spend", "detect", "app", "context", "relay", "users", "profiles")


def run(args) -> int:
    command, action = args.ai_command, getattr(args, "ai_action", None)
    if command == "relay":
        import npdev_relay

        return npdev_relay.run(args)
    try:
        if command == "context":
            return _run_context(args)
        if command == "users":
            return _run_users(args, action)
        if command == "profiles":
            return _run_profiles(args, action)
        config = aicfg.load()
        if command == "validate":
            return _answer(args, {"ok": True, "mine": str(aicfg.mine_path()), "providers": len(config.providers),
                                  "models": len(config.models), "presets": len(config.presets)},
                           f"ok: {len(config.providers)} providers, {len(config.models)} models, "
                           f"{len(config.presets)} presets (overlay: {aicfg.mine_path()})")
        if command == "providers" and action is None:
            rows = provider_rows(config, _key_sources())
            return _answer(args, {"ok": True, "providers": rows}, _table(rows, ("id", "kind", "protocol", "source", "keySource", "baseUrl")))
        if command == "models" and action is None:
            rows = model_rows(config, args.provider_filter, args.all)
            return _answer(args, {"ok": True, "models": rows}, _table(rows, ("provider", "id", "source", "active", "paid", "effortLevels", "price")))
        if command == "presets" and action is None:
            rows = preset_rows(config)
            return _answer(args, {"ok": True, "presets": rows}, _table(rows, ("name", "provider", "model", "effort", "fallback", "source", "problem")))
        if command == "bindings":
            rows = binding_rows(config)
            return _answer(args, {"ok": True, "bindings": rows}, _table(rows, ("feature", "presets", "source")))

        if command in ("complete", "test"):
            return _run_call(args, config)
        if command == "usage":
            import npdev_ai_client

            since = args.since or npdev_ai_client.month_start()
            log = npdev_ai_client.UsageLog()
            if args.by == "user":
                import npdev_ai_report

                data = {"ok": True, "since": since, "log": str(log.path),
                        **npdev_ai_client.summarize_by_user(log.records(since))}
                return _answer(args, data, npdev_ai_report.format_usage_by_user(data, since))
            summary = {"ok": True, "since": since, "log": str(log.path), **npdev_ai_client.summarize(log.records(since))}
            text = _table(summary["rows"], ("feature", "provider", "model", "calls", "failed", "inTok", "outTok", "estUsd"))
            text += f"\nestimated total since {since}: ${summary['estUsd']:.4f}"
            if summary["paidCallsWithoutPrice"]:
                text += f" (+{summary['paidCallsWithoutPrice']} paid call(s) of unknown price)"
            return _answer(args, summary, text)
        if command == "spend" and action is None:
            spend = {"allowPaid": config.spend.get("allowPaid") or {}, "monthlyCapUsd": config.spend.get("monthlyCapUsd")}
            allowed = ", ".join(f for f, on in spend["allowPaid"].items() if on) or "none"
            cap_text = "none" if spend["monthlyCapUsd"] is None else f"${spend['monthlyCapUsd']:.2f}"
            return _answer(args, {"ok": True, **spend}, f"paid calls allowed for: {allowed}; monthly cap: {cap_text}")

        if command == "app":
            import npdev_providers

            try:
                status = npdev_providers.app_ai_status(Path(args.app_dir), Path(args.model), npdev_providers.Vault())
            except npdev_providers.ProviderError as exc:
                raise AiConfigError(str(exc)) from None
            text = "\n".join(f"{v['id']}: {'ready' if v['ready'] else 'NOT READY'} (in app env: {v['keyInApp']}, "
                             f"your store: {v['keyInStore']})" for v in status["vendors"]) or "no externalAi vendors"
            return _answer(args, {"ok": True, **status}, f"egress {status['egress']}\n{text}")
        if command == "detect":
            import npdev_ai_discovery

            found = npdev_ai_discovery.detect(args.host, args.timeout)
            payload = {"ok": True, "servers": found}
            text = "\n".join(f"{s['name']} at {s['baseUrl']}: {', '.join(s['models']) or '(no models)'}"
                             for s in found) or "no local LLM server answered"
            if args.add and found:
                document = aicfg.read_mine()
                added = npdev_ai_discovery.add_detected(document, config, found, set(args.pick or []) or None)
                if added:
                    payload.update(added=added, file=str(aicfg.write_mine(document)))
                    text += f"\nadded {len(added)} model(s); offline preset -> {aicfg.load().preset('offline')['model']}"
            return _answer(args, payload, text)
        if command == "models" and action == "refresh":
            import npdev_ai_client
            import npdev_providers

            provider = config.provider(args.provider)
            try:
                key = npdev_providers.resolve_key(args.provider, account=args.account)
                listed = npdev_ai_client.list_models(provider, key)
            except (npdev_ai_client.AiCallError, npdev_providers.ProviderError) as exc:
                raise AiConfigError(str(exc)) from None
            import npdev_ai_discovery

            document = aicfg.read_mine()
            report = npdev_ai_discovery.refresh(document, config, args.provider, listed, args.only)
            changed = bool(report["new"] or report["retired"] or report["back"])
            path = aicfg.write_mine(document) if changed else aicfg.mine_path()
            return _answer(args, {"ok": True, "provider": args.provider, "listed": len(listed), **report,
                                  "file": str(path)},
                           f"{args.provider}: {len(listed)} listed; new {len(report['new'])} (not enabled: "
                           f"`npdev ai models enable {args.provider} <model>`), retired {len(report['retired'])}, "
                           f"back {len(report['back'])}")

        document = aicfg.read_mine()
        if command == "spend":
            spend = document.setdefault("spend", {})
            if action == "allow-paid":
                aicfg.check_feature(args.feature)
                allow_map = spend.setdefault("allowPaid", {})
                if args.off:
                    allow_map.pop(args.feature, None)
                else:
                    allow_map[args.feature] = True
                if not allow_map:
                    spend.pop("allowPaid")
                subject = f"paid calls for {args.feature} {'off' if args.off else 'on'}"
            else:
                if args.usd.lower() == "off":
                    spend["monthlyCapUsd"] = None  # explicit: absent means the $10 default
                else:
                    try:
                        spend["monthlyCapUsd"] = float(args.usd)
                    except ValueError:
                        raise AiConfigError(f"cap expects a USD amount or 'off', got {args.usd!r}") from None
                subject = f"monthly cap {args.usd}"
        elif command == "providers":
            if action in ("add", "set"):
                if action == "add" and args.id in config.providers:
                    raise AiConfigError(f"provider {args.id!r} exists: use `npdev ai providers set {args.id}`")
                if action == "set":
                    _require_provider(config, args.id)
                edit_provider(document, args)
            else:
                set_disabled(document, config, "providers", args.id, action == "disable")
            subject = f"provider {args.id}"
        elif command == "models":
            key = (args.provider, args.model)
            if action in ("add", "set"):
                config.provider(args.provider)
                if action == "add" and key in config.models:
                    raise AiConfigError(f"model {args.provider}/{args.model} exists: use `npdev ai models set`")
                edit_model(document, args)
            else:
                set_disabled(document, config, "models", key, action == "disable")
            subject = f"model {args.provider}/{args.model}"
        elif command == "presets":
            if action in ("add", "set"):
                if action == "add" and args.name in config.presets:
                    raise AiConfigError(f"preset {args.name!r} exists: use `npdev ai presets set {args.name}`")
                edit_preset(document, args)
            elif action == "remove":
                remove_preset(document, config, args.name)
            else:
                set_disabled(document, config, "presets", args.name, action == "disable")
            subject = f"preset {args.name}"
        elif command == "bind":
            bind(document, config, args.feature, _csv(args.presets) or [])
            subject = f"binding {args.feature}"
        elif command == "reset":
            section = {"provider": "providers", "model": "models", "preset": "presets", "binding": "bindings"}[args.section]
            key = _model_key(args.key) if section == "models" else args.key
            changed = aicfg.reset_mine(document, section, key, args.field)
            if not changed:
                return _answer(args, {"ok": True, "changed": False}, f"nothing of yours to reset for {args.section} {args.key}")
            subject = f"{args.section} {args.key}"
        else:
            raise AiConfigError(f"unknown command ai {command}")
        path = aicfg.write_mine(document)
        return _answer(args, {"ok": True, "changed": True, "file": str(path)}, f"saved {subject} in {path}")
    except AiConfigError as exc:
        if getattr(args, "json", False):
            print(json.dumps({"ok": False, "error": str(exc)}))
        else:
            print(f"error: {exc}", file=sys.stderr)
        return 2


def catalog_section(area: str) -> str:
    """The packs an AI may import, of one area or 'all', worded for a chat AI that can read no file and call no tool.

    Read from the PUBLIC pack catalog -- the one `pack search`, `pack add --from-catalog` and `ai relay` use -- and printed
    by the relay's own renderer. WHY (2027-01-01 external AI test): the local catalog build (l0.txt) also holds workshop
    packs that are not public, so 15 packs nobody could fetch were announced, and its lines carry no `from` to copy."""
    import npdev_relay_engine as engine

    cli = engine._cli_module()
    try:
        catalog, meta = cli._load_pack_catalog(cli._pack_catalog_url(None), refresh=True)
    except cli.CliError as exc:
        raise AiConfigError(f"cannot read the pack catalog: {exc}") from None
    if meta["status"] == "stale":
        print(f"WARNING: using the CACHED pack catalog of {meta.get('fetchedAt') or 'unknown time'}: {meta.get('fetchError')}",
              file=sys.stderr)
    entries = [e for e in catalog.get("packs") or [] if isinstance(e, dict) and e.get("pack") and e.get("from")
               and e["pack"] != "project-tracker-demo"]   # a demo export, not a pack to build on (as build-ai-catalog.py)
    wanted = area.strip().lower()
    chosen = entries
    if wanted != "all":
        areas = _pack_areas(entries)
        chosen = [e for e in entries if areas[str(e["pack"])] == wanted]
        if not chosen:
            raise AiConfigError(f"no pack in the catalog has the area '{area}' "
                                f"(areas: {', '.join(sorted(set(areas.values())))}, or 'all')")
        chosen = engine.with_needs(chosen, entries)   # a listed pack must come with what it cannot be imported without
    section = engine.pack_catalog_text(dict(catalog, packs=chosen))
    if not section:
        raise AiConfigError("the pack catalog lists no pack")
    return "\n\n" + section.replace("## Pack catalog", f"## Pack catalog ({wanted})", 1)


def _pack_areas(entries: list[dict]) -> dict[str, str]:
    """pack id -> the area `--with-catalog` filters by: the roadmap's, else the category the catalog entry carries."""
    path = Path(__file__).resolve().parents[1] / "NPDevContract" / "pack-catalog" / "pack-roadmap.json"
    try:
        roadmap = {p["id"]: p.get("area") for p in json.loads(path.read_text(encoding="utf-8")).get("packs", [])
                   if isinstance(p, dict) and "id" in p}
    except (OSError, ValueError):
        roadmap = {}
    return {str(e["pack"]): str(roadmap.get(e["pack"]) or e.get("category") or "other").lower() for e in entries}


DETAIL_SIGNALS_PATH = Path(__file__).resolve().parent / "ai-detail-signals.json"


def suggest_detail(ask: str) -> tuple[str, str]:
    """(level, why) for `npdev ai context --detail auto`: how much of the authoring context this request needs.
    Words live in ai-detail-signals.json. Unsure means standard -- lean is only for a short request that is just records to keep."""
    import re

    signals = json.loads(DETAIL_SIGNALS_PATH.read_text(encoding="utf-8"))
    text = (ask or "").lower()

    def hit(words: list[str]) -> str | None:
        for word in words:
            if re.search(r"(?<!\w)" + re.escape(word.lower()), text):
                return word
        return None

    word = hit(signals["full"])
    if word:
        return "full", f"the request mentions '{word}'"
    word = hit(signals["standard"])
    if word:
        return "standard", f"the request mentions '{word}'"
    if len(text) > int(signals["longAskChars"]):
        return "standard", "a long request usually hides rules"
    if not text.strip():
        return "standard", "no request given"
    return "lean", "just records to keep: no roles, states, reports or integrations mentioned"


def _run_context(args) -> int:
    """The core-context bundle the AI bench measures (scripts/ai/build_core_context.py), for a chat AI
    reached by copy-paste. Compact by default: a one-shot chat cannot use the interview and tool-loop
    sections, and the compact bundle passed the same bench prompts at ~25 % fewer tokens. The MCP tool
    npdev_core_context keeps serving the full one to agents that do run a tool loop."""
    scripts_ai = str(Path(__file__).resolve().parents[1] / "scripts" / "ai")
    if scripts_ai not in sys.path:
        sys.path.insert(0, scripts_ai)
    import build_core_context

    if args.full and args.detail not in (None, "full"):
        raise AiConfigError("--full and --detail disagree: use one of them")
    detail = "full" if args.full else (args.detail or "standard")
    chosen_because = None
    if detail == "auto":
        if not args.ask_file:
            raise AiConfigError("--detail auto needs --ask-file (what the user wants; '-' = stdin)")
        ask_text = sys.stdin.read() if args.ask_file == "-" else Path(args.ask_file).read_text(encoding="utf-8")
        detail, chosen_because = suggest_detail(ask_text)
    variant = "compact" if detail == "standard" else detail
    try:
        bundle, manifest = build_core_context.build_bundle(detail=detail)
    except (OSError, ValueError) as exc:
        raise AiConfigError(f"cannot build the authoring context: {exc}") from None
    payload = {"ok": True, "variant": variant, "bytes": manifest["bytes"], "contentSha256": manifest["contentSha256"]}
    if chosen_because:
        payload["detailChosen"] = detail
        payload["detailBecause"] = chosen_because
    if getattr(args, "with_catalog", None):
        bundle += catalog_section(args.with_catalog)
        payload["bytes"] = len(bundle.encode("utf-8"))
        payload["catalogArea"] = args.with_catalog.strip().lower()
    mode, _why = _context_mode()
    if mode != _default_mode():
        # Only a non-default mode adds text (the default costs nothing): what a review of this app should check first.
        import npdev_users as _users

        bundle += f"\n\n## Working mode: {mode}\n{_users.mode_focus(mode)}\n"
        payload["bytes"] = len(bundle.encode("utf-8"))
        payload["mode"] = mode
    if args.output:
        target = Path(args.output)
        try:
            target.write_bytes(bundle.encode("utf-8"))  # bytes: no CRLF translation, matches `bytes` above
        except OSError as exc:
            raise AiConfigError(f"cannot write {target} ({type(exc).__name__})") from None
        return _answer(args, {**payload, "file": str(target.resolve())},
                       f"wrote the {variant} authoring context ({payload['bytes']} bytes) to {target}")
    if args.json:
        return _answer(args, {**payload, "markdown": bundle}, "")
    # A Windows console's code page cannot encode every character of the bundle; send UTF-8 bytes.
    stream = getattr(sys.stdout, "buffer", None)
    if stream is None:
        sys.stdout.write(bundle)
    else:
        sys.stdout.flush()
        stream.write(bundle.encode("utf-8"))
        stream.flush()
    return 0


def _read_text(path: str | None) -> str | None:
    if path is None:
        return None
    if path == "-":
        return sys.stdin.read()
    try:
        with open(path, encoding="utf-8") as handle:
            return handle.read()
    except OSError as exc:
        raise AiConfigError(f"cannot read {path} ({type(exc).__name__})") from None


def _run_call(args, config) -> int:
    import npdev_ai_client

    try:
        if args.ai_command == "test":
            result = npdev_ai_client.complete(config, "Reply with the single word OK", preset=args.preset,
                                              max_tokens=npdev_ai_client.TEST_MAX_TOKENS, allow_paid=args.allow_paid, timeout=args.timeout,
                                              backoff=(), synthetic=True)   # the ping prompt is fixed: nothing real in it
        else:
            schema_text = _read_text(args.json_schema)
            try:
                schema = json.loads(schema_text) if schema_text is not None else None
            except json.JSONDecodeError as exc:
                raise AiConfigError(f"--json-schema is not valid JSON: {exc}") from None
            result = npdev_ai_client.complete(
                config, _read_text(args.prompt_file) or "", system=_read_text(args.system_file), json_schema=schema,
                preset=args.preset, feature=args.feature, provider=args.provider, model=args.model,
                effort=args.effort, max_tokens=args.max_tokens, account=args.account, allow_paid=args.allow_paid,
                synthetic=args.synthetic_data, timeout=args.timeout)
    except npdev_ai_client.AiCallError as exc:
        result = {"ok": False, "error": str(exc)}
    if getattr(args, "json", False):
        print(json.dumps(result, indent=2))
    elif result["ok"]:
        for warning in result.get("warnings") or []:
            print(f"warning: {warning}", file=sys.stderr)
        print(result["text"] if args.ai_command == "complete" else
              f"ok: {result['preset'] or result['provider']} -> {result['provider']}/{result['model']} "
              f"answered in {result['seconds']}s")
    else:
        print(f"error: {result['error']}", file=sys.stderr)
    return 0 if result["ok"] else 1


def _users_failure(args, exc) -> int:
    if getattr(args, "json", False):
        print(json.dumps({"ok": False, "error": str(exc)}))
    else:
        print(f"error: {exc}", file=sys.stderr)
    return 2


def _run_users(args, action) -> int:
    """`npdev ai users ...` -- users (npdev_users). A key is shown nowhere here, except the masked first-and-last-four
    hint of `report --key-hint`, which is off unless asked."""
    import npdev_providers
    import npdev_users as users

    extra: dict = {}
    try:
        document = users.read()
        if action == "add":
            wanted = list(dict.fromkeys(args.key or []))
            if not wanted and not getattr(args, "json", False) and sys.stdin.isatty():
                wanted = _ask_providers()
            for provider_id in wanted:   # check every provider before anything is created or stored
                _key_provider(provider_id)
            mode = users.check_mode(args.mode) if args.mode else None
            users.add_user(document, args.id, args.name, args.email, args.profile, args.theme, args.language)
            if mode:
                users.set_user(document, args.id, mode=mode)
            stored = _store_user_keys(args.id, wanted)
            subject = (f"added user {args.id} ({'profile ' + args.profile if args.profile else 'generic'}); "
                       f"keys stored: {', '.join(stored) or 'none'}"
                       + ("" if stored else f" (add one: npdev ai users key {args.id} <provider>)"))
        elif action == "set":
            if args.email and args.clear_email:
                raise users.UserError("give --email or --clear-email, not both")
            if args.mode and args.clear_mode:
                raise users.UserError("give --mode or --clear-mode, not both")
            if args.theme and args.clear_theme:
                raise users.UserError("give --theme or --clear-theme, not both")
            if args.language and args.clear_language:
                raise users.UserError("give --language or --clear-language, not both")
            if not any((args.name, args.email, args.clear_email, args.profile, args.generic, args.mode, args.clear_mode,
                        args.theme, args.clear_theme, args.language, args.clear_language)):
                raise users.UserError("give something to change: --name, --email or --clear-email, --profile or "
                                      "--generic, --mode or --clear-mode, --theme or --clear-theme, --language or "
                                      "--clear-language")
            users.set_user(document, args.id, display_name=args.name, email=args.email, clear_email=args.clear_email,
                           profile=args.profile, generic=args.generic, mode=args.mode, clear_mode=args.clear_mode,
                           theme=args.theme, clear_theme=args.clear_theme, language=args.language,
                           clear_language=args.clear_language)
            subject = f"updated user {args.id}"
        elif action == "key":
            _key_provider(args.provider)
            users.require_user(document, args.id)
            _store_user_keys(args.id, [args.provider])
            subject = f"stored the {args.provider} key of {args.id}"
            return _answer(args, {"ok": True, "changed": True}, subject)
        elif action == "import":
            import npdev_ai_keys

            return npdev_ai_keys.run(args)
        elif action == "export-mockuper":
            import npdev_mockuper_users

            return npdev_mockuper_users.run(args)
        elif action == "report":
            import npdev_ai_report

            data = npdev_ai_report.report(aicfg.load(), document, show_hint=args.key_hint)
            return _answer(args, data, npdev_ai_report.format_report(data))
        elif action == "remove":
            users.require_user(document, args.id)
            dropped = [] if args.keep_keys else _remove_user_keys(args.id)
            extra["removedKeys"] = dropped
            users.remove_user(document, args.id)
            subject = f"removed user {args.id}" + (f" and its stored keys: {', '.join(dropped)}" if dropped else "")
        elif action == "use":
            users.use(document, args.id)
            subject = f"{args.id} is now the active user: every AI call on this machine uses its keys"
        elif action == "anonymous":
            users.use(document, None)
            subject = "no active user: roles decide, otherwise the main key"
        else:
            active = users.active_name(document)
            rows = [{"id": name, "displayName": entry.get("displayName"), "email": entry.get("email"),
                     "profile": entry.get("profile"), "active": name == active,
                     "mode": users.effective_mode(document, name)[0], "theme": entry.get("theme"),
                     "language": entry.get("language"),
                     "aiRoles": (document["profiles"].get(entry.get("profile")) or {}).get("aiRoles") or []}
                    for name, entry in sorted(document["users"].items())]
            mode, mode_why = users.active_mode(document)
            payload = {"ok": True, "file": str(users.path()), "active": active, "users": rows,
                       "activeMode": mode, "activeModeWhy": mode_why}
            text = _table(rows, ("id", "displayName", "email", "profile", "active", "mode", "aiRoles")) + \
                f"\nactive: {active or 'none (anonymous: roles decide, otherwise the main key)'}" + \
                f"\nmode: {mode} ({mode_why})"
            return _answer(args, payload, text)
        file = users.write(document)
        return _answer(args, {"ok": True, "changed": True, "file": str(file), **extra}, f"{subject} ({file})")
    except (users.UserError, npdev_providers.ProviderError) as exc:
        return _users_failure(args, exc)


def _run_profiles(args, action) -> int:
    """`npdev ai profiles ...` -- the types of user (npdev_users)."""
    import npdev_users as users

    try:
        document = users.read()
        if action == "add":
            users.add_profile(document, args.id, args.name, args.purpose, args.mode)
            subject = f"added profile {args.id}"
        elif action == "set":
            if args.mode and args.clear_mode:
                raise users.UserError("give --mode or --clear-mode, not both")
            if not any((args.name, args.purpose is not None, args.mode, args.clear_mode)):
                raise users.UserError("give something to change: --name, --purpose, --mode or --clear-mode")
            users.set_profile(document, args.id, display_name=args.name, purpose=args.purpose, mode=args.mode,
                              clear_mode=args.clear_mode)
            subject = f"updated profile {args.id}"
        elif action == "remove":
            detached = users.remove_profile(document, args.id, args.detach)
            subject = f"removed profile {args.id}" + (f"; now generic: {', '.join(detached)}" if detached else "")
        elif action == "assign":
            users.assign_role(document, args.id, args.role)
            subject = f"role {args.role} now uses the keys of the users of profile {args.id}"
        elif action == "unassign":
            holder = users.unassign_role(document, args.role)
            subject = f"role {args.role} " + (f"taken from profile {holder}" if holder else "had no holder")
        else:
            rows = [{"id": name, "displayName": entry.get("displayName"), "purpose": entry.get("purpose"),
                     "mode": entry.get("mode"), "aiRoles": entry.get("aiRoles") or [],
                     "users": users.users_of(document, name)} for name, entry in sorted(document["profiles"].items())]
            return _answer(args, {"ok": True, "file": str(users.path()), "profiles": rows},
                           _table(rows, ("id", "displayName", "purpose", "mode", "aiRoles", "users")))
        file = users.write(document)
        return _answer(args, {"ok": True, "changed": True, "file": str(file)}, f"{subject} ({file})")
    except users.UserError as exc:
        return _users_failure(args, exc)


def _default_mode() -> str:
    import npdev_users as users

    return users.modes()["default"]


def _context_mode() -> tuple[str, str]:
    """The working mode for `ai context`; a broken users file never blocks building the context."""
    import npdev_users as users

    try:
        return users.active_mode()
    except users.UserError as exc:
        if (os.environ.get(users.MODE_ENV) or "").strip():
            raise AiConfigError(str(exc)) from None   # a typo in NPDEV_MODE must be seen
        return _default_mode(), "default"


def _key_provider(provider_id: str) -> dict:
    """The catalogue entry of a provider that takes a key, or an error that names the known ones."""
    import npdev_providers

    entry = npdev_providers.get_provider(provider_id)
    if not entry.get("keyEnvVar"):
        raise npdev_providers.ProviderError(f"{provider_id} needs no key")
    return entry


def _ask_providers() -> list[str]:
    print("Providers to store a key for (e.g. gemini, groq). Enter alone to finish.")
    chosen: list[str] = []
    while True:
        answer = input("provider> ").strip().lower()
        if not answer:
            return chosen
        if answer not in chosen:
            chosen.append(answer)


def _remove_user_keys(user_id: str) -> list[str]:
    """Delete every key stored for this user (`<provider>:<user_id>`); the providers whose key went. A machine with no
    key store has nothing to delete."""
    import npdev_providers as prov

    vault = prov.Vault()
    if not vault.path.exists():
        return []
    dropped = []
    for key_id in sorted(vault.ids()):
        provider_id, _, account = key_id.partition(":")
        if account == user_id and vault.remove(key_id):
            dropped.append(provider_id)
    return dropped


def _store_user_keys(user_id: str, providers: list[str]) -> list[str]:
    """Hidden prompt per provider, then the vault under `<provider>:<user_id>`. The key is never printed."""
    import getpass

    import npdev_providers as prov

    if not providers:
        return []
    vault = prov.Vault()
    stored = []
    for provider_id in providers:
        entry = _key_provider(provider_id)
        key = getpass.getpass(f"{entry['name']} API key for {user_id} (input hidden; get one at {entry['signupUrl']}): ").strip()
        vault.set(prov.account_key_id(provider_id, user_id), key)
        stored.append(provider_id)
    return stored


def _answer(args, payload: dict, text: str) -> int:
    print(json.dumps(payload, indent=2) if getattr(args, "json", False) else text)
    return 0


def _table(rows: list[dict], columns: tuple) -> str:
    def cell(value):
        if isinstance(value, dict):
            return ",".join(f"{k}={v}" for k, v in value.items())
        if isinstance(value, list):
            return ",".join(map(str, value)) or "-"
        return "-" if value is None else str(value)

    if not rows:
        return "(none)"
    cells = [[cell(r.get(c)) for c in columns] for r in rows]
    widths = [max(len(c), *(len(row[i]) for row in cells)) for i, c in enumerate(columns)]
    lines = ["  ".join(c.ljust(w) for c, w in zip(columns, widths))]
    lines += ["  ".join(v.ljust(w) for v, w in zip(row, widths)) for row in cells]
    return "\n".join(lines)
