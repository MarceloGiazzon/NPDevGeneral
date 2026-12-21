"""Users and profiles: who uses NPDev on this machine, and what each one is for.

  * A PROFILE is a TYPE of user, defined by its purpose: pack, app, check, seed, tester, ... It names the AI roles (a
    feature: bench, review, tester, ...) whose work that kind of user pays for and, optionally, a default working mode.
  * A USER is one person or account: an e-mail label, its own provider keys, personal parameters (display name, mode).
    A user is attached to ONE profile, or to none -- a generic user has no roles and is used only when it is chosen.

What a user carries today:

  * keys    -- its own provider keys, stored through `npdev providers add <provider> --account <user>` (the vault id
               is `<provider>:<user>`; nothing secret is ever written to this file);
  * e-mail  -- a LABEL: the e-mail this user signs up with at every provider, so that nobody has to remember which
               account a key came from. Two users never share one (one account is one free quota). Never a password;
  * mode    -- how this user works now (emphasis only), falling back to the profile's mode, then to the default.

It is deliberately wider than AI: paths, theme, accessibility and a verified identity are meant to live here later,
so unknown keys of a user or a profile are kept untouched on every write. Using NPDev without any user stays possible
(anonymous: the provider's main key, no role routing); a future identity step may limit that.

Which key a call uses (first match wins):
  1. an explicit account given by the caller;
  2. the ACTIVE user (NPDEV_AI_USER, else the file's `active`) -- every call on this machine is that user's;
  3. the ONE user of the profile that owns the call's role;
  4. the account named by the AI preset itself (the existing `account` field);
  5. none: the provider's main key.
ONE TASK, ONE ACCOUNT (owner rule, 2026-12-08, widened 2026-12-20). A call is paid by exactly one account, chosen
BEFORE the run. A free quota belongs to a person, so it is never stretched: a call that hit a limit, failed or ran
out of quota is NEVER retried on another user's account (that is the "rotation" providers forbid), and tasks of a
similar nature and context for the same model are never spread across several accounts. Dividing work between users
is a plan made up front -- different models or different kinds of work per user -- and moving one task to another user
is the owner's explicit order, recorded with its reason. Hence a profile with SEVERAL users cannot pay for a role by
itself: the person picks the user (step 1 or 2) and the call is refused until then. Switching MODEL or PROVIDER inside
the same user is fine.
An active user that does not exist is an error, never a silent fallback to the main key: that would spend somebody
else's quota. A role belongs to exactly one profile, so two kinds of work never share a quota by accident. A role
whose profile has no user yet is an error too, with the command that fixes it.

File: `users.json` beside the key vault, %APPDATA%/NPDev (NPDEV_USERS_FILE overrides the location).
"""
from __future__ import annotations

import json
import os
import re
import tempfile
from pathlib import Path

SCHEMA_VERSION = "npdev-users.v2"
ACTIVE_ENV = "NPDEV_AI_USER"
PATH_ENV = "NPDEV_USERS_FILE"
ID_PATTERN = re.compile(r"^[a-z0-9][a-z0-9_-]{0,31}$")
EMAIL_PATTERN = re.compile(r"^[^@\s]{1,64}@[^@\s]+\.[^@\s]+$")
EMAIL_MAX_LENGTH = 254
PURPOSE_MAX_LENGTH = 200
# What a user may personalise in the Manager window: its theme (an id the Manager's appearance list knows, built-in
# or made by the person) and its language (two letters, as the language picker offers). Labels like the e-mail: the
# window decides what an unknown one means, so a hand-made theme id is never refused here.
THEME_PATTERN = re.compile(r"^[a-z0-9][a-z0-9._-]{0,47}$")
LANGUAGE_PATTERN = re.compile(r"^[a-z]{2}$")


class UserError(Exception):
    """The users file is unreadable or the request is not allowed. Never carries a key."""


def path(environ=None) -> Path:
    environ = os.environ if environ is None else environ
    override = (environ.get(PATH_ENV) or "").strip()
    if override:
        return Path(override)
    # Like the key vault (npdev_providers) and unlike ai.json: NPDEV_AI_CONFIG, which the bench points at a run
    # folder, must not move the users away from the keys they own.
    base = environ.get("APPDATA") or environ.get("XDG_CONFIG_HOME") or str(Path.home() / ".config")
    return Path(base) / "NPDev" / "users.json"


def empty() -> dict:
    return {"schemaVersion": SCHEMA_VERSION, "active": None, "profiles": {}, "users": {}}


def read(file: Path | None = None, environ=None) -> dict:
    file = file or path(environ)
    if not file.is_file():
        return empty()
    try:
        data = json.loads(file.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        raise UserError(f"cannot read {file} ({type(exc).__name__})") from None
    if (not isinstance(data, dict) or data.get("schemaVersion") != SCHEMA_VERSION
            or not isinstance(data.get("profiles"), dict) or not isinstance(data.get("users"), dict)):
        raise UserError(f"{file} is not an {SCHEMA_VERSION} file")
    data.setdefault("active", None)
    for name, entry in sorted(data["users"].items()):
        wanted = (entry or {}).get("profile")
        if wanted is not None and wanted not in data["profiles"]:   # a hand-edited file: fail closed, never guess
            raise UserError(f"user {name!r} is attached to profile {wanted!r}, which does not exist "
                            f"(known: {', '.join(sorted(data['profiles'])) or 'none yet'})")
    return data


def write(document: dict, file: Path | None = None, environ=None) -> Path:
    file = file or path(environ)
    document = {**document, "schemaVersion": SCHEMA_VERSION}
    file.parent.mkdir(parents=True, exist_ok=True)
    handle, tmp = tempfile.mkstemp(dir=file.parent, prefix=".users-", suffix=".tmp")
    try:
        with os.fdopen(handle, "w", encoding="utf-8", newline="\n") as out:
            json.dump(document, out, indent=2, sort_keys=True)
            out.write("\n")
        os.replace(tmp, file)
    except OSError as exc:
        Path(tmp).unlink(missing_ok=True)
        raise UserError(f"cannot write {file} ({type(exc).__name__})") from None
    return file


def check_id(kind: str, entry_id: str) -> None:
    if not ID_PATTERN.match(entry_id or ""):
        raise UserError(f"{kind} id {entry_id!r} must be 1-32 characters: a-z, 0-9, '-' or '_', starting with a letter or digit")


def _user(document: dict, user_id: str) -> dict:
    entry = document["users"].get(user_id)
    if entry is None:
        known = ", ".join(sorted(document["users"])) or "none yet"
        raise UserError(f"no user {user_id!r} (known: {known}); add it with `npdev ai users add {user_id}`")
    return entry


def _profile(document: dict, profile_id: str) -> dict:
    entry = document["profiles"].get(profile_id)
    if entry is None:
        known = ", ".join(sorted(document["profiles"])) or "none yet"
        raise UserError(f"no profile {profile_id!r} (known: {known}); add it with `npdev ai profiles add {profile_id}`")
    return entry


def require_user(document: dict, user_id: str) -> None:
    """Raise unless the user exists (used before storing a key under its name)."""
    _user(document, user_id)


def users_of(document: dict, profile_id: str) -> list[str]:
    """The users attached to a profile, in the order their keys are tried (by id)."""
    return sorted(name for name, entry in document["users"].items() if entry.get("profile") == profile_id)


def owner_of(document: dict, role: str) -> str | None:
    """The profile that owns a role (a feature), or None."""
    owners = [name for name, entry in sorted(document["profiles"].items()) if role in (entry.get("aiRoles") or [])]
    if len(owners) > 1:   # a hand-edited file; refuse to guess whose quota pays
        raise UserError(f"role {role!r} is listed by several profiles ({', '.join(owners)}): keep it in one")
    return owners[0] if owners else None


# --------------------------------------------------------------------------- profiles (types of user)

def add_profile(document: dict, profile_id: str, display_name: str | None = None, purpose: str | None = None,
                mode: str | None = None) -> None:
    check_id("profile", profile_id)
    if profile_id in document["profiles"]:
        raise UserError(f"profile {profile_id!r} exists")
    entry = {"displayName": (display_name or profile_id).strip(), "aiRoles": []}
    if purpose:
        entry["purpose"] = check_purpose(purpose)
    if mode:
        entry["mode"] = check_mode(mode)
    document["profiles"][profile_id] = entry


def check_purpose(purpose: str) -> str:
    purpose = (purpose or "").strip()
    if len(purpose) > PURPOSE_MAX_LENGTH:
        raise UserError(f"the purpose is at most {PURPOSE_MAX_LENGTH} characters")
    return purpose


def set_profile(document: dict, profile_id: str, *, display_name: str | None = None, purpose: str | None = None,
                mode: str | None = None, clear_mode: bool = False) -> None:
    entry = _profile(document, profile_id)
    if display_name:
        entry["displayName"] = display_name.strip()
    if purpose is not None:
        text = check_purpose(purpose)
        if text:
            entry["purpose"] = text
        else:
            entry.pop("purpose", None)
    if clear_mode:
        entry.pop("mode", None)
    elif mode:
        entry["mode"] = check_mode(mode)


def remove_profile(document: dict, profile_id: str, detach: bool = False) -> list[str]:
    """Delete a profile. Its users must be moved first, or `detach` makes them generic (they lose the roles of the
    profile with it). Returns the users that were detached."""
    _profile(document, profile_id)
    members = users_of(document, profile_id)
    if members and not detach:
        raise UserError(f"profile {profile_id!r} still has users ({', '.join(members)}): move them to another profile first, "
                        "or detach them (they become generic and the roles of this profile stop applying to them)")
    for name in members:
        document["users"][name].pop("profile", None)
    del document["profiles"][profile_id]
    return members


def assign_role(document: dict, profile_id: str, role: str) -> None:
    import npdev_ai_config as aicfg

    try:
        aicfg.check_feature(role)
    except aicfg.AiConfigError as exc:
        raise UserError(str(exc).replace("feature", "role")) from None
    entry = _profile(document, profile_id)
    holder = owner_of(document, role)
    if holder and holder != profile_id:
        raise UserError(f"role {role!r} already belongs to profile {holder!r}: run `npdev ai profiles unassign {role}` first")
    roles = entry.setdefault("aiRoles", [])
    if role not in roles:
        roles.append(role)


def unassign_role(document: dict, role: str) -> str | None:
    holder = owner_of(document, role)
    if holder:
        document["profiles"][holder]["aiRoles"] = [r for r in document["profiles"][holder]["aiRoles"] if r != role]
    return holder


# --------------------------------------------------------------------------- users

def check_email(document: dict, user_id: str, email: str) -> str:
    """The e-mail, stripped, if it looks like one and no OTHER user has it (case does not matter)."""
    email = (email or "").strip()
    if len(email) > EMAIL_MAX_LENGTH or not EMAIL_PATTERN.match(email):
        raise UserError("that is not an e-mail address (expected name@domain)")   # never echoed: it may be a typo of something private
    for name, entry in sorted(document["users"].items()):
        if name != user_id and (entry.get("email") or "").strip().lower() == email.lower():
            raise UserError(f"{email} already belongs to user {name!r}: two users on one account share one free quota, "
                            "so give each user its own account")
    return email


def check_theme(theme: str) -> str:
    theme = (theme or "").strip().lower()
    if not THEME_PATTERN.match(theme):
        raise UserError("a theme is the id of one of the Manager's themes: 1-48 characters, a-z, 0-9, '.', '-' or '_'")
    return theme


def check_language(language: str) -> str:
    language = (language or "").strip().lower()
    if not LANGUAGE_PATTERN.match(language):
        raise UserError("a language is two letters, as the Manager's language picker offers (en, pt)")
    return language


def add_user(document: dict, user_id: str, display_name: str | None = None, email: str | None = None,
             profile: str | None = None, theme: str | None = None, language: str | None = None) -> None:
    check_id("user", user_id)
    if user_id in document["users"]:
        raise UserError(f"user {user_id!r} exists")
    if profile:
        _profile(document, profile)
    entry = {"displayName": (display_name or user_id).strip()}
    if profile:
        entry["profile"] = profile
    if email:
        entry["email"] = check_email(document, user_id, email)
    if theme:
        entry["theme"] = check_theme(theme)
    if language:
        entry["language"] = check_language(language)
    document["users"][user_id] = entry


def set_user(document: dict, user_id: str, *, display_name: str | None = None, email: str | None = None,
             clear_email: bool = False, profile: str | None = None, generic: bool = False, mode: str | None = None,
             clear_mode: bool = False, theme: str | None = None, clear_theme: bool = False,
             language: str | None = None, clear_language: bool = False) -> None:
    """Change what is given: the display name, the e-mail (or clear it), the profile (or `generic`: none), the mode,
    the theme and the language (each or clear it). Everything is checked before anything changes."""
    entry = _user(document, user_id)
    if profile and generic:
        raise UserError("give a profile or --generic, not both")
    if profile:
        _profile(document, profile)
    new_email = check_email(document, user_id, email) if email else None
    new_mode = check_mode(mode) if mode and not clear_mode else None
    new_theme = check_theme(theme) if theme and not clear_theme else None
    new_language = check_language(language) if language and not clear_language else None
    if display_name:
        entry["displayName"] = display_name.strip()
    if clear_email:
        entry.pop("email", None)
    elif new_email:
        entry["email"] = new_email
    if generic:
        entry.pop("profile", None)
    elif profile:
        entry["profile"] = profile
    if clear_mode:
        entry.pop("mode", None)
    elif new_mode:
        entry["mode"] = new_mode
    if clear_theme:
        entry.pop("theme", None)
    elif new_theme:
        entry["theme"] = new_theme
    if clear_language:
        entry.pop("language", None)
    elif new_language:
        entry["language"] = new_language


def remove_user(document: dict, user_id: str) -> None:
    _user(document, user_id)
    del document["users"][user_id]
    if document.get("active") == user_id:
        document["active"] = None


def use(document: dict, user_id: str | None) -> None:
    """Make a user the active one; None goes back to anonymous (roles decide)."""
    if user_id is not None:
        _user(document, user_id)
    document["active"] = user_id


# --------------------------------------------------------------------------- working mode

MODES_PATH = Path(__file__).resolve().parent / "ai-modes.json"
MODE_ENV = "NPDEV_MODE"


def modes() -> dict:
    """The mode catalogue (ai-modes.json): {"default": id, "modes": {id: {label, emphasis, reviewFocus}}}."""
    try:
        data = json.loads(MODES_PATH.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        raise UserError(f"cannot read {MODES_PATH} ({type(exc).__name__})") from None
    return data


def check_mode(mode_id: str) -> str:
    known = modes()["modes"]
    mode_id = (mode_id or "").strip().lower()
    if mode_id not in known:
        raise UserError(f"unknown mode {mode_id!r} (known: {', '.join(known)})")
    return mode_id


def effective_mode(document: dict, user_id: str) -> tuple[str, str]:
    """(mode, where it comes from): the user's own, else its profile's, else the default."""
    entry = _user(document, user_id)
    if entry.get("mode"):
        return check_mode(entry["mode"]), f"user {user_id}"
    profile_id = entry.get("profile")
    if profile_id and (document["profiles"].get(profile_id) or {}).get("mode"):
        return check_mode(document["profiles"][profile_id]["mode"]), f"profile {profile_id}"
    return modes()["default"], "default"


def active_mode(document: dict | None = None, environ=None) -> tuple[str, str]:
    """(mode id, why): NPDEV_MODE, else the active user's effective mode, else the default. Emphasis only -- a mode
    never allows or forbids anything (owner D-5, 2026-11-21)."""
    environ = os.environ if environ is None else environ
    wanted = (environ.get(MODE_ENV) or "").strip()
    if wanted:
        return check_mode(wanted), f"{MODE_ENV}"
    document = read(environ=environ) if document is None else document
    name = active_name(document, environ)
    if name:
        return effective_mode(document, name)
    return modes()["default"], "default"


def mode_focus(mode_id: str) -> str:
    """The one-sentence thing an AI review checks in this mode."""
    return modes()["modes"][mode_id]["reviewFocus"]


# --------------------------------------------------------------------------- who pays for a call

def active_name(document: dict, environ=None) -> str | None:
    environ = os.environ if environ is None else environ
    name = (environ.get(ACTIVE_ENV) or "").strip().lower() or document.get("active")
    if name:
        _user(document, name)   # fail closed: an unknown active user is never ignored
    return name or None


def resolve_accounts(feature: str | None, document: dict | None = None, environ=None) -> tuple[list[str], str | None]:
    """([account], why) for a call labelled `feature`: the ONE user whose key pays for it, or ([], None) when nobody
    applies. Never more than one account: see ONE TASK, ONE ACCOUNT in the module docstring."""
    document = read(environ=environ) if document is None else document
    name = active_name(document, environ)
    if name:
        return [name], f"active user {name}"
    if feature:
        owner = owner_of(document, feature)
        if owner:
            members = users_of(document, owner)
            if not members:
                raise UserError(f"role {feature!r} belongs to profile {owner!r}, which has no user yet: "
                                f"add one with `npdev ai users add <id> --profile {owner}`")
            if len(members) > 1:
                raise UserError(
                    f"role {feature!r} belongs to profile {owner!r}, which has {len(members)} users "
                    f"({', '.join(members)}). One call is paid by exactly one account, chosen before the run -- a quota "
                    f"that ran out never hands the call to another account. Choose: set NPDEV_AI_USER=<user> for this "
                    f"shell, run `npdev ai users use <user>`, or pass --account <user>")
            return members, f"role {feature} belongs to profile {owner}"
    return [], None
