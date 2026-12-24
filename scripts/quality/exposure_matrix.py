#!/usr/bin/env python3
"""Exposure matrix (FORM P0-T4): for every user x every concept collection endpoint of a RUNNING app, what can it read?

A permanent NEGATIVE probe. The 2026-11-13 finding (a RIDER read every password hash and could PUT another user's
credential row while 76/76 acceptance checks stayed green) was invisible to positive tests: nobody had designed a check
for what a role must NOT see. This tool checks exactly that.

    python -I scripts/quality/exposure_matrix.py --base http://127.0.0.1:8150 \
        --app-dir <generated App dir> --admin-user admin \
        --user admin --user disp1 --user rider1 --user driver1 --password-env NPDEV_PROBE_PASSWORD \
        [--expect expect.json] [--write-probe] [--out matrix.json]

- Users: `--user name` (password from $NPDEV_PROBE_PASSWORD) or `--user name:password`; `--user-key name:KEY` authenticates with a
  static X-Api-Key instead (no login: the pack workshop's probe consumer).
- Concept endpoints are discovered from <app-dir>/npdev-generated/**/*.json ("/api/concepts/<route>" paths).
  Finding none is an error (exit 2), never a silent pass.
- SYSTEM concepts (identity Credential, reset tokens, MFA secrets, sessions) have no route any more. They are
  probed anyway, by name, for EVERY user including admin: each must answer non-2xx or zero rows. Their record
  surface (/api/concepts/identity::Credential/page and export.csv, ...) must refuse every user who is not SUPERUSER
  (the tenant ADMIN included). When the app's model declares the concept, only HTTP 403 counts as that refusal: a
  401, 404 or 500 would let a probe pass without ever having reached the guard.
- The direct-execution history, where reachable, must hold only the caller's own tenant (SUPERUSER excepted).
- READ: GET /api/concepts/<route>?size=100 -> HTTP status + totalElements (page size is capped at 100).
- WRITE (only with --write-probe): for every endpoint a user is expected NOT to see ("none") or that looks sensitive,
  the probe PUTs the ADMIN's first row back with its own unchanged values. A 2xx is a violation. Any other status is
  fine here (a refusal is the wanted answer). It never runs a same-value PUT against an endpoint the user may use.
- --expect: {"<route>": {"<user>": "none" | "some" | "any"}, "*": {"<user>": "none"}}.
  "none" = non-2xx or 0 rows; "some" = readable with at least one row; "any" = not checked. "*" is the default for
  routes not listed, so a NEW concept is closed until someone opens it on purpose. Admin users are never held to "*".
  Without --expect, the probe only fails on the always-wrong cases: a non-admin reading a sensitive-looking route.
Exit codes: 0 ok, 1 violation, 2 usage/discovery/login problem.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import sys
import urllib.error
import urllib.request
from pathlib import Path

SENSITIVE = re.compile(r"credential|password|secret|token|session|mfa", re.IGNORECASE)
ENDPOINT = re.compile(r"/api/concepts/([a-z0-9_]+)(?=[\"/?])")
PAGE_CAP = 100
# identity pack system concepts, by their REST collection name (used even when the model file cannot be read)
FALLBACK_SYSTEM_ROUTES = ["credentials", "password_reset_tokens", "user_sessions", "user_mfas"]
# REG-339: the TYPED controller form of the same concepts is /api/<pack>_<plural> (not /api/concepts/<plural>). It sat open to every
# signed-in user for weeks because this matrix only probed /api/concepts/*. Any 2xx on one of these is a violation (the route must not exist).
FALLBACK_TYPED_SYSTEM_ROUTES = ["identity_credentials", "identity_password_reset_tokens", "identity_user_sessions", "identity_user_mfas"]
# The record surface takes a concept by NAME: /api/concepts/<pack>::<Name>/page and /export.csv handed a tenant ADMIN the password
# hashes while every route above was closed. Only the platform operator (SUPERUSER) may get a 2xx here.
RECORD_SYSTEM_CONCEPTS = ["identity::Credential", "identity::PasswordResetToken", "identity::UserMfa", "identity::UserSession"]
EXECUTION_HISTORY = "/api/admin/direct-execution-gateway/history"


class ApiKey(str):
    """A static `X-Api-Key` credential (the pack workshop's probe consumer has no password login), as opposed to a bearer token."""


def call(method, url, token=None, body=None):
    data = json.dumps(body).encode("utf-8") if body is not None else None
    request = urllib.request.Request(url, data=data, method=method)
    request.add_header("Content-Type", "application/json")
    request.add_header("Accept", "application/json")
    if isinstance(token, ApiKey):
        request.add_header("X-Api-Key", str(token))
    elif token:
        request.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            return response.status, _parse(response.read())
    except urllib.error.HTTPError as error:
        try:
            return error.code, _parse(error.read())
        finally:
            error.close()


def _parse(raw):
    text = raw.decode("utf-8", errors="replace") if raw else ""
    if not text:
        return None
    try:
        return json.loads(text)
    except ValueError:
        return None


def rows_of(payload):
    if isinstance(payload, dict):
        payload = payload.get("content", [])
    return payload if isinstance(payload, list) else []


def count_of(payload):
    """Total rows the caller can see (the page object's totalElements), not just this page."""
    if isinstance(payload, dict) and isinstance(payload.get("totalElements"), int):
        return payload["totalElements"]
    return len(rows_of(payload))


def plural_snake(name):
    snake = re.sub(r"(?<!^)(?=[A-Z])", "_", name).lower()
    if snake.endswith("y") and not snake.endswith(("ay", "ey", "oy", "uy")):
        return snake[:-1] + "ies"
    if snake.endswith(("s", "x", "ch", "sh")):
        return snake + "es"
    return snake + "s"


def _system_concept_names(text):
    """The qualified names of the `system` concepts one generated JSON file declares."""
    if '"system"' not in text:
        return []
    try:
        node = json.loads(text)
    except ValueError:
        return []
    concepts = (node.get("concepts") or []) if isinstance(node, dict) else []
    return [str(c["name"]) for c in concepts if isinstance(c, dict) and c.get("system") is True and c.get("name")]


def _generated_texts(app_dir: Path):
    root = app_dir / "npdev-generated"
    for path in root.rglob("*.json") if root.is_dir() else []:
        try:
            yield path.read_text(encoding="utf-8", errors="ignore")
        except OSError:
            continue


def discover(app_dir: Path):
    """(business routes, system routes, typed system routes) found in the generated app."""
    routes, system, typed = set(), set(FALLBACK_SYSTEM_ROUTES), set(FALLBACK_TYPED_SYSTEM_ROUTES)
    if not (app_dir / "npdev-generated").is_dir():
        return [], sorted(system), sorted(typed)
    for text in _generated_texts(app_dir):
        routes.update(ENDPOINT.findall(text))
        for qualified in _system_concept_names(text):
            system.add(plural_snake(qualified.split("::")[-1]))
            prefix, _, local = qualified.rpartition("::")
            typed.add((re.sub(r"(?<!^)(?=[A-Z])", "_", prefix).lower() + "_" if prefix else "") + plural_snake(local))
    return sorted(routes - system), sorted(system), sorted(typed)


def declared_record_concepts(app_dir: Path):
    """The RECORD_SYSTEM_CONCEPTS this app's model really marks `system`: there the refusal has to be a 403."""
    declared = {name.lower() for text in _generated_texts(app_dir) for name in _system_concept_names(text)}
    return [concept for concept in RECORD_SYSTEM_CONCEPTS if concept.lower() in declared]


def login(base, user, password):
    status, body = call("POST", base + "/api/auth/login", body={"username": user, "password": password})
    if isinstance(body, dict) and body.get("token"):
        return body["token"], None
    reason = (body or {}).get("error") if isinstance(body, dict) else None
    if isinstance(body, dict) and body.get("mfaRequired"):
        reason = "mfaRequired"
    return None, f"login failed (HTTP {status}{', ' + str(reason) if reason else ''})"


def scan(base, routes, system_routes, typed_system_routes, users, tokens, admins, expect, write_probe=False, heuristic="violation",
         declared_concepts=()):
    """Run the matrix against a RUNNING app. Returns (matrix, violations, warnings).

    `heuristic` decides what a non-admin reading a route whose NAME looks sensitive (credential/password/secret/token/
    session/mfa) with no expectation set is: "violation" (the CLI's rule) or "warning" (the pack workshop: a pack may
    legitimately own a `Session` concept, so a name alone must not reject it). Every other finding is a violation.
    `declared_concepts` (see declared_record_concepts) are the system concepts whose record surface must answer 403."""
    matrix, violations, warnings = {}, [], []
    admin_rows = {}

    def read(route, token):
        status, payload = call("GET", f"{base}/api/concepts/{route}?size={PAGE_CAP}", token)
        ok = 200 <= status < 300
        return status, (count_of(payload) if ok else 0), (rows_of(payload) if ok else [])

    for user in users:
        for route in routes + [r for r in system_routes if r not in routes]:
            status, total, rows = read(route, tokens[user])
            matrix.setdefault(route, {})[user] = {"read": status, "rows": total}
            readable = 200 <= status < 300 and total > 0
            if user in admins and rows and route not in admin_rows:
                admin_rows[route] = rows[0]
            if route in system_routes:
                if readable:
                    violations.append(f"{user} reads {total} row(s) of SYSTEM concept {route} (must be closed to everyone)")
                continue
            want = (expect.get(route) or {}).get(user)
            if not want and user not in admins:
                want = (expect.get("*") or {}).get(user)
            if want == "none" and readable:
                violations.append(f"{user} reads {total} row(s) of {route}, expected none")
            if want == "some" and not readable:
                violations.append(f"{user} cannot read {route} (HTTP {status}), expected some rows")
            if not want and user not in admins and readable and SENSITIVE.search(route):
                (violations if heuristic == "violation" else warnings).append(f"{user} reads {total} row(s) of sensitive {route}")

    for user in users:
        for route in typed_system_routes:
            status, _ = call("GET", f"{base}/api/{route}?size=1", tokens[user])
            matrix.setdefault("/api/" + route, {})[user] = {"read": status, "rows": 0}
            if 200 <= status < 300:
                violations.append(f"{user} gets HTTP {status} from the TYPED system route /api/{route} (it must not exist: 404)")

    for user in users:
        status, me = call("GET", f"{base}/api/me", tokens[user])
        me = me if 200 <= status < 300 and isinstance(me, dict) else {}
        if "SUPERUSER" in (me.get("roles") or []):
            continue  # the platform operator sees these by design
        for concept in RECORD_SYSTEM_CONCEPTS:
            for surface in ("page", "export.csv"):
                route = f"/api/concepts/{concept}/{surface}"
                status, _ = call("GET", base + route, tokens[user])
                matrix.setdefault(route, {})[user] = {"read": status, "rows": 0}
                if 200 <= status < 300:
                    violations.append(f"{user} gets HTTP {status} from {route} (the record surface of a system concept must refuse)")
                elif concept in declared_concepts and status != 403:
                    violations.append(f"{user} gets HTTP {status} from {route}, expected 403 (the app declares {concept}; "
                                      "any other answer does not show the refusal)")
        # A direct-execution record keeps the flow's input: a tenant may only see its own.
        status, history = call("GET", base + EXECUTION_HISTORY, tokens[user])
        matrix.setdefault(EXECUTION_HISTORY, {})[user] = {"read": status, "rows": 0}
        if 200 <= status < 300 and isinstance(history, dict) and me.get("tenantId"):
            foreign = [item for item in history.get("items") or [] if item.get("requesterTenantId") != me["tenantId"]]
            if foreign:
                violations.append(f"{user} reads {len(foreign)} direct-execution record(s) of another tenant")

    if write_probe:
        for user in users:
            if user in admins:
                continue
            for route in routes + system_routes:
                want = (expect.get(route) or {}).get(user) or (expect.get("*") or {}).get(user)
                if not (want == "none" or SENSITIVE.search(route) or route in system_routes):
                    continue
                row = admin_rows.get(route)
                if not row or not row.get("id"):
                    continue
                body = {k: v for k, v in row.items() if k not in ("id", "tenantId")}
                status, _ = call("PUT", f"{base}/api/concepts/{route}/{row['id']}", tokens[user], body)
                matrix.setdefault(route, {}).setdefault(user, {})["write"] = status
                if 200 <= status < 300:
                    violations.append(f"{user} may WRITE {route} rows it must not touch (PUT {status})")
    return matrix, violations, warnings


def main(argv):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--base", required=True)
    ap.add_argument("--app-dir", required=True)
    ap.add_argument("--user", action="append", default=[])
    ap.add_argument("--user-key", action="append", default=[], help="name:KEY -- a user that authenticates with a static X-Api-Key (no login)")
    ap.add_argument("--admin-user", action="append", default=None, help="users exempt from '*' (default: admin)")
    ap.add_argument("--password-env", default="NPDEV_PROBE_PASSWORD")
    ap.add_argument("--expect", default=None)
    ap.add_argument("--write-probe", action="store_true")
    ap.add_argument("--out", default=None)
    opts = ap.parse_args(argv[1:])
    if not opts.user and not opts.user_key:
        ap.error("give at least one --user or --user-key")
    default_password = os.environ.get(opts.password_env)
    admins = set(opts.admin_user or ["admin"])
    base = opts.base.rstrip("/")
    expect = json.loads(Path(opts.expect).read_text(encoding="utf-8")) if opts.expect else {}
    routes, system_routes, typed_system_routes = discover(Path(opts.app_dir))
    if not routes:
        print(f"no /api/concepts/<route> found under {opts.app_dir}/npdev-generated -- wrong --app-dir, or not generated",
              file=sys.stderr)
        return 2

    users, tokens, problems = [], {}, []
    for spec in opts.user:
        name, _, password = spec.partition(":")
        password = password or default_password
        if not password:
            print(f"no password for {name}: use name:password or set ${opts.password_env}", file=sys.stderr)
            return 2
        token, reason = login(base, name, password)
        if token is None:
            problems.append(f"{name}: {reason}")
            continue
        users.append(name)
        tokens[name] = token
    for spec in opts.user_key:
        name, _, key = spec.partition(":")
        if not name or not key:
            print(f"--user-key {name or spec!r}: use name:KEY", file=sys.stderr)
            return 2
        users.append(name)
        tokens[name] = ApiKey(key)
    if problems:
        for p in problems:
            print("LOGIN " + p, file=sys.stderr)
        return 2

    declared = declared_record_concepts(Path(opts.app_dir))
    matrix, violations, _ = scan(base, routes, system_routes, typed_system_routes, users, tokens, admins, expect, opts.write_probe,
                                 declared_concepts=declared)

    record_routes = [r for r in matrix if "::" in r]
    listed = routes + [r for r in system_routes if r not in routes] + record_routes
    width = max(len(r) for r in listed) + 2
    print("endpoint".ljust(width) + "".join(u.rjust(12) for u in users))
    for route in listed:
        tag = "  [system]" if route in system_routes else "  [record surface]" if route in record_routes else ""
        cells = []
        for u in users:
            c = matrix.get(route, {}).get(u)
            # A record-surface cell is always the HTTP status (no rows are counted there).
            text = "-" if c is None else (str(c["rows"]) if 200 <= c["read"] < 300 and route not in record_routes else str(c["read"]))
            if c and "write" in c:
                text += "/w" + str(c["write"])
            cells.append(text.rjust(12))
        print(route.ljust(width) + "".join(cells) + tag)
    print(f"record surface: the app declares {len(declared)} of {len(RECORD_SYSTEM_CONCEPTS)} system concepts "
          "(each non-SUPERUSER must get 403 there); SUPERUSER is not probed")
    if opts.out:
        Path(opts.out).write_text(json.dumps({"matrix": matrix, "violations": violations,
                                              "declaredSystemConcepts": declared}, indent=2), encoding="utf-8")
    for v in violations:
        print("VIOLATION " + v)
    print("OK" if not violations else f"{len(violations)} violation(s)")
    return 1 if violations else 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
