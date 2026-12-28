#!/usr/bin/env python3
"""Signing the command line in to a generated app that has accounts (``auth.mode`` = ``jwt``).

The generator records the sign-in mode in the app itself (``npdev_host.app_auth_mode``). An API-key app
sends ``X-Api-Key`` from ``secrets/api-key.env`` and an app without sign-in sends nothing; the callers do
that as before. An app with accounts has no key: on its first start with no users it writes the first
administrator to ``secrets/FIRST_ADMIN.txt`` (``username=`` and ``password=``; every other line is a ``#``
comment), and a command that must call the app signs in once at ``POST /api/auth/login`` and sends
``Authorization: Bearer <token>``.

Rules: the password is read here, sent in the body of that one request, and never printed, logged or put
in a URL. NPDEV_APP_USERNAME and NPDEV_APP_PASSWORD sign in as somebody else (for example after the
administrator changed the password). The first administrator's file is only used for an app on this
machine, and the request never goes through a proxy there.
"""

from __future__ import annotations

import json
import os
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

USERNAME_ENV = "NPDEV_APP_USERNAME"
PASSWORD_ENV = "NPDEV_APP_PASSWORD"
FIRST_ADMIN_NAME = "FIRST_ADMIN.txt"
LOGIN_PATH = "/api/auth/login"
_LOOPBACK_HOSTS = frozenset({"127.0.0.1", "localhost", "::1"})

# One attempt per account per process: a wrong password must not be tried again (the app throttles).
_answers: dict[tuple[str, str, str], tuple[bool, str]] = {}


class AppSignInError(Exception):
    """Why the command line could not sign in. The message never carries a password or a token."""


def uses_accounts(app_root: Path) -> bool:
    """Does this generated app sign people in with a username and password?"""
    import npdev_host  # local import: only the app's recorded mode is needed here

    return npdev_host.app_auth_mode(Path(app_root)) == "jwt"


def first_admin_file(app_root: Path) -> Path:
    """Where the app writes its first administrator."""
    return Path(app_root) / "secrets" / FIRST_ADMIN_NAME


def sign_in_hint(app_root: Path) -> str:
    """Where a person finds what to sign in with: the path only, never what is in the file."""
    return f"sign in with the username and password in {first_admin_file(app_root)}"


def read_first_admin(path: Path) -> tuple[str, str] | None:
    """(username, password) from a FIRST_ADMIN.txt, or None when it is absent or has no two such lines."""
    try:
        text = Path(path).read_text(encoding="utf-8-sig")
    except (OSError, UnicodeDecodeError):
        return None
    values: dict[str, str] = {}
    for line in text.splitlines():
        if line.lstrip().startswith("#") or "=" not in line:
            continue
        name, value = line.split("=", 1)
        values[name.strip()] = value
    username, password = values.get("username", "").strip(), values.get("password", "")
    return (username, password) if username and password else None


def _is_this_machine(base_url: str) -> bool:
    return urllib.parse.urlsplit(base_url).hostname in _LOOPBACK_HOSTS


def credentials(app_root: Path | None, base_url: str, *, wait: float = 0.0) -> tuple[str, str, str]:
    """(username, password, where they came from). The environment wins over the app's file.

    `wait` is for a command that has just started the app: the file may appear a moment after the app
    first answers its health check."""
    username, password = os.environ.get(USERNAME_ENV), os.environ.get(PASSWORD_ENV)
    how = f"set {USERNAME_ENV} and {PASSWORD_ENV} to an account of this app"
    if username or password:
        if not (username and password):
            raise AppSignInError(f"set both {USERNAME_ENV} and {PASSWORD_ENV}, or neither")
        return username, password, f"{USERNAME_ENV} / {PASSWORD_ENV}"
    if app_root is None:
        raise AppSignInError(f"this app signs people in with accounts -- {how}")
    if not _is_this_machine(base_url):
        raise AppSignInError(f"{base_url} is not this machine, and the first administrator's file is not sent "
                             f"anywhere else -- {how}")
    path = first_admin_file(app_root)
    deadline = time.monotonic() + wait
    while not path.is_file() and time.monotonic() < deadline:
        time.sleep(0.5)
    found = read_first_admin(path)
    if found is None:
        raise AppSignInError(f"no first administrator in {path} (the app writes it on its first start, when "
                             f"nobody exists yet) -- {how}")
    return found[0], found[1], str(path)


def _error_code(response: urllib.error.HTTPError) -> str:
    """The `error` word of a JSON refusal, and nothing else of the body."""
    try:
        code = json.loads(response.read().decode("utf-8")).get("error")
    except (OSError, ValueError, AttributeError):
        return ""
    return f" ({code})" if isinstance(code, str) and code else ""


def _post_login(base_url: str, username: str, password: str, source: str, timeout: float) -> str:
    request = urllib.request.Request(
        base_url.rstrip("/") + LOGIN_PATH, method="POST",
        data=json.dumps({"username": username, "password": password}).encode("utf-8"),
        headers={"Content-Type": "application/json", "Accept": "application/json"})
    handlers = [urllib.request.ProxyHandler({})] if _is_this_machine(base_url) else []
    try:
        with urllib.request.build_opener(*handlers).open(request, timeout=timeout) as response:
            body = json.loads(response.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        if exc.code == 401:
            raise AppSignInError(f"the app did not accept the password from {source}. If it was changed, set "
                                 f"{USERNAME_ENV} and {PASSWORD_ENV} to the current one.") from None
        if exc.code == 429:
            raise AppSignInError("the app is refusing sign-in attempts for a while (too many failures) -- "
                                 "try again later") from None
        raise AppSignInError(f"sign-in failed: HTTP {exc.code}{_error_code(exc)}") from None
    except ValueError:
        raise AppSignInError("sign-in failed: the app did not answer with JSON") from None
    if not isinstance(body, dict):
        raise AppSignInError("sign-in failed: the app answered without a token")
    if body.get("mfaRequired"):
        raise AppSignInError(f"the account from {source} has two-step sign-in turned on, which the command line "
                             f"cannot answer -- use another account ({USERNAME_ENV} / {PASSWORD_ENV})")
    token = body.get("token")
    if not isinstance(token, str) or not token:
        raise AppSignInError("sign-in failed: the app answered without a token")
    return token


def sign_in(base_url: str, username: str, password: str, *, source: str, timeout: float = 15.0) -> str:
    """A bearer token for this account. The app's answer (token or refusal) is kept for the process."""
    key = (base_url.rstrip("/"), username, password)
    if key not in _answers:
        try:
            _answers[key] = (True, _post_login(base_url, username, password, source, timeout))
        except AppSignInError as exc:
            _answers[key] = (False, str(exc))
        except (urllib.error.URLError, OSError) as exc:   # not an answer: nothing is remembered
            raise AppSignInError(f"could not reach {base_url} to sign in: {getattr(exc, 'reason', exc)}") from None
    ok, value = _answers[key]
    if not ok:
        raise AppSignInError(value)
    return value


def bearer_headers(app_root: Path | None, base_url: str, *, wait: float = 0.0,
                   timeout: float = 15.0) -> dict[str, str]:
    username, password, source = credentials(app_root, base_url, wait=wait)
    token = sign_in(base_url, username, password, source=source, timeout=timeout)
    return {"Authorization": f"Bearer {token}"}


def headers_for_record(record: dict, *, timeout: float = 15.0) -> dict[str, str]:
    """The headers for a call to the app `npdev_monitor.probe_app` described, whatever its sign-in mode."""
    if record.get("authMode") == "jwt":
        return bearer_headers(Path(record["finalAppRoot"]), record["probeBaseUrl"], timeout=timeout)
    if record.get("apiKey"):
        return {record.get("authHeader") or "X-Api-Key": record["apiKey"]}
    return {}
