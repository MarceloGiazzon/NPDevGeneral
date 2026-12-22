"""`npdev host deploy --api` as a command (npdev_host_cloud_cli + the parser and dispatch in npdev_cli): tokens only from the environment,
one JSON document on stdout, stable refusal codes, and no secret anywhere it should not be (stdout, stderr, the pushed repository).
Offline: the three providers are fake servers on 127.0.0.1 and the push goes to local bare repositories."""

from __future__ import annotations

import hashlib
import io
import json
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import npdev_cli  # noqa: E402
import npdev_host  # noqa: E402
import npdev_host_cloud_cli as cli  # noqa: E402
import npdev_vps  # noqa: E402
from host_cloud_fakes import FakeGitHub, FakeNeon, FakeRender  # noqa: E402

TOKENS = {"render": "rnd_RENDERTOKEN0123456789", "neon": "neon_NEONTOKEN0123456789", "github": "ghp_GITHUBTOKEN0123456789"}
GIT = shutil.which("git")


def _write(path: Path, text: str = "x\n") -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8", newline="\n")


def _rmtree(path: Path) -> None:
    def writable(function, target, _info):
        os.chmod(target, stat.S_IWRITE)
        function(target)
    shutil.rmtree(path, onerror=writable)


def _generated_app(root: Path, target: str = "render-neon") -> Path:
    app = root / "myapp"
    _write(app / "_ops" / "resolved-db-plan.json", json.dumps({"appId": "myapp", "engine": "Postgres", "serverPort": 8080,
                                                              "resolvedDatabaseName": "npdev_myapp", "physicalDatabase": True}))
    for name in ("build.gradle", "settings.gradle", "gradle.properties", "gradlew", "gradlew.bat", "Dockerfile.build", "Dockerfile"):
        _write(app / name, f"# {name}\n")
    _write(app / "gradle" / "wrapper" / "gradle-wrapper.properties")
    _write(app / "src" / "main" / "java" / "Main.java", "class Main {}\n")
    _write(app / "libs" / "npdev-runtime" / "adapters-0.1.0.jar", "jar\n")
    _write(app / "libs" / "npdev-runtime" / "runtimehost-libs-manifest.json", "{}\n")
    _write(app / "npdev-generated" / "b.json", "{}\n")
    _write(app / "secrets" / "api-key.env", "NPDEV_AUTH_APIKEYS=local-dev-key=dev:developer:admin\n")
    rung = 4 if target == "vps" else 3
    reachable = {"kind": "domain", "provider": "caddy"} if target == "vps" else {"kind": "platform-edge"}
    npdev_host.write_definition(app, {"schemaVersion": "npdev-host-definition.v1", "rung": rung, "target": target, "reachableBy": reachable})
    return app


@unittest.skipUnless(GIT, "git is needed: the push is real")
class CliCase(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(_rmtree, self.tmp)
        self.app = _generated_app(self.tmp)
        self.render = FakeRender(TOKENS["render"]).start()
        self.neon = FakeNeon(TOKENS["neon"], polls_until_finished=1).start()
        self.github = FakeGitHub(TOKENS["github"], scopes=("repo", "delete_repo"), git_root=self.tmp / "remotes").start()
        for fake in (self.render, self.neon, self.github):
            self.addCleanup(self.assert_on_contract, fake)
            self.addCleanup(fake.stop)
        self.env = {"NPDEV_RENDER_API_KEY": TOKENS["render"], "NPDEV_NEON_API_KEY": TOKENS["neon"], "NPDEV_GITHUB_TOKEN": TOKENS["github"],
                    "NPDEV_RENDER_API_URL": self.render.base_url, "NPDEV_NEON_API_URL": self.neon.base_url, "NPDEV_GITHUB_API_URL": self.github.base_url}

    def assert_on_contract(self, fake) -> None:
        self.assertEqual(fake.violations, [], f"{fake.provider}: off-contract")

    def parse(self, *argv: str):
        return npdev_cli.build_parser().parse_args(["host", "deploy", "--app", str(self.app), "--api", *argv])

    def api(self, *argv: str, env: dict | None = None, health_ok: bool = True) -> tuple[int, str, str]:
        """run_api with the health probe stubbed (the app's real address does not exist) and no waiting between polls."""
        out, err = io.StringIO(), io.StringIO()
        with mock.patch.dict(os.environ, self.env if env is None else env, clear=False), redirect_stdout(out), redirect_stderr(err):
            code = cli.run_api(self.parse(*argv), self.app, health=lambda url: {"ok": health_ok, "status": 200 if health_ok else 503},
                               remote_checks=lambda url: [{"id": "remote-tls", "status": "ok"}, {"id": "x", "status": "warn"}],
                               timing={"poll": 0, "health_timeout": 0})
        return code, out.getvalue(), err.getvalue()

    def main(self, *argv: str, env: dict | None = None) -> tuple[int, str, str]:
        out, err = io.StringIO(), io.StringIO()
        clean = {k: v for k, v in os.environ.items() if not k.startswith("NPDEV_") or k in ("NPDEV_BUILD_ROOT",)}
        with mock.patch.dict(os.environ, {**clean, **(env or {})}, clear=True), redirect_stdout(out), redirect_stderr(err):
            code = npdev_cli.main(["host", "deploy", "--app", str(self.app), "--api", *argv])
        return code, out.getvalue(), err.getvalue()


class ThroughTheRealParserTests(CliCase):
    def test_dry_run_prints_the_plan_contacts_nobody_and_writes_nothing(self) -> None:
        code, out, err = self.main("--dry-run", "--json", "--repo", "https://github.com/me/empty.git")
        doc = json.loads(out)
        self.assertEqual((code, doc["ok"], doc["dryRun"], doc["codePath"], doc["name"]), (0, True, True, "A", "myapp"))
        self.assertEqual([s["step"] for s in doc["steps"]], ["git-push", "neon-create-project", "render-create-service", "wait-live"])
        self.assertIn("NPDEV_AUTH_APIKEYS", doc["env"])
        self.assertIn("NPDEV_AUTH_MFA_SECRET_KEY", doc["env"])
        self.assertEqual(err, "")
        self.assertFalse((self.app / "data").exists())
        self.assertFalse((self.app / "secrets" / cli.KEYS_FILE).exists())
        self.assertFalse((self.tmp / "myapp-deploy").exists())

    def test_a_missing_key_is_a_stable_json_refusal_naming_the_variable(self) -> None:
        code, out, _ = self.main("--json", "--repo", "https://github.com/me/empty.git")
        doc = json.loads(out)
        self.assertEqual((code, doc["ok"], doc["error"]["code"]), (1, False, "NO_TOKEN"))
        self.assertEqual(doc["error"]["details"]["env"], "NPDEV_RENDER_API_KEY")
        self.assertTrue(doc["error"]["fix"])
        self.assertFalse((self.tmp / "myapp-deploy").exists(), "refused before exporting anything")

    def test_a_text_refusal_goes_to_stderr_with_its_fix_and_stdout_stays_empty(self) -> None:
        code, out, err = self.main("--repo", "https://github.com/me/empty.git")
        self.assertEqual((code, out), (1, ""))
        self.assertIn("npdev: no Render API key", err)
        self.assertIn("create an API key", err)

    def test_only_the_render_neon_target_is_published_by_api(self) -> None:
        self.app = _generated_app(self.tmp / "other", target="vps")
        code, out, _ = self.main("--json", "--repo", "https://x/y.git", env=self.env)
        self.assertEqual((code, json.loads(out)["error"]["code"]), (1, "TARGET_NOT_SUPPORTED"))

    def test_status_before_a_deploy_is_a_plain_answer_and_the_other_actions_refuse(self) -> None:
        code, out, _ = self.main("--action", "status", "--json")
        self.assertEqual((code, json.loads(out)["deployed"]), (0, False))
        code, out, _ = self.main("--action", "suspend", "--json")
        self.assertEqual((code, json.loads(out)["error"]["code"]), (1, "NOT_DEPLOYED"))

    def test_a_repository_address_that_looks_like_an_option_is_refused(self) -> None:
        for bad in ("--upload-pack=evil", "-x", "has space", "a\nb"):
            code, out, _ = self.main("--json", f"--repo={bad}", env=self.env)      # argparse itself already refuses `--repo -x`; this is the second wall
            self.assertEqual((code, json.loads(out)["error"]["code"]), (1, "BAD_REPO_URL"), bad)

    def test_an_api_address_that_would_send_the_key_in_clear_elsewhere_is_refused(self) -> None:
        code, out, _ = self.main("--json", "--repo", "https://x/y.git", env={**self.env, "NPDEV_RENDER_API_URL": "http://api.example.com/v1"})
        self.assertEqual((code, json.loads(out)["error"]["code"]), (1, "BAD_API_URL"))

    def test_the_old_ssh_and_manifest_forms_of_host_deploy_still_parse(self) -> None:
        parsed = npdev_cli.build_parser().parse_args(["host", "deploy", "--app", "x", "--ssh", "me@host", "--dry-run"])
        self.assertEqual((parsed.api, parsed.ssh, parsed.dry_run, parsed.action), (False, "me@host", True, "deploy"))


class PublishTests(CliCase):
    def test_path_b_publishes_and_the_output_carries_no_secret(self) -> None:
        code, out, err = self.api("--json")
        doc = json.loads(out)
        self.assertEqual((code, doc["ok"], doc["status"], doc["healthy"], doc["url"]), (0, True, "live", True, "https://myapp.onrender.com"))
        self.assertEqual(doc["created"], ["github", "neon", "render"])
        self.assertEqual(doc["checks"]["counts"], {"ok": 1, "warn": 1})
        keys = (self.app / "secrets" / cli.KEYS_FILE).read_text(encoding="utf-8")
        self.assertEqual(doc["keysFile"], str(self.app / "secrets" / cli.KEYS_FILE))
        values = [line.partition("=")[2] for line in keys.splitlines()]
        password = next(iter(self.neon.passwords.values()))
        for secret in (*TOKENS.values(), *values, password):
            self.assertNotIn(secret, out)
            self.assertNotIn(secret, err)
        self.assertIn("exported", err, "progress goes to stderr, so stdout stays ONE json document")

    def test_the_service_gets_the_login_keys_and_the_database_and_the_secrets_never_reach_the_repository(self) -> None:
        self.api("--json")
        keys = dict(line.partition("=")[::2] for line in (self.app / "secrets" / cli.KEYS_FILE).read_text(encoding="utf-8").splitlines())
        sent = next(c["body"] for c in self.render.calls if c["op"] == "create-service")
        env = {e["key"]: e["value"] for e in sent["envVars"]}
        self.assertEqual(env["NPDEV_AUTH_APIKEYS"], f"{keys['NPDEV_CLOUD_LOGIN_KEY']}=dev:developer:admin")
        self.assertEqual(env["NPDEV_SUPERUSER_BOOTSTRAPKEYHASH"], hashlib.sha256(keys["NPDEV_CLOUD_SUPERUSER_KEY"].encode()).hexdigest())
        self.assertTrue(env["SPRING_DATASOURCE_URL"].startswith("jdbc:postgresql://"))
        self.assertEqual({"SPRING_PROFILES_ACTIVE", "NPDEV_RUNTIME_MODE", "NPDEV_STORAGE_MODE"} - set(env), set())
        pushed = subprocess.run(["git", "-C", str(self.tmp / "remotes" / "octo-test" / "myapp.git"), "ls-tree", "-r", "--name-only", "main"],
                                capture_output=True, text=True, check=True).stdout
        self.assertIn("Dockerfile.build", pushed)
        self.assertNotIn("secrets", pushed)
        self.assertNotIn(cli.KEYS_FILE, pushed)
        self.assertNotIn("host-cloud-state", pushed)

    def test_the_cloud_login_survives_a_destroy_and_a_new_deploy(self) -> None:
        self.api("--json")
        first = cli.cloud_keys(self.app)
        code, out, _ = self.api("--json", "--action", "destroy", "--confirm-name", "myapp")
        self.assertEqual((code, json.loads(out)["status"]), (0, "destroyed"))
        self.assertEqual(cli.cloud_keys(self.app)["login"], first["login"])
        self.assertEqual(cli.cloud_keys(self.app)["mfa"], first["mfa"], "the MFA key is as stable as the login")

    def test_the_service_gets_an_mfa_key_made_once_kept_on_redeploys_and_never_printed(self) -> None:
        code, out1, err1 = self.api("--json")
        self.assertEqual(code, 0, err1)
        keys_path = self.app / "secrets" / cli.KEYS_FILE
        stored = dict(line.partition("=")[::2] for line in keys_path.read_text(encoding="utf-8").splitlines())
        mfa = stored[cli.MFA_KEY_NAME]
        self.assertTrue(npdev_vps.is_mfa_secret_key(mfa), "base64 of exactly 32 bytes, what MfaConfig accepts")
        sent = next(c["body"] for c in self.render.calls if c["op"] == "create-service")
        self.assertEqual({e["key"]: e["value"] for e in sent["envVars"]}["NPDEV_AUTH_MFA_SECRET_KEY"], mfa)
        service_id = next(iter(self.render.services))
        self.assertEqual(self.render.env_vars[service_id]["NPDEV_AUTH_MFA_SECRET_KEY"], mfa)

        code, out2, err2 = self.api("--json")                  # a redeploy: updates in place, sends no variables, keeps the key
        self.assertEqual(code, 0, err2)
        self.assertEqual(self.render.creations, 1)
        self.assertEqual([c for c in self.render.calls if c["op"] == "update-env-vars-for-service"], [])
        self.assertEqual(self.render.env_vars[service_id]["NPDEV_AUTH_MFA_SECRET_KEY"], mfa)
        self.assertEqual(cli.cloud_keys(self.app)["mfa"], mfa)

        state_text = (self.app / "data" / "host-cloud-state.json").read_text(encoding="utf-8")
        self.assertIn("NPDEV_AUTH_MFA_SECRET_KEY", json.loads(state_text)["render"]["envKeys"], "the record keeps names, not values")
        for text in (out1, err1, out2, err2, state_text):
            self.assertNotIn(mfa, text)
        self.assertNotIn(mfa, subprocess.run(["git", "-C", str(self.tmp / "remotes" / "octo-test" / "myapp.git"), "log", "-p", "--all"],
                                             capture_output=True, text=True, check=True).stdout, "the key never reaches the repository")
        self.assertIn(cli.MFA_KEY_NAME, json.loads(out1)["mfaKeyHint"])
        self.assertIn("keep it", json.loads(out1)["mfaKeyHint"])

    def test_a_service_made_before_the_key_existed_is_told_so_and_is_not_touched(self) -> None:
        self.api("--json")
        state_file = self.app / "data" / "host-cloud-state.json"
        state = json.loads(state_file.read_text(encoding="utf-8"))
        state["render"]["envKeys"] = [k for k in state["render"]["envKeys"] if k != "NPDEV_AUTH_MFA_SECRET_KEY"]
        state_file.write_text(json.dumps(state), encoding="utf-8")
        service_id = next(iter(self.render.services))
        self.render.env_vars[service_id].pop("NPDEV_AUTH_MFA_SECRET_KEY")        # what a service of the older version looks like
        _, out, _ = self.api("--json")
        hint = json.loads(out)["mfaKeyHint"]
        self.assertIn("was made before", hint)
        self.assertIn("NPDEV_AUTH_MFA_SECRET_KEY", hint)
        self.assertNotIn("NPDEV_AUTH_MFA_SECRET_KEY", self.render.env_vars[service_id], "an update never rewrites the service's variables")

    def test_path_a_uses_the_repository_the_person_gave_and_needs_no_github_key(self) -> None:
        mine = self.tmp / "mine.git"
        subprocess.run(["git", "init", "--bare", "-q", str(mine)], check=True, capture_output=True)
        env = {k: v for k, v in self.env.items() if k != "NPDEV_GITHUB_TOKEN"}
        code, out, _ = self.api("--json", "--repo", str(mine), env=env)
        doc = json.loads(out)
        self.assertEqual((code, doc["created"]), (0, ["neon", "render"]))
        self.assertEqual(self.github.calls, [])
        self.assertTrue(subprocess.run(["git", "-C", str(mine), "rev-parse", "main"], capture_output=True).returncode == 0)

    def test_without_a_repository_and_without_a_github_key_it_says_what_is_missing(self) -> None:
        env = {k: v for k, v in self.env.items() if k != "NPDEV_GITHUB_TOKEN"}
        code, out, _ = self.api("--json", env=env)
        self.assertEqual((code, json.loads(out)["error"]["code"]), (1, "NEEDS_CODE_PATH"))

    def test_a_provider_failure_is_one_json_error_with_what_was_undone_and_no_token(self) -> None:
        self.render.fail_next("create-service", 500, message=f"boom {TOKENS['render']}")
        code, out, err = self.api("--json")
        doc = json.loads(out)
        self.assertEqual((code, doc["ok"], doc["error"]["code"]), (1, False, "PROVIDER_ERROR"))
        self.assertEqual((doc["error"]["details"]["provider"], doc["error"]["details"]["status"]), ("render", 500))
        self.assertEqual([(u["kind"], u["ok"]) for u in doc["error"]["details"]["undone"]], [("neon", True), ("github", True)])
        self.assertNotIn(TOKENS["render"], out + err)
        self.assertEqual((len(self.neon.projects), len(self.github.repos)), (0, 0))

    def test_the_second_run_updates_in_place(self) -> None:
        self.api("--json")
        code, out, _ = self.api("--json")
        self.assertEqual((code, json.loads(out)["created"]), (0, []))
        self.assertEqual(self.render.creations, 1)


class CloudKeysFileTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(_rmtree, self.tmp)
        self.path = self.tmp / "secrets" / cli.KEYS_FILE

    def test_a_file_from_before_the_mfa_key_keeps_its_login_keys_and_only_gains_the_mfa_key(self) -> None:
        _write(self.path, "NPDEV_CLOUD_LOGIN_KEY=loginloginlogin\nNPDEV_CLOUD_SUPERUSER_KEY=superusersuperuser\n")
        keys = cli.cloud_keys(self.tmp)
        self.assertEqual((keys["login"], keys["superuser"]), ("loginloginlogin", "superusersuperuser"))
        self.assertTrue(npdev_vps.is_mfa_secret_key(keys["mfa"]))
        again = cli.cloud_keys(self.tmp)
        self.assertEqual((again["login"], again["superuser"], again["mfa"]), (keys["login"], keys["superuser"], keys["mfa"]))
        self.assertIn(f"{cli.MFA_KEY_NAME}={keys['mfa']}\n", self.path.read_text(encoding="utf-8"))

    def test_an_existing_mfa_key_is_never_replaced_but_one_the_app_could_not_boot_with_is(self) -> None:
        good = npdev_vps.fresh_mfa_secret_key()
        _write(self.path, f"NPDEV_CLOUD_LOGIN_KEY=a\nNPDEV_CLOUD_SUPERUSER_KEY=b\n{cli.MFA_KEY_NAME}={good}\n")
        self.assertEqual(cli.cloud_keys(self.tmp)["mfa"], good)
        _write(self.path, f"NPDEV_CLOUD_LOGIN_KEY=a\nNPDEV_CLOUD_SUPERUSER_KEY=b\n{cli.MFA_KEY_NAME}=not-a-key\n")
        replaced = cli.cloud_keys(self.tmp)
        self.assertNotEqual(replaced["mfa"], "not-a-key")
        self.assertTrue(npdev_vps.is_mfa_secret_key(replaced["mfa"]))
        self.assertEqual((replaced["login"], replaced["superuser"]), ("a", "b"))

    def test_losing_the_login_keys_does_not_change_a_good_mfa_key(self) -> None:
        good = npdev_vps.fresh_mfa_secret_key()
        _write(self.path, f"{cli.MFA_KEY_NAME}={good}\n")
        keys = cli.cloud_keys(self.tmp)
        self.assertEqual(keys["mfa"], good)
        self.assertTrue(keys["login"] and keys["superuser"])

    def test_app_env_carries_the_mfa_key_under_the_name_the_runtime_reads(self) -> None:
        keys = cli.cloud_keys(self.tmp)
        env = cli.app_env(self.tmp, {"requiredEnv": {}}, keys)
        self.assertEqual(env["NPDEV_AUTH_MFA_SECRET_KEY"], keys["mfa"])


class LookAfterItTests(CliCase):
    def test_status_suspend_resume_through_the_command(self) -> None:
        self.api("--json")
        _, out, _ = self.api("--json", "--action", "status")
        self.assertEqual(json.loads(out)["render"], {"suspended": "not_suspended"})
        _, out, _ = self.api("--json", "--action", "suspend")
        self.assertEqual(json.loads(out)["status"], "suspended")
        _, out, _ = self.api("--json", "--action", "resume")
        self.assertEqual(json.loads(out)["status"], "live")

    def test_destroy_without_the_name_shows_what_would_go_and_deletes_nothing(self) -> None:
        self.api("--json")
        code, out, _ = self.api("--json", "--action", "destroy")
        doc = json.loads(out)
        self.assertEqual((code, doc["error"]["code"]), (1, "NAME_MISMATCH"))
        self.assertEqual([i["kind"] for i in doc["error"]["details"]["plan"]["items"]], ["render", "neon", "github"])
        self.assertEqual((len(self.render.services), len(self.neon.projects), len(self.github.repos)), (1, 1, 1))
        code, out, _ = self.api("--json", "--action", "destroy", "--confirm-name", "wrong")
        self.assertEqual((code, json.loads(out)["error"]["code"]), (1, "NAME_MISMATCH"))
        self.assertEqual(len(self.render.services), 1)

    def test_destroy_with_the_name_deletes_all_three(self) -> None:
        self.api("--json")
        code, out, _ = self.api("--json", "--action", "destroy", "--confirm-name", "myapp")
        self.assertEqual((code, json.loads(out)["status"]), (0, "destroyed"))
        self.assertEqual((len(self.render.services), len(self.neon.projects), len(self.github.repos)), (0, 0, 0))


if __name__ == "__main__":
    unittest.main()
