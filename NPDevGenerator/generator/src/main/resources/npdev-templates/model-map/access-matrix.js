/* NPDev model map, extra view: role x concept access matrix. Emitted by ModelMapEmitter to
 * static/npdev-model-map/access-matrix.js. Uses window.NPDevModelMap (model-map.js) and never the network, so it works
 * in app mode and in a shared standalone page alike.
 *
 * What an access expression means at runtime (read from the sources, not guessed):
 *  - read, write and delete are ROW rules. An absent or blank rule holds no row back:
 *    ConfiguredConceptGatewaySemanticPolicy.isRowReadable (NPDevKernel/kernel/.../concepts, line 492) and isRowWritable (line 536).
 *  - an absent delete rule falls back to the write rule: same class, isRowDeletable (line 568);
 *    docs/reference/ROW_LEVEL_AUTHORIZATION.md, the delete table. The literal rules true and false are allowed (same document).
 *  - a rule is evaluated as written against the caller roles (UserScopedExpressions.evaluate, line 92), so ADMIN is no bypass:
 *    it passes only where the rule names it (ROW_LEVEL_AUTHORIZATION.md, no ADMIN bypass). Role names compare case-insensitively
 *    (UserScopedExpressions line 99). Seeding is the one bypass (the same policy class, lines 489, 533, 571).
 *  - which roles may use a concept at all is a separate coarse grant per concept and operation, written to dev.permissions.json
 *    by RuntimeApiEmitter.generatePermissionManifest (line 509 on). The graph does not carry it, so this page cannot show it.
 *  - a sensitive field is left out of reads unless the field has a read rule of its own (the same policy class, line 142).
 *
 * Seriation. Every row is a vector over the roles: weight 2 for all rows, 1 for some rows, summed over read, write and delete.
 * Rows: a short path through those vectors. Start at the heaviest row, always step to the most similar row not yet visited
 * (sum of absolute differences), then undo detours with 2-opt (reverse a stretch while the path gets shorter). Columns: each
 * role takes the weighted mean position of the rows that use it, which gathers the marks along a diagonal. Ties go by name, so
 * the same input always gives the same order. Rows and columns that use nothing go last, by name.
 */
(function () {
  'use strict';
  const M = window.NPDevModelMap;
  if (!M) return;
  const { esc } = M;
  const OPS = ['read', 'write', 'del'];
  const LETTER = { read: 'R', write: 'W', del: 'D' };
  const NAMED = /contains\('[A-Za-z0-9_]+'\)/;
  const WEIGHT = { all: 2, cond: 1 };
  const by = (a, b) => (a < b ? -1 : a > b ? 1 : 0);
  const blank = s => s == null || String(s).trim() === '';
  const at = (k, v) => ` ${k}="${esc(v)}"`;
  const $ = id => document.getElementById(id);
  let st = { pack: false, all: false }; // the two switches of the open view
  let cur = null;                       // what is on screen: {rows, roles, label, info, S}

  // a rule seen from the matrix: open (no rule), closed (false), or a rule naming roles and/or the row
  function ruleOf(raw, named, follows) {
    const e = blank(raw) ? '' : String(raw).trim();
    if (e === '' || e === 'true') return { kind: 'open', raw: e === '' ? null : e, follows };
    if (e === 'false') return { kind: 'closed', raw: e, follows };
    const roles = {};
    for (const [r, v] of Object.entries(named)) roles[r.toUpperCase()] = v;
    return { kind: 'rule', raw: e, roles, follows, free: e.split('||').some(p => !NAMED.test(p) && p.trim() !== '') };
  }
  // all | cond | row (the rule does not name this role, but a branch of it is judged on the row or the user) | open | none
  function stateOf(rule, role) {
    if (rule.kind === 'open') return 'open';
    if (rule.kind === 'closed') return 'none';
    return rule.roles[role] || (rule.free ? 'row' : 'none');
  }
  function token(state, op) {
    const L = LETTER[op];
    return state === 'all' ? L : state === 'cond' ? L.toLowerCase() + '*' : state === 'row' ? L.toLowerCase() + '?' : state === 'open' ? '(' + L + ')' : '';
  }

  function tour(names, vecs) {
    const sum = vecs.map(v => v.reduce((t, x) => t + x, 0)), byName = (x, y) => by(names[x], names[y]);
    const all = names.map((_, i) => i).sort(byName), used = all.filter(i => sum[i] > 0), idle = all.filter(i => sum[i] === 0);
    const m = used.length;
    if (m < 3) return [...used, ...idle];
    const D = used.map(a => Int32Array.from(used, b => vecs[a].reduce((t, x, j) => t + Math.abs(x - vecs[b][j]), 0)));
    let at = 0;
    used.forEach((u, i) => { if (sum[u] > sum[used[at]]) at = i; });
    const path = [at], left = new Set(used.map((_, i) => i)); left.delete(at);
    while (left.size) {
      const last = D[path[path.length - 1]]; // the set keeps ascending order, so the first of equal distances (by name) wins
      let next = -1;
      for (const j of left) if (next < 0 || last[j] < last[next]) next = j;
      path.push(next); left.delete(next);
    }
    for (let again = true, pass = 0; again && pass < 40 && m <= 600; pass++) {
      again = false;
      for (let i = 0; i < m - 1; i++) {
        for (let j = i + 1; j < m; j++) {
          const was = (i ? D[path[i - 1]][path[i]] : 0) + (j < m - 1 ? D[path[j]][path[j + 1]] : 0);
          const now = (i ? D[path[i - 1]][path[j]] : 0) + (j < m - 1 ? D[path[i]][path[j + 1]] : 0);
          if (now < was) { path.splice(i, j - i + 1, ...path.slice(i, j + 1).reverse()); again = true; }
        }
      }
    }
    return [...path.map(i => used[i]), ...idle];
  }

  function model() {
    const C = M.concepts, names = (st.all ? M.ids : M.visibleIds()).slice();
    const label = new Map(); // upper-case role -> spelling
    M.graph.roles.forEach(r => label.set(r.toUpperCase(), r));
    const info = {};
    for (const n of names) {
      const c = C[n], a = c.raw.access;
      const rules = { read: ruleOf(a.read, c.read), write: ruleOf(a.write, c.write),
        del: blank(a.delete) ? ruleOf(a.write, c.write, !blank(a.write)) : ruleOf(a.delete, c.del) };
      for (const k of OPS) for (const r of Object.keys(rules[k].roles || {})) if (!label.has(r)) label.set(r, r);
      info[n] = { rules, sens: c.raw.fields.filter(f => f.sensitive).map(f => f.name) };
    }
    const all = [...label.keys()].sort(by);
    const states = {}; // concept -> per role [read, write, del] states
    for (const n of names) states[n] = all.map(r => OPS.map(k => stateOf(info[n].rules[k], r)));
    const W = names.map(n => all.map((r, j) => states[n][j].reduce((s, x) => s + (WEIGHT[x] || 0), 0)));
    const ro = tour(names, W), pos = [];
    ro.forEach((r, i) => { pos[r] = i; });
    const centre = j => { let s = 0, t = 0; W.forEach((row, r) => { s += row[j] * pos[r]; t += row[j]; }); return t ? s / t : Infinity; };
    const co = all.map((_, j) => j).sort((a, b) => Math.round(centre(a) * 1e6) - Math.round(centre(b) * 1e6) || by(all[a], all[b]));
    const S = {}; // the same, in column order
    for (const n of names) S[n] = co.map(j => states[n][j]);
    let rows = ro.map(i => names[i]);
    if (st.pack) { // grouped by pack: packs in map order, each keeping its seriated order
      const packs = Object.keys(M.packs);
      const rank = n => { const i = packs.indexOf(C[n].pack); return i < 0 ? packs.length : i; };
      rows = rows.map((n, i) => ({ n, i })).sort((a, b) => rank(a.n) - rank(b.n) || a.i - b.i).map(x => x.n);
    }
    return { rows, roles: co.map(j => all[j]), label, info, S, grouped: st.pack };
  }

  const words = () => ({
    op: { read: NPDevI18n.t('modelmap.access.opRead', 'Read'), write: NPDevI18n.t('modelmap.access.opWrite', 'Write'), del: NPDevI18n.t('modelmap.access.opDelete', 'Delete') },
    state: { all: NPDevI18n.t('modelmap.access.stateAll', 'all rows'), cond: NPDevI18n.t('modelmap.access.stateCond', 'some rows'),
      row: NPDevI18n.t('modelmap.access.stateRow', 'decided by the row or the user'), open: NPDevI18n.t('modelmap.access.stateOpen', 'no rule'),
      none: NPDevI18n.t('modelmap.access.stateNone', 'no access') },
  });
  function ruleText(rule) {
    if (rule.raw === null) return NPDevI18n.t('modelmap.access.tipOpen', 'no rule');
    return rule.follows ? NPDevI18n.t('modelmap.access.tipFollows', '{rule} (a delete follows the write rule)', { rule: rule.raw }) : rule.raw;
  }
  // one line per operation: the rule as written (or what stands in for it)
  const tipLines = (m, name, W) => OPS.map(k => NPDevI18n.t('modelmap.access.tipLine', '{op}: {rule}', { op: W.op[k], rule: ruleText(m.info[name].rules[k]) }));

  function table(m) {
    const C = M.concepts, W = words(), aria = new Map();
    const label = r => m.label.get(r);
    let h = `<table class="amt"><caption class="sr">${esc(NPDevI18n.t('modelmap.access.buttonHint', 'Which role may read, write and delete which concept'))}</caption><thead><tr>`
      + `<th scope="col" class="c0">${esc(NPDevI18n.t('modelmap.access.colConcept', 'Concept'))}</th>`
      + `<th scope="col" class="cx">${esc(NPDevI18n.t('modelmap.access.colNoRole', 'Rule without a role'))}</th>`;
    for (const r of m.roles) {
      const tip = NPDevI18n.t('modelmap.access.roleTip', 'Highlight {role} on the map', { role: label(r) });
      h += `<th scope="col" class="rh"><button data-am="role"${at('data-v', label(r))}${at('title', tip)}>${esc(label(r))}</button></th>`;
    }
    h += '</tr></thead><tbody>';
    let group = null;
    for (const n of m.rows) {
      const c = C[n], I = m.info[n];
      if (m.grouped && c.pack !== group) {
        group = c.pack;
        const size = m.rows.filter(x => C[x].pack === group).length;
        h += `<tr class="gh"><th scope="rowgroup" class="c0">${swatch(group)}${esc(M.packName(group))} <span class="amPk">${size}</span></th><td colspan="${m.roles.length + 1}"></td></tr>`;
      }
      const sens = I.sens.length ? `<span class="lock"${at('title', NPDevI18n.t('modelmap.access.sensTip', 'Sensitive fields: {fields}. The platform leaves them out of reads unless the field has a read rule of its own, which this page does not show.', { fields: I.sens.join(', ') }))}>🔒</span>` : '';
      const tip = NPDevI18n.t('modelmap.access.conceptTip', 'Show {name} on the map', { name: n });
      h += `<tr${at('data-c', n)}><th scope="row" class="c0">${m.grouped ? '' : swatch(c.pack)}<button class="ch" data-am="concept"${at('data-v', n)}${at('title', tip)}>${esc(c.label)}</button>${sens}`
        + `${m.grouped ? '' : `<span class="amPk">${esc(M.packName(c.pack))}</span>`}</th>`;
      const free = OPS.filter(k => I.rules[k].kind === 'rule' && !Object.keys(I.rules[k].roles).length);
      const lines = tipLines(m, n, W);
      h += free.length ? `<td class="cx x"${at('title', free.map(k => lines[OPS.indexOf(k)]).join('\n'))}>${free.map(k => `<i class="o row">${esc(token('row', k))}</i>`).join('')}</td>` : '<td class="cx"></td>';
      for (const s of m.S[n]) h += cell(s, I, W, aria);
      h += '</tr>';
    }
    return h + '</tbody></table>';
  }
  const swatch = pack => `<span class="sw"${at('style', 'background:' + ((M.packs[pack] || {}).color || '#999'))}></span>`;
  function cell(s, I, W, aria) {
    if (s.every(x => x === 'none')) return '<td class="z"></td>';
    const key = s.join();
    if (!aria.has(key)) aria.set(key, NPDevI18n.t('modelmap.access.ariaCell', 'read: {read}; write: {write}; delete: {del}', { read: W.state[s[0]], write: W.state[s[1]], del: W.state[s[2]] }));
    const reads = I.sens.length && s[0] !== 'none';
    return `<td class="m"${at('aria-label', aria.get(key))}>${s.map((x, i) => `<i class="o ${x}${i === 0 && reads ? ' sn' : ''}">${esc(x === 'none' ? '·' : token(x, OPS[i]))}</i>`).join('')}</td>`;
  }

  const counts = m => NPDevI18n.t('modelmap.access.summary', '{concepts} concepts × {roles} roles', { concepts: m.rows.length, roles: m.roles.length });
  function shell() {
    cur = model();
    const lg = [
      ['all', 'R', NPDevI18n.t('modelmap.access.legendAll', 'the rule names the role: every row')],
      ['cond', 'r*', NPDevI18n.t('modelmap.access.legendCond', 'the rule names the role with a condition: only some rows')],
      ['row', 'r?', NPDevI18n.t('modelmap.access.legendRow', 'the rule names no role, so it is judged on the row or the user: see the hint')],
      ['open', '(R)', NPDevI18n.t('modelmap.access.legendOpen', 'no rule: no row is held back by a row rule. What each role may do with the concept at all is set apart, by the concept permissions of the role, which this page does not show')],
      ['none', '·', NPDevI18n.t('modelmap.access.legendNone', 'the rule does not name the role')],
      ['all sn', 'R', NPDevI18n.t('modelmap.access.legendSens', 'underlined in red: the concept has sensitive fields')],
    ];
    return `<div class="am"><style>${CSS}</style><div class="amBar">`
      + `<label><input type="radio" name="amOrder" value="seriated" checked> <span>${esc(NPDevI18n.t('modelmap.access.orderSeriated', 'Similar access together'))}</span></label>`
      + `<label><input type="radio" name="amOrder" value="pack"> <span>${esc(NPDevI18n.t('modelmap.access.orderPack', 'Grouped by pack'))}</span></label>`
      + `<label><input type="checkbox" id="amAll"> <span>${esc(NPDevI18n.t('modelmap.access.includeAll', 'Include concepts hidden on the map'))}</span></label>`
      + `<span id="amCount" class="help">${esc(counts(cur))}</span>`
      + `<button id="amCsv" data-am="csv">${esc(NPDevI18n.t('modelmap.access.csv', 'Download CSV'))}</button></div>`
      + `<div class="amLg"><span class="k">${esc(NPDevI18n.t('modelmap.access.legendLetters', 'R read · W write · D delete, the same letters in every language'))}</span>`
      + lg.map(([cls, sample, text]) => `<span class="k"><i class="o ${cls}">${esc(sample)}</i> ${esc(text)}</span>`).join('') + '</div>'
      + `<div class="help">${esc(NPDevI18n.t('modelmap.access.noteAdmin', 'No role escapes a rule: ADMIN gets through only where the rule names ADMIN.'))} `
      + `${esc(NPDevI18n.t('modelmap.access.noteDelete', 'A delete with no rule of its own follows the write rule.'))}</div>`
      + `<div id="amWrap">${table(cur)}</div></div>`;
  }
  function redraw() {
    cur = model();
    $('amWrap').innerHTML = table(cur);
    $('amCount').textContent = counts(cur);
  }

  function csv() {
    const q = v => (/[",\r\n]/.test(v) ? '"' + v.replace(/"/g, '""') + '"' : v);
    const head = [NPDevI18n.t('modelmap.access.colConcept', 'Concept'), NPDevI18n.t('modelmap.access.colPack', 'Pack'), ...cur.roles.map(r => cur.label.get(r))];
    const lines = [head, ...cur.rows.map(n => [n, M.concepts[n].pack, ...cur.S[n].map(s => s.map((x, i) => token(x, OPS[i])).join(''))])];
    M.download(M.fileStem() + '.access.csv', '﻿' + lines.map(l => l.map(q).join(',')).join('\r\n') + '\r\n', 'text/csv');
  }

  const body = $('ovBody');
  const inView = el => !!(el && el.closest && el.closest('.am'));
  body.addEventListener('click', e => {
    const b = e.target.closest ? e.target.closest('[data-am]') : null;
    if (!inView(b)) return;
    if (b.dataset.am === 'role') M.setFilter('role:' + b.dataset.v, 'dim');
    else if (b.dataset.am === 'concept') M.select(b.dataset.v);
    else if (b.dataset.am === 'csv') csv();
  });
  body.addEventListener('change', e => {
    if (!inView(e.target)) return;
    if (e.target.name === 'amOrder') st.pack = e.target.value === 'pack';
    else if (e.target.id === 'amAll') st.all = e.target.checked;
    else return;
    redraw();
  });
  // the hint of a cell is made when the pointer first reaches it: a big model has thousands of cells and the same rules on each row
  body.addEventListener('mouseover', e => {
    const td = e.target.closest ? e.target.closest('td.m, td.z') : null;
    if (!td || !inView(td) || td.title || !cur) return;
    const n = td.parentNode.dataset.c, role = cur.roles[td.cellIndex - 2];
    td.title = [NPDevI18n.t('modelmap.access.tipHead', '{concept} · {role}', { concept: n, role: cur.label.get(role) }), ...tipLines(cur, n, words())].join('\n');
  });

  const CSS = '.am{font-size:12px;display:flex;flex-direction:column;height:100%}.amBar{display:flex;gap:6px 16px;align-items:center;flex-wrap:wrap;margin-bottom:6px}'
    + '.amBar label{display:inline-flex;gap:4px;align-items:center}.amBar #amCsv{margin-left:auto}'
    + '.amLg{display:flex;gap:3px 16px;flex-wrap:wrap;color:var(--muted);font-size:11px;margin:4px 0}.amLg .k{display:inline-flex;align-items:center;gap:4px}'
    + '#amWrap{overflow:auto;flex:1 1 auto;min-height:160px;border:1px solid var(--line);margin-top:6px}'
    + '.amt{border-collapse:separate;border-spacing:0;width:auto}.amt th,.amt td{background:#fff;border-bottom:1px solid #eee;border-right:1px solid #f1f2f5;padding:1px 2px}'
    + '.amt thead th{position:sticky;top:0;z-index:2;background:var(--panel);border-bottom:1px solid var(--line)}'
    + '.amt .c0{position:sticky;left:0;z-index:1;width:250px;min-width:250px;max-width:250px;text-align:left;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;border-right:1px solid var(--line)}'
    + '.amt .cx{position:sticky;left:250px;z-index:1;width:64px;min-width:64px;text-align:center;border-right:2px solid var(--line);font-size:11px}.amt thead .c0,.amt thead .cx{z-index:3;white-space:normal}'
    + '.amt td{text-align:center;white-space:nowrap;font:11px Consolas,monospace;height:22px}.amt td.z::after{content:"·";color:#d0d3da}'
    + '.amt tbody tr:hover td,.amt tbody tr:hover th{background:#f1f5fd}.amt tr.gh th,.amt tr.gh td{background:var(--panel);font-weight:700}'
    + '.amt th.rh{height:150px;min-width:68px;vertical-align:bottom;padding:2px 0}'
    + '.amt th.rh button{writing-mode:vertical-rl;transform:rotate(180deg);border:0;background:none;font-size:11px;padding:4px 2px;max-height:146px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}'
    + '.amt button.ch{border:0;background:none;padding:2px 3px;max-width:128px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;vertical-align:middle;text-align:left}'
    + '.amPk{color:var(--muted);font-size:10px;margin-left:5px}.amt .lock{font-size:10px;margin-left:3px}.amt .sw{margin-right:4px;vertical-align:middle}'
    + '.o{display:inline-block;width:2em;text-align:center;font-style:normal;border-radius:3px;line-height:1.5;font-family:Consolas,monospace;font-size:11px}'
    + '.o.all{background:#cfe0ff;color:#102a52;font-weight:700}.o.cond{background:#e8f0ff;color:#234}'
    + '.o.row{background:repeating-linear-gradient(45deg,#fff0b8,#fff0b8 3px,#fff 3px,#fff 6px);color:#5a4a00}'
    + '.o.open{color:#6b7280;outline:1px dashed #b9bec9;outline-offset:-1px}.o.none{color:#c4c8d0}.amLg .o.none{color:#6b7280}'
    + '.o.sn{text-decoration:underline;text-decoration-color:var(--hot);text-decoration-thickness:2px;text-underline-offset:2px}'
    + '.sr{position:absolute;width:1px;height:1px;overflow:hidden;clip:rect(0 0 0 0);white-space:nowrap}';

  M.addView({
    id: 'access',
    label: NPDevI18n.t('modelmap.access.button', 'Access matrix'),
    title: NPDevI18n.t('modelmap.access.buttonHint', 'Which role may read, write and delete which concept'),
    open() {
      st = { pack: false, all: false };
      return M.openOverlay(NPDevI18n.t('modelmap.access.button', 'Access matrix'), async () => shell());
    },
  });
})();
