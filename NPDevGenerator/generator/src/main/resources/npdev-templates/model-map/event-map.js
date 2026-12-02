/* NPDev model map, extra view: event choreography (who emits each event, who reacts to it). Emitted by ModelMapEmitter to
 * static/npdev-model-map/event-map.js; uses window.NPDevModelMap (model-map.js). Static (no Mustache tags).
 *
 * Reads only the graph (npdev-model-graph.v1): an event is matched by its exact name everywhere (the graph keeps the compiled
 * names, pack::Name for an event of a pack). Emitters: lifecycle transitions (concepts[].lifecycle.transitions[].event), process
 * steps that emit (steps[].event, also the scheduled ones), inbound doors (inbound[].event). Reactors: processes started by an
 * event (flows[].trigger.event) and processes waiting for one (steps[].awaitEvent). A door can also start a process
 * (flows[].trigger.webhook = inbound[].source). A graph written before trigger and inbound existed lacks both keys: read as empty.
 * Drawn with ELK layered, left to right: emitter -> event -> reactor. Works in the app and in a shared page (no server call).
 * Every visible text goes through NPDevI18n.t (scripts/quality/check-ui-i18n.py).
 */
(function () {
  'use strict';
  const M = window.NPDevModelMap;
  if (!M) return;
  const { esc, short, packName, tw, tint, shade } = M;

  const MAX_EVENTS = 60;        // more events than this in the scope: show the summary and ask to narrow
  const NEUTRAL = '#8a8f98';
  const RED = '#c0392b', AMBER = '#9a6700', GREY = '#777777';
  const STEP_KEYS = ['then', 'else', 'loop', 'onFailure', 'onTimeout'];
  const state = { all: false, connected: false, name: '', pack: null, force: false }; // kept while the page is open
  let drawSeq = 0, nameTimer = null;

  // ------------------------------------------------------------------ what the graph says
  function analyse(G) {
    const events = new Map(), nodes = new Map(), emits = new Map(), reacts = new Map(), starts = [];
    const ev = name => {
      if (!events.has(name)) events.set(name, { name, pack: M.packOf(name), concept: null, declared: false, emitters: [], reactors: [] });
      return events.get(name);
    };
    const addNode = n => { if (!nodes.has(n.id)) nodes.set(n.id, n); return nodes.get(n.id); };
    const emit = (node, name, after) => {
      const key = node.id + '>' + name;
      if (emits.has(key)) return;
      emits.set(key, { from: node.id, event: name, after: after || null });
      ev(name).emitters.push(node.id);
    };
    const react = (node, name, mode) => {
      const key = node.id + '>' + name + '>' + mode;
      if (reacts.has(key)) return;
      reacts.set(key, { node: node.id, event: name, mode });
      ev(name).reactors.push(node.id);
    };
    const stateLabel = (lifecycle, v) => { const s = (lifecycle.states || []).find(x => x.value === v); return s ? M.txt(s, v) : v; };

    (G.events || []).forEach(e => { const x = ev(e.name); x.declared = true; x.concept = e.concept || null; });

    (G.concepts || []).forEach(c => {
      const L = c.lifecycle;
      if (!L) return;
      const label = (M.concepts[c.name] || {}).label || c.label;
      (L.transitions || []).forEach((t, i) => {
        if (!t.event) return;
        emit(addNode({ id: 't:' + c.name + '#' + i, kind: 'transition', concept: c.name, pack: c.pack,
          title: label + ': ' + stateLabel(L, t.from) + ' → ' + stateLabel(L, t.to) }), t.event);
      });
    });

    (G.inbound || []).forEach(d => {
      const node = addNode({ id: 'd:' + d.source, kind: 'door', source: d.source, pack: '' });
      if (d.event) emit(node, d.event);
    });

    (G.flows || []).forEach(f => {
      let node = null;
      const me = () => node || (node = addNode({ id: 'f:' + f.name, kind: 'flow', name: f.name, pack: f.pack, concept: f.concept,
        condition: f.trigger && f.trigger.condition ? f.trigger.condition : null, effects: effectsOf(f.steps) }));
      const tr = f.trigger;
      if (tr && tr.kind === 'event' && tr.event) react(me(), tr.event, 'start');
      if (tr && tr.kind === 'webhook' && tr.webhook) starts.push({ door: 'd:' + tr.webhook, source: tr.webhook, flow: me().id });
      (function walk(steps) {
        (steps || []).forEach(s => {
          if (s.event) emit(me(), s.event, s.type === 'scheduleEvent' && s.delaySeconds > 0 ? s.delaySeconds : null);
          if (s.awaitEvent) react(me(), s.awaitEvent, 'wait');
          STEP_KEYS.forEach(k => walk(s[k]));
        });
      })(f.steps);
    });
    return { events, nodes, emits: [...emits.values()], reacts: [...reacts.values()], starts, hasWiring: Array.isArray(G.inbound) };
  }

  // what a process does to data, from its steps: [{verb, concept}], each once
  function effectsOf(steps) {
    const verbs = { createConcept: 'create', updateConcept: 'update', deleteConcept: 'delete' }, seen = new Set(), out = [];
    (function walk(list) {
      (list || []).forEach(s => {
        if (verbs[s.type] && s.scope && !seen.has(s.type + s.scope)) { seen.add(s.type + s.scope); out.push({ verb: verbs[s.type], concept: s.scope }); }
        STEP_KEYS.forEach(k => walk(s[k]));
      });
    })(steps);
    return out;
  }

  // ------------------------------------------------------------------ scope: the events the map is about right now
  // which nodes of the analysis touch what the map shows now: a transition of a visible concept, a process that touches one
  function reach(A) {
    const vis = new Set(M.visibleIds()), touched = new Set();
    vis.forEach(id => { const c = M.concepts[id]; if (c) c.flows.forEach(f => touched.add(f)); });
    const nodeIn = id => {
      const n = A.nodes.get(id);
      if (!n) return false;
      return n.kind === 'transition' ? vis.has(n.concept) : n.kind === 'flow' ? touched.has(n.name) || (!!n.concept && vis.has(n.concept)) : false;
    };
    return { vis, nodeIn };
  }
  function inScope(A) {
    const { vis, nodeIn } = reach(A);
    const q = state.name.trim().toLowerCase();
    return [...A.events.values()].filter(e => {
      if (!state.all && !((e.concept && vis.has(e.concept)) || e.emitters.some(nodeIn) || e.reactors.some(nodeIn))) return false;
      if (q && !e.name.toLowerCase().includes(q)) return false;
      return !state.pack || e.pack === state.pack.id;
    }).sort((a, b) => (a.pack < b.pack ? -1 : a.pack > b.pack ? 1 : a.name < b.name ? -1 : a.name > b.name ? 1 : 0));
  }
  // an inbound door that starts a process by itself (no event in between) is drawn when the process is in scope;
  // a name or pack filter, or the reacted-to checkbox, is about events, so it hides these
  function doorStarts(A) {
    if (state.name.trim() || state.pack || state.connected) return [];
    const { nodeIn } = reach(A);
    return A.starts.filter(x => state.all || nodeIn(x.flow));
  }
  const flagOf = e => (e.reactors.length && !e.emitters.length ? 'noEmitter' : e.emitters.length && !e.reactors.length ? 'noReaction'
    : !e.emitters.length && !e.reactors.length ? 'unused' : null);
  const colorOf = pack => { const p = M.packs[pack]; return p ? (p.dep ? '#999999' : p.color) : NEUTRAL; };

  // ------------------------------------------------------------------ the diagram
  const cut = (s, n) => (s.length > n ? s.slice(0, n - 1) + '…' : s);
  function delayText(sec) {
    if (sec < 120) return NPDevI18n.t('modelmap.events.afterSeconds', 'after {n} s', { n: Math.round(sec) });
    if (sec < 7200) return NPDevI18n.t('modelmap.events.afterMinutes', 'after {n} min', { n: Math.round(sec / 60) });
    if (sec < 172800) return NPDevI18n.t('modelmap.events.afterHours', 'after {n} h', { n: Math.round(sec / 3600) });
    return NPDevI18n.t('modelmap.events.afterDays', 'after {n} days', { n: Math.round(sec / 86400) });
  }
  function nodeLines(n) {
    if (n.kind === 'transition') return [{ t: n.title, cls: 'nm' }, { t: NPDevI18n.t('modelmap.events.kindTransition', 'lifecycle transition'), cls: 'xs' }];
    if (n.kind === 'door') return [{ t: NPDevI18n.t('modelmap.events.external', 'external: {source}', { source: n.source }), cls: 'nm' },
      { t: NPDevI18n.t('modelmap.events.kindDoor', 'inbound request'), cls: 'xs' }];
    const lines = [{ t: short(n.name), cls: 'nm' }, { t: NPDevI18n.t('modelmap.events.kindProcess', 'process'), cls: 'xs' }];
    if (n.condition) lines.push({ t: NPDevI18n.t('modelmap.events.when', 'when {condition}', { condition: cut(n.condition, 46) }), cls: 'xs' });
    const verb = { create: id => NPDevI18n.t('modelmap.events.effectCreate', 'creates {concept}', { concept: id }),
      update: id => NPDevI18n.t('modelmap.events.effectUpdate', 'updates {concept}', { concept: id }),
      delete: id => NPDevI18n.t('modelmap.events.effectDelete', 'deletes {concept}', { concept: id }) };
    n.effects.slice(0, 2).forEach(x => lines.push({ t: verb[x.verb](short(x.concept)), cls: 'xs' }));
    if (n.effects.length > 2) lines.push({ t: NPDevI18n.t('modelmap.events.effectMore', '+{count} more', { count: n.effects.length - 2 }), cls: 'xs' });
    return lines;
  }
  const badgeText = flag => (flag === 'noEmitter' ? NPDevI18n.t('modelmap.events.badgeNoEmitter', 'nobody emits it')
    : flag === 'noReaction' ? NPDevI18n.t('modelmap.events.badgeNoReaction', 'nobody reacts')
      : NPDevI18n.t('modelmap.events.badgeUnused', 'unused'));
  const flagColor = flag => (flag === 'noEmitter' ? RED : flag === 'noReaction' ? AMBER : GREY);

  async function diagram(A, shown, direct) {
    const S = new Set(shown.map(e => e.name)), used = new Set(), links = [];
    A.emits.forEach(l => { if (S.has(l.event)) { links.push({ from: l.from, to: 'e:' + l.event, kind: 'emit', after: l.after }); used.add(l.from); } });
    A.reacts.forEach(r => { if (S.has(r.event)) { links.push({ from: 'e:' + r.event, to: r.node, kind: r.mode }); used.add(r.node); } });
    A.starts.forEach(s => {
      if (!used.has(s.flow) && !direct.includes(s)) return;
      used.add(s.flow);
      if (!A.nodes.has(s.door)) A.nodes.set(s.door, { id: s.door, kind: 'door', source: s.source, pack: '' });
      links.push({ from: s.door, to: s.flow, kind: 'door' }); used.add(s.door);
    });

    const meta = {}, children = [];
    shown.forEach(e => {
      const flag = flagOf(e), sub = flag ? badgeText(flag) : (e.pack ? packName(e.pack) : '');
      const lines = [{ t: short(e.name), cls: 'nm' }, ...(sub ? [{ t: sub, cls: 'xs', flag }] : [])];
      const h = lines.length > 1 ? 40 : 30;
      meta['e:' + e.name] = { kind: 'event', e, lines, flag };
      children.push({ id: 'e:' + e.name, width: Math.max(...lines.map(l => tw(l.t, l.cls === 'nm' ? 12 : 10.5, l.cls === 'nm'))) + 36, height: h });
    });
    [...used].forEach(id => {
      const n = A.nodes.get(id), lines = nodeLines(n);
      meta[id] = { kind: n.kind, n, lines };
      children.push({ id, width: Math.max(...lines.map(l => tw(l.t, l.cls === 'nm' ? 12 : 10.5, l.cls === 'nm'))) + 26, height: 14 + lines.length * 14 });
    });
    const edges = links.map((l, i) => ({ id: 'x' + i, sources: [l.from], targets: [l.to],
      ...(l.after ? { labels: [{ id: 'xl' + i, text: delayText(l.after), width: tw(delayText(l.after), 10.5) + 6, height: 14 }] } : {}) }));

    const { g } = M.toRoot(await M.elk.layout({ id: 'root', layoutOptions: { ...M.ELK_BASE, 'elk.direction': 'RIGHT', 'elk.edgeRouting': 'ORTHOGONAL',
      'elk.layered.spacing.nodeNodeBetweenLayers': '70', 'elk.spacing.nodeNode': '16', 'elk.spacing.edgeNode': '12', 'elk.spacing.edgeEdge': '8',
      'elk.edgeLabels.placement': 'CENTER', 'elk.spacing.componentComponent': '24' }, children, edges }));

    let lineSvg = '', nodeSvg = '';
    g.edges.forEach(e => {
      const l = links[Number(e.id.slice(1))];
      const colr = l.kind === 'wait' ? '#2f5f9e' : '#666';
      lineSvg += `<path data-ev-from="${esc(l.from)}" data-ev-to="${esc(l.to)}" data-ev-kind="${l.kind}" d="${M.rounded(M.sectionPoints(e), 8)}" fill="none" stroke="${colr}" stroke-width="1.4"${l.kind === 'wait' ? ' stroke-dasharray="6 4"' : ''} marker-end="url(#mm-arrow)"/>`;
      (e.labels || []).forEach(lb => {
        lineSvg += `<rect x="${lb.x - 2}" y="${lb.y}" width="${lb.width + 4}" height="${lb.height}" rx="3" fill="#fff"/><text x="${lb.x + 1}" y="${lb.y + 11}" class="xs" style="font-weight:700;fill:#8a5a00">${esc(lb.text)}</text>`;
      });
    });
    g.children.forEach(n => {
      const m = meta[n.id], W = n.width, H = n.height;
      let shape, attrs, title;
      if (m.kind === 'event') {
        const col = colorOf(m.e.pack), fc = m.flag ? flagColor(m.flag) : col;
        shape = `<rect width="${W}" height="${H}" rx="${H / 2}" fill="${tint(col, 0.3)}" stroke="${fc}" stroke-width="${m.flag ? 2.2 : 1.6}"${m.flag ? ' stroke-dasharray="5 3"' : ''}/>`;
        attrs = `class="ev-event" data-ev-name="${esc(m.e.name)}" data-flag="${m.flag || ''}" style="cursor:pointer"`;
        title = NPDevI18n.t('modelmap.events.eventTitle', '{event}: {emitters} emitter(s), {reactors} reactor(s)',
          { event: m.e.name, emitters: m.e.emitters.length, reactors: m.e.reactors.length });
      } else if (m.kind === 'flow') {
        const col = colorOf(m.n.pack);
        shape = `<rect width="${W}" height="${H}" rx="8" fill="${tint(col, 0.14)}" stroke="${col}" stroke-width="1.6"/>`;
        attrs = `class="ev-flow" data-ev-flow="${esc(m.n.name)}" style="cursor:pointer"`;
        title = m.n.name;
      } else if (m.kind === 'transition') {
        const col = colorOf(m.n.pack);
        shape = `<rect width="${W}" height="${H}" rx="3" fill="#fff" stroke="${col}" stroke-width="1.4"/><rect width="6" height="${H}" rx="2" fill="${col}"/>`;
        attrs = `class="ev-trans" data-ev-concept="${esc(m.n.concept)}" style="cursor:pointer"`;
        title = m.n.concept;
      } else {
        shape = `<rect width="${W}" height="${H}" rx="3" fill="#f4f4f4" stroke="#555" stroke-width="1.3" stroke-dasharray="2 2"/>`;
        attrs = 'class="ev-door"';
        title = m.n.source;
      }
      const text = m.lines.map((l, i) => {
        const color = l.flag ? flagColor(l.flag) : (m.kind === 'event' && i === 1 ? shade(colorOf(m.e.pack)) : '');
        const y = m.kind === 'event' ? (m.lines.length > 1 ? 18 + i * 14 : 19) : 17 + i * 14;
        return `<text x="${W / 2 + (m.kind === 'transition' ? 3 : 0)}" y="${y}" text-anchor="middle" class="${l.cls}"`
          + `${color ? ` style="fill:${color};font-weight:${l.flag ? 700 : 400}"` : ''}>${esc(l.t)}</text>`;
      }).join('');
      nodeSvg += `<g transform="translate(${n.x},${n.y})" data-ev-id="${esc(n.id)}" ${attrs}><title>${esc(title)}</title>${shape}${text}</g>`;
    });
    return { svg: M.svgWrap(g.width, g.height, lineSvg + nodeSvg),
      emitters: new Set(links.filter(l => l.kind === 'emit' || l.kind === 'door').map(l => l.from)).size,
      reactors: new Set(links.filter(l => l.kind === 'start' || l.kind === 'wait' || l.kind === 'door').map(l => l.to)).size };
  }

  // ------------------------------------------------------------------ the overlay
  const chips = (names, kind) => names.slice(0, 12).map(n => `<button class="chip" data-ev-name="${esc(n)}" data-flag="${kind}">${esc(short(n))}</button>`).join('')
    + (names.length > 12 ? ` <i>${esc(NPDevI18n.t('modelmap.events.more', 'and {count} more', { count: names.length - 12 }))}</i>` : '');

  async function compose() {
    const G = M.graph, A = analyse(G), base = inScope(A);
    const shown = state.connected ? base.filter(e => e.reactors.length) : base;
    const problems = { noEmitter: [], noReaction: [], unused: [] };
    base.forEach(e => { const f = flagOf(e); if (f) problems[f].push(e.name); });

    let s = '';
    if (state.pack) s += `<div class="row"><button class="chip" data-ev-clearpack="1">${esc(NPDevI18n.t('modelmap.events.packOnly', 'Only pack {pack}: show every pack', { pack: packName(state.pack.id) }))}</button></div>`;
    if (!A.hasWiring) s += `<div class="help" style="color:${AMBER}">${esc(NPDevI18n.t('modelmap.events.oldGraph', 'This map was made before the model recorded what starts a process and the inbound requests. Generate the app again to see the whole picture.'))}</div>`;
    const sections = [['noEmitter', RED, NPDevI18n.t('modelmap.events.problemNoEmitter', '{count} event(s) start a process or are waited for, but nothing in the model emits them:', { count: problems.noEmitter.length })],
      ['noReaction', AMBER, NPDevI18n.t('modelmap.events.problemNoReaction', '{count} event(s) are emitted but nothing reacts to them (fine for an audit trail or a notification, worth a look otherwise):', { count: problems.noReaction.length })],
      ['unused', GREY, NPDevI18n.t('modelmap.events.problemUnused', '{count} event(s) are declared but never emitted or used:', { count: problems.unused.length })]];
    let any = false;
    sections.forEach(([k, color, text]) => {
      if (!problems[k].length) return;
      any = true;
      s += `<div class="ev-problem" data-problem="${k}" style="margin:5px 0;font-size:12px"><span style="color:${color};font-weight:${k === 'noEmitter' ? 700 : 600}">${esc(text)}</span> ${chips(problems[k], k)}</div>`;
    });
    if (!any && base.length) s += `<div class="help" data-problem="none">${esc(NPDevI18n.t('modelmap.events.allGood', 'Every event here has an emitter and something that reacts to it.'))}</div>`;

    const direct = doorStarts(A);
    if (!shown.length && !direct.length) {
      return { summary: s, diagram: `<p class="help" id="evEmpty">${esc(NPDevI18n.t('modelmap.events.empty', 'No event in this scope. Tick the whole model, or clear the name box.'))}</p>` };
    }
    if (shown.length > MAX_EVENTS && !state.force) {
      const byPack = new Map();
      shown.forEach(e => byPack.set(e.pack, (byPack.get(e.pack) || 0) + 1));
      const packs = [...byPack].sort((a, b) => b[1] - a[1] || (a[0] < b[0] ? -1 : 1));
      const html = `<p id="evTooMany">${esc(NPDevI18n.t('modelmap.events.tooMany', '{count} events are in this scope: too many to draw legibly. Narrow it down: pick a pack, type part of an event name, or tick the box for the events something reacts to.', { count: shown.length }))}</p>`
        + `<div class="row">${packs.map(([p, n]) => `<button class="chip" data-ev-pack="${esc(p)}">${esc(NPDevI18n.t('modelmap.events.packButton', '{pack}: {count} event(s)', { pack: packName(p), count: n }))}</button>`).join('')}</div>`
        + `<div class="row"><button data-ev-force="1">${esc(NPDevI18n.t('modelmap.events.drawAll', 'Draw all {count} anyway', { count: shown.length }))}</button></div>`;
      return { summary: s, diagram: html };
    }
    const d = await diagram(A, shown, direct);
    s = `<div class="help" id="evCounts">${esc(NPDevI18n.t('modelmap.events.counts', '{events} event(s) · {emitters} emitter(s) · {reactors} reactor(s)', { events: shown.length, emitters: d.emitters, reactors: d.reactors }))}</div>` + s;
    return { summary: s, diagram: d.svg };
  }

  async function redraw() {
    const my = ++drawSeq, sumEl = document.getElementById('evSummary'), dgEl = document.getElementById('evDiagram');
    if (!sumEl || !dgEl) return;
    try {
      const r = await compose();
      if (my !== drawSeq || !document.getElementById('evDiagram')) return;
      sumEl.innerHTML = r.summary; dgEl.innerHTML = r.diagram;
    } catch (err) {
      if (my === drawSeq) dgEl.textContent = NPDevI18n.t('modelmap.events.failed', 'The event diagram could not be drawn: {reason}', { reason: err.message });
    }
  }

  async function build() {
    state.force = false;
    const r = await compose();
    return '<style>.ev-bar{display:flex;flex-wrap:wrap;gap:6px 16px;align-items:center;margin:0 0 8px;font-size:12.5px}.ev-bar input[type=search]{padding:4px 8px;border:1px solid #bbb;border-radius:6px;font:inherit;font-size:12px;width:200px}'
      + '.ev-problem button.chip{cursor:pointer}</style>'
      + `<p class="help" style="margin:0 0 6px">${esc(NPDevI18n.t('modelmap.events.intro', 'Each pill is an event. On its left, what emits it: a lifecycle transition, a process step or an inbound request. On its right, what reacts: a process it starts (solid arrow) or a process waiting for it (dashed arrow).'))}</p>`
      + '<div class="ev-bar">'
      + `<label><input type="checkbox" data-ev-ctl="all"${state.all ? ' checked' : ''}> ${esc(NPDevI18n.t('modelmap.events.scopeAll', 'Whole model, not only what is on the map'))}</label>`
      + `<label><input type="checkbox" data-ev-ctl="connected"${state.connected ? ' checked' : ''}> ${esc(NPDevI18n.t('modelmap.events.connectedOnly', 'Only events something reacts to'))}</label>`
      + `<label>${esc(NPDevI18n.t('modelmap.events.nameLabel', 'Event name'))} <input type="search" data-ev-ctl="name" autocomplete="off" value="${esc(state.name)}" placeholder="${esc(NPDevI18n.t('modelmap.events.namePlaceholder', 'part of an event name'))}"></label>`
      + '</div>'
      + `<div id="evSummary">${r.summary}</div><div id="evDiagram" style="margin-top:8px">${r.diagram}</div>`
      + `<p class="help">${esc(NPDevI18n.t('modelmap.events.clickHint', 'Click a process to see it, a lifecycle transition to see its lifecycle, an event to filter on it.'))}</p>`;
  }

  // one set of listeners on the shared overlay body; they react only to this view's own markers
  const body = document.getElementById('ovBody');
  body.addEventListener('change', e => {
    const c = e.target.closest ? e.target.closest('[data-ev-ctl]') : null;
    if (!c) return;
    if (c.dataset.evCtl === 'all') state.all = c.checked;
    else if (c.dataset.evCtl === 'connected') state.connected = c.checked;
    else return;
    state.force = false; redraw();
  });
  body.addEventListener('input', e => {
    const c = e.target.closest ? e.target.closest('[data-ev-ctl="name"]') : null;
    if (!c) return;
    state.name = c.value; state.force = false;
    clearTimeout(nameTimer); nameTimer = setTimeout(redraw, 160);
  });
  body.addEventListener('click', e => {
    const t = e.target.closest ? e.target : null;
    if (!t) return;
    let el;
    if ((el = t.closest('[data-ev-flow]'))) { M.openProcess(el.dataset.evFlow); return; }
    if ((el = t.closest('[data-ev-concept]'))) {
      const id = el.dataset.evConcept, c = M.concepts[id];
      if (c && c.raw.lifecycle) M.openLifecycle(id); else M.select(id);
      return;
    }
    if ((el = t.closest('[data-ev-name]'))) {
      state.name = el.dataset.evName; state.force = false;
      const box = body.querySelector('[data-ev-ctl="name"]'); if (box) box.value = state.name;
      redraw(); return;
    }
    if ((el = t.closest('[data-ev-pack]'))) { state.pack = { id: el.dataset.evPack }; state.force = false; redraw(); return; }
    if (t.closest('[data-ev-clearpack]')) { state.pack = null; state.force = false; redraw(); return; }
    if (t.closest('[data-ev-force]')) { state.force = true; redraw(); }
  });

  M.addView({
    id: 'events',
    label: NPDevI18n.t('modelmap.events.button', 'Events'),
    title: NPDevI18n.t('modelmap.events.buttonHint', 'Who emits each event and who reacts to it'),
    open: () => M.openOverlay(NPDevI18n.t('modelmap.events.title', 'Event choreography'), build),
  });
})();
