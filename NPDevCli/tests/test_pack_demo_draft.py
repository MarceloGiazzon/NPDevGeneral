"""The demo/ draft (npdev_pack_demo_draft): what is derived from the pack, its probes and the app's api-docs, and that the draft is a
demo/ the workshop's own static check accepts (everything except the cache, which only the AI run can make)."""

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

CLI_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CLI_DIR))
import npdev_pack_demo_draft as draft  # noqa: E402
import npdev_pack_populate as pop  # noqa: E402

PACK = {
    "pack": "shop-br", "version": "1.0.0", "description": "A small shop.", "metadata": {"summary": "Orders with lines, shipped by a manager."},
    "concepts": [
        {"name": "Customer", "fields": [{"name": "taxId", "type": "string", "unique": True, "required": True},
                                        {"name": "name", "type": "string", "required": True}]},
        {"name": "Order", "fields": [
            {"name": "customer", "type": "reference", "required": True, "reference": {"target": "shop-br::Customer"}},
            {"name": "carrier", "type": "reference", "required": True, "reference": {"target": "shipping::Carrier"}},
            {"name": "lineCount", "type": "integer"}, {"name": "ownerId", "type": "string", "defaultExpression": "$user.id"},
            {"name": "status", "type": "enum", "enumValues": ["NEW", "SHIPPED"]}],
         "rollups": [{"field": "lineCount", "from": "shop-br::OrderLine", "via": "order", "fn": "count"}]},
        {"name": "OrderLine", "fields": [
            {"name": "order", "type": "reference", "required": True, "reference": {"target": "shop-br::Order"}},
            {"name": "ownerId", "type": "string", "defaultExpression": "$user.id"}, {"name": "qty", "type": "integer"}]},
        {"name": "Hidden", "fields": [{"name": "x", "type": "string"}]},
    ],
}
PROBE = {"users": [{"name": "admin", "role": "ADMIN"}, {"name": "c1", "role": "CLERK"}, {"name": "c2", "role": "CLERK"},
                   {"name": "boss", "role": "BOSS"}, {"name": "plain"}],
         "steps": [
             {"name": "clerk makes a customer", "as": "c1", "method": "POST", "path": "/api/shop_br_customers", "expect": {"status": 201}},
             {"name": "clerk is refused an order", "as": "c1", "method": "POST", "path": "/api/shop_br_orders", "expect": {"status": 403}},
             {"name": "boss makes an order", "as": "boss", "method": "POST", "path": "/api/shop_br_orders", "expect": {"status": 201}},
             {"name": "boss batch", "as": "boss", "method": "POST", "path": "/api/shop_br_orders/batch", "expect": {"status": 201}},
             {"name": "boss makes a line", "as": "boss", "method": "POST", "path": "/api/shop_br_order_lines", "expect": {"status": 201}},
             {"name": "admin makes a carrier", "as": "admin", "method": "POST", "path": "/api/shipping_carriers", "expect": {"status": 201}}]}


def _api() -> dict:
    def create(table):
        return {"post": {"operationId": "create" + table}, "get": {}}
    return {"paths": {"/api/concepts/shop_br_customers": create("shop-br__Customer"),
                      "/api/concepts/shop_br_orders": create("shop-br__Order"),
                      "/api/concepts/shop_br_order_lines": create("shop-br__OrderLine"),
                      "/api/concepts/shipping_carriers": create("shipping__Carrier"),
                      "/api/concepts/promo_coupons": create("promo__Coupon"),
                      "/api/concepts/shop_br_orders/batch": {"post": {"operationId": "batchshop-br__Order"}}},
            "components": {"schemas": {
                "shop-br__Order": {
                    "required": ["customer", "carrier"],
                    "properties": {"customer": {"type": "string", "x-npdev-ref": "shop-br__Customer"},
                                   "carrier": {"type": "string", "x-npdev-ref": "shipping__Carrier"},
                                   "coupon": {"type": "string", "x-npdev-ref": "promo__Coupon"}},
                    "x-npdev-lifecycle": {"field": "status", "initial": "NEW",
                                          "transitions": [{"from": "NEW", "to": "SHIPPED", "roles": ["ADMIN", "BOSS"]}]}},
                "shipping__Carrier": {"properties": {}}, "promo__Coupon": {"properties": {}}}}}


class DemoDraftTest(unittest.TestCase):
    def setUp(self):
        self.result = draft.draft(PACK, [PROBE], _api())
        self.text = self.result["yaml"]
        self.idents = {i["name"]: i for i in self.result["identities"]["identities"]}

    def test_creators_come_from_201_posts_only(self):
        found = draft.creators_from_probes([PROBE])
        self.assertEqual(found["shop_br_customers"], {"CLERK"})
        self.assertEqual(found["shop_br_orders"], {"BOSS"}, "a 403 is not a creator and a /batch route is not a table")
        self.assertEqual(found["shop_br_order_lines"], {"BOSS"})

    def test_identities_one_per_role_two_for_a_role_with_two_probe_users_and_a_valid_env_name(self):
        self.assertEqual(sorted(self.idents), ["admin", "boss", "clerk", "clerk2"])
        self.assertEqual(self.idents["clerk2"]["keyEnv"], "DEMO_CLERK_2_KEY")
        self.assertEqual(len({i["keyEnv"] for i in self.idents.values()}), 4)

    def test_own_concepts_with_a_route_are_tables_and_the_hidden_one_is_noted(self):
        for table in ("shop-br__Customer", "shop-br__Order", "shop-br__OrderLine"):
            self.assertIn(f"  {table}:", self.text)
        self.assertNotIn("Hidden", self.text.split("tables:")[1])
        self.assertTrue(any("Hidden" in n for n in self.result["notes"]))

    def test_the_other_packs_concept_a_required_reference_points_at_is_loaded_too(self):
        self.assertIn("  shipping__Carrier:", self.text)
        self.assertIn("shipping__Carrier: {path: /api/concepts/shipping_carriers, as: {admin: 5}}", self.text)

    def test_an_optionally_referenced_table_is_loaded_with_one_row_and_an_unreferenced_one_is_excluded(self):
        # promo__Coupon: only an OPTIONAL reference points at it -> Mockuper still wants rows in it (even with null_rate: 1), so ONE row.
        # promo__Banner: nothing included links to it -> excluded from the run (Mockuper refuses to exclude a linked table).
        api = _api()
        api["paths"]["/api/concepts/promo_banners"] = {"post": {"operationId": "createpromo__Banner"}}
        api["components"]["schemas"]["promo__Banner"] = {"properties": {}}
        text = draft.draft(PACK, [PROBE], api)["yaml"]
        self.assertIn('exclude_paths: ["/api/concepts/promo_banners"]', text)
        self.assertIn("  promo__Coupon:" + chr(10) + "    rows: 1", text)
        self.assertIn("promo__Coupon: {path: /api/concepts/promo_coupons, as: {admin: 1}}", text)
        self.assertIn("  shipping__Carrier:" + chr(10) + "    rows: 5", text, "a REQUIRED reference's target gets the usual 5")

    def test_an_optional_reference_to_another_packs_table_is_left_empty_but_its_target_keeps_its_row(self):
        order_columns = self.text.split("  shop-br__Order:")[1].split("  shop-br__OrderLine:")[0]
        self.assertIn("coupon: {null_rate: 1}", order_columns)
        self.assertNotIn("customer: {null_rate", order_columns, "a reference to the pack's OWN table stays linked")
        self.assertNotIn("carrier: {null_rate", order_columns, "a REQUIRED reference is never left empty")

    def test_a_row_that_points_at_another_packs_row_is_made_by_the_role_whose_probe_sent_that_reference(self):
        # staff 1.0.0: the HR manager cannot read a Person, so the probe makes the Employee that references one as ADMIN
        probe = json.loads(json.dumps(PROBE))
        probe["steps"] = [
            {"name": "boss without carrier", "as": "boss", "method": "POST", "path": "/api/shop_br_orders",
             "body": {"customer": "x"}, "expect": {"status": 201}},
            {"name": "admin with carrier", "as": "admin", "method": "POST", "path": "/api/shop_br_orders",
             "body": {"customer": "x", "carrier": "y"}, "expect": {"status": 201}},
            {"name": "clerk makes a customer", "as": "c1", "method": "POST", "path": "/api/shop_br_customers", "expect": {"status": 201}},
            {"name": "boss makes a carrier", "as": "boss", "method": "POST", "path": "/api/shipping_carriers", "expect": {"status": 201}}]
        text = draft.draft(PACK, [probe], _api())["yaml"]
        order = text.split("shop-br__Order:" + chr(10) + "        path:")[1].split("shop-br__OrderLine")[0]
        self.assertIn("as: {admin: ", order, "carrier is required and only the admin step sent it")
        self.assertNotIn("boss", order.split("body:")[0])

    def test_uniqueness_of_another_packs_table_comes_from_the_api_docs_marker(self):
        # e-signature 1.1.0: documents::Document.documentNumber is unique in the documents pack, which this pack.json cannot say
        api = _api()
        api["components"]["schemas"]["shipping__Carrier"] = {"properties": {
            "documentNumber": {"type": "string", "maxLength": 30, "x-npdev-unique": True}, "label": {"type": "string"}}}
        text = draft.draft(PACK, [PROBE], api)["yaml"]
        carrier = text.split("  shipping__Carrier:")[1].split("  shop-br__")[0]
        self.assertIn('unique: ["documentNumber"]', carrier)
        self.assertIn("documentNumber: {strategy: local, faker: ean8}", carrier)
        self.assertNotIn("label: {strategy", carrier)
        self.assertIn("unique_extensions: [x-npdev-unique]", text)

    ORDER_FIELDS = [{"name": n, "type": "date"} for n in ("validTo", "validFrom", "expiresOn", "madeOn", "startsOn", "dueOn", "horizonTo", "horizonFrom")]

    def test_a_date_order_invariant_of_the_pack_becomes_an_after_rule(self):
        # bom 1.0.0: Mockuper drew validTo before validFrom for half the rows and the pack answered 422 BomValidToNotBeforeFrom
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][0]["fields"] += self.ORDER_FIELDS + [{"name": "qty", "type": "integer"}]
        pack["concepts"][0]["invariants"] = [
            {"name": "ToNotBeforeFrom", "expr": "validTo == null || validFrom == null || validTo >= validFrom"},
            {"name": "ExpiresAfterMade", "expr": "expiresOn == null || madeOn == null || expiresOn > madeOn"},
            {"name": "OneGuard", "expr": "startsOn == null || dueOn >= startsOn"},   # production 1.0.0
            {"name": "NoGuard", "expr": "horizonTo >= horizonFrom"},   # mrp 1.0.1
            {"name": "Other", "expr": "qty > 0"}]
        text = draft.draft(pack, [PROBE], _api())["yaml"]
        self.assertIn("validTo: {after: validFrom, gap_days: {min: 0, max: 30}}", text)
        self.assertIn("expiresOn: {after: madeOn, gap_days: {min: 1, max: 30}}", text, "a strict > needs at least one day")
        self.assertIn("dueOn: {after: startsOn, gap_days: {min: 0, max: 30}}", text, "one null guard is enough")
        self.assertIn("horizonTo: {after: horizonFrom, gap_days: {min: 0, max: 30}}", text, "no guard at all is still an order")
        self.assertNotIn("qty: {after", text)

    def test_order_rule_reads_only_comparisons_between_two_fields_of_one_kind(self):
        types = {"a": "date", "b": "date", "n": "decimal", "m": "decimal", "s": "string"}
        rule = draft._order_rule("a == null || b >= a", types, set())
        self.assertEqual((rule["kind"], rule["later"], rule["earlier"], rule["guarded"]), ("date", "b", "a", ["a"]))
        rule = draft._order_rule("n == null || n <= m", types, set())
        self.assertEqual((rule["kind"], rule["later"], rule["earlier"], rule["guarded"]), ("number", "m", "n", ["n"]))
        self.assertEqual(draft._order_rule("n == null || n <= m", types, {"n"})["guarded"], [], "a REQUIRED field cannot be left empty")
        self.assertIsNone(draft._order_rule("a == null || b >= a || c", types, set()), "a trailing term that is not a comparison")
        self.assertIsNone(draft._order_rule("x == null || b >= a", types, set()), "a guard on a field outside the comparison")
        self.assertIsNone(draft._order_rule("a >= s", types, set()), "a date against a string is not an order")
        self.assertIsNone(draft._order_rule("a > 0", types, set()), "a literal is not a field")

    def test_a_number_ordering_leaves_the_optional_smaller_field_empty(self):
        # ecommerce 1.0.0: salePrice == null || salePrice <= price, and Mockuper drew a sale price above the price
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][0]["fields"] += [{"name": "salePrice", "type": "decimal"}, {"name": "price", "type": "decimal", "required": True}]
        pack["concepts"][0]["invariants"] = [{"name": "SaleNotAbovePrice", "expr": "salePrice == null || salePrice <= price"}]
        text = draft.draft(pack, [PROBE], _api())["yaml"]
        self.assertIn("salePrice: {null_rate: 1}", text)
        self.assertNotIn("price: {null_rate", text)

    def test_two_required_numbers_ordered_by_an_invariant_get_disjoint_value_lists(self):
        # ecommerce 1.0.0 / marketplace 1.0.1: orderTotal >= itemsTotal, both required: nothing can be left empty
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][0]["fields"] += [{"name": "itemsTotal", "type": "decimal", "required": True},
                                          {"name": "orderTotal", "type": "decimal", "required": True}]
        pack["concepts"][0]["invariants"] = [{"name": "OrderTotalCoversItems", "expr": "orderTotal >= itemsTotal"}]
        text = draft.draft(pack, [PROBE], _api())["yaml"]
        self.assertIn("itemsTotal: {values: [5, 10, 15, 20]}", text)
        self.assertIn("orderTotal: {values: [25, 50, 75, 100]}", text)
        low, high = draft.LOWER_VALUES, draft.UPPER_VALUES
        self.assertLessEqual(max(low), min(high), "every value of the lower list is below every value of the upper one")

    def test_a_unique_invariant_over_several_fields_becomes_a_unique_group(self):
        # payroll-br 1.0.1: OnePayslipPerEmployeePerRun is {"type": "unique", "fields": ["run", "employeeUserId"]}, not a field flag
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][0]["fields"] += [{"name": "run", "type": "string"}, {"name": "employeeUserId", "type": "string"}]
        pack["concepts"][0]["invariants"] = [{"name": "OnePerRun", "type": "unique", "fields": ["run", "employeeUserId"]},
                                             {"name": "OneCode", "type": "unique", "fields": ["name"]}]
        pack["concepts"][0]["indexes"] = [{"name": "ix", "fields": ["name", "taxId"], "unique": True}, {"name": "iy", "fields": ["name"]}]
        text = draft.draft(pack, [PROBE], _api())["yaml"]
        self.assertIn('["run", "employeeUserId"]', text)
        self.assertIn('["name", "taxId"]', text, "a unique index is a unique group too")
        facts = draft._concept_facts("shop-br", pack["concepts"][0], set())
        self.assertIn("name", facts["unique"], "a one-field unique invariant is a plain unique column")

    def test_the_text_columns_of_a_unique_group_are_made_locally_but_a_reference_is_not(self):
        # payroll-br: "UNIQUE composto ['run', 'employeeUserId'] inclui coluna(s) de IA ['employeeUserId']"
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][0]["fields"] += [{"name": "run", "type": "reference", "reference": {"target": "shop-br::Order"}},
                                          {"name": "employeeUserId", "type": "string"}]
        pack["concepts"][0]["invariants"] = [{"name": "OnePerRun", "type": "unique", "fields": ["run", "employeeUserId"]}]
        api = _api()
        api["components"]["schemas"]["shop-br__Customer"] = {"properties": {
            "run": {"type": "string", "x-npdev-ref": "shop-br__Order"}, "employeeUserId": {"type": "string", "maxLength": 40}}}
        text = draft.draft(pack, [PROBE], api)["yaml"]
        self.assertIn("employeeUserId: {strategy: local, faker: ean8}", text)
        self.assertNotIn("run: {strategy: local", text, "a reference takes the target's ids")

    def test_an_optional_reference_that_an_invariant_of_the_table_mentions_stays_linked(self):
        # shipping 1.0.1 inside ecommerce: CarrierRequiredOnceDispatched needs carrierId, so it cannot be left empty
        dep = {"pack": "promo", "version": "1.0.0", "concepts": [{
            "name": "Coupon", "fields": [{"name": "label", "type": "string"}], "invariants": []}]}
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][1]["invariants"] = [{"name": "CouponWhenShipped", "expr": "status != 'SHIPPED' || coupon != null"}]
        text = draft.draft(pack, [PROBE], _api(), [dep])["yaml"]
        self.assertNotIn("coupon: {null_rate: 1}", text)
        plain = draft.draft(PACK, [PROBE], _api(), [dep])["yaml"]
        self.assertIn("coupon: {null_rate: 1}", plain, "without the invariant the optional reference is still left empty")

    def test_states_that_need_an_optional_field_mockuper_cannot_fill_are_left_out_of_the_final_states(self):
        # shipping 1.0.1: status == 'DRAFT' || status == 'READY' || status == 'CANCELLED' || carrierId != null; Mockuper found no carrier
        # of the shipment's organization, wrote carrierId NULL (null_rate: 0 does not change that) and the DISPATCHED transition failed
        self.assertEqual(draft._state_limit("status == 'DRAFT' || status == 'READY' || carrierId != null"),
                         {"field": "status", "values": ["DRAFT", "READY"], "needs": "carrierId"})
        self.assertIsNone(draft._state_limit("a == 'X' || b == 'Y' || c != null"), "two different fields are not a state test")
        self.assertIsNone(draft._state_limit("status == 'DRAFT'"), "no field that is needed")
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][1]["invariants"] = [{"name": "CouponOnceShipped", "expr": "status == 'NEW' || coupon != null"}]
        api = _api()
        api["components"]["schemas"]["shop-br__Order"]["properties"]["status"] = {"type": "string", "enum": ["NEW", "SHIPPED"]}
        text = draft.draft(pack, [PROBE], api)["yaml"]
        self.assertIn("status: {weights: {NEW: 1}}", text)

    def test_an_either_or_zero_invariant_keeps_the_second_amount_at_zero(self):
        # payroll-br 1.0.1: PayItem OneSideOnly = earningAmount == 0 || deductionAmount == 0
        self.assertEqual(draft._zero_sides("earningAmount == 0 || deductionAmount == 0"), ["earningAmount", "deductionAmount"])
        self.assertIsNone(draft._zero_sides("a == 0 || b > 0"))
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][0]["fields"] += [{"name": "earningAmount", "type": "decimal"}, {"name": "deductionAmount", "type": "decimal"}]
        pack["concepts"][0]["invariants"] = [{"name": "OneSideOnly", "expr": "earningAmount == 0 || deductionAmount == 0"}]
        self.assertIn("deductionAmount: {values: [0]}", draft.draft(pack, [PROBE], _api())["yaml"])

    def test_an_optional_reference_some_role_may_not_write_is_left_out_of_what_is_sent(self):
        # mrp 1.0.1: PlannedOrder.purchaseOrder is the buyer's field; the planner's rows were FIELD_SCOPE_DENIED
        def order_body(writer_role: str) -> str:
            pack = json.loads(json.dumps(PACK))
            pack["concepts"][1]["fields"] += [{"name": "approver", "type": "reference", "reference": {"target": "shop-br::Customer"},
                                               "access": {"write": "$user.roles.contains(role('" + writer_role + "'))"}}]
            text = draft.draft(pack, [PROBE], _api())["yaml"]
            return text.split("shop-br__Order:" + chr(10) + "        path:")[1].split("shop-br__OrderLine")[0]
        self.assertNotIn("approver", order_body("admin2"), "the boss may not write it: it is not in the body")
        self.assertIn('approver: "{approver}"', order_body("boss"), "control: when the boss may write it, it is sent")

    def test_a_child_that_can_be_written_only_while_its_parent_is_in_a_state_pins_the_parent_there(self):
        # mrp 1.0.1: PlannedOrder's write rule needs parentField('run', 'status') == 'OPEN'; Mockuper moves every run on before the children
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][2]["access"] = {"write": "$user.roles.contains(role('boss')) && parentField('order', 'status') == 'NEW'"}
        api = _api()
        api["components"]["schemas"]["shop-br__OrderLine"] = {"required": ["order"], "properties": {
            "order": {"type": "string", "x-npdev-ref": "shop-br__Order"}}}
        api["components"]["schemas"]["shop-br__Order"]["properties"]["status"] = {"type": "string", "enum": ["NEW", "SHIPPED"]}
        text = draft.draft(pack, [PROBE], api)["yaml"]
        order = text.split("  shop-br__Order:")[1].split("  shop-br__OrderLine:")[0]
        self.assertIn("status: {weights: {NEW: 1}}", order)

    def test_a_role_the_field_rules_hold_out_of_a_field_does_not_send_it(self):
        # payroll-br 1.0.1: esocialStatus is writable by the payroll manager only; the clerk's rows were FIELD_SCOPE_DENIED
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][0]["fields"] += [
            {"name": "approvedNote", "type": "string", "access": {"write": "$user.roles.contains('ADMIN') || $user.roles.contains(role('boss'))"}},
            {"name": "name2", "type": "string", "required": True, "access": {"write": "$user.roles.contains(role('clerk')) || $user.roles.contains(role('boss'))"}}]
        text = draft.draft(pack, [PROBE], _api())["yaml"]
        customer = [line for line in text.split("output:")[1].splitlines() if line.strip().startswith("shop-br__Customer:")][0]
        self.assertIn("omit: [", customer)
        self.assertIn('"approvedNote"', customer, "the clerk may not write it, so it is never sent")
        self.assertNotIn("name2", customer, "a field both roles may write is sent")

    def test_the_other_packs_invariants_and_unique_fields_reach_the_draft_through_dependency_docs(self):
        # rentals 1.2.0 contains e-signature, whose CompletedNotBeforeSent is invisible in rentals' own pack.json
        dep = {"pack": "shipping", "version": "1.0.0", "concepts": [{
            "name": "Carrier", "fields": [{"name": "sentAt", "type": "datetime"}, {"name": "completedAt", "type": "datetime"},
                                          {"name": "code", "type": "string", "unique": True}],
            "invariants": [{"name": "CompletedNotBeforeSent", "expr": "completedAt == null || sentAt == null || completedAt >= sentAt"}]}]}
        api = _api()
        api["components"]["schemas"]["shipping__Carrier"] = {"properties": {"code": {"type": "string", "maxLength": 20}}}
        text = draft.draft(PACK, [PROBE], api, [dep])["yaml"]
        carrier = text.split("  shipping__Carrier:")[1].split("  shop-br__")[0].split("  promo__")[0]
        self.assertIn("completedAt: {after: sentAt", carrier)
        self.assertIn('unique: ["code"]', carrier)
        self.assertEqual(draft.draft(PACK, [PROBE], api)["yaml"].count("completedAt"), 0, "without the dependency docs nothing is known")

    def test_load_dependency_docs_reads_the_composed_packs_except_the_one_under_test(self):
        with tempfile.TemporaryDirectory() as tmp:
            run = Path(tmp)
            for pid in ("mine", "dep-a", "dep-b"):
                folder = run / "compose" / "packs" / pid
                folder.mkdir(parents=True)
                (folder / "pack.json").write_text(json.dumps({"pack": pid, "concepts": []}), encoding="utf-8")
            (run / "compose" / "packs" / "broken").mkdir()
            (run / "compose" / "packs" / "broken" / "pack.json").write_text("{not json", encoding="utf-8")
            self.assertEqual([d["pack"] for d in draft.load_dependency_docs(run, "mine")], ["dep-a", "dep-b"])
            self.assertEqual(draft.load_dependency_docs(run / "nowhere", "mine"), [])

    def test_the_demo_is_always_pt_br_because_mockuper_brazilian_providers_exist_only_there(self):
        self.assertIn("locale: pt_BR", self.text)
        self.assertIn("texts in Brazilian Portuguese", self.text)

    def test_unique_rollup_and_stamp_columns(self):
        self.assertIn('unique: ["taxId"]', self.text)
        self.assertIn("lineCount: {strategy: local, null_rate: 1}", self.text)
        self.assertEqual(self.text.count("ownerId: {strategy: local, null_rate: 1}"), 2)

    def test_a_rollup_the_api_docs_marks_readonly_gets_no_null_rule_because_mockuper_refuses_one_on_a_server_column(self):
        # marketplace/mrp/payroll-br: "Payout.orderCount nao aceita regra de nulos (estrategia server)" once the platform marked rollups readOnly
        api = _api()
        api["components"]["schemas"]["shop-br__Order"]["properties"]["lineCount"] = {"type": "integer", "readOnly": True}
        text = draft.draft(PACK, [PROBE], api)["yaml"]
        self.assertNotIn("lineCount: {strategy: local", text)
        self.assertIn("ownerId: {strategy: local, null_rate: 1}", text, "a stamped column is not readOnly: it keeps its null rule")

    def test_a_child_has_per_parent_and_an_owner_scoped_child_follows_its_parents_creator(self):
        self.assertIn("per_parent: {shop-br__Order: {min: 1, max: 3}}", self.text)
        self.assertIn("shop-br__OrderLine: {path: /api/concepts/shop_br_order_lines, as_parent: shop-br__Order, omit: [\"ownerId\"]}", self.text)

    def test_a_table_with_a_lifecycle_gets_a_body_template_without_rollups_or_stamps(self):
        body = self.text.split("shop-br__Order:\n        path:")[1].split("shop-br__OrderLine")[0]
        self.assertIn('status: "{status}"', body)
        self.assertNotIn("lineCount", body)
        self.assertNotIn("ownerId", body)
        self.assertNotIn("omit:", body)

    def test_rows_are_split_exactly_over_the_identities_that_can_create(self):
        self.assertEqual(draft._distribute(10, ["a", "b", "c"]), {"a": 4, "b": 3, "c": 3})
        self.assertIn("shop-br__Customer: {path: /api/concepts/shop_br_customers, as: {clerk: 4, clerk2: 4}}", self.text)

    def test_the_draft_is_a_demo_the_workshop_static_check_accepts_except_for_the_cache(self):
        with tempfile.TemporaryDirectory() as tmp:
            pack_dir = Path(tmp)
            result = draft.write(pack_dir / "demo", PACK, [PROBE], _api())
            self.assertTrue((pack_dir / "demo" / "notes.txt").is_file())
            problems = pop.static_problems(pack_dir)
            self.assertEqual(len(problems), 1, problems)
            self.assertIn("demo/cache/", problems[0])
            doc = json.loads((pack_dir / "demo" / "identities.json").read_text(encoding="utf-8"))
            self.assertEqual(doc, result["identities"])

    def test_the_draft_is_ascii_so_a_public_pack_never_carries_accented_text_from_it(self):
        self.text.encode("ascii")

    def test_as_parent_only_when_the_parents_creators_may_create_the_child_too(self):
        order_block = self.text.split("shop-br__Order:\n        path:")[1].split("shop-br__OrderLine")[0]
        self.assertNotIn("as_parent", order_block, "customers are made by CLERK, orders by BOSS: the clerk could not add the order")
        self.assertIn("as: {boss: ", order_block)

    def test_a_text_column_with_a_minimum_length_gets_an_exact_size_hint_because_mockuper_only_knows_maxlength(self):
        api = _api()
        api["components"]["schemas"]["shop-br__Customer"] = {"properties": {
            "taxId": {"type": "string", "minLength": 8, "maxLength": 8}, "name": {"type": "string", "maxLength": 40},
            "code": {"type": "string", "minLength": 3, "maxLength": 9}, "flag": {"type": "string", "minLength": 1}}}
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][0]["fields"][0]["domainType"] = "tax::TaxId"
        text = draft.draft(pack, [PROBE], api)["yaml"]
        self.assertIn('taxId: {strategy: llm_rows, hint: "a valid tax::TaxId value, exactly 8 characters"}', text)
        self.assertIn('code: {strategy: llm_rows, hint: "a value of between 3 and 9 characters"}', text)
        self.assertNotIn("name: {strategy: llm_rows", text, "a maximum alone is respected by Mockuper already")
        self.assertNotIn("flag: {strategy", text, "a minimum of 1 is just 'not empty'")

    def test_a_unique_text_column_is_made_locally_never_by_the_ai(self):
        # Customer.taxId is unique in PACK; in the api-docs it is plain text (no size) -> a Faker number, not the AI
        api = _api()
        api["components"]["schemas"]["shop-br__Customer"] = {"properties": {"taxId": {"type": "string", "maxLength": 20},
                                                                             "name": {"type": "string"}}}
        text = draft.draft(PACK, [PROBE], api)["yaml"]
        self.assertIn("taxId: {strategy: local, faker: ean8}", text)
        self.assertNotIn("name: {strategy: local", text, "a column that is not unique stays with Mockuper's own choice")
        api["components"]["schemas"]["shop-br__Customer"]["properties"]["taxId"]["maxLength"] = 5
        self.assertIn("taxId: {strategy: local, faker: word}", draft.draft(PACK, [PROBE], api)["yaml"], "ean8 would not fit 5 characters")

    def test_a_unique_column_with_an_exact_size_keeps_the_ai_hint_and_says_so(self):
        api = _api()
        api["components"]["schemas"]["shop-br__Customer"] = {"properties": {"taxId": {"type": "string", "minLength": 11, "maxLength": 11}}}
        result = draft.draft(PACK, [PROBE], api)
        self.assertIn('taxId: {strategy: llm_rows, hint: "a value of exactly 11 characters"}', result["yaml"])
        self.assertNotIn("taxId: {strategy: local", result["yaml"])
        self.assertTrue(any("taxId is unique AND has an exact size" in n for n in result["notes"]))

    def test_a_domain_typed_column_picks_from_the_examples_of_its_type_and_spends_no_ai(self):
        api = _api()
        api["components"]["schemas"]["shop-br__Customer"] = {"properties": {
            "taxId": {"type": "string", "maxLength": 20, "x-npdev-examples": ["12345678909"]},
            "name": {"type": "string", "minLength": 8, "maxLength": 8, "x-npdev-examples": ["01001000", "20040020"]}}}
        text = draft.draft(PACK, [PROBE], api)["yaml"]
        self.assertIn('name: {values: ["01001000", "20040020"]}', text)
        self.assertNotIn("name: {strategy: llm_rows", text, "the examples replace the size hint")
        self.assertNotIn("taxId: {values", text, "a unique column cannot be filled from a short list without repeats")
        self.assertIn("taxId: {strategy: local, faker: ean8}", text)

    def test_a_unique_reference_is_one_to_one_so_never_faker_and_never_more_rows_than_its_target(self):
        # shipping 1.0.1: Carrier.organizationId is UNIQUE and points at contacts::Organization (5 rows): 8 carriers could not be made
        pack = {"pack": "ship", "version": "1.0.0", "concepts": [
            {"name": "Carrier", "fields": [{"name": "organizationId", "type": "reference", "required": True, "unique": True,
                                            "reference": {"target": "contacts::Organization"}}]}]}
        api = {"paths": {"/api/concepts/ship_carriers": {"post": {"operationId": "createship__Carrier"}},
                         "/api/concepts/contacts_organizations": {"post": {"operationId": "createcontacts__Organization"}}},
               "components": {"schemas": {"ship__Carrier": {"required": ["organizationId"], "properties": {
                   "organizationId": {"type": "string", "x-npdev-ref": "contacts__Organization"}}},
                   "contacts__Organization": {"properties": {}}}}}
        text = draft.draft(pack, [{"users": [], "steps": []}], api)["yaml"]
        self.assertIn("  ship__Carrier:\n    rows: 5\n", text, "one carrier per organization: no more rows than the 5 organizations")
        self.assertNotIn("organizationId: {strategy: local", text)

    def test_a_hash_column_is_a_local_sha256_and_a_unique_name_is_a_word_not_a_number(self):
        api = _api()
        api["components"]["schemas"]["shop-br__Customer"] = {"properties": {
            "checksumSha256": {"type": "string", "maxLength": 64}, "name": {"type": "string", "maxLength": 80},
            "taxId": {"type": "string", "maxLength": 20}}}
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][0]["fields"][1]["unique"] = True   # Customer.name unique too
        text = draft.draft(pack, [PROBE], api)["yaml"]
        self.assertIn("checksumSha256: {strategy: local, faker: sha256}", text)
        self.assertIn("name: {strategy: local, faker: word}", text)
        self.assertIn("taxId: {strategy: local, faker: ean8}", text, "a code-like unique column stays a number")

    def test_a_column_of_512_or_more_characters_is_a_local_sentence_not_an_ai_answer(self):
        api = _api()
        api["components"]["schemas"]["shop-br__Customer"] = {"properties": {
            "name": {"type": "string", "maxLength": 1024}, "taxId": {"type": "string", "maxLength": 20},
            "email": {"type": "string", "maxLength": 511}}}
        text = draft.draft(PACK, [PROBE], api)["yaml"]
        self.assertIn("name: {strategy: local, faker: sentence}", text)
        self.assertNotIn("email: {strategy: local", text, "511 characters is still a field a person reads")

    def test_a_table_no_probe_creates_falls_back_to_admin_and_says_so(self):
        result = draft.draft(PACK, [{"users": [], "steps": []}], _api())
        self.assertEqual([i["name"] for i in result["identities"]["identities"]], ["admin"])
        self.assertTrue(any("creates it as ADMIN" in n for n in result["notes"]))


class WorkshopDraftTest(unittest.TestCase):
    def test_the_workshop_saves_the_api_docs_and_writes_the_draft_beside_them_and_says_so(self):
        import npdev_pack_workshop as workshop
        with tempfile.TemporaryDirectory() as tmp:
            run = Path(tmp)
            said = workshop._run_draft(run, PACK, [PROBE], "http://127.0.0.1:1", "key", fetch=lambda url, key: json.dumps(_api()).encode())
            self.assertIn("populate/demo-draft/", said)
            self.assertTrue((run / "populate" / "api-docs.json").is_file())
            for name in ("identities.json", "mockuper.yaml", "notes.txt"):
                self.assertTrue((run / "populate" / "demo-draft" / name).is_file(), name)

    def test_a_failing_fetch_is_reported_never_raised(self):
        import npdev_pack_workshop as workshop

        def boom(url, key):
            raise OSError("down")
        with tempfile.TemporaryDirectory() as tmp:
            self.assertIn("no draft demo/ could be written", workshop._run_draft(Path(tmp), PACK, [PROBE], "http://127.0.0.1:1", "k", fetch=boom))


if __name__ == "__main__":
    unittest.main()
