"""Fake Render, Neon and GitHub servers on 127.0.0.1 for the tests of `npdev host deploy --api`. No internet, no account, no money.

Each fake stands on the provider's OWN contract (host_cloud_contract): every request it receives and every response it sends is
checked against the frozen OpenAPI slice, and anything wrong is appended to `fake.violations`. A test that drives the client against a
fake therefore ends with `self.assertEqual(fake.violations, [])`: the client sent only documented requests, and the fake answered
only with documented responses. What the fakes ADD to the contract is behaviour (state, ids, who may do what), kept deliberately
small: the rules the orchestration depends on (name already taken, paid plan refused, project recoverable for 7 days, token scopes,
creation rate limit, a build that fails) and `fail_next` to inject any documented status (429, 500, ...).

`fake.calls` records method, path, query and JSON body of each request, never a header, so a token cannot leak through it.
"""

from __future__ import annotations

import datetime
import itertools
import json
import os
import re
import secrets
import shutil
import stat
import subprocess
import threading
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

from host_cloud_contract import Contract, Operation


class Reply(Exception):
    """A handler refuses with a documented error status."""

    def __init__(self, status: int, message: str, headers: dict[str, str] | None = None) -> None:
        super().__init__(message)
        self.status, self.message, self.headers = status, message, headers or {}


class FakeProvider:
    provider = ""
    log_requests = False

    def __init__(self, token: str = "test-token") -> None:
        self.contract = Contract(self.provider)
        self.token = token
        self.violations: list[str] = []
        self.calls: list[dict] = []
        self._faults: dict[str, list[tuple[int, str, dict[str, str]]]] = {}
        self._lock = threading.RLock()
        self._ids = itertools.count(1)
        self._offset = datetime.timedelta()
        fake = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args: Any) -> None:   # silence
                pass

            def _serve(self) -> None:
                length = int(self.headers.get("Content-Length") or 0)
                body = self.rfile.read(length) if length else b""
                status, payload, headers = fake._handle(self.command, self.path, {k.lower(): v for k, v in self.headers.items()}, body)
                data = b"" if payload is None else json.dumps(payload).encode("utf-8")
                self.send_response(status)
                if data:
                    self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                for key, value in headers.items():
                    self.send_header(key, value)
                self.end_headers()
                if data and status != 204:
                    self.wfile.write(data)

            do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = _serve

        self._server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self._server.daemon_threads = True
        self._thread = threading.Thread(target=self._server.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True)   # a quick shutdown() keeps the suite fast

    # ---- lifecycle --------------------------------------------------------------------------------------------------
    @property
    def base_url(self) -> str:
        return f"http://127.0.0.1:{self._server.server_address[1]}{self.contract.base_path}"

    def start(self) -> "FakeProvider":
        self._thread.start()
        return self

    def stop(self) -> None:
        self._server.shutdown()
        self._server.server_close()
        self._thread.join(timeout=5)

    def __enter__(self) -> "FakeProvider":
        return self.start()

    def __exit__(self, *exc: Any) -> None:
        self.stop()

    # ---- test controls ----------------------------------------------------------------------------------------------
    def fail_next(self, op_id: str, status: int, times: int = 1, message: str = "injected failure", headers: dict[str, str] | None = None) -> None:
        self._faults.setdefault(op_id, []).extend([(status, message, headers or {})] * times)

    def advance(self, **delta: float) -> None:
        """Move this fake's clock forward (days=8 ...)."""
        self._offset += datetime.timedelta(**delta)

    def now(self) -> datetime.datetime:
        return datetime.datetime.now(datetime.timezone.utc) + self._offset

    def iso(self, moment: datetime.datetime | None = None) -> str:
        return (moment or self.now()).strftime("%Y-%m-%dT%H:%M:%SZ")

    def next_id(self, prefix: str) -> str:
        return f"{prefix}{next(self._ids):04d}"

    def op(self, op_id: str) -> Operation:
        return next(o for o in self.contract.operations if o.id == op_id)

    def sample(self, op_id: str, status: int) -> Any:
        return self.contract.sample_response(self.op(op_id), status)

    # ---- request handling -------------------------------------------------------------------------------------------
    def error_body(self, op: Operation, status: int, message: str) -> dict:
        body = self.contract.sample_response(op, status)
        body = body if isinstance(body, dict) else {}
        body["message"] = message
        return body

    def authorized(self, headers: dict[str, str]) -> bool:
        return headers.get("authorization") == f"Bearer {self.token}"

    def _violate(self, text: str) -> None:
        self.violations.append(text)

    def _handle(self, method: str, target: str, headers: dict[str, str], body: bytes) -> tuple[int, Any, dict[str, str]]:
        with self._lock:
            op, params, problems = self.contract.check_request(method, target, headers, body)
            if op is None or problems:
                for problem in problems:
                    self._violate(f"{method} {target}: {problem}")
                return 400 if op else 404, {"message": "; ".join(problems)}, {}
            parsed = urllib.parse.urlparse(target)
            query = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)
            data = json.loads(body) if body else None
            self.calls.append({"op": op.id, "method": method, "path": parsed.path, "query": query, "body": data})
            try:
                if not self.authorized(headers):
                    raise Reply(401, "bad or missing token")
                if self._faults.get(op.id):
                    status, message, extra = self._faults[op.id].pop(0)
                    raise Reply(status, message, extra)
                handler = getattr(self, "op_" + re.sub(r"\W", "_", op.id), None)
                if handler is None:
                    self._violate(f"{op.id}: the fake has no behaviour for this frozen operation")
                    raise Reply(501, f"{op.id} is not implemented by the fake")
                result = handler(params, query, data)
                status, payload = result[0], result[1]
                extra = result[2] if len(result) > 2 else {}
            except Reply as reply:
                status, payload, extra = reply.status, self.error_body(op, reply.status, reply.message), reply.headers
            except Exception as crash:      # a bug in the fake must fail the test with its cause, not drop the connection  # noqa: BLE001
                self._violate(f"{op.id}: the fake itself crashed: {type(crash).__name__}: {crash}")
                return 500, {"message": "the fake crashed"}, {}
            for problem in self.contract.check_response(op, status, payload):
                self._violate(f"{method} {target} -> {status}: {problem}")
            return status, payload, extra


# ======================================================================================================================
class FakeRender(FakeProvider):
    provider = "render"

    def __init__(self, token: str = "test-token", *, creation_limit: int = 20, payment_method: bool = False) -> None:
        super().__init__(token)
        self.owners = [{"id": "tea-fake0001", "name": "Fake workspace", "email": "owner@example.invalid", "type": "user"}]
        self.services: dict[str, dict] = {}
        self.deploys: dict[str, list[dict]] = {}
        self.env_vars: dict[str, dict[str, str]] = {}
        self.deleted_names: list[str] = []
        self.creations = 0
        self.creation_limit = creation_limit
        self.payment_method = payment_method          # without one, any plan but "free" answers 402
        self.deploy_script = ["build_in_progress", "update_in_progress", "live"]
        self.created_plans: list[str] = []

    def _service(self, record: dict) -> dict:
        service = self.sample("retrieve-service", 200)
        details = self.contract.sample({"$ref": "#/components/schemas/webServiceDetails"})
        details.update(record["details"])
        service.update({"id": record["id"], "name": record["name"], "ownerId": record["ownerId"], "type": record["type"],
                        "createdAt": record["createdAt"], "updatedAt": record["createdAt"], "slug": record["name"],
                        "dashboardUrl": f"https://dashboard.render.com/web/{record['id']}", "suspended": record["suspended"],
                        "suspenders": [] if record["suspended"] == "not_suspended" else ["user"], "autoDeploy": "yes",
                        "notifyOnFail": "default", "rootDir": "", "serviceDetails": details})
        return service

    def _get(self, params: dict) -> dict:
        record = self.services.get(params["serviceId"])
        if record is None:
            raise Reply(404, "service not found")
        return record

    def _deploy(self, service_id: str) -> dict:
        deploy = self.sample("retrieve-deploy", 200)
        deploy.update({"id": self.next_id("dep-"), "status": "created", "trigger": "api", "createdAt": self.iso(), "updatedAt": self.iso(),
                       "_step": -1})
        self.deploys.setdefault(service_id, []).append(deploy)
        return deploy

    @staticmethod
    def _public(deploy: dict) -> dict:
        return {k: v for k, v in deploy.items() if not k.startswith("_")}

    def op_list_owners(self, params, query, body):
        return 200, [{"owner": dict(o), "cursor": o["id"]} for o in self.owners]

    def op_list_services(self, params, query, body):
        names = {n for raw in query.get("name", []) for n in raw.split(",")}
        owners = {n for raw in query.get("ownerId", []) for n in raw.split(",")}
        found = [r for r in self.services.values() if (not names or r["name"] in names) and (not owners or r["ownerId"] in owners)]
        return 200, [{"service": self._service(r), "cursor": r["id"]} for r in found]

    def op_create_service(self, params, query, body):
        if body["ownerId"] not in {o["id"] for o in self.owners}:
            raise Reply(404, "owner not found")
        details = dict(body.get("serviceDetails") or {})
        plan = details.get("plan", "starter")        # Render's own default is a PAID plan: the client must always say "free"
        if plan != "free" and not self.payment_method:
            raise Reply(402, "a payment method is required for this plan")
        if not body.get("repo") and not body.get("image"):
            raise Reply(400, "a repo or an image is required")
        if any(r["name"] == body["name"] for r in self.services.values()):
            raise Reply(409, "service name is already in use")
        if self.creations >= self.creation_limit:
            raise Reply(429, "service creation rate limit", {"Retry-After": "0"})
        self.creations += 1
        self.created_plans.append(plan)
        record = {"id": self.next_id("srv-"), "name": body["name"], "ownerId": body["ownerId"], "type": body["type"], "createdAt": self.iso(),
                  "suspended": "not_suspended", "repo": body.get("repo"), "branch": body.get("branch"), "body": body,
                  "details": {"runtime": details.get("runtime", "docker"), "plan": plan, "region": details.get("region", "oregon"),
                              "healthCheckPath": details.get("healthCheckPath", ""), "url": f"https://{body['name']}.onrender.com",
                              "envSpecificDetails": self._env_details(details.get("envSpecificDetails") or {})}}
        self.services[record["id"]] = record
        self.env_vars[record["id"]] = {}
        for item in body.get("envVars") or []:
            self.env_vars[record["id"]][item["key"]] = item["value"] if "value" in item else secrets.token_hex(16)
        deploy = self._deploy(record["id"])
        return 201, {"service": self._service(record), "deployId": deploy["id"]}

    @staticmethod
    def _env_details(given: dict) -> dict:
        return {"dockerCommand": given.get("dockerCommand", ""), "dockerContext": given.get("dockerContext", "."),
                "dockerfilePath": given.get("dockerfilePath", "./Dockerfile")}

    def op_retrieve_service(self, params, query, body):
        return 200, self._service(self._get(params))

    def op_update_service(self, params, query, body):
        record = self._get(params)
        if body.get("name"):
            record["name"] = body["name"]
        return 200, self._service(record)

    def op_delete_service(self, params, query, body):
        record = self._get(params)
        self.deleted_names.append(record["name"])
        del self.services[record["id"]]
        return 204, None

    def op_suspend_service(self, params, query, body):
        record = self._get(params)
        if record["suspended"] == "suspended":
            raise Reply(400, "service is already suspended")
        record["suspended"] = "suspended"
        return 202, None

    def op_resume_service(self, params, query, body):
        record = self._get(params)
        record["suspended"] = "not_suspended"
        return 202, None

    def op_get_env_vars_for_service(self, params, query, body):
        record = self._get(params)
        return 200, [{"envVar": {"key": k, "value": v}, "cursor": k} for k, v in self.env_vars[record["id"]].items()]

    def op_update_env_vars_for_service(self, params, query, body):
        record = self._get(params)
        self.env_vars[record["id"]] = {i["key"]: (i["value"] if "value" in i else secrets.token_hex(16)) for i in body}
        return 200, [{"envVar": {"key": k, "value": v}, "cursor": k} for k, v in self.env_vars[record["id"]].items()]

    def op_list_deploys(self, params, query, body):
        record = self._get(params)
        return 200, [{"deploy": self._public(d), "cursor": d["id"]} for d in reversed(self.deploys.get(record["id"], []))]

    def op_create_deploy(self, params, query, body):
        record = self._get(params)
        return 201, self._public(self._deploy(record["id"]))

    def op_retrieve_deploy(self, params, query, body):
        record = self._get(params)
        deploy = next((d for d in self.deploys.get(record["id"], []) if d["id"] == params["deployId"]), None)
        if deploy is None:
            raise Reply(404, "deploy not found")
        deploy["_step"] = min(deploy["_step"] + 1, len(self.deploy_script) - 1)      # every look moves the build one step on
        deploy["status"] = self.deploy_script[deploy["_step"]]
        deploy["updatedAt"] = self.iso()
        return 200, self._public(deploy)


# ======================================================================================================================
class FakeNeon(FakeProvider):
    provider = "neon"
    RECOVERY_DAYS = 7

    def __init__(self, token: str = "test-token", *, polls_until_finished: int = 2, project_limit: int | None = None) -> None:
        super().__init__(token)
        self.projects: dict[str, dict] = {}
        self.deleted: dict[str, tuple[dict, datetime.datetime]] = {}
        self.operations: dict[str, dict] = {}
        self.polls_until_finished = polls_until_finished
        self.project_limit = project_limit
        self.passwords: dict[str, str] = {}

    def _project(self, record: dict, listed: bool = False) -> dict:
        """The project as GET /projects/{id} shows it, or (listed) as the list shows it: the two are different schemas."""
        if listed:
            items = self.contract._resolve({"$ref": "#/components/schemas/ProjectsResponse"})["properties"]["projects"]["items"]
            project = self.contract.sample(items)
        else:
            project = self.sample("getProject", 200)["project"]
        project.update({"id": record["id"], "name": record["name"], "region_id": record["region_id"], "pg_version": 17,
                        "created_at": record["created_at"], "updated_at": record["created_at"], "owner_id": "fake-owner"})
        return project

    def _operation(self, project_id: str, action: str) -> dict:
        operation = self.sample("getProjectOperation", 200)["operation"]
        operation.update({"id": self._uuid(), "project_id": project_id, "action": action, "status": "running", "created_at": self.iso(),
                          "updated_at": self.iso()})
        self.operations[operation["id"]] = {"operation": operation, "polls": 0}
        return operation

    def _uuid(self) -> str:
        return f"00000000-0000-4000-8000-{next(self._ids):012d}"

    def _live(self, params: dict) -> dict:
        record = self.projects.get(params["project_id"])
        if record is None:
            raise Reply(404, "project not found")
        return record

    def op_listProjects(self, params, query, body):
        search = (query.get("search") or [""])[0]
        found = [self._project(r, listed=True) for r in self.projects.values() if search in r["name"]]
        payload = self.sample("listProjects", 200)
        payload["projects"] = found
        return 200, payload

    def op_createProject(self, params, query, body):
        if self.project_limit is not None and len(self.projects) >= self.project_limit:
            raise Reply(422, "projects limit exceeded")
        given = (body or {}).get("project") or {}
        project_id = self.next_id("fake-project-")
        record = {"id": project_id, "name": given.get("name") or project_id, "region_id": given.get("region_id") or "aws-us-east-2",
                  "created_at": self.iso(), "role": "neondb_owner", "database": "neondb", "host": f"ep-{project_id}.us-east-2.aws.neon.tech"}
        self.projects[project_id] = record
        password = self.passwords[project_id] = secrets.token_hex(12)
        parameters = {"database": record["database"], "password": password, "role": record["role"], "host": record["host"],
                      "pooler_host": record["host"].replace(f"ep-{project_id}", f"ep-{project_id}-pooler")}
        uri = f"postgresql://{record['role']}:{password}@{record['host']}/{record['database']}?sslmode=require"
        payload = self.sample("createProject", 201)
        payload["project"] = self._project(record)
        payload["connection_uris"] = [{"connection_uri": uri, "connection_parameters": parameters}]
        payload["roles"][:] = [dict(payload["roles"][0], name=record["role"], password=password)] if payload["roles"] else [
            {"branch_id": "br-fake", "name": record["role"], "password": password, "created_at": self.iso(), "updated_at": self.iso()}]
        payload["databases"][:] = [dict(payload["databases"][0], name=record["database"], owner_name=record["role"])] if payload["databases"] else [
            {"id": 1, "branch_id": "br-fake", "name": record["database"], "owner_name": record["role"], "created_at": self.iso(), "updated_at": self.iso()}]
        payload["operations"][:] = [self._operation(project_id, "create_timeline"), self._operation(project_id, "start_compute")]
        payload["branch"].update({"id": "br-fake", "project_id": project_id, "name": "main"})
        if payload["endpoints"]:
            payload["endpoints"][0].update({"project_id": project_id, "host": record["host"]})
        return 201, payload

    def op_getProject(self, params, query, body):
        return 200, {"project": self._project(self._live(params))}

    def op_deleteProject(self, params, query, body):
        record = self._live(params)
        self.deleted[record["id"]] = (record, self.now())
        del self.projects[record["id"]]
        return 200, {"project": self._project(record)}

    def op_recoverProject(self, params, query, body):
        found = self.deleted.get(params["project_id"])
        if found is None:
            raise Reply(404, "project not found")
        record, when = found
        if self.now() - when > datetime.timedelta(days=self.RECOVERY_DAYS):
            raise Reply(404, "the recovery window of this project has passed")
        self.projects[record["id"]] = record
        del self.deleted[record["id"]]
        payload = self.sample("recoverProject", 200)
        payload["project"] = self._project(record)
        return 200, payload

    def op_getConnectionURI(self, params, query, body):
        record = self._live(params)
        role, database = query["role_name"][0], query["database_name"][0]
        if role != record["role"] or database != record["database"]:
            raise Reply(404, "role or database not found")
        return 200, {"uri": f"postgresql://{role}:{self.passwords[record['id']]}@{record['host']}/{database}?sslmode=require"}

    def op_getProjectOperation(self, params, query, body):
        found = self.operations.get(params["operation_id"])
        if found is None or found["operation"]["project_id"] != params["project_id"]:
            raise Reply(404, "operation not found")
        found["polls"] += 1
        found["operation"]["status"] = "finished" if found["polls"] >= self.polls_until_finished else "running"
        return 200, {"operation": dict(found["operation"])}


# ======================================================================================================================
class FakeGitHub(FakeProvider):
    provider = "github"

    def __init__(self, token: str = "test-token", *, scopes: tuple[str, ...] = ("public_repo",), login: str = "octo-test",
                 git_root: Path | None = None) -> None:
        super().__init__(token)
        self.scopes = set(scopes)             # a CLASSIC token's scopes: public_repo / repo / delete_repo
        self.login = login
        self.repos: dict[str, dict] = {}
        self.git_root = git_root              # when given, every created repository is a real BARE repository there: `git push` works offline

    def remote_url(self, owner: str, name: str) -> str:
        if self.git_root is not None:
            return str(Path(self.git_root) / owner / f"{name}.git")
        return f"https://github.example.invalid/{owner}/{name}.git"

    def _owner(self) -> dict:
        owner = self.sample("repos/get", 200)["owner"]
        owner.update({"login": self.login, "id": 1, "type": "User"})
        return owner

    def _repo(self, record: dict) -> dict:
        repo = self.sample("repos/get", 200)
        full = f"{record['owner']}/{record['name']}"
        repo.update({"id": record["id"], "name": record["name"], "full_name": full, "private": record["private"], "owner": self._owner(),
                     "html_url": f"https://github.example.invalid/{full}", "clone_url": self.remote_url(record["owner"], record["name"]),
                     "default_branch": "main", "description": record["description"], "created_at": record["created_at"],
                     "updated_at": record["created_at"], "pushed_at": record["created_at"]})
        return repo

    def error_body(self, op: Operation, status: int, message: str) -> dict:
        body = super().error_body(op, status, message)
        if "status" in body:
            body["status"] = str(status)
        return body

    def op_users_get_authenticated(self, params, query, body):
        user = self.sample("users/get-authenticated", 200)
        user.update({"login": self.login, "id": 1, "type": "User"})
        return 200, user

    def op_repos_create_for_authenticated_user(self, params, query, body):
        private = bool(body.get("private"))
        if not ({"repo"} & self.scopes or (not private and "public_repo" in self.scopes)):
            raise Reply(403, "Resource not accessible by this token: the scope repo (private) or public_repo (public) is needed")
        full = f"{self.login}/{body['name']}"
        if full in self.repos:
            return 422, {"message": "Repository creation failed.", "documentation_url": "https://docs.github.com/rest",
                         "errors": [{"resource": "Repository", "code": "custom", "field": "name", "message": "name already exists on this account"}]}
        record = {"id": len(self.repos) + 1, "owner": self.login, "name": body["name"], "private": private,
                  "description": body.get("description") or "", "created_at": self.iso()}
        self.repos[full] = record
        if self.git_root is not None:
            target = Path(self.remote_url(self.login, body["name"]))
            target.parent.mkdir(parents=True, exist_ok=True)
            subprocess.run(["git", "init", "--bare", "-q", str(target)], check=True, capture_output=True)
        return 201, self._repo(record)

    def op_repos_get(self, params, query, body):
        record = self.repos.get(f"{params['owner']}/{params['repo']}")
        if record is None:
            raise Reply(404, "Not Found")
        return 200, self._repo(record)

    def op_repos_delete(self, params, query, body):
        full = f"{params['owner']}/{params['repo']}"
        if full not in self.repos:
            raise Reply(404, "Not Found")
        if "delete_repo" not in self.scopes:
            raise Reply(403, "Must have admin rights to Repository (the token needs the delete_repo scope).")
        del self.repos[full]
        if self.git_root is not None:
            def writable(function, path, _info):       # git objects are read-only files; Windows will not delete them otherwise
                os.chmod(path, stat.S_IWRITE)
                function(path)
            shutil.rmtree(self.remote_url(params["owner"], params["repo"]), onerror=writable)
        return 204, None
