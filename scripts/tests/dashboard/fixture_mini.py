"""The mini repo used by the dashboard tests, as data.

Why data and not files: a committed fixture like scripts/quality/check-ok.py would be picked up by the script inventory
gate (every .py/.js under scripts/ needs a classification AND an invocation declaration). The tests write these files
into a temporary directory instead:  with tempfile.TemporaryDirectory() as d: materialize(Path(d)).
"""

from __future__ import annotations

from pathlib import Path

FILES: dict[str, str] = {
    '.github/workflows/firstrun-harness.yml': 'name: fixture\n',
    '.github/workflows/journeys.yml': 'name: fixture\n',
    'build/pack-status/status.json': '{"schemaVersion": "npdev-status-board.v1", "generatedAt": "2026-12-09T00:05:39Z",\n "totals": {"objects": 4, "published": 1},\n "objects": [\n  {"id": "a@1.0.0", "kind": "pack", "workshop": {"rung": "browsed"}, "seed": {"triage": "GREEN"}},\n  {"id": "b@1.0.0", "kind": "pack", "workshop": {"rung": "probed"}, "seed": {"triage": "RED"}},\n  {"id": "c@1.0.0", "kind": "pack", "workshop": {"rung": "published"}, "seed": {"triage": "GREEN"}},\n  {"id": "d@1.0.0", "kind": "app", "workshop": null, "seed": null}\n ]}\n',
    'build/verification-cadence/verification-cadence-state.json': '{"schemaVersion": "npdev-verification-cadence-state.v1", "generatedAt": "2026-12-11T04:09:18+00:00",\n "runs": [\n  {"id": "generator", "tier": "T2", "lastRun": "2026-12-10T00:44:00+00:00", "result": "failed", "commit": "8e1ef985c91551d0"},\n  {"id": "kernel", "tier": "T2", "lastRun": "2026-12-10T00:59:00+00:00", "result": "passed", "commit": "8e1ef985c91551d0"},\n  {"id": "check-ui-i18n", "tier": "T0", "lastRun": "2026-11-02T23:34:00+00:00", "result": "passed", "commit": "0eb70ec3b"}\n ]}\n',
    'docs/HOSTING.md': '# readme\n',
    'ledger/boundaries/B1.yml': "id: B1\ntitle: Rules cannot read another concept's data beyond one parent field\nclassification: POSTURAL\ncodeLinked: false\ncodeLinkedNote: none\nref: REG-1\n",
    'ledger/boundaries/B2.yml': 'id: B2\ntitle: A lifted boundary\nclassification: LIFTED\ncodeLinked: true\ncodeLinkedNote: none\nref: REG-3\n',
    'ledger/closed.yml': '# closed items\nREG-5: {closed: 2026-11-03, status: DONE, note: "A fix kept as one line"}\n',
    'ledger/items/REG-1.yml': 'id: REG-1\ntitle: >-\n  Manager wizard loses the picked template\ntype: BUG\nseverity: HIGH\nstatus: OPEN\nopened: 2026-12-01\nsource: fixture\nsurface: manager/ui\nactor: owner\nblocker:\n  type: owner-decision\n  ref: D7\n  since: 2026-12-02\ndetail: |\n  Fixture item: explicit actor and blocker.\n',
    'ledger/items/REG-2.yml': 'id: REG-2\ntitle: NPR pages are not published\ntype: FEATURE\nseverity: MEDIUM\nstatus: PARTIAL\nopened: 2026-12-02\nsource: fixture\nsurface: pack-workshop, cli, npr\ndetail: |\n  Fixture item: no actor (inferred ai), facet from the surface rules.\n',
    'ledger/items/REG-3.yml': 'id: REG-3\ntitle: A closed item\ntype: GAP\nseverity: LOW\nstatus: DONE\nopened: 2026-11-01\nclosed: 2026-11-02\nsource: fixture\nsurface: kernel/flow-engine\ndetail: done\n',
    'ledger/items/REG-4.yml': 'id: REG-4\ntitle: A gap with an explicit facet\ntype: GAP\nseverity: LOW\nstatus: OPEN\nopened: 2026-12-03\nsource: fixture\nsurface: something-unmapped\nfacet: hosting\ndetail: explicit facet wins over the surface\n',
    'scripts/quality/check-bad.py': 'import sys\nprint("1 problem")\nsys.exit(1)\n',
    'scripts/quality/check-ok.py': 'import sys\nprint("all good")\nsys.exit(0)\n',
}


def materialize(dst: Path) -> Path:
    for rel, text in FILES.items():
        p = dst / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(text, encoding="utf-8", newline="\n")
    return dst
