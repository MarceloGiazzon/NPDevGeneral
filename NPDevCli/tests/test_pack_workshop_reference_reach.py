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

    def _link_without_read(self, target_fields: list[dict]):
        field = _ref("warehouse", "inventory::Warehouse", "name")
        field["reference"]["linkWithoutRead"] = True
        source = {"name": "Lot", "access": {"read": "role('STOCK_MANAGER')"}, "fields": [field]}
        return self.reach([source], [dict(WAREHOUSE, fields=target_fields)])

    def test_link_without_read_is_reported_as_a_note_when_the_label_is_plain(self):
        errors, warnings, notes = self._link_without_read([{"name": "name", "type": "string"}])
        self.assertEqual((errors, warnings), ([], []))
        self.assertTrue(any("linkWithoutRead" in n and "'name'" in n for n in notes), notes)

    def test_link_without_read_with_a_sensitive_label_warns(self):
        _, warnings, _ = self._link_without_read([{"name": "name", "type": "string", "sensitive": True}])
        self.assertTrue(any("linkWithoutRead" in w and "sensitive" in w for w in warnings), warnings)

    def _link_without_read_template(self, template: str, target_fields: list[dict], display: str | None = "name",
                                    read: str = "role('STOCK_MANAGER')"):
        field = _ref("warehouse", "inventory::Warehouse", display)
        field["reference"]["linkWithoutRead"] = True
        field["reference"]["displayTemplate"] = template
        source = {"name": "Lot", "access": {"read": read}, "fields": [field]}
        return self.reach([source], [dict(WAREHOUSE, fields=target_fields)])

    PLAIN_NAME = {"name": "name", "type": "string"}

    def test_link_without_read_names_every_field_the_display_template_shows(self):
        # the label is built from the template's placeholders (ReferenceLabelSpec.labelFields), not from displayField alone
        errors, warnings, notes = self._link_without_read_template("{{name}} {{cpf}}", [self.PLAIN_NAME, {"name": "cpf", "type": "string"}])
        self.assertEqual((errors, warnings), ([], []))
        note = next(n for n in notes if "linkWithoutRead" in n)
        self.assertIn("'name'", note)
        self.assertIn("'cpf'", note, "the lint used to say it sees only 'name' while the label also showed the cpf")

    def test_link_without_read_warns_when_a_template_field_is_sensitive_or_has_a_read_rule(self):
        for restricted in ({"name": "cpf", "type": "string", "sensitive": True},
                           {"name": "cpf", "type": "string", "access": {"read": "role('HR')"}}):
            _, warnings, _ = self._link_without_read_template("{{name}} {{cpf}}", [self.PLAIN_NAME, restricted])
            self.assertTrue(any("linkWithoutRead" in w and "'cpf'" in w and "sensitive" in w for w in warnings), (restricted, warnings))

    def test_link_without_read_warns_when_the_display_field_has_a_read_rule_of_its_own(self):
        _, warnings, _ = self._link_without_read_template(
            "{{name}}", [{"name": "name", "type": "string", "access": {"read": "role('HR')"}}])
        self.assertTrue(any("linkWithoutRead" in w and "'name'" in w for w in warnings), warnings)

    def test_a_template_naming_no_field_of_the_target_falls_back_to_the_display_field(self):
        # negative control: like the platform, a template with no placeholder the target declares changes nothing
        errors, warnings, notes = self._link_without_read_template("{{ghost}}", [self.PLAIN_NAME, {"name": "cpf", "type": "string", "sensitive": True}])
        self.assertEqual((errors, warnings), ([], []))
        note = next(n for n in notes if "linkWithoutRead" in n)
        self.assertIn("'name'", note)
        self.assertNotIn("'cpf'", note)

    def test_a_template_field_that_is_sensitive_leaves_the_label_only_readers_without_a_label(self):
        # the neighbouring branch (a role that reads Lot but not Warehouse) judges the same template fields
        field = _ref("warehouse", "inventory::Warehouse", "name")
        field["reference"]["displayTemplate"] = "{{name}} {{cpf}}"
        source = {"name": "Lot", "access": {"read": "role('LOT_MANAGER')"}, "fields": [field]}
        target = dict(WAREHOUSE, fields=[self.PLAIN_NAME, {"name": "cpf", "type": "string", "sensitive": True}])
        _, warnings, notes = self.reach([source], [target])
        self.assertTrue(any("get no label" in w and "'cpf'" in w for w in warnings), warnings)
        plain = dict(WAREHOUSE, fields=[self.PLAIN_NAME, {"name": "cpf", "type": "string"}])
        _, warnings, notes = self.reach([source], [plain])
        self.assertEqual(warnings, [])
        self.assertTrue(any("'name', 'cpf'" in n and "label-only lookup" in n for n in notes), notes)

    def test_a_display_template_stands_in_for_a_missing_display_field(self):
        field = _ref("warehouse", "inventory::Warehouse")
        field["reference"]["displayTemplate"] = "{{name}}"
        source = {"name": "Lot", "access": {"read": "role('LOT_MANAGER')"}, "fields": [field]}
        _, warnings, notes = self.reach([source], [dict(WAREHOUSE, fields=[self.PLAIN_NAME])])
        self.assertEqual(warnings, [], "the label comes from the template: no displayField to ask for")
        self.assertTrue(any("'name'" in n for n in notes), notes)

    def test_a_specialization_inherits_the_parents_display_field(self):
        courier = {"name": "Courier", "specializes": "inventory::Warehouse", "access": {"read": "role('STOCK_MANAGER')"},
                   "fields": [{"name": "plate", "type": "string"}]}
        source = {"name": "Route", "access": {"read": "role('DISPATCHER')"}, "fields": [_ref("courier", "inventory::Courier", "name")]}
        errors, _, notes = self.reach([source], [WAREHOUSE, courier])
        self.assertEqual(errors, [])
        self.assertEqual(len(notes), 1)


if __name__ == "__main__":
    unittest.main()
