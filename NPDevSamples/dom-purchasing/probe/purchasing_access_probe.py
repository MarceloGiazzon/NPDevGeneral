"""Proves the purchasing pack alone stops a buyer approving their own order, and stops a buyer changing
a decided order. Editing a paid bill is still accepted and is printed as KNOWN GAP.

Boots like purchasing_probe.py (same five keys, same sample app):

    python purchasing_access_probe.py http://127.0.0.1:8422 <admin> <buyer> <mgr> <pay> <plain>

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
KEYS = dict(zip(("admin", "buyer", "mgr", "pay", "plain"), sys.argv[2:7]))
R = uuid.uuid4().hex[:6]
results = []
P = "/api/purchasing_"
ORDERS, LINES, BILLS = P + "purchase_orders", P + "purchase_order_lines", P + "supplier_bills"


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


org = make("mgr", "/api/contacts_organizations", {"name": "Supply " + R, "kind": "SUPPLIER", "active": True})
org2 = make("mgr", "/api/contacts_organizations", {"name": "Friend " + R, "kind": "SUPPLIER", "active": True})
product = make("mgr", "/api/products_products",
               {"sku": "P" + R, "name": "Widget", "kind": "GOOD", "unit": "UNIT", "active": True})
supplier = make("mgr", P + "suppliers", {"code": "S" + R, "organizationId": org.get("id"), "active": True})
supplier2 = make("mgr", P + "suppliers", {"code": "F" + R, "organizationId": org2.get("id"), "active": True})

order = make("buyer", ORDERS, {"orderNumber": "PO" + R, "supplierId": supplier.get("id")})
oid = order.get("id")
line = make("buyer", LINES, {"orderId": oid, "productId": product.get("id"), "quantity": 2, "unitCost": 10})
lid = line.get("id")
allowed("the buyer edits a line of a DRAFT order", "buyer", LINES, lid, {"quantity": 3})
refused("the buyer approving their own order", "buyer", ORDERS, oid, {"status": "APPROVED"})
allowed("the manager approves it", "mgr", ORDERS, oid, {"status": "APPROVED"})
status, body = call("mgr", "PUT", f"{ORDERS}/{oid}", dict(stored(ORDERS, oid) or {}, **{"notes": "called"}))
check("control: the manager's full-record save of an APPROVED order that changes only the notes", status == 200, (status, body))

refused("the buyer changing the supplier of an APPROVED order", "buyer", ORDERS, oid,
        {"supplierId": supplier2.get("id")})
refused("the buyer cancelling an APPROVED order", "buyer", ORDERS, oid, {"status": "CANCELLED"})
refused("the buyer raising the quantity on an APPROVED order", "buyer", LINES, lid, {"quantity": 500})
refused("the buyer raising the cost on an APPROVED order", "buyer", LINES, lid, {"unitCost": 999})
refused_create("the buyer adding a line to an APPROVED order", "buyer", LINES,
               {"orderId": oid, "productId": product.get("id"), "quantity": 100, "unitCost": 10})
refused("the buyer marking the order received", "buyer", ORDERS, oid, {"status": "RECEIVED"})
allowed("the manager marks it received", "mgr", ORDERS, oid, {"status": "RECEIVED"})
refused("the buyer changing the supplier of a RECEIVED order", "buyer", ORDERS, oid,
        {"supplierId": supplier2.get("id")})

draft = make("buyer", ORDERS, {"orderNumber": "PD" + R, "supplierId": supplier.get("id")})
allowed("the buyer cancels their DRAFT order", "buyer", ORDERS, draft.get("id"), {"status": "CANCELLED"})

bill = make("pay", BILLS, {"billNumber": "B" + R, "orderId": oid, "supplierId": supplier.get("id"), "amount": 30,
                           "dueDate": "2027-12-31T00:00:00Z"})
bid = bill.get("id")
allowed("payables corrects an OPEN bill", "pay", BILLS, bid, {"amount": 31})
allowed("payables records the payment", "pay", BILLS, bid, {"status": "PAID"})
known_gap("payables raising the amount of a PAID bill", "pay", BILLS, bid, {"amount": 9999})
known_gap("payables moving a PAID bill to another supplier", "pay", BILLS, bid, {"supplierId": supplier2.get("id")})
refused_delete("payables deleting a PAID bill", "pay", BILLS, bid)

spare = make("buyer", ORDERS, {"orderNumber": "PS" + R, "supplierId": supplier.get("id")}).get("id")
spare_line = make("buyer", LINES, {"orderId": spare, "productId": product.get("id"), "quantity": 1, "unitCost": 5})
allowed("the manager approves a second order", "mgr", ORDERS, spare, {"status": "APPROVED"})
refused_delete("the buyer removing a line of an APPROVED order", "buyer", LINES, spare_line.get("id"))
refused_delete("the buyer deleting an APPROVED order", "buyer", ORDERS, spare)

# Every status change says who may make it. Each move below is tried by a role it must refuse, then made by a role it
# allows, on a record of its own.
def new_order(tag):
    return make("buyer", ORDERS, {"orderNumber": tag + R, "supplierId": supplier.get("id")}).get("id")


def new_bill(tag):
    return make("pay", BILLS, {"billNumber": tag + R, "orderId": oid, "supplierId": supplier.get("id"),
                               "amount": 10, "dueDate": "2027-12-31T00:00:00Z"}).get("id")


target = new_order("TC")
for who in ("pay", "plain"):
    refused(f"{who} cancelling a DRAFT order", who, ORDERS, target, {"status": "CANCELLED"})
allowed("the manager cancels a DRAFT order", "mgr", ORDERS, target, {"status": "CANCELLED"})
for status in ("PAID", "VOID"):
    target = new_bill("T" + status)
    for who in ("buyer", "plain"):
        refused(f"{who} moving an OPEN bill to {status}", who, BILLS, target, {"status": status})
    allowed(f"the manager moves an OPEN bill to {status}", "mgr", BILLS, target, {"status": status})
allowed("payables voids an OPEN bill", "pay", BILLS, new_bill("TA"), {"status": "VOID"})

print(f"\n{sum(results)}/{len(results)} checks passed")
sys.exit(0 if all(results) else 1)
