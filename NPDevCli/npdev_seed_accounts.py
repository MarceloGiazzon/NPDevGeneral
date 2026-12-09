"""Seed accounts: run the seeder under another NPDev user's own provider keys, so a day's quota is per ACCOUNT, not per machine.

Mockuper reads a provider key from the process environment first and `.env` second, and keeps its per-model daily counter in
`.mockuper/usage` under its working folder. A seed account is therefore two things:

  * an environment holding that user's keys, read from the OS key store (`npdev ai users import` put them there) straight into the
    child process: a key is never printed, logged or written to a file;
  * a working folder of its own, `<workshop>/seed-accounts/<user>/`: a copy of the master's providers.yaml and an empty `.mockuper/`,
    so its counter starts at zero and counts only its own calls. A model whose key the account lacks is ignored by Mockuper, so an
    account uses only the providers it has.

The user of profile `seed` is the MASTER account: its keys stay in Mockuper's own `.env` and its folder is Mockuper's own. Each user's
key must come from THAT user's own account at the provider (a copied key adds no quota; `npdev ai users import` refuses one).
Stdlib only; the seed module builds the contexts, this one knows users, keys and folders.
"""
from __future__ import annotations

import shutil
from pathlib import Path

HOMES_DIR = "seed-accounts"
MASTER = "seeder"          # what the ledger and the messages call the master account (it carries no `account` field in the ledger)


class AccountError(Exception):
    """A seed account that cannot be used (unknown user, no key Mockuper can read)."""


def _mockuper_vars() -> dict[str, str]:
    import npdev_ai_keys
    return npdev_ai_keys.MOCKUPER_ENV_VARS


def master_users(users_document: dict) -> list[str]:
    """The users whose keys live in Mockuper's own `.env`: the profile `seed`."""
    import npdev_ai_keys
    return sorted(name for name, entry in (users_document.get("users") or {}).items() if entry.get("profile") == npdev_ai_keys.SEED_PROFILE)


def keys_of(user: str, vault_ids) -> list[str]:
    """The provider ids this user has a vault key for AND Mockuper can read (names only: no key is read)."""
    import npdev_providers as prov
    held = set(vault_ids)
    return [provider for provider in _mockuper_vars() if prov.account_key_id(provider, user) in held]


def resolve(spec: str, users_document: dict, vault_ids) -> list[str | None]:
    """`a,b,c` or `all` -> the accounts to seed with, in order, None standing for the master. Refuses an unknown user, a user without any
    key Mockuper can read, and an empty list, each with the way out."""
    users = users_document.get("users") or {}
    masters = set(master_users(users_document))
    names = [n.strip() for n in spec.split(",") if n.strip()]
    if names == ["all"]:
        names = sorted(masters) + [n for n in sorted(users) if n not in masters and keys_of(n, vault_ids)]
    if not names:
        raise AccountError("no seed account: name users (--accounts pack-builder,app-builder) or `all`")
    out: list[str | None] = []
    for name in names:
        if name not in users:
            raise AccountError(f"{name}: no such user (npdev ai users)")
        if name in masters:
            account = None
        elif keys_of(name, vault_ids):
            account = name
        else:
            raise AccountError(f"{name}: has no key Mockuper can read ({', '.join(_mockuper_vars())}); "
                               "`npdev ai users import` stores them")
        if account in out:
            raise AccountError(f"{name} is listed twice (or two master users were named: they share one `.env`)")
        out.append(account)
    return out


def home_for(root: Path, master_home: Path, user: str) -> Path:
    """The account's own Mockuper working folder, with the master's providers.yaml kept current. Created when missing."""
    home = root / HOMES_DIR / user
    home.mkdir(parents=True, exist_ok=True)
    source, target = master_home / "providers.yaml", home / "providers.yaml"
    if source.is_file() and (not target.is_file() or target.read_bytes() != source.read_bytes()):
        shutil.copy2(source, target)
    return home


def env_for(base_env: dict, user: str, vault_get) -> dict:
    """`base_env` without any Mockuper provider key, plus this user's own keys (`vault_get(key id)`). The master's keys, if the
    shell happened to export them, never leak into another account."""
    import npdev_providers as prov
    env = dict(base_env)
    for var in _mockuper_vars().values():
        env.pop(var, None)
    for provider, var in _mockuper_vars().items():
        key = vault_get(prov.account_key_id(provider, user))
        if key:
            env[var] = key
    return env
