// The tools of NPDevMcp/server.py that need no computer: guides, schemas, searches, packs, and questions about one model.
// Each function is the twin of the Python one named beside it, and check.py compares their answers. `known` is what build.py
// collected (knowledge.json). Models arrive in the call, not as a path; what a model says goes back only to the caller.
'use strict';

const service = require('./service.js');

const CAPS_DISCLAIMER = 'Status reflects the gaps ledger as of the last knowledge build. DONE/LIFTED = fixed or now '
  + 'supported; OPEN/PARTIAL = still gapped; BOUNDARY = accepted constraint.';
const LETTER = '\\p{L}\\p{N}_';

const isObject = (value) => value !== null && typeof value === 'object' && !Array.isArray(value);
const objects = (value) => (Array.isArray(value) ? value.filter(isObject) : []);
const words = (value) => String(value ?? '').trim();
const count = (text, term) => text.split(term).length - 1;
const sum = (numbers) => numbers.reduce((a, b) => a + b, 0);
const own = (map, key) => (Object.prototype.hasOwnProperty.call(map, key) ? map[key] : undefined);
const tokenize = (text) => String(text).toLowerCase().replace(/[^\p{L}\p{N}]/gu, ' ').split(/\s+/).filter((t) => [...t].length > 1);

/** What the caller did wrong, said in words it can act on. */
class Refusal extends Error {}

function limitOf(given, fallback, most) {
  const limit = Math.trunc(Number(given ?? fallback)) || fallback;
  return Math.max(1, Math.min(limit, most));
}

function modelOf(given) {
  let model = given;
  if (typeof model === 'string') {
    try { model = JSON.parse(model.replace(/^\uFEFF/, '')); } catch { throw new Refusal('`model` is not valid JSON. npdev_validate says where.'); }
  }
  if (isObject(model) && isObject(model.model) && Object.keys(model).length === 1) model = model.model;
  if (!isObject(model)) throw new Refusal('model is required: the whole model.json, as a JSON object');
  return model;
}

/** The model of a call with every file it came in: { files, main }. */
function filesOf(given) {
  if (given.files === undefined || given.files === null) return { files: { 'model.json': JSON.stringify(modelOf(given.model)) }, main: 'model.json' };
  const several = service.bundle(given.model === undefined || given.model === null ? undefined : JSON.stringify(modelOf(given.model)), given.files);
  if (several.problem) throw new Refusal(several.problem);
  return several;
}

function unreadable(problem, { files, main }) {
  return new Refusal(`the model cannot be read: ${problem} Call npdev_validate and fix the errors first.`
    + service.missingNote([problem], files, main));
}

function graphOf(validator, several) {
  const { graph, problem } = asked(validator, 'filesGraph', several);
  if (!graph) throw unreadable(problem, several);
  return graph;
}

/** `question` about the files, once more with an npdev.lock that fits when that was the problem. */
function asked(validator, question, { files, main }) {
  const answer = validator[question](files, main);
  const locked = answer.problem ? service.withLock(validator, files, main, answer.problem) : null;
  return locked ? validator[question](locked, main) : answer;
}

/** One model to look at: as it was sent, or with its other files put in when they came too. */
function wholeModel(validator, given) {
  if (given.files === undefined || given.files === null) return modelOf(given.model);
  const several = filesOf(given), { model, problem } = asked(validator, 'composeFiles', several);
  if (!model) throw unreadable(problem, several);
  const { modules, packs, ...whole } = model; // their content is in the model now
  return whole;
}

// ---------------------------------------------------------------- guides (doc_library.answer)

const KEYWORDS = 'keywords', EXCERPT = 1800, SECTION_MAX = 24000;

function contents(guide) {
  return guide.id === KEYWORDS ? guide.sections.map((s) => s.id.slice(KEYWORDS.length + 1)).join(', ')
    : guide.sections.map((s) => `- ${s.id}: ${s.title}`).join('\n');
}

function docs(known, given) {
  const guides = known.guides, topic = words(given.topic).toLowerCase(), query = words(given.query);
  if (topic) {
    for (const guide of guides) {
      if (topic === guide.id) return `# ${guide.id}: ${guide.about}\n\nAsk for one of these as \`topic\`:\n\n${contents(guide)}`;
      const found = guide.sections.find((s) => s.id.toLowerCase() === topic || (guide.id === KEYWORDS && s.title.toLowerCase() === topic));
      if (found) {
        const cut = found.text.length > SECTION_MAX ? '\n\n(cut here: the section is longer)' : '';
        return `# ${found.title} (${found.id})\n\n${found.text.slice(0, SECTION_MAX)}${cut}`;
      }
    }
    throw new Refusal(`no topic '${topic}'. Call npdev_docs with no arguments for the list, or with \`query\`.`);
  }
  if (query) {
    const terms = tokenize(query), scored = [];
    for (const section of guides.flatMap((g) => g.sections)) {
      const title = section.title.toLowerCase(), text = section.text.toLowerCase();
      const counts = terms.map((t) => Math.min(count(text, t), 5) + 6 * count(title, t));
      if (counts.some(Boolean)) scored.push([counts.filter(Boolean).length, sum(counts), section]);
    }
    if (!scored.length) {
      return `Nothing about '${query}' in the guides. Try other words (the guides are in English), or npdev_check_support.`;
    }
    scored.sort((a, b) => b[0] - a[0] || b[1] - a[1]);
    return scored.slice(0, limitOf(given.limit, 3, 10)).map(([, , s]) => `# ${s.title} (${s.id})\n\n${s.text.slice(0, EXCERPT)}`
      + (s.text.length > EXCERPT ? `\n\n(more: topic "${s.id}")` : '')).join('\n\n---\n\n');
  }
  const [about, problem] = guides[0].sections;
  return `${about.text}\n\n${problem.text}\n\n# The guides\n\nCall npdev_docs again with \`topic\` (for example `
    + `"concepts/1" or "keywords/flow") or with \`query\`. More, on the web: ${known.onlineDocs}README.md\n\n`
    + guides.map((g) => `## ${g.id}: ${g.about}\n\n${contents(g)}`).join('\n\n');
}

// ---------------------------------------------------------------- schemas

function schemaName(known, given) {
  const name = words(given.schema_name).replace(/\\/g, '/').split('/').pop().replace(/\.schema\.json$/, '');
  if (!name) throw new Refusal('schema_name is required (use npdev_list_schemas to discover names)');
  return own(known.schemaAliases, name) ?? name;
}

function getSchema(known, given) { // tool_get_schema
  const name = schemaName(known, given), schema = own(known.schemas, name);
  if (!schema) throw new Refusal(`schema not found: ${name} (npdev_list_schemas has the names)`);
  return schema;
}

function getConstrainedSchema(known, given) { // tool_get_constrained_schema
  const name = schemaName(known, given), schema = own(known.constrainedSchemas, name);
  if (name === 'model') {
    throw new Refusal('the canonical model schema has no constrained form (recursive, ~160 KB) -- fetch it '
      + "with npdev_get_schema 'model'; npdev_core_context lists its enumerated values");
  }
  if (!schema) throw new Refusal(`schema not found: ${name} (npdev_list_schemas has the names)`);
  return schema;
}

// ---------------------------------------------------------------- searches over what build.py collected

function searchExamples(known, given) { // tool_search_examples
  const query = words(given.query), terms = tokenize(query);
  if (!query) throw new Refusal('query is required');
  const scored = [];
  for (const chunk of known.examples) {
    const text = ['title', 'text', 'keywords', 'objectType', 'source'].map((k) => String(chunk[k] ?? '')).join(' ').toLowerCase();
    const score = sum(terms.map((t) => count(text, t))) * (chunk.objectType === 'knowledge-card' ? 1.5 : 1);
    if (score > 0) scored.push({ score, title: chunk.title, objectType: chunk.objectType, source: chunk.source, text: chunk.text });
  }
  return { query, matches: scored.sort((a, b) => b.score - a.score).slice(0, limitOf(given.limit, 5, 20)) };
}

const TRUST = { certified: 2, verified: 1 };

function packSearch(known, given) { // tool_pack_search
  const need = words(given.need), area = words(given.area).toLowerCase(), terms = tokenize(need), scored = [];
  if (!need) throw new Refusal("need is required (the user need in plain words, e.g. 'track sales leads')");
  for (const line of known.packs.lines) {
    const parts = line.split('|');
    if (parts.length < 6 || (area && parts[2].toLowerCase() !== area)) continue;
    const text = line.toLowerCase(), name = parts[0].toLowerCase().replace(/-/g, ' ').split(/\s+/);
    const score = sum(terms.map((t) => count(text, t) + (name.includes(t) ? 3 : 0)));
    if (score > 0) scored.push([score, own(TRUST, parts[3]) ?? 0, line]);
  }
  scored.sort((a, b) => b[0] - a[0] || b[1] - a[1]);
  return { need, area: area || null, matches: scored.slice(0, limitOf(given.limit, 5, 20)).map((s) => s[2]),
    next: 'call npdev_pack_card(id) for the card of the pack you want to use' };
}

function packCard(known, given) { // tool_pack_card
  const id = words(given.id), card = own(known.packs.cards, id);
  if (!/^[a-z][a-z0-9_-]*$/.test(id)) {
    throw new Refusal("id must be a pack id like 'leads' (lowercase letters, digits, - and _); see npdev_pack_search");
  }
  if (card) return card;
  const near = Object.keys(known.packs.cards).sort().filter((k) => k.includes(id) || id.includes(k)).slice(0, 5);
  throw new Refusal(`no pack '${id}' in the catalog` + (near.length ? `; did you mean: ${near.join(', ')}`
    : '; call npdev_pack_search with the need in plain words'));
}

const STRUCTURE = ['flow', 'step', 'concept', 'field', 'entity', 'capability', 'panel', 'procedure', 'event', 'invariant', 'query',
  'state', 'binding', 'adapter', 'role', 'aggregate', 'orchestration'].join('|');

/** The shape of an error message without its names (scripts/ai/failure_signatures.py). */
function signatureOf(message, path, concept, field) {
  let text = message.trim().replace(/(['"`])(?:\\.|(?!\1).)*\1/g, '<ID>');
  for (const [value, mark] of [[concept, '<C>'], [field, '<F>']]) {
    if (value) {
      const exact = String(value).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
      text = text.replace(new RegExp(`(?<![${LETTER}])${exact}(?![${LETTER}])`, 'giu'), () => mark);
    }
  }
  text = text.replace(new RegExp(`(?<![${LETTER}])(${STRUCTURE})\\s+(?!<)([A-Za-z_][${LETTER}.\\-]*)`, 'giu'), '$1 <id>');
  text = text.replace(/(?:^|\s)\/[A-Za-z0-9_./\-[\]]+/g, ' ');
  if (path) text = text.split(String(path)).join(' ');
  return text.replace(/\s+/g, ' ').trim().toLowerCase().replace(/^['"`]+|['"`]+$/g, '').replace(/[.!?;: ]+$/, '').trim();
}

/** `npdev why <code>`: an accepted limit, or a validator code explained with a wrong and a fixed model. */
function why(known, token) {
  const upper = token.toUpperCase(), codes = (b) => b.enforcingDiagnosticCodes ?? [];
  const boundary = known.boundaries.find((b) => b.id.toUpperCase() === upper)
    ?? known.boundaries.find((b) => codes(b).some((c) => c.toUpperCase() === upper))
    ?? known.boundaries.find((b) => codes(b).some((c) => c.slice(c.indexOf(':') + 1).toUpperCase() === upper));
  const said = { schemaVersion: 'npdev-cli-result.v1', command: 'why', ok: true, exitCode: 0, token };
  if (boundary) return { ...said, boundary };
  const { base, codes: explained } = known.explanations;
  const wanted = (/^validation\./i.test(token) ? token.slice(token.lastIndexOf('.') + 1) : token).toLowerCase();
  const code = Object.keys(explained).find((c) => c.toLowerCase() === wanted);
  if (!code) return null;
  const { meaning, fix, wrong, fixed } = explained[code];
  return { ...said, diagnostic: { code, meaning, fix, wrong: { ...base, ...wrong }, fixed: { ...base, ...fixed } } };
}

function searchFix(known, given) { // tool_search_fix
  const message = words(given.message), limit = limitOf(given.limit, 5, 20);
  if (!message) throw new Refusal('message is required (paste the validator diagnostic text)');
  if (/^(?:validation\.[a-z-]+\.)?[A-Za-z][A-Za-z0-9]*(?:[_:][A-Za-z0-9_]+)*$/.test(message)) {
    const explained = why(known, message);
    if (explained) return explained;
  }
  const normalized = signatureOf(message, given.path, given.concept, given.field), scored = [];
  const exact = known.fixes.filter((f) => f.signature === normalized);
  if (exact.length) {
    return { query: message, normalized, matches: exact.slice(0, limit).map((f) => ({ match: 'signature', signature: f.signature, examples: f.examples })) };
  }
  const terms = tokenize(message);
  for (const fix of known.fixes) {
    const text = [fix.signature, ...fix.examples.map((e) => `${e.message ?? ''} ${e.fix ?? ''}`)].join(' ').toLowerCase();
    const score = sum(terms.map((t) => count(text, t)));
    if (score > 0) scored.push({ match: 'keyword', score, signature: fix.signature, examples: fix.examples });
  }
  return { query: message, normalized, matches: scored.sort((a, b) => b.score - a.score).slice(0, limit) };
}

function scoreRecords(records, terms, keys) { // _score_records: more different words first, then more repetitions
  const scored = [];
  for (const record of records) {
    const text = keys.map((k) => (Array.isArray(record[k]) ? record[k].join(' ') : String(record[k] ?? ''))).join(' ').toLowerCase();
    const counts = terms.map((t) => count(text, t)), covered = counts.filter(Boolean).length;
    if (covered) scored.push([covered, sum(counts), record]);
  }
  return scored.sort((a, b) => b[0] - a[0] || b[1] - a[1]).map((s) => s[2]);
}

function checkSupport(known, given) { // tool_check_support
  const feature = words(given.feature), terms = tokenize(feature), { items, cards } = known.capabilities;
  if (!feature) throw new Refusal("feature is required (a ledger id like 'REG-244' or free text like 'panel orderBy')");
  const exact = items.find((i) => String(i.id ?? '').toLowerCase() === feature.toLowerCase());
  if (exact) return { resolvedBy: 'ledger-id', result: exact, disclaimer: CAPS_DISCLAIMER };
  const ledgerItems = scoreRecords(items, terms, ['id', 'title', 'notes', 'category']).slice(0, 5);
  const knowledgeCards = scoreRecords(cards, terms, ['id', 'title', 'body', 'keywords', 'appliesTo']).slice(0, 5);
  if (ledgerItems.length || knowledgeCards.length) return { resolvedBy: 'keyword', ledgerItems, knowledgeCards, disclaimer: CAPS_DISCLAIMER };
  return { resolvedBy: 'none', result: 'unknown', message: `No tracked gap, constraint, or lifted boundary matches '${feature}'. This is NOT a `
    + 'guarantee of support -- absence of a known gap only means nothing is recorded. To check '
    + 'whether the shape is AUTHORABLE, fetch the object-type grammar via npdev_get_schema.', disclaimer: CAPS_DISCLAIMER };
}

// ---------------------------------------------------------------- one model (npdev_cli.inspect_app / inspect_bonds)

const targetOf = (field) => (isObject(field.reference) && field.reference.target) || field.referenceTarget || null;
const size = (value) => (Array.isArray(value) ? value.length : 0);
const namesIn = (list) => objects(list).filter((i) => i.name).map((i) => i.name);

function inspectApp(model) {
  const panels = namesIn(objects(model.screens).filter((s) => isObject(s.panel)));
  let bonds = 0;
  const concepts = objects(model.concepts).map((concept) => {
    const fields = objects(concept.fields).map((field) => {
      if (field.type === 'reference' || targetOf(field)) bonds++;
      return { name: field.name ?? null, type: field.type ?? null, required: !!field.required, unique: !!field.unique, id: !!field.id,
        referenceTarget: targetOf(field) };
    });
    return { name: concept.name ?? null, truthLevel: concept.truthLevel ?? 'T1', idField: fields.filter((f) => f.id).pop()?.name ?? null,
      fieldCount: fields.length, fields };
  });
  const flows = objects(model.flows).map((flow) => ({ name: flow.name ?? null, concept: flow.concept || flow.input?.concept || null,
    stepCount: size(flow.steps) }));
  // Only this file is here: what other files and downloaded packs would add is named, not counted.
  const elsewhere = [...Object.values(model).flatMap(objects).map((entry) => entry.$ref), ...objects(model.packs).map((pack) => pack.from)]
    .filter((ref) => typeof ref === 'string');
  return { namespace: model.namespace ?? null, version: model.version ?? null,
    counts: { concepts: concepts.length, bonds, flows: flows.length, events: size(model.events), panels: panels.length,
      procedures: size(model.procedures), capabilities: size(model.capabilities), queries: size(model.queries) },
    concepts, flows, events: namesIn(model.events), panels, procedures: namesIn(model.procedures),
    capabilities: namesIn(model.capabilities), queries: namesIn(model.queries), uncomposedPacks: elsewhere };
}

function inspectBonds(model) {
  const concepts = new Map(objects(model.concepts).map((c) => [c.name, c])), bonds = [], migrationRisks = [];
  const rank = (level) => (typeof level === 'string' && /^T[0-6]$/i.test(level.trim()) ? Number(level.trim()[1]) : null);
  for (const [name, concept] of concepts) {
    for (const field of objects(concept.fields)) {
      let target = targetOf(field);
      if (field.type !== 'reference' && !target) continue;
      const reference = isObject(field.reference) ? field.reference : {}, via = reference.via || 'id';
      if (target && !concepts.has(target) && !target.includes('::')) { // resolve_member_reference
        const same = [...concepts.keys()].filter((n) => String(n).split('::')[1] === target);
        target = same.find((n) => n.split('::')[0] === String(name).split('::')[0]) ?? (same.length === 1 ? same[0] : target);
      }
      const found = concepts.get(target);
      const anchor = objects(found?.fields).find((f) => (via === 'id' && f.id)
        || (f.name === via && (f.id || f.connectable === 'anchor' || f.unique)));
      const bond = { sourceConcept: name, sourceField: field.name ?? null, targetConcept: target, via, anchorFound: !!anchor,
        anchorType: anchor?.type ?? null, cardinality: reference.multiple ? 'many-to-many' : field.unique ? 'one-to-one' : 'many-to-one',
        onDelete: reference.onDelete || 'restrict', sourceTruthLevel: concept.truthLevel ?? 'T1',
        targetTruthLevel: found ? found.truthLevel ?? 'T1' : null };
      const from = rank(bond.sourceTruthLevel), to = rank(bond.targetTruthLevel), at = `${name}.${field.name}`;
      bond.upwardTruthEdge = to !== null && from > to;
      bonds.push(bond);
      if (!anchor) migrationRisks.push({ kind: 'missing_anchor', bond: at });
      if (!reference.multiple) {
        migrationRisks.push({ kind: 'dangling_fk_precheck_required', bond: at,
          detail: 'Before enabling FK constraints, verify all non-null source values exist on the target anchor.' });
      }
      if (bond.upwardTruthEdge) migrationRisks.push({ kind: 'upward_truth_edge', bond: at });
    }
  }
  return { bondCount: bonds.length, bonds, migrationRisks };
}

function appContext(known, given, validator) { // tool_app_context
  const answer = { app: inspectApp(wholeModel(validator, given)), note: known.appContextNote };
  if (given.schema_name) {
    answer.constrainedSchema = JSON.parse(getConstrainedSchema(known, given));
    answer.constrainedSchemaName = given.schema_name;
  }
  return answer;
}

// ---------------------------------------------------------------- what points at what

const same = (a, b) => a.kind === b.kind && a.name === b.name;

function graphExplain(graph, given) { // tool_graph_explain
  const name = words(given.name), kind = words(given.kind);
  if (!name) throw new Refusal("name is required (the element's name, e.g. 'CanaryTask')");
  const matches = graph.nodes.filter((n) => n.name === name && (!kind || n.kind === kind));
  if (!matches.length) {
    const close = [...new Set(graph.nodes.map((n) => n.name))].filter((n) => tokenize(n.replace(/([a-z])([A-Z])/g, '$1 $2'))
      .some((t) => name.toLowerCase().includes(t)) || n.toLowerCase().includes(name.toLowerCase())).slice(0, 10);
    throw new Refusal(`no element named '${name}'${kind ? ` of kind '${kind}'` : ''} is connected to anything in this model.`
      + (close.length ? ` Similar names: ${close.join(', ')}.` : ''));
  }
  if (matches.length > 1) {
    throw new Refusal(`'${name}' is ambiguous across kinds ${matches.map((m) => m.kind).join(', ')} -- pass kind to disambiguate.`);
  }
  const node = matches[0], incoming = graph.edges.filter((e) => same(e.to, node)), outgoing = graph.edges.filter((e) => same(e.from, node));
  return { element: node,
    existsBecause: incoming.map((e) => `${e.from.kind} '${e.from.name}' ${e.verb} it (site ${e.site})`),
    usedFor: outgoing.map((e) => `it ${e.verb} ${e.to.kind} '${e.to.name}' (site ${e.site})`),
    incomingEdges: incoming, outgoingEdges: outgoing,
    summary: incoming.length ? `${node.kind} '${node.name}' exists because ${incoming.length} element(s) reference it.`
      : `${node.kind} '${node.name}' has no incoming references in this graph -- nothing recorded depends on it yet -- but it references `
        + `${outgoing.length} other element(s).` };
}

function candidatesFor(graph, terms, limit) {
  return graph.nodes.map((node) => [sum(terms.map((t) => count(`${node.kind} ${node.name}`.toLowerCase(), t))), node])
    .filter(([score]) => score > 0).sort((a, b) => b[0] - a[0]).slice(0, limit)
    .map(([score, node]) => ({ node, score, alreadyWiredTo: graph.edges.filter((e) => same(e.from, node) || same(e.to, node)).map((e) => ({
      verb: e.verb, direction: same(e.from, node) ? 'outgoing' : 'incoming', other: same(e.from, node) ? e.to : e.from, site: e.site })) }));
}

function graphReuse(graph, given) { // tool_graph_reuse
  const intent = words(given.intent), terms = tokenize(intent);
  if (!terms.length) {
    throw new Refusal("intent is required (free text describing what you're about to build, e.g. 'notify a customer when their invoice is overdue')");
  }
  return { intent, candidates: candidatesFor(graph, terms, limitOf(given.limit, 5, 20)),
    disclaimer: 'Ranked by keyword overlap over node names/kinds in this graph only -- structural '
      + 'reuse-discovery, not semantic understanding. An empty list means no existing '
      + "element's name matched the intent's terms, not that nothing relevant exists." };
}

function authorTier(validator, given) { // tool_author_tier; here one `model` answers both the reuse and the specialization question
  const intent = words(given.intent), proposal = given.proposal, trail = [], skipped = [];
  if (!intent) throw new Refusal("intent is required (free text describing what you're about to author)");
  if (!isObject(proposal)) {
    throw new Refusal("proposal is required (an object describing the candidate concept/element -- at least 'name', plus any of "
      + "javaHook/implementation/metadata.untrustedExtensionEntrypoint if it declares an untrusted-extension escape hatch)");
  }
  const model = given.model === undefined && !given.files ? null : filesOf(given);
  const untrusted = proposal.javaHook != null || proposal.implementation != null || !!proposal.metadata?.untrustedExtensionEntrypoint;
  const add = (tier, applies, reason, more) => { trail.push({ tier, applies, reason, ...more }); return applies; };
  const terms = tokenize(intent), candidates = model ? candidatesFor(graphOf(validator, model), terms, limitOf(given.limit, 5, 20)) : [];

  const needed = Math.max(terms.length, 1), top = candidates[0];
  let settled;
  if (!model) {
    skipped.push('reuse');
    settled = add('reuse', false, 'not checked: no model given.');
  } else if (top && top.score >= needed) {
    settled = add('reuse', true, `'${top.node.name}' (${top.node.kind}) scored ${top.score} against ${needed} intent term(s) -- reuse it (see `
      + 'alreadyWiredTo) before authoring anything new.');
  } else {
    settled = add('reuse', false, top ? 'no existing element matched the intent strongly enough to reuse outright.'
      : "no existing element's name/kind matched the intent's terms at all.");
  }

  if (settled) add('specialization', false, 'not checked: tier 1 (reuse) already applied.');
  else if (!model) {
    skipped.push('specialization');
    add('specialization', false, 'not checked: no model given.');
  } else if (!top) add('specialization', false, 'not checked: no reuse candidate existed to specialize from.');
  else {
    const [applies, reason] = specializes(validator, model, proposal, top.node.name);
    settled = add('specialization', applies, reason, { probedAgainst: top.node.name });
  }

  if (settled) add('new-concept', false, 'not checked: a higher tier already applied.');
  else if (untrusted) {
    add('new-concept', false, 'the proposal itself declares an untrusted-extension marker, so plain new-concept authoring does not apply.');
  } else {
    settled = add('new-concept', true, 'no reuse or specialization candidate applied, and the proposal declares no untrusted-extension marker '
      + '-- author it as a plain new concept.');
  }

  if (settled) add('untrusted-extension', false, 'not checked: a higher tier already applied.');
  else {
    add('untrusted-extension', true, 'the proposal declares an untrusted-extension marker and no higher tier applied.'
      + (skipped.length ? ` ENFORCEMENT RISK: tier(s) ${skipped.join(', ')} were never actually checked (missing input), so this choice is `
        + 'not proven necessary -- supply model before trusting it.' : ''));
  }
  return { intent, chosenTier: trail.find((t) => t.applies)?.tier ?? null, tierTrail: trail, reuseCandidates: candidates,
    tiersSkippedForLackOfInput: skipped };
}

/** Tries it: the model with the proposed concept specializing `base`, asked to the real rules (_probe_specialization). */
function specializes(validator, model, proposal, base) {
  if (!proposal.name) return [false, 'proposal.name is required to probe specialization'];
  const { javaHook, implementation, metadata, ...concept } = proposal;
  const { files, main } = model, own = JSON.parse(files[main]);
  const probe = { ...own, concepts: [...(own.concepts ?? []), { fields: [], ...concept, specializes: base }] };
  const { report } = service.check(validator, { ...files, [main]: JSON.stringify(probe) }, main), said = report.diagnostics.map((d) => d.message ?? '');
  const refused = said.filter((m) => /^(BASE_NOT_FOUND|ILLEGAL_OVERRIDE|CONFLICT_DUPLICATE_MEMBER):/.test(m) && m.includes(proposal.name));
  if (refused.length) return [false, refused.join('; ')];
  if (!report.summary.errors) return [true, `specializing '${proposal.name}' from '${base}' resolves cleanly.`];
  return [false, 'specialization probe was inconclusive -- the probe model failed validation for '
    + 'reasons unrelated to BASE_NOT_FOUND/ILLEGAL_OVERRIDE/CONFLICT_DUPLICATE_MEMBER: ' + said.join('; ')];
}

// ---------------------------------------------------------------- a change between two models (NPDevContract/portable-change)

/** The two sides of each of these tools. A side that is split sends its other files in `<side>Files`. */
const SIDES = { npdev_migration_diff: ['baseline', 'current'], npdev_author_diff_gate: ['previous', 'submitted'],
  npdev_impact: ['baseline', 'current'] };

/** `given` with the packs that each side names on GitHub put among that side's files (github.js); worker.js calls it first. */
async function withSidePacks(github, tool, given, get) {
  let out = given;
  for (const side of SIDES[tool]) {
    const asked = { model: out?.[side], files: out?.[`${side}Files`] }, whole = await github.withPacks(service, asked, get);
    if (whole !== asked) out = { ...out, [side]: undefined, [`${side}Files`]: whole.files };
  }
  return out;
}

function sideOf(given, side) {
  try {
    return filesOf({ model: given[side], files: given[`${side}Files`] });
  } catch (problem) {
    if (problem instanceof Refusal) throw new Refusal(`${side}: ${problem.message}`);
    throw problem;
  }
}

/** The report of the real Java about the two sides; once more with npdev.lock files that fit when that was the problem. */
function compared(validator, given, tool, question) {
  const sides = SIDES[tool].map((side) => sideOf(given, side));
  let answer = question(...sides);
  if (answer.problem) {
    const locked = sides.map((s) => service.withLock(validator, s.files, s.main, answer.problem));
    if (locked.some(Boolean)) answer = question(...sides.map((s, i) => (locked[i] ? { files: locked[i], main: s.main } : s)));
  }
  if (answer.problem) {
    throw new Refusal(`the models cannot be compared: ${answer.problem}`
      + sides.map((s) => service.missingNote([answer.problem], s.files, s.main)).join('')
      + ' Call npdev_validate on each one and fix the errors first.');
  }
  return answer.report;
}

// ---------------------------------------------------------------- the table

const TOOLS = {
  npdev_docs: (known, given) => docs(known, given),
  npdev_core_context: (known, given) => (given.variant === 'full' ? known.context.full : known.context.compact),
  npdev_list_schemas: (known) => known.schemaList,
  npdev_get_schema: (known, given) => getSchema(known, given),
  npdev_get_constrained_schema: (known, given) => getConstrainedSchema(known, given),
  npdev_search_examples: (known, given) => searchExamples(known, given),
  npdev_search_fix: (known, given) => searchFix(known, given),
  npdev_check_support: (known, given) => checkSupport(known, given),
  npdev_pack_search: (known, given) => packSearch(known, given),
  npdev_pack_card: (known, given) => packCard(known, given),
  npdev_inspect_app: (known, given, validator) => inspectApp(wholeModel(validator, given)),
  npdev_inspect_bonds: (known, given, validator) => inspectBonds(wholeModel(validator, given)),
  npdev_app_context: (known, given, validator) => appContext(known, given, validator),
  npdev_graph_explain: (known, given, validator) => graphExplain(graphOf(validator, filesOf(given)), given),
  npdev_graph_reuse: (known, given, validator) => graphReuse(graphOf(validator, filesOf(given)), given),
  npdev_author_tier: (known, given, validator) => authorTier(validator, given),
  npdev_migration_diff: (known, given, validator) => compared(validator, given, 'npdev_migration_diff',
    (a, b) => validator.migrationDiff(a, b)),
  npdev_author_diff_gate: (known, given, validator) => compared(validator, given, 'npdev_author_diff_gate',
    (a, b) => validator.authorDiffGate(a, b, given.manifest)),
  npdev_impact: (known, given, validator) => compared(validator, given, 'npdev_impact',
    (a, b) => validator.impact(a, b, { of: words(given.of), manifest: given.manifest })),
};
/** These run the validator, so they cost as much as a validation. */
const HEAVY = ['npdev_validate', 'npdev_inspect_app', 'npdev_inspect_bonds', 'npdev_app_context', 'npdev_graph_explain', 'npdev_graph_reuse', 'npdev_author_tier', ...Object.keys(SIDES)];

/** { text, isError }, or null for a name that is not here. */
function call(name, given, validator, known) {
  const tool = own(TOOLS, name);
  if (!tool) return null;
  try {
    const answer = tool(known, given, validator);
    return { text: typeof answer === 'string' ? answer : JSON.stringify(answer), isError: false };
  } catch (problem) {
    if (!(problem instanceof Refusal)) throw problem;
    return { text: problem.message, isError: true };
  }
}

module.exports = { call, HEAVY, SIDES, withSidePacks, names: Object.keys(TOOLS) };
