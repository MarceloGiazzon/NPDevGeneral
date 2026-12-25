"""Tests for npdev_host.py's plan model (NPDEV_HOST plan, H3/H4).

Pins the properties the plan calls out as load-bearing for everything downstream: a
host.definition.json round-trip, resolving the full host plan from a fixture
resolved-db-plan.json (never guessing the engine or port when one is missing), required_env's
exact shape for a managed Postgres target, and that every write lands as LF bytes with no CRLF
(pathlib.write_text has corrupted generated artifacts in this repo before -- LANDMINES #3).
"""

from __future__ import annotations

import io
import json
import sys
import unittest
from contextlib import redirect_stdout
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402
import npdev_host  # noqa: E402


def _write_json(path: Path, data: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data), encoding="utf-8")


def _minimal_resolved_db_plan(**overrides) -> dict:
    base = {
        "appId": "myapp",
        "engine": "H2Server",
        "serverPort": 8100,
        "resolvedDatabaseName": "npdev_myapp",
        "physicalDatabase": True,
        "defaultSpringProfiles": None,
    }
    base.update(overrides)
    return base


class DefinitionRoundTripTest(unittest.TestCase):

    def test_write_then_read_returns_the_same_definition(self):
        with self._temp_app_dir() as app_dir:
            definition = {
                "schemaVersion": "npdev-host-definition.v1",
                "rung": 1,
                "target": None,
                "reachableBy": {"kind": "tunnel", "provider": "cloudflared", "through": "shared-ingress"},
                "acknowledged": ["data-disappears-on-restart"],
            }
            written_path = npdev_host.write_definition(app_dir, definition)

            self.assertTrue(written_path.is_file())
            self.assertEqual(npdev_host.read_definition(app_dir), definition)

    def test_definition_lives_beside_db_definition_in_the_definition_dir(self):
        with self._temp_app_dir() as app_dir:
            definition_dir = app_dir / "definition"
            npdev_host.write_definition(app_dir, {"schemaVersion": "npdev-host-definition.v1", "rung": 0})
            self.assertTrue((definition_dir / npdev_host.HOST_DEFINITION_FILENAME).is_file())

    def test_a_generated_app_uses_the_definition_it_was_built_from(self):
        # Hosting proof 2026-12-14: `--app <build>\App` wrote host.definition.json INTO App, but the generator reads
        # it from the definition the build staged from. The build report beside App names that folder.
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / "AppGen" / "apps" / "myapp"
            _write_json(source / "definition" / "model.json", {"model": "myapp"})
            build = root / "Build" / "generated-finalapps" / "myapp"
            app_dir = build / "App"
            _write_json(app_dir / "_ops" / "resolved-db-plan.json", _minimal_resolved_db_plan())
            _write_json(build / "build-app-report.json",
                        {"appFolder": str(source), "generatedAppRoot": str(app_dir)})
            definition = {"schemaVersion": "npdev-host-definition.v1", "rung": 0}

            written = npdev_host.write_definition(app_dir, definition)

            self.assertEqual(written, source / "definition" / npdev_host.HOST_DEFINITION_FILENAME)
            self.assertFalse((app_dir / npdev_host.HOST_DEFINITION_FILENAME).exists(), "nothing lands inside App")
            self.assertEqual(npdev_host.read_definition(app_dir), definition)
            # the AppGen folder itself keeps working
            self.assertEqual(npdev_host.read_definition(source), definition)

    def test_a_build_report_that_does_not_describe_this_app_changes_nothing(self):
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / "src-app"
            _write_json(source / "definition" / "model.json", {"model": "x"})
            build = root / "build"
            app_dir = build / "App"
            app_dir.mkdir(parents=True)
            cases = {
                "report names another generated app": {"appFolder": str(source), "generatedAppRoot": str(build / "Other")},
                "source folder is gone": {"appFolder": str(root / "gone"), "generatedAppRoot": str(app_dir)},
                "report lacks the source": {"generatedAppRoot": str(app_dir)},
            }
            for label, report in cases.items():
                with self.subTest(label):
                    _write_json(build / "build-app-report.json", report)
                    self.assertEqual(npdev_host.definition_path(app_dir), app_dir)
            (build / "build-app-report.json").write_text("not json", encoding="utf-8")
            self.assertEqual(npdev_host.definition_path(app_dir), app_dir)
            (build / "build-app-report.json").unlink()
            self.assertEqual(npdev_host.definition_path(app_dir), app_dir)

    def test_read_definition_is_none_when_absent(self):
        with self._temp_app_dir() as app_dir:
            self.assertIsNone(npdev_host.read_definition(app_dir))

    def test_write_definition_rejects_a_definition_that_fails_its_schema(self):
        with self._temp_app_dir() as app_dir:
            with self.assertRaises(ValueError):
                npdev_host.write_definition(app_dir, {"schemaVersion": "npdev-host-definition.v1", "rung": 99})

    def _temp_app_dir(self):
        import tempfile

        class _Ctx:
            def __enter__(self_inner):
                self_inner._tmp = tempfile.TemporaryDirectory()
                app_dir = Path(self_inner._tmp.name)
                # _detect_definition_dir only nests into definition/ when it holds model.json
                # (matching real AppGen apps) -- db.definition.json alone is not the trigger.
                _write_json(app_dir / "definition" / "model.json", {"model": "myapp"})
                _write_json(app_dir / "definition" / "db.definition.json", {"database": {"engine": "H2Server"}})
                return app_dir

            def __exit__(self_inner, *exc):
                self_inner._tmp.cleanup()
                return False

        return _Ctx()


class WriteBytesNoTranslationTest(unittest.TestCase):

    def test_written_files_contain_no_crlf(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = Path(tmp)
            _write_json(app_dir / "definition" / "model.json", {"model": "myapp"})
            _write_json(app_dir / "definition" / "db.definition.json", {"database": {"engine": "H2Local"}})
            npdev_host.write_definition(app_dir, {"schemaVersion": "npdev-host-definition.v1", "rung": 0})
            npdev_host.write_state(app_dir, {"url": "https://example.trycloudflare.com", "pid": 123})

            definition_bytes = (app_dir / "definition" / npdev_host.HOST_DEFINITION_FILENAME).read_bytes()
            state_bytes = (app_dir / "data" / npdev_host.HOST_STATE_FILENAME).read_bytes()

            self.assertNotIn(b"\r\n", definition_bytes)
            self.assertNotIn(b"\r\n", state_bytes)


class StateRoundTripTest(unittest.TestCase):

    def test_read_state_is_empty_dict_when_absent(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(npdev_host.read_state(Path(tmp)), {})

    def test_write_then_read_state_round_trips(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = Path(tmp)
            state = {"url": "https://foo.trycloudflare.com", "pid": 4242, "provider": "cloudflared"}
            npdev_host.write_state(app_dir, state)
            self.assertEqual(npdev_host.read_state(app_dir), state)


class LoadTargetsTest(unittest.TestCase):

    def test_render_neon_target_declares_postgres_and_no_persistent_disk(self):
        targets = {t["id"]: t for t in npdev_host.load_targets()["targets"]}
        self.assertIn("render-neon", targets)
        self.assertEqual(targets["render-neon"]["requiresEngine"], "Postgres")
        self.assertFalse(targets["render-neon"]["persistentDisk"])


class ResolvePlanTest(unittest.TestCase):

    def test_raises_when_the_app_has_not_been_generated_yet(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(FileNotFoundError):
                npdev_host.resolve_plan(Path(tmp), {"schemaVersion": "npdev-host-definition.v1", "rung": 1})

    def test_resolves_a_postgres_app_targeting_render_neon(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = Path(tmp)
            _write_json(app_dir / "_ops" / "resolved-db-plan.json", _minimal_resolved_db_plan(
                engine="Postgres", serverPort=8080, resolvedDatabaseName="npdev_myapp",
            ))
            definition = {
                "schemaVersion": "npdev-host-definition.v1",
                "rung": 3,
                "target": "render-neon",
                "reachableBy": {"kind": "platform-edge"},
                "acknowledged": ["data-disappears-on-restart"],
            }

            plan = npdev_host.resolve_plan(app_dir, definition)

            self.assertEqual(plan["appId"], "myapp")
            self.assertEqual(plan["target"], "render-neon")
            self.assertEqual(plan["runsOn"]["port"], 8080)
            self.assertEqual(plan["runsOn"]["portFromEnv"], "PORT")
            self.assertEqual(plan["dataLivesOn"]["engine"], "Postgres")
            self.assertEqual(plan["dataLivesOn"]["kind"], "managed")
            self.assertTrue(plan["dataLivesOn"]["survivesRestart"])
            self.assertTrue(plan["reachableBy"]["terminatesTlsElsewhere"])
            self.assertIn("SPRING_DATASOURCE_URL", plan["requiredEnv"])

    def test_local_h2_app_with_no_target_is_this_machine_and_survives_restart(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = Path(tmp)
            _write_json(app_dir / "_ops" / "resolved-db-plan.json", _minimal_resolved_db_plan())
            definition = {
                "schemaVersion": "npdev-host-definition.v1",
                "rung": 1,
                "target": None,
                "reachableBy": {"kind": "tunnel", "provider": "cloudflared"},
            }

            plan = npdev_host.resolve_plan(app_dir, definition)

            self.assertEqual(plan["runsOn"]["kind"], "this-machine")
            self.assertEqual(plan["dataLivesOn"]["kind"], "this-machine")
            self.assertTrue(plan["dataLivesOn"]["survivesRestart"])
            self.assertFalse(plan["dataLivesOn"]["survivesThisMachineDying"])


class AppAuthModeTest(unittest.TestCase):
    """With no authMode in host.definition.json the plan says the app's own sign-in mode."""

    DEFINITION = {
        "schemaVersion": "npdev-host-definition.v1", "rung": 3, "target": "render-neon",
        "reachableBy": {"kind": "platform-edge"}, "acknowledged": [],
    }

    def _generated_app(self, root: Path, auth_properties: str | None) -> Path:
        _write_json(root / "_ops" / "resolved-db-plan.json", _minimal_resolved_db_plan(engine="Postgres"))
        if auth_properties is not None:
            target = root / "npdev-generated" / "src" / "main" / "resources" / "application-npdev-auth.properties"
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(auth_properties, encoding="utf-8")
        return root

    def test_a_generated_jwt_app_is_planned_as_jwt(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._generated_app(Path(tmp), "npdev.auth.enabled=true\nnpdev.auth.mode=jwt\n")

            plan = npdev_host.resolve_plan(app_dir, dict(self.DEFINITION))

            self.assertEqual(plan["authMode"], "jwt")
            env = plan["requiredEnv"]
            self.assertNotIn("NPDEV_AUTH_APIKEYS", env)
            self.assertEqual(
                list(env)[:5],
                ["NPDEV_AUTH_JWT_ISSUER", "NPDEV_AUTH_JWT_AUDIENCE", "NPDEV_AUTH_JWT_PUBLICKEYPATH",
                 "NPDEV_AUTH_JWT_PRIVATEKEYPATH", "NPDEV_AUTH_MFA_SECRET_KEY"],
            )
            self.assertEqual(env["NPDEV_AUTH_JWT_PRIVATEKEYPATH"]["value"], "/app/data/jwt/jwt-private-pkcs8.pem")
            self.assertEqual(env["NPDEV_AUTH_JWT_ISSUER"]["source"], "npdev")

    def test_a_generated_app_without_the_setting_is_planned_as_apikey(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._generated_app(Path(tmp), None)

            plan = npdev_host.resolve_plan(app_dir, dict(self.DEFINITION))

            self.assertEqual(plan["authMode"], "apikey")
            self.assertIn("NPDEV_AUTH_APIKEYS", plan["requiredEnv"])
            self.assertNotIn("NPDEV_AUTH_JWT_ISSUER", plan["requiredEnv"])

    def test_an_app_without_sign_in_is_planned_as_none_and_needs_no_key(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._generated_app(Path(tmp), "npdev.auth.enabled=false\n")

            plan = npdev_host.resolve_plan(app_dir, dict(self.DEFINITION))

            self.assertEqual(plan["authMode"], "none")
            for name in ("NPDEV_AUTH_APIKEYS", "NPDEV_AUTH_MFA_SECRET_KEY", "NPDEV_AUTH_JWT_ISSUER"):
                self.assertNotIn(name, plan["requiredEnv"])

    def test_the_plan_never_carries_the_profile_of_a_local_start(self):
        import tempfile

        for engine, expected in (("Postgres", "prod,postgres"), ("MySQL", "prod,mysql"), ("SqlServer", "prod,sqlserver")):
            with self.subTest(engine=engine), tempfile.TemporaryDirectory() as tmp:
                app_dir = self._generated_app(Path(tmp), None)
                _write_json(app_dir / "_ops" / "resolved-db-plan.json",
                            {**_minimal_resolved_db_plan(engine=engine), "defaultSpringProfiles": "dev,postgres"})

                plan = npdev_host.resolve_plan(app_dir, dict(self.DEFINITION))

                self.assertEqual(plan["requiredEnv"]["SPRING_PROFILES_ACTIVE"]["value"], expected)
                self.assertNotIn("dev", str(plan.get("springProfiles") or "").split(","))

    def test_an_app_not_generated_yet_counts_as_apikey(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(npdev_host.app_auth_mode(Path(tmp)), "apikey")

    def test_an_auth_mode_left_in_an_older_definition_changes_nothing(self):
        """`host plan` used to write "apikey" in every definition; such a file must not drop sign-in."""
        import tempfile

        for own, written in (("jwt", "apikey"), ("apikey", "jwt")):
            with self.subTest(own=own), tempfile.TemporaryDirectory() as tmp:
                app_dir = self._generated_app(Path(tmp), f"npdev.auth.mode={own}\n")

                plan = npdev_host.resolve_plan(app_dir, {**self.DEFINITION, "authMode": written})

                self.assertEqual(plan["authMode"], own)
                self.assertEqual("NPDEV_AUTH_APIKEYS" in plan["requiredEnv"], own == "apikey")


class RequiredEnvTest(unittest.TestCase):

    def _postgres_managed_plan(self) -> dict:
        return {
            "schemaVersion": "npdev-host-plan.v1",
            "appId": "myapp",
            "rung": 3,
            "target": "render-neon",
            "runsOn": {"kind": "platform", "port": 8080, "portFromEnv": "PORT", "memoryMb": 512},
            "dataLivesOn": {
                "kind": "managed", "engine": "Postgres", "databaseName": "npdev_myapp",
                "survivesRestart": True, "survivesThisMachineDying": True,
            },
            "reachableBy": {"kind": "platform-edge", "provider": None, "through": "direct",
                             "domain": None, "terminatesTlsElsewhere": True},
            "authMode": "apikey",
        }

    def test_required_env_for_a_managed_postgres_target(self):
        env = npdev_host.required_env(self._postgres_managed_plan())

        self.assertEqual(env["SPRING_PROFILES_ACTIVE"]["value"], "prod,postgres")
        self.assertEqual(env["SPRING_PROFILES_ACTIVE"]["source"], "npdev")
        self.assertEqual(env["NPDEV_RUNTIME_MODE"]["value"], "postgres")
        self.assertEqual(env["NPDEV_STORAGE_MODE"]["value"], "jdbc")

        for var in ("SPRING_DATASOURCE_URL", "SPRING_DATASOURCE_USERNAME", "SPRING_DATASOURCE_PASSWORD"):
            self.assertEqual(env[var]["source"], "you")
            self.assertIsNone(env[var]["value"])

        self.assertEqual(env["NPDEV_AUTH_APIKEYS"]["source"], "you")
        # render-neon has no persistent disk (see hosting-targets.json) -- the super-user key
        # must be supplied, not left to the issued-by-default path (P5).
        self.assertIn("NPDEV_SUPERUSER_BOOTSTRAPKEYHASH", env)

    def test_a_free_host_target_carries_its_own_jvm_options_and_the_others_do_not(self):
        # Hosting analysis 2026-12-13: 0.1 CPU makes JVM start-up CPU-bound, so the free-tier targets set
        # JAVA_TOOL_OPTIONS in the host plan (Dockerfile's options + C1 only); a VPS or a tunnel leaves the
        # Dockerfile's own default alone. Twin: HostPlanEmitter.requiredEnv.
        env = npdev_host.required_env(self._postgres_managed_plan())
        self.assertEqual(env["JAVA_TOOL_OPTIONS"]["source"], "npdev")
        value = env["JAVA_TOOL_OPTIONS"]["value"]
        self.assertIn("-XX:TieredStopAtLevel=1", value)
        for option in ("-XX:MaxRAMPercentage=65", "-XX:+ExitOnOutOfMemoryError", "-Xss256k"):
            self.assertIn(option, value, "the host's value REPLACES the Dockerfile's, so it must repeat its options")
        for target_id in ("render-h2", "koyeb-tidb"):
            plan = {**self._postgres_managed_plan(), "target": target_id}
            self.assertIn("-XX:TieredStopAtLevel=1", npdev_host.required_env(plan)["JAVA_TOOL_OPTIONS"]["value"])
        for target_id in ("vps", "cloudflared", "ngrok", "shared-ingress"):
            plan = {**self._postgres_managed_plan(), "target": target_id}
            self.assertNotIn("JAVA_TOOL_OPTIONS", npdev_host.required_env(plan), target_id)

    def test_no_env_var_names_gain_an_underscore_the_property_does_not_have(self):
        # LANDMINES #4: the hyphen is STRIPPED, never turned into an underscore.
        env = npdev_host.required_env(self._postgres_managed_plan())
        self.assertIn("NPDEV_AUTH_APIKEYS", env)
        self.assertNotIn("NPDEV_AUTH_API_KEYS", env)
        self.assertIn("NPDEV_SUPERUSER_BOOTSTRAPKEYHASH", env)
        self.assertNotIn("NPDEV_SUPERUSER_BOOTSTRAP_KEY_HASH", env)

    def test_nobody_reachable_plan_needs_no_api_key(self):
        plan = {
            "schemaVersion": "npdev-host-plan.v1", "appId": "myapp", "rung": 0, "target": None,
            "runsOn": {"kind": "this-machine", "port": 8080},
            "dataLivesOn": {"kind": "this-machine", "engine": "H2Server", "survivesRestart": True,
                             "survivesThisMachineDying": False},
            "reachableBy": {"kind": "nobody"},
            "authMode": "apikey",
        }
        env = npdev_host.required_env(plan)
        self.assertNotIn("NPDEV_AUTH_APIKEYS", env)
        self.assertNotIn("NPDEV_AUTH_MFA_SECRET_KEY", env)  # nobody signs in from outside: nothing to encrypt for them

    def test_the_mfa_key_is_a_recommended_secret_the_person_makes_once(self):
        import npdev_vps

        self.assertEqual(npdev_host.MFA_SECRET_KEY_ENV, npdev_vps.MFA_ENV)  # one spelling across the SSH, API and manual paths
        for target_id in ("render-neon", "render-h2", "koyeb-tidb", "vps", "cloudflared"):
            with self.subTest(target=target_id):
                env = npdev_host.required_env({**self._postgres_managed_plan(), "target": target_id})
                entry = env["NPDEV_AUTH_MFA_SECRET_KEY"]
                self.assertEqual(entry["source"], "you")  # only the person has it: NPDev never bakes a value in
                self.assertIsNone(entry["value"])
                self.assertEqual(list(env).index("NPDEV_AUTH_MFA_SECRET_KEY"),
                                 list(env).index("NPDEV_AUTH_APIKEYS") + 1, "twin of HostPlanEmitter: same key order")
        why = npdev_host.required_env(self._postgres_managed_plan())["NPDEV_AUTH_MFA_SECRET_KEY"]["why"]
        self.assertIn("Recommended, not required", why)  # the app boots without it, with a boot warning
        self.assertIn("openssl rand -base64 32", why)
        self.assertIn("exactly 32", why)
        self.assertIn("ONCE", why)
        self.assertIn("Never change it on a later deploy", why)
        self.assertIn("cannot read the secrets stored under the old one", why)
        self.assertNotIn("rotat", why.lower(), "nothing here may read as 'rotate it'")

    def test_the_java_plan_emitter_carries_the_same_mfa_words(self):
        # HostPlanEmitter.MFA_SECRET_KEY_WHY is the Java twin: word for word (twin-pair rule host-plan-required-env-seams).
        source = (Path(npdev_host._repo_root()) / "NPDevGenerator" / "generator" / "src" / "main" / "java" / "com"
                  / "npdev" / "generator" / "dbconfig" / "HostPlanEmitter.java").read_bytes().decode("utf-8")
        import re

        # string literals joined by `+`, up to the `;` that ends the statement (the text itself holds a `;`)
        declaration = re.search(r'MFA_SECRET_KEY_WHY\s*=((?:\s*\+?\s*"[^"]*")+)\s*;', source)
        self.assertIsNotNone(declaration, "HostPlanEmitter no longer declares MFA_SECRET_KEY_WHY")
        java_text = "".join(re.findall(r'"([^"]*)"', declaration.group(1)))
        self.assertEqual(java_text, npdev_host.MFA_SECRET_KEY_WHY)
        self.assertIn('MFA_SECRET_KEY_ENV = "NPDEV_AUTH_MFA_SECRET_KEY"', source)


class HostPlanCliTest(unittest.TestCase):
    """H4: `npdev host plan` -- the CLI verb itself, not just the model underneath it."""

    def _generated_app(self, tmp: str, **overrides) -> Path:
        app_dir = Path(tmp)
        _write_json(app_dir / "_ops" / "resolved-db-plan.json", _minimal_resolved_db_plan(**overrides))
        _write_json(app_dir / "model.json", {"model": "myapp"})
        return app_dir

    def test_non_interactive_plan_writes_a_schema_valid_definition(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._generated_app(tmp)
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "plan", "--app", str(app_dir), "--rung", "1", "--yes", "--json"])

            self.assertEqual(code, 0)
            result = json.loads(buffer.getvalue())
            self.assertTrue(result["ok"])
            self.assertEqual(result["definition"]["rung"], 1)

            written = npdev_host.read_definition(app_dir)
            self.assertEqual(written["rung"], 1)

    def test_yes_without_rung_refuses_and_writes_nothing(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._generated_app(tmp)
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "plan", "--app", str(app_dir), "--yes"])

            self.assertNotEqual(code, 0)
            self.assertIsNone(npdev_host.read_definition(app_dir))

    def test_refuses_when_the_app_has_not_been_generated_yet(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "plan", "--app", tmp, "--rung", "1", "--yes"])

            self.assertNotEqual(code, 0)

    def test_engine_mismatch_target_refuses_and_writes_nothing(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._generated_app(tmp, engine="H2Server")
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main([
                    "host", "plan", "--app", str(app_dir),
                    "--rung", "3", "--target", "render-neon", "--yes",
                ])

            self.assertNotEqual(code, 0)
            self.assertIsNone(npdev_host.read_definition(app_dir))

    def test_matching_engine_target_succeeds(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._generated_app(tmp, engine="Postgres")
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main([
                    "host", "plan", "--app", str(app_dir),
                    "--rung", "3", "--target", "render-neon", "--yes", "--json",
                ])

            self.assertEqual(code, 0)
            written = npdev_host.read_definition(app_dir)
            self.assertEqual(written["target"], "render-neon")

    def test_list_targets_writes_nothing_and_annotates_by_engine(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._generated_app(tmp, engine="H2Server")
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "plan", "--app", str(app_dir), "--list-targets", "--json"])

            self.assertEqual(code, 0)
            result = json.loads(buffer.getvalue())
            self.assertTrue(result["ok"])
            self.assertEqual(result["engine"], "H2Server")
            self.assertIsNone(npdev_host.read_definition(app_dir))

            by_id = {t["id"]: t for t in result["targets"]}
            self.assertTrue(by_id["cloudflared"]["compatible"])
            self.assertIsNone(by_id["cloudflared"]["incompatibleReason"])
            self.assertFalse(by_id["render-neon"]["compatible"])
            self.assertEqual(by_id["render-neon"]["incompatibleReason"],
                              "Needs a Postgres app -- this one uses H2Server")


class HostExplainCliTest(unittest.TestCase):
    """H7: `npdev host explain` -- every 'FROM' column value must come from required_env's own
    `source` field, never a hardcoded string per row."""

    def test_explain_lists_required_env_with_derived_source(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = Path(tmp)
            _write_json(app_dir / "_ops" / "resolved-db-plan.json", _minimal_resolved_db_plan(
                engine="Postgres", serverPort=8080, resolvedDatabaseName="npdev_myapp"))
            _write_json(app_dir / "model.json", {"model": "myapp"})
            npdev_cli.main(["host", "plan", "--app", str(app_dir),
                             "--rung", "3", "--target", "render-neon", "--yes"])

            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "explain", "--app", str(app_dir), "--json"])

            self.assertEqual(code, 0)
            result = json.loads(buffer.getvalue())
            env = result["requiredEnv"]
            self.assertEqual(env["SPRING_PROFILES_ACTIVE"]["source"], "npdev")
            self.assertEqual(env["SPRING_DATASOURCE_URL"]["source"], "you")
            self.assertEqual(env["NPDEV_AUTH_MFA_SECRET_KEY"]["source"], "you")
            self.assertIsNone(env["NPDEV_AUTH_MFA_SECRET_KEY"]["value"])


class HostKeysCliTest(unittest.TestCase):
    """H12: `npdev host keys` -- lists (masked), mints, and surfaces the super-user key. Reuses
    secrets/api-key.env, the SAME file/format Ensure-NpdevApiKey already writes -- never a second
    key store."""

    def _flat_app(self, tmp: str) -> Path:
        app_dir = Path(tmp)
        _write_json(app_dir / "_ops" / "resolved-db-plan.json", _minimal_resolved_db_plan())
        return app_dir

    def test_list_is_empty_before_any_key_exists(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._flat_app(tmp)
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "keys", "--app", str(app_dir), "--json"])
            self.assertEqual(code, 0)
            self.assertEqual(json.loads(buffer.getvalue())["keys"], [])

    def test_new_mints_a_key_the_env_var_name_is_npdev_auth_apikeys(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._flat_app(tmp)
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "keys", "--app", str(app_dir), "--new", "--json"])
            self.assertEqual(code, 0)
            result = json.loads(buffer.getvalue())
            # LANDMINES #4: no underscore before APIKEYS -- Spring's relaxed binding strips the
            # hyphen in npdev.auth.api-keys, it does not turn it into an underscore.
            self.assertEqual(result["envVar"], "NPDEV_AUTH_APIKEYS")
            self.assertTrue(result["key"])

            env_text = (app_dir / "secrets" / "api-key.env").read_text(encoding="utf-8")
            self.assertIn("NPDEV_AUTH_APIKEYS=", env_text)
            self.assertIn(result["key"], env_text)

    def test_list_after_new_shows_a_masked_key_never_the_raw_value(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._flat_app(tmp)
            npdev_cli.main(["host", "keys", "--app", str(app_dir), "--new",
                             "--tenant", "acme", "--actor", "alice", "--role", "ADMIN"])

            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "keys", "--app", str(app_dir), "--json"])
            self.assertEqual(code, 0)
            keys = json.loads(buffer.getvalue())["keys"]
            self.assertEqual(1, len(keys))
            self.assertEqual(keys[0]["tenant"], "acme")
            self.assertEqual(keys[0]["actor"], "alice")
            self.assertEqual(keys[0]["role"], "ADMIN")
            self.assertIn("…", keys[0]["masked"])

    def test_superuser_reports_a_clear_failure_when_no_key_file_exists(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._flat_app(tmp)
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "keys", "--app", str(app_dir), "--superuser", "--json"])
            self.assertEqual(code, 1)
            self.assertFalse(json.loads(buffer.getvalue())["ok"])

    def test_superuser_surfaces_the_key_when_the_file_exists(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            app_dir = self._flat_app(tmp)
            (app_dir / "_ops" / "SUPER_USER_KEY.txt").write_text("issued-raw-key-123", encoding="utf-8")

            buffer = io.StringIO()
            with redirect_stdout(buffer):
                code = npdev_cli.main(["host", "keys", "--app", str(app_dir), "--superuser", "--json"])
            self.assertEqual(code, 0)
            result = json.loads(buffer.getvalue())
            self.assertEqual(result["key"], "issued-raw-key-123")


if __name__ == "__main__":
    unittest.main()
