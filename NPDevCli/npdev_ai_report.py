"""`npdev ai users report` and `npdev ai usage --by user`: who has which keys, and how each person's AI work performs.

The report answers, for every user (with the profile it belongs to) and for the machine's main key: which services
(providers) have a key,
where each key comes from (env / vault / missing) and which models sit behind it. With `show_hint` -- the
`--key-hint` flag, OFF unless asked -- it adds a masked hint of each stored key: the first four and the last four
characters (`AIza ..... x9Qz`), only when the key has at least KEY_HINT_MIN_LENGTH characters, so that a hint is
never more than a third of the key. The hint exists to tell two keys of one provider apart; it is not a way to read a
key back. Nothing else in NPDev prints any part of a key.
"""
from __future__ import annotations

import os

KEY_HINT_MIN_LENGTH = 24     # every provider's real key is longer; a shorter value would be mostly revealed
KEY_HINT_SIDE = 4
MAIN_KEY = "(main key)"      # the provider's own key, used when no user applies


def key_hint(key: str | None) -> str:
    """`AIza ..... x9Qz` for a key of at least KEY_HINT_MIN_LENGTH characters; a short one is not hinted at all."""
    key = (key or "").strip()
    if not key:
        return ""
    if len(key) < KEY_HINT_MIN_LENGTH:
        return "(too short to hint)"
    return f"{key[:KEY_HINT_SIDE]} ..... {key[-KEY_HINT_SIDE:]}"


def _env_var(provider: dict, account: str | None) -> str:
    """The environment variable that overrides this key: the provider's own, or its `<VAR>_<ACCOUNT>` form."""
    import npdev_providers as prov

    var = provider["keyEnvVar"]
    return prov.account_env_var(var, account) if account else var


def _key_source(provider: dict, account: str | None, stored: set[str], environ) -> str:
    import npdev_providers as prov

    if (environ.get(_env_var(provider, account)) or "").strip():
        return "env"
    return "vault" if prov.account_key_id(provider["id"], account) in stored else "missing"


def _owner(config, vault, environ, stored: set[str], account: str | None, show_hint: bool) -> list[dict]:
    import npdev_providers as prov

    services = []
    for provider in config.active_providers():
        if not provider.get("needsKey"):
            continue
        source = _key_source(provider, account, stored, environ)
        entry = {"provider": provider["id"], "kind": provider["kind"], "keySource": source,
                 "keyEnvVar": _env_var(provider, account), "models": []}
        if source != "missing":
            entry["models"] = [m["id"] for m in config.models_of(provider["id"])]
            if show_hint:
                entry["keyHint"] = key_hint(prov.resolve_key(provider["id"], vault=vault, environ=environ, account=account))
        services.append(entry)
    return services


def report(config, document: dict, *, vault=None, environ=None, show_hint: bool = False) -> dict:
    """The users of `document` (npdev_users) and the main key, each with its services and models; plus the profiles
    (types of user) and the roles and modes a form may offer, so one call is enough for a window to draw everything."""
    import npdev_ai_config as aicfg
    import npdev_providers as prov
    import npdev_users as users

    environ = os.environ if environ is None else environ
    vault = vault or prov.Vault()
    stored = set(vault.ids()) if vault.path.exists() else set()
    keyless = [p["id"] for p in config.active_providers() if not p.get("needsKey")]
    owners = []
    for name, entry in sorted(document["users"].items()):
        profile_id = entry.get("profile")
        profile = document["profiles"].get(profile_id) or {}
        owners.append({"user": name, "displayName": entry.get("displayName") or name, "email": entry.get("email"),
                       "profile": profile_id, "profileName": (profile.get("displayName") or profile_id) if profile_id else None,
                       "mode": entry.get("mode"), "effectiveMode": users.effective_mode(document, name)[0],
                       "theme": entry.get("theme"), "language": entry.get("language"),
                       "aiRoles": profile.get("aiRoles") or [],
                       "services": _owner(config, vault, environ, stored, name, show_hint)})
    owners.append({"user": MAIN_KEY, "main": True, "displayName": "used when no user applies", "profile": None,
                   "aiRoles": [], "services": _owner(config, vault, environ, stored, None, show_hint)})
    profiles = [{"id": pid, "displayName": entry.get("displayName") or pid, "purpose": entry.get("purpose") or "",
                 "aiRoles": entry.get("aiRoles") or [], "mode": entry.get("mode"), "users": users.users_of(document, pid)}
                for pid, entry in sorted(document["profiles"].items())]
    catalogue = users.modes()
    return {"ok": True, "keyHint": show_hint, "noKeyNeeded": keyless, "users": owners, "profiles": profiles,
            "roles": list(aicfg.FEATURES), "modes": {"default": catalogue["default"], "ids": list(catalogue["modes"])},
            "active": document.get("active")}


def format_report(data: dict) -> str:
    lines = []
    for owner in data["users"]:
        roles = ", ".join(owner["aiRoles"]) or "no role"
        account = (f"  profile: {owner['profile'] or 'generic'}  e-mail: {owner['email'] or '(none set)'}"
                   if "email" in owner else "")   # the main key has no person
        lines.append(f"{owner['user']}  ({owner['displayName']}){account}  roles: {roles}")
        width = max(len(s["provider"]) for s in owner["services"])
        for service in owner["services"]:
            hint = f"{service.get('keyHint', ''):<19}  " if data["keyHint"] else ""
            models = ", ".join(service["models"]) if service["models"] else "-"
            lines.append(f"  {service['provider']:<{width}}  {service['kind']:<5}  {service['keySource']:<7}  "
                         f"{hint}{models}")
        lines.append("")
    lines.append("no key needed (every user): " + (", ".join(data["noKeyNeeded"]) or "none"))
    lines.append("a user whose work runs in another tool (the seeder, in Mockuper) keeps its keys there: "
                 "run `mockuper providers profiles`")
    if not data["keyHint"]:
        lines.append("add --key-hint to show the first and last four characters of each stored key")
    return "\n".join(lines)


def format_usage_by_user(data: dict, since: str) -> str:
    header = ("user", "provider", "model", "calls", "ok%", "avg s", "p95 s", "retries", "waited s", "inTok", "outTok")
    rows = [header]
    for user in data["users"]:
        rows.append((user["user"], "ALL", "", str(user["calls"]), str(user["okPercent"]), str(user["avgSeconds"]),
                     str(user["p95Seconds"]), str(user["retries"]), str(user["waited"]), str(user["inTok"]),
                     str(user["outTok"])))
        for row in user["rows"]:
            rows.append(("", str(row["provider"]), str(row["model"]), str(row["calls"]), str(row["okPercent"]),
                         str(row["avgSeconds"]), str(row["p95Seconds"]), str(row["retries"]), str(row["waited"]),
                         str(row["inTok"]), str(row["outTok"])))
    widths = [max(len(r[i]) for r in rows) for i in range(len(header))]
    out = ["  ".join(cell.ljust(widths[i]) for i, cell in enumerate(r)).rstrip() for r in rows]
    return "\n".join(out) + f"\nsince {since}; a call that found no key is a skip and is not counted"
