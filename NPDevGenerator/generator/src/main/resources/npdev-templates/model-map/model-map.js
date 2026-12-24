/* NPDev model map: the browser half of /model-map. Emitted by ModelMapEmitter to static/npdev-model-map/model-map.js.
 * Static (no Mustache tags). Reads an npdev-model-graph.v1 document and draws it with ELK (elk.bundled.js, vendored):
 * entity-relationship map grouped by pack, lifecycle and process diagrams, filters, hiding, drag and drop, undo, views
 * saved in the app or as files, a standalone shareable page, SVG export. No AI: layout = ELK layered (Sugiyama),
 * colours = Louvain modularity over pack references, who-may = the access expressions read as text.
 *
 * Standalone markers (twin-pair model-map-standalone-markers): //GRAPH_END //BAKED_END //FOCUS_END //COMPARE_END
 * Every visible text goes through NPDevI18n.t (scripts/quality/check-ui-i18n.py).
 * The extra views (access-matrix.js, event-map.js, version-diff.js, concept-trace.js, table-view.js) use window.NPDevModelMap, defined at the end.
 */
(function () {
  'use strict';

  // ------------------------------------------------------------------ constants
  const API = '/api/admin/model-map';
  const TOKEN_KEYS = ['npdev.shell.token', 'npdev.businessUi.apiKey'];
  const VIEW_SCHEMA = 'npdev-diagram-view.v1';
  const HUB_MIN_INBOUND = 7;
  const PALETTE = ['#4e79a7', '#f28e2b', '#59a14f', '#e15759', '#76b7b2', '#b07aa1', '#edc948', '#9c755f', '#ff9da7', '#bab0ac'];
  const MARKERS = [['EMBEDDED_GRAPH', 'GRAPH_END'], ['BAKED', 'BAKED_END'], ['FOCUS_PACK', 'FOCUS_END'], ['COMPARE_GRAPH', 'COMPARE_END']];
  const ELK_BASE = {
    'elk.algorithm': 'layered', 'elk.randomSeed': '1',
    'elk.layered.considerModelOrder.strategy': 'NODES_AND_EDGES',
    'elk.layered.crossingMinimization.strategy': 'LAYER_SWEEP',
    'elk.layered.nodePlacement.strategy': 'NETWORK_SIMPLEX',
  };

  const $ = id => document.getElementById(id);
  const svg = $('svg'), vp = $('vp'), stage = $('stage');
  const elk = new ELK();
  // Hook (REG-370): a published viewer (the public pack pages) defines window.NPDevGraphSource, an async function that
  // returns the npdev-model-graph.v1 document to draw -- from a URL of its own site, never from an app's API. A script that
  // defines it is loaded BEFORE this one and exists only in such a page; a generated app never has it, so an app's page is
  // exactly what it was. The page then behaves like a baked one: no app API, no views box.
  const graphSource = typeof window.NPDevGraphSource === 'function' ? window.NPDevGraphSource : null;
  const standalone = EMBEDDED_GRAPH !== null || graphSource !== null; // eslint-disable-line no-undef

  // ------------------------------------------------------------------ state
  let G = null;               // the npdev-model-graph.v1 document
  let C = {};                 // concept name -> prepared concept
  let IDS = [];               // concept names in model order
  let PACK = {};              // pack id -> {id, version, color, dep, count}
  let focus = '';             // focused pack id ('' = none; the app's own concepts use pack id '' too, so focus uses a separate flag)
  let focusOn = false;
  let defaultHidden = [];
  let view = { pos: {}, hidden: [], q: '', mode: 'dim', nb: false, vp: { s: 1, tx: 0, ty: 0 } };
  let routes = {};
  let selected = null;
  let ready = false;          // autosave only after start() restored what was saved: render() during start must not overwrite it
  const undoStack = [];
  const decor = {};           // concept name -> {color, badge, title, dash}: a ring an extra view draws round a concept (never saved)

  // ------------------------------------------------------------------ small helpers
  const esc = s => String(s == null ? '' : s).replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));
  const short = n => (n.includes('::') ? n.slice(n.lastIndexOf('::') + 2) : n);
  const packOf = n => (n.includes('::') ? n.slice(0, n.indexOf('::')) : '');
  const tw = (s, px, bold) => Math.ceil(String(s).length * (px || 12) * (bold ? 0.62 : 0.56));
  const tint = (hex, a) => { const n = parseInt(hex.slice(1), 16), m = c => Math.round(c + (255 - c) * (1 - a)); return `rgb(${m(n >> 16)},${m((n >> 8) & 255)},${m(n & 255)})`; };
  // text drawn in a pack colour is darkened so a light palette colour (yellow, pink) stays readable on white
  const shade = (hex, f) => { const n = parseInt(hex.slice(1), 16), m = c => Math.round(c * (f || 0.62)); return `rgb(${m(n >> 16)},${m((n >> 8) & 255)},${m(n & 255)})`; };
  // a state / transition label in the visitor's language (model-graph rule R8: label + per-language labels)
  const txt = (o, fallback) => (o.labels && Object.keys(o.labels).length ? NPDevI18n.pick(o.labels, o.label || fallback) : (o.label || fallback));
  const packName = id =>(id === '' ? NPDevI18n.t('modelmap.pack.app', 'This app') : id);
  function toast(msg) { const t = $('toast'); t.textContent = msg; t.style.opacity = 1; clearTimeout(toast.h); toast.h = setTimeout(() => { t.style.opacity = 0; }, 4200); }
  // the day a shared view was saved, in the visitor's region
  function sharedViewDate(iso) {
    const at = new Date(iso || '');
    return isNaN(at.getTime()) ? '' : at.toLocaleDateString(NPDevI18n.tag ? NPDevI18n.tag() : undefined);
  }
  function fatal(msg) { const f = $('fatal'); f.textContent = msg; f.style.display = 'flex'; }
  function storageGet(key) { try { return localStorage.getItem(key); } catch (e) { return null; } }
  function storageSet(key, value) { try { localStorage.setItem(key, value); } catch (e) { /* blocked storage: the page still works */ } }
  // The NPDev Manager opens the map already signed in: "model-map.html#npdev-key=<key>" (a fragment, so the key never
  // reaches the server or its logs), the business screen's own hand-over. Keep the key where that screen keeps it,
  // use it first on this visit, and wipe it from the address bar and history.
  let managerKey = null;
  (function takeKeyFromManager() {
    const m = /^#npdev-key=([^&]*)/.exec(location.hash || '');
    if (!m) return;
    try { managerKey = decodeURIComponent(m[1]).trim() || null; } catch (e) { /* a bad fragment is ignored, never shown */ }
    if (managerKey) storageSet('npdev.businessUi.apiKey', managerKey);
    history.replaceState(null, '', location.pathname + location.search);
  })();
  function rounded(p, r) {
    r = r || 7;
    let d = `M${p[0].x},${p[0].y}`;
    for (let i = 1; i < p.length - 1; i++) {
      const a = p[i - 1], b = p[i], c = p[i + 1];
      const d1 = Math.hypot(b.x - a.x, b.y - a.y) || 1, d2 = Math.hypot(c.x - b.x, c.y - b.y) || 1, rr = Math.min(r, d1 / 2, d2 / 2);
      d += ` L${b.x + (a.x - b.x) * rr / d1},${b.y + (a.y - b.y) * rr / d1} Q${b.x},${b.y} ${b.x + (c.x - b.x) * rr / d2},${b.y + (c.y - b.y) * rr / d2}`;
    }
    const z = p[p.length - 1];
    return d + ` L${z.x},${z.y}`;
  }
  // elkjs 0.9.x: an edge inside a compound node comes back relative to it even with edgeCoords=ROOT. Normalise to root.
  function toRoot(g) {
    const abs = { root: { x: 0, y: 0 } };
    (function walk(n, ox, oy) { for (const c of n.children || []) { abs[c.id] = { x: ox + c.x, y: oy + c.y }; walk(c, ox + c.x, oy + c.y); } })(g, 0, 0);
    for (const e of g.edges || []) {
      const o = abs[e.container || 'root'] || abs.root;
      if (!o.x && !o.y) continue;
      for (const s of e.sections || []) for (const p of [s.startPoint, ...(s.bendPoints || []), s.endPoint]) { p.x += o.x; p.y += o.y; }
      for (const l of e.labels || []) { l.x += o.x; l.y += o.y; }
    }
    return { g, abs };
  }
  const sectionPoints = e => e.sections.flatMap(s => [s.startPoint, ...(s.bendPoints || []), s.endPoint]);

  // ------------------------------------------------------------------ server calls (app mode only)
  function headers(json) {
    const out = { 'X-NPDev-Request': '1' };
    const t = managerKey || TOKEN_KEYS.map(storageGet).find(Boolean);
    if (t) { out.Authorization = 'Bearer ' + t; out['X-Api-Key'] = t; }
    if (json) out['Content-Type'] = 'application/json';
    return out;
  }
  async function api(method, path, body) {
    const res = await fetch(path, { method, headers: headers(body !== undefined), body: body === undefined ? undefined : JSON.stringify(body), credentials: 'same-origin' });
    if (!res.ok) { const err = new Error('HTTP ' + res.status); err.status = res.status; throw err; }
    return res.status === 204 ? null : res.json();
  }

  // ------------------------------------------------------------------ access rules read as text
  function parseAccess(expr) {
    const res = {};
    if (!expr) return res;
    for (const part of expr.split('||')) {
      const roles = [...part.matchAll(/contains\('([A-Za-z0-9_]+)'\)/g)].map(m => m[1]);
      const rest = part.replace(/\$user\.roles\.contains\('[A-Za-z0-9_]+'\)/g, '').replace(/&&/g, '').replace(/[()\s]/g, '');
      for (const r of roles) if (res[r] !== 'all') res[r] = rest ? 'cond' : 'all';
    }
    return res;
  }
  const rolesIn = expr => [...new Set([...(expr || '').matchAll(/contains\('([A-Za-z0-9_]+)'\)/g)].map(m => m[1]))];

  // ------------------------------------------------------------------ Louvain (one level, deterministic) for pack colours
  function communities(nodes, edges) {
    const adj = new Map(nodes.map(n => [n, new Map()]));
    let m2 = 0;
    for (const [a, b, w] of edges) {
      if (a === b) continue;
      adj.get(a).set(b, (adj.get(a).get(b) || 0) + w); adj.get(b).set(a, (adj.get(b).get(a) || 0) + w); m2 += 2 * w;
    }
    const k = new Map(nodes.map(n => [n, [...adj.get(n).values()].reduce((s, x) => s + x, 0)]));
    const com = new Map(nodes.map(n => [n, n])), tot = new Map(nodes.map(n => [n, k.get(n)]));
    for (let it = 0, moved = true; moved && it < 60; it++) {
      moved = false;
      for (const n of nodes) {
        const c0 = com.get(n); tot.set(c0, tot.get(c0) - k.get(n));
        const wTo = new Map();
        for (const [nb, w] of adj.get(n)) wTo.set(com.get(nb), (wTo.get(com.get(nb)) || 0) + w);
        let best = c0, bestGain = (wTo.get(c0) || 0) - (m2 ? tot.get(c0) * k.get(n) / m2 : 0);
        for (const [c, w] of [...wTo].sort((x, y) => (x[0] < y[0] ? -1 : 1))) {
          const g = w - (m2 ? tot.get(c) * k.get(n) / m2 : 0);
          if (g > bestGain + 1e-9) { best = c; bestGain = g; }
        }
        com.set(n, best); tot.set(best, (tot.get(best) || 0) + k.get(n)); if (best !== c0) moved = true;
      }
    }
    return com;
  }

  // ------------------------------------------------------------------ graph preparation
  function prepare(graph) {
    G = graph; C = {}; IDS = graph.concepts.map(c => c.name);
    const refs = [];
    graph.concepts.forEach(c => c.fields.forEach(f => { if (f.ref) refs.push({ from: c.name, field: f.name, to: f.ref, req: f.required }); }));
    const indeg = {}; refs.forEach(r => { indeg[r.to] = (indeg[r.to] || 0) + 1; });
    const referrers = {}; refs.forEach(r => (referrers[r.to] = referrers[r.to] || []).push(`${short(r.from)}.${r.field}`));
    const touching = {};
    const walk = (flow, steps) => (steps || []).forEach(s => {
      if (s.scope) (touching[s.scope] = touching[s.scope] || new Set()).add(flow.name);
      ['then', 'else', 'loop', 'onFailure', 'onTimeout'].forEach(k => walk(flow, s[k]));
    });
    graph.flows.forEach(f => { if (f.concept) (touching[f.concept] = touching[f.concept] || new Set()).add(f.name); walk(f, f.steps); });
    // events a concept owns (events[].concept); the ones its lifecycle transitions emit are added per concept below
    const eventsOf = {};
    (graph.events || []).forEach(e => { if (e.concept) (eventsOf[e.concept] = eventsOf[e.concept] || new Set()).add(e.name); });

    const packIds = graph.packs.map(p => p.id);
    const pe = new Map();
    refs.forEach(r => { const a = packOf(r.from), b = packOf(r.to); if (a !== b && packIds.includes(b)) pe.set(a + '\u0000' + b, (pe.get(a + '\u0000' + b) || 0) + 1); });
    const com = communities(packIds, [...pe].map(([key, w]) => [...key.split('\u0000'), w]));
    const groups = {}; packIds.forEach(p => (groups[com.get(p)] = groups[com.get(p)] || []).push(p));
    const colorOf = {};
    Object.values(groups).sort((a, b) => b.length - a.length || (a[0] < b[0] ? -1 : 1))
      .forEach((g, i) => g.forEach(p => { colorOf[p] = PALETTE[Math.min(i, PALETTE.length - 1)]; }));
    PACK = {};
    graph.packs.forEach(p => { PACK[p.id] = { id: p.id, version: p.version, count: p.concepts, color: colorOf[p.id] || PALETTE[0], dep: false }; });

    for (const c of graph.concepts) {
      const R = c.fields.filter(f => f.ref).map((f, row) => ({ field: f.name, to: f.ref, req: f.required, row,
        hub: (indeg[f.ref] || 0) >= HUB_MIN_INBOUND && packOf(f.ref) !== c.pack }));
      const more = c.fields.length - R.length;
      const states = c.lifecycle ? c.lifecycle.states.length : 0;
      const label = c.labels && Object.keys(c.labels).length ? NPDevI18n.pick(c.labels, c.label) : c.label; // visitor's language
      // "Methods" of a concept = what can happen to it (D13): its lifecycle transitions, the processes that touch it,
      // and the events it owns or its transitions emit. All derived from the graph; the DSL is not touched.
      const transitions = c.lifecycle ? c.lifecycle.transitions : [];
      const evs = new Set(eventsOf[c.name] || []);
      transitions.forEach(t => { if (t.event) evs.add(t.event); });
      const nFlows = (touching[c.name] || new Set()).size;
      const methodsText = transitions.length || nFlows || evs.size ? methodsLine(transitions.length, nFlows, evs.size) : '';
      const lines = [...R.map(r => `${r.field} → ${short(r.to)}`), otherFieldsText(more, states), ...(methodsText ? [methodsText] : [])];
      C[c.name] = {
        raw: c, pack: c.pack, label, refs: R, more, states, transitions, events: [...evs].sort(), methodsText,
        w: Math.max(tw(label, 12, true) + 22, ...lines.map(l => tw(l, 11) + 20), 110), h: 26 + lines.length * 15 + 6,
        read: parseAccess(c.access.read), write: parseAccess(c.access.write), del: parseAccess(c.access.delete),
        in: referrers[c.name] || [], flows: [...(touching[c.name] || [])],
      };
    }
  }
  function methodsLine(transitions, flows, events) {
    return NPDevI18n.t('modelmap.node.methods', '{transitions} transitions · {flows} processes · {events} events', { transitions, flows, events });
  }
  // who may fire a lifecycle transition, for the diagram label and the details panel
  function transitionWho(t) {
    const roles = rolesIn(t.guard).filter(r => r !== 'ADMIN');
    return t.guard ? (roles.length ? roles.join(', ') : 'ADMIN') : NPDevI18n.t('modelmap.lifecycle.anyWriter', 'anyone who may write');
  }
  function otherFieldsText(more, states) {
    return states
      ? NPDevI18n.t('modelmap.node.fieldsAndStates', '{count} other fields · {states} states', { count: more, states })
      : NPDevI18n.t('modelmap.node.fields', '{count} other fields', { count: more });
  }

  function setFocus(packId, on) {
    focus = packId; focusOn = on;
    Object.values(PACK).forEach(p => { p.dep = on && p.id !== packId; });
    defaultHidden = [];
    if (on) {
      const touch = new Set();
      IDS.forEach(id => C[id].refs.forEach(r => {
        if (C[id].pack === packId) touch.add(r.to);
        if (packOf(r.to) === packId) touch.add(id);
      }));
      IDS.forEach(id => { if (C[id].pack !== packId && !touch.has(id)) defaultHidden.push(id); });
    }
    $('bDeps').hidden = !on;
  }

  // ------------------------------------------------------------------ visibility and filter
  function hiddenSet() {
    const h = new Set();
    for (const k of view.hidden) {
      if (k.startsWith('pack:')) { const p = k.slice(5); IDS.forEach(i => { if (C[i].pack === p) h.add(i); }); } else h.add(k);
    }
    return h;
  }
  function neighbours(id) {
    const s = new Set([id]);
    C[id].refs.forEach(r => { if (C[r.to]) s.add(r.to); });
    IDS.forEach(i => C[i].refs.forEach(r => { if (r.to === id) s.add(i); }));
    return s;
  }
  function termMatch(id, term) {
    const c = C[id], low = x => String(x).toLowerCase();
    const colon = term.indexOf(':');
    const key = colon > 0 ? term.slice(0, colon) : '', v = low(colon > 0 ? term.slice(colon + 1) : term);
    const roleHas = o => Object.keys(o).some(r => low(r).includes(v));
    switch (key) {
      case '': return low(c.label).includes(v) || low(id).includes(v);
      case 'pack': return low(c.pack).includes(v);
      case 'field': return c.raw.fields.some(f => low(f.name).includes(v));
      case 'type': return c.raw.fields.some(f => low(f.type || '') === v);
      case 'ref': return c.refs.some(r => low(short(r.to)).includes(v));
      case 'role': return roleHas(c.read) || roleHas(c.write) || roleHas(c.del);
      case 'read': return roleHas(c.read);
      case 'write': return roleHas(c.write);
      case 'has': return v === 'lifecycle' ? c.states > 0 : v === 'flow' ? c.flows.length > 0 : false;
      case 'near': {
        const hit = IDS.find(i => low(C[i].label) === v) || IDS.find(i => low(short(i)) === v) || IDS.find(i => low(C[i].label).includes(v));
        return hit ? neighbours(hit).has(id) : false;
      }
      default: return false;
    }
  }
  function matchSet() {
    const terms = view.q.trim().split(/\s+/).filter(Boolean);
    if (!terms.length) return null;
    const m = new Set(IDS.filter(id => terms.every(t => (t.startsWith('-') && t.length > 1 ? !termMatch(id, t.slice(1)) : termMatch(id, t)))));
    if (view.nb) [...m].forEach(id => neighbours(id).forEach(n => m.add(n)));
    return m;
  }
  function visibleIds() {
    const h = hiddenSet(), m = view.mode === 'only' ? matchSet() : null;
    return IDS.filter(i => !h.has(i) && (!m || m.has(i)));
  }
  function edgesOf(vis) {
    const v = new Set(vis), out = [];
    for (const i of vis) for (const r of C[i].refs) if (!r.hub && r.to !== i && v.has(r.to)) out.push({ id: i + '.' + r.field, s: i, t: r.to, row: r.row, req: r.req });
    return out;
  }

  // ------------------------------------------------------------------ undo
  const snapshot = () => JSON.stringify({ pos: view.pos, hidden: view.hidden });
  function pushUndo(s) { undoStack.push(s || snapshot()); if (undoStack.length > 100) undoStack.shift(); }
  function undo() {
    const s = undoStack.pop();
    if (!s) { toast(NPDevI18n.t('modelmap.toast.nothingToUndo', 'Nothing to undo')); return; }
    const o = JSON.parse(s); view.pos = o.pos; view.hidden = o.hidden; syncTree(); render();
  }

  // ------------------------------------------------------------------ ER layout
  // A layered layout (ELK) puts every concept that has no reference line in the same layer, so a pack of loose
  // concepts became one tall column, and packs with no line between them were stacked the same way. The drawing is
  // therefore cut into pieces first (a piece = concepts joined by reference lines). A piece inside one pack is laid
  // out alone, and a pack's pieces are packed in rows: linked pieces first, then the loose concepts, in model order.
  // Packs joined by a line form an island laid out by ELK with the packs as groups, each pack's own pieces riding
  // along as one block. The islands are packed in rows as well.
  const GAP = 18, PACK_GAP = 30;
  const FRAME = { left: 10, top: 26, right: 10, bottom: 10 }; // render() draws a pack's frame this far around its concepts
  const ER_OPTIONS = { ...ELK_BASE, 'elk.direction': 'RIGHT', 'elk.edgeRouting': 'ORTHOGONAL',
    'elk.layered.spacing.nodeNodeBetweenLayers': '46', 'elk.spacing.nodeNode': '18', 'elk.spacing.edgeEdge': '8' };

  // the drawing area's shape: a layout that matches it is shown at the largest zoom by fit()
  function stageShape() {
    const r = stage.getBoundingClientRect();
    return r.width > 50 && r.height > 50 ? { w: r.width, h: r.height } : { w: 16, h: 10 };
  }
  // rows of boxes ({w, h}) in their order; of the widths a first row can take, the one that fits the stage largest
  function shelf(items, gap) {
    const widest = Math.max(0, ...items.map(b => b.w)), S = stageShape();
    const rows = width => {
      const at = [];
      let x = 0, y = 0, rowH = 0, w = 0;
      for (const b of items) {
        if (x > 0 && x + b.w > width) { x = 0; y += rowH + gap; rowH = 0; }
        at.push({ x, y }); x += b.w + gap; rowH = Math.max(rowH, b.h); w = Math.max(w, x - gap);
      }
      return { at, miss: Math.max(w / S.w, (y + rowH) / S.h) };
    };
    let best = rows(widest);
    for (let k = 0, first = -gap; k < items.length; k++) {
      first += gap + items[k].w;
      if (first <= widest) continue;
      const r = rows(first);
      if (r.miss < best.miss - 1e-9) best = r;
    }
    return best.at;
  }
  // a block = concept positions + line routes, relative to its own top-left corner
  function place(b, dx, dy, pos, rts) {
    for (const [i, q] of Object.entries(b.pos)) pos[i] = { x: q.x + dx, y: q.y + dy };
    for (const [id, pts] of Object.entries(b.routes)) rts[id] = pts.map(q => ({ x: q.x + dx, y: q.y + dy }));
  }
  function block(pos, rts, frames) {
    let x1 = Infinity, y1 = Infinity, x2 = -Infinity, y2 = -Infinity;
    const see = (x, y, w, h) => { x1 = Math.min(x1, x); y1 = Math.min(y1, y); x2 = Math.max(x2, x + w); y2 = Math.max(y2, y + h); };
    Object.entries(pos).forEach(([i, q]) => see(q.x, q.y, C[i].w, C[i].h));
    Object.values(rts).forEach(pts => pts.forEach(q => see(q.x, q.y, 0, 0)));
    (frames || []).forEach(f => see(f.x, f.y, f.w, f.h));
    const b = { w: x2 - x1, h: y2 - y1, pos: {}, routes: {} };
    place({ pos, routes: rts }, -x1, -y1, b.pos, b.routes);
    return b;
  }
  function packRows(blocks, gap) {
    const at = shelf(blocks, gap), pos = {}, rts = {};
    blocks.forEach((b, k) => place(b, at[k].x, at[k].y, pos, rts));
    return block(pos, rts);
  }
  function pieces(vis, edges) {
    const up = new Map(vis.map(i => [i, i]));
    const find = i => (up.get(i) === i ? i : (up.set(i, find(up.get(i))), up.get(i)));
    edges.forEach(e => { const a = find(e.s), b = find(e.t); if (a !== b) up.set(b, a); });
    const out = new Map();
    vis.forEach(i => { const r = find(i); if (!out.has(r)) out.set(r, []); out.get(r).push(i); });
    return [...out.values()]; // model order of each piece's first concept
  }
  async function layPiece(ids, edges) {
    if (ids.length === 1) return { w: C[ids[0]].w, h: C[ids[0]].h, pos: { [ids[0]]: { x: 0, y: 0 } }, routes: {}, single: true };
    const inside = new Set(ids), own = edges.filter(e => inside.has(e.s));
    const { g } = toRoot(await elk.layout({ id: 'root', layoutOptions: ER_OPTIONS,
      children: ids.map(i => ({ id: i, width: C[i].w, height: C[i].h })),
      edges: own.map(e => ({ id: e.id, sources: [e.s], targets: [e.t] })) }));
    const pos = {}, rts = {};
    g.children.forEach(n => { pos[n.id] = { x: n.x, y: n.y }; });
    (g.edges || []).forEach(e => { if (e.sections) rts[e.id] = sectionPoints(e); });
    return block(pos, rts);
  }
  async function layIsland(packs, byPack, own, linked, edges) {
    const pad = `[top=${FRAME.top},left=${FRAME.left},bottom=${FRAME.bottom},right=${FRAME.right}]`, here = new Set(packs);
    const { g, abs } = toRoot(await elk.layout({
      id: 'root',
      layoutOptions: { ...ER_OPTIONS, 'elk.hierarchyHandling': 'INCLUDE_CHILDREN', 'elk.json.edgeCoords': 'ROOT',
        'elk.aspectRatio': String(stageShape().w / stageShape().h) },
      children: packs.map(p => ({ id: 'pack:' + p, layoutOptions: { 'elk.padding': pad },
        children: [...byPack[p].filter(i => linked.has(i)).map(i => ({ id: i, width: C[i].w, height: C[i].h })),
          ...(own[p] ? [{ id: 'block:' + p, width: own[p].w, height: own[p].h }] : [])] })),
      edges: edges.filter(e => linked.has(e.s) && here.has(C[e.s].pack)).map(e => ({ id: e.id, sources: [e.s], targets: [e.t] })),
    }));
    const pos = {}, rts = {};
    linked.forEach(i => { if (here.has(C[i].pack)) pos[i] = { x: abs[i].x, y: abs[i].y }; });
    packs.forEach(p => { if (own[p]) place(own[p], abs['block:' + p].x, abs['block:' + p].y, pos, rts); });
    (g.edges || []).forEach(e => { if (e.sections) rts[e.id] = sectionPoints(e); });
    const frames = (g.children || []).map(P => ({ x: P.x, y: P.y, w: P.width, h: P.height }));
    return block(pos, rts, frames);
  }
  async function autoLayout(keepUndo) {
    if (keepUndo !== false) pushUndo();
    const vis = visibleIds(), edges = edgesOf(vis), byPack = {};
    vis.forEach(i => (byPack[C[i].pack] = byPack[C[i].pack] || []).push(i));
    const packIds = Object.keys(byPack).sort();
    // pieces inside one pack -> that pack's own block; a piece across packs joins them into one island
    const up = new Map(packIds.map(p => [p, p]));
    const find = p => (up.get(p) === p ? p : (up.set(p, find(up.get(p))), up.get(p)));
    const local = {}, linked = new Set();
    for (const piece of pieces(vis, edges)) {
      const ps = [...new Set(piece.map(i => C[i].pack))];
      if (ps.length === 1) { (local[ps[0]] = local[ps[0]] || []).push(await layPiece(piece, edges)); continue; }
      piece.forEach(i => linked.add(i));
      ps.forEach(p => { const a = find(ps[0]), b = find(p); if (a !== b) up.set(b, a); });
    }
    const own = {};
    for (const p of packIds) {
      if (local[p]) own[p] = packRows([...local[p].filter(b => !b.single), ...local[p].filter(b => b.single)], GAP);
    }
    const islands = new Map();
    packIds.forEach(p => { const r = find(p); if (!islands.has(r)) islands.set(r, []); islands.get(r).push(p); });
    const blocks = [];
    for (const packs of islands.values()) {
      if (packs.length > 1) { blocks.push(await layIsland(packs, byPack, own, linked, edges)); continue; }
      // a lone pack: its frame is drawn around the concepts, so leave room for it
      const b = own[packs[0]], f = { w: b.w + FRAME.left + FRAME.right, h: b.h + FRAME.top + FRAME.bottom, pos: {}, routes: {} };
      place(b, FRAME.left, FRAME.top, f.pos, f.routes);
      blocks.push(f);
    }
    const at = shelf(blocks, PACK_GAP), rts = {};
    blocks.forEach((b, k) => place(b, at[k].x, at[k].y, view.pos, rts));
    routes = {};
    for (const e of edges) if (rts[e.id]) routes[e.id] = { pts: rts[e.id], a: { ...view.pos[e.s] }, b: { ...view.pos[e.t] } };
    render(); fit();
  }
  function elbow(e) {
    const a = view.pos[e.s], b = view.pos[e.t], A = C[e.s], B = C[e.t];
    const sy = a.y + 34 + e.row * 15, ty = b.y + 11;
    if (b.x > a.x + A.w + 16) { const sx = a.x + A.w, tx = b.x, mx = (sx + tx) / 2; return [{ x: sx, y: sy }, { x: mx, y: sy }, { x: mx, y: ty }, { x: tx, y: ty }]; }
    if (b.x + B.w < a.x - 16) { const sx = a.x, tx = b.x + B.w, mx = (sx + tx) / 2; return [{ x: sx, y: sy }, { x: mx, y: sy }, { x: mx, y: ty }, { x: tx, y: ty }]; }
    const sx = a.x + A.w, tx = b.x + B.w, mx = Math.max(sx, tx) + 22;
    return [{ x: sx, y: sy }, { x: mx, y: sy }, { x: mx, y: ty }, { x: tx, y: ty }];
  }
  const samePoint = (p, q) => p && q && Math.abs(p.x - q.x) < 0.5 && Math.abs(p.y - q.y) < 0.5;
  function placeMissing(list) {
    const missing = list.filter(i => !view.pos[i]);
    if (!missing.length) return;
    const placed = list.filter(i => view.pos[i]);
    let x = 0, y = 0;
    if (placed.length) { x = Math.min(...placed.map(i => view.pos[i].x)); y = Math.max(...placed.map(i => view.pos[i].y + C[i].h)) + 60; }
    missing.forEach(i => { view.pos[i] = { x, y }; x += C[i].w + 24; });
  }

  // ------------------------------------------------------------------ ER render
  const SVG_STYLE = '<style>text{fill:#222;font-family:"Segoe UI",Inter,Arial,sans-serif}.nm{font-size:12px;font-weight:700}.sm{font-size:11px}.xs{font-size:10px;fill:#666}'
    + '.dim{opacity:.13}.ref{fill:none;stroke:#666;stroke-width:1.1}.ref.hot{stroke:#c0392b;stroke-width:2.2}.concept{cursor:move}.packhead{cursor:move}.sel>rect:first-child{stroke-width:3.2}.concept:focus{outline:none}.concept:focus-visible>rect:first-child{stroke:#1a56db;stroke-width:3.6}</style>';
  const DEFS = '<defs>'
    + '<marker id="mm-many" viewBox="-16 -8 17 16" markerWidth="17" markerHeight="16" markerUnits="userSpaceOnUse" orient="auto-start-reverse"><path d="M-11,0 L0,-6 M-11,0 L0,0 M-11,0 L0,6" stroke="#444" stroke-width="1.3" fill="none"/><circle cx="-14" cy="0" r="2.6" fill="#fff" stroke="#444" stroke-width="1.2"/></marker>'
    + '<marker id="mm-one" viewBox="-14 -8 15 16" markerWidth="15" markerHeight="16" markerUnits="userSpaceOnUse" orient="auto-start-reverse"><path d="M-5,-6 L-5,6 M-9,-6 L-9,6" stroke="#444" stroke-width="1.3"/></marker>'
    + '<marker id="mm-zone" viewBox="-16 -8 17 16" markerWidth="17" markerHeight="16" markerUnits="userSpaceOnUse" orient="auto-start-reverse"><path d="M-5,-6 L-5,6" stroke="#444" stroke-width="1.3"/><circle cx="-11" cy="0" r="3" fill="#fff" stroke="#444" stroke-width="1.2"/></marker>'
    + '<marker id="mm-arrow" viewBox="-10 -5 10 10" markerWidth="10" markerHeight="10" markerUnits="userSpaceOnUse" orient="auto-start-reverse"><path d="M-9,-4.5 L0,0 L-9,4.5 z" fill="#555"/></marker>'
    + '</defs>';

  svg.insertAdjacentHTML('afterbegin', SVG_STYLE + DEFS); // line style + cardinality markers of the main drawing (share strips and re-adds them)

  function render() {
    const vis = visibleIds(), m = view.mode === 'dim' ? matchSet() : null;
    placeMissing(vis);
    const boxes = {};
    vis.forEach(i => {
      const p = C[i].pack, q = view.pos[i], b = boxes[p] || (boxes[p] = { x1: 1e9, y1: 1e9, x2: -1e9, y2: -1e9, lit: false });
      b.x1 = Math.min(b.x1, q.x); b.y1 = Math.min(b.y1, q.y); b.x2 = Math.max(b.x2, q.x + C[i].w); b.y2 = Math.max(b.y2, q.y + C[i].h);
      if (!m || m.has(i)) b.lit = true;
    });
    let packs = '', lines = '', nodes = '';
    for (const [p, b] of Object.entries(boxes)) {
      const P = PACK[p], col = P.color, dep = P.dep;
      const head = dep ? `${packName(p)} · ${NPDevI18n.t('modelmap.pack.dependency', 'dependency')}` : packName(p);
      packs += `<g class="${b.lit ? '' : 'dim'}"><rect x="${b.x1 - 10}" y="${b.y1 - 26}" width="${b.x2 - b.x1 + 20}" height="${b.y2 - b.y1 + 36}" rx="10" fill="${dep ? '#f6f6f6' : tint(col, 0.1)}" stroke="${dep ? '#bbb' : tint(col, 0.7)}" stroke-dasharray="4 3"/>`
        + `<g class="packhead" data-pack="${esc(p)}"><rect x="${b.x1 - 10}" y="${b.y1 - 26}" width="${b.x2 - b.x1 + 20}" height="22" fill="transparent"/><text x="${b.x1}" y="${b.y1 - 9}" class="nm" style="fill:${dep ? '#888' : shade(col)}">${esc(head)}</text></g></g>`;
    }
    for (const e of edgesOf(vis)) {
      const r = routes[e.id];
      const pts = r && samePoint(r.a, view.pos[e.s]) && samePoint(r.b, view.pos[e.t]) ? r.pts : elbow(e);
      const hot = selected && (e.s === selected || e.t === selected), dim = m && !(m.has(e.s) && m.has(e.t));
      lines += `<path class="ref${hot ? ' hot' : ''}${dim ? ' dim' : ''}" data-s="${esc(e.s)}" data-t="${esc(e.t)}" d="${rounded(pts)}" marker-start="url(#mm-many)" marker-end="url(#mm-${e.req ? 'one' : 'zone'})"/>`;
    }
    for (const i of vis) {
      const c = C[i], q = view.pos[i], col = PACK[c.pack].dep ? '#999' : PACK[c.pack].color;
      let y = 38, inner = '';
      for (const r of c.refs) {
        if (r.hub) inner += `<rect x="6" y="${y - 11}" width="${c.w - 12}" height="14" rx="7" fill="${tint(PACK[packOf(r.to)] ? PACK[packOf(r.to)].color : '#999999', 0.3)}"/>`;
        inner += `<text x="10" y="${y}" class="sm">${esc(r.field)} → ${esc(short(r.to))}${r.hub ? ' ⇢' : ''}</text>`;
        y += 15;
      }
      inner += `<text x="10" y="${y}" class="xs">${esc(otherFieldsText(c.more, c.states))}</text>`;
      if (c.methodsText) inner += `<text x="10" y="${y + 15}" class="xs">${esc(c.methodsText)}</text>`;
      const d = decor[i];
      const ring = d ? `<rect x="-4" y="-4" width="${c.w + 8}" height="${c.h + 8}" rx="9" fill="none" stroke="${d.color}" stroke-width="3"${d.dash ? ' stroke-dasharray="6 3"' : ''}/>`
        + (d.badge ? `<text x="${c.w + 4}" y="-8" text-anchor="end" class="xs" style="fill:${d.color};font-weight:700">${esc(d.badge)}</text>` : '')
        + (d.title ? `<title>${esc(d.title)}</title>` : '') : '';
      nodes += `<g class="concept${m && !m.has(i) ? ' dim' : ''}${selected === i ? ' sel' : ''}" data-id="${esc(i)}" tabindex="0" role="button" transform="translate(${q.x},${q.y})">`
        + `<rect width="${c.w}" height="${c.h}" rx="6" fill="#fff" stroke="${col}" stroke-width="1.3"/><rect width="${c.w}" height="22" rx="6" fill="${tint(col, 0.3)}"/>`
        + `${ring}<text x="10" y="15" class="nm">${esc(c.label)}</text>${inner}</g>`;
    }
    vp.innerHTML = packs + lines + nodes;
    applyVp();
    const mm = matchSet();
    $('qinfo').textContent = view.q.trim() ? NPDevI18n.t('modelmap.filter.matches', '{count} concept(s) match', { count: mm ? mm.size : 0 }) : '';
    $('hud').textContent = NPDevI18n.t('modelmap.hud.status', '{shown} of {total} concepts shown · {refs} references · zoom {zoom}%',
      { shown: vis.length, total: IDS.length, refs: edgesOf(vis).length, zoom: Math.round(view.vp.s * 100) });
    if (ready) storageSet(storeKey(), JSON.stringify(viewFile()));
  }
  function applyVp() { vp.setAttribute('transform', `translate(${view.vp.tx},${view.vp.ty}) scale(${view.vp.s})`); }
  function bounds() {
    const vis = visibleIds();
    if (!vis.length) return { x: 0, y: 0, w: 100, h: 100 };
    let x1 = 1e9, y1 = 1e9, x2 = -1e9, y2 = -1e9;
    vis.forEach(i => { const q = view.pos[i]; if (!q) return; x1 = Math.min(x1, q.x - 12); y1 = Math.min(y1, q.y - 30); x2 = Math.max(x2, q.x + C[i].w + 40); y2 = Math.max(y2, q.y + C[i].h + 12); });
    return { x: x1, y: y1, w: x2 - x1, h: y2 - y1 };
  }
  function fit() {
    const r = stage.getBoundingClientRect(), b = bounds(), s = Math.min(r.width / b.w, r.height / b.h, 1.5) * 0.95;
    view.vp = { s, tx: (r.width - b.w * s) / 2 - b.x * s, ty: (r.height - b.h * s) / 2 - b.y * s };
    render();
  }

  // ------------------------------------------------------------------ side tree
  function buildTree() {
    let h = '';
    for (const p of Object.values(PACK)) {
      const members = IDS.filter(i => C[i].pack === p.id).sort();
      // the pack's checkbox sits BESIDE the <details>, not inside its <summary> (an interactive control inside a summary is
      // nested-interactive for a screen reader); CSS (.pkw/.pkcb) puts it back where the eye expects it
      h += `<div class="pkw"><input type="checkbox" class="pkcb" data-pack="${esc(p.id)}" aria-label="${esc(packName(p.id))}"><details class="pk"><summary><span class="sw" style="background:${p.dep ? '#bbb' : p.color}"></span>${esc(packName(p.id))}`
        + `${p.dep ? ` <i style="color:#595959">${esc(NPDevI18n.t('modelmap.pack.dependency', 'dependency'))}</i>` : ''}<span class="cnt">${members.length}</span></summary>`
        + members.map(i => `<div class="row cl"><label><input type="checkbox" data-id="${esc(i)}"> ${esc(C[i].label)}</label></div>`).join('') + '</details></div>';
    }
    $('tree').innerHTML = h;
  }
  function syncTree() {
    const h = new Set(view.hidden);
    document.querySelectorAll('#tree input[data-pack]').forEach(cb => { cb.checked = !h.has('pack:' + cb.dataset.pack); });
    document.querySelectorAll('#tree input[data-id]').forEach(cb => { cb.checked = !h.has(cb.dataset.id); cb.disabled = h.has('pack:' + C[cb.dataset.id].pack); });
  }
  $('tree').addEventListener('change', e => {
    const cb = e.target;
    pushUndo();
    const key = cb.dataset.pack !== undefined ? 'pack:' + cb.dataset.pack : cb.dataset.id;
    view.hidden = view.hidden.filter(k => k !== key);
    if (!cb.checked) view.hidden.push(key);
    syncTree(); render();
  });

  // ------------------------------------------------------------------ details panel
  function chips(roles) {
    const entries = Object.entries(roles);
    if (!entries.length) return `<i>${esc(NPDevI18n.t('modelmap.panel.noRule', 'no rule'))}</i>`;
    return entries.map(([r, v]) => `<span class="chip">${esc(r)}${v === 'all' ? '' : ' (' + esc(NPDevI18n.t('modelmap.panel.ownRows', 'some rows')) + ')'}</span>`).join('');
  }
  // Buttons other views add to a concept's details panel (addPanelAction): [{id, label, run(conceptId)}].
  const panelActions = [];
  function showPanel(id) {
    const d = C[id], raw = d.raw;
    let h = `<div style="font-weight:700;color:${shade(PACK[d.pack].color)}">${esc(packName(d.pack))}${PACK[d.pack].dep ? ' (' + esc(NPDevI18n.t('modelmap.pack.dependency', 'dependency')) + ')' : ''}</div>`
      + `<h2>${esc(d.label)}</h2><div class="row"><button id="pHide">${esc(NPDevI18n.t('modelmap.panel.hide', 'Hide'))}</button>`
      + `<button id="pNear">${esc(NPDevI18n.t('modelmap.panel.onlyNear', 'Only this and its neighbours'))}</button>`
      + panelActions.map((a, i) => `<button data-pa="${i}">${esc(a.label)}</button>`).join('') + '</div>'
      + `<h3>${esc(NPDevI18n.t('modelmap.panel.fields', 'Fields'))}</h3><table>`
      + raw.fields.map(f => `<tr><td>${f.id ? '🔑 ' : ''}${f.required ? '<b>' : ''}${esc(f.name)}${f.required ? ' *</b>' : ''}${f.sensitive ? ' 🔒' : ''}</td>`
        + `<td class="t">${esc(f.ref ? '→ ' + short(f.ref) : f.enumValues.length ? f.enumValues.join(' | ') : f.type || '')}</td></tr>`).join('') + '</table>';
    if (raw.lifecycle) {
      h += `<h3>${esc(NPDevI18n.t('modelmap.panel.lifecycle', 'Lifecycle'))}</h3>`
        + raw.lifecycle.states.map(s => `<span class="chip">${esc(txt(s, s.value))}</span>`).join('')
        + `<div class="row"><button id="pLife">${esc(NPDevI18n.t('modelmap.panel.showLifecycle', 'Show the lifecycle diagram'))}</button></div>`;
    }
    h += `<h3>${esc(NPDevI18n.t('modelmap.panel.read', 'Who may read'))}</h3>${chips(d.read)}`
      + `<h3>${esc(NPDevI18n.t('modelmap.panel.write', 'Who may write'))}</h3>${chips(d.write)}`;
    if (raw.access.delete) h += `<h3>${esc(NPDevI18n.t('modelmap.panel.delete', 'Who may delete'))}</h3>${chips(d.del)}`;
    if (d.transitions.length || d.flows.length || d.events.length) {   // D13: "Methods" = what can happen to the concept
      const sub = text => `<div style="margin:8px 0 2px;color:#666;font-size:11px">${esc(text)}</div>`;
      h += `<h3>${esc(NPDevI18n.t('modelmap.panel.methods', 'Methods'))}</h3>`;
      if (d.transitions.length) {
        h += sub(NPDevI18n.t('modelmap.panel.methodTransitions', 'Lifecycle transitions')) + '<table class="mm-methods">'
          + d.transitions.map(t => `<tr><td>${esc(txt(t, `${t.from} → ${t.to}`))}</td><td class="t">${esc(NPDevI18n.t('modelmap.lifecycle.who', 'who: {roles}', { roles: transitionWho(t) }))}`
            + (t.event ? `<br>${esc(NPDevI18n.t('modelmap.lifecycle.emits', 'emits {event}', { event: short(t.event) }))}` : '') + '</td></tr>').join('') + '</table>';
      }
      if (d.flows.length) h += sub(NPDevI18n.t('modelmap.panel.flows', 'Processes that touch it')) + d.flows.map(f => `<button class="chip" data-flow="${esc(f)}">${esc(short(f))}</button>`).join('');
      if (d.events.length) h += sub(NPDevI18n.t('modelmap.panel.methodEvents', 'Events')) + d.events.map(e => `<span class="chip">${esc(short(e))}</span>`).join('');
    }
    if (d.in.length) h += `<h3>${esc(NPDevI18n.t('modelmap.panel.pointedBy', 'Pointed to by'))}</h3>` + d.in.map(r => `<span class="chip">${esc(r)}</span>`).join('');
    const panel = $('panel');
    panel.innerHTML = h;
    $('pHide').onclick = () => { pushUndo(); view.hidden.push(id); selected = null; syncTree(); render(); };
    $('pNear').onclick = () => { view.q = 'near:' + short(id); view.mode = 'only'; $('q').value = view.q; document.querySelector('input[name=mode][value=only]').checked = true; autoLayout(); };
    panel.querySelectorAll('button[data-pa]').forEach(b => { b.onclick = () => panelActions[Number(b.dataset.pa)].run(id); });
    if ($('pLife')) $('pLife').onclick = () => openOverlay(NPDevI18n.t('modelmap.overlay.lifecycleTitle', 'Lifecycle of {name}', { name: d.label }), () => lifecycleSvg(id));
    panel.querySelectorAll('button[data-flow]').forEach(b => { b.onclick = () => openOverlay(NPDevI18n.t('modelmap.overlay.flowTitle', 'Process {name}', { name: short(b.dataset.flow) }), () => processSvg(b.dataset.flow)); });
  }

  // ------------------------------------------------------------------ overlay diagrams (lifecycle, process)
  async function openOverlay(title, build) {
    $('ovTitle').textContent = title;
    $('ovBody').innerHTML = '';
    $('overlay').classList.add('open');
    try { $('ovBody').innerHTML = await build(); } catch (e) { $('ovBody').textContent = NPDevI18n.t('modelmap.overlay.failed', 'This diagram could not be drawn: {reason}', { reason: e.message }); }
  }
  $('ovClose').onclick = () => $('overlay').classList.remove('open');
  addEventListener('keydown', e => { if (e.key === 'Escape') $('overlay').classList.remove('open'); });

  function svgWrap(w, h, body) {
    return `<svg xmlns="http://www.w3.org/2000/svg" width="${w + 40}" height="${h + 40}" viewBox="-20 -20 ${w + 40} ${h + 40}">${SVG_STYLE}${DEFS}${body}</svg>`;
  }
  async function lifecycleSvg(id) {
    const L = C[id].raw.lifecycle, col = PACK[C[id].pack].color;
    const children = [{ id: '__start', width: 16, height: 16 }, ...L.states.map(s => ({ id: 's:' + s.value, width: Math.max(tw(txt(s, s.value), 13, true) + 34, 96), height: 38 }))];
    const meta = {};
    const edges = [];
    const init = L.states.find(s => s.initial);
    if (init) edges.push({ id: 'init', sources: ['__start'], targets: ['s:' + init.value] });
    L.transitions.forEach((t, i) => {
      const lines = [{ t: txt(t, `${t.from} → ${t.to}`), cls: 'nm' }, { t: NPDevI18n.t('modelmap.lifecycle.who', 'who: {roles}', { roles: transitionWho(t) }), cls: 'xs' }];
      if (t.event) lines.push({ t: NPDevI18n.t('modelmap.lifecycle.emits', 'emits {event}', { event: short(t.event) }), cls: 'xs' });
      meta['t' + i] = lines;
      const w = Math.max(...lines.map(l => tw(l.t, l.cls === 'nm' ? 12 : 10, l.cls === 'nm'))) + 6;
      edges.push({ id: 't' + i, sources: ['s:' + t.from], targets: ['s:' + t.to], labels: [{ id: 'l' + i, text: lines[0].t, width: w, height: lines.length * 13 + 2 }] });
    });
    const { g } = toRoot(await elk.layout({ id: 'root', layoutOptions: { ...ELK_BASE, 'elk.direction': 'RIGHT', 'elk.edgeRouting': 'ORTHOGONAL',
      'elk.layered.spacing.nodeNodeBetweenLayers': '50', 'elk.spacing.nodeNode': '40', 'elk.spacing.edgeLabel': '4', 'elk.spacing.edgeEdge': '14',
      'elk.edgeLabels.placement': 'CENTER' }, children, edges }));
    let body = '';
    for (const e of g.edges) {
      body += `<path d="${rounded(sectionPoints(e), 9)}" fill="none" stroke="#666" stroke-width="1.4" marker-end="url(#mm-arrow)"/>`;
      for (const l of e.labels || []) {
        body += `<rect x="${l.x - 2}" y="${l.y - 1}" width="${l.width + 4}" height="${l.height + 2}" rx="4" fill="#fff" opacity=".92"/>`;
        (meta[e.id] || []).forEach((ln, i) => { body += `<text x="${l.x + 1}" y="${l.y + 11 + i * 13}" class="${ln.cls}">${esc(ln.t)}</text>`; });
      }
    }
    for (const n of g.children) {
      if (n.id === '__start') { body += `<circle cx="${n.x + 8}" cy="${n.y + 8}" r="8" fill="#333"/>`; continue; }
      const s = L.states.find(x => 's:' + x.value === n.id);
      body += `<g transform="translate(${n.x},${n.y})"><rect width="${n.width}" height="${n.height}" rx="19" fill="${s.terminal ? '#f3f3f3' : tint(col, 0.25)}" stroke="${s.terminal ? '#444' : col}" stroke-width="1.6"/>`
        + (s.terminal ? `<rect x="3" y="3" width="${n.width - 6}" height="${n.height - 6}" rx="16" fill="none" stroke="#444"/>` : '')
        + `<text x="${n.width / 2}" y="17" text-anchor="middle" class="nm">${esc(txt(s, s.value))}</text><text x="${n.width / 2}" y="30" text-anchor="middle" class="xs">${esc(s.value)}</text></g>`;
    }
    return svgWrap(g.width, g.height, body);
  }
  async function processSvg(flowName) {
    const flows = Object.fromEntries(G.flows.map(f => [f.name, f]));
    let seq = 0;
    const meta = {}, edges = [];
    const add = (container, kind, lines, extra) => {
      const id = 'n' + (seq++);
      const w = Math.max(...lines.map(l => tw(l.t, l.cls === 'nm' ? 12 : 10.5, l.cls === 'nm'))) + (kind === 'branch' ? 70 : 30);
      const h = kind === 'branch' ? 30 + lines.length * 13 : 12 + lines.length * 14;
      container.push({ id, width: Math.max(w, kind === 'branch' ? 150 : 120), height: Math.max(h, 34), ...(extra || {}) });
      meta[id] = { kind, lines };
      return id;
    };
    const link = (from, to, label) => edges.push({ id: 'e' + edges.length, sources: [from], targets: [to],
      ...(label ? { labels: [{ id: 'el' + edges.length, text: label, width: tw(label, 10.5) + 6, height: 14 }] } : {}) });
    function sequence(steps, container, depth) {
      let entry = null, exits = [];
      for (const s of steps || []) {
        const r = step(s, container, depth);
        if (!entry) entry = r.entry;
        exits.forEach(([n, l]) => link(n, r.entry, l));
        exits = r.exits;
      }
      return { entry, exits };
    }
    function step(s, container, depth) {
      const yes = NPDevI18n.t('modelmap.flow.yes', 'yes'), no = NPDevI18n.t('modelmap.flow.no', 'no');
      const verbs = { createConcept: NPDevI18n.t('modelmap.flow.create', 'create'), updateConcept: NPDevI18n.t('modelmap.flow.update', 'update'),
        readConcept: NPDevI18n.t('modelmap.flow.read', 'read'), deleteConcept: NPDevI18n.t('modelmap.flow.delete', 'delete'),
        invariant: NPDevI18n.t('modelmap.flow.check', 'check the rules of') };
      if (verbs[s.type]) {
        const n = add(container, 'data', [{ t: verbs[s.type], cls: 'xs' }, ...(s.scope ? [{ t: short(s.scope), cls: 'sm', color: shade((PACK[packOf(s.scope)] || { color: '#555555' }).color) }] : [])]);
        return { entry: n, exits: [[n]] };
      }
      if (s.type === 'branch') {
        const n = add(container, 'branch', [{ t: s.name, cls: 'nm' }, ...(s.condition ? [{ t: s.condition, cls: 'xs' }] : [])]);
        const out = [];
        for (const [k, lab] of [['then', yes], ['else', no]]) {
          if (s[k] && s[k].length) { const r = sequence(s[k], container, depth); link(n, r.entry, lab); out.push(...r.exits); } else out.push([n, lab]);
        }
        return { entry: n, exits: out };
      }
      if (s.type === 'await' || s.type === 'awaitEvent') {
        const lines = [{ t: NPDevI18n.t('modelmap.flow.waitFor', 'wait for {event}', { event: short(s.awaitEvent || '') }), cls: 'nm' }];
        if (s.taskRoles) lines.push({ t: NPDevI18n.t('modelmap.flow.task', 'task for {roles}: {outcomes}', { roles: s.taskRoles.join(', '), outcomes: (s.taskOutcomes || []).join(' / ') }), cls: 'xs' });
        if (s.timeoutSeconds) lines.push({ t: NPDevI18n.t('modelmap.flow.timeoutDays', 'timeout {days} days', { days: Math.round(s.timeoutSeconds / 86400) }), cls: 'xs' });
        const n = add(container, 'await', lines);
        const out = [[n, NPDevI18n.t('modelmap.flow.answered', 'answered')]];
        if (s.onTimeout && s.onTimeout.length) { const r = sequence(s.onTimeout, container, depth); link(n, r.entry, NPDevI18n.t('modelmap.flow.timeout', 'timeout')); out.push(...r.exits); }
        return { entry: n, exits: out };
      }
      if (s.type === 'callFlow' && s.flow && flows[s.flow] && depth < 2) {
        const sub = [];
        const id = 'n' + (seq++);
        container.push({ id, children: sub, layoutOptions: { 'elk.padding': '[top=34,left=14,bottom=14,right=14]', 'elk.direction': 'DOWN' } });
        meta[id] = { kind: 'call', lines: [{ t: NPDevI18n.t('modelmap.flow.subflow', 'sub-flow {name}', { name: short(s.flow) }), cls: 'nm' }] };
        const r = sequence(flows[s.flow].steps, sub, depth + 1);
        const start = add(sub, 'start', [{ t: NPDevI18n.t('modelmap.flow.subStart', 'start'), cls: 'xs' }]);
        if (r.entry) link(start, r.entry);
        return { entry: id, exits: [[id]] };
      }
      if (s.type === 'return') { const n = add(container, 'end', [{ t: NPDevI18n.t('modelmap.flow.end', 'end'), cls: 'sm' }]); return { entry: n, exits: [] }; }
      const n = add(container, 'other', [{ t: s.type, cls: 'nm' }, { t: s.name, cls: 'xs' }]);
      return { entry: n, exits: [[n]] };
    }
    const root = [], f = flows[flowName];
    const startLines = [{ t: f.concept ? NPDevI18n.t('modelmap.flow.startOn', 'start: {mode} {concept}', { mode: f.mode || '', concept: short(f.concept) }) : NPDevI18n.t('modelmap.flow.subStart', 'start'), cls: 'nm' }];
    const start = add(root, 'start', startLines);
    const r = sequence(f.steps, root, 0);
    if (r.entry) link(start, r.entry);
    const { g } = toRoot(await elk.layout({ id: 'root', layoutOptions: { ...ELK_BASE, 'elk.direction': 'DOWN', 'elk.edgeRouting': 'ORTHOGONAL',
      'elk.hierarchyHandling': 'INCLUDE_CHILDREN', 'elk.json.edgeCoords': 'ROOT', 'elk.layered.spacing.nodeNodeBetweenLayers': '34',
      'elk.spacing.nodeNode': '34', 'elk.edgeLabels.placement': 'CENTER' }, children: root, edges }));
    let boxes = '', lines = '';
    const draw = (n, ox, oy) => {
      const x = ox + n.x, y = oy + n.y, m = meta[n.id], W = n.width, H = n.height;
      if (m.kind === 'call') {
        boxes += `<g transform="translate(${x},${y})"><rect width="${W}" height="${H}" rx="10" fill="#fafbff" stroke="#7a86b8" stroke-dasharray="5 3"/><text x="12" y="20" class="nm" style="fill:#4c5a9a">⤷ ${esc(m.lines[0].t)}</text></g>`;
        (n.children || []).forEach(ch => draw(ch, x, y));
        return;
      }
      const shape = {
        branch: `<path d="M${W / 2},0 L${W},${H / 2} L${W / 2},${H} L0,${H / 2} z" fill="#fff7e0" stroke="#c9a227" stroke-width="1.4"/>`,
        await: `<rect width="${W}" height="${H}" rx="6" fill="#eef6ff" stroke="#4e79a7" stroke-width="1.6"/><text x="10" y="18" style="font-size:13px">⏳</text>`,
        start: `<rect width="${W}" height="${H}" rx="${H / 2}" fill="#e8f5e9" stroke="#59a14f" stroke-width="1.6"/>`,
        end: `<rect width="${W}" height="${H}" rx="${H / 2}" fill="#f2f2f2" stroke="#333" stroke-width="2"/>`,
        data: `<rect width="${W}" height="${H}" rx="4" fill="#fff" stroke="#888" stroke-width="1.2"/>`,
        other: `<rect width="${W}" height="${H}" rx="4" fill="#fff" stroke="#bbb"/>`,
      }[m.kind];
      const y0 = m.kind === 'branch' ? H / 2 - (m.lines.length - 1) * 7 + 4 : 16 + (H - 12 - m.lines.length * 14) / 2;
      const text = m.lines.map((l, i) => `<text x="${W / 2}" y="${y0 + i * 14}" text-anchor="middle" class="${l.cls}" style="${l.color ? `fill:${l.color};font-weight:700` : ''}">${esc(l.t)}</text>`).join('');
      boxes += `<g transform="translate(${x},${y})">${shape}${text}</g>`;
    };
    g.children.forEach(n => draw(n, 0, 0));
    for (const e of g.edges) {
      lines += `<path d="${rounded(sectionPoints(e))}" fill="none" stroke="#666" stroke-width="1.3" marker-end="url(#mm-arrow)"/>`;
      for (const l of e.labels || []) lines += `<rect x="${l.x - 2}" y="${l.y}" width="${l.width + 4}" height="${l.height}" rx="3" fill="#fff"/><text x="${l.x + 1}" y="${l.y + 11}" class="xs" style="font-weight:700;fill:#8a5a00">${esc(l.text)}</text>`;
    }
    return svgWrap(g.width, g.height, boxes + lines);
  }

  // ------------------------------------------------------------------ pointer interaction
  const toModel = (cx, cy) => { const r = stage.getBoundingClientRect(); return { x: (cx - r.left - view.vp.tx) / view.vp.s, y: (cy - r.top - view.vp.ty) / view.vp.s }; };
  let drag = null;
  stage.addEventListener('mousedown', e => {
    if (e.button !== 0) return;
    const node = e.target.closest('.concept'), head = e.target.closest('.packhead'), at = toModel(e.clientX, e.clientY);
    if (node) {
      const id = node.dataset.id;
      drag = { kind: 'node', id, ids: [id], at, orig: { [id]: { ...view.pos[id] } }, before: snapshot(), cx: e.clientX, cy: e.clientY };
    } else if (head) {
      const ids = visibleIds().filter(i => C[i].pack === head.dataset.pack);
      drag = { kind: 'pack', ids, at, orig: Object.fromEntries(ids.map(i => [i, { ...view.pos[i] }])), before: snapshot(), cx: e.clientX, cy: e.clientY };
    } else {
      drag = { kind: 'pan', cx: e.clientX, cy: e.clientY, tx: view.vp.tx, ty: view.vp.ty };
      stage.classList.add('panning');
    }
  });
  addEventListener('mousemove', e => {
    if (!drag) return;
    if (drag.kind === 'pan') { view.vp.tx = drag.tx + e.clientX - drag.cx; view.vp.ty = drag.ty + e.clientY - drag.cy; applyVp(); return; }
    const now = toModel(e.clientX, e.clientY), dx = now.x - drag.at.x, dy = now.y - drag.at.y;
    drag.ids.forEach(i => { view.pos[i] = { x: Math.round(drag.orig[i].x + dx), y: Math.round(drag.orig[i].y + dy) }; });
    drag.moved = true;
    render();
  });
  addEventListener('mouseup', e => {
    if (!drag) return;
    stage.classList.remove('panning');
    const click = Math.hypot(e.clientX - drag.cx, e.clientY - drag.cy) < 4;
    if (drag.kind === 'node' && click) { selected = drag.id; showPanel(drag.id); render(); }
    else if (drag.kind === 'pan' && click) { selected = null; render(); }
    else if (drag.kind === 'pan') render();
    else if (drag.moved) pushUndo(drag.before);
    drag = null;
  });
  stage.addEventListener('contextmenu', e => {
    const node = e.target.closest('.concept'), head = e.target.closest('.packhead');
    if (!node && !head) return;
    e.preventDefault();
    pushUndo();
    view.hidden.push(node ? node.dataset.id : 'pack:' + head.dataset.pack);
    syncTree(); render();
    toast(NPDevI18n.t('modelmap.toast.hidden', 'Hidden: {name}. Undo, or tick it again in the list, to bring it back.', { name: node ? C[node.dataset.id].label : packName(head.dataset.pack) }));
  });
  stage.addEventListener('wheel', e => {
    e.preventDefault();
    const r = stage.getBoundingClientRect(), mx = e.clientX - r.left, my = e.clientY - r.top, s = view.vp.s;
    const ns = Math.max(0.05, Math.min(4, s * Math.exp(-e.deltaY * 0.0015)));
    view.vp = { s: ns, tx: mx - (mx - view.vp.tx) * ns / s, ty: my - (my - view.vp.ty) * ns / s };
    render();
  }, { passive: false });
  // keyboard: Enter or Space on a focused box selects it and opens its details, like a click (focus goes back to the
  // box after the redraw, which rebuilds every node)
  stage.addEventListener('keydown', e => {
    const node = e.target.closest && e.target.closest('.concept');
    if (!node || (e.key !== 'Enter' && e.key !== ' ')) return;
    e.preventDefault();
    const id = node.dataset.id;
    selected = id; showPanel(id); render();
    const again = [...vp.querySelectorAll('.concept')].find(g => g.dataset.id === id);
    if (again) again.focus();
  });
  addEventListener('keydown', e => { if ((e.ctrlKey || e.metaKey) && e.key === 'z') { e.preventDefault(); undo(); } });

  // ------------------------------------------------------------------ filter controls
  $('q').addEventListener('input', () => { view.q = $('q').value; render(); });
  document.querySelectorAll('input[name=mode]').forEach(r => r.addEventListener('change', () => { view.mode = r.value; render(); }));
  $('nb').addEventListener('change', () => { view.nb = $('nb').checked; render(); });

  // ------------------------------------------------------------------ view files
  // In an app the arrangement follows the app (its namespace) across model changes. A standalone page is a snapshot of one
  // model, and pages of different models can share a namespace and a browser store (pack-workshop consumers, pages opened
  // from disk or from one site), so there the model's digest is part of the key: one page never restores another's.
  function storeKey() {
    return 'npdev.modelMap.view:' + (G.namespace || '') + (standalone ? '@' + (G.digest || '') : '') + ':' + (focusOn ? focus : '*')
      + (BAKED ? ':shared:' + (BAKED.savedAt || '') : ''); // eslint-disable-line no-undef
  }
  function viewFile(name) {
    const out = { schema: VIEW_SCHEMA, diagram: focusOn ? focus : (G.namespace || ''), modelDigest: G.digest, savedAt: new Date().toISOString(),
      concepts: IDS, positions: view.pos, hidden: view.hidden, filter: { q: view.q, mode: view.mode, neighbours: view.nb }, viewport: view.vp };
    if (name) out.name = name;
    return out;
  }
  function applyFile(o, origin) {
    if (!o || o.schema !== VIEW_SCHEMA) { toast(NPDevI18n.t('modelmap.toast.notAView', 'This is not an NPDev diagram view file.')); return false; }
    const known = new Set(IDS), pos = {};
    Object.entries(o.positions || {}).forEach(([k, v]) => { if (known.has(k) && v && typeof v.x === 'number' && typeof v.y === 'number') pos[k] = { x: v.x, y: v.y }; });
    const savedIds = Array.isArray(o.concepts) ? o.concepts : Object.keys(o.positions || {});
    const gone = savedIds.filter(k => !known.has(k)).length, fresh = IDS.filter(i => !savedIds.includes(i));
    view.pos = { ...view.pos, ...pos };
    fresh.forEach(i => { delete view.pos[i]; });
    view.hidden = (o.hidden || []).filter(k => (k.startsWith('pack:') ? PACK[k.slice(5)] !== undefined : known.has(k)));
    const f = o.filter || {};
    view.q = f.q || ''; view.mode = f.mode === 'only' ? 'only' : 'dim'; view.nb = !!f.neighbours;
    $('q').value = view.q; $('nb').checked = view.nb; document.querySelector(`input[name=mode][value=${view.mode}]`).checked = true;
    if (o.viewport && o.viewport.s > 0) view.vp = { s: o.viewport.s, tx: o.viewport.tx, ty: o.viewport.ty };
    syncTree(); render();
    const notes = [];
    if (o.modelDigest !== G.digest) notes.push(NPDevI18n.t('modelmap.toast.modelChanged', 'the model changed since this view was saved'));
    if (fresh.length) notes.push(NPDevI18n.t('modelmap.toast.newConcepts', '{count} new concept(s) placed under the drawing', { count: fresh.length }));
    if (gone) notes.push(NPDevI18n.t('modelmap.toast.goneConcepts', '{count} concept(s) no longer exist', { count: gone }));
    toast(notes.length ? origin + ' — ' + notes.join('; ') : origin);
    return true;
  }
  function download(name, text, type) {
    const a = document.createElement('a');
    a.href = URL.createObjectURL(new Blob([text], { type }));
    a.download = name;
    document.body.appendChild(a); a.click(); a.remove();
  }
  const fileStem = () => ((focusOn ? focus : G.namespace) || 'model').replace(/[^A-Za-z0-9._-]+/g, '-');
  $('bSave').onclick = () => { download(fileStem() + '.view.json', JSON.stringify(viewFile(), null, 1), 'application/json'); toast(NPDevI18n.t('modelmap.toast.savedFile', 'View saved as a file.')); };
  $('fLoad').onchange = async e => {
    const file = e.target.files[0];
    if (!file) return;
    try { pushUndo(); applyFile(JSON.parse(await file.text()), NPDevI18n.t('modelmap.toast.loadedFile', 'View loaded from {file}', { file: file.name })); }
    catch (err) { toast(NPDevI18n.t('modelmap.toast.badFile', 'That file could not be read: {reason}', { reason: err.message })); }
    e.target.value = '';
  };
  $('bSvg').onclick = () => {
    const b = bounds();
    download(fileStem() + '.svg', `<svg xmlns="http://www.w3.org/2000/svg" viewBox="${b.x} ${b.y} ${b.w} ${b.h}" width="${b.w}" height="${b.h}">${SVG_STYLE}${DEFS}<rect x="${b.x}" y="${b.y}" width="${b.w}" height="${b.h}" fill="#fff"/>${vp.innerHTML}</svg>`, 'image/svg+xml');
  };

  // ------------------------------------------------------------------ share as a standalone page
  // Same transformation as NPDevCli/npdev_model_map.py bake(): inline every /npdev-model-map/ script, fill the three markers.
  function fillMarkers(html, values) {
    let out = html;
    for (const [name, marker] of MARKERS) {
      const json = JSON.stringify(values[name] === undefined ? null : values[name]).replace(/</g, '\\u003c');
      const re = new RegExp('^const ' + name + ' = .*; \\/\\/' + marker + '$', 'm');
      out = out.replace(re, () => 'const ' + name + ' = ' + json + '; //' + marker);
    }
    return out;
  }
  const PACKED_LOADER = 'packed-loader.js', PACKED_ID = 'mmPacked', PACKED_FORMAT = 'deflate-raw+base64';
  const UNPACKED_SCRIPTS = ['npdev-i18n.js', 'strings.js']; // the loader needs the text lookup for its own message
  async function packScripts(scripts) { // JSON [{name, text}] -> UTF-8 -> deflate-raw -> base64, what packed-loader.js reads
    const stream = new Blob([JSON.stringify(scripts)]).stream().pipeThrough(new CompressionStream('deflate-raw'));
    const bytes = new Uint8Array(await new Response(stream).arrayBuffer());
    let binary = '';
    for (let i = 0; i < bytes.length; i += 0x8000) binary += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
    return btoa(binary);
  }
  async function standaloneHtml() {
    const clone = document.documentElement.cloneNode(true);
    clone.querySelector('#vp').innerHTML = '';
    clone.querySelectorAll('#svg > style, #svg > defs').forEach(n => n.remove());
    // #moreViews: the extra views add their buttons again when the shared page starts; [data-mm-transient]: what a view
    // added to the page for this visit only
    ['#tree', '#qinfo', '#hud', '#toast', '#fatal', '#ovBody', '#ovTitle', '#moreViews'].forEach(sel => { const n = clone.querySelector(sel); if (n) n.innerHTML = ''; });
    clone.querySelectorAll('[data-mm-transient]').forEach(n => n.remove());
    clone.querySelector('#overlay').classList.remove('open');
    clone.querySelector('#viewsBox').hidden = true;
    // every script the page loads from its own site: /npdev-model-map/ in an app, a relative folder on a published copy.
    // Packed (twin-pair rule model-map-packed-payload, the twin of npdev_model_map.py inline_scripts): all but UNPACKED go into
    // ONE deflate-raw + base64 payload at the place of the first of them, followed by packed-loader.js; a browser without
    // CompressionStream, or a copy of the page without the loader, gets plain inline scripts as before. A page that is already
    // packed has no script[src] left (the loader's scripts are data-mm-transient and were stripped), so its payload stays as it is.
    const found = [];
    for (const tag of [...clone.querySelectorAll('script[src]')]) {
      const src = new URL(tag.getAttribute('src'), location.href);
      if (location.origin === 'null' || src.origin !== location.origin) continue;
      const res = await fetch(src.href, { credentials: 'same-origin' });
      if (!res.ok) throw new Error(src.pathname + ' ' + res.status);
      found.push({ tag, src, name: src.pathname.split('/').pop(), text: await res.text() });
    }
    const mapScript = found.find(f => f.name === 'model-map.js');
    let loader = null;
    if (mapScript && typeof CompressionStream === 'function') {
      const lres = await fetch(new URL(PACKED_LOADER, mapScript.src).href, { credentials: 'same-origin' }).catch(() => null);
      if (lres && lres.ok) loader = await lres.text();
    }
    const inlineScript = text => { const s = document.createElement('script'); s.textContent = text.replace(/<\/script/gi, '<\\/script'); return s; };
    const packable = loader === null ? [] : found.filter(f => !UNPACKED_SCRIPTS.includes(f.name));
    if (packable.length) {
      const holder = document.createElement('script');
      holder.type = 'text/plain'; holder.id = PACKED_ID; holder.setAttribute('data-format', PACKED_FORMAT);
      holder.textContent = await packScripts(packable.map(f => ({ name: f.name, text: f.text })));
      packable[0].tag.before(holder, inlineScript(loader));
    }
    for (const f of found) f.tag.replaceWith(...(packable.includes(f) ? [] : [inlineScript(f.text)]));
    return fillMarkers('<!doctype html>\n' + clone.outerHTML, { EMBEDDED_GRAPH: G, BAKED: viewFile(), FOCUS_PACK: focusOn ? focus : null,
      COMPARE_GRAPH: window.NPDevModelMap.compareGraph || null });
  }
  $('bShare').onclick = async () => {
    try {
      download(fileStem() + '.diagram.html', await standaloneHtml(), 'text/html');
      toast(NPDevI18n.t('modelmap.toast.shared', 'Page saved. Keep it on a drive or send it: it opens in any browser.'));
    } catch (err) {
      toast(NPDevI18n.t('modelmap.toast.shareFailed', 'The page could not be built: {reason}', { reason: err.message }));
    }
  };

  // ------------------------------------------------------------------ views stored in the app (app mode only)
  let viewList = [];
  async function refreshViews() {
    try { viewList = await api('GET', API + '/views'); } catch (e) { viewList = []; }
    const sel = $('views');
    sel.innerHTML = viewList.map((v, i) => `<option value="${i}">${esc(v.name || v.id)} — ${esc(v.source === 'app'
      ? NPDevI18n.t('modelmap.views.fromApp', 'from the app definition')
      : NPDevI18n.t('modelmap.views.savedHere', 'saved here'))}</option>`).join('');
  }
  async function openView(v) {
    const doc = await api('GET', `${API}/views/${encodeURIComponent(v.source)}/${encodeURIComponent(v.id)}`);
    pushUndo();
    applyFile(doc, NPDevI18n.t('modelmap.toast.openedView', 'View opened: {name}', { name: v.name || v.id }));
  }
  $('bOpenView').onclick = async () => {
    const v = viewList[$('views').value];
    if (!v) return;
    try { await openView(v); } catch (e) { toast(NPDevI18n.t('modelmap.toast.viewFailed', 'The view could not be opened ({status}).', { status: e.status || e.message })); }
  };
  $('bSaveView').onclick = async () => {
    const name = window.prompt(NPDevI18n.t('modelmap.views.namePrompt', 'Name of this view'), '');
    if (!name) return;
    const id = name.toLowerCase().normalize('NFD').replace(/[̀-ͯ]/g, '').replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '').slice(0, 64) || 'view';
    try {
      await api('PUT', `${API}/views/saved/${encodeURIComponent(id)}`, viewFile(name));
      await refreshViews();
      toast(NPDevI18n.t('modelmap.toast.savedInApp', 'View saved in the app: {name}', { name }));
    } catch (e) { toast(NPDevI18n.t('modelmap.toast.saveFailed', 'The view could not be saved ({status}).', { status: e.status || e.message })); }
  };
  $('bDeleteView').onclick = async () => {
    const v = viewList[$('views').value];
    if (!v) return;
    if (v.source !== 'saved') { toast(NPDevI18n.t('modelmap.toast.cannotDeleteShipped', 'A view from the app definition cannot be deleted here.')); return; }
    if (!window.confirm(NPDevI18n.t('modelmap.views.confirmDelete', 'Delete the view {name}?', { name: v.name || v.id }))) return;
    try { await api('DELETE', `${API}/views/saved/${encodeURIComponent(v.id)}`); await refreshViews(); }
    catch (e) { toast(NPDevI18n.t('modelmap.toast.deleteFailed', 'The view could not be deleted ({status}).', { status: e.status || e.message })); }
  };

  // ------------------------------------------------------------------ toolbar
  $('bLayout').onclick = () => { routes = {}; autoLayout(); };
  $('bFit').onclick = fit;
  $('bUndo').onclick = undo;
  $('bAll').onclick = () => { pushUndo(); view.hidden = []; syncTree(); render(); };
  $('bNone').onclick = () => { pushUndo(); view.hidden = Object.keys(PACK).map(p => 'pack:' + p); syncTree(); render(); };
  $('bDeps').onclick = () => {
    pushUndo();
    const deps = Object.values(PACK).filter(p => p.dep).map(p => 'pack:' + p.id);
    const allHidden = deps.every(d => view.hidden.includes(d));
    view.hidden = view.hidden.filter(k => !deps.includes(k));
    if (!allHidden) view.hidden.push(...deps);
    syncTree(); render();
  };
  $('bReset').onclick = () => {
    view.hidden = [...defaultHidden]; view.q = ''; $('q').value = ''; view.mode = 'dim';
    document.querySelector('input[name=mode][value=dim]').checked = true;
    syncTree(); autoLayout();
  };
  $('focus').onchange = async () => {
    const v = $('focus').value;
    setFocus(v === '*' ? '' : v, v !== '*');
    updateTitle();
    buildTree();
    view = { pos: {}, hidden: [...defaultHidden], q: '', mode: 'dim', nb: false, vp: view.vp };
    $('q').value = '';
    syncTree();
    await autoLayout(false);
  };
  addEventListener('resize', applyVp);

  // ------------------------------------------------------------------ start
  async function start() {
    NPDevI18n.apply(document);
    let graph = EMBEDDED_GRAPH; // eslint-disable-line no-undef
    if (!graph && graphSource) {
      try { graph = await graphSource(); } catch (e) {
        fatal(NPDevI18n.t('modelmap.fatal.other', 'The model map could not be loaded: {reason}', { reason: e && e.message ? e.message : String(e) }));
        return;
      }
    } else if (!graph) {
      try { graph = await api('GET', API + '/graph'); } catch (e) {
        if (e.status === 401) fatal(NPDevI18n.t('modelmap.fatal.signIn', 'Sign in as an administrator, then open this page again.'));
        else if (e.status === 403) fatal(NPDevI18n.t('modelmap.fatal.forbidden', 'Only an administrator can see the model map.'));
        else if (e.status === 404) fatal(NPDevI18n.t('modelmap.fatal.missing', 'This app was generated without a model map. Generate it again with a current NPDev.'));
        else fatal(NPDevI18n.t('modelmap.fatal.other', 'The model map could not be loaded: {reason}', { reason: e.message }));
        return;
      }
    }
    if (!graph || graph.schema !== 'npdev-model-graph.v1') { fatal(NPDevI18n.t('modelmap.fatal.badGraph', 'The model map data is not in a format this page knows.')); return; }
    prepare(graph);
    const urlPack = new URLSearchParams(location.search).get('pack');
    const wanted = FOCUS_PACK !== null ? FOCUS_PACK : urlPack; // eslint-disable-line no-undef
    const on = wanted !== null && wanted !== undefined && PACK[wanted] !== undefined;
    setFocus(on ? wanted : '', on);
    $('focus').innerHTML = `<option value="*">${esc(NPDevI18n.t('modelmap.toolbar.noFocus', 'Whole app'))}</option>`
      + Object.keys(PACK).map(p => `<option value="${esc(p)}"${on && p === wanted ? ' selected' : ''}>${esc(packName(p))}</option>`).join('');
    updateTitle();
    let restored = null; // read BEFORE the first render: render() autosaves once ready
    try { restored = JSON.parse(storageGet(storeKey()) || 'null'); } catch (e) { restored = null; }
    view.hidden = [...defaultHidden];
    buildTree(); syncTree();
    await autoLayout(false);
    if (restored) applyFile(restored, NPDevI18n.t('modelmap.toast.restored', 'Your last arrangement was restored'));
    else if (BAKED) applyFile(BAKED, NPDevI18n.t('modelmap.toast.sharedView', 'Shared view of {date}', { date: sharedViewDate(BAKED.savedAt) })); // eslint-disable-line no-undef
    if (!standalone) {
      $('viewsBox').hidden = false;
      await refreshViews();
      const shippedDefault = viewList.find(v => v.source === 'app' && v.id === 'default');
      if (!restored && shippedDefault) { try { await openView(shippedDefault); } catch (e) { /* the drawing above stays */ } }
    }
    ready = true;
    render();
    document.querySelectorAll('#moreViews button').forEach(b => { b.disabled = false; });
    readyHooks.splice(0).forEach(fn => fn());
  }
  function updateTitle() {
    $('title').textContent = focusOn
      ? NPDevI18n.t('modelmap.page.titlePack', 'Model map — pack {pack}', { pack: packName(focus) })
      : NPDevI18n.t('modelmap.page.titleApp', 'Model map — {app}', { app: G.namespace || '' });
    document.title = $('title').textContent;
  }

  // ------------------------------------------------------------------ extra views (access-matrix.js, event-map.js, version-diff.js)
  // Each extra view is its own script, loaded after this one (and inlined like it in a standalone page). It reads the
  // prepared model and drives the map only through this object, so this file does not know which views exist.
  // Rules for a view: draw in the overlay (openOverlay) or in #moreViews; anything added elsewhere carries the attribute
  // data-mm-transient (Share as page strips it); every visible text goes through NPDevI18n.t('modelmap.<area>.<name>').
  const readyHooks = [];
  const closeOverlay = () => $('overlay').classList.remove('open');
  window.NPDevModelMap = {
    get graph() { return G; },                        // the npdev-model-graph.v1 document (null until ready)
    get concepts() { return C; },                     // name -> prepared concept: {raw, pack, label, refs, read, write, del, flows, in, w, h}
    get ids() { return IDS; },                        // concept names in model order
    get packs() { return PACK; },                     // pack id -> {id, version, color, dep, count}
    get focusPack() { return focusOn ? focus : null; },
    get standalone() { return standalone; },
    get filter() { return { q: view.q, mode: view.mode, neighbours: view.nb }; },
    compareGraph: null,                               // the other model while version-diff.js compares; Share as page keeps it
    decor,                                            // concept name -> {color, badge, title, dash}; call render() after a change
    visibleIds, matchSet, neighbours,
    esc, short, packOf, packName, txt, tw, tint, shade, parseAccess, rolesIn, toast, download, fileStem,
    elk, ELK_BASE, PALETTE, toRoot, rounded, sectionPoints, svgWrap, SVG_STYLE, DEFS,
    render: () => render(),
    openOverlay, closeOverlay,
    openLifecycle: id => openOverlay(NPDevI18n.t('modelmap.overlay.lifecycleTitle', 'Lifecycle of {name}', { name: C[id].label }), () => lifecycleSvg(id)),
    openProcess: name => openOverlay(NPDevI18n.t('modelmap.overlay.flowTitle', 'Process {name}', { name: short(name) }), () => processSvg(name)),
    // Show one concept on the map: unhide it, keep it visible under the filter, select it and centre the view on it.
    select(id) {
      if (!C[id]) return false;
      closeOverlay();
      const h = hiddenSet();
      if (h.has(id)) { pushUndo(); view.hidden = view.hidden.filter(k => k !== id && k !== 'pack:' + C[id].pack); syncTree(); }
      if (view.mode === 'only' && !visibleIds().includes(id)) { view.mode = 'dim'; document.querySelector('input[name=mode][value=dim]').checked = true; }
      placeMissing(visibleIds());
      const r = stage.getBoundingClientRect(), q = view.pos[id];
      if (q) { view.vp.tx = r.width / 2 - (q.x + C[id].w / 2) * view.vp.s; view.vp.ty = r.height / 2 - (q.y + C[id].h / 2) * view.vp.s; }
      selected = id; showPanel(id); render();
      return true;
    },
    // Put a query in the Highlight box (same words as typed there); mode 'only' lays the matches out again.
    setFilter(q, mode) {
      closeOverlay();
      view.q = q || ''; $('q').value = view.q;
      if (mode) { view.mode = mode === 'only' ? 'only' : 'dim'; document.querySelector(`input[name=mode][value=${view.mode}]`).checked = true; }
      if (view.mode === 'only') autoLayout(); else render();
    },
    // A toolbar button for a view, enabled once the model is loaded. spec: {id, label, title?, open()}; label/title already translated.
    addView(spec) {
      const b = document.createElement('button');
      b.id = 'bView-' + spec.id; b.textContent = spec.label; b.disabled = !ready;
      if (spec.title) b.title = spec.title;
      b.onclick = () => spec.open();
      $('moreViews').appendChild(b);
      return b;
    },
    onReady(fn) { if (ready) fn(); else readyHooks.push(fn); },
    // A button on every concept's details panel. spec: {id, label, run(conceptId)}; label already translated.
    addPanelAction(spec) { panelActions.push(spec); if (selected && C[selected]) showPanel(selected); },
    // GET/PUT/DELETE against the app (app mode only: a shared standalone page has no server; check `standalone` first).
    api,
  };
  start();
})();
