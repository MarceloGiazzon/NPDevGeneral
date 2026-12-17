"""Clients for the three cloud APIs behind `npdev host deploy --api`: Render (web service), Neon (Postgres) and GitHub (the repository).

Plain functions over `urllib`, no third-party package, one `CloudError` for everything that goes wrong. Three rules hold here and are
tested against fake servers that validate every request and response against the providers' own OpenAPI (tests/host_cloud_fakes):

* A token travels in the `Authorization` header and nowhere else. It is never put in a URL, a log line, an exception or a returned
  value: every message that leaves this module passes through `npdev_redact` with the token (and any other secret the caller names)
  as a known value.
* A PAID plan is never created. `render_web_service_body` has no plan argument (it is always "free") and `RenderClient.create_service`
  refuses a body whose plan is anything else, so no caller can spend money by accident.
* A retry never repeats a request that may already have run. A 429 is always safe to retry (the provider refused it); 5xx and a dropped
  connection are retried only for GET, PUT and DELETE, not for the POST/PATCH that create or change something.

The orchestration (`npdev host deploy --api`: which steps, in which order, what is undone on failure) is a separate layer on top.
"""

from __future__ import annotations

import json
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Callable, Iterable

import npdev_redact

DEFAULT_BASES = {
    "render": "https://api.render.com/v1",
    "neon": "https://console.neon.tech/api/v2",
    "github": "https://api.github.com",
}
USER_AGENT = "npdev-host-cloud"
RETRY_ALWAYS = (429,)
RETRY_IDEMPOTENT = (500, 502, 503, 504)
MAX_WAIT_SLEEP = 30.0


class CloudError(Exception):
    """A provider refused, or could not be reached. `status` is the HTTP status, or None when there was no answer."""

    def __init__(self, provider: str, status: int | None, message: str) -> None:
        super().__init__(f"{provider}: {message}" if status is None else f"{provider} {status}: {message}")
        self.provider, self.status, self.message = provider, status, message


def _error_message(parsed: Any, raw: bytes) -> str:
    """The provider's own words for what went wrong: Render {message}, Neon {code, message}, GitHub {message, errors[]}."""
    if isinstance(parsed, dict):
        text = str(parsed.get("message") or parsed.get("error") or "").strip()
        details = parsed.get("errors")
        if isinstance(details, list):
            text += "".join(f" ({d.get('field', '')}: {d.get('message', d.get('code', ''))})" if isinstance(d, dict) else f" ({d})" for d in details)
        if parsed.get("code") and text:
            text = f"{parsed['code']}: {text}"
        if text:
            return text
    return raw[:200].decode("utf-8", "replace").strip() or "no message"


class ApiClient:
    provider = ""

    def __init__(self, token: str, base_url: str | None = None, *, timeout: float = 30.0, retries: int = 3,
                 sleep: Callable[[float], None] = time.sleep, clock: Callable[[], float] = time.monotonic,
                 secrets: Iterable[str] = ()) -> None:
        if not token or not token.strip():
            raise CloudError(self.provider, None, "no API token was given")
        self._token = token.strip()
        self.base_url = (base_url or DEFAULT_BASES[self.provider]).rstrip("/")
        self.timeout, self.retries, self._sleep, self._clock = timeout, retries, sleep, clock
        self._known = tuple([self._token, *secrets])

    def scrub(self, text: str) -> str:
        return npdev_redact.redact_text(text, known=self._known)[0]

    def request(self, method: str, path: str, *, query: dict[str, Any] | None = None, body: Any = None,
                ok: tuple[int, ...] = (200, 201, 202, 204)) -> tuple[int, Any]:
        url = self.base_url + path
        if query:
            url += "?" + urllib.parse.urlencode({k: v for k, v in query.items() if v is not None}, doseq=True)
        data = None if body is None else json.dumps(body).encode("utf-8")
        headers = {"Authorization": f"Bearer {self._token}", "Accept": "application/json", "User-Agent": USER_AGENT}
        if data is not None:
            headers["Content-Type"] = "application/json"
        retryable = RETRY_ALWAYS + (RETRY_IDEMPOTENT if method in ("GET", "PUT", "DELETE") else ())
        for attempt in range(self.retries + 1):
            status, raw, reply_headers = self._once(method, url, data, headers)
            if status is None:                                   # no answer at all
                if attempt < self.retries and method in ("GET", "PUT", "DELETE"):
                    self._sleep(min(2.0 ** attempt, MAX_WAIT_SLEEP))
                    continue
                raise CloudError(self.provider, None, self.scrub(raw.decode("utf-8", "replace")))
            if status in retryable and attempt < self.retries:
                try:
                    wait = float(reply_headers.get("Retry-After", ""))
                except ValueError:
                    wait = 2.0 ** attempt
                self._sleep(min(max(wait, 0.0), MAX_WAIT_SLEEP))
                continue
            break
        parsed: Any = None
        if raw:
            try:
                parsed = json.loads(raw)
            except ValueError:
                parsed = None
        if status not in ok:
            raise CloudError(self.provider, status, self.scrub(_error_message(parsed, raw)))
        return status, parsed

    def _once(self, method: str, url: str, data: bytes | None, headers: dict[str, str]) -> tuple[int | None, bytes, dict[str, str]]:
        req = urllib.request.Request(url, data=data, method=method, headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as response:      # noqa: S310 - https base URL, or the test fake
                return response.status, response.read(), dict(response.headers)
        except urllib.error.HTTPError as err:
            return err.code, err.read(), dict(err.headers)
        except (urllib.error.URLError, OSError, TimeoutError) as err:
            return None, f"cannot reach {urllib.parse.urlparse(url).netloc}: {getattr(err, 'reason', err)}".encode("utf-8"), {}

    def _wait(self, probe: Callable[[], Any], verdict: Callable[[Any], str | None], what: str, *, timeout: float, interval: float) -> Any:
        """Poll `probe` until `verdict` returns "done" (-> the value) or an error text (-> CloudError); give up after `timeout` seconds."""
        started = self._clock()
        while True:
            value = probe()
            result = verdict(value)
            if result == "done":
                return value
            if result:
                raise CloudError(self.provider, None, result)
            if self._clock() - started >= timeout:
                raise CloudError(self.provider, None, f"timed out after {int(timeout)} s waiting for {what}")
            self._sleep(interval)


# ======================================================================================================================
def render_web_service_body(*, name: str, owner_id: str, repo: str, branch: str = "main", dockerfile_path: str = "./Dockerfile.build",
                            docker_context: str = ".", region: str = "oregon", health_check_path: str = "/actuator/health",
                            env_vars: dict[str, str] | None = None, generated_env: Iterable[str] = ()) -> dict:
    """The request that creates the app's web service. There is NO plan parameter: the plan is "free", always."""
    return {
        "type": "web_service", "name": name, "ownerId": owner_id, "repo": repo, "branch": branch, "autoDeployTrigger": "commit",
        "envVars": [{"key": k, "value": v} for k, v in sorted((env_vars or {}).items())] + [{"key": k, "generateValue": True} for k in generated_env],
        "serviceDetails": {"runtime": "docker", "plan": "free", "region": region, "healthCheckPath": health_check_path,
                           "envSpecificDetails": {"dockerfilePath": dockerfile_path, "dockerContext": docker_context}},
    }


class RenderClient(ApiClient):
    provider = "render"
    DEPLOY_FAILED = {"build_failed": "the build failed", "update_failed": "the update failed", "pre_deploy_failed": "the pre-deploy step failed",
                     "canceled": "the deploy was canceled", "deactivated": "the deploy was replaced by another one"}

    def list_owners(self) -> list[dict]:
        return [item["owner"] for item in self.request("GET", "/owners")[1] or []]

    def find_service(self, name: str, owner_id: str | None = None) -> dict | None:
        """The service of that exact name (the idempotence check before creating one)."""
        _, items = self.request("GET", "/services", query={"name": name, "ownerId": owner_id, "limit": 20})
        return next((i["service"] for i in items or [] if i["service"].get("name") == name), None)

    def create_service(self, body: dict) -> tuple[dict, str]:
        plan = (body.get("serviceDetails") or {}).get("plan")
        if plan != "free":
            raise CloudError(self.provider, None, f"refused: this request would create a paid plan ({plan!r}); NPDev only creates the free plan")
        _, reply = self.request("POST", "/services", body=body, ok=(201,))
        return reply["service"], reply.get("deployId", "")

    def get_service(self, service_id: str) -> dict:
        return self.request("GET", f"/services/{urllib.parse.quote(service_id, safe='')}", ok=(200,))[1]

    def delete_service(self, service_id: str) -> None:
        self.request("DELETE", f"/services/{urllib.parse.quote(service_id, safe='')}", ok=(204,))

    def suspend_service(self, service_id: str) -> None:
        self.request("POST", f"/services/{urllib.parse.quote(service_id, safe='')}/suspend", ok=(202,))

    def resume_service(self, service_id: str) -> None:
        self.request("POST", f"/services/{urllib.parse.quote(service_id, safe='')}/resume", ok=(202,))

    def get_deploy(self, service_id: str, deploy_id: str) -> dict:
        return self.request("GET", f"/services/{urllib.parse.quote(service_id, safe='')}/deploys/{urllib.parse.quote(deploy_id, safe='')}", ok=(200,))[1]

    def trigger_deploy(self, service_id: str) -> dict:
        return self.request("POST", f"/services/{urllib.parse.quote(service_id, safe='')}/deploys", body={}, ok=(201,))[1]

    def set_env_vars(self, service_id: str, env_vars: dict[str, str]) -> None:
        self.request("PUT", f"/services/{urllib.parse.quote(service_id, safe='')}/env-vars", ok=(200,),
                     body=[{"key": k, "value": v} for k, v in sorted(env_vars.items())])

    def wait_live(self, service_id: str, deploy_id: str, *, timeout: float = 900.0, interval: float = 10.0) -> dict:
        def verdict(deploy: dict) -> str | None:
            status = deploy.get("status")
            if status == "live":
                return "done"
            return f"{self.DEPLOY_FAILED[status]} (deploy {deploy_id}, status {status})" if status in self.DEPLOY_FAILED else None
        return self._wait(lambda: self.get_deploy(service_id, deploy_id), verdict, "the deploy to go live", timeout=timeout, interval=interval)


# ======================================================================================================================
def jdbc_from_neon(parameters: dict) -> dict[str, str]:
    """What the generated app reads (SPRING_DATASOURCE_*): a JDBC URL on the DIRECT host (not the pooler, whose
    PgBouncer breaks the app's prepared statements), with TLS, plus the user and the password."""
    host = parameters["host"]
    if "-pooler" in host:
        raise CloudError("neon", None, "refused: the host of the database is the pooler; the app needs the direct host")
    return {"SPRING_DATASOURCE_URL": f"jdbc:postgresql://{host}/{parameters['database']}?sslmode=require",
            "SPRING_DATASOURCE_USERNAME": parameters["role"], "SPRING_DATASOURCE_PASSWORD": parameters["password"]}


class NeonClient(ApiClient):
    provider = "neon"
    OPERATION_FAILED = ("failed", "error", "cancelling", "cancelled", "skipped")

    def find_project(self, name: str) -> dict | None:
        _, reply = self.request("GET", "/projects", query={"search": name, "limit": 100}, ok=(200,))
        return next((p for p in reply.get("projects", []) if p.get("name") == name), None)

    def create_project(self, name: str, region_id: str | None = None, pg_version: int = 17) -> dict:
        """Returns {project, parameters, operation_ids}; `parameters` holds the password: callers must not log it."""
        project: dict[str, Any] = {"name": name, "pg_version": pg_version}
        if region_id:
            project["region_id"] = region_id
        _, reply = self.request("POST", "/projects", body={"project": project}, ok=(201,))
        parameters = reply["connection_uris"][0]["connection_parameters"]
        self._known = (*self._known, parameters["password"])        # from now on no message may carry the database password either
        return {"project": reply["project"], "parameters": parameters, "operation_ids": [o["id"] for o in reply.get("operations", [])]}

    def get_project(self, project_id: str) -> dict:
        return self.request("GET", f"/projects/{urllib.parse.quote(project_id, safe='')}", ok=(200,))[1]["project"]

    def connection_parameters(self, project_id: str, *, database: str = "neondb", role: str = "neondb_owner") -> dict[str, str]:
        """The database's host, name, role and password, read back from Neon (it keeps the password), so a run that lost them can go on."""
        _, reply = self.request("GET", f"/projects/{urllib.parse.quote(project_id, safe='')}/connection_uri",
                                query={"database_name": database, "role_name": role, "pooled": "false"}, ok=(200,))
        parsed = urllib.parse.urlparse(reply["uri"])
        password = urllib.parse.unquote(parsed.password or "")
        self._known = (*self._known, password)
        return {"host": parsed.hostname or "", "database": parsed.path.lstrip("/"), "role": urllib.parse.unquote(parsed.username or ""), "password": password}

    def delete_project(self, project_id: str) -> None:
        self.request("DELETE", f"/projects/{urllib.parse.quote(project_id, safe='')}", ok=(200,))

    def recover_project(self, project_id: str) -> dict:
        return self.request("POST", f"/projects/{urllib.parse.quote(project_id, safe='')}/recover", ok=(200,))[1]["project"]

    def get_operation(self, project_id: str, operation_id: str) -> dict:
        return self.request("GET", f"/projects/{urllib.parse.quote(project_id, safe='')}/operations/{urllib.parse.quote(operation_id, safe='')}",
                            ok=(200,))[1]["operation"]

    def wait_operations(self, project_id: str, operation_ids: Iterable[str], *, timeout: float = 300.0, interval: float = 2.0) -> None:
        """The database accepts connections only after the project's operations have finished."""
        for operation_id in operation_ids:
            def verdict(operation: dict) -> str | None:
                status = operation.get("status")
                if status == "finished":
                    return "done"
                return f"operation {operation.get('action', operation_id)} ended as {status}" if status in self.OPERATION_FAILED else None
            self._wait(lambda: self.get_operation(project_id, operation_id), verdict, "the database to be ready", timeout=timeout, interval=interval)


# ======================================================================================================================
class GitHubClient(ApiClient):
    provider = "github"

    def get_user(self) -> dict:
        return self.request("GET", "/user", ok=(200,))[1]

    def create_repo(self, name: str, *, private: bool = True, description: str = "") -> dict:
        return self.request("POST", "/user/repos", body={"name": name, "private": private, "description": description,
                                                         "auto_init": False}, ok=(201,))[1]

    def get_repo(self, owner: str, name: str) -> dict | None:
        try:
            return self.request("GET", f"/repos/{urllib.parse.quote(owner, safe='')}/{urllib.parse.quote(name, safe='')}", ok=(200,))[1]
        except CloudError as err:
            if err.status == 404:
                return None
            raise

    def delete_repo(self, owner: str, name: str) -> None:
        self.request("DELETE", f"/repos/{urllib.parse.quote(owner, safe='')}/{urllib.parse.quote(name, safe='')}", ok=(204,))
