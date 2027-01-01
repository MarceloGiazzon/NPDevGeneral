"""Proves the helpdesk pack alone stops a requester from working tickets or writing as somebody else.

The app must boot with one static key per identity, and it must ALSO grant the requester role update and delete
on helpdesk::Ticket and helpdesk::TicketComment -- more than the pack asks for, on purpose:

    NPDEV_AUTH_API_KEYS=<admin>=dev:admin:ADMIN;<req>=dev:req:REQUESTER;<req2>=dev:req2:REQUESTER;<agent>=dev:agent:HD_AGENT;<mgr>=dev:mgr:HD_MGR;<plain>=dev:plain:USER

    python helpdesk_access_probe.py http://127.0.0.1:8423 <admin> <req> <req2> <agent> <mgr> <plain>

Each "refused" check needs a 4xx AND an unchanged stored row. Each "control" is the legitimate action next to it.
Exit 0 = every check passed.
"""
import json
import sys
import urllib.error
import urllib.request
import uuid

if len(sys.argv) != 8:
    sys.exit(__doc__)
BASE = sys.argv[1]
KEYS = dict(zip(("admin", "req", "req2", "agent", "mgr", "plain"), sys.argv[2:8]))
R = uuid.uuid4().hex[:6]
results = []
TICKETS = "/api/helpdesk_tickets"
COMMENTS = "/api/helpdesk_ticket_comments"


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


def allowed(name, who, path, row_id, changes):
    status, body = change(who, path, row_id, changes)
    after = stored(path, row_id) or {}
    check("control: " + name, status == 200 and all(after.get(k) == v for k, v in changes.items()), (status, body))


def make(who, path, body):
    status, made = call(who, "POST", path, body)
    check(f"control: {who} creates a row in {path.rsplit('/', 1)[1]}", status == 201, (status, made))
    return made if isinstance(made, dict) else {}


def refused_create(name, who, body):
    status, made = call(who, "POST", COMMENTS, body)
    check("refused: " + name, 400 <= status < 500, (status, made))


category = make("mgr", "/api/helpdesk_ticket_categories", {"code": "C" + R, "name": "Billing " + R, "active": True})
agent = make("mgr", "/api/helpdesk_helpdesk_agents",
             {"fullName": "Ada " + R, "email": f"ada{R}@example.test", "active": True})


def ticket(who, n):
    return make(who, TICKETS, {"ticketNumber": f"A{n}{R}", "categoryId": category.get("id"), "requesterName": "Rita",
                               "requesterEmail": "rita@example.test", "subject": "Cannot log in " + n})


mine, theirs, fresh = ticket("req", "1"), ticket("req2", "2"), ticket("req", "3")
tid, fid = mine.get("id"), fresh.get("id")
allowed("a requester may edit their own NEW ticket (needs the update grant)", "req", TICKETS, tid,
        {"subject": "Cannot log in at all"})
refused("a requester choosing the agent", "req", TICKETS, fid, {"assignedAgentId": agent.get("id")})
refused("a requester taking their own ticket", "req", TICKETS, fid,
        {"status": "OPEN", "assignedAgentId": agent.get("id")})
refused("a requester closing their own NEW ticket", "req", TICKETS, fid, {"status": "CLOSED"})

allowed("the agent takes the ticket", "agent", TICKETS, tid, {"status": "OPEN", "assignedAgentId": agent.get("id")})
refused("a requester resolving their own ticket", "req", TICKETS, tid, {"status": "RESOLVED"})
refused("a requester pausing their own ticket", "req", TICKETS, tid, {"status": "PENDING"})
refused("a requester raising the priority of a ticket being worked", "req", TICKETS, tid, {"priority": "URGENT"})

comment = make("req", COMMENTS, {"ticketId": tid, "authorName": "Rita", "body": "It says my password is wrong."})
login_agent = (call("agent", "GET", "/api/me")[1] or {}).get("actorId")
note = make("agent", COMMENTS, {"ticketId": tid, "authorName": "Ada", "body": "Reset sent.", "internal": False})
refused_create("a requester commenting on somebody else's ticket", "req",
               {"ticketId": theirs.get("id"), "authorName": "Rita", "body": "hello"})
refused_create("a requester writing a comment as the agent", "req",
               {"ticketId": tid, "authorId": login_agent, "authorName": "Ada", "body": "All fine, closing."})
refused_create("a requester writing an internal note", "req",
               {"ticketId": tid, "authorName": "Rita", "body": "x", "internal": True})
refused("a requester rewriting the agent's comment", "req", COMMENTS, note.get("id"), {"body": "Refund approved."})
status, body = call("req", "DELETE", f"{COMMENTS}/{note.get('id')}")
check("refused: a requester deleting the agent's comment", 400 <= status < 500 and stored(COMMENTS, note.get("id")),
      (status, body))

allowed("the agent resolves", "agent", TICKETS, tid, {"status": "RESOLVED"})
allowed("the agent closes", "agent", TICKETS, tid, {"status": "CLOSED"})
refused("a requester rewriting their CLOSED ticket", "req", TICKETS, tid, {"subject": "Something else"})
status, body = call("req", "DELETE", f"{TICKETS}/{theirs.get('id')}")
check("refused: a requester deleting somebody else's ticket", 400 <= status < 500 and stored(TICKETS, theirs.get("id")),
      (status, body))
status, body = call("req", "DELETE", f"{TICKETS}/{tid}")
check("refused: a requester deleting their own CLOSED ticket, and the comments with it",
      400 <= status < 500 and stored(TICKETS, tid) and stored(COMMENTS, note.get("id")), (status, body))

print(f"\n{sum(results)}/{len(results)} checks passed")
sys.exit(0 if all(results) else 1)
