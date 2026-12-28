"""The command line of `npdev host deploy --api`: tokens in, one result out. The work itself is npdev_host_cloud_deploy.

Tokens reach this process ONLY through its environment (the Manager reads its OS keychain and starts the CLI with them), never as an
argument and never from a file: NPDEV_RENDER_API_KEY, NPDEV_NEON_API_KEY and, for path B, NPDEV_GITHUB_TOKEN. Nothing here prints one.

Output follows the other host commands: with --json exactly ONE document on stdout (the Manager parses it) and progress on stderr; a
refusal is `{"ok": false, "error": {"code", "message", "fix"}}` with exit code 1, and the code is stable (the Manager translates it).
"""

from __future__ import annotations

import hashlib
import json
import os
import secrets
import sys
import urllib.parse
from pathlib import Path
from typing import Any, Callable

import npdev_app_auth
import npdev_host
import npdev_host_cloud as cloud
import npdev_host_cloud_deploy as flow
import npdev_vps

TOKEN_ENV = {"render": "NPDEV_RENDER_API_KEY", "neon": "NPDEV_NEON_API_KEY", "github": "NPDEV_GITHUB_TOKEN"}
BASE_ENV = {"render": "NPDEV_RENDER_API_URL", "neon": "NPDEV_NEON_API_URL", "github": "NPDEV_GITHUB_API_URL"}   # a fake server in the tests
TARGET = "render-neon"
KEYS_FILE = "host-cloud-keys.env"
MFA_KEY_NAME = "NPDEV_CLOUD_MFA_SECRET_KEY"   # in KEYS_FILE; the service gets it as NPDEV_AUTH_MFA_SECRET_KEY
DATABASE_VARS = ("SPRING_DATASOURCE_URL", "SPRING_DATASOURCE_USERNAME", "SPRING_DATASOURCE_PASSWORD")   # filled from Neon, not by the person
ACTIONS = ("deploy", "status", "suspend", "resume", "destroy")

FIXES = {
    "NO_TOKEN": "create an API key at the provider and give it to the Manager (or set the environment variable named in the message)",
    "NO_DEFINITION": "run `npdev host plan --app <app> --target render-neon` first",
    "NOT_GENERATED": "generate the app first (build it with NPDev), then run this again",
    "TARGET_NOT_SUPPORTED": "run `npdev host plan --app <app> --target render-neon`, or deploy by the manual guide for your target",
    "ENGINE_MISMATCH": "the app must use the Postgres engine; change the engine and regenerate, then run `npdev host plan` again",
    "NEEDS_CODE_PATH": "give --repo <the URL of an empty repository you own>, or give NPDev a GitHub token so it creates the repository",
    "BAD_REPO_URL": "give the https or ssh address of the repository, as GitHub shows it under Code",
    "NEEDS_OWNER": "choose one workspace and run again with --workspace <id>",
    "NEEDS_ENV": "this app needs variables NPDev cannot invent; deploy it by the manual guide (`npdev host guide`)",
    "REPO_NOT_EMPTY": "create a new empty repository and give its address with --repo",
    "NAME_TAKEN": "NPDev only manages what it created: delete or rename the existing one yourself, or rename this app",
    "NAME_MISMATCH": "run again with --confirm-name <the app's name>",
    "NOT_DEPLOYED": "deploy first with `npdev host deploy --app <app> --api`",
    "GIT_MISSING": "install git (https://git-scm.com) and run again",
    "GIT_FAILED": "check that your git can push to that repository (you are logged in and may write to it)",
    "STATE_UNREADABLE": "open data/host-cloud-state.json, fix it or move it away, and run again",
    "SERVICE_GONE": "the service was deleted outside NPDev: run `--action destroy` to clear the record, then deploy again",
}


# ---- environment ------------------------------------------------------------------------------------------------------
def _token(kind: str, *, needed: bool = True) -> str | None:
    value = (os.environ.get(TOKEN_ENV[kind]) or "").strip()
    if not value and needed:
        raise flow.Refusal("NO_TOKEN", f"no {kind.capitalize()} API key: set the environment variable {TOKEN_ENV[kind]}", env=TOKEN_ENV[kind], provider=kind)
    return value or None


def _base(kind: str) -> str | None:
    """A different API address is a test seam: only https, or http on this machine, so a token cannot be sent in clear to somewhere else."""
    value = (os.environ.get(BASE_ENV[kind]) or "").strip()
    if not value:
        return None
    parts = urllib.parse.urlparse(value)
    if parts.scheme == "https" or (parts.scheme == "http" and parts.hostname in ("127.0.0.1", "localhost")):
        return value
    raise flow.Refusal("BAD_API_URL", f"{BASE_ENV[kind]} must be https, or http on 127.0.0.1")


def _render() -> cloud.RenderClient:
    return cloud.RenderClient(_token("render"), _base("render"))


def _neon() -> cloud.NeonClient:
    return cloud.NeonClient(_token("neon"), _base("neon"))


def _github(*, needed: bool) -> cloud.GitHubClient | None:
    token = _token("github", needed=needed)
    return cloud.GitHubClient(token, _base("github")) if token else None


# ---- keys: the app's own login, made once and kept in secrets/ ---------------------------------------------------------
def _fresh_key() -> str:
    return secrets.token_hex(32)  # always past the 24 characters the prod profile asks of an API key


def cloud_keys(app_dir: Path) -> dict[str, str]:
    """The login key, the superuser key and the MFA encryption key of the CLOUD copy. Made once into secrets/host-cloud-keys.env
    (git-ignored, never exported), and reused later, so a destroy + deploy gives back the same login and the same MFA key.

    Each key is judged on its own: a file written before the MFA key existed keeps its login keys (they are what the running
    service has) and only gains the MFA key; a stored MFA key is never replaced unless it is not 32 bytes of base64, which the
    app could not have booted with."""
    path = Path(app_dir) / "secrets" / KEYS_FILE
    found: dict[str, str] = {}
    if path.is_file():
        for line in path.read_text(encoding="utf-8").splitlines():
            name, _, value = line.partition("=")
            if value.strip():
                found[name.strip()] = value.strip()
    changed = False
    if "NPDEV_CLOUD_LOGIN_KEY" not in found or "NPDEV_CLOUD_SUPERUSER_KEY" not in found:
        found["NPDEV_CLOUD_LOGIN_KEY"], found["NPDEV_CLOUD_SUPERUSER_KEY"] = _fresh_key(), _fresh_key()
        changed = True
    if not npdev_vps.is_mfa_secret_key(found.get(MFA_KEY_NAME, "")):
        found[MFA_KEY_NAME] = npdev_vps.fresh_mfa_secret_key()
        changed = True
    if changed:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes("".join(f"{k}={v}\n" for k, v in found.items()).encode("utf-8"))
        try:
            os.chmod(path, 0o600)
        except OSError:
            pass
    return {"login": found["NPDEV_CLOUD_LOGIN_KEY"], "superuser": found["NPDEV_CLOUD_SUPERUSER_KEY"], "mfa": found[MFA_KEY_NAME], "file": str(path)}


def app_env(app_dir: Path, plan: dict, keys: dict[str, str]) -> dict[str, str]:
    """The variables the service gets besides the database ones: what NPDev already resolved, plus the two login keys and the
    MFA encryption key (Render keeps the service's variables across redeploys, so this key is sent when the service is created)."""
    required = plan.get("requiredEnv") or npdev_host.required_env(plan)
    env = {name: info["value"] for name, info in required.items() if info.get("source") == "npdev" and info.get("value") is not None}
    if not _signs_people_in(app_dir, plan):   # an app with accounts takes no API key, so none is sent
        env["NPDEV_AUTH_APIKEYS"] = f"{keys['login']}=dev:developer:admin"
    env["NPDEV_SUPERUSER_BOOTSTRAPKEYHASH"] = hashlib.sha256(keys["superuser"].encode("utf-8")).hexdigest()
    env[npdev_vps.MFA_ENV] = keys["mfa"]
    unknown = sorted(n for n, info in required.items() if info.get("source") == "you" and n not in env and n not in DATABASE_VARS)
    if unknown:
        raise flow.Refusal("NEEDS_ENV", f"the app needs variables NPDev cannot fill in by itself: {', '.join(unknown)}", names=unknown)
    return env


def _signs_people_in(app_dir: Path, plan: dict) -> bool:
    return plan.get("authMode") == "jwt" or npdev_app_auth.uses_accounts(app_dir)


# ---- the command ------------------------------------------------------------------------------------------------------
def run_api(args: Any, app_dir: Path, *, health: Callable[[str], dict] | None = None,
            remote_checks: Callable[[str], list] | None = None, timing: dict | None = None) -> int:
    as_json = bool(getattr(args, "json", False))
    action = getattr(args, "action", None) or "deploy"
    try:
        result = _dispatch(args, Path(app_dir), action, health or _health, remote_checks or npdev_host.run_remote_checks, timing or {})
    except flow.Refusal as refusal:
        return _refuse(refusal.code, refusal.message, refusal.details, as_json)
    except cloud.CloudError as err:
        details = {"provider": err.provider, "status": err.status, "undone": getattr(err, "undone", []), "leftBehind": getattr(err, "left_behind", [])}
        return _refuse("PROVIDER_ERROR", str(err), details, as_json, fix=_provider_fix(err))
    if as_json:
        print(json.dumps({"schemaVersion": "npdev-cli-result.v1", "command": "host deploy", "ok": True, "action": action, **result}, indent=2))
    else:
        _print_text(action, result)
    return 0


def _provider_fix(err: cloud.CloudError) -> str:
    if err.status in (401, 403):
        return f"the {err.provider.capitalize()} key was refused: create a new one with the right permissions"
    if err.status == 402:
        return "the provider wants a payment method for this; NPDev only uses free plans"
    if err.status == 429:
        return "the provider is limiting requests (Render allows 20 service creations an hour): wait and run again"
    if err.status is None:
        return "NPDev could not reach the provider: check your internet connection and run again"
    return "read the message above; NPDev removed what this run had created (see undone)"


def _refuse(code: str, message: str, details: dict, as_json: bool, fix: str | None = None) -> int:
    fix = fix or FIXES.get(code, "")
    if as_json:
        print(json.dumps({"schemaVersion": "npdev-cli-result.v1", "command": "host deploy", "ok": False, "exitCode": 1,
                          "error": {"code": code, "message": message, "fix": fix, "details": details}}, indent=2))
    else:
        print(f"npdev: {message}", file=sys.stderr)
        if fix:
            print(f"       {fix}", file=sys.stderr)
    return 1


def _progress(text: str) -> None:
    print(f"npdev: {text}", file=sys.stderr)


def _health(url: str) -> dict:
    status, _body, _headers, _final = npdev_host._http_get(url.rstrip("/") + "/actuator/health", timeout=10.0)
    return {"ok": status == 200, "status": status}


def _dispatch(args: Any, app_dir: Path, action: str, health: Callable, remote_checks: Callable, timing: dict) -> dict:
    if action == "deploy":
        return _deploy(args, app_dir, health, remote_checks, timing)
    state = flow.read_state(app_dir)
    if action == "status" and not state:
        return {"deployed": False}
    if not state:
        raise flow.Refusal("NOT_DEPLOYED", "this app has no cloud deployment recorded (data/host-cloud-state.json)")
    if action == "status":
        return flow.status(app_dir, _render(), _neon())
    if action == "suspend":
        return flow.suspend(app_dir, _render())
    if action == "resume":
        return flow.resume(app_dir, _render())
    if action == "destroy":
        needs_github = bool((state.get("github") or {}).get("createdByNpdev"))
        github = _github(needed=False) if needs_github else None
        shown = flow.destroy_plan(app_dir)
        if not (getattr(args, "confirm_name", None) or "").strip():
            raise flow.Refusal("NAME_MISMATCH", f"this deletes {len(shown['items'])} thing(s); to go on, type the app's name: {shown['appName']}", plan=shown)
        return {**flow.destroy(app_dir, args.confirm_name, _render(), _neon(), github), "plan": shown}
    raise flow.Refusal("BAD_ACTION", f"unknown action {action!r}; use one of {', '.join(ACTIONS)}")


def _deploy(args: Any, app_dir: Path, health: Callable, remote_checks: Callable, timing: dict) -> dict:
    definition = npdev_host.read_definition(app_dir)
    if definition is None:
        raise flow.Refusal("NO_DEFINITION", f"no host.definition.json for {app_dir}")
    db_plan_path = app_dir / "_ops" / "resolved-db-plan.json"
    if not db_plan_path.is_file():
        raise flow.Refusal("NOT_GENERATED", f"{app_dir} has not been generated yet (no _ops/resolved-db-plan.json)")
    engine = json.loads(db_plan_path.read_text(encoding="utf-8")).get("engine")
    target = next((t for t in npdev_host.load_targets().get("targets", []) if t.get("id") == definition.get("target")), None)
    if target is None or target.get("id") != TARGET:
        raise flow.Refusal("TARGET_NOT_SUPPORTED", f"--api publishes to {TARGET} only; this app's target is {definition.get('target')!r}", target=definition.get("target"))
    if target.get("requiresEngine") and target["requiresEngine"] != engine:
        raise flow.Refusal("ENGINE_MISMATCH", f"{TARGET} needs the {target['requiresEngine']} engine but this app uses {engine}", engine=engine)

    plan = npdev_host.read_plan(app_dir) or npdev_host.resolve_plan(app_dir, definition)
    app_id = plan.get("appId") or app_dir.name
    repo = (getattr(args, "repo", None) or "").strip()
    if repo.startswith("-") or any(ch in repo for ch in "\r\n\0 "):
        raise flow.Refusal("BAD_REPO_URL", "that is not a repository address")
    github_token = _token("github", needed=False)
    if repo:
        code = flow.CodeSource(path="A", repo_url=repo)
    elif github_token:
        code = flow.CodeSource(path="B", repo_name=(getattr(args, "github_repo", None) or flow.cloud_name(app_id)), private=not getattr(args, "public", False))
    else:
        raise flow.Refusal("NEEDS_CODE_PATH", "NPDev needs a repository to put the code on")
    out_dir = Path(getattr(args, "out", None) or app_dir.parent / f"{app_dir.name}-deploy").expanduser().resolve()
    owner = getattr(args, "workspace", None)

    if getattr(args, "dry_run", False):                   # no network, nothing written
        required = plan.get("requiredEnv") or npdev_host.required_env(plan)
        sent = {*required, "NPDEV_SUPERUSER_BOOTSTRAPKEYHASH", npdev_vps.MFA_ENV}
        if not _signs_people_in(app_dir, plan):
            sent.add("NPDEV_AUTH_APIKEYS")
        return {"dryRun": True, **flow.plan(app_dir, app_id, code, owner_id=owner), "export": str(out_dir),
                "env": sorted(sent)}

    render, neon = _render(), _neon()
    github = _github(needed=code.path == "B")
    keys = cloud_keys(app_dir)
    env = app_env(app_dir, plan, keys)
    try:
        report = npdev_host.export_deploy_tree(app_dir, out_dir, plan)
    except npdev_host.ExportError as err:
        raise flow.Refusal("EXPORT_FAILED", str(err))
    _progress(f"exported {report.get('files')} files to {out_dir}")
    result = flow.deploy(app_dir=app_dir, app_id=app_id, export_dir=out_dir, code=code, env=env, render=render, neon=neon, github=github,
                         publisher=flow.GitPublisher(), github_token=github_token, owner_id=owner, region=getattr(args, "region", None) or "oregon",
                         keep_on_failure=bool(getattr(args, "keep_on_failure", False)), health=health, progress=_progress, **timing)
    if result.get("healthy"):
        findings = remote_checks(result["url"])
        result["checks"] = {"counts": _counts(findings), "toFix": [f for f in findings if f.get("status") == "fix"]}
    result["keysFile"] = keys["file"]
    if _signs_people_in(app_dir, plan):
        result["loginHint"] = (f"this app signs people in with accounts, and the cloud copy starts with none: open "
                               f"{result.get('url', 'the app')}/control-panel.html with the key in {keys['file']} "
                               f"(NPDEV_CLOUD_SUPERUSER_KEY) and create the first one under \"Add a login\"")
    else:
        result["loginHint"] = f"your login key is in {keys['file']} (NPDEV_CLOUD_LOGIN_KEY)"
    sent = ((flow.read_state(app_dir) or {}).get("render") or {}).get("envKeys") or []
    if npdev_vps.MFA_ENV in sent:
        result["mfaKeyHint"] = (f"the key that encrypts two-step sign-in secrets is in the same file ({MFA_KEY_NAME}); keep it, "
                                "a new one cannot read the old secrets")
    else:            # a service made before NPDev sent this key (an update sends no variables) still stores those secrets in clear
        result["mfaKeyHint"] = (f"this service was made before NPDev set the two-step sign-in key and its variables were not touched: "
                                f"add {npdev_vps.MFA_ENV} to it on Render (the value is {MFA_KEY_NAME} in the same file)")
    return result


def _counts(findings: list) -> dict:
    counts: dict[str, int] = {}
    for finding in findings:
        counts[finding.get("status", "unknown")] = counts.get(finding.get("status", "unknown"), 0) + 1
    return counts


def _print_text(action: str, result: dict) -> None:
    if action == "deploy" and result.get("dryRun"):
        print(f"Dry run for {result['name']} (path {result['codePath']}): nothing is contacted or written.")
        for step in result["steps"]:
            print(f"  - {step['step']}")
        print(f"Environment names: {', '.join(result['env'])}")
    elif action == "deploy":
        print(f"{'Live' if result['healthy'] else 'Deployed, not answering yet'}: {result['url']}")
        print(result["loginHint"])
        if result.get("mfaKeyHint"):
            print(result["mfaKeyHint"])
    else:
        print(json.dumps(result, indent=2))
