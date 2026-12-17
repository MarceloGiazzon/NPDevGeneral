"""The Render / Neon / GitHub clients of `npdev host deploy --api`, driven against fake servers that validate every request and every
response against the providers' own frozen OpenAPI (host_cloud_fakes). Each test ends by asserting the fake saw no violation, so the
client sent only documented requests. Offline: 127.0.0.1 only, no account, no money."""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import npdev_host_cloud as cloud  # noqa: E402
from host_cloud_fakes import FakeGitHub, FakeNeon, FakeRender  # noqa: E402

TOKEN = "tok_0123456789abcdef"


class FakeBase(unittest.TestCase):
    fake = None

    def setUp(self) -> None:
        self.sleeps: list[float] = []

    def tearDown(self) -> None:
        if self.fake is not None:
            self.fake.stop()
            self.assertEqual(self.fake.violations, [], "the client sent an undocumented request, or the fake answered off-contract")

    def clock(self) -> float:
        return sum(self.sleeps)            # virtual time: it moves only when the client sleeps

    def make(self, client_class, fake):
        self.fake = fake.start()
        return client_class(fake.token, fake.base_url, sleep=self.sleeps.append, clock=self.clock, retries=3, timeout=5)

    def paths(self) -> list[str]:
        return [c["op"] for c in self.fake.calls]


class RenderTests(FakeBase):
    def body(self, **kw):
        return cloud.render_web_service_body(name=kw.pop("name", "my-app"), owner_id="tea-fake0001", repo="https://github.com/me/my-app",
                                             env_vars={"SPRING_PROFILES_ACTIVE": "prod,postgres"}, generated_env=["SESSION_SECRET"], **kw)

    def test_the_whole_life_of_a_service_create_wait_suspend_resume_delete(self) -> None:
        client = self.make(cloud.RenderClient, FakeRender(TOKEN))
        owner = client.list_owners()[0]
        self.assertEqual(owner["id"], "tea-fake0001")
        self.assertIsNone(client.find_service("my-app", owner["id"]))
        service, deploy_id = client.create_service(self.body())
        self.assertEqual((service["name"], service["serviceDetails"]["plan"]), ("my-app", "free"))
        self.assertEqual(client.find_service("my-app", owner["id"])["id"], service["id"], "a second run finds it instead of creating another")
        live = client.wait_live(service["id"], deploy_id, interval=1)
        self.assertEqual(live["status"], "live")
        self.assertEqual(self.sleeps, [1, 1], "created -> build_in_progress -> update_in_progress -> live: two waits")
        client.suspend_service(service["id"])
        self.assertEqual(client.get_service(service["id"])["suspended"], "suspended")
        client.resume_service(service["id"])
        self.assertEqual(client.get_service(service["id"])["suspended"], "not_suspended")
        client.delete_service(service["id"])
        with self.assertRaises(cloud.CloudError) as caught:
            client.get_service(service["id"])
        self.assertEqual(caught.exception.status, 404)
        self.assertEqual(self.fake.deleted_names, ["my-app"])

    def test_the_body_carries_the_docker_build_the_free_plan_and_a_generated_secret(self) -> None:
        client = self.make(cloud.RenderClient, FakeRender(TOKEN))
        service, _ = client.create_service(self.body())
        sent = next(c["body"] for c in self.fake.calls if c["op"] == "create-service")
        self.assertEqual(sent["serviceDetails"]["envSpecificDetails"]["dockerfilePath"], "./Dockerfile.build")
        self.assertEqual(sent["serviceDetails"]["plan"], "free")
        self.assertIn({"key": "SESSION_SECRET", "generateValue": True}, sent["envVars"])
        self.assertEqual(len(self.fake.env_vars[service["id"]]["SESSION_SECRET"]), 32, "Render, not NPDev, invented the secret")

    def test_a_paid_plan_is_refused_before_any_request_leaves(self) -> None:
        client = self.make(cloud.RenderClient, FakeRender(TOKEN))
        paid = self.body()
        paid["serviceDetails"]["plan"] = "starter"
        with self.assertRaises(cloud.CloudError) as caught:
            client.create_service(paid)
        self.assertIn("paid plan", str(caught.exception))
        missing = self.body()
        del missing["serviceDetails"]["plan"]            # Render's own default is a paid plan: no plan = refused too
        with self.assertRaises(cloud.CloudError):
            client.create_service(missing)
        self.assertEqual(self.fake.calls, [])
        self.assertEqual(self.fake.created_plans, [])

    def test_the_fake_itself_refuses_a_paid_plan_without_a_payment_method(self) -> None:
        client = self.make(cloud.RenderClient, FakeRender(TOKEN))
        paid = self.body()
        paid["serviceDetails"]["plan"] = "starter"
        with self.assertRaises(cloud.CloudError) as caught:
            client.request("POST", "/services", body=paid, ok=(201,))     # bypassing the client's own guard on purpose
        self.assertEqual(caught.exception.status, 402)

    def test_a_name_already_taken_and_an_unknown_workspace_are_reported_as_the_provider_says(self) -> None:
        client = self.make(cloud.RenderClient, FakeRender(TOKEN))
        client.create_service(self.body())
        with self.assertRaises(cloud.CloudError) as taken:
            client.create_service(self.body())
        self.assertEqual(taken.exception.status, 409)
        other = self.body(name="other")
        other["ownerId"] = "tea-nobody"
        with self.assertRaises(cloud.CloudError) as nobody:
            client.create_service(other)
        self.assertEqual(nobody.exception.status, 404)

    def test_a_build_that_fails_is_reported_with_its_reason(self) -> None:
        fake = FakeRender(TOKEN)
        fake.deploy_script = ["build_in_progress", "build_failed"]
        client = self.make(cloud.RenderClient, fake)
        service, deploy_id = client.create_service(self.body())
        with self.assertRaises(cloud.CloudError) as caught:
            client.wait_live(service["id"], deploy_id, interval=1)
        self.assertIn("the build failed", str(caught.exception))

    def test_a_deploy_that_never_goes_live_times_out(self) -> None:
        fake = FakeRender(TOKEN)
        fake.deploy_script = ["build_in_progress"]
        client = self.make(cloud.RenderClient, fake)
        service, deploy_id = client.create_service(self.body())
        with self.assertRaises(cloud.CloudError) as caught:
            client.wait_live(service["id"], deploy_id, timeout=30, interval=10)
        self.assertIn("timed out after 30 s", str(caught.exception))
        self.assertEqual(self.sleeps, [10, 10, 10])

    def test_the_creation_rate_limit_is_retried_then_reported(self) -> None:
        fake = FakeRender(TOKEN, creation_limit=1)
        client = self.make(cloud.RenderClient, fake)
        client.create_service(self.body())
        before = len(self.fake.calls)
        with self.assertRaises(cloud.CloudError) as caught:
            client.create_service(self.body(name="second"))
        self.assertEqual(caught.exception.status, 429)
        self.assertEqual(len(self.fake.calls) - before, 4, "one try and three retries, each a refusal that created nothing")
        self.assertEqual(fake.creations, 1)

    def test_a_server_error_is_retried_for_a_read_but_never_for_a_create(self) -> None:
        client = self.make(cloud.RenderClient, FakeRender(TOKEN))
        self.fake.fail_next("list-owners", 503, times=2)
        self.assertEqual(client.list_owners()[0]["id"], "tea-fake0001")
        self.assertEqual(self.sleeps, [1, 2], "exponential back-off, 1 s then 2 s")
        self.fake.fail_next("create-service", 500)
        with self.assertRaises(cloud.CloudError) as caught:
            client.create_service(self.body())
        self.assertEqual(caught.exception.status, 500)
        self.assertEqual(self.paths().count("create-service"), 1, "a create that may have run is not repeated")
        self.assertEqual(self.fake.creations, 0)

    def test_retry_after_is_honoured(self) -> None:
        client = self.make(cloud.RenderClient, FakeRender(TOKEN))
        self.fake.fail_next("list-owners", 429, headers={"Retry-After": "7"})
        client.list_owners()
        self.assertEqual(self.sleeps, [7.0])

    def test_nobody_can_read_the_token_in_an_error_a_log_or_the_recorded_calls(self) -> None:
        client = self.make(cloud.RenderClient, FakeRender(TOKEN))
        self.fake.fail_next("retrieve-service", 403, message=f"echo of your credentials: {TOKEN}")
        with self.assertRaises(cloud.CloudError) as caught:
            client.get_service("srv-1")
        self.assertNotIn(TOKEN, str(caught.exception))
        self.assertNotIn(TOKEN, repr(self.fake.calls))
        wrong = cloud.RenderClient("not-the-token", self.fake.base_url, sleep=self.sleeps.append)
        with self.assertRaises(cloud.CloudError) as denied:
            wrong.list_owners()
        self.assertEqual(denied.exception.status, 401)
        self.assertNotIn("not-the-token", str(denied.exception))

    def test_an_empty_token_is_refused_up_front_and_an_unreachable_host_is_a_clean_error(self) -> None:
        with self.assertRaises(cloud.CloudError):
            cloud.RenderClient("  ")
        dead = cloud.RenderClient(TOKEN, "http://127.0.0.1:9", retries=1, sleep=self.sleeps.append, timeout=2)
        with self.assertRaises(cloud.CloudError) as caught:
            dead.list_owners()
        self.assertIsNone(caught.exception.status)
        self.assertIn("cannot reach 127.0.0.1:9", str(caught.exception))
        self.assertEqual(self.sleeps, [1], "a read is retried once on a dropped connection")

    def test_environment_variables_can_be_replaced(self) -> None:
        client = self.make(cloud.RenderClient, FakeRender(TOKEN))
        service, _ = client.create_service(self.body())
        client.set_env_vars(service["id"], {"A": "1", "B": "2"})
        self.assertEqual(self.fake.env_vars[service["id"]], {"A": "1", "B": "2"})


class NeonTests(FakeBase):
    def test_create_wait_connect_delete_and_recover(self) -> None:
        fake = FakeNeon(TOKEN, polls_until_finished=3)
        client = self.make(cloud.NeonClient, fake)
        self.assertIsNone(client.find_project("my-app-db"))
        created = client.create_project("my-app-db", region_id="aws-us-east-2")
        project_id = created["project"]["id"]
        self.assertEqual(len(created["operation_ids"]), 2)
        client.wait_operations(project_id, created["operation_ids"], interval=2)
        self.assertEqual(self.sleeps, [2, 2, 2, 2], "each of the two operations is polled until its third look")
        self.assertEqual(client.find_project("my-app-db")["id"], project_id)
        env = cloud.jdbc_from_neon(created["parameters"])
        self.assertTrue(env["SPRING_DATASOURCE_URL"].startswith("jdbc:postgresql://ep-"))
        self.assertTrue(env["SPRING_DATASOURCE_URL"].endswith("/neondb?sslmode=require"))
        self.assertNotIn("-pooler", env["SPRING_DATASOURCE_URL"])
        self.assertEqual((env["SPRING_DATASOURCE_USERNAME"], len(env["SPRING_DATASOURCE_PASSWORD"])), ("neondb_owner", 24))
        client.delete_project(project_id)
        with self.assertRaises(cloud.CloudError) as gone:
            client.get_project(project_id)
        self.assertEqual(gone.exception.status, 404)
        self.assertEqual(client.recover_project(project_id)["id"], project_id, "a deleted project comes back within 7 days")
        self.assertEqual(client.get_project(project_id)["name"], "my-app-db")

    def test_recovery_is_refused_after_seven_days(self) -> None:
        fake = FakeNeon(TOKEN)
        client = self.make(cloud.NeonClient, fake)
        project_id = client.create_project("p")["project"]["id"]
        client.delete_project(project_id)
        fake.advance(days=8)
        with self.assertRaises(cloud.CloudError) as caught:
            client.recover_project(project_id)
        self.assertEqual(caught.exception.status, 404)
        self.assertIn("recovery window", str(caught.exception))

    def test_a_failed_operation_and_a_pooler_host_are_refused(self) -> None:
        fake = FakeNeon(TOKEN)
        client = self.make(cloud.NeonClient, fake)
        created = client.create_project("p")
        operation = fake.operations[created["operation_ids"][0]]["operation"]
        fake.polls_until_finished = 10 ** 6
        operation["action"] = "start_compute"
        original = fake.op_getProjectOperation

        def failing(params, query, body):
            result = original(params, query, body)
            result[1]["operation"]["status"] = "failed"
            return result
        fake.op_getProjectOperation = failing
        with self.assertRaises(cloud.CloudError) as caught:
            client.wait_operations(created["project"]["id"], created["operation_ids"])
        self.assertIn("ended as failed", str(caught.exception))
        with self.assertRaises(cloud.CloudError) as pooled:
            cloud.jdbc_from_neon({**created["parameters"], "host": created["parameters"]["pooler_host"]})
        self.assertIn("pooler", str(pooled.exception))

    def test_the_database_password_never_appears_in_an_error(self) -> None:
        fake = FakeNeon(TOKEN)
        client = self.make(cloud.NeonClient, fake)
        created = client.create_project("p")
        password = created["parameters"]["password"]
        fake.fail_next("getProject", 500, times=4, message=f"connection string was postgresql://u:{password}@h/db")
        with self.assertRaises(cloud.CloudError) as caught:
            client.get_project(created["project"]["id"])
        self.assertNotIn(password, str(caught.exception))
        self.assertNotIn(TOKEN, str(caught.exception))

    def test_the_project_limit_of_a_free_account_is_reported(self) -> None:
        client = self.make(cloud.NeonClient, FakeNeon(TOKEN, project_limit=1))
        client.create_project("one")
        with self.assertRaises(cloud.CloudError) as caught:
            client.create_project("two")
        self.assertEqual(caught.exception.status, 422)
        self.assertIn("limit", str(caught.exception))

    def test_the_connection_uri_endpoint_answers_for_the_projects_role_and_database(self) -> None:
        client = self.make(cloud.NeonClient, FakeNeon(TOKEN))
        created = client.create_project("p")
        _, reply = client.request("GET", f"/projects/{created['project']['id']}/connection_uri",
                                  query={"database_name": "neondb", "role_name": "neondb_owner"}, ok=(200,))
        self.assertIn("sslmode=require", reply["uri"])


class GitHubTests(FakeBase):
    def test_create_find_and_delete_a_repository(self) -> None:
        client = self.make(cloud.GitHubClient, FakeGitHub(TOKEN, scopes=("repo", "delete_repo")))
        self.assertEqual(client.get_user()["login"], "octo-test")
        repo = client.create_repo("my-app", private=True, description="generated by NPDev")
        self.assertEqual((repo["full_name"], repo["private"], repo["default_branch"]), ("octo-test/my-app", True, "main"))
        self.assertEqual(repo["clone_url"], "https://github.example.invalid/octo-test/my-app.git")
        self.assertEqual(client.get_repo("octo-test", "my-app")["id"], repo["id"])
        client.delete_repo("octo-test", "my-app")
        self.assertIsNone(client.get_repo("octo-test", "my-app"))

    def test_a_token_without_the_scope_is_told_what_scope_it_lacks(self) -> None:
        client = self.make(cloud.GitHubClient, FakeGitHub(TOKEN, scopes=("public_repo",)))
        client.create_repo("public-one", private=False)
        with self.assertRaises(cloud.CloudError) as private:
            client.create_repo("private-one", private=True)
        self.assertEqual(private.exception.status, 403)
        self.assertIn("scope", str(private.exception))
        with self.assertRaises(cloud.CloudError) as no_delete:
            client.delete_repo("octo-test", "public-one")
        self.assertEqual(no_delete.exception.status, 403)
        self.assertIn("delete_repo", str(no_delete.exception))

    def test_a_name_already_in_use_is_reported_with_the_field(self) -> None:
        client = self.make(cloud.GitHubClient, FakeGitHub(TOKEN, scopes=("repo",)))
        client.create_repo("dup")
        with self.assertRaises(cloud.CloudError) as caught:
            client.create_repo("dup")
        self.assertEqual(caught.exception.status, 422)
        self.assertIn("name: name already exists", str(caught.exception))

    def test_an_unknown_repository_is_none_but_any_other_failure_is_raised(self) -> None:
        client = self.make(cloud.GitHubClient, FakeGitHub(TOKEN))
        self.assertIsNone(client.get_repo("octo-test", "nope"))
        self.fake.fail_next("repos/get", 403, message="rate limit exceeded")
        with self.assertRaises(cloud.CloudError) as caught:
            client.get_repo("octo-test", "nope")
        self.assertEqual(caught.exception.status, 403)


if __name__ == "__main__":
    unittest.main()
