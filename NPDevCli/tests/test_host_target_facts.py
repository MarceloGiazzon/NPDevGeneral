"""Tests for the dated, sourced facts of scripts/policy/hosting-targets.json (hosting analysis
2026-12-13, plan step 4).

Every fact in that file about a provider is a claim about the world. Each target carries
`verification` (when someone last read the provider's own pages, which pages, which fields that
covered, which fields nobody confirmed). These tests pin the rule that makes the file honest: no
provider fact sits there unclassified, a "verified" fact names a date and a source, and a fact the
analysis could not confirm stays marked as unverified instead of being corrected on a guess.
"""

from __future__ import annotations

import io
import json
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from datetime import date
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402
import npdev_host  # noqa: E402

# The fields that state something about the provider's world (not about what NPDev does).
_WORLD_FIELDS = ("appMemoryMb", "sleepsAfterMin", "databaseFreeStorageGb", "needsCard", "renderPlan")


def _targets() -> dict[str, dict]:
    return {t["id"]: t for t in npdev_host.load_targets()["targets"]}


class FactsDataShapeTest(unittest.TestCase):

    def test_every_target_says_what_was_checked(self):
        for target_id, target in _targets().items():
            with self.subTest(target=target_id):
                verification = target["verification"]
                self.assertIn(target["needsCard"], (True, False, None))
                checked_at = verification["checkedAt"]
                if checked_at is not None:
                    self.assertLessEqual(date.fromisoformat(checked_at), date.today(), "a check dated in the future")
                verified, unverified = verification["verified"], verification["unverified"]
                self.assertEqual(set(verified) & set(unverified), set(), "a field cannot be both")
                for name in (*verified, *unverified):
                    self.assertIn(name, target, f"{name} is not a field of {target_id}")
                if verified:
                    self.assertIsNotNone(checked_at, "a verified fact needs the date it was verified")
                    self.assertTrue(verification["sources"], "a verified fact needs the pages it was read on")
                    for source in verification["sources"]:
                        self.assertTrue(source.startswith("https://"), source)
                else:
                    self.assertIsNone(checked_at, "a date without a verified fact says nothing")

    def test_no_provider_fact_is_left_unclassified(self):
        for target_id, target in _targets().items():
            classified = set(target["verification"]["verified"]) | set(target["verification"]["unverified"])
            for name in _WORLD_FIELDS:
                if name in target and (target[name] is not None or name == "needsCard"):
                    with self.subTest(target=target_id, field=name):
                        self.assertIn(name, classified, f"{target_id}.{name} is neither verified nor unverified")

    def test_the_facts_read_on_the_providers_pages_are_recorded(self):
        targets = _targets()
        koyeb, vps = targets["koyeb-tidb"], targets["vps"]
        self.assertEqual(koyeb["sleepsAfterMin"], 60)  # was 15: Koyeb's own page says 1 hour
        self.assertEqual(koyeb["appMemoryMb"], 512)
        self.assertIs(koyeb["needsCard"], True)
        self.assertFalse(koyeb["persistentDisk"])
        self.assertTrue({"sleepsAfterMin", "appMemoryMb", "needsCard", "persistentDisk"}
                        <= set(koyeb["verification"]["verified"]))
        koyeb_text = " ".join(koyeb["caveats"])
        for expected in ("1 hour", "US$ 29", "7 to 21 days", "pro-rated", "Starter"):
            self.assertIn(expected, koyeb_text)
        self.assertIs(vps["needsCard"], True)
        vps_text = " ".join(vps["caveats"])
        for expected in ("2 OCPU", "12 GB", "7 days", "20%", "PIN", "prepaid"):
            self.assertIn(expected, vps_text)

    def test_the_render_neon_cloudflare_and_ngrok_pages_are_recorded(self):
        # Read on the providers' own pages on 2026-12-13 (hosting analysis 04, plan step 7 follow-up).
        targets = _targets()
        neon, h2 = targets["render-neon"], targets["render-h2"]
        for target in (neon, h2):
            self.assertEqual(target["appMemoryMb"], 512)
            self.assertEqual(target["sleepsAfterMin"], 15)
            self.assertEqual(target["renderPlan"], "free")
            self.assertFalse(target["persistentDisk"])
            self.assertTrue({"appMemoryMb", "sleepsAfterMin", "renderPlan", "persistentDisk"}
                            <= set(target["verification"]["verified"]))
            self.assertIn("https://render.com/docs/free", target["verification"]["sources"])
        # The web said 0.5 GB before; Neon's own plans page says 1 GB per project on the free plan.
        self.assertEqual(neon["databaseFreeStorageGb"], 1)
        self.assertIn("databaseFreeStorageGb", neon["verification"]["verified"])
        self.assertIn("https://neon.com/docs/introduction/plans", neon["verification"]["sources"])
        self.assertIn("5 minutes", " ".join(neon["caveats"]))
        cloudflared, ngrok = targets["cloudflared"], targets["ngrok"]
        self.assertIs(cloudflared["needsAccount"], False)
        self.assertIs(cloudflared["needsCard"], False)
        self.assertTrue({"needsAccount", "needsCard"} <= set(cloudflared["verification"]["verified"]))
        cloudflared_text = " ".join(cloudflared["caveats"])
        for expected in ("Server-Sent Events", "200 requests", "no uptime guarantee"):
            self.assertIn(expected, cloudflared_text)
        self.assertIs(ngrok["needsCard"], False)
        self.assertIn("needsCard", ngrok["verification"]["verified"])
        self.assertIn("20,000 HTTP requests", " ".join(ngrok["caveats"]))

    def test_koyeb_yaml_is_recorded_as_a_reference_sheet_koyeb_does_not_read(self):
        # Koyeb's docs name no koyeb.yaml read from a repository (H-5): the facts must say so, and so must the file.
        koyeb = _targets()["koyeb-tidb"]
        self.assertIn("names no koyeb.yaml", koyeb["verification"]["note"])
        header = npdev_host._koyeb_yaml("myapp", 8080, koyeb, {}).splitlines()[:8]
        text = "\n".join(header)
        self.assertIn("reference sheet", text)
        self.assertIn("does not pick this file up", text)
        self.assertNotIn("koyeb deploy", text)

    def test_what_could_not_be_confirmed_stays_marked_as_unverified(self):
        targets = _targets()
        # TiDB's 5 GB was not read on a provider page, so it may not claim to be. Neither Render's nor Neon's
        # page says a card is required: needsCard stays unknown (null) and unverified, never guessed to false.
        self.assertIn("databaseFreeStorageGb", targets["koyeb-tidb"]["verification"]["unverified"])
        for target_id in ("render-neon", "render-h2"):
            self.assertIsNone(targets[target_id]["needsCard"], target_id)
            self.assertIn("needsCard", targets[target_id]["verification"]["unverified"], target_id)
            self.assertIn("caveats", targets[target_id]["verification"]["unverified"], target_id)
        # ngrok's page implies an account but never says it; its inspector sentence was not read either.
        self.assertIn("needsAccount", targets["ngrok"]["verification"]["unverified"])
        # The shared ingress is NPDev's own Caddy, no provider page exists to read: it stays never-checked.
        ingress = targets["shared-ingress"]["verification"]
        self.assertEqual(ingress["verified"], [])
        self.assertIsNone(ingress["checkedAt"])
        self.assertIsNone(targets["shared-ingress"]["needsCard"])


class FactsStatusTest(unittest.TestCase):

    @staticmethod
    def _target(checked_at, unverified=(), note=None):
        verification = {"checkedAt": checked_at, "sources": ["https://example.test/"], "verified": ["needsCard"],
                        "unverified": list(unverified)}
        if note:
            verification["note"] = note
        return {"id": "t", "verification": verification}

    def test_a_recent_check_is_fresh_and_says_when(self):
        status = npdev_host.facts_status(self._target("2026-12-13"), today=date(2026, 12, 14))
        self.assertFalse(status["factsStale"])
        self.assertEqual(status["factsAgeDays"], 1)
        self.assertEqual(status["factsCheckedAt"], "2026-12-13")
        self.assertIn("2026-12-13", status["factsNote"])

    def test_sixty_days_is_still_fresh_and_sixty_one_is_not(self):
        checked = date(2026, 12, 13)
        sixty = npdev_host.facts_status(self._target(checked.isoformat()), today=date.fromordinal(checked.toordinal() + 60))
        sixty_one = npdev_host.facts_status(self._target(checked.isoformat()),
                                            today=date.fromordinal(checked.toordinal() + 61))
        self.assertFalse(sixty["factsStale"])
        self.assertTrue(sixty_one["factsStale"])
        self.assertIn("61 days ago", sixty_one["factsNote"])
        self.assertIn("read the provider's pages again", sixty_one["factsNote"])

    def test_a_target_nobody_checked_is_stale_and_says_so(self):
        for checked_at in (None, "", "not-a-date"):
            with self.subTest(checked_at=checked_at):
                status = npdev_host.facts_status(self._target(checked_at), today=date(2026, 12, 14))
                self.assertTrue(status["factsStale"])
                self.assertIsNone(status["factsCheckedAt"])
                self.assertIn("Nobody has checked", status["factsNote"])

    def test_unverified_fields_and_the_scope_note_reach_the_sentence(self):
        status = npdev_host.facts_status(
            self._target("2026-12-13", unverified=("databaseFreeStorageGb",), note="Only the free instance."),
            today=date(2026, 12, 14))
        self.assertEqual(status["unverifiedFacts"], ["databaseFreeStorageGb"])
        self.assertIn("Not confirmed: databaseFreeStorageGb.", status["factsNote"])
        self.assertIn("Only the free instance.", status["factsNote"])

    def test_a_target_without_the_block_is_treated_as_never_checked(self):
        status = npdev_host.facts_status({"id": "old"}, today=date(2026, 12, 14))
        self.assertTrue(status["factsStale"])
        self.assertEqual(status["unverifiedFacts"], [])


class FactsCliTest(unittest.TestCase):

    @staticmethod
    def _generated_app(tmp: str, engine: str) -> Path:
        app_dir = Path(tmp)
        (app_dir / "_ops").mkdir(parents=True)
        (app_dir / "_ops" / "resolved-db-plan.json").write_text(json.dumps({
            "appId": "myapp", "engine": engine, "serverPort": 8080,
            "resolvedDatabaseName": "npdev_myapp", "physicalDatabase": True}), encoding="utf-8")
        return app_dir

    def _plan(self, tmp: str, *argv: str) -> str:
        buffer = io.StringIO()
        with redirect_stdout(buffer):
            self.assertEqual(npdev_cli.main(["host", "plan", "--app", str(self._generated_app(tmp, "MySQL")), *argv]), 0)
        return buffer.getvalue()

    def test_list_targets_json_carries_the_facts_status_of_every_target(self):
        with tempfile.TemporaryDirectory() as tmp:
            result = json.loads(self._plan(tmp, "--list-targets", "--json"))
            by_id = {t["id"]: t for t in result["targets"]}
            for target in by_id.values():
                self.assertIn("factsNote", target)
                self.assertIn("factsStale", target)
                self.assertIn("unverifiedFacts", target)
            self.assertEqual(by_id["koyeb-tidb"]["factsCheckedAt"], "2026-12-13")
            self.assertEqual(by_id["render-h2"]["factsCheckedAt"], "2026-12-13")
            self.assertIsNone(by_id["shared-ingress"]["factsCheckedAt"])
            self.assertTrue(by_id["shared-ingress"]["factsStale"])

    def test_list_targets_text_says_which_facts_were_never_checked(self):
        with tempfile.TemporaryDirectory() as tmp:
            text = self._plan(tmp, "--list-targets")
            lines = {line.split(" -- ")[0].strip(): line for line in text.splitlines() if " -- " in line}
            self.assertIn("facts checked 2026-12-13", lines["koyeb-tidb"])
            self.assertIn("facts checked 2026-12-13", lines["render-h2"])
            self.assertIn("facts not checked", lines["shared-ingress"])

    def test_choosing_a_target_prints_the_note_and_json_carries_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            text = self._plan(tmp, "--rung", "3", "--target", "koyeb-tidb", "--yes")
            self.assertIn("Note on koyeb-tidb:", text)
            self.assertIn("Not confirmed: databaseFreeStorageGb.", text)
        with tempfile.TemporaryDirectory() as tmp:
            result = json.loads(self._plan(tmp, "--rung", "3", "--target", "koyeb-tidb", "--yes", "--json"))
            self.assertEqual(result["targetFacts"]["factsCheckedAt"], "2026-12-13")
        with tempfile.TemporaryDirectory() as tmp:
            result = json.loads(self._plan(tmp, "--rung", "0", "--yes", "--json"))
            self.assertNotIn("targetFacts", result)


class DemoLabelTest(unittest.TestCase):
    """Owner decision D20 (2026-12-13): a target that goes to sleep is a demonstration, and says so with the
    measured wake-up time. The rule is `sleepsAfterMin` set, read in ONE place (npdev_host.demo_status)."""

    def test_every_sleeping_target_carries_a_wake_measurement_and_no_other_does(self):
        for target_id, target in _targets().items():
            with self.subTest(target=target_id):
                if target.get("sleepsAfterMin"):
                    measurement = target["wakeMeasurement"]
                    self.assertGreater(measurement["seconds"], 0)
                    self.assertGreaterEqual(measurement["runs"], 1)
                    self.assertTrue(measurement["conditions"], "a measurement without its conditions says nothing")
                    self.assertLessEqual(date.fromisoformat(measurement["measuredAt"]), date.today())
                else:
                    self.assertNotIn("wakeMeasurement", target, "a target that never sleeps has no wake-up time")

    def test_only_a_target_somebody_really_woke_up_carries_the_provider_measurement(self):
        # Owner decision 2026-12-16: show both numbers. The provider's range is data NPDev measured on the provider
        # itself (render-neon, 4 wake-ups); nothing else may claim one, and it never exceeds the cautious local test.
        for target_id, target in _targets().items():
            with self.subTest(target=target_id):
                provider = target.get("providerWakeMeasurement")
                if target_id != "render-neon":
                    self.assertIsNone(provider, "nobody woke this target on the provider")
                    continue
                self.assertEqual((provider["minSeconds"], provider["maxSeconds"], provider["runs"]), (81, 124, 4))
                self.assertLessEqual(provider["minSeconds"], provider["maxSeconds"])
                self.assertLess(provider["maxSeconds"], target["wakeMeasurement"]["seconds"])
                self.assertTrue(provider["conditions"])
                self.assertLessEqual(date.fromisoformat(provider["measuredAt"]), date.today())
                status = npdev_host.demo_status(target)
                self.assertEqual((status["wakeProviderSecondsMin"], status["wakeProviderSecondsMax"],
                                  status["wakeProviderRuns"], status["wakeProviderMeasuredAt"]),
                                 (81, 124, 4, "2026-12-16"))
                self.assertIn("waited 81 to 124 seconds", status["demoNote"])
                self.assertIn("about 4 minutes (247 seconds)", status["demoNote"])
        status = npdev_host.demo_status(_targets()["koyeb-tidb"])
        self.assertIsNone(status["wakeProviderSecondsMin"])
        self.assertNotIn("waited", status["demoNote"])

    def test_demo_status_labels_exactly_the_targets_that_sleep(self):
        for target_id, target in _targets().items():
            with self.subTest(target=target_id):
                status = npdev_host.demo_status(target)
                self.assertEqual(status["demo"], bool(target.get("sleepsAfterMin")))
                if status["demo"]:
                    self.assertEqual(status["wakeSecondsMeasured"], target["wakeMeasurement"]["seconds"])
                    self.assertEqual(status["demoSleepsAfterMin"], target["sleepsAfterMin"])
                    self.assertTrue(status["demoNote"].startswith("Demonstration, not production"))
                    self.assertIn("about 4 minutes (247 seconds)", status["demoNote"])
                else:
                    self.assertIsNone(status["demoNote"])
                    self.assertIsNone(status["wakeSecondsMeasured"])
                    self.assertIsNone(status["wakeProviderSecondsMin"])

    def test_a_sleeping_target_nobody_measured_says_so_instead_of_inventing_a_time(self):
        status = npdev_host.demo_status({"id": "x", "sleepsAfterMin": 30})
        self.assertTrue(status["demo"])
        self.assertIsNone(status["wakeSecondsMeasured"])
        self.assertIn("Nobody has measured", status["demoNote"])
        self.assertEqual(npdev_host.demo_lines({"id": "x", "sleepsAfterMin": 30})[1:],
                         ["Nobody has measured how long the first visit after that waits for the app to start."])

    def test_wake_minutes_rounds_half_a_minute_up_like_java_and_javascript(self):
        # Python's round() would give 2 for 150 s (banker's rounding); Math.round and the Manager give 3.
        for seconds, minutes in ((10, 1), (29, 1), (30, 1), (89, 1), (90, 2), (150, 3), (247, 4), (270, 5)):
            self.assertEqual(npdev_host.wake_minutes(seconds), minutes, seconds)

    def test_the_manifest_headers_say_demonstration_in_the_words_the_java_emitter_pins(self):
        # The SAME three lines are asserted word for word by HostDeploymentEmitterTest (twin-pair rule
        # host-demo-wake-measurement): a manifest reads the same whichever side wrote it.
        measured = "# Measured once on 2026-12-13 in a container limited to 0.1 CPU and 512 MB, not on the provider itself."
        slower = "# A slower test measured about 4 minutes (247 seconds), once on 2026-12-13 in a container limited to 0.1 CPU and 512 MB, not on the provider itself."
        waited = ("# The first visit after that waited 81 to 124 seconds for the app to start, measured 4 times on "
                  "2026-12-16 on Render's free plan with a Neon database, after the service had gone to sleep.")
        for target_id, sleeps, writer in (
                ("render-neon", 15, lambda t: npdev_host._render_yaml("myapp", t, {})),
                ("render-h2", 15, lambda t: npdev_host._render_yaml("myapp", t, {})),
                ("koyeb-tidb", 60, lambda t: npdev_host._koyeb_yaml("myapp", 8080, t, {}))):
            with self.subTest(target=target_id):
                lines = writer(_targets()[target_id]).splitlines()
                self.assertTrue(lines[0].startswith("# Hosting (H14): generated for target"), lines[0])
                self.assertEqual(lines[1], f"# Demonstration, not production: this host puts the app to sleep after {sleeps} minutes without traffic.")
                if target_id == "render-neon":  # woken up on the provider: its range leads, the local test follows
                    self.assertEqual(lines[2], waited)
                    self.assertEqual(lines[3], slower)
                else:
                    self.assertEqual(lines[2], "# The first visit after that waits about 4 minutes (247 seconds) for the app to start.")
                    self.assertEqual(lines[3], measured)
        self.assertEqual(npdev_host._demo_header(_targets()["vps"]), [])

    def test_a_manifest_for_a_target_that_never_sleeps_has_no_demonstration_lines(self):
        target = {"id": "always-on", "renderPlan": "free"}
        self.assertNotIn("Demonstration", npdev_host._render_yaml("myapp", target, {}))
        self.assertNotIn("Demonstration", npdev_host._koyeb_yaml("myapp", 8080, target, {}))

    def test_the_two_copies_of_the_targets_file_agree_on_sleep_and_wake_time(self):
        root = Path(__file__).resolve().parents[2]
        policy = json.loads((root / "scripts" / "policy" / "hosting-targets.json").read_text(encoding="utf-8"))
        shipped = json.loads((root / "NPDevGenerator" / "generator" / "src" / "main" / "resources" / "npdev"
                              / "hosting-targets.json").read_text(encoding="utf-8"))
        pick = lambda doc: {t["id"]: (t.get("sleepsAfterMin"), t.get("wakeMeasurement"), t.get("providerWakeMeasurement")) for t in doc["targets"]}  # noqa: E731
        self.assertEqual(pick(policy), pick(shipped))

    def test_list_targets_json_and_text_say_demonstration_for_sleeping_targets_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = FactsCliTest._generated_app(tmp, "MySQL")
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                self.assertEqual(npdev_cli.main(["host", "plan", "--app", str(app), "--list-targets", "--json"]), 0)
            by_id = {t["id"]: t for t in json.loads(buffer.getvalue())["targets"]}
            for target_id in ("render-neon", "koyeb-tidb", "render-h2"):
                self.assertTrue(by_id[target_id]["demo"], target_id)
                self.assertEqual(by_id[target_id]["wakeSecondsMeasured"], 247)
            for target_id in ("vps", "shared-ingress", "cloudflared", "ngrok"):
                self.assertFalse(by_id[target_id]["demo"], target_id)
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                self.assertEqual(npdev_cli.main(["host", "plan", "--app", str(app), "--list-targets"]), 0)
            lines = {line.split(" -- ")[0].strip(): line for line in buffer.getvalue().splitlines() if " -- " in line}
            self.assertIn("demonstration, wakes in about 4 min", lines["koyeb-tidb"])
            self.assertIn("demonstration, wakes in about 4 min", lines["render-h2"])
            self.assertNotIn("demonstration", lines["vps"])

    def test_list_targets_text_gives_both_wake_numbers_for_a_target_woken_up_on_the_provider(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = FactsCliTest._generated_app(tmp, "Postgres")
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                self.assertEqual(npdev_cli.main(["host", "plan", "--app", str(app), "--list-targets"]), 0)
            lines = {line.split(" -- ")[0].strip(): line for line in buffer.getvalue().splitlines() if " -- " in line}
            self.assertIn("demonstration, woke in 81 to 124 s on the provider (about 4 min in a small test)",
                          lines["render-neon"])
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                self.assertEqual(npdev_cli.main(["host", "plan", "--app", str(app), "--list-targets", "--json"]), 0)
            neon = {t["id"]: t for t in json.loads(buffer.getvalue())["targets"]}["render-neon"]
            self.assertEqual((neon["wakeProviderSecondsMin"], neon["wakeProviderSecondsMax"]), (81, 124))
            self.assertEqual(neon["wakeSecondsMeasured"], 247)

    def test_choosing_and_deploying_a_sleeping_target_prints_the_note(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = FactsCliTest._generated_app(tmp, "MySQL")
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                self.assertEqual(npdev_cli.main(["host", "plan", "--app", str(app), "--rung", "3",
                                                 "--target", "koyeb-tidb", "--yes"]), 0)
            self.assertIn("Note on koyeb-tidb: Demonstration, not production", buffer.getvalue())
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                self.assertEqual(npdev_cli.main(["host", "plan", "--app", str(app), "--rung", "3",
                                                 "--target", "koyeb-tidb", "--yes", "--json"]), 0)
            result = json.loads(buffer.getvalue())
            self.assertTrue(result["targetDemo"]["demo"])
            self.assertEqual(result["targetDemo"]["wakeSecondsMeasured"], 247)
        with tempfile.TemporaryDirectory() as tmp:
            app = FactsCliTest._generated_app(tmp, "MySQL")
            buffer = io.StringIO()
            with redirect_stdout(buffer):
                self.assertEqual(npdev_cli.main(["host", "plan", "--app", str(app), "--rung", "4",
                                                 "--target", "vps", "--yes", "--json"]), 0)
            self.assertFalse(json.loads(buffer.getvalue())["targetDemo"]["demo"])


if __name__ == "__main__":
    unittest.main()
