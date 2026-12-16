/* NPDev model map, extra view: "What a concept becomes". Emitted by ModelMapEmitter to static/npdev-model-map/concept-trace.js.
 * Uses window.NPDevModelMap (model-map.js).
 *
 * For one concept it shows what the platform made of its declaration: the routes it is served on, every file generated for
 * it (and which generator step wrote it) and who in the model uses it. The data is npdev/concept-trace.json
 * (ConceptTraceEmitter, joined at generation time from the app's provenance index and semantic graph), served ADMIN-only by
 * GET /api/admin/model-map/concept-trace. Unlike the other views it needs the app: a shared standalone page carries the
 * model only, so there it says where to look instead. Text reaches the page through esc() only.
 *
 * A second view, "Impact", reads the same document the other way round (Graphos plan, step 8): for one concept it lists who uses
 * the WHOLE concept and, field by field, who uses each field, so a person weighing a removal sees what would stop working.
 * It is read-only and invents nothing: every line is an edge the trace already holds, and it claims nothing about what the
 * platform would regenerate by itself (an autoPanel is declared in the model and can name its own columns).
 */
(function () {
  'use strict';
  const M = window.NPDevModelMap;
  if (!M) return;
  const { esc } = M;
  let trace = null;      // the loaded npdev-concept-trace.v1 document
  let current = null;    // the concept on show
  let mode = 'trace';    // which of the two views is drawn: 'trace' (What it becomes) or 'impact' (Impact)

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
      case 'aggregate': return NPDevI18n.t('modelmap.trace.fromAggregate', 'Aggregate');
      default: return kind;
    }
  }
  // withField: the sentence goes on with a field name ("shows name"), so the label must not end in "it".
  function verbLabel(verb, withField) {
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
      case 'operatesOn': return NPDevI18n.t('modelmap.trace.verbOperates', 'works on it');
      case 'actsOn': return NPDevI18n.t('modelmap.trace.verbActs', 'has an action on it');
      case 'binds': return NPDevI18n.t('modelmap.trace.verbBinds', 'is bound to it');
      case 'collects': return NPDevI18n.t('modelmap.trace.verbCollects', 'asks for it in a form');
      case 'contains': return NPDevI18n.t('modelmap.trace.verbContains', 'contains it');
      case 'gatesOn': return NPDevI18n.t('modelmap.trace.verbGates', 'uses it in a condition');
      case 'joinsOn': return NPDevI18n.t('modelmap.trace.verbJoins', 'links records through it');
      case 'rootsAt': return NPDevI18n.t('modelmap.trace.verbRoots', 'is built around it');
      case 'searches': return NPDevI18n.t('modelmap.trace.verbSearches', 'searches by');
      case 'previews': return NPDevI18n.t('modelmap.trace.verbPreviews', 'shows a preview of');
      case 'targets': return NPDevI18n.t('modelmap.trace.verbTargets', 'is the target of a conversion');
      case 'maps': return NPDevI18n.t('modelmap.trace.verbMapped', 'is mapped by a conversion');
      case 'matches': return NPDevI18n.t('modelmap.trace.verbMatched', 'is matched in a conversion');
      // A verb the semantic graph gained after this list was written: say "uses", never show its internal key.
      default: return withField ? NPDevI18n.t('modelmap.trace.verbUses', 'uses') : NPDevI18n.t('modelmap.trace.verbUsesIt', 'uses it');
    }
  }
  const label = n => (M.concepts[n] ? M.concepts[n].label : n);
  const graphConcept = n => (M.graph ? M.graph.concepts.find(c => c.name === n) : null) || null;
  // The concept picker both views start with (the trace names are qualified, like the graph's).
  function pickBar(names) {
    return '<div class="ct"><div class="ctBar"><label for="ctPick">' + esc(NPDevI18n.t('modelmap.trace.pick', 'Concept')) + '</label> <select id="ctPick">'
      + names.slice().sort((a, b) => label(a).localeCompare(label(b))).map(n => `<option value="${esc(n)}"${n === current ? ' selected' : ''}>${esc(label(n))}</option>`).join('')
      + '</select></div>';
  }
  const fileName = p => String(p).split('/').pop();
  const folderOf = p => String(p).split('/').slice(0, -1).join('/');

  function body() {
    const names = trace.concepts.map(c => c.name);
    if (!current || !names.includes(current)) current = names[0] || null;
    let h = pickBar(names);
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
        const what = u.field ? NPDevI18n.t('modelmap.trace.onField', '{verb} {field}', { verb: verbLabel(u.verb, true), field: u.field }) : verbLabel(u.verb);
        return `<li><span class="ctTag">${esc(fromLabel(u.fromKind))}</span> ${who} <span class="ctNote">${esc(what)}</span></li>`;
      }).join('') + '</ul>';
    } else {
      h += `<p class="ctNone">${esc(NPDevI18n.t('modelmap.trace.unused', 'Nothing else in the model uses it yet.'))}</p>`;
    }
    return h + '</div>';
  }

  // ------------------------------------------------------------------ Impact: what stops working if something is removed
  // The uses grouped by the place that has them (a query that filters by one field and sorts by another is ONE place).
  function places(uses) {
    const map = new Map();
    uses.forEach(u => {
      const k = u.fromKind + '|' + u.from;
      if (!map.has(k)) map.set(k, { fromKind: u.fromKind, from: u.from, uses: [] });
      map.get(k).uses.push(u);
    });
    return [...map.values()];
  }
  // The fields of ANOTHER concept that point at this one: the trace only says "points to it", the graph knows which fields.
  const pointers = (from, target) => { const g = graphConcept(from); return g ? g.fields.filter(f => f.ref === target).map(f => f.name) : []; };

  function placeLine(p, target, withField) {
    const who = p.fromKind === 'concept' && M.concepts[p.from]
      ? `<button type="button" class="ctLink" data-go="${esc(p.from)}">${esc(label(p.from))}</button>` : `<b>${esc(p.from)}</b>`;
    const what = p.uses.map(u => {
      if (u.verb === 'references' && p.fromKind === 'concept') {
        const via = pointers(p.from, target);
        if (via.length) return NPDevI18n.t('modelmap.impact.pointsVia', 'points to it through {fields}', { fields: via.join(', ') });
      }
      return withField && u.field ? NPDevI18n.t('modelmap.trace.onField', '{verb} {field}', { verb: verbLabel(u.verb, true), field: u.field }) : verbLabel(u.verb);
    });
    return `<li><span class="ctTag">${esc(fromLabel(p.fromKind))}</span> ${who} <span class="ctNote">${esc([...new Set(what)].join('; '))}</span></li>`;
  }

  function impactBody() {
    const names = trace.concepts.map(c => c.name);
    if (!current || !names.includes(current)) current = names[0] || null;
    let h = pickBar(names);
    const c = trace.concepts.find(x => x.name === current);
    if (!c) return h + '</div>';
    h += `<p class="ctIntro">${esc(NPDevI18n.t('modelmap.impact.intro', 'Everything in the model that uses {concept} or one of its fields, so you can see what would stop working if you removed it. Nothing here changes the model.', { concept: label(c.name) }))}</p>`;

    const whole = places(c.usedBy);
    h += `<h3>${esc(NPDevI18n.t('modelmap.impact.wholeTitle', 'If you remove the whole concept ({count})', { count: whole.length }))}</h3>`;
    h += whole.length
      ? '<ul class="ctList">' + whole.map(p => placeLine(p, c.name, true)).join('') + '</ul>'
      : `<p class="ctNone">${esc(NPDevI18n.t('modelmap.impact.wholeNone', 'Nothing else in the model uses {concept}, so nothing else would stop working.', { concept: label(c.name) }))}</p>`;

    const g = graphConcept(c.name);
    const declared = g ? g.fields : [];
    const known = new Set(declared.map(f => f.name));
    const rows = declared.map(f => ({ name: f.name, type: f.type || '', key: !!f.id }));
    c.usedBy.forEach(u => { if (u.field && !known.has(u.field)) { known.add(u.field); rows.push({ name: u.field, type: '', key: false }); } });
    // A reference lands on the identifier of what it points to, but the trace records it against the whole concept: the
    // identifier's row takes those (and a reference from the concept to itself, which the trace leaves out) so it never reads "unused".
    const selfRefs = pointers(c.name, c.name).length > 0;
    h += `<h3>${esc(NPDevI18n.t('modelmap.impact.fieldsTitle', 'If you remove one field'))}</h3>`;
    if (!rows.length) {
      h += `<p class="ctNone">${esc(NPDevI18n.t('modelmap.impact.noFields', 'This concept declares no fields.'))}</p>`;
    } else {
      h += '<table class="ctTable"><thead><tr>'
        + `<th scope="col">${esc(NPDevI18n.t('modelmap.impact.colField', 'Field'))}</th>`
        + `<th scope="col">${esc(NPDevI18n.t('modelmap.impact.colUsers', 'What would stop working'))}</th></tr></thead><tbody>`
        + rows.map(r => {
          const used = places(c.usedBy.filter(u => u.field === r.name || (r.key && u.verb === 'references' && !u.field)));
          if (r.key && selfRefs) used.push({ fromKind: 'concept', from: c.name, uses: [{ verb: 'references', field: '' }] });
          return `<tr><th scope="row"><code>${esc(r.name)}</code>${r.type ? `<div class="ctNote">${esc(r.type)}</div>` : ''}</th><td>`
            + (used.length ? '<ul class="ctList">' + used.map(p => placeLine(p, c.name, false)).join('') + '</ul>'
              : `<span class="ctNone">${esc(NPDevI18n.t('modelmap.impact.fieldNone', 'Nothing else uses it.'))}</span>`) + '</td></tr>';
        }).join('') + '</tbody></table>';
    }
    return h + `<p class="ctNote ctFoot">${esc(NPDevI18n.t('modelmap.impact.dataNote', 'Removing a field or a concept also deletes the data stored in it, and the app will not start until someone acknowledges that. This list shows what the model declares: hand-written code and other programs that call the app are not seen.'))}</p></div>`;
  }

  // ------------------------------------------------------------------ opening and drawing
  // Both views read one document. Resolves to null once it is loaded, or to the sentence to show instead.
  async function ensureTrace() {
    if (trace) return null;
    try { trace = await M.api('GET', '/api/admin/model-map/concept-trace'); return null; } catch (e) {
      return e.status === 404
        ? NPDevI18n.t('modelmap.trace.missing', 'This app was generated before this view existed: generate it again to see it.')
        : NPDevI18n.t('modelmap.trace.failed', 'The concept data could not be loaded: {reason}', { reason: e.message });
    }
  }

  function paint() {
    const host = document.getElementById('ovBody');
    host.innerHTML = CSS_TAG + (mode === 'impact' ? impactBody() : body());
    const pick = document.getElementById('ctPick');
    if (pick) pick.onchange = () => { current = pick.value; paint(); document.getElementById('ctPick').focus(); };
    host.querySelectorAll('button[data-go]').forEach(b => { b.onclick = () => { current = b.dataset.go; paint(); }; });
  }

  async function show(kind, conceptId) {
    if (conceptId) current = conceptId;
    mode = kind;
    const impact = kind === 'impact';
    const title = impact ? NPDevI18n.t('modelmap.impact.button', 'Impact') : NPDevI18n.t('modelmap.trace.button', 'What it becomes');
    if (M.standalone) {
      return M.openOverlay(title, async () => `<p>${esc(impact
        ? NPDevI18n.t('modelmap.impact.standalone', 'A shared page carries the model only, so it cannot tell who uses a concept. Open the model map inside the app to see what depends on each concept and field.')
        : NPDevI18n.t('modelmap.trace.standalone', 'A shared page carries the model only. Open the model map inside the app to see the files, routes and users of each concept.'))}</p>`);
    }
    await M.openOverlay(title, async () => {
      const why = await ensureTrace();
      return why ? `<p>${esc(why)}</p>` : CSS_TAG + (impact ? impactBody() : body());
    });
    if (trace && document.getElementById('ctPick')) paint(); // wire the picker and the links of what was just drawn
  }
  const open = conceptId => show('trace', conceptId);
  const openImpact = conceptId => show('impact', conceptId);

  const CSS_TAG = '<style>.ct{font-size:13px;max-width:900px}.ctBar{display:flex;gap:6px;align-items:center;margin-bottom:6px}'
    + '.ctIntro{color:var(--muted);margin:4px 0 10px}.ct h3{font-size:13px;margin:14px 0 6px}'
    + '.ctList{list-style:none;padding:0;margin:0;display:flex;flex-direction:column;gap:4px}'
    + '.ctTag{display:inline-block;min-width:7.5em;color:var(--muted);font-size:11px;text-transform:uppercase;letter-spacing:.03em}'
    + '.ctTable{border-collapse:collapse;width:100%}.ctTable th,.ctTable td{text-align:left;padding:3px 8px;border-bottom:1px solid var(--line)}'
    + '.ctTable th{background:var(--panel);font-size:12px}.ctNote{color:var(--muted);font-size:12px}.ctDir{font-size:11px;word-break:break-all}.ctNone{color:var(--muted)}'
    + '.ctTable td,.ctTable th[scope=row]{vertical-align:top}.ctTable th[scope=row]{background:none;font-weight:600;white-space:nowrap}.ctFoot{margin-top:14px}'
    + '.ctLink{border:0;background:none;padding:0;color:var(--accent);text-decoration:underline;cursor:pointer;font:inherit}'
    + 'code{font:12px Consolas,monospace}</style>';

  M.addView({
    id: 'trace',
    label: NPDevI18n.t('modelmap.trace.button', 'What it becomes'),
    title: NPDevI18n.t('modelmap.trace.buttonHint', 'The routes, files and users the platform made from one concept'),
    open: () => open(null),
  });
  M.addPanelAction({ id: 'trace', label: NPDevI18n.t('modelmap.trace.panelButton', 'What it becomes'), run: id => open(id) });
  M.addView({
    id: 'impact',
    label: NPDevI18n.t('modelmap.impact.button', 'Impact'),
    title: NPDevI18n.t('modelmap.impact.buttonHint', 'What would stop working if you removed a concept, or one of its fields'),
    open: () => openImpact(null),
  });
  M.addPanelAction({ id: 'impact', label: NPDevI18n.t('modelmap.impact.panelButton', 'If you remove it'), run: id => openImpact(id) });
})();
