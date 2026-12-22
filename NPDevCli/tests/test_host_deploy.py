"""Tests for `npdev host deploy` (NPDEV_HOST plan, H14).

The refusal matters more than the success path (H14's own note): on an engine/target mismatch,
`deploy` must write NOTHING and exit non-zero, naming the three fix steps. On success, it writes
the manifest and prints exactly the variables `required_env()` returns -- never a hardcoded list.
"""

from __future__ import annotations

import io
import json
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402
import npdev_host  # noqa: E402


def _write_json(path: Path, data: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data), encoding="utf-8")


def _generated_app(tmp: str, *, engine: str) -> Path:
    app_dir = Path(tmp)
    _write_json(app_dir / "_ops" / "resolved-db-plan.json", {
        "appId": "myapp", "engine": engine, "serverPort": 8080,
        "resolvedDatabaseName": "npdev_myapp", "physicalDatabase": True,
    })
    return app_dir


class HostDeployRefusalTest(unittest.TestCase):

    def test_refuses_and_writes_nothing_on_engine_mismatch(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _generated_app(tmp, engine="H2Server")
            npdev_host.write_definition(app_dir, {
                "schemaVersion": "npdev-host-definition.v1", "rung": 3, "target": "render-neon",
                "reachableBy": {"kind": "platform-edge"},
            })

            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "deploy", "--app", str(app_dir), "--json"])

            self.assertEqual(code, 1)
            result = json.loads(buffer.getvalue())
            self.assertFalse(result["ok"])
            self.assertEqual(result["code"], "ENGINE_MISMATCH")
            self.assertIn("database.engine", result["detail"])
            self.assertIn("databaseName", result["detail"])
            self.assertFalse((app_dir / "render.yaml").exists())

    def test_refuses_when_no_target_is_set(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _generated_app(tmp, engine="Postgres")
            npdev_host.write_definition(app_dir, {"schemaVersion": "npdev-host-definition.v1", "rung": 1})

            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "deploy", "--app", str(app_dir)])

            self.assertNotEqual(code, 0)
            self.assertFalse((app_dir / "render.yaml").exists())

    def test_refuses_when_plan_was_never_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _generated_app(tmp, engine="Postgres")
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "deploy", "--app", str(app_dir)])
            self.assertNotEqual(code, 0)


class HostDeploySuccessTest(unittest.TestCase):

    def test_writes_render_yaml_and_lists_exactly_required_env(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _generated_app(tmp, engine="Postgres")
            npdev_host.write_definition(app_dir, {
                "schemaVersion": "npdev-host-definition.v1", "rung": 3, "target": "render-neon",
                "reachableBy": {"kind": "platform-edge"},
            })

            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "deploy", "--app", str(app_dir), "--json"])

            self.assertEqual(code, 0)
            result = json.loads(buffer.getvalue())
            self.assertTrue(result["ok"])
            self.assertTrue(any("render.yaml" in w for w in result["written"]))

            plan = npdev_host.resolve_plan(app_dir, npdev_host.read_definition(app_dir))
            self.assertEqual(set(result["requiredEnv"].keys()), set(plan["requiredEnv"].keys()))

            self.assertTrue((app_dir / "render.yaml").is_file())
            self.assertTrue((app_dir / ".env.render-neon.example").is_file())

    def test_render_yaml_asks_for_the_free_plan_not_the_paid_default(self):
        # H-1: Render's own default plan is `starter` (PAID). A free-tier target must say `free`.
        for target_id, engine in (("render-neon", "Postgres"), ("render-h2", "H2Server")):
            with self.subTest(target=target_id), tempfile.TemporaryDirectory() as tmp:
                app_dir = _generated_app(tmp, engine=engine)
                npdev_host.write_definition(app_dir, {
                    "schemaVersion": "npdev-host-definition.v1", "rung": 3, "target": target_id,
                    "reachableBy": {"kind": "platform-edge"},
                })
                with redirect_stdout(io.StringIO()):
                    self.assertEqual(npdev_cli.main(["host", "deploy", "--app", str(app_dir), "--json"]), 0)
                lines = (app_dir / "render.yaml").read_text(encoding="utf-8").splitlines()
                self.assertIn("    plan: free", lines)
                self.assertNotIn("starter", "\n".join(lines))

    def test_every_manifest_names_the_mfa_key_as_a_blank_secret_and_its_example_says_make_it_once(self):
        # The encryption key of authenticator-app secrets: never baked into a manifest (the person makes it), but
        # present in every one so a host that asks for values asks for it, and the .env example says what it is.
        why = npdev_host.MFA_SECRET_KEY_WHY
        for target_id, engine, manifest in (("render-neon", "Postgres", "render.yaml"),
                                            ("render-h2", "H2Server", "render.yaml"),
                                            ("koyeb-tidb", "MySQL", "koyeb.yaml")):
            with self.subTest(target=target_id), tempfile.TemporaryDirectory() as tmp:
                app_dir = _generated_app(tmp, engine=engine)
                npdev_host.write_definition(app_dir, {
                    "schemaVersion": "npdev-host-definition.v1", "rung": 3, "target": target_id,
                    "reachableBy": {"kind": "platform-edge"},
                })
                buffer = io.StringIO()
                with redirect_stdout(buffer):
                    self.assertEqual(npdev_cli.main(["host", "deploy", "--app", str(app_dir), "--json"]), 0)
                entry = json.loads(buffer.getvalue())["requiredEnv"]["NPDEV_AUTH_MFA_SECRET_KEY"]
                self.assertEqual((entry["source"], entry["value"], entry["why"]), ("you", None, why))

                text = (app_dir / manifest).read_text(encoding="utf-8")
                if manifest == "render.yaml":
                    self.assertIn("        - key: NPDEV_AUTH_MFA_SECRET_KEY\n          sync: false\n", text)  # Render asks
                else:
                    self.assertIn('      - name: NPDEV_AUTH_MFA_SECRET_KEY\n        value: ""\n', text)  # to fill in
                self.assertNotRegex(text, r"[A-Za-z0-9+/]{43}=", "a manifest must never carry a key value")

                lines = (app_dir / f".env.{target_id}.example").read_text(encoding="utf-8").splitlines()
                at = lines.index("NPDEV_AUTH_MFA_SECRET_KEY=")
                self.assertEqual(lines[at - 1], "# " + why)
                self.assertIn("ONCE", lines[at - 1])

    def test_a_plan_nobody_can_reach_gets_no_mfa_line_in_its_manifest_either(self):
        plan = {
            "schemaVersion": "npdev-host-plan.v1", "appId": "myapp", "rung": 3, "target": "render-neon",
            "runsOn": {"kind": "platform", "port": 8080, "portFromEnv": "PORT"},
            "dataLivesOn": {"kind": "managed", "engine": "Postgres", "survivesRestart": True,
                            "survivesThisMachineDying": True},
            "reachableBy": {"kind": "nobody"}, "authMode": "apikey",
        }
        with tempfile.TemporaryDirectory() as tmp:
            npdev_host.write_deployment_manifests(Path(tmp), plan)
            self.assertNotIn("NPDEV_AUTH_MFA_SECRET_KEY", (Path(tmp) / "render.yaml").read_text(encoding="utf-8"))

    def test_render_plan_comes_from_the_targets_json_not_from_a_literal(self):
        target = dict(npdev_host._target_by_id("render-neon"))
        self.assertEqual(target.get("renderPlan"), "free")
        target["renderPlan"] = "standard"
        self.assertIn("    plan: standard", npdev_host._render_yaml("myapp", target, {}).splitlines())
        # A target that says nothing still must not fall to Render's paid default.
        del target["renderPlan"]
        self.assertIn("    plan: free", npdev_host._render_yaml("myapp", target, {}).splitlines())

    def test_the_two_copies_of_the_targets_json_are_identical(self):
        # scripts/policy/hosting-targets.json is what the CLI reads; the generator jar loads its
        # build-time copy from the classpath. Two answers to "what does Render's free plan cost"
        # would be exactly the bug H-1 fixes, so the bytes must match.
        repo = Path(npdev_host._repo_root())
        source = repo / "scripts" / "policy" / "hosting-targets.json"
        mirror = repo / "NPDevGenerator" / "generator" / "src" / "main" / "resources" / "npdev" / "hosting-targets.json"
        self.assertEqual(source.read_bytes(), mirror.read_bytes())

    def test_writes_nothing_extra_for_vps(self):
        with tempfile.TemporaryDirectory() as tmp:
            app_dir = _generated_app(tmp, engine="Postgres")
            npdev_host.write_definition(app_dir, {
                "schemaVersion": "npdev-host-definition.v1", "rung": 4, "target": "vps",
                "reachableBy": {"kind": "domain", "provider": "caddy"},
            })

            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "deploy", "--app", str(app_dir), "--json"])

            self.assertEqual(code, 0)
            result = json.loads(buffer.getvalue())
            self.assertEqual(result["written"], [])


if __name__ == "__main__":
    unittest.main()
