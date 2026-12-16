/* NPDev model map, extra view: "Tables". Emitted by ModelMapEmitter to static/npdev-model-map/table-view.js.
 * Uses window.NPDevModelMap (model-map.js) and never the network, so it works in app mode and in a shared standalone page alike.
 *
 * It answers "how does this concept become a table?": for every concept the PHYSICAL table name, and for every field the
 * physical column, the logical type, the rules (primary key, required, unique, sensitive) and the table it points to. The names
 * are in the graph (concepts[].table, fields[].column, fields[].refTable, written by ModelMapGraph rule R11 from
 * SqlIdentifierSupport, the call the runtime and the migrations make), so this view computes no name itself.
 *
 * What it does NOT show: the SQL type per database engine. Those types live in the runtime's dialect package (STOR-1); the view
 * shows the logical type and says so. Text reaches the page through esc() only.
 */
(function () {
  'use strict';
  const M = window.NPDevModelMap;
  if (!M) return;
  const { esc } = M;
  const by = (a, b) => (a < b ? -1 : a > b ? 1 : 0);
  const $ = id => document.getElementById(id);
  let current = null; // the concept on show (qualified name)
  let query = '';     // the text typed in the finder

  const label = c => (M.concepts[c.name] ? M.concepts[c.name].label : c.label || c.name);

  // The concepts that have a table (a graph written before this view existed has none), by table name, and who points at whom.
  function model() {
    const G = M.graph;
    const all = G ? G.concepts : [];
    const list = all.filter(c => typeof c.table === 'string' && c.table !== '');
    const byName = new Map(list.map(c => [c.name, c]));
    const used = new Map(); // concept name -> [{from: concept, field}]
    list.forEach(c => c.fields.forEach(f => {
      if (f.ref && f.refTable && byName.has(f.ref)) {
        if (!used.has(f.ref)) used.set(f.ref, []);
        used.get(f.ref).push({ from: c, field: f });
      }
    }));
    list.sort((a, b) => by(a.table, b.table) || by(a.name, b.name));
    return { total: all.length, list, byName, used };
  }

  function rulesOf(f) {
    const r = [];
    if (f.id) r.push(NPDevI18n.t('modelmap.tables.ruleKey', 'primary key'));
    if (f.required && !f.id) r.push(NPDevI18n.t('modelmap.tables.ruleRequired', 'required'));
    if (f.unique && !f.id) r.push(NPDevI18n.t('modelmap.tables.ruleUnique', 'unique'));
    if (f.sensitive) r.push(NPDevI18n.t('modelmap.tables.ruleSensitive', 'sensitive'));
    return r;
  }

  function listHtml(m) {
    const q = query.trim().toLowerCase();
    const shown = m.list.filter(c => !q || [c.table, label(c), ...c.fields.map(f => f.column || f.name)].some(s => String(s).toLowerCase().includes(q)));
    if (!shown.length) return `<li class="tvNone">${esc(NPDevI18n.t('modelmap.tables.noMatch', 'No table matches.'))}</li>`;
    return shown.map(c => `<li><button type="button" data-t="${esc(c.name)}"${c.name === current ? ' aria-current="true"' : ''}>`
      + `<code>${esc(c.table)}</code><span class="tvSub">${esc(label(c))}</span></button></li>`).join('');
  }

  function detailHtml(m, c) {
    const flags = [];
    if (c.softDelete) flags.push(NPDevI18n.t('modelmap.tables.softDelete', 'Soft delete'));
    if (c.temporal) flags.push(NPDevI18n.t('modelmap.tables.temporal', 'Effective-dated'));
    let h = `<h3 id="tvHead" tabindex="-1"><code>${esc(c.table)}</code></h3>`
      + `<p class="tvLine">${esc(NPDevI18n.t('modelmap.tables.conceptLine', 'Table of the concept {concept} ({pack})', { concept: label(c), pack: M.packName(c.pack) }))}`
      + flags.map(f => ` <span class="tvTag">${esc(f)}</span>`).join('')
      + ` <button type="button" class="tvLink" data-map="${esc(c.name)}">${esc(NPDevI18n.t('modelmap.tables.showOnMap', 'Show on the map'))}</button></p>`;

    h += `<h4>${esc(NPDevI18n.t('modelmap.tables.colsTitle', 'Columns ({count})', { count: c.fields.length }))}</h4>`;
    if (!c.fields.length) {
      h += `<p class="tvNone">${esc(NPDevI18n.t('modelmap.tables.noColumns', 'This concept declares no fields.'))}</p>`;
    } else {
      h += '<table class="tvTable"><thead><tr>'
        + `<th scope="col">${esc(NPDevI18n.t('modelmap.tables.colColumn', 'Column'))}</th>`
        + `<th scope="col">${esc(NPDevI18n.t('modelmap.tables.colType', 'Type'))}</th>`
        + `<th scope="col">${esc(NPDevI18n.t('modelmap.tables.colRules', 'Rules'))}</th>`
        + `<th scope="col">${esc(NPDevI18n.t('modelmap.tables.colPoints', 'Points to'))}</th></tr></thead><tbody>`
        + c.fields.map(f => {
          const col = f.column || f.name;
          const target = f.ref ? m.byName.get(f.ref) : null;
          const to = !f.ref ? ''
            : target && f.refTable
              ? `<button type="button" class="tvLink" data-go="${esc(f.ref)}"><code>${esc(f.refTable)}</code></button>`
              : esc(NPDevI18n.t('modelmap.tables.outside', '{name} (not in this model)', { name: M.short(f.ref) }));
          return `<tr><td><code>${esc(col)}</code>`
            + (col !== f.name ? `<div class="tvNote">${esc(NPDevI18n.t('modelmap.tables.fieldNamed', 'field {name}', { name: f.name }))}</div>` : '') + '</td>'
            + `<td>${esc(f.type || '')}` + (f.enumValues.length ? `<div class="tvNote">${esc(f.enumValues.join(' | '))}</div>` : '') + '</td>'
            + `<td>${esc(rulesOf(f).join(', '))}</td><td>${to}</td></tr>`;
        }).join('') + '</tbody></table>';
    }

    const used = m.used.get(c.name) || [];
    h += `<h4>${esc(NPDevI18n.t('modelmap.tables.usedTitle', 'Referenced by ({count})', { count: used.length }))}</h4>`;
    h += used.length
      ? '<ul class="tvUsed">' + used.map(u => `<li><button type="button" class="tvLink" data-go="${esc(u.from.name)}"><code>${esc(u.from.table)}.${esc(u.field.column || u.field.name)}</code></button></li>`).join('') + '</ul>'
      : `<p class="tvNone">${esc(NPDevI18n.t('modelmap.tables.unused', 'No other table points to this one.'))}</p>`;
    return h + `<p class="tvNote">${esc(NPDevI18n.t('modelmap.tables.note', 'Only the columns of the fields the model declares are listed; the platform may add bookkeeping columns of its own. The type shown is the logical one: each database engine stores it with its own SQL type.'))}</p>`;
  }

  function body(m) {
    if (!m.list.length) {
      return `<p>${esc(m.total
        ? NPDevI18n.t('modelmap.tables.missing', 'This graph was written before the Tables view existed: generate the app again to see it.')
        : NPDevI18n.t('modelmap.tables.empty', 'This model declares no concept, so it has no table.'))}</p>`;
    }
    if (!current || !m.byName.has(current)) current = m.list[0].name;
    return CSS_TAG + '<div class="tv"><div class="tvBar">'
      + `<label for="tvQ">${esc(NPDevI18n.t('modelmap.tables.find', 'Find a table'))}</label> <input id="tvQ" type="search" autocomplete="off" value="${esc(query)}"></div>`
      + '<div class="tvCols">'
      + `<div class="tvListBox" role="group" aria-label="${esc(NPDevI18n.t('modelmap.tables.listLabel', 'Tables'))}"><ul class="tvList" id="tvList">${listHtml(m)}</ul></div>`
      + `<div class="tvDetail" id="tvDetail">${detailHtml(m, m.byName.get(current))}</div></div></div>`;
  }

  // Wire what body() drew. Choosing a table repaints only the detail, so the focus stays on the list button that was used;
  // following a link inside the detail moves the focus to the new table's heading, because the link it was on is gone.
  function wire(m) {
    const q = $('tvQ'), list = $('tvList'), det = $('tvDetail');
    function show(name, focusHead) {
      if (!m.byName.has(name)) return;
      current = name;
      list.querySelectorAll('button[data-t]').forEach(b => { if (b.dataset.t === name) b.setAttribute('aria-current', 'true'); else b.removeAttribute('aria-current'); });
      det.innerHTML = detailHtml(m, m.byName.get(name));
      wireDetail();
      if (focusHead) $('tvHead').focus();
      const on = list.querySelector('[aria-current]');
      if (on) on.scrollIntoView({ block: 'nearest' });
    }
    function wireDetail() {
      det.querySelectorAll('button[data-go]').forEach(b => { b.onclick = () => show(b.dataset.go, true); });
      det.querySelectorAll('button[data-map]').forEach(b => { b.onclick = () => M.select(b.dataset.map); });
    }
    list.onclick = e => { const b = e.target.closest('button[data-t]'); if (b) show(b.dataset.t, false); };
    q.oninput = () => { query = q.value; list.innerHTML = listHtml(m); };
    wireDetail();
    const on = list.querySelector('[aria-current]');
    if (on) on.scrollIntoView({ block: 'nearest' });
  }

  async function open(conceptId) {
    if (conceptId) current = conceptId;
    const m = model();
    await M.openOverlay(NPDevI18n.t('modelmap.tables.button', 'Tables'), async () => body(m));
    if (m.list.length && $('tvQ')) wire(m);
  }

  const CSS_TAG = '<style>.tv{font-size:13px}.tvBar{display:flex;gap:6px;align-items:center;margin-bottom:8px}'
    + '.tvCols{display:grid;grid-template-columns:minmax(11em,17em) minmax(0,1fr);gap:14px;align-items:start}'
    + '.tvListBox{max-height:60vh;overflow:auto;border:1px solid var(--line);border-radius:6px}'
    + '.tvList{list-style:none;margin:0;padding:0}'
    + '.tvList button{display:block;width:100%;text-align:left;border:0;border-bottom:1px solid var(--line);background:none;padding:5px 8px;cursor:pointer;font:inherit;color:inherit}'
    + '.tvList button[aria-current]{box-shadow:inset 3px 0 0 var(--accent);font-weight:600}'
    + '.tvSub{display:block;color:var(--muted);font-size:11px}'
    + '.tvDetail h3{margin:0 0 4px;font-size:15px}.tvDetail h3:focus-visible{outline:2px solid var(--accent);outline-offset:2px}'
    + '.tvDetail h4{font-size:12px;margin:14px 0 6px;text-transform:uppercase;letter-spacing:.04em;color:var(--muted)}'
    + '.tvTag{display:inline-block;border:1px solid var(--line);border-radius:10px;padding:0 7px;font-size:11px;margin-right:4px}'
    + '.tvTable{border-collapse:collapse;width:100%}.tvTable th,.tvTable td{text-align:left;padding:3px 8px;border-bottom:1px solid var(--line);vertical-align:top}'
    + '.tvTable th{background:var(--panel);font-size:12px}'
    + '.tvNote{color:var(--muted);font-size:12px}.tvNone{color:var(--muted);padding:6px 8px;margin:0}'
    + '.tvLink{border:0;background:none;padding:0;color:var(--accent);text-decoration:underline;cursor:pointer;font:inherit}'
    + '.tvUsed{list-style:none;padding:0;margin:0;display:flex;flex-direction:column;gap:3px}'
    + '.tv code{font:12px Consolas,monospace}.tvDetail h3 code{font-size:16px;font-weight:600}'
    + '@media (max-width:640px){.tvCols{grid-template-columns:1fr}.tvListBox{max-height:30vh}}</style>';

  M.addView({
    id: 'tables',
    label: NPDevI18n.t('modelmap.tables.button', 'Tables'),
    title: NPDevI18n.t('modelmap.tables.buttonHint', 'How each concept becomes a database table: table and column names, logical types and the references between tables'),
    open: () => open(null),
  });
  M.addPanelAction({ id: 'tables', label: NPDevI18n.t('modelmap.tables.panelButton', 'Its table'), run: id => open(id) });
})();
