"""reference-reach: how a person who may read the source row but not the target concept sees a cross-pack reference."""
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import npdev_pack_workshop as ws  # noqa: E402


def _write(root: Path, pack: str, concepts: list[dict]) -> None:
    folder = root / pack
    folder.mkdir(parents=True)
    (folder / "pack.json").write_text(json.dumps({"pack": pack, "version": "1.0.0", "concepts": concepts}), encoding="utf-8")


def _ref(name: str, target: str, display: str | None = None) -> dict:
    ref = {"target": target, "onDelete": "restrict"}
    if display:
        ref["displayField"] = display
    return {"name": name, "type": "reference", "reference": ref}


WAREHOUSE = {"name": "Warehouse", "access": {"read": "role('STOCK_MANAGER') || role('ADMIN')"},
             "fields": [{"name": "name", "type": "string"}, {"name": "address", "type": "string"}]}


class ReferenceReachTest(unittest.TestCase):
    def reach(self, source_concepts: list[dict], target_concepts: list[dict] | None = None):
        with tempfile.TemporaryDirectory() as tmp:
            packs = Path(tmp)
            _write(packs, "lots", source_concepts)
            _write(packs, "inventory", target_concepts if target_concepts is not None else [WAREHOUSE])
            return ws.lint_references(packs, "lots")

    def lot(self, display: str | None, read: str = "role('LOT_MANAGER')") -> dict:
        return {"name": "Lot", "access": {"read": read}, "fields": [_ref("warehouse", "inventory::Warehouse", display)]}

    def test_a_declared_plain_label_is_a_note_not_a_defect(self):
        errors, warnings, notes = self.reach([self.lot("name")])
        self.assertEqual((errors, warnings), ([], []))
        self.assertEqual(len(notes), 1)
        self.assertIn("LOT_MANAGER", notes[0])
        self.assertIn("'name'", notes[0])

    def test_no_declared_display_field_is_a_warning(self):
        errors, warnings, notes = self.reach([self.lot(None)])
        self.assertEqual(errors, [])
        self.assertEqual(len(warnings), 1)
        self.assertIn("displayField", warnings[0])

    def test_a_display_field_the_target_does_not_have_is_an_error(self):
        errors, _, _ = self.reach([self.lot("title")])
        self.assertEqual(len(errors), 1)
        self.assertIn("'title' is not a field of Warehouse", errors[0])

    def test_a_sensitive_label_field_warns(self):
        target = dict(WAREHOUSE, fields=[{"name": "name", "type": "string", "sensitive": True}])
        _, warnings, notes = self.reach([self.lot("name")], [target])
        self.assertEqual(notes, [])
        self.assertIn("get no label", warnings[0])

    def test_a_reader_of_the_target_too_is_no_gap(self):
        source = self.lot("name", read="role('STOCK_MANAGER')")
        self.assertEqual(self.reach([source]), ([], [], []))

    def test_a_built_in_target_is_left_alone(self):
        source = {"name": "Lot", "access": {"read": "role('LOT_MANAGER')"}, "fields": [_ref("owner", "identity::User", "nope")]}
        self.assertEqual(self.reach([source]), ([], [], []))

    def test_a_specialization_inherits_the_parents_display_field(self):
        courier = {"name": "Courier", "specializes": "inventory::Warehouse", "access": {"read": "role('STOCK_MANAGER')"},
                   "fields": [{"name": "plate", "type": "string"}]}
        source = {"name": "Route", "access": {"read": "role('DISPATCHER')"}, "fields": [_ref("courier", "inventory::Courier", "name")]}
        errors, _, notes = self.reach([source], [WAREHOUSE, courier])
        self.assertEqual(errors, [])
        self.assertEqual(len(notes), 1)


if __name__ == "__main__":
    unittest.main()
