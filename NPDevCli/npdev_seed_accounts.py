"""Seed accounts: run the seeder as another NPDev user, so a day's quota is per ACCOUNT, not per machine.

Mockuper knows the users itself (its users.yaml and `.env.d/<user>.env`, filled by `npdev ai users export-mockuper --apply`), keeps a
quota counter per user in `.mockuper/usage/<user>/` and picks the user from $MOCKUPER_USER. A seed account is therefore only that
variable: the seeder runs Mockuper in Mockuper's own folder with MOCKUPER_USER=<user>, and no key ever passes through this process.
A model whose key the account lacks is ignored by Mockuper, so an account uses only the providers it has.

The user of profile `seed` is the MASTER account: Mockuper runs it as its own user `seeder` when it holds that user's keys (one
counter per user), else as Mockuper's default (its `.env`). No limit is per account: a limit is one user on one model (`mockuper users quota`). Each user's key must
come from THAT user's own account at the provider (a copied key adds no quota; both imports refuse one).
Stdlib only; the seed module builds the contexts, this one knows users and how Mockuper is told who pays.
"""
from __future__ import annotations

from pathlib import Path

USER_VAR = "MOCKUPER_USER"   # Mockuper's own switch: who pays this run (spec 6.1)
ENV_DIR = ".env.d"          # Mockuper keeps each user's keys in <its folder>/.env.d/<user>.env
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


def known_to_mockuper(mockuper_home: Path, user: str) -> bool:
    """Whether Mockuper holds keys for this user (its `.env.d/<user>.env` exists; only the name is checked, nothing is read)."""
    return (mockuper_home / ENV_DIR / f"{user}.env").is_file()


def env_for(base_env: dict, user: str) -> dict:
    """`base_env` without any Mockuper provider key or user choice, plus MOCKUPER_USER=<user>: Mockuper then reads only that user's
    `.env.d` file, and the master's keys, if the shell happened to export them, never reach another account."""
    env = dict(base_env)
    for var in _mockuper_vars().values():
        env.pop(var, None)
    env.pop("MOCKUPER_PROFILE", None)
    env[USER_VAR] = user
    return env
