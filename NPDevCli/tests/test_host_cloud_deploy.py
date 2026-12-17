"""The orchestration of `npdev host deploy --api` (npdev_host_cloud_deploy) against the fake Render / Neon / GitHub servers and REAL git
pushing to local bare repositories. Offline. Every test ends by asserting the fakes saw no off-contract request or response."""

from __future__ import annotations

import json
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import npdev_host_cloud as cloud  # noqa: E402
import npdev_host_cloud_deploy as flow  # noqa: E402
from host_cloud_fakes import FakeGitHub, FakeNeon, FakeRender  # noqa: E402

TOKEN = "tok_0123456789abcdef"
GIT = shutil.which("git")


def _rmtree(path: Path) -> None:
    def writable(function, target, _info):
        os.chmod(target, stat.S_IWRITE)
        function(target)
    shutil.rmtree(path, onerror=writable)


def _git(cwd: Path, *args: str) -> str:
    return subprocess.run(["git", "-C", str(cwd), *args], capture_output=True, check=True, text=True).stdout.strip()


@unittest.skipUnless(GIT, "git is needed: the push is real")
class DeployCase(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(_rmtree, self.tmp)
        self.app, self.export = self.tmp / "app", self.tmp / "export"
        self.app.mkdir()
        self.write_export("version one")
        self.sleeps: list[float] = []
        self.render = FakeRender(TOKEN).start()
        self.neon = FakeNeon(TOKEN, polls_until_finished=1).start()
        self.github = FakeGitHub(TOKEN, scopes=("repo", "delete_repo"), git_root=self.tmp / "remotes").start()
        for fake in (self.render, self.neon, self.github):
            self.addCleanup(self.assert_on_contract, fake)
            self.addCleanup(fake.stop)
        kw = {"sleep": self.sleeps.append, "clock": lambda: sum(self.sleeps), "retries": 1, "timeout": 5}
        self.render_client = cloud.RenderClient(TOKEN, self.render.base_url, **kw)
        self.neon_client = cloud.NeonClient(TOKEN, self.neon.base_url, **kw)
        self.github_client = cloud.GitHubClient(TOKEN, self.github.base_url, **kw)
        self.messages: list[str] = []
        self.health_ok = True

    def assert_on_contract(self, fake) -> None:
        self.assertEqual(fake.violations, [], f"{fake.provider}: an off-contract request or response")

    def write_export(self, text: str) -> None:
        self.export.mkdir(exist_ok=True)
        (self.export / "Dockerfile.build").write_text("FROM scratch\n", encoding="utf-8")
        (self.export / ".gitattributes").write_text("npdev-generated/** -text\n", encoding="utf-8")
        (self.export / "src").mkdir(exist_ok=True)
        (self.export / "src" / "Main.java").write_text(f"// {text}\n", encoding="utf-8")

    def bare(self, name: str = "mine") -> Path:
        path = self.tmp / f"{name}.git"
        subprocess.run(["git", "init", "--bare", "-q", str(path)], check=True, capture_output=True)
        return path

    def run_deploy(self, code: flow.CodeSource | None = None, *, github: bool = True, **over):
        args = dict(app_dir=self.app, app_id="My App", export_dir=self.export, code=code or flow.CodeSource("B"),
                    env={"SPRING_PROFILES_ACTIVE": "prod,postgres"}, render=self.render_client, neon=self.neon_client,
                    github=self.github_client if github else None, publisher=flow.GitPublisher(), github_token=TOKEN,
                    health=lambda url: {"ok": self.health_ok, "status": 200 if self.health_ok else 503},
                    progress=self.messages.append, sleep=self.sleeps.append, poll=0, health_timeout=0)
        args.update(over)
        return flow.deploy(**args)

    def state(self) -> dict:
        return json.loads((self.app / "data" / flow.STATE_FILE).read_text(encoding="utf-8"))

    def commits(self, bare: Path) -> int:
        return int(_git(bare, "rev-list", "--count", "main"))


class HappyPathTests(DeployCase):
    def test_path_b_creates_the_repository_the_database_and_the_service_and_goes_live(self) -> None:
        result = self.run_deploy()
        self.assertEqual((result["status"], result["healthy"], result["created"]), ("live", True, ["github", "neon", "render"]))
        self.assertEqual(result["url"], "https://my-app.onrender.com")
        self.assertEqual(self.render.created_plans, ["free"])
        self.assertEqual(len(self.neon.projects), 1)
        repo_path = self.tmp / "remotes" / "octo-test" / "my-app.git"
        self.assertEqual(self.commits(repo_path), 1, "the export really was pushed")
        self.assertIn("Dockerfile.build", _git(repo_path, "ls-tree", "-r", "--name-only", "main"))
        sent = next(c["body"] for c in self.render.calls if c["op"] == "create-service")
        env = {e["key"]: e["value"] for e in sent["envVars"]}
        self.assertTrue(env["SPRING_DATASOURCE_URL"].startswith("jdbc:postgresql://ep-"))
        self.assertTrue(env["SPRING_DATASOURCE_URL"].endswith("?sslmode=require"))
        self.assertEqual(env["SPRING_PROFILES_ACTIVE"], "prod,postgres")
        self.assertEqual(sent["serviceDetails"]["envSpecificDetails"]["dockerfilePath"], "./Dockerfile.build")

    def test_path_a_pushes_to_the_persons_own_repository_and_never_calls_github(self) -> None:
        mine = self.bare()
        result = self.run_deploy(flow.CodeSource("A", repo_url=str(mine)), github=False)
        self.assertEqual((result["status"], result["created"]), ("live", ["neon", "render"]))
        self.assertEqual(self.commits(mine), 1)
        self.assertEqual(self.github.calls, [])
        self.assertFalse(self.state()["github"]["createdByNpdev"])

    def test_the_record_holds_ids_and_addresses_never_a_secret(self) -> None:
        self.run_deploy()
        record = (self.app / "data" / flow.STATE_FILE).read_text(encoding="utf-8")
        password = next(iter(self.neon.passwords.values()))
        self.assertNotIn(password, record)
        self.assertNotIn(TOKEN, record)
        self.assertNotIn(password, " ".join(self.messages))
        state = json.loads(record)
        self.assertEqual((state["schemaVersion"], state["status"], state["name"]), (flow.STATE_SCHEMA, "live", "my-app"))
        self.assertTrue(all(state[k]["createdByNpdev"] for k in ("render", "neon", "github")))

    def test_the_record_is_written_after_every_resource_so_a_crash_leaves_something_to_clean_up(self) -> None:
        seen: list[list[str]] = []
        real = self.neon_client.create_project

        def spy(*a, **kw):
            seen.append(sorted(k for k in self.state() if k in ("github", "neon", "render")))      # before Neon: the repository is already recorded
            return real(*a, **kw)
        self.neon_client.create_project = spy
        self.run_deploy()
        self.assertEqual(seen, [["github"]])

    def test_a_second_run_reuses_everything_and_only_pushes_and_deploys_again(self) -> None:
        self.run_deploy()
        self.write_export("version two")
        result = self.run_deploy()
        self.assertEqual(result["created"], [])
        self.assertEqual((self.render.creations, len(self.neon.projects), len(self.github.repos)), (1, 1, 1))
        self.assertEqual(self.commits(self.tmp / "remotes" / "octo-test" / "my-app.git"), 2, "a new commit on top, no force")
        self.assertEqual([c["op"] for c in self.render.calls].count("create-deploy"), 1)

    def test_a_second_run_works_even_when_the_export_folder_was_regenerated_without_its_git(self) -> None:
        self.run_deploy()
        _rmtree(self.export / ".git")
        self.write_export("version two")
        self.run_deploy()
        bare = self.tmp / "remotes" / "octo-test" / "my-app.git"
        self.assertEqual(self.commits(bare), 2, "history continued from the remote, not replaced")
        self.assertIn("version two", _git(bare, "show", "main:src/Main.java"))

    def test_dry_run_plan_needs_no_network_and_names_the_steps(self) -> None:
        planned = flow.plan(self.app, "My App", flow.CodeSource("B"))
        self.assertEqual([s["step"] for s in planned["steps"]],
                         ["github-create-repo", "git-push", "neon-create-project", "render-create-service", "wait-live"])
        self.assertEqual(planned["steps"][3]["plan"], "free")
        self.assertEqual(self.render.calls + self.neon.calls + self.github.calls, [])
        self.run_deploy()
        again = flow.plan(self.app, "My App", flow.CodeSource("B"))
        self.assertEqual([s["step"] for s in again["steps"]], ["git-push", "render-update", "wait-live"])

    def test_an_app_that_never_answers_is_reported_unhealthy_but_kept(self) -> None:
        self.health_ok = False
        result = self.run_deploy()
        self.assertEqual((result["status"], result["healthy"]), ("unhealthy", False))
        self.assertEqual(self.state()["status"], "unhealthy")
        self.assertEqual(len(self.render.services), 1)


class RefusalTests(DeployCase):
    def refused(self, expected: str, **kw) -> flow.Refusal:
        with self.assertRaises(flow.Refusal) as caught:
            self.run_deploy(**kw)
        self.assertEqual(caught.exception.code, expected)
        return caught.exception

    def nothing_was_created(self) -> None:
        self.assertEqual((self.render.creations, len(self.neon.projects), len(self.github.repos)), (0, 0, 0))
        self.assertFalse((self.app / "data" / flow.STATE_FILE).exists(), "a stop before anything was made leaves no record")

    def test_a_render_service_with_that_name_that_npdev_did_not_make_is_never_touched(self) -> None:
        self.render_client.create_service(cloud.render_web_service_body(name="my-app", owner_id="tea-fake0001", repo="https://github.com/x/y"))
        self.refused("NAME_TAKEN")
        self.assertEqual((len(self.neon.projects), len(self.github.repos)), (0, 0))
        self.assertEqual(self.render.deleted_names, [])

    def test_a_neon_project_or_a_github_repository_with_that_name_is_not_adopted_either(self) -> None:
        self.neon_client.create_project("my-app")
        self.refused("NAME_TAKEN")
        self.assertEqual((self.render.creations, len(self.github.repos)), (0, 0))
        self.github_client.create_repo("my-app")
        self.neon.projects.clear()
        self.refused("NAME_TAKEN")
        self.assertEqual((self.render.creations, len(self.neon.projects)), (0, 0))

    def test_a_repository_that_already_has_someone_elses_code_is_refused_before_anything_else_is_created(self) -> None:
        mine = self.bare()
        other = self.tmp / "other"
        other.mkdir()
        _git(other, "init", "-q")
        (other / "README.md").write_text("somebody's work\n", encoding="utf-8")
        _git(other, "add", "-A")
        _git(other, "-c", "user.name=x", "-c", "user.email=x@x", "commit", "-q", "-m", "mine")
        _git(other, "push", "-q", str(mine), "HEAD:refs/heads/main")
        self.refused("REPO_NOT_EMPTY", code=flow.CodeSource("A", repo_url=str(mine)), github=False)
        self.assertEqual((self.render.creations, len(self.neon.projects)), (0, 0))
        self.assertEqual(self.commits(mine), 1, "their repository is exactly as it was")

    def test_a_repository_address_that_git_cannot_push_to_is_a_clear_refusal(self) -> None:
        self.refused("GIT_FAILED", code=flow.CodeSource("A", repo_url=str(self.tmp / "no-such.git")), github=False)
        self.assertEqual((self.render.creations, len(self.neon.projects)), (0, 0))

    def test_missing_pieces_are_named_not_guessed(self) -> None:
        self.refused("NO_GITHUB_TOKEN", github=False)
        self.refused("NO_REPO_URL", code=flow.CodeSource("A"), github=False)
        self.nothing_was_created()

    def test_more_than_one_workspace_makes_the_person_choose(self) -> None:
        self.render.owners.append({"id": "tea-second", "name": "Second", "email": "b@example.invalid", "type": "team"})
        error = self.refused("NEEDS_OWNER")
        self.assertEqual([w["id"] for w in error.details["workspaces"]], ["tea-fake0001", "tea-second"])
        self.nothing_was_created()
        self.assertEqual(self.run_deploy(owner_id="tea-second")["status"], "live")
        self.assertEqual(self.state()["render"]["ownerId"], "tea-second")
        self.refused("OWNER_NOT_FOUND", owner_id="tea-nobody")

    def test_a_service_deleted_outside_npdev_is_reported_not_recreated_behind_the_persons_back(self) -> None:
        self.run_deploy()
        self.render.services.clear()
        self.refused("SERVICE_GONE")
        self.assertEqual(self.state()["status"], "live", "the record is not rewritten by a refusal")

    def test_an_unreadable_record_is_never_guessed_at(self) -> None:
        path = self.app / "data" / flow.STATE_FILE
        path.parent.mkdir(parents=True)
        path.write_text("{ not json", encoding="utf-8")
        self.refused("STATE_UNREADABLE")
        self.assertEqual(path.read_text(encoding="utf-8"), "{ not json")


class FailureUndoTests(DeployCase):
    def test_a_failed_service_creation_undoes_the_database_and_the_repository_this_run_made(self) -> None:
        self.render.fail_next("create-service", 500)
        with self.assertRaises(cloud.CloudError) as caught:
            self.run_deploy()
        self.assertEqual([(u["kind"], u["ok"]) for u in caught.exception.undone], [("neon", True), ("github", True)], "last made, first undone")
        self.assertEqual((len(self.neon.projects), len(self.github.repos)), (0, 0))
        self.assertEqual(caught.exception.left_behind, [])
        self.assertEqual(self.state()["status"], "failed")
        self.assertNotIn("neon", self.state())

    def test_what_cannot_be_undone_stays_recorded_and_is_named(self) -> None:
        self.github.scopes = {"repo"}                       # no delete_repo
        self.render.fail_next("create-service", 500)
        with self.assertRaises(cloud.CloudError) as caught:
            self.run_deploy()
        self.assertEqual(caught.exception.left_behind, ["github"])
        undone = {u["kind"]: u for u in caught.exception.undone}
        self.assertTrue(undone["neon"]["ok"] and not undone["github"]["ok"])
        self.assertIn("octo-test/my-app", undone["github"]["by_hand"].replace("https://github.example.invalid/", ""))
        self.assertEqual((self.state()["status"], sorted(k for k in self.state() if k in ("github", "neon", "render"))), ("partial", ["github"]))

    def test_a_build_that_fails_undoes_the_service_too(self) -> None:
        self.render.deploy_script = ["build_in_progress", "build_failed"]
        with self.assertRaises(cloud.CloudError) as caught:
            self.run_deploy()
        self.assertIn("the build failed", str(caught.exception))
        self.assertEqual([u["kind"] for u in caught.exception.undone], ["render", "neon", "github"])
        self.assertEqual((len(self.render.services), len(self.neon.projects), len(self.github.repos)), (0, 0, 0))

    def test_keep_on_failure_leaves_everything_for_the_person_to_look_at_and_destroy_cleans_it(self) -> None:
        self.render.deploy_script = ["build_in_progress", "build_failed"]
        with self.assertRaises(cloud.CloudError):
            self.run_deploy(keep_on_failure=True)
        self.assertEqual((len(self.render.services), len(self.neon.projects), len(self.github.repos)), (1, 1, 1))
        self.assertEqual(self.state()["status"], "partial")
        out = flow.destroy(self.app, "my-app", self.render_client, self.neon_client, self.github_client)
        self.assertEqual(out["status"], "destroyed")
        self.assertEqual((len(self.render.services), len(self.neon.projects), len(self.github.repos)), (0, 0, 0))

    def test_a_failed_update_never_deletes_the_existing_deployment(self) -> None:
        self.run_deploy()
        self.render.fail_next("create-deploy", 500)
        with self.assertRaises(cloud.CloudError) as caught:
            self.run_deploy()
        self.assertEqual(caught.exception.undone, [])
        self.assertEqual((len(self.render.services), len(self.neon.projects), len(self.github.repos)), (1, 1, 1))
        self.assertEqual(self.state()["status"], "live")


class LookAfterItTests(DeployCase):
    def test_suspend_resume_and_status(self) -> None:
        self.assertEqual(flow.status(self.app, self.render_client, self.neon_client), {"deployed": False})
        self.run_deploy()
        self.assertEqual(flow.status(self.app, self.render_client, self.neon_client),
                         {"deployed": True, "recordedStatus": "live", "url": "https://my-app.onrender.com",
                          "render": {"suspended": "not_suspended"}, "neon": {"present": True}})
        self.assertEqual(flow.suspend(self.app, self.render_client)["status"], "suspended")
        self.assertEqual(self.state()["status"], "suspended")
        self.assertEqual(flow.status(self.app, self.render_client, self.neon_client)["render"], {"suspended": "suspended"})
        self.assertEqual(flow.resume(self.app, self.render_client)["status"], "live")
        self.assertEqual(next(iter(self.render.services.values()))["suspended"], "not_suspended")

    def test_status_notices_what_was_deleted_outside_npdev(self) -> None:
        self.run_deploy()
        self.render.services.clear()
        self.neon.projects.clear()
        report = flow.status(self.app, self.render_client, self.neon_client)
        self.assertEqual((report["render"], report["neon"]), ({"gone": True, "error": None}, {"present": False, "error": None}))

    def test_nothing_to_suspend_before_a_deploy(self) -> None:
        with self.assertRaises(flow.Refusal) as caught:
            flow.suspend(self.app, self.render_client)
        self.assertEqual(caught.exception.code, "NOT_DEPLOYED")

    def test_destroy_asks_for_the_name_shows_what_goes_and_deletes_only_what_npdev_made(self) -> None:
        mine = self.bare()
        self.run_deploy(flow.CodeSource("A", repo_url=str(mine)), github=False)
        shown = flow.destroy_plan(self.app)
        self.assertEqual([(i["kind"], i["undoable"]) for i in shown["items"]], [("render", False), ("neon", True), ("github-kept", True)])
        self.assertIn("cannot restore", shown["items"][0]["warning"])
        with self.assertRaises(flow.Refusal) as wrong:
            flow.destroy(self.app, "my app", self.render_client, self.neon_client, None)
        self.assertEqual(wrong.exception.code, "NAME_MISMATCH")
        self.assertEqual((len(self.render.services), len(self.neon.projects)), (1, 1), "a wrong name deletes nothing")
        out = flow.destroy(self.app, "my-app", self.render_client, self.neon_client, None)
        self.assertEqual(out["status"], "destroyed")
        self.assertEqual((len(self.render.services), len(self.neon.projects)), (0, 0))
        self.assertTrue(mine.exists(), "the person's own repository is never deleted")
        self.assertEqual(len(self.neon.deleted), 1, "Neon keeps the deleted project for 7 days: recoverable")

    def test_destroy_is_safe_to_repeat_and_tolerates_things_already_gone(self) -> None:
        self.run_deploy()
        self.render.services.clear()
        out = flow.destroy(self.app, "my-app", self.render_client, self.neon_client, self.github_client)
        self.assertEqual(out["status"], "destroyed")
        again = flow.destroy(self.app, "my-app", self.render_client, self.neon_client, self.github_client)
        self.assertEqual((again["status"], again["results"]), ("destroyed", []))

    def test_the_repository_npdev_made_stays_when_there_is_no_token_to_delete_it_and_the_record_says_so(self) -> None:
        self.run_deploy()
        out = flow.destroy(self.app, "my-app", self.render_client, self.neon_client, None)
        self.assertEqual(out["status"], "partial")
        self.assertEqual([(r["kind"], r["ok"]) for r in out["results"]], [("github", False), ("neon", True), ("render", True)])
        self.assertIn("github", self.state())
        self.assertEqual(len(self.github.repos), 1)


class NamesAndRecordTests(unittest.TestCase):
    def test_cloud_name_is_a_safe_lowercase_name(self) -> None:
        self.assertEqual(flow.cloud_name("My App!"), "my-app")
        self.assertEqual(flow.cloud_name("  ..Ünï__x  "), "n-x")
        self.assertEqual(flow.cloud_name("???"), "npdev-app")
        self.assertLessEqual(len(flow.cloud_name("a" * 100)), 40)

    def test_the_record_is_replaced_atomically_with_stable_bytes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            flow.write_state(Path(tmp), {"name": "x", "b": 1, "a": 2})
            raw = (Path(tmp) / "data" / flow.STATE_FILE).read_bytes()
            self.assertNotIn(b"\r", raw)
            self.assertTrue(raw.endswith(b"}\n"))
            self.assertEqual(list(json.loads(raw))[:2], ["a", "b"], "sorted keys: a diff shows only what changed")
            self.assertFalse((Path(tmp) / "data" / (flow.STATE_FILE.rsplit(".", 1)[0] + ".tmp")).exists())


if __name__ == "__main__":
    unittest.main()
