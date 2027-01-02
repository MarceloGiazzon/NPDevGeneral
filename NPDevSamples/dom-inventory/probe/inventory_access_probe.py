"""Proves the inventory pack alone keeps a posted movement from being deleted. Editing its quantity, product or
location is still accepted and is printed as KNOWN GAP: a row rule cannot tell which field changed.

Boots like inventory_probe.py (same four keys, same sample app):

    python inventory_access_probe.py http://127.0.0.1:8420 <admin> <keeper> <manager> <plain>

Each "refused" check needs a 4xx AND an unchanged stored row. Each "control" is the legitimate action next to it.
Exit 0 = every check passed.
"""
import json
import sys
import urllib.error
import urllib.request
import uuid

if len(sys.argv) != 6:
    sys.exit(__doc__)
BASE = sys.argv[1]
KEYS = dict(zip(("admin", "keeper", "manager", "plain"), sys.argv[2:6]))
R = uuid.uuid4().hex[:6]
results = []
MOVES = "/api/inventory_stock_movements"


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


def stored(row_id):
    status, row = call("admin", "GET", f"{MOVES}/{row_id}")
    return row if status == 200 and isinstance(row, dict) else None


def change(who, row_id, changes):
    status, body = call(who, "PATCH", f"{MOVES}/{row_id}", changes)
    if status == 405:
        status, body = call(who, "PUT", f"{MOVES}/{row_id}", dict(stored(row_id) or {}, **changes))
    return status, body


def refused(name, who, row_id, changes):
    before = stored(row_id)
    status, body = change(who, row_id, changes)
    after = stored(row_id)
    check("refused: " + name, 400 <= status < 500 and bool(before) and before == after, (status, body, after))


def same(stored_value, sent_value):
    if isinstance(sent_value, (int, float)) and isinstance(stored_value, (int, float)):
        return float(stored_value) == float(sent_value)
    return stored_value == sent_value


def known_gap(name, who, row_id, changes):
    """A write this pack version still accepts (the rule cannot tell which field changed). Printed, not counted."""
    status, _ = change(who, row_id, changes)
    print(f"KNOWN GAP ({'still accepted' if status == 200 else 'refused'}, {status}): {name}")


def allowed(name, who, row_id, changes):
    status, body = change(who, row_id, changes)
    after = stored(row_id) or {}
    check("control: " + name, status == 200 and all(same(after.get(k), v) for k, v in changes.items()),
          (status, body, after))


def make(who, path, body):
    status, made = call(who, "POST", path, body)
    check(f"control: {who} creates a row in {path.rsplit('/', 1)[1]}", status == 201, (status, made))
    return made if isinstance(made, dict) else {}


warehouse = make("manager", "/api/inventory_warehouses", {"code": "W" + R, "name": "Main", "active": True})
a1 = make("manager", "/api/inventory_storage_locations",
          {"warehouseId": warehouse.get("id"), "code": "A1", "kind": "STORAGE", "active": True})
b1 = make("manager", "/api/inventory_storage_locations",
          {"warehouseId": warehouse.get("id"), "code": "B1", "kind": "PICKING", "active": True})
product = make("manager", "/api/products_products",
               {"sku": "SKU" + R, "name": "Widget", "kind": "GOOD", "unit": "UNIT", "active": True})
other = make("manager", "/api/products_products",
             {"sku": "OTH" + R, "name": "Other", "kind": "GOOD", "unit": "UNIT", "active": True})


def receipt(quantity):
    return make("keeper", MOVES, {"type": "RECEIPT", "productId": product.get("id"), "quantity": quantity,
                                  "toLocationId": a1.get("id")}).get("id")


move = receipt(100)
allowed("the keeper corrects a DRAFT movement", "keeper", move, {"quantity": 90})
allowed("the keeper posts it", "keeper", move, {"status": "POSTED"})
status, body = call("keeper", "PUT", f"{MOVES}/{move}", dict(stored(move) or {}, reason="checked"))
check("control: a full-record save of a POSTED movement that changes only the reason", status == 200, (status, body))
second = receipt(5)
status, body = call("keeper", "PUT", f"{MOVES}/{second}", dict(stored(second) or {}, status="POSTED"))
check("control: posting with a full-record save", status == 200, (status, body))
known_gap("the keeper changing the quantity of a POSTED movement", "keeper", move, {"quantity": 9000})
known_gap("the keeper changing the product of a POSTED movement", "keeper", move, {"productId": other.get("id")})
known_gap("the keeper changing the location of a POSTED movement", "keeper", move, {"toLocationId": b1.get("id")})
known_gap("the keeper turning a POSTED receipt into an issue", "keeper", move,
        {"type": "ISSUE", "fromLocationId": a1.get("id")})
known_gap("the manager editing a POSTED movement", "manager", move, {"quantity": 1})
# On the second movement: once accepted it leaves the row REVERSED, a closed record, and the control below would
# find nothing left to reverse.
known_gap("reversing and rewriting the quantity in one write", "manager", second, {"status": "REVERSED", "quantity": 1})
refused("the keeper reversing a POSTED movement", "keeper", move, {"status": "REVERSED", "reason": "counted twice"})
refused("a user with neither role reversing a POSTED movement", "plain", move, {"status": "REVERSED"})
allowed("the manager reverses it, with a reason", "manager", move, {"status": "REVERSED", "reason": "counted twice"})
known_gap("the keeper changing the quantity of a REVERSED movement", "keeper", move, {"quantity": 5})

draft = receipt(7)
status, body = call("manager", "DELETE", f"{MOVES}/{draft}")
check("control: the manager deletes a DRAFT movement", status in (200, 204) and not stored(draft), (status, body))

posted = receipt(7)
allowed("the keeper posts another receipt", "keeper", posted, {"status": "POSTED"})
status, body = call("manager", "DELETE", f"{MOVES}/{posted}")
check("refused: the manager deleting a POSTED movement", 400 <= status < 500 and stored(posted), (status, body))
# Posting and cancelling a draft: refused to a person with neither role, made by either of the two roles.
for status in ("POSTED", "CANCELLED"):
    for who in ("keeper", "manager"):
        target = receipt(3)
        refused(f"a user with neither role moving a DRAFT movement to {status}", "plain", target, {"status": status})
        allowed(f"the {who} moves a DRAFT movement to {status}", who, target, {"status": status})
print(f"\n{sum(results)}/{len(results)} checks passed")
sys.exit(0 if all(results) else 1)
