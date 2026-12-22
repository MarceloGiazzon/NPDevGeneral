"""`npdev host deploy --api`: publish a generated app to Render (the web service) + Neon (the Postgres) by their APIs, and look after it.

This is the ORCHESTRATION; the three API clients are npdev_host_cloud. Everything it touches arrives as a parameter (the clients, the git
publisher, the health probe, the clock), so the tests drive it against fake servers and a local bare repository, offline.

The rules, each one enforced here and proved by a test:
* Idempotent. The record `<app>/data/host-cloud-state.json` is written after EVERY resource is created, so a second run reuses what the
  first made and a run that died half way leaves a record `destroy` can clean up. Render allows only 20 service creations an hour.
* It touches only what NPDev made. A service, project or repository that exists under the wanted name but is NOT in the record is
  somebody else's: the run stops with NAME_TAKEN instead of adopting or deleting it.
* A failure undoes only what THIS run created, in reverse order (service, database, repository), and says what it could not undo.
* Never a paid plan (the client refuses it), never a deletion without the app's name typed back, never a secret in the record: the
  record holds ids, addresses and the NAMES of the variables sent to the service; the database password lives in Render's
  environment and nowhere on this machine.
* The service's variables are sent once, when it is created: an update only triggers a deploy and Render keeps what the service has.
  That is how a generated secret (the login keys, the MFA encryption key) stays the same across redeploys.
"""

from __future__ import annotations

import base64
import datetime
import json
import os
import re
import subprocess
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable

import npdev_host_cloud as cloud
import npdev_redact

STATE_FILE = "host-cloud-state.json"
STATE_SCHEMA = "npdev-host-cloud-state.v1"
PUSH_BRANCH = "main"
GIT_IDENTITY = ("-c", "user.name=NPDev", "-c", "user.email=npdev@localhost", "-c", "commit.gpgsign=false", "-c", "core.autocrlf=false")


class Refusal(Exception):
    """A handled stop: the CLI prints it as JSON with this `code` (like ENGINE_MISMATCH) and exits 1. Nothing was left half-done by it."""

    def __init__(self, code: str, message: str, **details: Any) -> None:
        super().__init__(message)
        self.code, self.message, self.details = code, message, details


@dataclass
class CodeSource:
    """How the code reaches Render. Path A: the person gives the URL of a repository they own and git pushes with the login they already
    have. Path B: a GitHub token lets NPDev create the repository itself."""
    path: str                       # "A" or "B"
    repo_url: str | None = None     # A: the repository to push to
    repo_name: str | None = None    # B: the name to create (default: the service name)
    private: bool = True


# ---- names and the record ---------------------------------------------------------------------------------------------
def cloud_name(app_id: str) -> str:
    """One name for the service, the Neon project and the repository: lowercase letters, digits and hyphens."""
    name = re.sub(r"[^a-z0-9]+", "-", app_id.lower()).strip("-")[:40].strip("-")
    return name or "npdev-app"


def state_path(app_dir: Path) -> Path:
    return Path(app_dir) / "data" / STATE_FILE


def read_state(app_dir: Path) -> dict | None:
    try:
        state = json.loads(state_path(app_dir).read_text(encoding="utf-8"))
    except FileNotFoundError:
        return None
    except ValueError as exc:
        raise Refusal("STATE_UNREADABLE", f"{STATE_FILE} is not valid JSON ({exc}); fix or remove it by hand, NPDev will not guess what it held")
    return state if state.get("schemaVersion") == STATE_SCHEMA else None


def write_state(app_dir: Path, state: dict) -> None:
    path = state_path(app_dir)
    path.parent.mkdir(parents=True, exist_ok=True)
    state = {**state, "schemaVersion": STATE_SCHEMA, "updatedAt": _now()}
    tmp = path.with_suffix(".tmp")
    tmp.write_bytes((json.dumps(state, indent=2, sort_keys=True, ensure_ascii=False) + "\n").encode("utf-8"))
    os.replace(tmp, path)


def _now() -> str:
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


# ---- git ---------------------------------------------------------------------------------------------------------------
class GitPublisher:
    """Puts the export directory on the repository with the system `git`.

    The token of path B never goes in a URL, an argument or a file: it travels in the CHILD's environment as a git config entry
    (GIT_CONFIG_*), which git reads and nobody can list afterwards. Path A uses the login the person's git already has, with prompts
    switched off so a missing login is an error and not a hang."""

    def __init__(self, git: str = "git", run: Callable[..., Any] = subprocess.run) -> None:
        self.git, self._run = git, run

    def _env(self, token: str | None, url: str) -> dict[str, str]:
        env = {**os.environ, "GIT_TERMINAL_PROMPT": "0", "GCM_INTERACTIVE": "never", "LC_ALL": "C"}
        if token and url.startswith("https://github.com/"):
            basic = base64.b64encode(f"x-access-token:{token}".encode()).decode()
            env.update({"GIT_CONFIG_COUNT": "1", "GIT_CONFIG_KEY_0": "http.https://github.com/.extraheader",
                        "GIT_CONFIG_VALUE_0": f"Authorization: Basic {basic}"})
        return env

    def _git(self, work_dir: Path, args: list[str], *, token: str | None = None, url: str = "", check: bool = True) -> subprocess.CompletedProcess:
        try:
            done = self._run([self.git, *GIT_IDENTITY, *args], cwd=work_dir, env=self._env(token, url), capture_output=True, text=True,
                             encoding="utf-8", errors="replace", timeout=300)
        except FileNotFoundError:
            raise Refusal("GIT_MISSING", "git is not installed or not on the PATH; NPDev needs it to put the code on the repository")
        except subprocess.TimeoutExpired:
            raise Refusal("GIT_TIMEOUT", f"git {args[0]} took more than 5 minutes and was stopped")
        if check and done.returncode != 0:
            known = [token] if token else []
            if token:
                known.append(base64.b64encode(f"x-access-token:{token}".encode()).decode())
            text = npdev_redact.redact_text((done.stderr or done.stdout or "").strip()[-600:], known=known)[0]
            raise Refusal("GIT_FAILED", f"git {args[0]} failed: {text}")
        return done

    def remote_head(self, work_dir: Path, url: str, token: str | None = None) -> str | None:
        done = self._git(work_dir, ["ls-remote", url, f"refs/heads/{PUSH_BRANCH}"], token=token, url=url)
        return done.stdout.split()[0] if done.stdout.strip() else None

    def publish(self, work_dir: Path, url: str, *, token: str | None = None, may_continue_history: bool, message: str = "NPDev export") -> str:
        """Commit the directory's files and push them to `url` branch main; returns the pushed commit. A repository that already has
        history is continued ONLY when `may_continue_history` (NPDev pushed it before); otherwise it is refused, because the new commit
        replaces the files of the old tree and that is somebody's work."""
        work_dir = Path(work_dir)
        if not (work_dir / ".git").exists():
            self._git(work_dir, ["init", "-q"])
        self._git(work_dir, ["symbolic-ref", "HEAD", f"refs/heads/{PUSH_BRANCH}"])
        remote = self.remote_head(work_dir, url, token)
        if remote and not may_continue_history:
            raise Refusal("REPO_NOT_EMPTY", f"{url} already has code on '{PUSH_BRANCH}' and NPDev did not put it there; give an empty repository "
                                            "(NPDev replaces the files of the branch it pushes to)")
        if remote:
            self._git(work_dir, ["fetch", "-q", "--depth=1", url, PUSH_BRANCH], token=token, url=url)
            self._git(work_dir, ["reset", "-q", "--soft", "FETCH_HEAD"])
        self._git(work_dir, ["add", "-A"])
        dirty = self._git(work_dir, ["status", "--porcelain"]).stdout.strip()
        have_head = self._git(work_dir, ["rev-parse", "-q", "--verify", "HEAD"], check=False).returncode == 0
        if dirty or not have_head:
            self._git(work_dir, ["commit", "-q", "-m", message, "--allow-empty"])
        self._git(work_dir, ["push", "-q", url, f"HEAD:refs/heads/{PUSH_BRANCH}"], token=token, url=url)
        return self._git(work_dir, ["rev-parse", "HEAD"]).stdout.strip()


# ---- the plan ---------------------------------------------------------------------------------------------------------
def plan(app_dir: Path, app_id: str, code: CodeSource, *, owner_id: str | None = None) -> dict:
    """What `deploy` WOULD do, from the local record alone: no network. This is the --dry-run answer."""
    name = cloud_name(app_id)
    state = read_state(app_dir) or {}
    steps = []
    if code.path == "B" and not (state.get("github") or {}).get("repo"):
        steps.append({"step": "github-create-repo", "name": code.repo_name or name, "private": code.private})
    steps.append({"step": "git-push", "to": code.repo_url or "the repository created above", "branch": PUSH_BRANCH})
    if not (state.get("neon") or {}).get("projectId"):
        steps.append({"step": "neon-create-project", "name": name, "pgVersion": 17})
    steps.append({"step": "render-update" if (state.get("render") or {}).get("serviceId") else "render-create-service", "name": name,
                  "runtime": "docker", "plan": "free", "dockerfile": "./Dockerfile.build"})
    steps.append({"step": "wait-live", "then": "health check on /actuator/health"})
    return {"name": name, "codePath": code.path, "ownerId": owner_id, "known": bool(state), "steps": steps}


# ---- deploy -----------------------------------------------------------------------------------------------------------
def _pick_owner(render: cloud.RenderClient, wanted: str | None) -> dict:
    owners = render.list_owners()
    if wanted:
        found = next((o for o in owners if o["id"] == wanted), None)
        if not found:
            raise Refusal("OWNER_NOT_FOUND", f"the Render workspace {wanted} is not one of this token's workspaces", workspaces=[o["id"] for o in owners])
        return found
    if len(owners) == 1:
        return owners[0]
    if not owners:
        raise Refusal("NO_WORKSPACE", "this Render token sees no workspace")
    raise Refusal("NEEDS_OWNER", "this Render token sees more than one workspace; choose one", workspaces=[{"id": o["id"], "name": o.get("name")} for o in owners])


def deploy(*, app_dir: Path, app_id: str, export_dir: Path, code: CodeSource, env: dict[str, str], render: cloud.RenderClient,
           neon: cloud.NeonClient, github: cloud.GitHubClient | None, publisher: GitPublisher, github_token: str | None = None,
           owner_id: str | None = None, region: str = "oregon", neon_region: str | None = None, keep_on_failure: bool = False,
           health: Callable[[str], dict], progress: Callable[[str], None] = lambda text: None, sleep: Callable[[float], None] = time.sleep,
           wait_timeout: float = 900.0, health_timeout: float = 240.0, poll: float = 10.0) -> dict:
    """Create or update the app in the cloud. Returns the result dict; raises Refusal (handled stop) or cloud.CloudError (a provider said no)."""
    name = cloud_name(app_id)
    state = read_state(app_dir) or {"appId": app_id, "name": name, "createdAt": _now()}
    created_now: list[tuple[str, dict]] = []          # what THIS run made, in order: the only things a failure may undo

    def remember() -> None:
        write_state(app_dir, {**state, "status": state.get("status", "creating")})

    try:
        # -- read-only checks first: fail before anything is created -------------------------------------------------
        if code.path == "B" and github is None:
            raise Refusal("NO_GITHUB_TOKEN", "path B needs a GitHub token, to create the repository")
        if code.path == "A" and not code.repo_url:
            raise Refusal("NO_REPO_URL", "path A needs the URL of a repository you own")
        owner = _pick_owner(render, owner_id or (state.get("render") or {}).get("ownerId"))
        known_service = (state.get("render") or {}).get("serviceId")
        if not known_service:
            other = render.find_service(name, owner["id"])
            if other:
                raise Refusal("NAME_TAKEN", f"a Render service called '{name}' already exists and NPDev did not create it; NPDev will not touch it",
                              serviceId=other["id"])
        known_project = (state.get("neon") or {}).get("projectId")
        if not known_project and neon.find_project(name):
            raise Refusal("NAME_TAKEN", f"a Neon project called '{name}' already exists and NPDev did not create it; NPDev will not touch it")

        # -- code ----------------------------------------------------------------------------------------------------
        repo_url = code.repo_url
        if code.path == "B":
            gh = state.get("github") or {}
            if gh.get("repo"):
                repo_url = gh["cloneUrl"]
            else:
                progress(f"creating the repository {code.repo_name or name} on GitHub")
                existing = github.get_repo(github.get_user()["login"], code.repo_name or name)
                if existing:
                    raise Refusal("NAME_TAKEN", f"the repository '{existing['full_name']}' already exists and NPDev did not create it", repo=existing["full_name"])
                repo = github.create_repo(code.repo_name or name, private=code.private, description="Generated by NPDev")
                gh = state["github"] = {"owner": repo["owner"]["login"], "repo": repo["name"], "cloneUrl": repo["clone_url"], "url": repo["html_url"],
                                        "createdByNpdev": True}
                created_now.append(("github", gh))
                remember()
                repo_url = repo["clone_url"]
        # Existing history is continued only on the repository NPDev itself pushed to last time (a changed URL is a different repository)
        may_continue = bool(state.get("pushedBefore")) and (state.get("github") or {}).get("cloneUrl") == repo_url
        progress("putting the code on the repository (git push)")
        commit = publisher.publish(Path(export_dir), repo_url, token=github_token if code.path == "B" else None, may_continue_history=may_continue)
        state["pushedBefore"], state["lastCommit"] = True, commit
        if (state.get("github") or {}).get("cloneUrl") != repo_url:
            state["github"] = {"cloneUrl": repo_url, "url": repo_url, "createdByNpdev": False}
        remember()

        # -- database ------------------------------------------------------------------------------------------------
        datasource: dict[str, str] = {}
        if known_project:
            progress("the Neon database already exists: reusing it")
            if not (state.get("render") or {}).get("serviceId"):      # a service is still to be created and needs the connection
                known = state["neon"]
                datasource = cloud.jdbc_from_neon(neon.connection_parameters(known["projectId"], database=known.get("database", "neondb"),
                                                                              role=known.get("role", "neondb_owner")))
        else:
            progress("creating the Neon database")
            made = neon.create_project(name, region_id=neon_region)
            state["neon"] = {"projectId": made["project"]["id"], "name": name, "createdByNpdev": True,
                             "database": made["parameters"]["database"], "role": made["parameters"]["role"]}
            created_now.append(("neon", state["neon"]))
            remember()
            neon.wait_operations(made["project"]["id"], made["operation_ids"], interval=2.0)
            datasource = cloud.jdbc_from_neon(made["parameters"])

        # -- service -------------------------------------------------------------------------------------------------
        service_state = state.get("render") or {}
        if service_state.get("serviceId"):
            progress("the Render service exists: deploying the new code")
            try:
                service = render.get_service(service_state["serviceId"])
            except cloud.CloudError as err:
                if err.status == 404:
                    raise Refusal("SERVICE_GONE", f"the Render service {service_state['serviceId']} no longer exists (deleted outside NPDev)")
                raise
            deploy_id = render.trigger_deploy(service["id"])["id"]
        else:
            progress("creating the Render service (free plan)")
            body = cloud.render_web_service_body(name=name, owner_id=owner["id"], repo=_https(repo_url), branch=PUSH_BRANCH, region=region,
                                                 env_vars={**env, **datasource})
            service, deploy_id = render.create_service(body)
            # envKeys: the NAMES NPDev sent (never a value). An update sends no variables (Render keeps the service's), so this is the
            # only way to know later whether a variable such as the MFA encryption key ever reached the service.
            state["render"] = {"serviceId": service["id"], "ownerId": owner["id"], "name": name, "createdByNpdev": True,
                               "url": (service.get("serviceDetails") or {}).get("url", ""), "dashboardUrl": service.get("dashboardUrl", ""),
                               "envKeys": sorted({**env, **datasource})}
            created_now.append(("render", state["render"]))
            remember()
        progress("waiting for Render to build and start the app (a few minutes)")
        render.wait_live(service["id"], deploy_id, timeout=wait_timeout, interval=poll)

        # -- health --------------------------------------------------------------------------------------------------
        url = state["render"]["url"] or (service.get("serviceDetails") or {}).get("url", "")
        state["render"]["url"] = url
        report = _wait_healthy(health, url, timeout=health_timeout, interval=poll, sleep=sleep)
        state["status"], state["checkedAt"], state["healthy"] = ("live" if report.get("ok") else "unhealthy"), _now(), bool(report.get("ok"))
        write_state(app_dir, state)
        return {"status": state["status"], "url": url, "healthy": bool(report.get("ok")), "health": report, "serviceId": service["id"],
                "dashboardUrl": state["render"].get("dashboardUrl", ""), "projectId": state["neon"]["projectId"], "repo": state["github"]["url"],
                "created": [kind for kind, _ in created_now], "commit": commit}
    except (Refusal, cloud.CloudError) as failure:
        undone = [] if keep_on_failure else _undo(created_now, render, neon, github)
        if created_now:                    # a failure before anything was made leaves the record exactly as it was
            _forget(state, undone, kept=keep_on_failure)
            write_state(app_dir, state)
        failure.undone = undone                                      # type: ignore[attr-defined]
        failure.left_behind = [k for k, _ in created_now if k not in [u["kind"] for u in undone if u["ok"]]]   # type: ignore[attr-defined]
        raise


def _https(url: str) -> str:
    return url[:-4] if url.endswith(".git") else url


def _wait_healthy(health: Callable[[str], dict], url: str, *, timeout: float, interval: float, sleep: Callable[[float], None]) -> dict:
    """A free Render service sleeps and takes a minute to wake: keep asking, politely, until it answers or the time is up."""
    waited, report = 0.0, {"ok": False, "detail": "no answer yet"}
    while True:
        report = health(url)
        if report.get("ok") or waited >= timeout:
            return report
        sleep(interval)
        waited += interval


def _undo(created_now: list[tuple[str, dict]], render: cloud.RenderClient, neon: cloud.NeonClient, github: cloud.GitHubClient | None) -> list[dict]:
    """Delete what this run created, last first. A thing that is already gone counts as undone; a thing that cannot be deleted is reported."""
    results = []
    for kind, item in reversed(created_now):
        try:
            if kind == "render":
                render.delete_service(item["serviceId"])
            elif kind == "neon":
                neon.delete_project(item["projectId"])
            elif kind == "github" and github is None:
                results.append({"kind": kind, "ok": False, "reason": "no GitHub token to delete the repository with", "by_hand": item.get("url", "")})
                continue
            elif kind == "github":
                github.delete_repo(item["owner"], item["repo"])
            results.append({"kind": kind, "ok": True})
        except cloud.CloudError as err:
            if err.status == 404:
                results.append({"kind": kind, "ok": True})
            else:
                results.append({"kind": kind, "ok": False, "reason": str(err),
                                "by_hand": item.get("url") or item.get("dashboardUrl") or item.get("projectId", "")})
    return results


def _forget(state: dict, undone: list[dict], *, kept: bool) -> None:
    """After a failed run: drop from the record what was deleted; whatever is left stays recorded, so `destroy` can still find it."""
    for item in undone:
        if item["ok"]:
            state.pop(item["kind"], None)
    if not state.get("github"):
        state.pop("pushedBefore", None)
    state["status"] = "partial" if (kept or any(state.get(k) for k in ("render", "neon", "github"))) else "failed"


# ---- look after it: status, suspend, resume, destroy ------------------------------------------------------------------
def status(app_dir: Path, render: cloud.RenderClient | None, neon: cloud.NeonClient | None) -> dict:
    state = read_state(app_dir)
    if not state:
        return {"deployed": False}
    out: dict[str, Any] = {"deployed": True, "recordedStatus": state.get("status"), "url": (state.get("render") or {}).get("url")}
    if render and (state.get("render") or {}).get("serviceId"):
        try:
            out["render"] = {"suspended": render.get_service(state["render"]["serviceId"]).get("suspended")}
        except cloud.CloudError as err:
            out["render"] = {"gone": err.status == 404, "error": None if err.status == 404 else str(err)}
    if neon and (state.get("neon") or {}).get("projectId"):
        try:
            neon.get_project(state["neon"]["projectId"])
            out["neon"] = {"present": True}
        except cloud.CloudError as err:
            out["neon"] = {"present": False, "error": None if err.status == 404 else str(err)}
    return out


def _service_id(app_dir: Path) -> tuple[dict, str]:
    state = read_state(app_dir)
    service_id = ((state or {}).get("render") or {}).get("serviceId")
    if not service_id:
        raise Refusal("NOT_DEPLOYED", "this app has no cloud deployment recorded (data/host-cloud-state.json)")
    return state, service_id


def suspend(app_dir: Path, render: cloud.RenderClient) -> dict:
    state, service_id = _service_id(app_dir)
    render.suspend_service(service_id)
    write_state(app_dir, {**state, "status": "suspended"})
    return {"status": "suspended", "note": "the database stays; Render stops the app"}


def resume(app_dir: Path, render: cloud.RenderClient) -> dict:
    state, service_id = _service_id(app_dir)
    render.resume_service(service_id)
    write_state(app_dir, {**state, "status": "live"})
    return {"status": "live"}


def destroy_plan(app_dir: Path) -> dict:
    """What a destroy would delete, to show BEFORE asking for the name."""
    state = read_state(app_dir)
    if not state:
        raise Refusal("NOT_DEPLOYED", "this app has no cloud deployment recorded (data/host-cloud-state.json)")
    items = []
    if (state.get("render") or {}).get("serviceId"):
        items.append({"kind": "render", "what": f"the Render service {state['render']['name']}", "undoable": False,
                      "warning": "Render cannot restore a deleted service"})
    if (state.get("neon") or {}).get("projectId"):
        items.append({"kind": "neon", "what": f"the Neon project {state['neon']['name']} with ALL the app's data", "undoable": True,
                      "warning": "Neon keeps a deleted project for 7 days, then it is gone"})
    gh = state.get("github") or {}
    if gh.get("createdByNpdev"):
        items.append({"kind": "github", "what": f"the GitHub repository {gh['owner']}/{gh['repo']}", "undoable": False,
                      "warning": "needs a token with the delete_repo scope; otherwise delete it on github.com"})
    elif gh:
        items.append({"kind": "github-kept", "what": f"the repository {gh.get('url')} is yours and stays", "undoable": True, "keep": True})
    return {"appName": state.get("name"), "items": items}


def destroy(app_dir: Path, typed_name: str, render: cloud.RenderClient, neon: cloud.NeonClient, github: cloud.GitHubClient | None) -> dict:
    """Delete what NPDev created. The person must type the app's name back; a repository NPDev did not create is never deleted."""
    shown = destroy_plan(app_dir)
    state = read_state(app_dir) or {}
    if typed_name.strip() != state.get("name"):
        raise Refusal("NAME_MISMATCH", f"to delete, type the app's name exactly: {state.get('name')}", plan=shown)
    todo = []
    for kind in ("render", "neon", "github"):
        item = state.get(kind)
        if kind == "github" and not (item or {}).get("createdByNpdev"):
            continue
        if item and (item.get("serviceId") or item.get("projectId") or item.get("repo")):
            todo.append((kind, item))
    results = _undo(todo, render, neon, github)
    for result in results:
        if result["ok"]:
            state.pop(result["kind"], None)
    state["status"] = "destroyed" if all(r["ok"] for r in results) else "partial"
    write_state(app_dir, state)
    return {"status": state["status"], "results": results}
