"""`npdev ai users export-mockuper`: NPDev's users and their keys, in the file `mockuper users import` reads."""
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import npdev_mockuper_users as export  # noqa: E402

DOCUMENT = {"users": {
    "pack-builder": {"profile": "pack", "email": "p@example.com"},
    "app-builder": {"profile": "app", "email": "a@example.com"},
    "seeder": {"profile": "seed"},
    "loose": {},
}}
VAULT = {"groq:pack-builder": "gsk_pack_0123456789abcdef", "gemini:pack-builder": "AIza_pack_0123456789abcdef",
         "groq:app-builder": "gsk_app_0123456789abcdef", "cohere:app-builder": "co_app_0123456789abcdef",
         "groq": "gsk_main_0123456789abcdef"}
ENV = {"GROQ_API_KEY": "gsk_seed_0123456789abcdef"}


def build(document=DOCUMENT):
    return export.build(document, VAULT.get, ENV.get)


class BuildTest(unittest.TestCase):
    def test_keys_come_from_the_vault_and_the_seed_user_from_mockupers_env(self):
        doc, carried = build()
        self.assertEqual(doc["schema"], export.SCHEMA)
        self.assertEqual(doc["users"]["pack-builder"]["keys"],
                         {"GROQ_API_KEY": VAULT["groq:pack-builder"], "GEMINI_API_KEY": VAULT["gemini:pack-builder"]})
        self.assertEqual(doc["users"]["seeder"]["keys"], {"GROQ_API_KEY": ENV["GROQ_API_KEY"]})
        self.assertEqual(doc["users"]["loose"], {"profile": None, "email": None, "keys": {}})
        self.assertEqual(carried["app-builder"], ["GROQ_API_KEY"])   # cohere: Mockuper has no such provider

    def test_the_main_key_and_other_users_keys_never_leak_in(self):
        doc, _ = build()
        text = json.dumps(doc)
        self.assertNotIn(VAULT["groq"], text)
        self.assertNotIn(VAULT["cohere:app-builder"], text)

    def test_profile_with_one_user_gets_it_active_and_no_machine_active(self):
        doc, _ = build()
        self.assertEqual(doc["profiles"]["seed"], {"active": "seeder"})
        self.assertNotIn("active", doc)

    def test_a_name_mockuper_cannot_hold_is_refused(self):
        for bad in ({"users": {"Ana_1": {}}}, {"users": {"default": {}}}, {"users": {"a": {"profile": "Bad_P"}}}, {"users": {}}):
            with self.assertRaises(export.ExportError):
                export.build(bad, VAULT.get, ENV.get)

    def test_a_store_error_names_the_entry_never_the_key(self):
        def broken(_key_id):
            raise RuntimeError("gsk_secret_should_not_show")
        with self.assertRaises(export.ExportError) as ctx:
            export.build({"users": {"a": {}}}, broken, ENV.get)
        self.assertNotIn("gsk_secret", str(ctx.exception))


class WriteTest(unittest.TestCase):
    def test_an_existing_file_is_never_overwritten(self):
        path = Path(tempfile.mkdtemp(prefix="mk-export-")) / "out.json"
        export.write_new(path, {"schema": export.SCHEMA})
        with self.assertRaises(export.ExportError):
            export.write_new(path, {"schema": "other"})
        self.assertEqual(json.loads(path.read_text(encoding="utf-8")), {"schema": export.SCHEMA})


if __name__ == "__main__":
    unittest.main()
