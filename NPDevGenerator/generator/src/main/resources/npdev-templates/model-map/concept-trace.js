/* NPDev model map, extra view: "What a concept becomes". Emitted by ModelMapEmitter to static/npdev-model-map/concept-trace.js.
 * Uses window.NPDevModelMap (model-map.js).
 *
 * For one concept it shows what the platform made of its declaration: the routes it is served on, every file generated for
 * it (and which generator step wrote it) and who in the model uses it. The data is npdev/concept-trace.json
 * (ConceptTraceEmitter, joined at generation time from the app's provenance index and semantic graph), served ADMIN-only by
 * GET /api/admin/model-map/concept-trace. Unlike the other views it needs the app: a shared standalone page carries the
 * model only, so there it says where to look instead. Text reaches the page through esc() only.
 */
(function () {
  'use strict';
  const M = window.NPDevModelMap;
  if (!M) return;
  const { esc } = M;
  let trace = null;      // the loaded npdev-concept-trace.v1 document
  let current = null;    // the concept on show

  function kindLabel(kind) {
    switch (kind) {
      case 'generated-class': return NPDevI18n.t('modelmap.trace.kindClass', 'Java class');
      case 'schema-migration': return NPDevI18n.t('modelmap.trace.kindTable', 'Database table');
      case 'frontend-route': return NPDevI18n.t('modelmap.trace.kindScreen', 'Back-office screen');
      default: return kind;
    }
  }
  function routeLabel(kind) {
    switch (kind) {
      case 'records': return NPDevI18n.t('modelmap.trace.routeRecords', 'Records API');
      case 'entity': return NPDevI18n.t('modelmap.trace.routeEntity', 'Entity API');
      case 'screen': return NPDevI18n.t('modelmap.trace.routeScreen', 'Screen');
      default: return kind;
    }
  }
  function fromLabel(kind) {
    switch (kind) {
      case 'concept': return NPDevI18n.t('modelmap.trace.fromConcept', 'Concept');
      case 'query': return NPDevI18n.t('modelmap.trace.fromQuery', 'Query');
      case 'flow': return NPDevI18n.t('modelmap.trace.fromFlow', 'Process');
      case 'autoPanel': return NPDevI18n.t('modelmap.trace.fromAutoPanel', 'Screen');
      case 'panel': return NPDevI18n.t('modelmap.trace.fromPanel', 'Panel');
      default: return kind;
    }
  }
  function verbLabel(verb) {
    switch (verb) {
      case 'reads': return NPDevI18n.t('modelmap.trace.verbReads', 'reads it');
      case 'references': return NPDevI18n.t('modelmap.trace.verbReferences', 'points to it');
      case 'displays': return NPDevI18n.t('modelmap.trace.verbDisplays', 'shows');
      case 'filtersBy': return NPDevI18n.t('modelmap.trace.verbFilters', 'filters by');
      case 'sortsBy': return NPDevI18n.t('modelmap.trace.verbSorts', 'sorts by');
      case 'groupsBy': return NPDevI18n.t('modelmap.trace.verbGroups', 'groups by');
      case 'aggregates': return NPDevI18n.t('modelmap.trace.verbAggregates', 'adds up');
      case 'indexes': return NPDevI18n.t('modelmap.trace.verbIndexes', 'indexes');
      case 'tracks': return NPDevI18n.t('modelmap.trace.verbTracks', 'tracks');
      case 'writes': return NPDevI18n.t('modelmap.trace.verbWrites', 'writes it');
      default: return verb;
    }
  }
  const fileName = p => String(p).split('/').pop();
  const folderOf = p => String(p).split('/').slice(0, -1).join('/');

  function body() {
    const names = trace.concepts.map(c => c.name);
    if (!current || !names.includes(current)) current = names[0] || null;
    const label = n => (M.concepts[n] ? M.concepts[n].label : n);
    let h = '<div class="ct"><div class="ctBar"><label for="ctPick">' + esc(NPDevI18n.t('modelmap.trace.pick', 'Concept')) + '</label> <select id="ctPick">'
      + names.slice().sort((a, b) => label(a).localeCompare(label(b))).map(n => `<option value="${esc(n)}"${n === current ? ' selected' : ''}>${esc(label(n))}</option>`).join('')
      + '</select></div>';
    const c = trace.concepts.find(x => x.name === current);
    if (!c) return h + '</div>';
    h += `<p class="ctIntro">${esc(NPDevI18n.t('modelmap.trace.intro', 'Everything below was made by the platform from what the model declares about {concept}: no hand-written code.', { concept: label(c.name) }))}</p>`;

    h += `<h3>${esc(NPDevI18n.t('modelmap.trace.routesTitle', 'Where it is served'))}</h3><ul class="ctList">`
      + c.routes.map(r => `<li><span class="ctTag">${esc(routeLabel(r.kind))}</span> `
        + (r.kind === 'screen' ? `<a href="${esc(r.path)}">${esc(r.path)}</a>` : `<code>${esc(r.path)}</code>`) + '</li>').join('') + '</ul>';

    h += `<h3>${esc(NPDevI18n.t('modelmap.trace.filesTitle', 'Files generated for it ({count})', { count: c.artifacts.length }))}</h3>`;
    if (c.artifacts.length) {
      h += '<table class="ctTable"><thead><tr>'
        + `<th scope="col">${esc(NPDevI18n.t('modelmap.trace.colFile', 'File'))}</th><th scope="col">${esc(NPDevI18n.t('modelmap.trace.colWhat', 'What it is'))}</th>`
        + `<th scope="col">${esc(NPDevI18n.t('modelmap.trace.colBy', 'Written by'))}</th></tr></thead><tbody>`
        + c.artifacts.map(a => `<tr><td><code>${esc(fileName(a.path))}</code>${a.note ? ` <span class="ctNote">${esc(a.note)}</span>` : ''}`
          + `<div class="ctNote ctDir">${esc(folderOf(a.path))}</div></td>`
          + `<td>${esc(kindLabel(a.kind))}</td><td>${esc(a.madeBy || '—')}</td></tr>`).join('')
        + '</tbody></table>';
    } else {
      h += `<p class="ctNone">${esc(NPDevI18n.t('modelmap.trace.noFiles', 'No file of its own: it lives in the platform\'s shared tables.'))}</p>`;
    }

    h += `<h3>${esc(NPDevI18n.t('modelmap.trace.usedTitle', 'Who uses it ({count})', { count: c.usedBy.length }))}</h3>`;
    if (c.usedBy.length) {
      h += '<ul class="ctList">' + c.usedBy.map(u => {
        const who = u.fromKind === 'concept' && M.concepts[u.from]
          ? `<button class="ctLink" data-go="${esc(u.from)}">${esc(label(u.from))}</button>` : `<b>${esc(u.from)}</b>`;
        const what = u.field ? NPDevI18n.t('modelmap.trace.onField', '{verb} {field}', { verb: verbLabel(u.verb), field: u.field }) : verbLabel(u.verb);
        return `<li><span class="ctTag">${esc(fromLabel(u.fromKind))}</span> ${who} <span class="ctNote">${esc(what)}</span></li>`;
      }).join('') + '</ul>';
    } else {
      h += `<p class="ctNone">${esc(NPDevI18n.t('modelmap.trace.unused', 'Nothing else in the model uses it yet.'))}</p>`;
    }
    return h + '</div>';
  }

  function paint() {
    const host = document.getElementById('ovBody');
    host.innerHTML = CSS_TAG + body();
    const pick = document.getElementById('ctPick');
    if (pick) pick.onchange = () => { current = pick.value; paint(); document.getElementById('ctPick').focus(); };
    host.querySelectorAll('button[data-go]').forEach(b => { b.onclick = () => { current = b.dataset.go; paint(); }; });
  }

  async function open(conceptId) {
    if (conceptId) current = conceptId;
    const title = NPDevI18n.t('modelmap.trace.button', 'What it becomes');
    if (M.standalone) {
      return M.openOverlay(title, async () => `<p>${esc(NPDevI18n.t('modelmap.trace.standalone', 'A shared page carries the model only. Open the model map inside the app to see the files, routes and users of each concept.'))}</p>`);
    }
    await M.openOverlay(title, async () => {
      if (!trace) {
        try { trace = await M.api('GET', '/api/admin/model-map/concept-trace'); } catch (e) {
          return `<p>${esc(e.status === 404
            ? NPDevI18n.t('modelmap.trace.missing', 'This app was generated before this view existed: generate it again to see it.')
            : NPDevI18n.t('modelmap.trace.failed', 'The concept data could not be loaded: {reason}', { reason: e.message }))}</p>`;
        }
      }
      return CSS_TAG + body();
    });
    if (trace && document.getElementById('ctPick')) paint(); // wire the picker and the links of what was just drawn
  }

  const CSS_TAG = '<style>.ct{font-size:13px;max-width:900px}.ctBar{display:flex;gap:6px;align-items:center;margin-bottom:6px}'
    + '.ctIntro{color:var(--muted);margin:4px 0 10px}.ct h3{font-size:13px;margin:14px 0 6px}'
    + '.ctList{list-style:none;padding:0;margin:0;display:flex;flex-direction:column;gap:4px}'
    + '.ctTag{display:inline-block;min-width:7.5em;color:var(--muted);font-size:11px;text-transform:uppercase;letter-spacing:.03em}'
    + '.ctTable{border-collapse:collapse;width:100%}.ctTable th,.ctTable td{text-align:left;padding:3px 8px;border-bottom:1px solid var(--line)}'
    + '.ctTable th{background:var(--panel);font-size:12px}.ctNote{color:var(--muted);font-size:12px}.ctDir{font-size:11px;word-break:break-all}.ctNone{color:var(--muted)}'
    + '.ctLink{border:0;background:none;padding:0;color:var(--accent);text-decoration:underline;cursor:pointer;font:inherit}'
    + 'code{font:12px Consolas,monospace}</style>';

  M.addView({
    id: 'trace',
    label: NPDevI18n.t('modelmap.trace.button', 'What it becomes'),
    title: NPDevI18n.t('modelmap.trace.buttonHint', 'The routes, files and users the platform made from one concept'),
    open: () => open(null),
  });
  M.addPanelAction({ id: 'trace', label: NPDevI18n.t('modelmap.trace.panelButton', 'What it becomes'), run: id => open(id) });
})();
