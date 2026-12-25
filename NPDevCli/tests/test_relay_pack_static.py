"""REG-347 / REG-350: what a browser AI's pack answer is refused for BEFORE the Java validator runs, with the way out in the line.

Both cases come from the owner's real round of 2026-11-20 (Gemini, a ratings pack): it declared roles[] naming its own concept and
wrote every ui.label in Portuguese; the Java validator's generic line sent it guessing, and the Portuguese one was published."""
from __future__ import annotations

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_relay_pack as relay_pack  # noqa: E402


def _pack(**changes) -> dict:
    pack = {"dslVersion": "3.0.0", "pack": "ratings", "version": "1.0.0", "namespace": "com.example.ratings",
            "description": "Star ratings with a comment.", "category": "other",
            "concepts": [{"name": "Rating", "ui": {"label": "Rating"},
                          "fields": [{"name": "id", "type": "uuid", "id": True, "required": True},
                                     {"name": "stars", "type": "integer", "required": True, "ui": {"label": "Stars"}}],
                          "access": {"read": "authorAccount == $user.id || $user.roles.contains('Manager')",
                                     "write": "authorAccount == $user.id"}}]}
    pack.update(changes)
    return pack


def _errors(pack: dict) -> list[str]:
    import json

    return relay_pack.static_errors(pack, "ratings", json.dumps(pack))


class RolesInAPackTests(unittest.TestCase):
    def test_a_role_that_names_the_packs_own_concept_is_refused_with_the_way_out(self):
        pack = _pack(roles=[{"name": "Rater", "concepts": {"Rating": ["read", "create"]}}])
        lines = [l for l in _errors(pack) if l.startswith("pack.json roles")]
        self.assertEqual(len(lines), 1)
        self.assertIn('"Rating"', lines[0])
        self.assertIn('remove "roles"', lines[0])
        self.assertIn("$user.roles.contains('Manager')", lines[0])

    def test_a_role_with_only_platform_grants_or_another_packs_concept_is_left_to_the_validator(self):
        for role in ({"name": "Admin", "grants": ["export"]}, {"name": "Rep", "concepts": {"sales::Customer": ["read"]}}):
            self.assertEqual([l for l in _errors(_pack(roles=[role])) if l.startswith("pack.json roles")], [])


class EnglishInAPackTests(unittest.TestCase):
    def test_a_portuguese_label_is_refused_and_named(self):
        pack = _pack()
        pack["concepts"][0]["fields"][1]["ui"]["label"] = "Estrelas"
        pack["concepts"][0]["ui"]["label"] = "Avaliação"
        lines = [l for l in _errors(pack) if "is not English" in l]
        self.assertEqual(len(lines), 1)            # "Estrelas" has no accent: an accent is the sign, not a dictionary
        self.assertIn("/concepts/0/ui/label", lines[0])
        self.assertIn("Avaliação", lines[0])

    def test_an_english_pack_with_ordinary_punctuation_is_clean(self):
        self.assertEqual([l for l in _errors(_pack()) if "English" in l], [])

    def test_a_long_list_is_cut_and_counted(self):
        pack = _pack()
        pack["concepts"][0]["fields"] = [{"name": f"f{i}", "type": "string", "ui": {"label": f"Descrição {i}"}} for i in range(9)]
        lines = [l for l in _errors(pack) if "English" in l or "not English" in l]
        self.assertEqual(len(lines), relay_pack.MAX_LANGUAGE_LINES + 1)
        self.assertIn("5 more texts", lines[-1])


class SecretsInAPackTests(unittest.TestCase):
    """REG-394: `token` as the NAME of a property is not a secret; a value written in the pack is."""

    def refused(self, **changes) -> bool:
        return any("key, password or token" in line for line in _errors(_pack(**changes)))

    def contract(self, name, definition):
        return {"capabilities": [{"name": "Gateway", "operations": [
            {"name": "charge", "input": {"type": "object", "properties": {name: definition}}}]}]}

    def test_a_property_named_like_a_secret_is_only_a_name(self):
        for name in ("token", "paymentToken", "accessKey", "pageToken", "password"):
            with self.subTest(name):
                self.assertFalse(self.refused(**self.contract(name, {"type": "string", "description": "From the provider."})))

    def test_a_literal_in_its_definition_is_refused(self):
        for definition in ({"type": "string", "default": "hunter2"}, {"type": "string", "example": "abc123"},
                           {"type": "string", "examples": ["abc123"]}, {"const": "abc123"}, {"enum": ["abc123"]},
                           {"type": "object", "properties": {"inner": {"type": "string", "default": "abc123"}}},
                           {"anyOf": [{"type": "string"}, {"const": "abc123"}]}, ["abc123"], [["abc123"]]):
            with self.subTest(definition):
                self.assertTrue(self.refused(**self.contract("accessKey", definition)))

    def test_an_empty_or_boolean_literal_is_not_a_secret(self):
        for definition in ({"type": "string", "default": ""}, {"type": "boolean", "default": False}, {"default": None}):
            with self.subTest(definition):
                self.assertFalse(self.refused(**self.contract("token", definition)))

    def test_a_literal_under_any_other_key_is_refused_too(self):
        # the first version of the rule read six keys only, so a value under any other key was published
        for definition in ({"type": "string", "defaultExpression": "'hunter2'"}, {"derivedExpression": 'x == "hunter2"'},
                           {"defaultValue": "hunter2"}, {"enumValues": ["hunter2"]}, {"values": ["hunter2"]},
                           {"prod": "hunter2"}, {"user": "admin", "code": "hunter2"}, {"default": {"prod": "hunter2"}},
                           {"examples": [{"type": "hunter2"}]}, {"ui": {"placeholder": "hunter2"}}):
            with self.subTest(definition):
                self.assertTrue(self.refused(**self.contract("token", definition)))

    def test_the_words_that_describe_the_property_are_not_literals(self):
        for definition in ({"type": "string", "format": "password", "maxLength": 80, "required": True},
                           {"type": "object", "properties": {"last4": {"type": "string"}}, "required": ["last4"]},
                           {"type": "uuid", "defaultExpression": "$now"}, {"$ref": "card-charge::Token"}):
            with self.subTest(definition):
                self.assertFalse(self.refused(**self.contract("token", definition)))

    def test_a_member_that_carries_the_name_in_name_is_read_too(self):
        field = {"name": "apiToken", "type": "string", "maxLength": 80}
        self.assertFalse(self.refused(concepts=[{"name": "Link", "fields": [field]}]))
        for literal in ({"default": "hunter2"}, {"defaultExpression": "'hunter2'"}, {"examples": ["hunter2"]}):
            with self.subTest(literal):
                self.assertTrue(self.refused(concepts=[{"name": "Link", "fields": [{**field, **literal}]}]))

    def test_a_key_written_twice_or_escaped_hides_nothing(self):
        import json

        clean = json.dumps(_pack())
        for extra in ('"metadata": {"token": {"default": "hunter2"}, "token": {"type": "string"}}',
                      '"metadata": {"t\\u006fken": "hunter2"}'):
            with self.subTest(extra):
                text = clean[:-1] + ", " + extra + "}"
                self.assertTrue(relay_pack.has_secret(json.loads(text), text))

    def test_a_scalar_secret_and_a_known_key_shape_are_refused_as_before(self):
        self.assertTrue(self.refused(metadata={"password": "hunter2"}))
        self.assertTrue(self.refused(description="Use sk-ant-" + "a" * 24))


if __name__ == "__main__":
    unittest.main()
