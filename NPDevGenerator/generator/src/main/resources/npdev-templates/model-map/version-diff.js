/* NPDev model map, extra view: compare this model with another version of it (a pack 1.0.0 against 1.0.1, an app last
 * month against today). Emitted by ModelMapEmitter to static/npdev-model-map/version-diff.js; uses window.NPDevModelMap
 * (model-map.js) and the COMPARE_GRAPH marker (a shared page made while comparing opens straight into the comparison).
 *
 * Two halves in one file:
 *   diffGraphs(older, newer)  pure: two npdev-model-graph.v1 documents in, plain data out (a list of changes, each with a
 *                             level breaking / additive / changed, the counts and a suggested version bump). It touches
 *                             no page and no text, so it also loads under Node for tests (module.exports below).
 *   the view                  a Compare button, a comparison bar in #moreViews, rings round the concepts that differ, and the
 *                             report in the overlay. Every visible text goes through NPDevI18n.t('modelmap.diff.<name>').
 *
 * Classification (a SUGGESTION, the platform cannot know who depends on a model):
 *   breaking  something a user of the older version may rely on is gone or stricter: concept, field, state, transition,
 *             enum value, event, role, process, process step or pack removed; a field became required, unique, sensitive or
 *             the identifier; a type, reference target, status field, initial or final state or transition event changed;
 *             soft delete or temporal history turned off; a role lost access, or went from always to conditional; a rule that was
 *             open (no rule, blank or true) now names roles or a condition; a rule became false (closed to everyone).
 *   additive  something was added or loosened: concept, field (optional), state, transition, enum value, event, role, process,
 *             step or pack added; a field no longer required, unique or sensitive; soft delete or temporal turned on; a role
 *             gained access, or went from conditional to always; a rule became open; false became anything.
 *   Access is compared as the kernel reads it (effective rules): a delete rule left blank is the write rule.
 *   changed   a difference that is neither: labels, descriptions, process mode or trigger, a changed process step, an access
 *             rule that reads differently for the same roles, a pack version.
 *   Suggested bump: any breaking change -> major; else any additive -> minor; else any changed -> patch; else none.
 */
(function () {
  'use strict';

  const FORMAT = 'npdev-model-diff.v1';
  const GRAPH_SCHEMA = 'npdev-model-graph.v1';
  // COMPARE_GRAPH holds either the plain other graph (it is the OLDER one: what the CLI writes) or, when the other graph is the
  // newer one, {schema: COMPARE_SCHEMA, otherIs: 'newer', graph: <the other graph>}, so Share as page after Swap keeps the direction
  const COMPARE_SCHEMA = 'npdev-model-compare.v1';
  const CHILD_KEYS = ['then', 'else', 'loop', 'onFailure', 'onTimeout'];

  // ------------------------------------------------------------------ the pure half
  const list = v => (Array.isArray(v) ? v : []);
  const hasOwn = (o, k) => Object.prototype.hasOwnProperty.call(o, k);
  const byText = (a, b) => (a < b ? -1 : a > b ? 1 : 0);

  function canon(v) { // canonical JSON: keys sorted, so two equal things compare equal as text
    if (Array.isArray(v)) return '[' + v.map(canon).join(',') + ']';
    if (v && typeof v === 'object') return '{' + Object.keys(v).sort().filter(k => v[k] !== undefined).map(k => JSON.stringify(k) + ':' + canon(v[k])).join(',') + '}';
    return JSON.stringify(v === undefined ? null : v);
  }

  // Same reading as parseAccess in model-map.js (used when this file runs without the page, under Node): role -> 'all' | 'cond'
  function fallbackParseAccess(expr) {
    const res = {};
    if (!expr) return res;
    for (const part of expr.split('||')) {
      const roles = [...part.matchAll(/contains\('([A-Za-z0-9_]+)'\)/g)].map(m => m[1]);
      const rest = part.replace(/\$user\.roles\.contains\('[A-Za-z0-9_]+'\)/g, '').replace(/&&/g, '').replace(/[()\s]/g, '');
      for (const r of roles) if (res[r] !== 'all') res[r] = rest ? 'cond' : 'all';
    }
    return res;
  }
  const accessReader = () => (typeof window !== 'undefined' && window.NPDevModelMap && window.NPDevModelMap.parseAccess) || fallbackParseAccess;

  // The kernel's reading of a row rule (ConfiguredConceptGatewaySemanticPolicy, docs/reference/ROW_LEVEL_AUTHORIZATION.md): no rule,
  // a blank rule or the literal true = no row restriction (open to every role that may use the concept); the literal false = closed
  // to everyone; a delete rule left blank falls back to the write rule; ADMIN is no bypass (a rule admits ADMIN only if it names it).
  // effectiveRule gives null (open), 'false' (closed) or the rule text.
  const blank = v => v == null || String(v).trim() === '';
  function effectiveRule(access, op) {
    const a = access || {}, v = op === 'delete' && blank(a.delete) ? a.write : a[op];
    const text = blank(v) ? null : String(v).trim();
    return text === 'true' ? null : text;
  }

  // Roles that gained or lost an access expression, and roles that went from "always" to "only when a condition holds" or back.
  function accessDelta(before, after) {
    const parse = accessReader(), x = parse(before) || {}, y = parse(after) || {};
    const out = { lost: [], gained: [], narrowed: [], widened: [] };
    for (const r of Object.keys(x)) {
      if (!hasOwn(y, r)) out.lost.push(r);
      else if (x[r] === 'all' && y[r] === 'cond') out.narrowed.push(r);
      else if (x[r] === 'cond' && y[r] === 'all') out.widened.push(r);
    }
    for (const r of Object.keys(y)) if (!hasOwn(x, r)) out.gained.push(r);
    for (const k of Object.keys(out)) out[k].sort();
    return out;
  }

  function keyed(items, keyOf) { // Map key -> item; a repeated key gets #2, #3 ... so nothing is lost
    const m = new Map();
    for (const x of list(items)) {
      const base = String(keyOf(x));
      let k = base, n = 1;
      while (m.has(k)) { n++; k = base + '#' + n; }
      m.set(k, x);
    }
    return m;
  }

  // One text for a whole concept with the order of its parts ignored: the safety net behind "this concept differs"
  function normalisedConcept(c) {
    const fields = list(c.fields).map(f => Object.assign({}, f, { type: f.type == null ? null : f.type, required: !!f.required, id: !!f.id,
      unique: !!f.unique, sensitive: !!f.sensitive, ref: f.ref || null, enumValues: list(f.enumValues).slice().sort() })).sort((a, b) => byText(a.name, b.name));
    const lc = c.lifecycle ? Object.assign({}, c.lifecycle, { states: list(c.lifecycle.states).slice().sort((a, b) => byText(a.value, b.value)),
      transitions: list(c.lifecycle.transitions).map(canon).sort() }) : null;
    return canon(Object.assign({}, c, { labels: c.labels || {}, softDelete: !!c.softDelete, temporal: !!c.temporal, fields, lifecycle: lc,
      access: { read: effectiveRule(c.access, 'read'), write: effectiveRule(c.access, 'write'), delete: effectiveRule(c.access, 'delete') } }));
  }

  function flattenSteps(steps) { // path -> text of the step without its children; per container the names in order
    const items = new Map(), orders = new Map();
    (function walk(stepList, prefix) {
      const names = [];
      for (const s of list(stepList)) {
        let key = prefix + s.name, n = 1;
        while (items.has(key)) { n++; key = prefix + s.name + '#' + n; }
        names.push(key);
        const own = {};
        for (const k of Object.keys(s)) if (!CHILD_KEYS.includes(k)) own[k] = s[k];
        items.set(key, canon(own));
        for (const k of CHILD_KEYS) if (list(s[k]).length) walk(s[k], key + '/' + k + '/');
      }
      orders.set(prefix, names);
    })(steps, '');
    return { items, orders };
  }

  function diffGraphs(older, newer) {
    const changes = [];
    const add = (code, level, where, extra) => {
      const c = { code, level, pack: where.pack === undefined ? null : where.pack, concept: where.concept || null };
      for (const k of Object.keys(extra || {})) if (extra[k] !== undefined) c[k] = extra[k];
      changes.push(c);
    };
    const meta = g => ({ namespace: g.namespace == null ? null : g.namespace, version: g.version == null ? null : g.version, digest: g.digest == null ? null : g.digest });
    const concepts = { added: [], removed: [], changed: [] };

    // packs
    const op = keyed(older.packs, p => p.id), np = keyed(newer.packs, p => p.id);
    for (const [id, p] of np) {
      const q = op.get(id);
      if (!q) add('pack.added', 'additive', { pack: id }, { to: p.version });
      else if ((q.version || null) !== (p.version || null)) add('pack.version', 'changed', { pack: id }, { from: q.version || null, to: p.version || null });
    }
    for (const [id, p] of op) if (!np.has(id)) add('pack.removed', 'breaking', { pack: id }, { from: p.version });

    // concepts
    const oc = keyed(older.concepts, c => c.name), nc = keyed(newer.concepts, c => c.name);
    for (const [name, c] of nc) {
      const o = oc.get(name);
      if (!o) { concepts.added.push(name); add('concept.added', 'additive', { pack: c.pack, concept: name }); continue; }
      if (diffConcept(o, c, add)) concepts.changed.push(name);
    }
    for (const [name, c] of oc) if (!nc.has(name)) { concepts.removed.push(name); add('concept.removed', 'breaking', { pack: c.pack, concept: name }); }

    // processes (flows)
    const of = keyed(older.flows, f => f.name), nf = keyed(newer.flows, f => f.name);
    for (const [name, f] of nf) {
      const o = of.get(name);
      if (!o) { add('flow.added', 'additive', { pack: f.pack, concept: f.concept }, { flow: name }); continue; }
      diffFlow(o, f, add);
    }
    for (const [name, f] of of) if (!nf.has(name)) add('flow.removed', 'breaking', { pack: f.pack, concept: f.concept }, { flow: name });

    // events, roles
    const oe = keyed(older.events, e => e.name), ne = keyed(newer.events, e => e.name);
    for (const [name, e] of ne) {
      const o = oe.get(name);
      if (!o) add('event.added', 'additive', { pack: e.pack, concept: e.concept }, { subject: name });
      else if ((o.concept || null) !== (e.concept || null)) add('event.concept', 'changed', { pack: e.pack, concept: e.concept }, { subject: name, from: o.concept || null, to: e.concept || null });
    }
    for (const [name, e] of oe) if (!ne.has(name)) add('event.removed', 'breaking', { pack: e.pack, concept: e.concept }, { subject: name });
    const orl = list(older.roles), nrl = list(newer.roles);
    for (const r of nrl) if (!orl.includes(r)) add('role.added', 'additive', { pack: null }, { subject: r });
    for (const r of orl) if (!nrl.includes(r)) add('role.removed', 'breaking', { pack: null }, { subject: r });

    // inbound doors, [{source, event}] (the event may be null): a door is named by its source. The list is optional (graphs of
    // apps generated before it existed lack it): missing = empty, and the stats row only shows when either graph has the list.
    const hasInbound = Array.isArray(older.inbound) || Array.isArray(newer.inbound);
    if (hasInbound) {
      const doorEvent = x => (x && x.event != null && x.event !== '' ? x.event : null);
      const oi = keyed(older.inbound, x => (x && x.source) || canon(x)), ni = keyed(newer.inbound, x => (x && x.source) || canon(x));
      for (const [k, x] of ni) {
        const o = oi.get(k);
        if (!o) add('inbound.added', 'additive', { pack: null }, { subject: k, to: doorEvent(x) });
        else if (doorEvent(o) !== doorEvent(x)) add('inbound.changed', 'changed', { pack: null }, { subject: k, from: doorEvent(o), to: doorEvent(x) });
        else if (canon(o) !== canon(x)) add('inbound.changed', 'changed', { pack: null }, { subject: k, from: canon(o), to: canon(x) });
      }
      for (const [k, x] of oi) if (!ni.has(k)) add('inbound.removed', 'breaking', { pack: null }, { subject: k, from: doorEvent(x) });
    }

    const n = pred => changes.filter(pred).length;
    const kinds = prefix => ({ added: n(c => c.code.startsWith(prefix + '.added')), removed: n(c => c.code.startsWith(prefix + '.removed')), changed: 0 });
    const distinct = (prefix, key) => new Set(changes.filter(c => c.code.startsWith(prefix + '.') && !/\.(added|removed)/.test(c.code)).map(c => c[key])).size;
    const stats = {
      concepts: { added: concepts.added.length, removed: concepts.removed.length, changed: concepts.changed.length },
      packs: Object.assign(kinds('pack'), { changed: n(c => c.code === 'pack.version') }),
      fields: { added: n(c => c.code === 'field.added' || c.code === 'field.addedRequired'), removed: n(c => c.code === 'field.removed'),
        changed: new Set(changes.filter(c => c.code.startsWith('field.') && !/^field\.(added|addedRequired|removed)$/.test(c.code)).map(c => c.concept + '|' + c.subject)).size },
      flows: Object.assign(kinds('flow'), { changed: distinct('flow', 'flow') }),
      events: Object.assign(kinds('event'), { changed: n(c => c.code === 'event.concept') }),
      roles: { added: n(c => c.code === 'role.added'), removed: n(c => c.code === 'role.removed'), changed: 0 },
    };
    if (hasInbound) stats.inbound = Object.assign(kinds('inbound'), { changed: n(c => c.code === 'inbound.changed') });
    const counts = { breaking: n(c => c.level === 'breaking'), additive: n(c => c.level === 'additive'), changed: n(c => c.level === 'changed'), total: changes.length };
    const bump = counts.breaking ? 'major' : counts.additive ? 'minor' : counts.changed ? 'patch' : 'none';
    return { format: FORMAT, older: meta(older), newer: meta(newer), bump, counts, stats, concepts, changes };
  }

  function diffConcept(o, n, add) {
    const where = { pack: n.pack != null ? n.pack : o.pack, concept: n.name };
    let found = 0;
    const rec = (code, level, extra) => { found++; add(code, level, where, extra); };

    if ((o.label || null) !== (n.label || null)) rec('concept.label', 'changed', { from: o.label || null, to: n.label || null });
    if (canon(o.labels || {}) !== canon(n.labels || {})) rec('concept.labels', 'changed');
    if (!!o.softDelete !== !!n.softDelete) { if (n.softDelete) rec('concept.softDeleteOn', 'additive'); else rec('concept.softDeleteOff', 'breaking'); }
    if (!!o.temporal !== !!n.temporal) { if (n.temporal) rec('concept.temporalOn', 'additive'); else rec('concept.temporalOff', 'breaking'); }

    // fields
    const of = keyed(o.fields, f => f.name), nf = keyed(n.fields, f => f.name);
    for (const [k, f] of nf) {
      const g = of.get(k);
      if (!g) { if (f.required && !f.id) rec('field.addedRequired', 'breaking', { subject: k }); else rec('field.added', 'additive', { subject: k }); continue; }
      if ((g.type == null ? null : g.type) !== (f.type == null ? null : f.type)) rec('field.type', 'breaking', { subject: k, from: g.type, to: f.type });
      const toggle = (key, onCode, onLevel, offCode, offLevel) => {
        if (!!g[key] === !!f[key]) return;
        if (f[key]) rec(onCode, onLevel, { subject: k }); else rec(offCode, offLevel, { subject: k });
      };
      toggle('required', 'field.requiredOn', 'breaking', 'field.requiredOff', 'additive');
      toggle('id', 'field.idOn', 'breaking', 'field.idOff', 'breaking');
      toggle('unique', 'field.uniqueOn', 'breaking', 'field.uniqueOff', 'additive');
      toggle('sensitive', 'field.sensitiveOn', 'breaking', 'field.sensitiveOff', 'additive');
      const ev = list(g.enumValues), nv = list(f.enumValues);
      const gained = nv.filter(v => !ev.includes(v)), lost = ev.filter(v => !nv.includes(v));
      if (gained.length) rec('field.enumAdded', 'additive', { subject: k, items: gained });
      if (lost.length) rec('field.enumRemoved', 'breaking', { subject: k, items: lost });
      if ((g.ref || null) !== (f.ref || null)) rec('field.ref', 'breaking', { subject: k, from: g.ref || null, to: f.ref || null });
    }
    for (const k of of.keys()) if (!nf.has(k)) rec('field.removed', 'breaking', { subject: k });

    // lifecycle
    if (!o.lifecycle && n.lifecycle) rec('lifecycle.added', 'additive');
    else if (o.lifecycle && !n.lifecycle) rec('lifecycle.removed', 'breaking');
    else if (o.lifecycle && n.lifecycle) {
      const a = o.lifecycle, b = n.lifecycle;
      if ((a.statusField || null) !== (b.statusField || null)) rec('lifecycle.statusField', 'breaking', { from: a.statusField || null, to: b.statusField || null });
      const as = keyed(a.states, s => s.value), bs = keyed(b.states, s => s.value);
      for (const [k, s] of bs) {
        const t = as.get(k);
        if (!t) { rec('lifecycle.stateAdded', 'additive', { subject: k }); continue; }
        if (!!t.initial !== !!s.initial) rec(s.initial ? 'lifecycle.stateInitialOn' : 'lifecycle.stateInitialOff', 'breaking', { subject: k });
        if (!!t.terminal !== !!s.terminal) { if (s.terminal) rec('lifecycle.stateTerminalOn', 'breaking', { subject: k }); else rec('lifecycle.stateTerminalOff', 'additive', { subject: k }); }
        if ((t.label || null) !== (s.label || null) || canon(t.labels || {}) !== canon(s.labels || {})) rec('lifecycle.stateLabel', 'changed', { subject: k });
      }
      for (const k of as.keys()) if (!bs.has(k)) rec('lifecycle.stateRemoved', 'breaking', { subject: k });
      const at = keyed(a.transitions, t => t.from + ' → ' + t.to), bt = keyed(b.transitions, t => t.from + ' → ' + t.to);
      for (const [k, t] of bt) {
        const u = at.get(k);
        if (!u) { rec('lifecycle.transitionAdded', 'additive', { subject: k }); continue; }
        if ((u.event || null) !== (t.event || null)) rec('lifecycle.transitionEvent', u.event ? 'breaking' : 'additive', { subject: k, from: u.event || null, to: t.event || null });
        if ((u.guard || null) !== (t.guard || null)) {
          let level = 'changed';
          if (!u.guard) level = 'breaking';          // no guard: anyone who may write; a guard restricts
          else if (!t.guard) level = 'additive';
          else {
            const d = accessDelta(u.guard, t.guard);
            if (d.lost.length || d.narrowed.length) level = 'breaking';
            else if (d.gained.length || d.widened.length) level = 'additive';
          }
          rec('lifecycle.transitionGuard', level, { subject: k, from: u.guard || null, to: t.guard || null });
        }
        if ((u.label || null) !== (t.label || null) || canon(u.labels || {}) !== canon(t.labels || {})) rec('lifecycle.transitionLabel', 'changed', { subject: k });
      }
      for (const k of at.keys()) if (!bt.has(k)) rec('lifecycle.transitionRemoved', 'breaking', { subject: k });
    }

    // access: the EFFECTIVE rules are compared (see effectiveRule), so a delete rule left blank is its write rule
    const oa = o.access || {}, na = n.access || {};
    for (const op of ['read', 'write', 'delete']) {
      const before = effectiveRule(oa, op), after = effectiveRule(na, op);
      if (before === after) continue;
      const x = { subject: op, from: before, to: after };
      if (op === 'delete' && (blank(oa.delete) || blank(na.delete))) x.viaWrite = true;
      if (after === 'false') { rec('access.closed', 'breaking', x); continue; }
      if (before === 'false') { rec('access.unclosed', 'additive', x); continue; }
      if (before === null) { // open to every role that may use the concept -> a rule: narrowed
        const roles = Object.keys(accessReader()(after) || {}).sort();
        if (roles.length) rec('access.openToRoles', 'breaking', Object.assign({}, x, { items: roles })); else rec('access.openToCondition', 'breaking', x);
        continue;
      }
      if (after === null) { rec('access.opened', 'additive', x); continue; }
      const d = accessDelta(before, after);
      let any = false;
      for (const [key, code, level] of [['lost', 'access.rolesLost', 'breaking'], ['narrowed', 'access.rolesNarrowed', 'breaking'],
        ['gained', 'access.rolesGained', 'additive'], ['widened', 'access.rolesWidened', 'additive']]) {
        if (d[key].length) { any = true; rec(code, level, Object.assign({}, x, { items: d[key] })); }
      }
      if (!any) rec('access.changed', 'changed', x);
    }

    // anything the checks above do not look at: the concept still differs
    if (!found && normalisedConcept(o) !== normalisedConcept(n)) rec('concept.other', 'changed');
    return found > 0;
  }

  function normalisedTrigger(t) { // missing, null and an object of only empty texts are the same: no trigger; null texts are dropped
    if (t == null || typeof t !== 'object') return t == null || t === '' ? null : t;
    const out = {};
    for (const k of Object.keys(t)) if (t[k] != null && t[k] !== '') out[k] = t[k];
    return Object.keys(out).length ? out : null;
  }
  function triggerText(t) { // the model's own words, language-free: kind=webhook webhook=payment-processor
    if (t == null) return null;
    return typeof t === 'object' ? Object.keys(t).sort().map(k => k + '=' + t[k]).join(' ') : String(t);
  }

  function diffFlow(o, n, add) {
    const where = { pack: n.pack != null ? n.pack : o.pack, concept: n.concept };
    const rec = (code, level, extra) => add(code, level, where, Object.assign({ flow: n.name }, extra));
    if ((o.concept || null) !== (n.concept || null)) rec('flow.concept', 'changed', { from: o.concept || null, to: n.concept || null });
    if ((o.mode || null) !== (n.mode || null)) rec('flow.mode', 'changed', { from: o.mode || null, to: n.mode || null });
    if ((o.description || null) !== (n.description || null)) rec('flow.description', 'changed');
    // trigger: null or {kind: event | schedule | webhook, event, condition, webhook}, the texts null when empty; a graph made
    // before triggers existed has no key at all (= null). Any difference in kind, event, condition or webhook source is one change.
    const ot = normalisedTrigger(o.trigger), nt = normalisedTrigger(n.trigger);
    if (canon(ot) !== canon(nt)) rec('flow.trigger', 'changed', { from: triggerText(ot), to: triggerText(nt) });
    const a = flattenSteps(o.steps), b = flattenSteps(n.steps);
    for (const [k, v] of b.items) {
      if (!a.items.has(k)) rec('flow.stepAdded', 'additive', { subject: k });
      else if (a.items.get(k) !== v) rec('flow.stepChanged', 'changed', { subject: k });
    }
    for (const k of a.items.keys()) if (!b.items.has(k)) rec('flow.stepRemoved', 'breaking', { subject: k });
    for (const [prefix, names] of b.orders) {
      const before = a.orders.get(prefix);
      if (!before) continue;
      const now = names.filter(x => a.items.has(x)), was = before.filter(x => b.items.has(x));
      if (now.join('\n') !== was.join('\n')) { rec('flow.stepsReordered', 'changed', { subject: prefix || null }); break; }
    }
  }

  if (typeof module !== 'undefined' && module.exports) module.exports = { diffGraphs, canon, accessDelta, effectiveRule, normalisedConcept, FORMAT };

  // ------------------------------------------------------------------ the view
  const MM = typeof window !== 'undefined' ? window.NPDevModelMap : null;
  if (!MM) return;
  const { esc, short } = MM;
  const $ = id => document.getElementById(id);
  const GREEN = '#2e8b57', AMBER = '#d98200', RED = '#c0392b';
  const state = { other: null, name: '', flipped: false, diff: null, mine: {} };

  const none = () => NPDevI18n.t('modelmap.diff.none', 'none');
  const val = v => (v == null || v === '' ? none() : String(v));
  const opWord = op => (op === 'read' ? NPDevI18n.t('modelmap.diff.opRead', 'read')
    : op === 'write' ? NPDevI18n.t('modelmap.diff.opWrite', 'write') : NPDevI18n.t('modelmap.diff.opDelete', 'delete'));
  const bumpWord = b => (b === 'major' ? NPDevI18n.t('modelmap.diff.wordMajor', 'major')
    : b === 'minor' ? NPDevI18n.t('modelmap.diff.wordMinor', 'minor')
      : b === 'patch' ? NPDevI18n.t('modelmap.diff.wordPatch', 'patch') : none());
  const levelWord = l => (l === 'breaking' ? NPDevI18n.t('modelmap.diff.levelBreaking', 'breaking')
    : l === 'additive' ? NPDevI18n.t('modelmap.diff.levelAdditive', 'additive') : NPDevI18n.t('modelmap.diff.levelChanged', 'changed'));

  // one line of text for one change; the model's own names (fields, states, roles, events) are shown as they are
  const TEXT = {
    'pack.added': c => NPDevI18n.t('modelmap.diff.packAdded', 'Pack added (version {version})', { version: val(c.to) }),
    'pack.removed': c => NPDevI18n.t('modelmap.diff.packRemoved', 'Pack removed (was version {version})', { version: val(c.from) }),
    'pack.version': c => NPDevI18n.t('modelmap.diff.packVersion', 'Pack version changed from {from} to {to}', { from: val(c.from), to: val(c.to) }),
    'concept.added': () => NPDevI18n.t('modelmap.diff.conceptAdded', 'Concept added'),
    'concept.removed': () => NPDevI18n.t('modelmap.diff.conceptRemoved', 'Concept removed'),
    'concept.label': c => NPDevI18n.t('modelmap.diff.conceptLabel', 'Label changed from {from} to {to}', { from: val(c.from), to: val(c.to) }),
    'concept.labels': () => NPDevI18n.t('modelmap.diff.conceptLabels', 'Translated labels changed'),
    'concept.softDeleteOn': () => NPDevI18n.t('modelmap.diff.softDeleteOn', 'Soft delete turned on'),
    'concept.softDeleteOff': () => NPDevI18n.t('modelmap.diff.softDeleteOff', 'Soft delete turned off'),
    'concept.temporalOn': () => NPDevI18n.t('modelmap.diff.temporalOn', 'Temporal history turned on'),
    'concept.temporalOff': () => NPDevI18n.t('modelmap.diff.temporalOff', 'Temporal history turned off'),
    'concept.other': () => NPDevI18n.t('modelmap.diff.conceptOther', 'Other details changed'),
    'field.added': c => NPDevI18n.t('modelmap.diff.fieldAdded', 'Field {field} added', { field: c.subject }),
    'field.addedRequired': c => NPDevI18n.t('modelmap.diff.fieldAddedRequired', 'Required field {field} added', { field: c.subject }),
    'field.removed': c => NPDevI18n.t('modelmap.diff.fieldRemoved', 'Field {field} removed', { field: c.subject }),
    'field.type': c => NPDevI18n.t('modelmap.diff.fieldType', 'Field {field}: type changed from {from} to {to}', { field: c.subject, from: val(c.from), to: val(c.to) }),
    'field.requiredOn': c => NPDevI18n.t('modelmap.diff.fieldRequiredOn', 'Field {field} is now required', { field: c.subject }),
    'field.requiredOff': c => NPDevI18n.t('modelmap.diff.fieldRequiredOff', 'Field {field} is no longer required', { field: c.subject }),
    'field.idOn': c => NPDevI18n.t('modelmap.diff.fieldIdOn', 'Field {field} is now the identifier', { field: c.subject }),
    'field.idOff': c => NPDevI18n.t('modelmap.diff.fieldIdOff', 'Field {field} is no longer the identifier', { field: c.subject }),
    'field.uniqueOn': c => NPDevI18n.t('modelmap.diff.fieldUniqueOn', 'Field {field} must now be unique', { field: c.subject }),
    'field.uniqueOff': c => NPDevI18n.t('modelmap.diff.fieldUniqueOff', 'Field {field} no longer has to be unique', { field: c.subject }),
    'field.sensitiveOn': c => NPDevI18n.t('modelmap.diff.fieldSensitiveOn', 'Field {field} is now marked sensitive', { field: c.subject }),
    'field.sensitiveOff': c => NPDevI18n.t('modelmap.diff.fieldSensitiveOff', 'Field {field} is no longer marked sensitive', { field: c.subject }),
    'field.enumAdded': c => NPDevI18n.t('modelmap.diff.fieldEnumAdded', 'Field {field}: values added: {values}', { field: c.subject, values: c.items.join(', ') }),
    'field.enumRemoved': c => NPDevI18n.t('modelmap.diff.fieldEnumRemoved', 'Field {field}: values removed: {values}', { field: c.subject, values: c.items.join(', ') }),
    'field.ref': c => NPDevI18n.t('modelmap.diff.fieldRef', 'Field {field}: reference target changed from {from} to {to}', { field: c.subject, from: val(c.from), to: val(c.to) }),
    'lifecycle.added': () => NPDevI18n.t('modelmap.diff.lifecycleAdded', 'Lifecycle added'),
    'lifecycle.removed': () => NPDevI18n.t('modelmap.diff.lifecycleRemoved', 'Lifecycle removed'),
    'lifecycle.statusField': c => NPDevI18n.t('modelmap.diff.lifecycleStatusField', 'Lifecycle status field changed from {from} to {to}', { from: val(c.from), to: val(c.to) }),
    'lifecycle.stateAdded': c => NPDevI18n.t('modelmap.diff.stateAdded', 'State {state} added', { state: c.subject }),
    'lifecycle.stateRemoved': c => NPDevI18n.t('modelmap.diff.stateRemoved', 'State {state} removed', { state: c.subject }),
    'lifecycle.stateInitialOn': c => NPDevI18n.t('modelmap.diff.stateInitialOn', 'State {state} is now the initial state', { state: c.subject }),
    'lifecycle.stateInitialOff': c => NPDevI18n.t('modelmap.diff.stateInitialOff', 'State {state} is no longer the initial state', { state: c.subject }),
    'lifecycle.stateTerminalOn': c => NPDevI18n.t('modelmap.diff.stateTerminalOn', 'State {state} is now a final state', { state: c.subject }),
    'lifecycle.stateTerminalOff': c => NPDevI18n.t('modelmap.diff.stateTerminalOff', 'State {state} is no longer a final state', { state: c.subject }),
    'lifecycle.stateLabel': c => NPDevI18n.t('modelmap.diff.stateLabel', 'Label of state {state} changed', { state: c.subject }),
    'lifecycle.transitionAdded': c => NPDevI18n.t('modelmap.diff.transitionAdded', 'Transition {transition} added', { transition: c.subject }),
    'lifecycle.transitionRemoved': c => NPDevI18n.t('modelmap.diff.transitionRemoved', 'Transition {transition} removed', { transition: c.subject }),
    'lifecycle.transitionEvent': c => NPDevI18n.t('modelmap.diff.transitionEvent', 'Transition {transition}: event changed from {from} to {to}', { transition: c.subject, from: val(c.from), to: val(c.to) }),
    'lifecycle.transitionGuard': c => NPDevI18n.t('modelmap.diff.transitionGuard', 'Transition {transition}: guard changed', { transition: c.subject }),
    'lifecycle.transitionLabel': c => NPDevI18n.t('modelmap.diff.transitionLabel', 'Label of transition {transition} changed', { transition: c.subject }),
    'access.rolesLost': c => NPDevI18n.t('modelmap.diff.accessLost', 'Who may {operation}: roles lost: {roles}', { operation: opWord(c.subject), roles: c.items.join(', ') }),
    'access.rolesNarrowed': c => NPDevI18n.t('modelmap.diff.accessNarrowed', 'Who may {operation}: roles now only under a condition: {roles}', { operation: opWord(c.subject), roles: c.items.join(', ') }),
    'access.rolesGained': c => NPDevI18n.t('modelmap.diff.accessGained', 'Who may {operation}: roles gained: {roles}', { operation: opWord(c.subject), roles: c.items.join(', ') }),
    'access.rolesWidened': c => NPDevI18n.t('modelmap.diff.accessWidened', 'Who may {operation}: roles now without a condition: {roles}', { operation: opWord(c.subject), roles: c.items.join(', ') }),
    'access.changed': c => NPDevI18n.t('modelmap.diff.accessChanged', 'Who may {operation}: the rule changed, the roles are the same', { operation: opWord(c.subject) }),
    'access.openToRoles': c => NPDevI18n.t('modelmap.diff.accessOpenToRoles', 'Who may {operation}: was open to every role, now limited to roles: {roles}', { operation: opWord(c.subject), roles: c.items.join(', ') }),
    'access.openToCondition': c => NPDevI18n.t('modelmap.diff.accessOpenToCondition', 'Who may {operation}: was open to every role, now limited by a condition', { operation: opWord(c.subject) }),
    'access.opened': c => NPDevI18n.t('modelmap.diff.accessOpened', 'Who may {operation}: was limited, now open to every role', { operation: opWord(c.subject) }),
    'access.closed': c => NPDevI18n.t('modelmap.diff.accessClosed', 'Who may {operation}: now closed to everyone', { operation: opWord(c.subject) }),
    'access.unclosed': c => NPDevI18n.t('modelmap.diff.accessUnclosed', 'Who may {operation}: was closed to everyone, now allowed again', { operation: opWord(c.subject) }),
    'flow.added': c => NPDevI18n.t('modelmap.diff.flowAdded', 'Process {flow} added', { flow: c.flow }),
    'flow.removed': c => NPDevI18n.t('modelmap.diff.flowRemoved', 'Process {flow} removed', { flow: c.flow }),
    'flow.concept': c => NPDevI18n.t('modelmap.diff.flowConcept', 'Process {flow}: concept changed from {from} to {to}', { flow: c.flow, from: val(c.from), to: val(c.to) }),
    'flow.mode': c => NPDevI18n.t('modelmap.diff.flowMode', 'Process {flow}: mode changed from {from} to {to}', { flow: c.flow, from: val(c.from), to: val(c.to) }),
    'flow.description': c => NPDevI18n.t('modelmap.diff.flowDescription', 'Process {flow}: description changed', { flow: c.flow }),
    'flow.trigger': c => NPDevI18n.t('modelmap.diff.flowTrigger', 'Process {flow}: trigger changed', { flow: c.flow }),
    'flow.stepAdded': c => NPDevI18n.t('modelmap.diff.flowStepAdded', 'Process {flow}: step {step} added', { flow: c.flow, step: c.subject }),
    'flow.stepRemoved': c => NPDevI18n.t('modelmap.diff.flowStepRemoved', 'Process {flow}: step {step} removed', { flow: c.flow, step: c.subject }),
    'flow.stepChanged': c => NPDevI18n.t('modelmap.diff.flowStepChanged', 'Process {flow}: step {step} changed', { flow: c.flow, step: c.subject }),
    'flow.stepsReordered': c => NPDevI18n.t('modelmap.diff.flowStepsReordered', 'Process {flow}: steps in a different order', { flow: c.flow }),
    'event.added': c => NPDevI18n.t('modelmap.diff.eventAdded', 'Event {event} added', { event: c.subject }),
    'event.removed': c => NPDevI18n.t('modelmap.diff.eventRemoved', 'Event {event} removed', { event: c.subject }),
    'event.concept': c => NPDevI18n.t('modelmap.diff.eventConcept', 'Event {event}: concept changed from {from} to {to}', { event: c.subject, from: val(c.from), to: val(c.to) }),
    'role.added': c => NPDevI18n.t('modelmap.diff.roleAdded', 'Role {role} added', { role: c.subject }),
    'role.removed': c => NPDevI18n.t('modelmap.diff.roleRemoved', 'Role {role} removed', { role: c.subject }),
    'inbound.added': c => NPDevI18n.t('modelmap.diff.inboundAdded', 'Inbound door {name} added', { name: c.subject }),
    'inbound.removed': c => NPDevI18n.t('modelmap.diff.inboundRemoved', 'Inbound door {name} removed', { name: c.subject }),
    'inbound.changed': c => NPDevI18n.t('modelmap.diff.inboundChanged', 'Inbound door {name} changed', { name: c.subject }),
  };
  const DETAIL = new Set(['access.changed', 'access.openToCondition', 'lifecycle.transitionGuard', 'flow.trigger', 'inbound.changed']);
  const describe = c => (TEXT[c.code] ? TEXT[c.code](c) : c.code);

  // ---- reading the other file
  async function readGraphFile(file) {
    const text = (await file.text()).replace(/^\uFEFF/, '');
    let doc;
    if (/^\s*</.test(text)) { // a shared or baked page: its model is the one line  const EMBEDDED_GRAPH = {...}; //GRAPH_END
      const prefix = 'const EMBEDDED_GRAPH = ', suffix = '; //GRAPH_END';
      const found = text.split('\n').find(l => l.startsWith(prefix));
      let line = found ? found.replace(/\r$/, '') : '';
      if (!line.endsWith(suffix)) throw new Error(NPDevI18n.t('modelmap.diff.reasonNoModel', 'the page holds no model data; use a page made with Share as page, or a model-graph.json'));
      line = line.slice(prefix.length, line.length - suffix.length);
      if (line.trim() === 'null') throw new Error(NPDevI18n.t('modelmap.diff.reasonNoModel', 'the page holds no model data; use a page made with Share as page, or a model-graph.json'));
      doc = parseJson(line);
    } else {
      doc = parseJson(text);
    }
    return checkGraph(doc);
  }
  function checkGraph(doc) { // throws an Error whose message is the reason, already translated
    if (!doc || typeof doc !== 'object' || doc.schema !== GRAPH_SCHEMA) {
      throw new Error(NPDevI18n.t('modelmap.diff.reasonSchema', 'it is not a model graph (schema: {schema})', { schema: val(doc && doc.schema) }));
    }
    if (!Array.isArray(doc.concepts) || !Array.isArray(doc.packs)) {
      throw new Error(NPDevI18n.t('modelmap.diff.reasonShape', 'the model graph is incomplete (concepts or packs missing)'));
    }
    return doc;
  }
  function parseJson(text) {
    try { return JSON.parse(text); } catch (e) { throw new Error(NPDevI18n.t('modelmap.diff.reasonNotJson', 'it is not valid JSON')); }
  }

  // ---- state and drawing
  const thisModel = () => NPDevI18n.t('modelmap.diff.thisModel', 'this model');
  const otherName = () => state.name || [state.other.namespace, state.other.version].filter(Boolean).join(' ') || NPDevI18n.t('modelmap.diff.otherModel', 'the other model');
  const sides = () => ({ older: state.flipped ? thisModel() : otherName(), newer: state.flipped ? otherName() : thisModel() });

  function clearDecor() {
    for (const k of Object.keys(state.mine)) if (MM.decor[k] === state.mine[k]) delete MM.decor[k];
    state.mine = {};
  }
  function paint() {
    clearDecor();
    const d = state.diff;
    if (d) {
      const per = new Map();
      for (const c of d.changes) if (c.concept) { if (!per.has(c.concept)) per.set(c.concept, []); per.get(c.concept).push(c); }
      const mark = (name, color, badge, dash) => {
        const target = MM.concepts[name];
        if (!target) return; // a concept that is not in the model on screen (added when this model is the older one) is only in the report
        const lines = (per.get(name) || []).map(describe);
        const shown = lines.slice(0, 12);
        if (lines.length > shown.length) shown.push(NPDevI18n.t('modelmap.diff.moreChanges', 'and {count} more', { count: lines.length - shown.length }));
        const ring = { color, badge, dash, title: [name, ...shown].join('\n') };
        MM.decor[name] = ring; state.mine[name] = ring;
      };
      const breaking = name => (per.get(name) || []).some(c => c.level === 'breaking');
      d.concepts.added.forEach(n => mark(n, GREEN, NPDevI18n.t('modelmap.diff.badgeAdded', 'new'), false));
      d.concepts.removed.forEach(n => mark(n, RED, NPDevI18n.t('modelmap.diff.badgeRemoved', 'removed'), false));
      d.concepts.changed.forEach(n => mark(n, AMBER, NPDevI18n.t('modelmap.diff.badgeChanged', 'changed'), breaking(n)));
    }
    MM.render();
  }
  function recompute() {
    state.diff = state.flipped ? diffGraphs(MM.graph, state.other) : diffGraphs(state.other, MM.graph);
    MM.compareGraph = state.flipped ? { schema: COMPARE_SCHEMA, otherIs: 'newer', graph: state.other } : state.other;
    paint();
    drawBar();
  }
  function startCompare(other, name, otherIsNewer) {
    state.other = other; state.name = name || ''; state.flipped = !!otherIsNewer;
    recompute();
    const d = state.diff;
    MM.toast(d.counts.total
      ? NPDevI18n.t('modelmap.diff.started', 'Comparing with {name}: {count} change(s), suggested bump: {bump}', { name: otherName(), count: d.counts.total, bump: bumpWord(d.bump) })
      : NPDevI18n.t('modelmap.diff.noChanges', 'No differences between the two models.'));
  }
  function stopCompare() {
    clearDecor();
    state.other = null; state.diff = null; state.flipped = false; state.name = '';
    MM.compareGraph = null;
    drawBar();
    MM.render();
  }

  const css = document.createElement('style');
  css.setAttribute('data-mm-transient', '');
  css.textContent = '.mmd-bar{display:inline-flex;flex-wrap:wrap;gap:6px;align-items:center;padding:2px 8px;border:1px solid #e0b252;background:#fff6e0;border-radius:6px;font-size:12px}'
    + '.mmd-report{font-size:13px;line-height:1.45}.mmd-report h3{margin:16px 0 4px;font-size:14px}.mmd-report h4{margin:10px 0 2px;font-size:12px;color:#6b7280;text-transform:uppercase;letter-spacing:.05em}'
    + '.mmd-sum{font-weight:600}.mmd-stats{border-collapse:collapse;margin:6px 0;width:auto;min-width:420px}.mmd-stats td,.mmd-stats th{border:1px solid #e3e5ea;padding:3px 10px;text-align:right}'
    + '.mmd-stats th:first-child,.mmd-stats td:first-child{text-align:left}.mmd-stats th{background:#f7f8fa;font-weight:600}'
    + '.mmd-bump{padding:8px 12px;border-radius:8px;margin:8px 0;border:1px solid #d9dce3;background:#f7f8fa}'
    + '.mmd-bump.major{border-color:#e6a39b;background:#fdf1ef}.mmd-bump.minor{border-color:#9fd3b4;background:#effaf3}.mmd-bump.patch{border-color:#e0b252;background:#fff6e0}'
    + '.mmd-list{margin:2px 0 8px 22px;padding:0}.mmd-list li{margin:2px 0}.mmd-det{font-family:Consolas,monospace;font-size:11px;color:#555;word-break:break-all}'
    + '.mmd-tag{display:inline-block;font-size:10px;font-weight:700;text-transform:uppercase;border-radius:4px;padding:0 5px;margin-right:6px;color:#fff}'
    + '.mmd-tag.breaking{background:#c0392b}.mmd-tag.additive{background:#2e8b57}.mmd-tag.changed{background:#d98200}'
    + '.mmd-packname{border-bottom:1px solid #e3e5ea;padding-bottom:2px}';
  document.head.appendChild(css);

  function drawBar() {
    const host = $('moreViews');
    let bar = $('diffBar');
    if (!state.diff) { if (bar) bar.remove(); return; }
    if (!bar) {
      bar = document.createElement('span');
      bar.id = 'diffBar'; bar.className = 'mmd-bar';
      bar.addEventListener('click', e => {
        const b = e.target.closest('button[data-mmd]');
        if (!b) return;
        if (b.dataset.mmd === 'report') openReport();
        else if (b.dataset.mmd === 'swap') { state.flipped = !state.flipped; recompute(); }
        else if (b.dataset.mmd === 'stop') stopCompare();
      });
      host.appendChild(bar);
    }
    const d = state.diff, s = sides();
    bar.innerHTML = '<span class="mmd-sum">' + esc(NPDevI18n.t('modelmap.diff.barSummary',
      'Older: {older} · Newer: {newer} · concepts: {added} added, {removed} removed, {changed} changed · {breaking} breaking · suggested bump: {bump}',
      { older: s.older, newer: s.newer, added: d.stats.concepts.added, removed: d.stats.concepts.removed, changed: d.stats.concepts.changed, breaking: d.counts.breaking, bump: bumpWord(d.bump) })) + '</span>'
      + '<button type="button" id="bDiffReport" data-mmd="report">' + esc(NPDevI18n.t('modelmap.diff.report', 'Report')) + '</button>'
      + '<button type="button" id="bDiffSwap" data-mmd="swap">' + esc(NPDevI18n.t('modelmap.diff.swap', 'Swap')) + '</button>'
      + '<button type="button" id="bDiffStop" data-mmd="stop">' + esc(NPDevI18n.t('modelmap.diff.stop', 'Stop comparing')) + '</button>';
  }

  // ---- the report
  const packKey = c => (c.pack == null ? '\u0001' : c.pack);
  function groupHtml(items, showLevel) {
    const packs = new Map();
    for (const c of items) {
      const pk = packKey(c);
      if (!packs.has(pk)) packs.set(pk, new Map());
      const cm = packs.get(pk), ck = c.concept || '';
      if (!cm.has(ck)) cm.set(ck, []);
      cm.get(ck).push(c);
    }
    let html = '';
    for (const pk of [...packs.keys()].sort((a, b) => (a === b ? 0 : a === '\u0001' ? 1 : b === '\u0001' ? -1 : byText(a, b)))) {
      const heading = pk === '\u0001' ? NPDevI18n.t('modelmap.diff.modelWide', 'Whole model') : MM.packName(pk);
      html += '<h3 class="mmd-packname">' + esc(heading) + '</h3>';
      const cm = packs.get(pk);
      for (const ck of [...cm.keys()].sort(byText)) {
        if (ck) {
          html += '<div>' + (MM.concepts[ck]
            ? '<button type="button" class="chip" data-mmd="select" data-concept="' + esc(ck) + '">' + esc(short(ck)) + '</button>'
            : '<span class="chip">' + esc(short(ck)) + '</span>') + '</div>';
        }
        html += '<ul class="mmd-list">' + cm.get(ck).map(c => '<li>' + (showLevel ? '<span class="mmd-tag ' + c.level + '">' + esc(levelWord(c.level)) + '</span>' : '')
          + esc(describe(c)) + (DETAIL.has(c.code) && (c.from != null || c.to != null)
            ? '<div class="mmd-det">' + esc(NPDevI18n.t('modelmap.diff.fromTo', '{from} → {to}', { from: val(c.from), to: val(c.to) })) + '</div>' : '') + '</li>').join('') + '</ul>';
      }
    }
    return html;
  }
  function statsHtml(d) {
    const rows = ['concepts', 'packs', 'fields', 'flows', 'events', 'roles', 'inbound'];
    const label = {
      concepts: NPDevI18n.t('modelmap.diff.rowConcepts', 'Concepts'), packs: NPDevI18n.t('modelmap.diff.rowPacks', 'Packs'),
      fields: NPDevI18n.t('modelmap.diff.rowFields', 'Fields'), flows: NPDevI18n.t('modelmap.diff.rowFlows', 'Processes'),
      events: NPDevI18n.t('modelmap.diff.rowEvents', 'Events'), roles: NPDevI18n.t('modelmap.diff.rowRoles', 'Roles'),
      inbound: NPDevI18n.t('modelmap.diff.rowInbound', 'Inbound doors'),
    };
    return '<table class="mmd-stats"><tr><th></th><th>' + esc(NPDevI18n.t('modelmap.diff.colAdded', 'Added')) + '</th><th>' + esc(NPDevI18n.t('modelmap.diff.colRemoved', 'Removed'))
      + '</th><th>' + esc(NPDevI18n.t('modelmap.diff.colChanged', 'Changed')) + '</th></tr>'
      + rows.filter(r => d.stats[r]).map(r => { const s = d.stats[r]; return '<tr data-row="' + r + '"><td>' + esc(label[r]) + '</td><td>' + s.added + '</td><td>' + s.removed + '</td><td>' + s.changed + '</td></tr>'; }).join('') + '</table>';
  }
  function bumpHtml(d) {
    const text = d.bump === 'major' ? NPDevI18n.t('modelmap.diff.bumpMajor', 'Suggested version bump: major. Breaking changes were found. This is only a suggestion: you know who depends on this model.')
      : d.bump === 'minor' ? NPDevI18n.t('modelmap.diff.bumpMinor', 'Suggested version bump: minor. Only additions and loosened rules were found. This is only a suggestion: you know who depends on this model.')
        : d.bump === 'patch' ? NPDevI18n.t('modelmap.diff.bumpPatch', 'Suggested version bump: patch. Only small differences were found. This is only a suggestion: you know who depends on this model.')
          : NPDevI18n.t('modelmap.diff.bumpNone', 'No version bump needed: the two models do not differ in anything this comparison looks at.');
    return '<div class="mmd-bump ' + d.bump + '" id="diffBump" data-bump="' + d.bump + '">' + esc(text) + '</div>';
  }
  function reportHtml() {
    const d = state.diff, s = sides();
    const vars = (g, name) => ({ name, namespace: val(g.namespace), version: val(g.version), digest: val(g.digest) });
    const breaking = d.changes.filter(c => c.level === 'breaking'), rest = d.changes.filter(c => c.level !== 'breaking');
    let html = '<div class="mmd-report">'
      + '<p><button type="button" id="bDiffDownload" data-mmd="download">' + esc(NPDevI18n.t('modelmap.diff.download', 'Download report (JSON)')) + '</button></p>'
      + '<p id="diffSides">' + esc(NPDevI18n.t('modelmap.diff.sideOlder', 'Older: {name} (model {namespace} {version}, digest {digest})', vars(d.older, s.older))) + '<br>'
      + esc(NPDevI18n.t('modelmap.diff.sideNewer', 'Newer: {name} (model {namespace} {version}, digest {digest})', vars(d.newer, s.newer))) + '</p>'
      + bumpHtml(d) + statsHtml(d);
    if (!d.changes.length) return html + '<p>' + esc(NPDevI18n.t('modelmap.diff.noChangesReport', 'Nothing differs.')) + '</p></div>';
    if (breaking.length) html += '<h2 id="diffBreaking">' + esc(NPDevI18n.t('modelmap.diff.sectionBreaking', 'Breaking changes ({count})', { count: breaking.length })) + '</h2>' + groupHtml(breaking, false);
    if (rest.length) html += '<h2 id="diffOther">' + esc(NPDevI18n.t('modelmap.diff.sectionOther', 'Other changes ({count})', { count: rest.length })) + '</h2>' + groupHtml(rest, true);
    return html + '</div>';
  }
  function openReport() {
    if (!state.diff) return;
    MM.openOverlay(NPDevI18n.t('modelmap.diff.reportTitle', 'Comparison of two versions'), async () => reportHtml());
  }
  function reportJson() {
    const d = state.diff;
    const side = (g, current) => Object.assign({}, g, { current, file: current ? null : (state.name || null) });
    return Object.assign({}, d, { older: side(d.older, state.flipped), newer: side(d.newer, !state.flipped) });
  }
  $('ovBody').addEventListener('click', e => { // delegated: the overlay body is rebuilt every time it opens
    const b = e.target.closest('button[data-mmd]');
    if (!b || !b.closest('.mmd-report')) return;
    if (b.dataset.mmd === 'select') MM.select(b.dataset.concept);
    else if (b.dataset.mmd === 'download') MM.download(MM.fileStem() + '.diff.json', JSON.stringify(reportJson(), null, 1), 'application/json');
  });

  // ---- the Compare button and the file chooser
  const input = document.createElement('input');
  input.type = 'file'; input.id = 'diffFile'; input.hidden = true;
  input.accept = '.json,.html,.htm,application/json,text/html';
  input.setAttribute('data-mm-transient', '');
  document.body.appendChild(input);
  input.addEventListener('change', async () => {
    const file = input.files[0];
    if (!file) return;
    try { startCompare(await readGraphFile(file), file.name); }
    catch (err) { MM.toast(NPDevI18n.t('modelmap.diff.badFile', 'That file cannot be compared: {reason}', { reason: err.message })); }
    input.value = '';
  });
  MM.addView({
    id: 'compare',
    label: NPDevI18n.t('modelmap.diff.button', 'Compare'),
    title: NPDevI18n.t('modelmap.diff.buttonHint', 'Compare this model with another version of it: a model-graph.json or a page saved with Share as page'),
    open: () => input.click(),
  });
  MM.versionDiff = { diffGraphs, describe, get state() { return state; } };
  // Hook (REG-370), the twin of window.NPDevGraphSource in model-map.js: a published viewer may define
  // window.NPDevCompareSource, an async function returning {graph, name, otherIsNewer} (or null for "nothing to compare"),
  // and the page opens straight into the comparison -- the public pack pages compare each version with the previous one.
  MM.onReady(async () => {
    if (typeof window.NPDevCompareSource === 'function') {
      try {
        const other = await window.NPDevCompareSource();
        if (other) startCompare(checkGraph(other.graph), other.name || '', other.otherIsNewer === true);
      } catch (err) { MM.toast(NPDevI18n.t('modelmap.diff.badFile', 'That file cannot be compared: {reason}', { reason: err.message })); }
      return;
    }
    if (typeof COMPARE_GRAPH === 'undefined' || !COMPARE_GRAPH) return; // eslint-disable-line no-undef
    try { // eslint-disable-next-line no-undef
      const wrapped = COMPARE_GRAPH.schema === COMPARE_SCHEMA; // eslint-disable-line no-undef
      startCompare(checkGraph(wrapped ? COMPARE_GRAPH.graph : COMPARE_GRAPH), '', wrapped && COMPARE_GRAPH.otherIs === 'newer'); // eslint-disable-line no-undef
    }
    catch (err) { MM.toast(NPDevI18n.t('modelmap.diff.badFile', 'That file cannot be compared: {reason}', { reason: err.message })); }
  });
})();
