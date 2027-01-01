"""npdev_ai_config + `npdev ai`: one schema for both layers, mine wins, cross-references on the merged view."""
from __future__ import annotations

import argparse
import contextlib
import io
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import npdev_ai  # noqa: E402
import npdev_ai_config as aicfg  # noqa: E402


def shipped() -> dict:
    return json.loads(aicfg.SHIPPED_PATH.read_text(encoding="utf-8"))


def mine(**sections) -> dict:
    return {"schemaVersion": aicfg.SCHEMA_VERSION, **sections}


class ShippedCatalogueTests(unittest.TestCase):
    def test_shipped_catalogue_validates_against_the_schema_and_itself(self):
        self.assertTrue(aicfg.SCHEMA_PATH.is_file())
        self.assertEqual(aicfg.schema_errors(shipped(), "shipped"), [])
        config = aicfg.load(use_mine=False)
        self.assertEqual(aicfg.semantic_errors(config), [])

    def test_the_review_pack_keeps_no_private_vendor_table(self):
        """AIP-1 1.4: the external review reads vendors from the one catalogue, not a table of its own."""
        source = (Path(__file__).resolve().parents[2] / "scripts" / "external-review" / "build-review-pack.py")
        text = source.read_text(encoding="utf-8")
        self.assertNotIn("VENDOR_PRESETS", text)
        self.assertIn("import npdev_ai_config", text)

    def test_every_binding_resolves_to_a_free_or_local_preset(self):
        # owner decision 2026-10-19: no paid spend by default -- a shipped binding never lands on a paid model
        config = aicfg.load(use_mine=False)
        for feature, names in config.bindings.items():
            for name in names:
                preset = config.preset(name)
                self.assertFalse(config.is_paid(preset["provider"], preset["model"]), (feature, name))

    def test_no_key_shaped_value_anywhere_in_the_catalogue(self):
        self.assertNotRegex(aicfg.SHIPPED_PATH.read_text(encoding="utf-8"), r"(sk-|nvapi-|AIza|ghp_)[A-Za-z0-9]{8,}")

    def test_key_env_var_convention(self):
        self.assertEqual(aicfg.key_env_var("lmstudio-desk"), "NPDEV_EXTERNALAI_LMSTUDIO_DESK_API_KEY")

    def test_a_provider_never_claims_free_what_its_own_facts_price(self):
        """kind and price never contradict each other. (A provider that ends its free tier, as Cerebras did in 2026-07,
        cannot be caught offline: that is what re-reading its pricing page is for.) A free or local provider ships no
        model priced above zero; a paid one
        ships none priced at zero."""
        config = aicfg.load(use_mine=False)
        for provider in config.active_providers():
            for model in config.models_of(provider["id"], include_inactive=True):
                price = model.get("price") or {}
                label = f"{provider['id']}/{model['id']}"
                if provider["kind"] == "paid":
                    self.assertFalse(price and price.get("in") == 0 and price.get("out") == 0, label)
                else:
                    self.assertEqual([v for v in (price.get("in"), price.get("out")) if v], [], label)

    def test_on_a_free_suffix_provider_every_shipped_model_is_one_the_guard_counts_as_free(self):
        """OpenRouter, Kilo and Z.ai are free only for some model ids (freeModelSuffix). A shipped model, or the
        default one, that the spend guard would call paid is a price-zero entry that is really billed."""
        config = aicfg.load(use_mine=False)
        for provider in config.active_providers():
            if not provider.get("freeModelSuffix") or provider["kind"] == "paid":
                continue
            ids = [m["id"] for m in config.models_of(provider["id"], include_inactive=True)]
            self.assertIn(provider["defaultModel"], ids)
            for model_id in ids:
                self.assertFalse(config.is_paid(provider["id"], model_id), f"{provider['id']}/{model_id}")

    def test_every_shipped_provider_says_whether_it_trains_on_prompts(self):
        """A provider that is silent is "unknown" and counts as "may train": say it in the catalogue so the answer is a
        decision someone read, not a default. A local provider keeps prompts on this machine, so it is never true."""
        config = aicfg.load(use_mine=False)
        for provider in config.active_providers():
            self.assertIn("trainsOnPrompts", provider, provider["id"])
            self.assertTrue(provider["trainsOnPrompts"] in (True, False, "unknown"), provider["id"])
            if provider["kind"] == "local":
                self.assertIs(provider["trainsOnPrompts"], False, provider["id"])
        # the free tiers whose own terms say they use prompts (Google's free tier, Kilo's free models)
        self.assertIs(config.trains_on_prompts("gemini"), True)
        self.assertIs(config.trains_on_prompts("kilo"), True)   # Kilo's /models marks every free model mayTrainOnYourPrompts (2026-12-07)

    def test_mistral_has_no_free_api_tier_so_it_is_paid_unpriced_and_in_no_free_fallback_chain(self):
        """Mistral's Free mode includes only Vibe usage: an API call answers HTTP 402 (code 2314). Owner, 2026-12-20: not used.
        Paid means refused without an opt-in; an UNKNOWN price means a monthly cap refuses it instead of counting it as free;
        and no preset of a free chain may send a call to it (every such call would be a wasted request)."""
        config = aicfg.load(use_mine=False)
        self.assertTrue(config.is_paid("mistral", "mistral-small-latest"))
        self.assertEqual(config.price("mistral", "mistral-small-latest"), (None, None))
        self.assertEqual(config.trains_on_prompts("mistral"), "unknown")
        for name, preset in config.presets.items():
            self.assertNotEqual(preset.get("provider"), "mistral", name)

    def test_kilo_is_called_only_through_its_rotating_free_alias_and_only_for_synthetic_data(self):
        """Kilo rotates its free ids without notice (one added on 2026-12-06 was gone a day later), so the catalogue ships the
        ONE stable alias Kilo itself rotates over its free models, never a concrete id; the alias has no ':free' suffix, so
        the free guard needs it listed; and the provider is synthetic-only because every free Kilo model may train on prompts."""
        config = aicfg.load(use_mine=False)
        self.assertEqual([m["id"] for (pid, _), m in config.models.items() if pid == "kilo"], ["kilo-auto/free"])
        self.assertEqual(config.provider("kilo")["defaultModel"], "kilo-auto/free")
        self.assertEqual(config.preset("keyless")["model"], "kilo-auto/free")
        self.assertGreaterEqual(config.preset("keyless")["maxTokens"], 1024)   # the alias may route to a reasoning model
        self.assertFalse(config.is_paid("kilo", "kilo-auto/free"))
        self.assertTrue(config.is_paid("kilo", "vendor/some-model"))           # anything else on a ':free' provider is billed
        self.assertTrue(config.synthetic_only("kilo"))
        self.assertIs(config.trains_on_prompts("kilo"), True)

    def test_freellmapi_is_a_registered_laboratory_gateway_never_a_default_never_discovered(self):
        """D28 (owner, 2026-12-16): the third-party gateway is in the catalogue so `--provider freellmapi` is allowlisted for the
        bench, but it stays a laboratory tool: loopback only, synthetic data only, not an app vendor, reached by NO shipped preset
        or binding, and absent from the discovery's list of known local servers (an automatic probe of /v1/models would flood
        the catalogue with hundreds of models)."""
        import npdev_ai_discovery
        config = aicfg.load(use_mine=False)
        provider = config.provider("freellmapi")
        self.assertEqual(provider["baseUrl"], "http://127.0.0.1:3001/v1")           # loopback: the gateway has no multi-user login
        self.assertEqual(provider["kind"], "free")                                    # not "local": the models live at hosted providers
        self.assertTrue(config.synthetic_only("freellmapi"))
        self.assertEqual(config.trains_on_prompts("freellmapi"), "unknown")
        self.assertFalse(provider["appVendor"])                                        # a deployed app cannot reach a loopback address
        self.assertEqual([m["id"] for (pid, _), m in config.models.items() if pid == "freellmapi"], ["auto"])
        self.assertEqual([p["name"] for p in config.presets.values() if p["provider"] == "freellmapi"], [])
        self.assertNotIn(3001, {s["port"] for s in npdev_ai_discovery.KNOWN_LOCAL_SERVERS})

    def test_no_shipped_binding_or_fallback_reaches_a_keyless_hosted_provider(self):
        """Design rule (2026-12-06): a prompt leaves the machine only for a provider the user keyed. A keyless hosted
        gateway (Kilo) answers anyone, so it is a preset to choose, never a default or a silent fallback."""
        config = aicfg.load(use_mine=False)
        keyless_hosted = {p["id"] for p in config.active_providers() if p["kind"] == "free" and not p["needsKey"]}
        for feature, names in config.bindings.items():
            stack, seen = list(names), set()
            while stack:
                name = stack.pop()
                if name in seen:
                    continue
                seen.add(name)
                preset = config.preset(name)
                self.assertNotIn(preset["provider"], keyless_hosted, f"{feature} -> {name}")
                stack.extend(preset.get("fallback") or [])


class ShippedChainTests(unittest.TestCase):
    def chain(self, name):
        config = aicfg.load(use_mine=False)
        order, stack = [], [name]
        while stack:
            current = stack.pop(0)
            if current not in order:
                order.append(current)
                stack = list(config.preset(current).get("fallback") or []) + stack
        return [config.preset(n)["provider"] for n in order]

    def test_the_fast_chain_spreads_over_distinct_free_providers(self):
        """The point of a chain is a quota each: two targets on one provider share the limit that just ran out."""
        providers = self.chain("fast")
        self.assertEqual(len(providers), len(set(providers)), providers)
        # five doors again since 2026-12-21: Mistral has no free API (HTTP 402 / code 2314) and left the chain on 12-20;
        # Requesty's free gemma-4-31b-it took its place (Inception, once a candidate, ends its API on 2026-12-28)
        self.assertGreaterEqual(len(providers), 5, providers)

    def test_the_deep_chain_has_a_second_door_to_the_same_strong_model(self):
        providers = self.chain("deep")
        self.assertEqual(providers[:2], ["nvidia", "openrouter"])


class LayeringTests(unittest.TestCase):
    def test_mine_overrides_only_the_fields_it_sets_and_says_so(self):
        overlay = mine(providers=[{"id": "gemini", "baseUrl": "https://proxy.example/v1"}])
        config = aicfg.merge(shipped(), overlay)
        self.assertEqual(config.providers["gemini"]["baseUrl"], "https://proxy.example/v1")
        self.assertEqual(config.providers["gemini"]["kind"], "free")
        origin = config.origin[("providers", "gemini")]
        self.assertEqual(origin["source"], "overridden")
        self.assertEqual(list(origin["overrides"]), ["baseUrl"])
        self.assertEqual(origin["overrides"]["baseUrl"]["shipped"],
                         "https://generativelanguage.googleapis.com/v1beta/openai")

    def test_setting_a_field_to_its_shipped_value_is_not_an_override(self):
        config = aicfg.merge(shipped(), mine(providers=[{"id": "groq", "kind": "free"}]))
        self.assertEqual(config.origin[("providers", "groq")]["source"], "shipped")

    def test_monthly_cap_defaults_to_ten_dollars_and_null_turns_it_off(self):
        self.assertEqual(aicfg.merge(shipped()).spend["monthlyCapUsd"], 10.0)
        self.assertEqual(aicfg.merge(shipped(), mine(spend={"monthlyCapUsd": 3})).spend["monthlyCapUsd"], 3)
        self.assertIsNone(aicfg.merge(shipped(), mine(spend={"monthlyCapUsd": None})).spend["monthlyCapUsd"])

    def test_a_new_local_provider_with_its_own_model_and_preset(self):
        overlay = mine(
            providers=[{"id": "lmstudio-desk", "name": "LM Studio on the desk", "kind": "local",
                        "protocol": "openai-chat", "baseUrl": "http://192.168.1.20:1234/v1",
                        "authStyle": "none", "needsKey": False, "keyEnvVar": None}],
            models=[{"provider": "lmstudio-desk", "id": "qwen3-coder-30b", "effortLevels": []}],
            presets=[{"name": "desk", "provider": "lmstudio-desk", "model": "qwen3-coder-30b"}],
            bindings={"prompter": ["desk", "deep"]})
        config = aicfg.merge(shipped(), overlay)
        self.assertEqual(aicfg.semantic_errors(config), [])
        self.assertEqual(config.origin[("providers", "lmstudio-desk")]["source"], "mine")
        self.assertEqual(config.binding("prompter"), ["desk", "deep"])
        self.assertEqual(config.origin[("bindings", "prompter")]["source"], "overridden")

    def test_disabling_a_provider_makes_its_presets_unavailable_not_invalid(self):
        config = aicfg.merge(shipped(), mine(providers=[{"id": "gemini", "disabled": True}]))
        self.assertEqual(aicfg.semantic_errors(config), [])
        self.assertIn("disabled", config.preset_problem("fast"))
        self.assertNotIn("gemini", [p["id"] for p in config.active_providers()])

    def test_mine_cannot_declare_protocols(self):
        with self.assertRaises(aicfg.AiConfigError):
            aicfg.merge(shipped(), mine(protocols=[{"id": "x", "description": "y"}]))

    def test_duplicate_entry_in_one_file_is_refused(self):
        with self.assertRaises(aicfg.AiConfigError):
            aicfg.merge(shipped(), mine(presets=[{"name": "a"}, {"name": "a"}]))


class CrossReferenceTests(unittest.TestCase):
    def errors(self, overlay: dict) -> str:
        return "\n".join(aicfg.semantic_errors(aicfg.merge(shipped(), overlay)))

    def test_preset_naming_an_unknown_model_fails(self):
        self.assertIn("unknown model gemini/nope",
                      self.errors(mine(presets=[{"name": "x", "provider": "gemini", "model": "nope"}])))

    def test_unimplemented_protocol_fails_with_the_supported_list(self):
        text = self.errors(mine(providers=[{"id": "groq", "protocol": "bedrock"}]))
        self.assertIn("'bedrock' is not implemented", text)
        self.assertIn("anthropic-messages, gemini-native, openai-chat", text)

    def test_key_rules(self):
        self.assertIn("needsKey must be true", self.errors(mine(providers=[{"id": "groq", "authStyle": "none"}])))
        self.assertIn("keyEnvVar must be", self.errors(mine(providers=[{"id": "groq", "keyEnvVar": "NPDEV_EXTERNALAI_X_API_KEY"}])))

    def test_trains_on_prompts_takes_true_false_or_unknown_and_a_missing_one_is_unknown_or_false_for_local(self):
        self.assertIn("trainsOnPrompts must be true, false or", self.errors(mine(providers=[{"id": "groq", "trainsOnPrompts": "maybe"}])))
        self.assertIn("trainsOnPrompts must be true, false or", self.errors(mine(providers=[{"id": "groq", "trainsOnPrompts": 1}])))
        self.assertEqual(self.errors(mine(providers=[{"id": "groq", "trainsOnPrompts": False}])), "")
        added = mine(providers=[
            {"id": "hosted-x", "name": "Hosted X", "kind": "free", "protocol": "openai-chat", "baseUrl": "https://x.example/v1",
             "authStyle": "bearer", "needsKey": True, "keyEnvVar": "NPDEV_EXTERNALAI_HOSTED_X_API_KEY"},
            {"id": "box-y", "name": "Box Y", "kind": "local", "protocol": "openai-chat", "baseUrl": "http://localhost:1/v1",
             "authStyle": "none", "needsKey": False, "keyEnvVar": None}])
        config = aicfg.merge(shipped(), added)
        self.assertEqual(aicfg.semantic_errors(config), [])
        self.assertEqual(config.trains_on_prompts("hosted-x"), "unknown")
        self.assertIs(config.trains_on_prompts("box-y"), False)

    def test_a_keyless_hosted_provider_must_be_synthetic_only_and_a_local_one_need_not_be(self):
        hosted = {"id": "open-gw", "name": "Open gateway", "kind": "free", "protocol": "openai-chat", "baseUrl": "https://gw.example/v1",
                  "authStyle": "none", "needsKey": False, "keyEnvVar": None}
        self.assertIn("must say", self.errors(mine(providers=[hosted])))
        self.assertEqual(self.errors(mine(providers=[{**hosted, "dataUse": "synthetic-only"}])), "")
        local = {**hosted, "id": "box", "kind": "local", "baseUrl": "http://localhost:8080/v1"}
        self.assertEqual(self.errors(mine(providers=[local])), "")
        loopback_free = {**hosted, "id": "loop", "baseUrl": "http://127.0.0.1:9000/v1"}   # a hosted-kind entry on this machine is not "anyone"
        self.assertEqual(self.errors(mine(providers=[loopback_free])), "")

    def test_only_a_synthetic_feature_may_be_bound_to_a_synthetic_only_provider(self):
        self.assertIn("takes synthetic data only", self.errors(mine(bindings={"prompter": ["keyless"]})))
        self.assertIn("takes synthetic data only", self.errors(mine(bindings={"review": ["deep"]},
                                                                      presets=[{"name": "deep", "fallback": ["fast", "keyless"]}])))
        self.assertIn("takes synthetic data only", self.errors(mine(bindings={"app:shop": ["keyless"]})))
        self.assertEqual(self.errors(mine(bindings={"bench": ["keyless"]})), "")   # the positive control: bench is synthetic

    def test_default_model_must_be_listed(self):
        self.assertIn("defaultModel 'ghost'", self.errors(mine(providers=[{"id": "groq", "defaultModel": "ghost"}])))

    def test_fallback_loops_and_unknown_fallbacks(self):
        self.assertIn("loops", self.errors(mine(presets=[{"name": "fast-alt", "fallback": ["fast"]}])))
        self.assertIn("unknown fallback preset 'ghost'", self.errors(mine(presets=[{"name": "fast", "fallback": ["ghost"]}])))

    def test_binding_to_an_unknown_preset(self):
        self.assertIn("unknown preset 'ghost'", self.errors(mine(bindings={"bench": ["ghost"]})))

    def test_model_in_path_needs_the_placeholder(self):
        self.assertIn("modelInPath", self.errors(mine(providers=[{"id": "groq", "modelInPath": True}])))


class SchemaTests(unittest.TestCase):
    def test_no_secret_in_headers_or_query_parameters(self):
        for overlay in (mine(providers=[{"id": "x", "extraHeaders": {"authorization": "Bearer k"}}]),
                        mine(providers=[{"id": "x", "extraHeaders": {"X-Api-Key": "k"}}]),
                        mine(providers=[{"id": "x", "queryParams": {"api_key": "k"}}])):
            self.assertTrue(aicfg.schema_errors(overlay, "t"), overlay)
        self.assertEqual(aicfg.schema_errors(mine(providers=[{"id": "azure", "queryParams": {"api-version": "2024-10-21"},
                                                              "extraHeaders": {"anthropic-version": "2023-06-01"}}]), "t"), [])

    def test_unknown_effort_and_feature(self):
        self.assertTrue(aicfg.schema_errors(mine(presets=[{"name": "p", "effort": "turbo"}]), "t"))
        self.assertTrue(aicfg.schema_errors(mine(bindings={"everything": ["fast"]}), "t"))
        self.assertEqual(aicfg.schema_errors(mine(bindings={"app:helpdesk": ["fast"]}), "t"), [])


class EffortTests(unittest.TestCase):
    MODEL = {"id": "m", "effortLevels": ["low", "high"]}

    def test_each_protocol_maps_the_one_word(self):
        self.assertEqual(aicfg.effort_request("anthropic-messages", self.MODEL, "high"), ({"output_config": {"effort": "high"}}, None))
        self.assertEqual(aicfg.effort_request("openai-chat", self.MODEL, "low"), ({"reasoning_effort": "low"}, None))
        self.assertEqual(aicfg.effort_request("gemini-native", self.MODEL, "high"),
                         ({"generationConfig": {"thinkingConfig": {"thinkingLevel": "high"}}}, None))

    def test_a_level_the_model_does_not_declare_is_not_sent_and_warns(self):
        body, warning = aicfg.effort_request("openai-chat", self.MODEL, "max")
        self.assertEqual(body, {})
        self.assertIn("does not declare effort 'max'", warning)
        body, warning = aicfg.effort_request("openai-chat", {"id": "plain", "effortLevels": []}, "low")
        self.assertEqual(body, {})
        self.assertIn("no effort parameter", warning)

    def test_no_effort_asked_sends_nothing(self):
        self.assertEqual(aicfg.effort_request("openai-chat", self.MODEL, None), ({}, None))

    def test_unknown_level_is_an_error(self):
        with self.assertRaises(aicfg.AiConfigError):
            aicfg.effort_request("openai-chat", self.MODEL, "turbo")


class OverlayFileTests(unittest.TestCase):
    def setUp(self):
        self.path = Path(tempfile.mkdtemp()) / "ai.json"

    def test_write_refuses_an_inconsistent_overlay_and_leaves_the_file(self):
        aicfg.write_mine(mine(presets=[{"name": "fast", "effort": "low"}]), self.path)
        before = self.path.read_text(encoding="utf-8")
        with self.assertRaises(aicfg.AiConfigError):
            aicfg.write_mine(mine(presets=[{"name": "x", "provider": "gemini", "model": "nope"}]), self.path)
        self.assertEqual(self.path.read_text(encoding="utf-8"), before)

    def test_reset_one_field_then_the_whole_entry(self):
        document = mine(providers=[{"id": "gemini", "baseUrl": "https://p.example/v1", "notes": "mine"}])
        self.assertTrue(aicfg.reset_mine(document, "providers", "gemini", ["baseUrl"]))
        self.assertEqual(document["providers"], [{"id": "gemini", "notes": "mine"}])
        self.assertTrue(aicfg.reset_mine(document, "providers", "gemini"))
        self.assertEqual(document["providers"], [])
        self.assertFalse(aicfg.reset_mine(document, "providers", "gemini"))

    def test_mine_path_follows_the_environment(self):
        self.assertEqual(aicfg.mine_path({"NPDEV_AI_CONFIG": "/x/ai.json"}), Path("/x/ai.json"))
        self.assertEqual(aicfg.mine_path({"XDG_CONFIG_HOME": "/cfg"}), Path("/cfg/NPDev/ai.json"))


class CliTests(unittest.TestCase):
    """`npdev ai ...` against a throwaway overlay: what the Manager will drive."""

    def setUp(self):
        self.path = Path(tempfile.mkdtemp()) / "ai.json"
        patcher = mock.patch.dict("os.environ", {"NPDEV_AI_CONFIG": str(self.path)})
        patcher.start()
        self.addCleanup(patcher.stop)
        self.parser = argparse.ArgumentParser()
        sub = self.parser.add_subparsers(dest="command")
        npdev_ai.add_arguments(sub.add_parser("ai").add_subparsers(dest="ai_command"))

    def ai(self, *argv) -> tuple[int, dict]:
        args = self.parser.parse_args(["ai", *argv, "--json"])
        out = io.StringIO()
        with mock.patch.object(npdev_ai, "_key_sources", return_value={}), contextlib.redirect_stdout(out):
            code = npdev_ai.run(args)
        return code, json.loads(out.getvalue())

    def test_one_provider_two_presets_with_different_model_and_effort(self):
        self.assertEqual(self.ai("models", "add", "anthropic", "claude-haiku-4-5", "--effort-levels", "",
                                 "--price-in", "1", "--price-out", "5")[0], 0)
        self.assertEqual(self.ai("presets", "add", "cheap", "--provider", "anthropic", "--model", "claude-haiku-4-5")[0], 0)
        self.assertEqual(self.ai("presets", "add", "thorough", "--provider", "anthropic", "--model", "claude-opus-5-5",
                                 "--effort", "max", "--fallback", "cheap")[0], 0)
        code, answer = self.ai("bind", "review", "thorough")
        self.assertEqual(code, 0, answer)
        _, listing = self.ai("presets")
        by_name = {p["name"]: p for p in listing["presets"]}
        self.assertEqual((by_name["cheap"]["model"], by_name["thorough"]["effort"]), ("claude-haiku-4-5", "max"))
        self.assertEqual(by_name["thorough"]["source"], "mine")
        _, bindings = self.ai("bindings")
        self.assertEqual({b["feature"]: b["presets"] for b in bindings["bindings"]}["review"], ["thorough"])

    def test_context_is_the_compact_bundle_unless_full_is_asked(self):
        code, compact = self.ai("context")
        self.assertEqual((code, compact["variant"]), (0, "compact"))
        self.assertIn("# NPDev core authoring context", compact["markdown"])
        self.assertEqual(len(compact["markdown"].encode("utf-8")), compact["bytes"])
        _, full = self.ai("context", "--full")
        self.assertEqual(full["variant"], "full")
        self.assertLess(compact["bytes"], full["bytes"])
        target = self.path.parent / "context.txt"
        code, written = self.ai("context", "--output", str(target))
        self.assertEqual(code, 0, written)
        self.assertNotIn("markdown", written)
        self.assertEqual(target.read_bytes().decode("utf-8"), compact["markdown"])

    def _catalog(self, root: Path) -> dict:
        """The public pack index, beside a local catalog build that also holds a pack that is NOT public (`leads`)."""
        local = root / "npr-catalog" / "catalog"
        local.mkdir(parents=True, exist_ok=True)
        (local / "l0.txt").write_text(
            "leads|module|sales|draft|Capture prospects|requires:contacts\n"
            "sales|module|sales|verified|Sell|requires:contacts\n"
            "pix-key|data-type|finance|verified|Validate Pix keys|requires:\n", encoding="utf-8")
        repo = "https://github.com/MarceloGiazzon/NPR.git"

        def pack(name, **extra):
            return {"pack": name, "version": "1.0.0", "description": f"The {name} pack",
                    "from": f"git+{repo}//packs/{name}@{name}-1.0.0", **extra}

        index = root / "catalog-index.json"
        index.write_text(json.dumps({"repository": repo, "packs": [
            pack("contacts"), pack("sales", needs=["contacts"]), pack("pix-key")]}), encoding="utf-8")
        return {"NPDEV_BUILD_ROOT": str(root), "NPDEV_PACK_CATALOG_URL": index.as_uri(),
                "NPDEV_PACK_CATALOG_CACHE": str(root / "catalog-cache.json")}

    def test_context_with_catalog_announces_only_public_packs_and_carries_their_from(self):
        env = self._catalog(self.path.parent / "build")
        with mock.patch.dict(os.environ, env):
            _, plain = self.ai("context")
            code, withcat = self.ai("context", "--with-catalog", "all")
        self.assertEqual(code, 0, withcat)
        self.assertEqual(withcat["catalogArea"], "all")
        self.assertTrue(withcat["markdown"].startswith(plain["markdown"]))
        added = withcat["markdown"][len(plain["markdown"]):]
        self.assertIn("## Pack catalog (all)", added)
        for public in ("contacts", "sales", "pix-key"):
            self.assertIn(f"- {public} 1.0.0", added)
        self.assertNotIn("leads", added)   # only in the local build: nobody who pastes this could fetch it
        self.assertIn('{"from": "git+https://github.com/MarceloGiazzon/NPR.git//packs/<id>@<id>-<version>"}', added)
        self.assertNotIn("catalog/cards", added)   # a chat AI can read no file and call no tool
        self.assertEqual(len(withcat["markdown"].encode("utf-8")), withcat["bytes"])

    def test_context_written_to_a_file_says_the_size_of_the_whole_file(self):
        env = self._catalog(self.path.parent / "build-size")
        target = self.path.parent / "with-catalog.txt"
        out = io.StringIO()
        with mock.patch.dict(os.environ, env), contextlib.redirect_stdout(out):
            code = npdev_ai.run(self.parser.parse_args(["ai", "context", "--with-catalog", "all", "--output", str(target)]))
        self.assertEqual(code, 0, out.getvalue())
        self.assertIn(f"({target.stat().st_size} bytes)", out.getvalue())

    def test_context_with_catalog_of_one_area_also_lists_what_those_packs_need(self):
        env = self._catalog(self.path.parent / "build-area")
        with mock.patch.dict(os.environ, env):
            code, withcat = self.ai("context", "--with-catalog", "Sales")
        self.assertEqual(code, 0, withcat)
        self.assertEqual(withcat["catalogArea"], "sales")
        self.assertIn("## Pack catalog (sales)", withcat["markdown"])
        self.assertIn("- sales 1.0.0", withcat["markdown"])
        self.assertIn("- contacts 1.0.0", withcat["markdown"])   # area people, but sales cannot be imported without it
        self.assertNotIn("- pix-key", withcat["markdown"])

    def test_context_with_catalog_fails_clearly_without_a_catalog_or_for_an_unknown_area(self):
        env = self._catalog(self.path.parent / "build-empty")
        nothing = dict(env, NPDEV_PACK_CATALOG_URL=(self.path.parent / "no-such-index.json").as_uri())
        with mock.patch.dict(os.environ, nothing):
            code, missing = self.ai("context", "--with-catalog", "sales")
        self.assertNotEqual(code, 0)
        self.assertIn("pack catalog", json.dumps(missing))
        with mock.patch.dict(os.environ, env):
            code, unknown = self.ai("context", "--with-catalog", "zoology")
        self.assertNotEqual(code, 0)
        self.assertIn("areas: finance, people, sales", json.dumps(unknown))

    def test_providers_listing_shows_the_overridden_field(self):
        self.ai("providers", "set", "gemini", "--base-url", "https://proxy.example/v1")
        _, listing = self.ai("providers")
        gemini = next(p for p in listing["providers"] if p["id"] == "gemini")
        self.assertEqual(gemini["source"], "overridden")
        self.assertEqual(gemini["overrides"]["baseUrl"]["mine"], "https://proxy.example/v1")
        self.assertEqual(self.ai("reset", "provider", "gemini")[0], 0)
        _, listing = self.ai("providers")
        self.assertEqual(next(p for p in listing["providers"] if p["id"] == "gemini")["source"], "shipped")

    def test_add_a_keyed_custom_provider_gets_the_convention_env_var(self):
        code, answer = self.ai("providers", "add", "azure-gpt", "--name", "Azure", "--kind", "paid",
                               "--protocol", "openai-chat", "--auth-style", "api-key",
                               "--base-url", "https://x.openai.azure.com/openai/deployments/{model}",
                               "--model-in-path", "--query", "api-version=2024-10-21")
        self.assertEqual(code, 0, answer)
        _, listing = self.ai("providers")
        azure = next(p for p in listing["providers"] if p["id"] == "azure-gpt")
        self.assertEqual(azure["keyEnvVar"], "NPDEV_EXTERNALAI_AZURE_GPT_API_KEY")

    def test_refusals_answer_json_and_leave_no_file(self):
        code, answer = self.ai("presets", "add", "x", "--provider", "gemini", "--model", "nope")
        self.assertEqual((code, answer["ok"]), (2, False))
        self.assertFalse(self.path.exists())
        code, answer = self.ai("presets", "remove", "fast")
        self.assertIn("shipped preset", answer["error"])
        code, answer = self.ai("bind", "everything", "fast")
        self.assertIn("unknown feature", answer["error"])


if __name__ == "__main__":
    unittest.main()
