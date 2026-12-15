"""The demo/ draft (npdev_pack_demo_draft): what is derived from the pack, its probes and the app's api-docs, and that the draft is a
demo/ the workshop's own static check accepts (everything except the cache, which only the AI run can make)."""

from __future__ import annotations

import json
import re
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

    def test_a_parent_of_few_rows_keeps_its_active_flag_true(self):
        # returns 1.0.0: the AI plan pointed children only at "sales__Customer.active = true", and the ONE Customer row drew active=false
        api = _api()
        flag = {"type": "boolean"}
        api["components"]["schemas"]["promo__Coupon"]["properties"]["active"] = flag      # one row (light): pinned
        api["components"]["schemas"]["shipping__Carrier"]["properties"]["active"] = flag  # five rows: left to Mockuper
        api["components"]["schemas"]["shop-br__Order"]["properties"]["active"] = flag     # nothing points at it: left alone
        text = draft.draft(PACK, [PROBE], api)["yaml"]
        coupon = []
        for line in text.split("  promo__Coupon:" + chr(10), 1)[1].splitlines():
            if not line.startswith("    "):   # the next table (two spaces) or a section ends this one
                break
            coupon.append(line)
        self.assertTrue(any("active: {values: [true]}" in line for line in coupon), coupon)
        self.assertEqual(text.count("active: {values: [true]}"), 1, "only the table of few rows is pinned")

    def test_an_optionally_referenced_table_is_loaded_with_one_row_and_an_unreferenced_one_is_excluded(self):
        # promo__Coupon: only an OPTIONAL reference points at it -> Mockuper still wants rows in it (even with null_rate: 1), so ONE row.
        # promo__Banner: nothing included links to it -> excluded from the run (Mockuper refuses to exclude a linked table).
        api = _api()
        api["paths"]["/api/concepts/promo_banners"] = {"post": {"operationId": "createpromo__Banner"}}
        api["components"]["schemas"]["promo__Banner"] = {"properties": {}}
        text = draft.draft(PACK, [PROBE], api)["yaml"]
        self.assertIn('exclude_paths: ["/api/v1/flows/*", "/api/concepts/promo_banners"]', text)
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

    def test_mockuper_is_told_not_to_guess_a_foreign_key_from_the_start_of_a_column_name(self):
        # fiscal-br: Organization.taxId (a CNPJ) became a foreign key to TaxProfile ("tax" is its prefix) and was written as a UUID
        self.assertIn("\n  name_prefix: false\n", draft.draft(PACK, [PROBE], _api())["yaml"])

    def test_a_flows_execute_route_is_never_a_table_to_seed(self):
        # leave 3.0.0 / approval-tiers 1.0.0: Mockuper POSTed /api/v1/flows/<flow>/execute with an empty body and the flow's invariants
        # answered 422 INVARIANT_FAILED. A flow is an action: the draft always excludes the whole flows route, with or without other packs' tables.
        text = draft.draft(PACK, [PROBE], _api())["yaml"]
        self.assertIn('exclude_paths: ["/api/v1/flows/*"]', text)
        self.assertEqual(1, text.count("exclude_paths:"))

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

    def test_a_start_end_pair_of_date_times_lasts_minutes_and_every_other_order_keeps_its_days(self):
        # Opus review 2026-12-08: a booking's endsAt came 15-30 days after its startsAt in barbershop, beauty-salon and online-booking
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][0]["fields"] += [{"name": n, "type": t} for n, t in (
            ("startsAt", "datetime"), ("endsAt", "datetime"), ("openedAt", "datetime"), ("closedAt", "datetime"),
            ("beginsOn", "date"), ("endsOn", "date"), ("startedAt", "datetime"), ("finishedAt", "date"))]
        pack["concepts"][0]["invariants"] = [
            {"name": "EndsAfterStarts", "expr": "endsAt > startsAt"},
            {"name": "ClosedAfterOpened", "expr": "openedAt == null || closedAt >= openedAt"},    # date-times, but not a start/end span
            {"name": "DatesOnly", "expr": "endsOn >= beginsOn"},                                   # dates, not date-times
            {"name": "MixedKinds", "expr": "finishedAt >= startedAt"}]                             # one date-time, one date
        text = draft.draft(pack, [PROBE], _api())["yaml"]
        self.assertIn("endsAt: {after: startsAt, gap_minutes: {min: 30, max: 90}, gap_step_minutes: 15}", text)
        self.assertNotIn("endsAt: {after: startsAt, gap_days", text)
        self.assertIn("closedAt: {after: openedAt, gap_days: {min: 0, max: 30}}", text, "a date-time pair that is not a start/end span keeps days")
        self.assertIn("endsOn: {after: beginsOn, gap_days: {min: 0, max: 30}}", text, "dates keep days")
        self.assertIn("finishedAt: {after: startedAt, gap_days: {min: 0, max: 30}}", text, "one date-time and one date is not a minutes span")
        self.assertEqual(1, text.count("gap_minutes"))

    def test_an_order_whose_earlier_date_is_a_birth_date_gets_no_after_rule(self):
        # livestock 1.0.0 (exitDate / birthDate) and tours 1.0.0 (departureOn / birthDate): Mockuper generates a column named *birth* as a
        # birth date BEFORE the period and refuses `after` on it ("duas colunas de data locais diferentes"), so the order holds without one
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][0]["fields"] += [{"name": "birthDate", "type": "date"}, {"name": "exitDate", "type": "date"},
                                          {"name": "madeOn", "type": "date"}, {"name": "expiresOn", "type": "date"}]
        pack["concepts"][0]["invariants"] = [
            {"name": "ExitNotBeforeBirth", "expr": "birthDate == null || exitDate >= birthDate"},
            {"name": "ExpiresAfterMade", "expr": "madeOn == null || expiresOn > madeOn"}]
        result = draft.draft(pack, [PROBE], _api())
        self.assertNotIn("exitDate: {after", result["yaml"])
        self.assertIn("expiresOn: {after: madeOn", result["yaml"], "an order between two ordinary dates keeps its rule")
        self.assertTrue(any("exitDate" in n and "birthDate" in n and "no `after` rule" in n for n in result["notes"]))

    def test_an_optional_unique_reference_to_another_packs_table_is_linked_and_made_by_admin(self):
        # church 1.0.0 (ChurchMember.person), barbershop, studio-classes, property-sales: Mockuper reads the uniqueness from the api-docs and
        # refuses a null rule on a unique column ("PK/UNIQUE: nao pode ter NULL por regra"), so the column is a real link; the rows are made
        # by ADMIN, a role that can read the target (a bond to a row the writer cannot read is refused, REG-336)
        pack = json.loads(json.dumps(PACK))
        order = next(c for c in pack["concepts"] if c["name"] == "Order")
        order["fields"].append({"name": "coupon", "type": "reference", "unique": True, "reference": {"target": "promo::Coupon"}})
        result = draft.draft(pack, [PROBE], _api())
        order_block = result["yaml"].split("  shop-br__Order:")[1].split("  shop-br__OrderLine:")[0]
        self.assertNotIn("coupon: {null_rate", order_block)
        self.assertIn('unique: ["coupon"]', order_block)
        sent = result["yaml"].split("shop-br__Order:" + chr(10) + "        path:")[1].split("shop-br__OrderLine")[0]
        self.assertIn("as: {admin: ", sent, "the boss made orders in the probe, but this table needs a role that reads promo::Coupon")
        self.assertNotIn("boss", sent.split("body:")[0])
        self.assertTrue(any("shop-br__Order.coupon" in n and "cannot be left empty" in n for n in result["notes"]))
        # the same column that is NOT unique stays empty, as before
        pack2 = json.loads(json.dumps(PACK))
        next(c for c in pack2["concepts"] if c["name"] == "Order")["fields"].append(
            {"name": "coupon", "type": "reference", "reference": {"target": "promo::Coupon"}})
        order_block2 = draft.draft(pack2, [PROBE], _api())["yaml"].split("  shop-br__Order:")[1].split("  shop-br__OrderLine:")[0]
        self.assertIn("coupon: {null_rate: 1}", order_block2)

    def test_a_child_with_a_unique_reference_gets_one_row_per_parent_and_its_target_as_many_rows_as_parents(self):
        # property-sales 1.0.0: 1-3 showings per listing, each with a UNIQUE link to ONE appointment row; Mockuper refused the plan
        # ("UNIQUE declarado, mas so ha 1 valor possivel para 8 linha(s)")
        api = _api()
        api["components"]["schemas"]["shop-br__OrderLine"] = {"required": ["order"], "properties": {
            "order": {"type": "string", "x-npdev-ref": "shop-br__Order"},
            "coupon": {"type": "string", "x-npdev-ref": "promo__Coupon", "x-npdev-unique": True}}}
        text = draft.draft(PACK, [PROBE], api)["yaml"]
        line_block = text.split("  shop-br__OrderLine:" + chr(10))[1].split(chr(10) + "  ")[0]
        self.assertIn("per_parent: {shop-br__Order: {min: 1, max: 1}}", line_block)
        # Order is itself a child (1-3 per customer, 8 customers): up to 24 orders, one line each, so 24 coupons
        self.assertIn("  promo__Coupon:" + chr(10) + "    rows: 24", text, "as many coupons as there are lines (one per order)")
        plain = draft.draft(PACK, [PROBE], _api())["yaml"]
        self.assertIn("per_parent: {shop-br__Order: {min: 1, max: 3}}", plain, "a child with no unique link keeps 1-3 per parent")
        self.assertIn("  promo__Coupon:" + chr(10) + "    rows: 1", plain)
        # a unique link to a table that already has its usual rows (marketplace SellerListing.listing) is left exactly as it was
        api2 = _api()
        api2["components"]["schemas"]["shop-br__OrderLine"] = {"required": ["order"], "properties": {
            "order": {"type": "string", "x-npdev-ref": "shop-br__Order"},
            "carrier": {"type": "string", "x-npdev-ref": "shipping__Carrier", "x-npdev-unique": True}}}
        kept = draft.draft(PACK, [PROBE], api2)["yaml"]
        self.assertIn("per_parent: {shop-br__Order: {min: 1, max: 3}}", kept)
        self.assertIn("  shipping__Carrier:" + chr(10) + "    rows: 5", kept)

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

    def test_a_conjunction_with_a_literal_bound_still_orders_the_two_fields(self):
        # grades 1.0.0 GradeWithinMaximum: score >= 0 && score <= maxScore, and Mockuper drew a score above the maximum (422)
        types = {"score": "decimal", "maxScore": "decimal"}
        rules = draft._order_rules("score >= 0 && score <= maxScore", types, {"score", "maxScore"})
        self.assertEqual([(r["kind"], r["later"], r["earlier"], r["guarded"]) for r in rules], [("number", "maxScore", "score", [])])
        self.assertEqual(draft._order_rules("score >= 0", types, set()), [], "a literal bound is no order")
        self.assertEqual(draft._order_rules("score == null || score <= maxScore", types, set())[0]["guarded"], ["score"], "no `&&`: as before")
        self.assertEqual(draft._order_rules("score >= 0 && (score <= maxScore || maxScore == null)", types, set()), [],
                         "a mix of `&&` and `||` is left alone")
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][0]["fields"] += [{"name": "score", "type": "decimal", "required": True},
                                          {"name": "maxScore", "type": "decimal", "required": True}]
        pack["concepts"][0]["invariants"] = [{"name": "GradeWithinMaximum", "expr": "score >= 0 && score <= maxScore"}]
        text = draft.draft(pack, [PROBE], _api())["yaml"]
        self.assertIn("score: {values: [5, 10, 15, 20]}", text)
        self.assertIn("maxScore: {values: [25, 50, 75, 100]}", text)

    def test_a_total_that_must_cover_two_charges_gets_values_that_always_cover_them(self):
        # ride-hailing 1.0.0 FareTotalCoversCharges: totalAmount >= baseFare + distanceCharge, and Mockuper drew a total below the sum (422)
        types = {"totalAmount": "decimal", "baseFare": "decimal", "distanceCharge": "decimal", "name": "string"}
        self.assertEqual(draft._sum_rule("totalAmount >= baseFare + distanceCharge", types), {"total": "totalAmount", "parts": ["baseFare", "distanceCharge"]})
        self.assertEqual(draft._sum_rule("baseFare + distanceCharge <= totalAmount", types)["total"], "totalAmount")
        self.assertIsNone(draft._sum_rule("totalAmount >= baseFare + name", types), "a text is no charge")
        self.assertIsNone(draft._sum_rule("totalAmount >= baseFare + baseFare", types), "three different fields")
        self.assertIsNone(draft._sum_rule("totalAmount >= baseFare", types), "not a sum")
        self.assertLess(2 * max(draft.LOWER_VALUES), min(draft.SUM_UPPER_VALUES), "any two charges stay below any total")
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][0]["fields"] += [{"name": n, "type": "decimal", "required": True} for n in ("baseFare", "distanceCharge", "totalAmount")]
        pack["concepts"][0]["invariants"] = [{"name": "FareTotalCoversCharges", "expr": "totalAmount >= baseFare + distanceCharge"}]
        text = draft.draft(pack, [PROBE], _api())["yaml"]
        self.assertIn("baseFare: {values: [5, 10, 15, 20]}", text)
        self.assertIn("distanceCharge: {values: [5, 10, 15, 20]}", text)
        self.assertIn("totalAmount: {values: [50, 75, 100, 150]}", text)

    def test_a_discount_that_must_not_exceed_the_line_subtotal_gets_values_that_always_hold(self):
        # quotes 1.0.2 DiscountNotExceedSubtotal: quantity * unitPrice >= discountAmount, and the repair-shop-sol climb was refused (422)
        types = {"quantity": "decimal", "unitPrice": "decimal", "discountAmount": "decimal", "name": "string"}
        self.assertEqual(draft._product_rule("quantity * unitPrice >= discountAmount", types), {"factors": ["quantity", "unitPrice"], "bound": "discountAmount"})
        self.assertIsNone(draft._product_rule("quantity * name >= discountAmount", types), "a text is no factor")
        self.assertIsNone(draft._product_rule("quantity * quantity >= discountAmount", types), "three different fields")
        self.assertIsNone(draft._product_rule("quantity >= discountAmount", types), "not a product")
        self.assertLessEqual(max(draft.PRODUCT_SMALL), min(draft.PRODUCT_QUANTITY) * min(draft.PRODUCT_PRICE), "any discount stays below any subtotal")
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][0]["fields"] += [{"name": n, "type": "decimal", "required": True} for n in ("quantity", "unitPrice", "discountAmount")]
        pack["concepts"][0]["invariants"] = [{"name": "DiscountNotExceedSubtotal", "expr": "quantity * unitPrice >= discountAmount"}]
        text = draft.draft(pack, [PROBE], _api())["yaml"]
        self.assertIn("quantity: {values: [1, 2, 3, 4, 5]}", text)
        self.assertIn("unitPrice: {values: [30, 45, 60, 90, 120, 180, 250]}", text)
        self.assertIn("discountAmount: {values: [0, 5, 10, 15, 20]}", text)

    def test_two_references_that_must_differ_get_distinct_from_and_the_pools_are_spread(self):
        # accounting-br 1.0.1 JournalLine DebitDiffersFromCredit: debitAccount != creditAccount, both references to LedgerAccount; Mockuper v4.6
        targets = {"debit": "acc::Ledger", "credit": "acc::Ledger", "other": "acc::Other", "memo": ""}
        self.assertEqual(draft._distinct_rule("debit != credit", targets), {"first": "debit", "second": "credit"})
        self.assertIsNone(draft._distinct_rule("debit != other", targets), "different tables")
        self.assertIsNone(draft._distinct_rule("debit != memo", targets), "a plain field")
        self.assertIsNone(draft._distinct_rule("debit != debit", targets), "the same field")
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][1]["fields"] += [{"name": n, "type": "reference", "reference": {"target": "shipping::Carrier"}} for n in ("fromCarrier", "toCarrier")]
        pack["concepts"][1]["invariants"] = [{"name": "FromDiffersFromTo", "expr": "fromCarrier != toCarrier"}]
        api = _api()
        api["components"]["schemas"]["shop-br__Order"]["properties"].update(
            {n: {"type": "string", "x-npdev-ref": "shipping__Carrier"} for n in ("fromCarrier", "toCarrier")})
        text = draft.draft(pack, [PROBE], api)["yaml"]
        self.assertIn("toCarrier: {distinct_from: fromCarrier}", text)
        self.assertIn("\npool_spread: true\n", text)

    def test_the_body_of_a_lifecycle_table_also_sends_the_required_fields_it_inherits(self):
        # food-delivery 1.0.2 FoodOrder specializes a delivery: dropoffAddress is required, the pack.json does not list it (400 on the create)
        api = _api()
        order = api["components"]["schemas"]["shop-br__Order"]
        order["properties"].update({"dropoffAddress": {"type": "string"}, "courierNote": {"type": "string"},
                                    "orderNumber": {"type": "string", "readOnly": True}})
        order["required"] = [*order["required"], "dropoffAddress", "orderNumber"]
        text = draft.draft(PACK, [PROBE], api)["yaml"]
        body = text.split("shop-br__Order:" + chr(10) + "        path:")[1].split("shop-br__OrderLine")[0]
        self.assertIn('dropoffAddress: "{dropoffAddress}"', body)
        self.assertNotIn("courierNote", body, "an optional inherited field stays out: the server may fill it in")
        self.assertNotIn("orderNumber", body, "a readOnly field is the server's")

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

    def test_a_unique_email_column_is_made_locally_as_an_email_not_as_an_8_digit_number(self):
        # online-booking's PortalAccount.email came out "72641958" (Opus review 2026-12-08)
        pack = json.loads(json.dumps(PACK))
        pack["concepts"][0]["fields"] += [{"name": "email", "type": "string"}, {"name": "recoveryEmail", "type": "string"}]
        pack["concepts"][0]["invariants"] = [{"name": "OneEmail", "type": "unique", "fields": ["email"]},
                                             {"name": "OneRecovery", "type": "unique", "fields": ["recoveryEmail"]}]
        api = _api()
        api["components"]["schemas"]["shop-br__Customer"] = {"properties": {
            "email": {"type": "string", "maxLength": 254}, "recoveryEmail": {"type": "string", "maxLength": 254}}}
        text = draft.draft(pack, [PROBE], api)["yaml"]
        self.assertIn("email: {strategy: local, faker: safe_email}", text)
        self.assertIn("recoveryEmail: {strategy: local, faker: safe_email}", text)
        self.assertNotIn("email: {strategy: local, faker: ean8}", text)

    def test_long_columns_are_local_only_when_no_person_writes_them_and_a_url_is_a_url(self):
        # messaging: body (4096) and bodyTemplate (4096) came out as the same neutral filler on every row, mediaUrl (1000) as a sentence
        api = {"components": {"schemas": {"t": {"properties": {
            "brCode": {"type": "string", "maxLength": 1024}, "body": {"type": "string", "maxLength": 4096},
            "bodyTemplate": {"type": "string", "maxLength": 4096}, "description": {"type": "string", "maxLength": 2000},
            "mediaUrl": {"type": "string", "maxLength": 1000}, "title": {"type": "string", "maxLength": 100}}}}}}
        self.assertEqual(draft._long_text_local(api, "t", set()), {"brCode": "sentence", "mediaUrl": "uri"})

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

    def test_a_field_named_exactly_when_a_state_is_reached_keeps_the_rows_out_of_it_and_the_field_empty(self):
        # radiology 1.0.0 RadiologyReport (and lab LabResult): ReportFinalNamesClinician `status != 'FINAL' || releasedToUserId != null` AND
        # ReportDraftNamesNobody `status == 'FINAL' || releasedToUserId == null`; Mockuper drew both columns alone and the server said 422
        needs = {"name": "FinalNames", "expr": "status != 'FINAL' || releasedTo != null"}
        only = {"name": "DraftNamesNobody", "expr": "status == 'FINAL' || releasedTo == null"}
        self.assertEqual(draft._presence_pairs([needs, only]), [{"field": "status", "value": "FINAL", "target": "releasedTo"}])
        self.assertEqual(draft._presence_pairs([needs]), [], "one direction alone is not the pair")
        self.assertEqual(draft._presence_pairs([only]), [])
        self.assertEqual(draft._presence_pairs([needs, {"name": "O", "expr": "status == 'DRAFT' || releasedTo == null"}]), [],
                         "the two rules must name the same state")

        def order_text(invariants):
            pack = json.loads(json.dumps(PACK))
            pack["concepts"][1]["fields"] += [{"name": "releasedTo", "type": "string"}]
            pack["concepts"][1]["invariants"] = invariants
            api = _api()
            props = api["components"]["schemas"]["shop-br__Order"]["properties"]
            props["status"] = {"type": "string", "enum": ["DRAFT", "FINAL"]}
            props["releasedTo"] = {"type": "string"}
            return draft.draft(pack, [PROBE], api)
        result = order_text([needs, only])
        self.assertIn("status: {weights: {DRAFT: 1}}", result["yaml"])
        self.assertIn("releasedTo: {null_rate: 1}", result["yaml"])
        self.assertTrue(any("no FINAL rows" in n for n in result["notes"]), "the demo says why it has no FINAL rows")
        control = order_text([needs])
        self.assertNotIn("releasedTo: {null_rate: 1}", control["yaml"], "control: one direction alone leaves the column to Mockuper")

    def test_an_optional_reference_to_this_packs_table_that_the_creator_cannot_read_is_left_empty(self):
        # delivery 1.0.3: DeliveryOrder.courierId points at a Courier that only ADMIN and the manager read; the customers who make the
        # orders got 422 bond_target_not_found (Mockuper picks the target at random)
        def order_yaml(tag_read: str) -> str:
            pack = json.loads(json.dumps(PACK))
            pack["concepts"].append({"name": "Tag", "access": {"read": tag_read}, "fields": [{"name": "label", "type": "string"}]})
            pack["concepts"][1]["fields"] += [{"name": "referrer", "type": "reference", "reference": {"target": "shop-br::Tag"}}]
            probe = json.loads(json.dumps(PROBE))
            probe["steps"].append({"name": "clerk makes a tag", "as": "c1", "method": "POST", "path": "/api/shop_br_tags", "expect": {"status": 201}})
            api = _api()
            api["paths"]["/api/concepts/shop_br_tags"] = {"post": {"operationId": "createshop-br__Tag"}, "get": {}}
            api["components"]["schemas"]["shop-br__Tag"] = {"properties": {"label": {"type": "string"}}}
            api["components"]["schemas"]["shop-br__Order"]["properties"]["referrer"] = {"type": "string", "x-npdev-ref": "shop-br__Tag"}
            return draft.draft(pack, [probe], api)["yaml"]
        self.assertIn("referrer: {null_rate: 1}", order_yaml("$user.roles.contains('ADMIN') || $user.roles.contains(role('clerk'))"),
                      "the boss makes the orders and can read no tag (the clerk makes them)")
        self.assertNotIn("referrer: {null_rate: 1}",
                         order_yaml("$user.roles.contains('ADMIN') || $user.roles.contains(role('clerk')) || $user.roles.contains(role('boss'))"),
                         "control: when the boss reads every tag the link stays")

    def test_a_table_whose_creators_read_no_row_of_a_required_parent_in_this_pack_is_made_by_admin(self):
        # delivery 1.0.3: ProofOfDelivery is made by the courier, who reads only the orders assigned to them; the customers made the orders
        # (422 bond_target_not_found on deliveryOrderId). The probe user makes it as a CLERK; the orders are read by ADMIN and the boss only.
        def note_text(order_read: str) -> tuple[str, list[str]]:
            pack = json.loads(json.dumps(PACK))
            pack["concepts"][1]["access"] = {"read": order_read}
            pack["concepts"].append({"name": "Note", "fields": [{"name": "order", "type": "reference", "required": True,
                                                                  "reference": {"target": "shop-br::Order"}}, {"name": "text", "type": "string"}]})
            probe = json.loads(json.dumps(PROBE))
            probe["steps"].append({"name": "clerk makes a note", "as": "c1", "method": "POST", "path": "/api/shop_br_notes", "expect": {"status": 201}})
            api = _api()
            api["paths"]["/api/concepts/shop_br_notes"] = {"post": {"operationId": "createshop-br__Note"}, "get": {}}
            api["components"]["schemas"]["shop-br__Note"] = {"required": ["order"], "properties": {
                "order": {"type": "string", "x-npdev-ref": "shop-br__Order"}, "text": {"type": "string"}}}
            result = draft.draft(pack, [probe], api)
            return result["yaml"], result["notes"]
        text, notes = note_text("$user.roles.contains('ADMIN') || $user.roles.contains(role('boss'))")
        self.assertRegex(text, r"shop-br__Note: \{path: /api/concepts/shop_br_notes, as: \{admin: ")
        self.assertTrue(any("shop-br__Note: made by ADMIN, not by CLERK" in n for n in notes), "the draft says why the clerk is held out")
        text, _notes = note_text("$user.roles.contains('ADMIN') || $user.roles.contains(role('boss')) || $user.roles.contains(role('clerk'))")
        self.assertRegex(text, r"shop-br__Note: \{path: /api/concepts/shop_br_notes, as: \{clerk", "control: a clerk who reads the orders keeps making notes")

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

    def test_free_text_is_written_in_portuguese_not_latin_lorem(self):
        self.assertRegex(self.text, r"(?m)^local_text: pt$")   # Mockuper's pt_BR free text otherwise falls back to lorem ipsum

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

    def test_an_owner_scoped_child_follows_a_parent_that_only_admin_makes(self):
        # physiotherapy 1.0.0: ExercisePlan is made by ADMIN alone, and a clinician writing a PlanExercise was refused (403 ROW_SCOPE_DENIED,
        # parentField('plan', 'ownerId') == $user.id): ADMIN, who owns the plans and may write any row, makes the exercises too
        probe = json.loads(json.dumps(PROBE))
        probe["steps"] = [s for s in probe["steps"] if "shop_br_orders" not in s["path"]]
        line = "shop-br__OrderLine: {path: /api/concepts/shop_br_order_lines, as_parent: shop-br__Order, omit: [\"ownerId\"]}"
        plain = draft.draft(PACK, [probe], _api())["yaml"]
        self.assertNotIn(line, plain, "no rule ties the line to the owner of its order: the boss who made the line keeps making it")
        pack = json.loads(json.dumps(PACK))
        next(c for c in pack["concepts"] if c["name"] == "OrderLine")["access"] = {
            "write": "$user.roles.contains('ADMIN') || $user.roles.contains(role('BOSS')) && parentField('order', 'ownerId') == $user.id"}
        text = draft.draft(pack, [probe], _api())["yaml"]
        self.assertIn(line, text)
        self.assertIn("as: {admin: ", text.split("shop-br__Order:" + chr(10) + "        path:")[1].split("shop-br__OrderLine")[0])

    def test_an_owner_scoped_child_follows_its_parents_creator_only_when_that_role_may_write_any_row(self):
        # ride-hailing TripRating (a rider is refused the trip a dispatcher made: 422 bond_target_not_found) and fleet FuelLog: the role the
        # probe used reads only its own rows; the parent's creator is a role the child's write rule lets write ANY row
        probe = json.loads(json.dumps(PROBE))
        for step in probe["steps"]:
            if "shop_br_order_lines" in step["path"]:
                step["as"] = "c1"   # a clerk makes the lines, a boss makes the orders
        line = "shop-br__OrderLine: {path: /api/concepts/shop_br_order_lines, as_parent: shop-br__Order, omit: [\"ownerId\"]}"
        self.assertNotIn(line, draft.draft(PACK, [probe], _api())["yaml"], "no write rule: nothing says the boss may write a line")

        def with_write(rule: str) -> str:
            pack = json.loads(json.dumps(PACK))
            next(c for c in pack["concepts"] if c["name"] == "OrderLine")["access"] = {"write": rule}
            return draft.draft(pack, [probe], _api())["yaml"]

        self.assertIn(line, with_write("$user.roles.contains('ADMIN') || $user.roles.contains(role('boss')) || "
                                       "$user.roles.contains(role('clerk')) && ownerId == $user.id"))
        self.assertNotIn(line, with_write("$user.roles.contains('ADMIN') || $user.roles.contains(role('clerk')) && ownerId == $user.id"),
                         "the boss is not allowed to write a line: the clerk keeps making them")

    def test_a_number_bounded_by_two_literals_gets_values_spread_over_the_range(self):
        # condo 1.0.0 CondoDueDayInMonth: defaultDueDay >= 1 && defaultDueDay <= 28, and Mockuper drew a day above 28 (422)
        types = {"day": "integer", "price": "decimal", "name": "string"}
        self.assertEqual(draft._literal_ranges("day >= 1 && day <= 28", types), [{"field": "day", "values": [1, 10, 19, 28]}])
        self.assertEqual(draft._literal_ranges("day > 0 && day < 5", types), [{"field": "day", "values": [1, 2, 3, 4]}], "strict bounds move in")
        self.assertEqual(draft._literal_ranges("day >= 3 && day <= 3", types), [{"field": "day", "values": [3]}])
        self.assertEqual(draft._literal_ranges("day >= 1", types), [], "a lower bound alone is left to Mockuper (not measured to fail)")
        self.assertEqual(draft._literal_ranges("day <= 100", types), [{"field": "day", "values": [25, 50, 75, 100]}], "an upper bound alone")
        self.assertEqual(draft._literal_ranges("day == null || day <= 100", types), [{"field": "day", "values": [25, 50, 75, 100]}],
                         "condo Assembly.quorumPercent: the null guard of the field itself")
        self.assertEqual(draft._literal_ranges("price == null || day <= 100", types), [], "a guard on ANOTHER field is another rule")
        self.assertEqual(draft._literal_ranges("day <= 3", types), [], "a tiny upper bound would round to zero")
        # dental 1.0.0 ToothNumberIsFdi: a UNION of ranges over one field, the lowest value of each
        fdi = " || ".join(f"day >= {q}1 && day <= {q}8" for q in range(1, 5))
        self.assertEqual(draft._literal_ranges(fdi, types), [{"field": "day", "values": [11, 21, 31, 41]}])
        many = " || ".join(f"day >= {10 * n} && day <= {10 * n + 5}" for n in range(1, 12))
        self.assertEqual(draft._literal_ranges(many, types)[0]["values"], [10, 20, 30, 40, 50, 60, 70, 80], "at most eight")
        self.assertEqual(draft._literal_ranges("day >= 1 && day <= 5 || price >= 1 && price <= 5", types), [], "two fields")
        self.assertEqual(draft._literal_ranges("day >= 1 && day <= 5 || day >= 9", types), [], "a disjunct with one bound")
        self.assertEqual(draft._literal_ranges("day >= 1 && day <= 5 || name == 'x'", types), [], "a disjunct that is no bound")
        self.assertEqual(draft._literal_ranges("(day >= 1 && day <= 5) || (day >= 9 && day <= 12)", types), [], "parentheses are left alone")
        self.assertEqual(draft._literal_ranges("day >= 1 || day <= 28", types), [], "a disjunction is no range")
        self.assertEqual(draft._literal_ranges("name >= 1 && name <= 28", types), [], "a text is no number")
        self.assertEqual(draft._literal_ranges("day > 5 && day < 5", types), [], "an empty range")
        self.assertEqual(draft._literal_ranges("day >= 1 && day <= price", types), [], "a bound that is a field is another rule")
        pack = json.loads(json.dumps(PACK))
        order = next(c for c in pack["concepts"] if c["name"] == "Order")
        order["fields"].append({"name": "dueDay", "type": "integer", "required": True})
        order["invariants"] = [{"name": "DueDayInMonth", "expr": "dueDay >= 1 && dueDay <= 28"}]
        api = _api()
        self.assertNotIn("dueDay: {values", draft.draft(pack, [PROBE], api)["yaml"], "not an api-docs column: no rule")
        api["components"]["schemas"]["shop-br__Order"]["properties"]["dueDay"] = {"type": "integer"}
        self.assertIn("dueDay: {values: [1, 10, 19, 28]}", draft.draft(pack, [PROBE], api)["yaml"])

    def test_the_invariants_of_a_specialized_concept_reach_the_draft(self):
        # food-delivery 1.0.2: CourierRequiredOnceAssigned lives on delivery::DeliveryOrder, which FoodOrder specializes (422 moving to ASSIGNED)
        pack = json.loads(json.dumps(PACK))
        next(c for c in pack["concepts"] if c["name"] == "Order")["specializes"] = "base::BaseOrder"
        base = {"pack": "base", "concepts": [
            {"name": "Grand", "fields": [], "invariants": [{"name": "NeedsCourier", "expr": "status == 'NEW' || courierId != null"}]},
            {"name": "BaseOrder", "specializes": "base::Grand", "fields": [], "invariants": []}]}
        api = _api()
        api["components"]["schemas"]["shop-br__Order"]["properties"].update(
            {"courierId": {"type": "string"}, "status": {"type": "string", "enum": ["NEW", "SHIPPED"]}})
        self.assertNotIn("status: {weights: {NEW: 1}}", draft.draft(pack, [PROBE], api)["yaml"], "no base doc: nothing to inherit")
        self.assertIn("status: {weights: {NEW: 1}}", draft.draft(pack, [PROBE], api, [base])["yaml"], "two levels up")
        self.assertEqual(draft._with_inherited_invariants({"name": "X"}, [base]), {"name": "X"}, "nothing specialized: the same concept")
        loop = {"pack": "base", "concepts": [{"name": "A", "specializes": "base::A", "invariants": []}]}
        self.assertEqual(draft._with_inherited_invariants({"specializes": "base::A"}, [loop]), {"specializes": "base::A"}, "a cycle ends")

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
        self.assertIn("taxId: {strategy: local, faker: cpf}", text)   # a taxId is a CPF (valid digits), not the 8-digit ean8 other unique codes get
        self.assertNotIn("name: {strategy: local", text, "a column that is not unique stays with Mockuper's own choice")
        api["components"]["schemas"]["shop-br__Customer"]["properties"]["taxId"]["maxLength"] = 5
        self.assertIn("taxId: {strategy: local, faker: word}", draft.draft(PACK, [PROBE], api)["yaml"], "a CPF (11 digits) would not fit 5 characters")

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
        self.assertIn("taxId: {strategy: local, faker: cpf}", text)   # a taxId is a CPF (valid digits), not the 8-digit ean8 other unique codes get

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

    def test_a_unique_reference_to_the_own_parent_is_one_child_and_the_state_limit_stays(self):
        # e-signature 1.1.0: SentHasEnvelope kept every request DRAFT/CANCELLED (the AI's "evidence of COMPLETED only" then had no parent),
        # and SignatureEvidence.signatureRequest is UNIQUE yet got 1-3 rows per request
        pack = {"pack": "sig", "version": "1.0.0", "concepts": [
            {"name": "Request", "fields": [{"name": "status", "type": "enum", "values": ["DRAFT", "SENT", "CANCELLED"]},
                                           {"name": "envelopeId", "type": "string"}],
             "invariants": [{"name": "SentHasEnvelope", "expr": "status == 'DRAFT' || status == 'CANCELLED' || envelopeId != null"}]},
            {"name": "Evidence", "fields": [{"name": "request", "type": "reference", "required": True, "unique": True,
                                             "reference": {"target": "Request"}}]}]}
        api = {"paths": {"/api/concepts/sig_requests": {"post": {"operationId": "createsig__Request"}},
                         "/api/concepts/sig_evidences": {"post": {"operationId": "createsig__Evidence"}}},
               "components": {"schemas": {
                   "sig__Request": {"properties": {"status": {"type": "string", "enum": ["DRAFT", "SENT", "CANCELLED"]},
                                                   "envelopeId": {"type": "string", "maxLength": 100}}},
                   "sig__Evidence": {"required": ["request"], "properties": {
                       "request": {"type": "string", "x-npdev-ref": "sig__Request", "x-npdev-unique": True}}}}}}
        text = draft.draft(pack, [{"users": [], "steps": []}], api)["yaml"]
        # the state limit stays (filling envelopeId and opening every state broke boleto's PaidHasDate); Mockuper drops the AI's
        # COMPLETED-only parent filter instead, because the parent's config never draws COMPLETED
        self.assertIn("status: {weights: {DRAFT: 1, CANCELLED: 1}}", text)
        self.assertIn("per_parent: {sig__Request: {min: 1, max: 1}}", text)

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
        self.assertIn("taxId: {strategy: local, faker: cpf}", text, "a taxId is a CPF with valid digits, never the 8-digit ean8 of the UNIQUE rule")

    def test_a_tax_id_is_made_locally_as_a_cnpj_for_a_company_table_and_a_cpf_for_any_other(self):
        def api_of(table, **props):
            return {"components": {"schemas": {table: {"properties": props}}}}
        tax = {"type": "string", "maxLength": 40}
        self.assertEqual(draft._tax_id_local(api_of("contacts__Organization", taxId=tax), "contacts__Organization", set()), {"taxId": "cnpj"})
        self.assertEqual(draft._tax_id_local(api_of("accounting-office__ClientCompany", taxId=tax), "accounting-office__ClientCompany", set()), {"taxId": "cnpj"})
        self.assertEqual(draft._tax_id_local(api_of("person__Person", taxId=tax), "person__Person", set()), {"taxId": "cpf"})
        self.assertEqual(draft._tax_id_local(api_of("sales__Customer", tax_id=tax), "sales__Customer", set()), {"tax_id": "cpf"})
        # not a tax id: a rate, a reference, a server-owned or formatted column, or one something else already decided
        odd = api_of("sales__Customer", taxRate={"type": "number"}, taxId={"type": "string", "readOnly": True})
        self.assertEqual(draft._tax_id_local(odd, "sales__Customer", set()), {})
        self.assertEqual(draft._tax_id_local(api_of("sales__Customer", taxId=tax), "sales__Customer", {"taxId"}), {})
        self.assertEqual(draft._tax_id_local(api_of("sales__Customer", taxId={"type": "string", "x-npdev-ref": "person__Person"}), "sales__Customer", set()), {})

    def test_a_party_document_is_a_local_cpf_and_a_currency_or_an_impossible_number_gets_a_plausible_domain(self):
        def api_of(table, **props):
            return {"components": {"schemas": {table: {"properties": props}}}}
        text = {"type": "string", "maxLength": 40}
        self.assertEqual(draft._tax_id_local(api_of("payments__Payment", payerDocument=text, recipientTaxId=text, documentTitle=text),
                                             "payments__Payment", set()), {"payerDocument": "cpf", "recipientTaxId": "cpf"})
        sem = draft._semantic_values
        self.assertEqual(sem(api_of("payments__Payment", currency={"type": "string", "maxLength": 3}), "payments__Payment", set()), {"currency": ["BRL"]})
        self.assertEqual(sem(api_of("payments__Payment", currency={"type": "string", "maxLength": 2}), "payments__Payment", set()), {})
        # body numbers only on a body-measure table; an integer column stays integer; the schema's own bounds still filter the list
        body = api_of("nutrition__BodyMeasure", weightKg={"type": "number"}, heightCm={"type": "integer", "minimum": 160, "maximum": 180})
        out = sem(body, "nutrition__BodyMeasure", set())
        self.assertTrue(all(40 <= v <= 120 for v in out["weightKg"]))
        self.assertEqual(out["heightCm"], [163, 168, 172, 177])
        self.assertEqual(sem(api_of("shipping__Parcel", weightKg={"type": "number"}), "shipping__Parcel", set()), {})
        self.assertEqual(sem(api_of("fleet__Vehicle", year={"type": "integer"}), "fleet__Vehicle", set())["year"][0], 2016)
        self.assertEqual(sem(api_of("sales__Report", year={"type": "integer"}), "sales__Report", set()), {})   # the year of something else
        self.assertEqual(sem(api_of("commissions__CommissionEntry", periodYear={"type": "integer"}), "commissions__CommissionEntry", set()),
                         {"periodYear": [2026]})
        # not a plain column: readOnly, an enum, a reference, or one something else already decided
        odd = api_of("restaurant__TableOrder", covers={"type": "integer", "readOnly": True}, floor={"type": "integer", "enum": [1, 2]},
                     bedrooms={"type": "integer", "x-npdev-ref": "units__Unit"})
        self.assertEqual(sem(odd, "restaurant__TableOrder", set()), {})
        self.assertEqual(sem(api_of("restaurant__TableOrder", covers={"type": "integer"}), "restaurant__TableOrder", {"covers"}), {})

    def test_a_currency_and_a_payers_document_are_ruled_in_the_draft(self):
        api = _api()
        api["components"]["schemas"]["shop-br__Customer"] = {"properties": {
            "name": {"type": "string", "maxLength": 80}, "currency": {"type": "string", "maxLength": 3},
            "payerDocument": {"type": "string", "maxLength": 20}}}
        text = draft.draft(json.loads(json.dumps(PACK)), [PROBE], api)["yaml"]
        self.assertIn('currency: {values: ["BRL"]}', text)
        self.assertIn("payerDocument: {strategy: local, faker: cpf}", text)

    def test_decision_columns_of_a_lifecycle_table_are_empty_in_the_first_state(self):
        life = {"field": "status", "initial": "PENDING", "transitions": [{"from": "PENDING", "to": "APPROVED"}, {"from": "PENDING", "to": "EXPIRED"},
                                                                          {"from": "PENDING", "to": "REJECTED"}]}
        text = {"type": "string"}
        api = {"components": {"schemas": {"approvals__ApprovalRequest": {
            "x-npdev-lifecycle": life, "required": ["title", "status", "closedBy"],
            "properties": {"title": text, "status": {"type": "string", "enum": ["PENDING", "APPROVED", "EXPIRED", "REJECTED"]},
                           "decidedBy": text, "decisionComment": text, "rejectedReason": text, "closedBy": text, "decidedAt": {"type": "string", "format": "date-time"},
                           "requestedBy": text, "approvedBy": {"type": "string", "readOnly": True}, "ownerRef": {"type": "string", "x-npdev-ref": "x__Y"}}}}}}
        got = draft._decision_columns(api, "approvals__ApprovalRequest", {"decisionComment"})
        self.assertEqual(got, {"decidedBy": ("status", ["APPROVED", "REJECTED"]),            # a time-out (EXPIRED) is no decision
                               "rejectedReason": ("status", ["REJECTED"]),            # named for a state: only in that one
                               "decidedAt": ("status", ["APPROVED", "REJECTED"])})
        # not a lifecycle table, or no state after the first: nothing to do
        self.assertEqual(draft._decision_columns({"components": {"schemas": {"a__B": {"properties": {"decidedBy": text}}}}}, "a__B", set()), {})
        self.assertEqual(draft._decision_columns(api, "approvals__Other", set()), {})

    def test_the_states_an_invariant_forces_a_column_to_hold_a_value_in_come_from_its_expression(self):
        # the three shapes that cost a local override each on 2026-12-12 (rentals, repair-shop, aesthetics), word for word from their packs
        rentals_life = {"statusField": "status", "states": [{"value": v} for v in ("DRAFT", "AWAITING_SIGNATURE", "ACTIVE", "ENDED", "TERMINATED")]}
        self.assertEqual(draft._state_needs([{"expr": "status != 'ACTIVE' || signedOn != null"}], rentals_life), {"signedOn": ["ACTIVE"]})
        repair_life = {"statusField": "status", "states": [{"value": v} for v in ("RECEIVED", "APPROVED", "IN_REPAIR", "READY", "DELIVERED", "REJECTED")]}
        repair = "(status != 'APPROVED' && status != 'IN_REPAIR' && status != 'READY' && status != 'DELIVERED') || (estimatedCost != null && approvedOn != null)"
        self.assertEqual(draft._state_needs([{"expr": repair}], repair_life),
                         {"estimatedCost": ["APPROVED", "IN_REPAIR", "READY", "DELIVERED"], "approvedOn": ["APPROVED", "IN_REPAIR", "READY", "DELIVERED"]})
        consent_life = {"statusField": "status", "states": [{"value": v} for v in ("DRAFT", "SIGNED", "REVOKED")]}
        both = draft._state_needs([{"expr": "status == 'DRAFT' || (signedOn != null && signedByName != null)"}], consent_life)
        self.assertEqual(both, {"signedOn": ["SIGNED", "REVOKED"], "signedByName": ["SIGNED", "REVOKED"]})
        # what is NOT a presence rule: a comparison, another field's test, a lifecycle-less concept, an either-or between two columns
        self.assertEqual(draft._state_needs([{"expr": "completedOn == null || completedOn >= dueOn"}], rentals_life), {})
        self.assertEqual(draft._state_needs([{"expr": "other != 'ACTIVE' || signedOn != null"}], rentals_life), {})
        self.assertEqual(draft._state_needs([{"expr": "status != 'ACTIVE' || a != null || b != null"}], rentals_life), {},
                         "two columns joined by `||` are an either-or: neither is forced")
        self.assertEqual(draft._state_needs([{"expr": "status != 'ACTIVE' || signedOn != null"}], None), {})

    def test_a_column_an_invariant_needs_holds_a_value_in_those_states_and_in_the_ones_a_row_reaches_from_them(self):
        life = {"field": "status", "initial": "DRAFT", "transitions": [
            {"from": "DRAFT", "to": "AWAITING_SIGNATURE"}, {"from": "AWAITING_SIGNATURE", "to": "DRAFT"}, {"from": "AWAITING_SIGNATURE", "to": "ACTIVE"},
            {"from": "ACTIVE", "to": "ENDED"}, {"from": "ACTIVE", "to": "TERMINATED"}]}
        text = {"type": "string"}
        api = {"components": {"schemas": {"rentals__Lease": {"x-npdev-lifecycle": life, "required": ["status"],
                                                             "properties": {"status": {"type": "string", "enum": ["DRAFT"]}, "signedOn": text, "signedByName": text}}}}}
        # `signedOn` named for the SIGN state alone used to be filled only in AWAITING_SIGNATURE: an ACTIVE lease had no signing date
        self.assertEqual(draft._decision_columns(api, "rentals__Lease", set()),
                         {"signedOn": ("status", ["AWAITING_SIGNATURE"])})
        got = draft._decision_columns(api, "rentals__Lease", set(), {"signedOn": ["ACTIVE"], "signedByName": ["ACTIVE"]})
        self.assertEqual(got, {"signedOn": ("status", ["ACTIVE", "ENDED", "TERMINATED"]),
                               "signedByName": ("status", ["ACTIVE", "ENDED", "TERMINATED"])},
                         "the pack's own states beat the name guess, a column no decision name matches is covered, and the first state never is")
        # a generic decider (`decidedOn`) keeps every deciding state of the guess and ADDS the ones the invariant names (property-sales: ACCEPTED
        # needs a date, but a REJECTED or COUNTERED offer is decided too); a time-out is still no decision
        offer = {"field": "status", "initial": "SENT", "transitions": [{"from": "SENT", "to": "ACCEPTED"}, {"from": "SENT", "to": "REJECTED"},
                                                                       {"from": "SENT", "to": "EXPIRED"}, {"from": "SENT", "to": "VIEWED"}]}
        api_offer = {"components": {"schemas": {"x__Offer": {"x-npdev-lifecycle": offer, "properties": {"status": {"type": "string"}, "decidedOn": text}}}}}
        self.assertEqual(draft._decision_columns(api_offer, "x__Offer", set(), {"decidedOn": ["ACCEPTED"]})["decidedOn"],
                         ("status", ["ACCEPTED", "REJECTED", "VIEWED"]), "the guess (every state but the time-out) plus the invariant's")
        self.assertEqual(draft._decision_columns(api_offer, "x__Offer", set(), {"decidedOn": ["EXPIRED"]})["decidedOn"],
                         ("status", ["ACCEPTED", "REJECTED", "EXPIRED", "VIEWED"]), "a state the pack needs it in is added even when it is a time-out")
        looped = {**life, "transitions": [*life["transitions"], {"from": "ENDED", "to": "DRAFT"}]}
        api["components"]["schemas"]["rentals__Lease"]["x-npdev-lifecycle"] = looped
        self.assertNotIn("DRAFT", draft._decision_columns(api, "rentals__Lease", set(), {"signedOn": ["ACTIVE"]})["signedOn"][1],
                         "a way back to the first state does not put the value there")

    def test_the_draft_follows_the_packs_state_invariants_for_dates_names_and_ordered_dates(self):
        pack = json.loads(json.dumps(PACK))
        order = pack["concepts"][1]
        order["fields"] += [{"name": "signedOn", "type": "date"}, {"name": "signedByName", "type": "string"},
                            {"name": "dueOn", "type": "date"}, {"name": "completedOn", "type": "date"}]
        order["lifecycle"] = {"statusField": "status", "states": [{"value": v} for v in ("NEW", "ACTIVE", "COMPLETED")]}
        order["invariants"] = [{"name": "ActiveNeedsDate", "expr": "status != 'ACTIVE' || signedOn != null"},
                               {"name": "SignedByNamed", "expr": "status == 'NEW' || signedByName != null"},
                               {"name": "CompletedNotBeforeDue", "expr": "completedOn == null || completedOn >= dueOn"}]
        api = _api()
        schema = api["components"]["schemas"]["shop-br__Order"]
        schema["properties"].update({"status": {"type": "string", "enum": ["NEW", "ACTIVE", "COMPLETED"]},
                                     "signedOn": {"type": "string", "format": "date"}, "signedByName": {"type": "string"},
                                     "dueOn": {"type": "string", "format": "date"}, "completedOn": {"type": "string", "format": "date"}})
        schema["x-npdev-lifecycle"] = {"field": "status", "initial": "NEW", "transitions": [
            {"from": "NEW", "to": "ACTIVE", "roles": ["ADMIN", "BOSS"]}, {"from": "ACTIVE", "to": "COMPLETED", "roles": ["ADMIN", "BOSS"]}]}
        text = draft.draft(pack, [PROBE], api)["yaml"]
        self.assertIn('signedOn: {only_when: {column: status, in: ["ACTIVE", "COMPLETED"]}}', text)
        self.assertIn('signedByName: {strategy: local, faker: name, only_when: {column: status, in: ["ACTIVE", "COMPLETED"]}}', text)
        # the ordered date keeps its `after` rule and is empty until the row COMPLETES (lgpd-retention RetentionRun.completedOn)
        self.assertRegex(text, r'(?m)^      completedOn: \{after: dueOn, gap_days: \{min: 0, max: 30\}, only_when: \{column: status, in: \["COMPLETED"\]\}\}')
        self.assertEqual(len(re.findall(r"(?m)^      completedOn:", text)), 1, "one rule line in `columns:` (the `body:` template is indented deeper)")

    def test_a_drafted_column_line_takes_the_extra_clause_before_its_comment(self):
        self.assertEqual(draft._with_clause("      c: {strategy: local, faker: sentence}   # why", "only_when: {column: s, in: [\"A\"]}"),
                         "      c: {strategy: local, faker: sentence, only_when: {column: s, in: [\"A\"]}}   # why")
        self.assertEqual(draft._with_clause("      c: {weights: {A: 1}}", "x: 1"), "      c: {weights: {A: 1}, x: 1}")

    def test_the_draft_writes_only_when_for_the_decision_columns_of_a_lifecycle_table(self):
        api = _api()
        api["components"]["schemas"]["shop-br__Customer"] = {
            "x-npdev-lifecycle": {"field": "status", "initial": "PENDING", "transitions": [{"from": "PENDING", "to": "APPROVED"}, {"from": "PENDING", "to": "REJECTED"}]},
            "required": ["status"],
            "properties": {"status": {"type": "string", "enum": ["PENDING", "APPROVED", "REJECTED"]}, "name": {"type": "string"},
                           "decidedBy": {"type": "string"}, "decisionComment": {"type": "string", "maxLength": 600}}}
        text = draft.draft(PACK, [PROBE], api)["yaml"]
        self.assertIn('decidedBy: {only_when: {column: status, in: ["APPROVED", "REJECTED"]}}', text)
        # a column that already had a local rule keeps it and gains the clause (one mapping, never two keys)
        self.assertRegex(text, r'(?m)^      decisionComment: \{only_when: \{column: status, in: \["APPROVED", "REJECTED"\]\}\}')   # a comment a person writes is the AI's, not a local sentence
        self.assertEqual(text.count("      decisionComment:"), 1)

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

    def test_open_readers_are_the_roles_named_without_an_owner_condition(self):
        rule = "$user.roles.contains('ADMIN') || $user.roles.contains(role('boss')) || $user.roles.contains(role('driver')) && ownerId == $user.id"
        self.assertEqual(draft._open_readers(rule), {"ADMIN", "BOSS"}, "an owner-scoped role reads only its own rows")
        self.assertEqual(draft._open_readers("ownerId == $user.id"), set(), "an owner rule alone names no role that reads everything")
        self.assertIsNone(draft._open_readers(""), "no read rule: nobody is held out")
        self.assertIsNone(draft._open_readers("true"))

    def test_open_readers_follow_the_parentheses_like_the_java_twin(self):
        # OpenApiSeedHints.collectRoles: `&&` binds tighter than `||`, parentheses group
        self.assertEqual(draft._open_readers("(role('A') || role('B')) && ownerId == $user.id"), set(),
                         "both roles of the group read only under the condition: nobody reads every row")
        self.assertEqual(draft._open_readers("(role('A') || role('B'))"), {"A", "B"}, "the same group with no condition is open for both")
        self.assertEqual(draft._open_readers("((role('A') || role('B'))) || role('C') && ownerId == $user.id"), {"A", "B"},
                         "nested parentheses are stripped; the owner-scoped C stays out")
        rule = ("$user.roles.contains('ADMIN') || ($user.roles.contains(role('boss')) || $user.roles.contains(role('clerk'))) "
                "&& ownerId == $user.id")
        self.assertEqual(draft._open_readers(rule), {"ADMIN"}, "ADMIN named outside the conditional group still reads everything")
        self.assertEqual(draft._open_readers("role('A') || role('B') && ownerId == $user.id"), {"A"}, "no parentheses: unchanged")
        self.assertEqual(draft._open_readers("role('A') && status == 'x||y' || role('B')"), {"B"}, "an operator inside quotes splits nothing")

    def _two_clerk_roles_make_orders_with_a_carrier(self):
        probe = json.loads(json.dumps(PROBE))
        probe["steps"] = [
            {"name": "boss order", "as": "boss", "method": "POST", "path": "/api/shop_br_orders",
             "body": {"customer": "x", "carrier": "y"}, "expect": {"status": 201}},
            {"name": "clerk order", "as": "c1", "method": "POST", "path": "/api/shop_br_orders",
             "body": {"customer": "x", "carrier": "y"}, "expect": {"status": 201}},
            {"name": "admin carrier", "as": "admin", "method": "POST", "path": "/api/shipping_carriers", "expect": {"status": 201}}]
        return probe

    def _order_head(self, text: str) -> str:
        return text.split("shop-br__Order:" + chr(10) + "        path:")[1].split("body:")[0]

    def test_a_required_reference_to_an_owner_scoped_table_of_another_pack_is_made_by_a_role_that_reads_every_row(self):
        # home-cleaning/barbershop: the technician reads only his own work orders, so a job he links to another's was refused (422
        # bond_target_not_found) because Mockuper picks the target at random. The role that reads them all makes the rows.
        dep = {"pack": "shipping", "version": "1.0.0", "concepts": [{
            "name": "Carrier", "fields": [{"name": "ownerId", "type": "string", "defaultExpression": "$user.id"}],
            "access": {"read": "$user.roles.contains('ADMIN') || $user.roles.contains(role('boss')) || "
                               "$user.roles.contains(role('clerk')) && ownerId == $user.id"}}]}
        probe = self._two_clerk_roles_make_orders_with_a_carrier()
        with_dep = draft.draft(PACK, [probe], _api(), [dep])
        head = self._order_head(with_dep["yaml"])
        self.assertIn("as: {boss: ", head)
        self.assertNotIn("clerk", head, "the clerk reads only its own carriers")
        self.assertTrue(any("shop-br__Order: made by BOSS only" in n for n in with_dep["notes"]))
        without = self._order_head(draft.draft(PACK, [probe], _api())["yaml"])
        self.assertIn("clerk", without, "without the dependency docs nothing is known: both roles stay")

    def test_when_no_probe_role_reads_every_row_of_the_target_admin_makes_them_if_it_does(self):
        dep = {"pack": "shipping", "version": "1.0.0", "concepts": [{
            "name": "Carrier", "fields": [], "access": {"read": "$user.roles.contains('ADMIN') || "
                                                                "$user.roles.contains(role('clerk')) && ownerId == $user.id"}}]}
        head = self._order_head(draft.draft(PACK, [self._two_clerk_roles_make_orders_with_a_carrier()], _api(), [dep])["yaml"])
        # the Customer has no probe creator, so ADMIN makes it and the Order simply follows its parent: ADMIN either way
        self.assertTrue("as: {admin: " in head or "as_parent: shop-br__Customer" in head, head)
        self.assertNotIn("boss", head)
        self.assertNotIn("clerk", head)

    def test_a_group_of_roles_under_an_owner_condition_is_not_open_so_the_filter_drops_them(self):
        # (boss || clerk) && ownerId == $user.id: before, boss counted as an open reader (the rule was cut at `||` ignoring the parentheses)
        dep = {"pack": "shipping", "version": "1.0.0", "concepts": [{
            "name": "Carrier", "fields": [{"name": "ownerId", "type": "string", "defaultExpression": "$user.id"}],
            "access": {"read": "$user.roles.contains('ADMIN') || ($user.roles.contains(role('boss')) || "
                               "$user.roles.contains(role('clerk'))) && ownerId == $user.id"}}]}
        result = draft.draft(PACK, [self._two_clerk_roles_make_orders_with_a_carrier()], _api(), [dep])
        self.assertTrue(any("shop-br__Order: made by ADMIN only" in n for n in result["notes"]), result["notes"])
        head = self._order_head(result["yaml"])
        self.assertNotIn("boss", head)
        self.assertNotIn("clerk", head)
        # positive control: the same group with no owner condition is open for both roles, so they keep the order
        dep["concepts"][0]["access"]["read"] = "$user.roles.contains('ADMIN') || ($user.roles.contains(role('boss')) || $user.roles.contains(role('clerk')))"
        kept = draft.draft(PACK, [self._two_clerk_roles_make_orders_with_a_carrier()], _api(), [dep])
        self.assertFalse(any("shop-br__Order: made by" in n for n in kept["notes"]), kept["notes"])
        self.assertIn("boss", self._order_head(kept["yaml"]))

    def _pack_with_the_carrier_reference(self, link_without_read: bool) -> dict:
        pack = json.loads(json.dumps(PACK))
        order = next(c for c in pack["concepts"] if c["name"] == "Order")
        reference = next(f for f in order["fields"] if f["name"] == "carrier")["reference"]
        if link_without_read:
            reference["linkWithoutRead"] = True
        return pack

    def test_a_link_without_read_reference_does_not_push_the_real_creators_out_for_admin(self):
        # live-tracking PositionPing.vehicleId (also consent-lgpd, lgpd-retention): required, linkWithoutRead, and the telemetry agent that
        # makes the rows does not read the target. The filter used to discard it and fall back to ADMIN: rows owned by ADMIN, invisible to the role.
        dep = {"pack": "shipping", "version": "1.0.0", "concepts": [{
            "name": "Carrier", "fields": [], "access": {"read": "$user.roles.contains('ADMIN')"}}]}
        probe = self._two_clerk_roles_make_orders_with_a_carrier()
        flagged = draft.draft(self._pack_with_the_carrier_reference(True), [probe], _api(), [dep])
        head = self._order_head(flagged["yaml"])
        self.assertIn("boss", head)
        self.assertIn("clerk", head)
        self.assertFalse(any("shop-br__Order: made by" in n for n in flagged["notes"]), flagged["notes"])
        # negative control: the very same models without the flag keep the old behaviour (the roles that cannot read the target are dropped)
        plain = draft.draft(self._pack_with_the_carrier_reference(False), [probe], _api(), [dep])
        self.assertTrue(any("shop-br__Order: made by ADMIN only" in n for n in plain["notes"]), plain["notes"])
        self.assertNotIn("boss", self._order_head(plain["yaml"]))

    def test_the_link_without_read_flag_is_carried_in_the_facts_of_a_reference(self):
        facts = draft._concept_facts("shop-br", self._pack_with_the_carrier_reference(True)["concepts"][1], {"Customer", "Order"})
        self.assertEqual({r["field"]: r["link_without_read"] for r in facts["refs"]}, {"customer": False, "carrier": True})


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
