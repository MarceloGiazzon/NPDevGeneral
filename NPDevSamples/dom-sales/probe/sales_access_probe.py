"""Proves the sales pack alone stops a rep confirming their own order, and stops a rep changing a
decided order. Editing a paid invoice is still accepted and is printed as KNOWN GAP.

Boots like sales_probe.py (same five keys, same sample app):

    python sales_access_probe.py http://127.0.0.1:8421 <admin> <rep> <mgr> <acct> <plain>

Each "refused" check needs a 4xx AND an unchanged stored row. Each "control" is the legitimate action next to it.
Exit 0 = every check passed.
"""
import json
import sys
import urllib.error
import urllib.request
import uuid

if len(sys.argv) != 7:
    sys.exit(__doc__)
BASE = sys.argv[1]
KEYS = dict(zip(("admin", "rep", "mgr", "acct", "plain"), sys.argv[2:7]))
R = uuid.uuid4().hex[:6]
results = []
P = "/api/sales_"
ORDERS, LINES, INVOICES = P + "sales_orders", P + "sales_order_lines", P + "invoices"


def call(who, method, path, body=None):
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(BASE + path, data=data, method=method,
                                     headers={"X-Api-Key": KEYS[who], "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            raw = response.read().decode()
            return response.status, (json.loads(raw) if raw.strip() else None)
    except urllib.error.HTTPError as error:
        raw = error.read().decode()
        try:
            return error.code, json.loads(raw)
        except ValueError:
            return error.code, raw


def check(name, ok, detail=""):
    results.append(bool(ok))
    print(("PASS " if ok else "FAIL ") + name + ("  -> " + str(detail)[:300] if (detail and not ok) else ""))


def stored(path, row_id):
    status, row = call("admin", "GET", f"{path}/{row_id}")
    return row if status == 200 and isinstance(row, dict) else None


def change(who, path, row_id, changes):
    status, body = call(who, "PATCH", f"{path}/{row_id}", changes)
    if status == 405:
        status, body = call(who, "PUT", f"{path}/{row_id}", dict(stored(path, row_id) or {}, **changes))
    return status, body


def refused(name, who, path, row_id, changes):
    before = stored(path, row_id)
    status, body = change(who, path, row_id, changes)
    after = stored(path, row_id)
    check("refused: " + name, 400 <= status < 500 and bool(before) and before == after, (status, body, after))


def same(stored_value, sent_value):
    if isinstance(sent_value, (int, float)) and isinstance(stored_value, (int, float)):
        return float(stored_value) == float(sent_value)
    return stored_value == sent_value


def allowed(name, who, path, row_id, changes):
    status, body = change(who, path, row_id, changes)
    after = stored(path, row_id) or {}
    check("control: " + name, status == 200 and all(same(after.get(k), v) for k, v in changes.items()),
          (status, body, after))


def known_gap(name, who, path, row_id, changes):
    """A write this pack version still accepts (the rule cannot tell which field changed). Printed, not counted."""
    status, _ = change(who, path, row_id, changes)
    print(f"KNOWN GAP ({'still accepted' if status == 200 else 'refused'}, {status}): {name}")


def refused_delete(name, who, path, row_id):
    status, body = call(who, "DELETE", f"{path}/{row_id}")
    check("refused: " + name, 400 <= status < 500 and stored(path, row_id), (status, body))


def refused_create(name, who, path, body):
    status, made = call(who, "POST", path, body)
    check("refused: " + name, 400 <= status < 500, (status, made))


def make(who, path, body):
    status, made = call(who, "POST", path, body)
    check(f"control: {who} creates a row in {path.rsplit('/', 1)[1]}", status == 201, (status, made))
    return made if isinstance(made, dict) else {}


org = make("mgr", "/api/contacts_organizations", {"name": "Buyer " + R, "kind": "CUSTOMER", "active": True})
org2 = make("mgr", "/api/contacts_organizations", {"name": "Friend " + R, "kind": "CUSTOMER", "active": True})
product = make("mgr", "/api/products_products",
               {"sku": "S" + R, "name": "Widget", "kind": "GOOD", "unit": "UNIT", "active": True})
customer = make("mgr", P + "customers", {"code": "C" + R, "organizationId": org.get("id"), "active": True})
customer2 = make("mgr", P + "customers", {"code": "F" + R, "organizationId": org2.get("id"), "active": True})

order = make("rep", ORDERS, {"orderNumber": "SO" + R, "customerId": customer.get("id")})
oid = order.get("id")
line = make("rep", LINES, {"orderId": oid, "productId": product.get("id"), "quantity": 2, "unitPrice": 100})
lid = line.get("id")
allowed("the rep edits a line of a DRAFT order", "rep", LINES, lid, {"quantity": 3})
refused("the rep confirming their own order", "rep", ORDERS, oid, {"status": "CONFIRMED"})
allowed("the manager confirms it", "mgr", ORDERS, oid, {"status": "CONFIRMED"})
status, body = call("mgr", "PUT", f"{ORDERS}/{oid}", dict(stored(ORDERS, oid) or {}, **{"notes": "called"}))
check("control: the manager's full-record save of a CONFIRMED order that changes only the notes", status == 200, (status, body))

refused("the rep changing the customer of a CONFIRMED order", "rep", ORDERS, oid,
        {"customerId": customer2.get("id")})
refused("the rep marking their own order invoiced", "rep", ORDERS, oid, {"status": "INVOICED"})
refused("the rep cancelling a CONFIRMED order", "rep", ORDERS, oid, {"status": "CANCELLED"})
refused("the rep cutting the price on a CONFIRMED order", "rep", LINES, lid, {"unitPrice": 1})
refused("the rep raising the quantity on a CONFIRMED order", "rep", LINES, lid, {"quantity": 500})
refused_create("the rep adding a free line to a CONFIRMED order", "rep", LINES,
               {"orderId": oid, "productId": product.get("id"), "quantity": 10, "unitPrice": 0})
allowed("the manager marks it invoiced", "mgr", ORDERS, oid, {"status": "INVOICED"})
refused("the rep changing the customer of an INVOICED order", "rep", ORDERS, oid,
        {"customerId": customer2.get("id")})

draft = make("rep", ORDERS, {"orderNumber": "SD" + R, "customerId": customer.get("id")})
allowed("the rep cancels their DRAFT order", "rep", ORDERS, draft.get("id"), {"status": "CANCELLED"})

invoice = make("acct", INVOICES, {"invoiceNumber": "I" + R, "orderId": oid, "customerId": customer.get("id"),
                                  "amount": 300, "dueDate": "2027-12-31T00:00:00Z"})
iid = invoice.get("id")
allowed("the accountant corrects an ISSUED invoice", "acct", INVOICES, iid, {"amount": 301})
allowed("the accountant records the payment", "acct", INVOICES, iid, {"status": "PAID"})
known_gap("the accountant lowering the amount of a PAID invoice", "acct", INVOICES, iid, {"amount": 1})
known_gap("the accountant moving a PAID invoice to another customer", "acct", INVOICES, iid,
        {"customerId": customer2.get("id")})
refused_delete("the accountant deleting a PAID invoice", "acct", INVOICES, iid)

spare = make("rep", ORDERS, {"orderNumber": "SS" + R, "customerId": customer.get("id")}).get("id")
spare_line = make("rep", LINES, {"orderId": spare, "productId": product.get("id"), "quantity": 1, "unitPrice": 5})
allowed("the manager confirms a second order", "mgr", ORDERS, spare, {"status": "CONFIRMED"})
refused_delete("the rep removing a line of a CONFIRMED order", "rep", LINES, spare_line.get("id"))
refused_delete("the rep deleting a CONFIRMED order", "rep", ORDERS, spare)

# Every status change says who may make it. Each move below is tried by a role it must refuse, then made by a role it
# allows, on a record of its own.
def new_order(tag):
    return make("rep", ORDERS, {"orderNumber": tag + R, "customerId": customer.get("id")}).get("id")


def new_invoice(tag):
    return make("acct", INVOICES, {"invoiceNumber": tag + R, "orderId": oid, "customerId": customer.get("id"),
                                   "amount": 10, "dueDate": "2027-12-31T00:00:00Z"}).get("id")


target = new_order("TC")
for who in ("acct", "plain"):
    refused(f"{who} cancelling a DRAFT order", who, ORDERS, target, {"status": "CANCELLED"})
allowed("the manager cancels a DRAFT order", "mgr", ORDERS, target, {"status": "CANCELLED"})
for status in ("PAID", "VOID"):
    target = new_invoice("T" + status)
    for who in ("rep", "plain"):
        refused(f"{who} moving an ISSUED invoice to {status}", who, INVOICES, target, {"status": status})
    allowed(f"the manager moves an ISSUED invoice to {status}", "mgr", INVOICES, target, {"status": status})
allowed("the accountant voids an ISSUED invoice", "acct", INVOICES, new_invoice("TA"), {"status": "VOID"})

print(f"\n{sum(results)}/{len(results)} checks passed")
sys.exit(0 if all(results) else 1)
