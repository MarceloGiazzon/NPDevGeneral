"""Proves the approvals pack alone stops a requester from deciding, or rewriting, a request.

The app must boot with one static key per identity, and it must ALSO grant the requester role update and delete on
approvals::ApprovalRequest -- more than the pack asks for, on purpose:

    NPDEV_AUTH_API_KEYS=<admin>=dev:admin:ADMIN;<req>=dev:req:REQUESTER;<req2>=dev:req2:REQUESTER;<appr>=dev:appr:APPROVER;<plain>=dev:plain:USER

    python approvals_access_probe.py http://127.0.0.1:8425 <admin> <req> <req2> <appr> <plain>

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
KEYS = dict(zip(("admin", "req", "req2", "appr", "plain"), sys.argv[2:7]))
R = uuid.uuid4().hex[:6]
results = []
REQ = "/api/approvals_approval_requests"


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
    status, row = call("admin", "GET", f"{REQ}/{row_id}")
    return row if status == 200 and isinstance(row, dict) else None


def change(who, row_id, changes):
    status, body = call(who, "PATCH", f"{REQ}/{row_id}", changes)
    if status == 405:
        status, body = call(who, "PUT", f"{REQ}/{row_id}", dict(stored(row_id) or {}, **changes))
    return status, body


def refused(name, who, row_id, changes):
    before = stored(row_id)
    status, body = change(who, row_id, changes)
    after = stored(row_id)
    same = bool(before) and before == after
    check("refused: " + name, 400 <= status < 500 and same, (status, body, after))


def rows(who):
    status, body = call(who, "GET", REQ + "?limit=1000")
    return body.get("rows", []) if isinstance(body, dict) else (body or [])


def titled(title):
    return next((row for row in rows("admin") if row.get("title") == title), {})


def file_request(title, who):
    status, body = call(who, "POST", "/api/flows/approvals::RequestApproval/execute",
                        {"title": title, "description": "probe " + R})
    check(f"control: {who} files '{title}' through the flow", status == 202 and (body or {}).get("status") == "WAITING_EVENT",
          (status, body))
    return (body or {}).get("executionId") if isinstance(body, dict) else None


mine, theirs, third = "Laptop " + R, "Travel " + R, "Licence " + R
file_request(mine, "req")
file_request(theirs, "req2")
execution = file_request(third, "req")
a, b, c = titled(mine), titled(theirs), titled(third)
login2 = b.get("requestedBy")

status, body = change("req", a.get("id"), {"description": "now with a model name"})
check("control: a requester may still edit their own PENDING request (needs the update grant)",
      status == 200 and (stored(a.get("id")) or {}).get("description") == "now with a model name", (status, body))

refused("a requester approving their own request", "req", a.get("id"), {"status": "APPROVED"})
refused("a requester rejecting their own request", "req", a.get("id"), {"status": "REJECTED"})
refused("a requester expiring their own request", "req", a.get("id"), {"status": "EXPIRED"})
refused("a requester approving somebody else's request", "req", b.get("id"), {"status": "APPROVED"})
refused("a requester rewriting somebody else's request", "req", b.get("id"), {"description": "changed"})
refused("a requester handing their request to another login", "req", a.get("id"), {"requestedBy": login2})

spoof = "Spoof " + R
status, body = call("req", "POST", REQ, {"title": spoof, "requestedBy": login2})
check("refused: a requester filing a request under another login", 400 <= status < 500 and not titled(spoof), (status, body))

status, body = call("req", "POST", "/api/flows/approvals::ApplyApprovalDecision/execute",
                    {"requestId": a.get("id"), "status": "APPROVED", "comment": "me", "completedBy": "boss"})
check("refused: calling the decision flow directly",
      400 <= status < 500 and (stored(a.get("id")) or {}).get("status") == "PENDING", (status, body))

status, body = call("appr", "POST", f"/api/tasks/{execution}/complete",
                    {"stepName": "await-decision", "outcome": "APPROVED", "values": {"comment": "ok"}})
decided = stored(c.get("id")) or {}
check("control: the approver's decision from My tasks is applied, with who decided",
      status == 200 and decided.get("status") == "APPROVED" and decided.get("decidedBy"), (status, body, decided))
if decided.get("status") != "APPROVED":
    change("appr", c.get("id"), {"status": "APPROVED"})  # so the checks below still look at a decided request

record = f"/api/approvals_approval_decisions/{c.get('id')}"
before = call("admin", "GET", record)[1]
status, body = call("appr", "PATCH", record, {"completedBy": "somebody else"})
if status == 405:
    status, body = call("appr", "PUT", record, dict(before, completedBy="somebody else"))
check("refused: an approver rewriting the record of who decided",
      400 <= status < 500 and call("admin", "GET", record)[1] == before, (status, body))
refused("a requester rewriting an APPROVED request", "req", c.get("id"), {"title": "Car " + R})
refused("a requester rewriting the approver's comment", "req", c.get("id"), {"decisionComment": "any amount"})
status, body = call("req", "DELETE", f"{REQ}/{c.get('id')}")
check("refused: a requester deleting an APPROVED request", 400 <= status < 500 and stored(c.get("id")), (status, body))

# The filing flow hands its whole input to a create, and a create with an existing id is an update. So the flow is a
# second door to every row, and the write rule is the only thing that closes it.
FLOW = "/api/flows/approvals::RequestApproval/execute"
SNEAK = {"title": "Overwritten " + R, "status": "APPROVED", "decidedBy": "boss"}


def flow_refused(name, who, row_id, values):
    before = stored(row_id)
    status, body = call(who, "POST", FLOW, dict(values, id=row_id))
    after = stored(row_id)
    check("refused: " + name, 400 <= status < 500 and bool(before) and before == after, (status, body, after))


flow_refused("overwriting and approving somebody else's request through the filing flow", "req2", a.get("id"), SNEAK)
flow_refused("retitling somebody else's request through the filing flow", "req2", a.get("id"),
             {"title": "Overwritten " + R})
flow_refused("approving your own request through the filing flow", "req", a.get("id"), SNEAK)
flow_refused("rewriting your APPROVED request through the filing flow", "req", c.get("id"),
             {"title": "Overwritten " + R, "status": "PENDING"})
for label, values in (("already APPROVED", {"status": "APPROVED"}), ("under another login", {"requestedBy": login2})):
    title = f"Sneak {label} {R}"
    status, body = call("req", "POST", FLOW, dict(values, title=title))
    check(f"refused: filing through the flow a request {label}", 400 <= status < 500 and not titled(title),
          (status, body, titled(title)))

# Not closed by the pack: the approver is allowed to write any row, so the same door lets an approver create a request
# that is already decided. Closing it needs the platform to check the starting state of a flow's create.
title = "Born approved " + R
status, body = call("appr", "POST", FLOW, {"title": title, "status": "APPROVED", "requestedBy": login2})
if titled(title).get("status") == "APPROVED":
    print(f"KNOWN GAP an approver can file, through the flow, a request already APPROVED under another login ({status})")

print(f"\n{sum(results)}/{len(results)} checks passed")
sys.exit(0 if all(results) else 1)
