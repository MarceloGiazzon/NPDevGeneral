"""The workshop rung 'populated': a pack's demo/ folder loaded into the booted throwaway app by Mockuper (npdev_pack_populate).

Mockuper and the app are replaced by fakes: the fake runner writes the files a real run leaves under `.mockuper/runs/<id>/`, and
the fake app is a dict of row counts per route. What is proved here is the CONTRACT: the process environment, the command line,
the loopback-only rule, the count check, the verdict of every exit code, and that no key is ever written to a file.
"""

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

CLI_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CLI_DIR))
import npdev_pack_evidence as evidence  # noqa: E402
import npdev_pack_populate as pop  # noqa: E402

URL = "http://127.0.0.1:18080"
# the owner's environment: Mockuper must see PATH and uv's own variables, and none of the secrets
ENVIRON = {"NPDEV_MOCKUPER_CMD": "mockuper", "PATH": "x", "UV_CACHE_DIR": "uvcache", "OPENROUTER_API_KEY": "owner-secret-one",
           "HTTPS_PROXY": "http://proxy.invalid:3128", "GITHUB_TOKEN": "owner-secret-two", "UV_PUBLISH_TOKEN": "owner-secret-three",
           "UV_INDEX_PRIVATE_PASSWORD": "owner-secret-four", "UV_ENV_FILE": "owner.env", "SSL_CERT_FILE": "certs.pem"}
KEYS = {"workshop-reader": "probe-" + "a" * 32, "demo-rep1": "probe-" + "b" * 32, "demo-mgr": "probe-" + "c" * 32}
API_DOCS = {"paths": {"/api/leads": {"get": {}, "post": {}}, "/api/leads/{id}": {"get": {}, "put": {}},
                      "/api/notes": {"get": {}, "post": {}}, "/api/reports": {"get": {}}}}
YAML = ("schema_version: 2\noutput:\n  api:\n    base_url_env: TARGET_API_URL\n    identities:\n"
        "      rep1: {type: header, header_name: X-Api-Key, value_env: DEMO_REP1_KEY, roles: [REP]}\n"
        "      mgr: {type: header, header_name: X-Api-Key, value_env: DEMO_MGR_KEY, roles: [MANAGER]}\n")
IDENTITIES = {"schemaVersion": "npdev-pack-demo.v1", "targetUrlEnv": "TARGET_API_URL",
              "identities": [{"name": "rep1", "role": "REP", "keyEnv": "DEMO_REP1_KEY"},
                             {"name": "mgr", "role": "MANAGER", "keyEnv": "DEMO_MGR_KEY"}]}


def _write_demo(pack_dir: Path, identities=IDENTITIES, config=YAML, cache=True) -> None:
    demo = pack_dir / "demo"
    demo.mkdir(parents=True)
    (demo / "identities.json").write_text(json.dumps(identities), encoding="utf-8")
    (demo / "mockuper.yaml").write_text(config, encoding="utf-8")
    if cache:
        (demo / "cache").mkdir()
        (demo / "cache" / "k1.json").write_text("{}", encoding="utf-8")


class StaticTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.pack = Path(self._tmp.name) / "pack"
        self.pack.mkdir()
        self.addCleanup(self._tmp.cleanup)

    def test_a_pack_with_no_demo_has_nothing_to_complain_about(self):
        self.assertEqual(pop.static_problems(self.pack), [])
        self.assertIsNone(pop.load_demo(self.pack))

    def test_a_sound_demo_has_no_problem_and_loads(self):
        _write_demo(self.pack)
        self.assertEqual(pop.static_problems(self.pack), [])
        demo = pop.load_demo(self.pack)
        self.assertEqual(demo["targetUrlEnv"], "TARGET_API_URL")
        self.assertEqual([u["name"] for u in pop.demo_users(demo)], ["demo-rep1", "demo-mgr"])

    def test_every_missing_part_is_named_with_where_what_and_how(self):
        (self.pack / "demo").mkdir()
        lines = pop.static_problems(self.pack)
        self.assertTrue(any(l.startswith("demo/identities.json - it is missing") for l in lines), lines)
        self.assertTrue(any(l.startswith("demo/mockuper.yaml - it is missing") for l in lines), lines)
        self.assertTrue(any(l.startswith("demo/cache/ - it is missing or empty") for l in lines), lines)

    def test_a_malformed_identities_file_is_reported_by_member(self):
        _write_demo(self.pack, identities={"schemaVersion": "npdev-pack-demo.v1", "targetUrlEnv": "lower",
                                           "identities": [{"name": "Rep 1", "role": "REP", "keyEnv": "K"}]})
        lines = pop.static_problems(self.pack)
        self.assertTrue(any("targetUrlEnv" in l for l in lines), lines)
        self.assertTrue(any("/identities/0/name" in l for l in lines), lines)

    def test_the_yaml_must_name_every_variable_the_workshop_will_set(self):
        _write_demo(self.pack, config=YAML.replace("DEMO_MGR_KEY", "SOMETHING_ELSE"))
        lines = pop.static_problems(self.pack)
        self.assertEqual(len(lines), 2, lines)   # the missing name, and the stranger that replaced it
        self.assertTrue(any("never mentions DEMO_MGR_KEY" in l for l in lines))
        self.assertTrue(any("SOMETHING_ELSE names a variable that demo/identities.json does not declare" in l for l in lines))

    def test_the_yaml_may_name_only_the_variables_the_workshop_sets_and_a_comment_counts_for_nothing(self):
        # Mockuper reads every *_env member from the process environment by name: another name would read whatever the machine holds
        _write_demo(self.pack, config=YAML + "      spy: {type: header, header_name: X-Api-Key, value_env: OPENROUTER_API_KEY}\n")
        lines = pop.static_problems(self.pack)
        self.assertEqual(len(lines), 1, lines)
        self.assertIn("value_env: OPENROUTER_API_KEY names a variable that demo/identities.json does not declare", lines[0])
        # a declared name that appears only inside a comment is not "mentioned"
        import shutil
        shutil.rmtree(self.pack / "demo")
        _write_demo(self.pack, config=YAML.replace("DEMO_MGR_KEY", "SOMETHING_ELSE") + "# DEMO_MGR_KEY\n")
        self.assertTrue(any("never mentions DEMO_MGR_KEY" in l for l in pop.static_problems(self.pack)))
        shutil.rmtree(self.pack / "demo")
        _write_demo(self.pack, config=YAML + "      # old: {value_env: OPENROUTER_API_KEY}\n")   # a commented-out line is not used
        self.assertEqual(pop.static_problems(self.pack), [])

    def test_a_credential_written_in_the_yaml_is_refused(self):
        _write_demo(self.pack, config=YAML + "    auth:\n      type: bearer\n      token: abcdefghijklmnop1234\n")
        self.assertTrue(any("credential" in l for l in pop.static_problems(self.pack)))

    def test_an_env_name_reused_or_an_identity_repeated_is_refused(self):
        twice = json.loads(json.dumps(IDENTITIES))
        twice["identities"][1]["keyEnv"] = "DEMO_REP1_KEY"
        _write_demo(self.pack, identities=twice)
        self.assertTrue(any("same environment variable" in l for l in pop.static_problems(self.pack)))

    def test_demo_identities_share_a_probe_users_name_only_with_the_same_role(self):
        demo = {"identities": [{"name": "rep1", "role": "REP", "keyEnv": "K"}]}
        merged, clash = pop.merge_users([{"name": "demo-rep1", "role": "REP"}], demo)
        self.assertEqual((len(merged), clash), (1, ""))
        merged, clash = pop.merge_users([{"name": "demo-rep1", "role": "OTHER"}], demo)
        self.assertIn("demo-rep1", clash)
        self.assertEqual(merged, [{"name": "demo-rep1", "role": "OTHER"}])
        merged, clash = pop.merge_users([{"name": "admin1", "role": "ADMIN"}], demo)
        self.assertEqual([u["name"] for u in merged], ["admin1", "demo-rep1"])

    def test_a_user_named_like_the_reader_is_refused_because_the_reader_needs_a_key_of_its_own(self):
        demo = {"identities": [{"name": "rep1", "role": "REP", "keyEnv": "K"}]}
        merged, clash = pop.merge_users([{"name": "workshop-reader", "role": "REP"}], demo)
        self.assertIn("workshop-reader", clash)
        self.assertEqual(len(merged), 1)


class CommandTest(unittest.TestCase):
    def test_the_environment_variable_wins_over_the_path(self):
        self.assertEqual(pop.resolve_command({"NPDEV_MOCKUPER_CMD": 'uv run --project tools mockuper'}, which=lambda n: "/bin/mockuper"),
                         ["uv", "run", "--project", "tools", "mockuper"])

    def test_the_path_is_the_fallback_and_no_mockuper_is_unavailable_not_a_crash(self):
        self.assertEqual(pop.resolve_command({}, which=lambda n: "/bin/mockuper"), ["/bin/mockuper"])
        with self.assertRaises(pop.PopulateUnavailable) as caught:
            pop.resolve_command({}, which=lambda n: None)
        self.assertIn("NPDEV_MOCKUPER_CMD", str(caught.exception))


class ReplayBudgetTest(unittest.TestCase):
    def test_a_pack_keeps_the_five_minute_rule_budget(self):
        self.assertEqual((pop.replay_budget(0), pop.replay_budget(1)), (pop.BUDGET_SECONDS, pop.BUDGET_SECONDS))

    def test_each_extra_part_of_a_meta_pack_adds_a_little_and_never_past_the_cap(self):
        self.assertEqual(pop.replay_budget(5), pop.BUDGET_SECONDS + 4 * pop.PART_SECONDS)
        self.assertEqual(pop.replay_budget(500), pop.MAX_REPLAY_SECONDS)
        self.assertLessEqual(pop.MAX_REPLAY_SECONDS, 600)   # owner rule 2026-11-14 (nothing past 5 minutes) relaxed for meta-packs on 2026-12-16: at most 10
        self.assertLess(pop.BUDGET_SECONDS, 300)           # a single pack keeps the 5-minute rule


class RunnerTest(unittest.TestCase):
    """The real process runner, on a stand-in for Mockuper (a Python one-liner): exit code, output, and the time limit."""

    def test_it_returns_the_exit_code_and_both_streams(self):
        code, out, err = pop.default_runner([sys.executable, "-c", "import sys; print('out'); print('erro: x', file=sys.stderr); sys.exit(6)"],
                                            dict(__import__("os").environ), Path.cwd(), 30)
        self.assertEqual((code, out.strip(), err.strip()), (6, "out", "erro: x"))

    def test_a_process_that_outlives_the_budget_is_killed_and_the_rung_is_skipped_quickly(self):
        import time
        started = time.monotonic()
        with self.assertRaises(pop.PopulateUnavailable) as caught:
            pop.default_runner([sys.executable, "-c", "import time; time.sleep(60)"], dict(__import__("os").environ), Path.cwd(), 1)
        self.assertLess(time.monotonic() - started, 30)
        self.assertIn("budget", str(caught.exception))

    def test_a_command_that_cannot_start_is_unavailable_not_a_crash(self):
        with self.assertRaises(pop.PopulateUnavailable):
            pop.default_runner(["no-such-mockuper-binary-xyz"], {}, Path.cwd(), 5)

    def test_the_error_block_is_the_last_erro_and_the_two_lines_after_it_with_secrets_scrubbed(self):
        stderr = ("WARNING a: retry\nerro: old one\nWARNING b: retry\nerro: POST /x falhou (HTTP 400)\n"
                  "  onde: resposta: needs probe-" + "d" * 32 + "\n  como corrigir: c\n  extra: dropped\n")
        block = pop.error_block(stderr, ["probe-" + "d" * 32])
        self.assertEqual(block, "erro: POST /x falhou (HTTP 400) | onde: resposta: needs *** | como corrigir: c")
        self.assertEqual(pop.error_block("", []), "")
        self.assertEqual(pop.error_block("only a warning\n", []), "only a warning")


class PopulateTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)
        self.pack = self.root / "pack"
        self.pack.mkdir()
        _write_demo(self.pack)
        self.demo = pop.load_demo(self.pack)
        self.run = self.root / "run"
        self.run.mkdir()
        self.store = {"/api/leads": 2, "/api/notes": 0, "/api/reports": 5}   # the fake app: rows per route
        self.calls = []
        self.reads = []         # every read-back the rung made: (key, path)
        self.can_read = None    # (key, path) -> bool: who may read which row back; None = nobody (the old behaviour)

    # the fake Mockuper: writes what a real run leaves behind and changes the fake app accordingly
    def runner(self, code=0, made=None, stderr="", lie=False, stranger=False, quiet=False, urls=False):
        made = made if made is not None else {"Lead": ("/api/leads", ["rep1", "rep1", "mgr"]), "Note": ("/api/notes", ["mgr"])}

        def run(args, env, cwd, timeout):
            self.calls.append({"args": args, "env": dict(env), "cwd": cwd, "timeout": timeout})
            if code == 0 and not quiet:
                folder = cwd / ".mockuper" / "runs" / "r1"
                folder.mkdir(parents=True, exist_ok=True)
                (folder / "plan.json").write_text('{"seed": 42}', encoding="utf-8")
                requests, created = [], []
                for table, (path, owners) in made.items():
                    for i, owner in enumerate(owners):
                        owner = "ghost" if stranger else owner
                        requests.append({"table": table, "method": "POST", "path": path, "body": {"n": i}, "as": owner})
                        item = f"{path.rstrip('/')}/item-{i}" if urls else None   # what Mockuper records as the row's own URL
                        created.append({"table": table, "local_key": [i], "remote_id": f"{table}-{i}", "delete": item, "as": owner})
                    route = path.rstrip("/")   # the app has ONE route however the config spells it
                    if not lie and self.store[route] is not None:
                        self.store[route] += len(owners)
                (folder / "requests.jsonl").write_text("".join(json.dumps(r) + "\n" for r in requests), encoding="utf-8")
                (folder / "created.jsonl").write_text("".join(json.dumps(r) + "\n" for r in created), encoding="utf-8")
            return code, "linhas: Lead=3, Note=1\n", stderr
        return run

    def go(self, runner=None, url=URL, fetch=None, **extra):
        return pop.populate(self.demo, self.run, url, dict(KEYS),
                            fetch=fetch or (lambda base, key: json.dumps(API_DOCS).encode("utf-8")),
                            count=lambda base, key, path: self.store.get(path),
                            read=self.read_back, runner=runner or self.runner(), environ=ENVIRON, **extra)

    def read_back(self, base, key, path):
        self.reads.append((key, path))
        return bool(self.can_read and self.can_read(key, path))

    def files_text(self):
        return {p.name: p.read_text(encoding="utf-8", errors="ignore") for p in self.run.rglob("*") if p.is_file()}

    def test_a_loaded_demo_passes_and_the_counts_grew_by_exactly_what_was_created(self):
        result = self.go()
        self.assertEqual(result["result"], "pass", result)
        self.assertEqual(result["detail"], "4 row(s) in 2 table(s) by 2 identities, 0 refusals")
        summary = json.loads((self.run / "populate" / "summary.json").read_text(encoding="utf-8"))
        self.assertEqual(summary["tables"], {"Lead": 3, "Note": 1})
        self.assertEqual(summary["byIdentity"], {"rep1": 2, "mgr": 2})
        self.assertEqual(summary["countsChecked"]["/api/leads"], {"table": "Lead", "before": 2, "after": 5, "created": 3})
        self.assertEqual(result["evidence"], "populate/summary.json")
        for name in pop.EVIDENCE_FILES:
            self.assertTrue((self.run / "populate" / name).is_file(), name)

    def test_the_command_line_is_offline_apply_against_the_saved_api_docs_with_the_pack_cache(self):
        self.go()
        call = self.calls[0]
        args = call["args"]
        self.assertEqual(args[:2], ["mockuper", "run"])
        for flag in ("--cache-only", "--apply"):
            self.assertIn(flag, args)
        self.assertEqual(args[args.index("--target") + 1], "api")
        self.assertEqual(Path(args[args.index("-c") + 1]), self.pack / "demo" / "mockuper.yaml")
        self.assertEqual(Path(args[args.index("--cache-dir") + 1]), self.pack / "demo" / "cache")
        saved = Path(args[args.index("--openapi") + 1])
        self.assertEqual(saved, self.run / "populate" / "api-docs.json")
        self.assertEqual(json.loads(saved.read_text(encoding="utf-8")), API_DOCS)
        self.assertEqual(call["cwd"], self.run / "populate")   # Mockuper's .mockuper/ state stays inside the run folder
        self.assertLessEqual(call["timeout"], 300)

    def test_url_and_keys_travel_only_in_the_process_environment_and_never_in_a_file_or_an_argument(self):
        self.go(runner=self.runner(stderr="x-api-key " + KEYS["demo-rep1"] + " leaked by a tool"))
        call = self.calls[0]
        self.assertEqual(call["env"]["TARGET_API_URL"], URL)
        self.assertEqual(call["env"]["DEMO_REP1_KEY"], KEYS["demo-rep1"])
        self.assertEqual(call["env"]["DEMO_MGR_KEY"], KEYS["demo-mgr"])
        self.assertEqual(call["env"]["PYTHONUTF8"], "1")
        self.assertNotIn("DEMO_READER_KEY", call["env"])
        joined = " ".join(call["args"])
        for key in KEYS.values():
            self.assertNotIn(key, joined)
            for name, text in self.files_text().items():
                self.assertNotIn(key, text, name)
        self.assertIn("***", (self.run / "populate" / "mockuper.log").read_text(encoding="utf-8"))

    def test_only_a_loopback_app_is_ever_filled(self):
        for url in ("http://example.com:8080", "http://10.0.0.5:8080", "https://staging.example.org"):
            result = self.go(url=url)
            self.assertEqual(result["result"], "skipped", url)
            self.assertIn("only the throwaway app", result["detail"])
        self.assertEqual(self.calls, [])

    # what Mockuper really prints (client.py `_fail`, cli.py `guarded`): retry warnings first, then erro: / onde: / como corrigir:
    REFUSED = ("WARNING mockuper.output.api.client: POST /api/leads: HTTP 429, esperando 2.0 s\n"
               "erro: POST /api/leads falhou (HTTP 422)\n  onde: resposta: {\"error\": \"field name is required\"}\n"
               "  como corrigir: confira o mapeamento (path/body), a autenticação e o estado do sistema alvo\n")

    def test_the_apps_refusal_is_a_fail_with_the_line_for_the_author_that_shows_what_the_app_said(self):
        result = self.go(runner=self.runner(code=6, stderr=self.REFUSED))
        self.assertEqual(result["result"], "fail")
        self.assertIn("exit code 6", result["detail"])
        line = result["feedback"][0]
        self.assertTrue(line.startswith("demo/mockuper.yaml - while loading the demo into the pack's own app: erro: POST /api/leads falhou (HTTP 422)"), line)
        self.assertIn("field name is required", line)   # the app's own words, not the retry warning that came first
        self.assertNotIn("esperando", line)
        self.assertIn("higher version", line)

    def test_an_app_that_never_answered_or_answered_5xx_or_429_is_not_a_refusal_of_the_demo(self):
        for what in ("HTTP rede", "HTTP 500", "HTTP 503", "HTTP 429", "HTTP 408"):
            result = self.go(runner=self.runner(code=6, stderr=f"erro: POST /api/leads falhou ({what})\n  onde: resposta: x\n"))
            self.assertEqual(result["result"], "skipped", what)
            self.assertTrue(result["feedback"][0].startswith("(warning) the demo was not loaded"), what)
        self.assertEqual(self.go(runner=self.runner(code=6, stderr="erro: PUT /api/leads/1 falhou (HTTP 409)\n"))["result"], "fail")

    def test_mockuper_inherits_none_of_the_owners_environment_beyond_an_allowlist(self):
        # a demo naming OPENROUTER_API_KEY as a key variable, or HTTPS_PROXY as its URL variable, must find them EMPTY
        self.go()
        env = self.calls[0]["env"]
        self.assertNotIn("OPENROUTER_API_KEY", env)
        self.assertNotIn("HTTPS_PROXY", env)
        self.assertNotIn("GITHUB_TOKEN", env)
        for name in ("UV_PUBLISH_TOKEN", "UV_INDEX_PRIVATE_PASSWORD", "UV_ENV_FILE"):   # uv's secret/loader variables are NOT a prefix pass
            self.assertNotIn(name, env)
        self.assertEqual(env["SSL_CERT_FILE"], "certs.pem")
        self.assertEqual(env["PATH"], "x")
        self.assertEqual(env["UV_CACHE_DIR"], "uvcache")   # uv needs its own variables to find its cache
        self.assertEqual(env["TARGET_API_URL"], URL)
        self.assertIn("127.0.0.1", env["NO_PROXY"])
        declared = {"TARGET_API_URL", "DEMO_REP1_KEY", "DEMO_MGR_KEY", "PYTHONUTF8", "NO_PROXY"}
        self.assertEqual(set(env) - declared, {"PATH", "UV_CACHE_DIR", "SSL_CERT_FILE"})

    def test_the_4xx_is_read_on_the_error_line_only_never_in_the_apps_own_response_text(self):
        # a 5xx whose body quotes a 4xx, and a 425 (retried by Mockuper like 408/429), are not the app refusing the demo's row
        body = "erro: POST /api/leads falhou (HTTP 502)\n  onde: resposta: upstream said (HTTP 401) denied\n  como corrigir: x\n"
        self.assertEqual(self.go(runner=self.runner(code=6, stderr=body))["result"], "skipped")
        self.assertEqual(self.go(runner=self.runner(code=6, stderr="erro: POST /x falhou (HTTP 425)\n"))["result"], "skipped")

    def test_two_tables_of_one_route_share_its_count_and_a_trailing_slash_does_not_hide_the_route(self):
        two = {"Lead": ("/api/leads/", ["rep1", "rep1"]), "LeadNote": ("/api/leads/", ["mgr"])}   # the config spells the route with a slash
        original = self.runner(made=two)

        def one_lost(args, env, cwd, timeout):
            out = original(args, env, cwd, timeout)
            self.store["/api/leads"] -= 1   # 3 created, the app shows 2 more rows: NOT enough for the 3 rows of the two tables together
            return out
        result = self.go(runner=one_lost)
        self.assertEqual(result["result"], "skipped")   # the trailing slash did not make the route "unchecked": it was counted ...
        self.assertTrue(any("sees 2 new row(s) of the 3 created for Lead, LeadNote" in line for line in result["feedback"]), result["feedback"])

    def test_no_time_left_for_the_count_reads_is_a_skip_not_a_slow_ladder(self):
        from unittest import mock
        with mock.patch.object(pop, "COUNT_BUDGET_SECONDS", -1):
            result = self.go()
        self.assertEqual(result["result"], "skipped")
        self.assertIn("no route's count could be read back", result["detail"])

    def test_data_that_violates_the_schema_is_a_fail_too(self):
        self.assertEqual(self.go(runner=self.runner(code=5, stderr="erro: violação de unicidade")) ["result"], "fail")

    def test_every_other_exit_code_says_nothing_about_the_pack_and_only_skips_the_rung(self):
        for code in (1, 2, 3, 4, 137):
            result = self.go(runner=self.runner(code=code, stderr=f"erro: falha {code}\n"))
            self.assertEqual(result["result"], "skipped", code)
            self.assertTrue(result["feedback"][0].startswith("(warning) the demo was not loaded"), result["feedback"])

    def test_no_count_that_confirms_the_rows_is_a_skipped_rung_never_a_rejection(self):
        # the reader goes through the same read rules as everyone: "the count did not grow" may be a read rule, not a lost row
        result = self.go(runner=self.runner(lie=True))
        self.assertEqual(result["result"], "skipped")
        self.assertIn("did not confirm", result["detail"])
        self.assertIn("(warning) demo load - /api/leads: the reader sees 0 new row(s) of the 3 created for Lead", result["feedback"][0])

    def test_a_count_that_grew_by_less_on_one_route_is_a_note_when_another_route_confirms(self):
        store = self.store
        original = self.runner()

        def partial(args, env, cwd, timeout):
            code, out, err = original(args, env, cwd, timeout)
            store["/api/leads"] -= 2    # an owner-scoped route shows the reader only one of the three new rows
            return code, out, err
        result = self.go(runner=partial)
        self.assertEqual(result["result"], "pass")
        self.assertIn("1 note(s)", result["detail"])
        self.assertTrue(any("/api/leads: the reader sees 1 new row(s) of the 3 created" in line for line in result["feedback"]))

    # ---- an owner-scoped route: the reader cannot count it, the authors can read their rows back (ratings, REG: populate rung) ----

    def hidden_leads(self, owners=("rep1", "rep1", "mgr"), **kw):
        """A run whose only table lives on a route the reader's count never sees grow (an owner-scoped read rule)."""
        return self.runner(made={"Lead": ("/api/leads", list(owners))}, lie=True, **kw)

    def test_an_owner_scoped_route_is_proved_by_reading_the_rows_back_as_the_identity_that_created_them(self):
        self.can_read = lambda key, path: True
        result = self.go(runner=self.hidden_leads(urls=True))
        self.assertEqual(result["result"], "pass", result)
        self.assertIn("1 note(s)", result["detail"])
        summary = json.loads((self.run / "populate" / "summary.json").read_text(encoding="utf-8"))
        self.assertEqual(summary["countsConfirmed"], 1)
        self.assertEqual(summary["countsChecked"]["/api/leads"], {"table": "Lead", "before": 2, "after": 2, "created": 3, "readBack": 3})
        self.assertTrue(any("read back one by one by the identity that created them" in line for line in result["feedback"]), result["feedback"])
        # each row is read with the key of ITS creator, at the row's own URL; the sample takes one row of every creator in turn
        self.assertEqual(self.reads, [(KEYS["demo-rep1"], "/api/leads/item-0"), (KEYS["demo-mgr"], "/api/leads/item-2"),
                                      (KEYS["demo-rep1"], "/api/leads/item-1")])
        self.assertIn("so 3 of them were read back one by one", " ".join(result["feedback"]))

    def test_without_a_recorded_url_the_row_is_read_at_route_slash_remote_id(self):
        self.can_read = lambda key, path: True
        self.go(runner=self.hidden_leads(owners=("rep1",)))
        self.assertEqual(self.reads, [(KEYS["demo-rep1"], "/api/leads/Lead-0")])

    def test_one_row_that_cannot_be_read_back_proves_nothing_and_the_rung_stays_skipped(self):
        self.can_read = lambda key, path: not path.endswith("item-1")
        result = self.go(runner=self.hidden_leads(urls=True))
        self.assertEqual(result["result"], "skipped")
        self.assertIn("did not confirm", result["detail"])
        self.assertIn("a read rule may hide the rest", result["feedback"][0])
        summary = json.loads((self.run / "populate" / "summary.json").read_text(encoding="utf-8"))
        self.assertEqual(summary["countsConfirmed"], 0)
        self.assertNotIn("readBack", summary["countsChecked"]["/api/leads"])

    def test_only_the_first_rows_of_a_route_are_read_back(self):
        self.can_read = lambda key, path: True
        self.go(runner=self.hidden_leads(owners=("rep1",) * 5, urls=True))
        self.assertEqual(len(self.reads), pop.READ_BACK_SAMPLE)
        self.assertEqual([path for _, path in self.reads], ["/api/leads/item-0", "/api/leads/item-1", "/api/leads/item-2"])

    def test_nothing_is_read_back_when_the_count_already_proves_the_rows(self):
        self.can_read = lambda key, path: True
        self.assertEqual(self.go()["result"], "pass")
        self.assertEqual(self.reads, [])

    def test_a_row_with_no_creator_or_no_key_cannot_be_read_back(self):
        self.can_read = lambda key, path: True
        result = self.go(runner=self.hidden_leads(owners=(None,)))   # the run recorded no identity for the row
        self.assertEqual(result["result"], "skipped")
        self.assertEqual(self.reads, [])

    def test_no_time_left_stops_the_read_backs_and_proves_nothing(self):
        from unittest import mock
        clock = [1000.0]

        def slow(key, path):
            clock[0] += 1000   # the first read burns the whole count budget
            return True
        self.can_read = slow
        with mock.patch.object(pop.time, "monotonic", lambda: clock[0]):
            result = self.go(runner=self.hidden_leads(urls=True))
        self.assertEqual(result["result"], "skipped")
        self.assertEqual(len(self.reads), 1)

    def test_a_read_back_never_leaves_a_key_in_a_file(self):
        self.can_read = lambda key, path: True
        self.go(runner=self.hidden_leads(urls=True))
        for name, text in self.files_text().items():
            for key in KEYS.values():
                self.assertNotIn(key, text, name)

    def test_a_route_the_config_spells_with_a_trailing_slash_is_still_read_back(self):
        self.can_read = lambda key, path: True
        result = self.go(runner=self.runner(made={"Lead": ("/api/leads/", ["rep1", "mgr"])}, lie=True, urls=True))
        self.assertEqual(result["result"], "pass", result)
        self.assertEqual(len(self.reads), 2)

    def test_readback_records_how_many_rows_were_read_not_how_many_were_created(self):
        self.can_read = lambda key, path: True
        self.go(runner=self.hidden_leads(owners=("rep1",) * 5, urls=True))
        summary = json.loads((self.run / "populate" / "summary.json").read_text(encoding="utf-8"))
        self.assertEqual(summary["countsChecked"]["/api/leads"]["created"], 5)
        self.assertEqual(summary["countsChecked"]["/api/leads"]["readBack"], pop.READ_BACK_SAMPLE)

    def test_only_the_rows_of_the_hidden_route_are_read_back(self):
        self.can_read = lambda key, path: True
        original = self.runner(made={"Note": ("/api/notes", ["mgr", "mgr"]), "Lead": ("/api/leads", ["rep1", "rep1", "mgr"])}, urls=True)

        def hide_leads(args, env, cwd, timeout):
            out = original(args, env, cwd, timeout)
            self.store["/api/leads"] -= 3   # the notes are counted fine; the leads are hidden from the reader
            return out
        result = self.go(runner=hide_leads)
        self.assertEqual(result["result"], "pass", result)
        self.assertTrue(self.reads)
        self.assertTrue(all(path.startswith("/api/leads/") for _, path in self.reads), self.reads)

    def test_the_sample_meets_every_creator_before_it_meets_one_twice(self):
        self.can_read = lambda key, path: True
        self.go(runner=self.hidden_leads(owners=("rep1", "rep1", "rep1", "rep1", "mgr"), urls=True))
        self.assertIn(KEYS["demo-mgr"], [key for key, _ in self.reads])
        self.assertEqual(len(self.reads), pop.READ_BACK_SAMPLE)

    def test_a_sample_smaller_than_it_should_be_because_rows_have_no_creator_proves_nothing(self):
        self.can_read = lambda key, path: True
        # 5 rows, 4 of them with no recorded creator: one readable row must not turn the whole route green
        result = self.go(runner=self.hidden_leads(owners=(None, None, None, None, "rep1"), urls=True))
        self.assertEqual(result["result"], "skipped")
        self.assertEqual(self.reads, [])

    def test_slow_read_backs_never_starve_the_counts_of_the_other_routes(self):
        from unittest import mock
        clock = [1000.0]

        def slow(key, path):
            clock[0] += 1000   # every read burns the whole budget
            return True
        self.can_read = slow
        made = {"Lead": ("/api/leads", ["rep1", "rep1"]), "Note": ("/api/notes", ["mgr", "mgr"])}
        with mock.patch.object(pop.time, "monotonic", lambda: clock[0]):
            self.go(runner=self.runner(made=made, lie=True, urls=True))
        summary = json.loads((self.run / "populate" / "summary.json").read_text(encoding="utf-8"))
        self.assertEqual(summary["countsUnchecked"], [])           # both counts were read before any read-back started
        self.assertEqual(sorted(summary["countsChecked"]), ["/api/leads", "/api/notes"])

    def test_a_failed_read_back_names_the_row_that_was_not_returned(self):
        self.can_read = lambda key, path: not path.endswith("item-1")
        result = self.go(runner=self.hidden_leads(urls=True))
        self.assertIn("reading a row back as its own author at /api/leads/item-1 did not return the row either", result["feedback"][0])

    def test_once_the_read_budget_is_spent_no_other_route_is_read_at_all(self):
        clock = [1000.0]

        def slow(key, path):
            clock[0] += 1000   # the first read burns the whole read budget
            return True
        self.can_read = slow
        made = {"Lead": ("/api/leads", ["rep1"]), "Note": ("/api/notes", ["mgr"])}
        with mock.patch.object(pop.time, "monotonic", lambda: clock[0]):
            result = self.go(runner=self.runner(made=made, lie=True, urls=True))
        self.assertEqual(len(self.reads), 1, self.reads)           # /api/leads only: the budget is checked BEFORE a read, never after
        self.assertEqual(result["result"], "pass", result)         # the first route was proved by its single read

    def test_slow_counts_do_not_eat_the_read_backs_budget(self):
        clock = [1000.0]

        class Slow(dict):
            def get(self, k, d=None):
                clock[0] += 30   # every count read takes 30 s: the counts together outlast their own 45 s budget
                return super().get(k, d)
        self.store = Slow(self.store)
        self.can_read = lambda key, path: True
        made = {"Lead": ("/api/leads", ["rep1"]), "Note": ("/api/notes", ["mgr"])}
        with mock.patch.object(pop.time, "monotonic", lambda: clock[0]):
            result = self.go(runner=self.runner(made=made, lie=True, urls=True))
        self.assertEqual(result["result"], "pass", result)
        self.assertEqual(len(self.reads), 2, self.reads)           # the read-backs started a budget of their own AFTER the last count

    def test_the_sample_meets_every_table_of_a_shared_route(self):
        self.can_read = lambda key, path: True
        made = {"Lead": ("/api/leads", ["rep1"] * 4), "Note": ("/api/leads", ["rep1"] * 2)}   # two tables, one route, one creator
        self.go(runner=self.runner(made=made, lie=True))
        self.assertTrue(any("Note-" in path for _, path in self.reads), self.reads)

    def test_a_plus_in_a_recorded_query_is_not_turned_into_a_percent_2b(self):
        url = "/r/a:b@c?x=a+b,c;d"
        self.assertEqual(pop._item_path("/r", {"delete": url}), url)

    def test_the_default_read_is_a_get_that_must_answer_200(self):
        from unittest import mock
        import npdev_pack_probe
        with mock.patch.object(npdev_pack_probe, "http_call", return_value=(200, {"id": "1"})) as call:
            self.assertTrue(pop.default_read(URL, "k", "/api/leads/1"))
            call.assert_called_once_with(URL, "k", "GET", "/api/leads/1", None)
        with mock.patch.object(npdev_pack_probe, "http_call", return_value=(404, {"id": "1"})):
            self.assertFalse(pop.default_read(URL, "k", "/api/leads/1"))
        # a 200 that carries no row (an empty body, a list: some other route answering) proves nothing
        page = {"content": [], "totalElements": 0, "page": 0}   # a list route answering a query with an empty page
        for payload in ({}, [], [{"id": "1"}], None, "ok", page):
            with mock.patch.object(npdev_pack_probe, "http_call", return_value=(200, payload)):
                self.assertFalse(pop.default_read(URL, "k", "/api/leads/1"), payload)

    def test_a_url_the_client_cannot_send_or_a_dropped_connection_is_no_row_and_never_an_exception(self):
        from unittest import mock
        import http.client
        import npdev_pack_probe
        for error in (OSError("refused"), http.client.InvalidURL("URL can't contain control characters"),
                      http.client.BadStatusLine("x"), UnicodeEncodeError("ascii", "é", 0, 1, "ordinal not in range")):
            with mock.patch.object(npdev_pack_probe, "http_call", side_effect=error):
                self.assertFalse(pop.default_read(URL, "k", "/api/leads/Rua Nova 1é"), error)

    def test_a_reader_that_raises_proves_nothing_and_the_rung_still_writes_its_evidence(self):
        def boom(key, path):
            raise RuntimeError("the app went away")
        self.can_read = boom
        result = self.go(runner=self.hidden_leads(urls=True))
        self.assertEqual(result["result"], "skipped")
        self.assertTrue((self.run / "populate" / "summary.json").is_file())

    def test_the_row_url_is_the_recorded_one_only_when_it_is_a_local_path(self):
        self.assertEqual(pop._item_path("/api/x/", {"delete": "/api/x/9", "remote_id": "1"}), "/api/x/9")
        self.assertEqual(pop._item_path("/api/x/", {"delete": "http://evil.example/9", "remote_id": "a b"}), "/api/x/a%20b")
        self.assertEqual(pop._item_path("/api/x", {"delete": None, "remote_id": 7}), "/api/x/7")
        self.assertIsNone(pop._item_path("/api/x", {"delete": None, "remote_id": ""}))
        self.assertIsNone(pop._item_path("/api/x", {"delete": None, "remote_id": True}))
        self.assertIsNone(pop._item_path("/api/x", {}))
        # Mockuper puts raw values in a path: a space or an accent is encoded here, an existing %XX is kept
        self.assertEqual(pop._item_path("/r", {"delete": "/r/Rua Nova 1é"}), "/r/Rua%20Nova%201%C3%A9")
        self.assertEqual(pop._item_path("/r", {"delete": "/r/a%20b?x=1&y=2"}), "/r/a%20b?x=1&y=2")
        # a relative url, or one that names another host inside it, is not trusted: the row is read at route/remote_id
        self.assertEqual(pop._item_path("/api/x", {"delete": "api/x/9", "remote_id": "9"}), "/api/x/9")
        self.assertEqual(pop._item_path("/api/x", {"delete": "/go?next=http://e.example/9", "remote_id": 1}), "/api/x/1")
        # a slash inside an id must not become a path step
        self.assertEqual(pop._item_path("/api/x", {"remote_id": "a/../b"}), "/api/x/a%2F..%2Fb")

    def test_more_new_rows_than_created_is_a_note_not_a_failure(self):
        store = self.store
        original = self.runner()

        def extra(args, env, cwd, timeout):
            code, out, err = original(args, env, cwd, timeout)
            store["/api/notes"] += 4    # a flow of the pack adds rows of its own
            return code, out, err
        result = self.go(runner=extra)
        self.assertEqual(result["result"], "pass")
        self.assertTrue(any("4 more new row(s) of Note than Mockuper created" in line for line in result["feedback"]), result["feedback"])

    def test_rows_created_as_an_identity_the_demo_does_not_declare_are_a_fail(self):
        result = self.go(runner=self.runner(stranger=True))
        self.assertEqual(result["result"], "fail")
        self.assertIn("ghost", result["detail"])
        self.assertTrue(result["feedback"][0].startswith("demo/identities.json - Mockuper created rows as ['ghost']"), result["feedback"])
        self.assertIn("name the same identities", result["feedback"][0])

    def test_a_run_that_created_nothing_is_not_a_pass(self):
        result = self.go(runner=self.runner(made={}))
        self.assertEqual(result["result"], "fail")
        self.assertIn("created nothing", result["detail"])

    def test_a_route_the_app_cannot_count_is_a_note_when_another_route_confirms_and_a_skip_when_none_does(self):
        self.store["/api/notes"] = None   # GET answers something the counter cannot read (the reader may lack the grant)
        result = self.go()
        self.assertEqual(result["result"], "pass")
        self.assertIn("the count of Note could not be read back", result["detail"])
        self.store.update({"/api/leads": None})
        result = self.go(runner=self.runner(made={"Note": ("/api/notes", ["mgr"])}))
        self.assertEqual(result["result"], "skipped")
        self.assertIn("no route's count could be read back", result["detail"])

    def test_no_mockuper_a_dead_app_and_a_timeout_are_skipped_never_failed(self):
        def no_command(*a, **k):
            raise pop.PopulateUnavailable("Mockuper did not finish inside the 180 s budget")
        self.assertEqual(self.go(runner=no_command)["result"], "skipped")

        def dead(base, key):
            raise ConnectionRefusedError("down")
        self.assertEqual(self.go(fetch=dead)["result"], "skipped")
        self.assertEqual(self.go(fetch=lambda base, key: b"not json")["result"], "skipped")
        result = pop.populate(self.demo, self.run, URL, dict(KEYS), fetch=lambda b, k: b"{}", count=lambda *a: None,
                              runner=no_command, environ={}, which=lambda n: None)
        self.assertEqual(result["result"], "skipped")
        self.assertIn("NPDEV_MOCKUPER_CMD", result["detail"])

    def test_only_routes_that_can_be_created_and_listed_are_counted(self):
        self.assertEqual(pop.creatable_paths(API_DOCS), ["/api/leads", "/api/notes"])
        self.assertEqual(pop.creatable_paths({}), [])



class EvidencePageTest(unittest.TestCase):
    """The page the workshop writes (and the public pack pages reuse) for the demo's counts."""

    def page(self, counts):
        demo = {"line": "12 row(s) in 2 table(s) by 1 identity, 0 refusals", "countsChecked": counts, "byIdentity": {"user": 12}}
        return evidence.render("ratings", "1.0.1", "20261221-000000", "d", {"status": "populated", "steps": []}, [], None, [], [],
                               {"rung": "populated", "line": "x", "warnings": []}, demo)

    def test_a_route_proved_by_reading_rows_back_is_ok_and_says_how(self):
        html = self.page({"/api/r": {"table": "Rating", "before": 0, "after": 0, "created": 10, "readBack": 3}})
        self.assertIn("<td class=ok>0 <span class=muted>(a read rule hides the rest; 3 row(s) read back by their author)</span></td>", html)

    def test_a_route_whose_count_grew_by_less_and_was_not_read_back_stays_bad(self):
        html = self.page({"/api/q": {"table": "Q", "before": 0, "after": 1, "created": 2}})
        self.assertIn("<td class=bad>1</td>", html)
        self.assertNotIn("read back", html)

    def test_a_read_back_of_zero_rows_or_a_boolean_is_not_a_proof(self):
        for value in (0, True, None, "3"):
            html = self.page({"/api/q": {"table": "Q", "before": 0, "after": 1, "created": 2, "readBack": value}})
            self.assertIn("<td class=bad>1</td>", html, value)

    def test_a_route_whose_count_grew_by_exactly_what_was_created_is_ok_with_no_note(self):
        html = self.page({"/api/q": {"table": "Q", "before": 2, "after": 5, "created": 3}})
        self.assertIn("<td class=ok>5</td>", html)


if __name__ == "__main__":
    unittest.main()
