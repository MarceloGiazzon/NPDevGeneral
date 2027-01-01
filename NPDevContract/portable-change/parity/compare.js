// node compare.js <npdev-change.js> <cases.json> <expected.ndjson> <impact-expected.json> <differences.ndjson>
// Asks the converted tools every case and compares with what the real Java (and, for impact, the real Python over it) said.
'use strict';

const { execFileSync } = require('child_process');
const fs = require('fs');
const path = require('path');
const { performance } = require('perf_hooks');

const [bundle, casesFile, expectedFile, impactFile, differencesFile] = process.argv.slice(2);
const change = require(path.resolve(bundle));
const cases = JSON.parse(fs.readFileSync(casesFile, 'utf8'));
const expected = new Map(fs.readFileSync(expectedFile, 'utf8').split('\n').filter(Boolean).map((l) => {
  const one = JSON.parse(l);
  return [one.id, one];
}));
const impacts = JSON.parse(fs.readFileSync(impactFile, 'utf8'));

function read(folder) {
  const files = {};
  (function walk(at, under) {
    for (const entry of fs.readdirSync(at, { withFileTypes: true })) {
      if (entry.isDirectory()) walk(path.join(at, entry.name), under + entry.name + '/');
      else files[under + entry.name] = fs.readFileSync(path.join(at, entry.name), 'utf8');
    }
  })(folder, '');
  return files;
}

// The Java saw the files on disk. Its texts are rewritten the way the converted tools show them, for the four things that
// differ only because of where each one ran: the case's folder (baseline/model.json), Windows line ends, the pack cache
// folder, and the names the gate tool gives its two sides (previous and submitted, its own arguments).
function normalize(value, folder, tool) {
  if (typeof value === 'string') {
    let text = value.replace(/\r\n/g, '\n');
    const cache = path.join(path.dirname(folder), 'no-pack-cache');
    for (const [from, to] of [[folder + path.sep, ''], [folder.replace(/\\/g, '/') + '/', ''],
      [cache, '/no-pack-cache'], [cache.replace(/\\/g, '/'), '/no-pack-cache']]) {
      if (!text.includes(from)) continue;
      text = text.split(from).join(to).replace(/\\/g, '/');
    }
    return tool === 'authorDiffGate' ? text.replace(/\bbaseline\//g, 'previous/').replace(/\bcurrent\//g, 'submitted/') : text;
  }
  if (Array.isArray(value)) return value.map((v) => normalize(v, folder, tool));
  if (value === null || typeof value !== 'object') return value;
  return Object.fromEntries(Object.entries(value).map(([k, v]) => [k, normalize(v, folder, tool)]));
}

const sorted = (value) => Array.isArray(value) ? value.map(sorted)
  : value === null || typeof value !== 'object' ? value
    : Object.fromEntries(Object.keys(value).sort().map((k) => [k, sorted(value[k])]));

function question(one) {
  const sides = one.sides.map((name) => ({ files: read(path.join(one.folder, name)), main: one.main }));
  const manifest = one.manifest ? fs.readFileSync(path.join(one.folder, 'manifest.json'), 'utf8') : undefined;
  switch (one.tool) {
    case 'migrationDiff': return () => change.migrationDiff(sides[0], sides[1]);
    case 'authorDiffGate': return () => change.authorDiffGate(sides[0], sides[1], manifest);
    case 'packDiff': return () => change.packDiff(sides[0], sides[1]);
    case 'impact': return () => change.impact(sides[0], sides[1], { of: one.of, manifest });
    default: throw new Error('unknown tool ' + one.tool);
  }
}

const totals = {};
const differences = [];
const unexpected = [];
for (const one of cases) {
  const total = totals[one.tool] ??= { cases: 0, same: 0, different: 0, refused: 0, otherWording: 0, reports: 0, ms: [] };
  const run = question(one);
  const started = performance.now();
  let answer;
  try { answer = run(); } catch (crash) { answer = { crashed: String(crash && crash.stack || crash) }; }
  total.ms.push(performance.now() - started);
  total.cases++;

  // impact's reference is already the Python's composition of the Java answers; the others are the Java's own.
  const java = one.tool === 'impact' ? impacts[one.id] : expected.get(one.id);
  const want = java.problem !== undefined ? { problem: normalize(java.problem, one.folder, one.tool).trim() }
    : { report: normalize(java.report, one.folder, one.tool) };
  let same;
  if (want.problem !== undefined) {
    total.refused++;
    same = answer.problem !== undefined && answer.problem.replace(/\r\n/g, '\n').trim() === want.problem;
    // Refused by the Python's own composer (see run.py): the converted tools must refuse too, in the Java's words.
    if (!same && java.anyWording && answer.problem) { total.otherWording++; same = true; }
  } else {
    total.reports++;
    // impact's report is put together in another language: the order of its keys is not part of the answer.
    const shape = one.tool === 'impact' ? sorted : (value) => value;
    same = answer.report !== undefined && JSON.stringify(shape(answer.report)) === JSON.stringify(shape(want.report));
  }
  if (same) total.same++;
  else {
    total.different++;
    differences.push({ id: one.id, tool: one.tool, java: want, js: answer });
  }

  // Known pairs: the right answer, not only the same one.
  for (const [who, said] of [['java', want], ['js', answer]]) {
    if (!one.expect) break;
    const report = said.report;
    const problems = [];
    if (!report) problems.push('no report: ' + JSON.stringify(said).slice(0, 300));
    else {
      const classification = report.classification ?? report.migrationClassification?.report?.classification;
      if (one.expect.classification && classification !== one.expect.classification) problems.push('classification ' + classification);
      if (one.expect.status && report.status !== one.expect.status) problems.push('status ' + report.status);
      if (one.expect.codes) {
        const codes = [...new Set((report.diagnostics ?? []).map((d) => d.code))].sort().join(',');
        if (codes !== [...one.expect.codes].sort().join(',')) problems.push('codes ' + codes);
      }
    }
    if (problems.length) unexpected.push({ id: one.id, who, expected: one.expect, got: problems });
  }
}

// The one-file build holds the validator too. Either of them may be the first call of a process, and then they take turns.
if (typeof change.validateModel === 'function') {
  const model = { dslVersion: '3.0.0', namespace: 'shop', version: '1.0.0',
    concepts: [{ name: 'Note', fields: [{ name: 'id', type: 'uuid', id: true, required: true }] }] };
  const turns = `const both = require(process.argv[1]), model = ${JSON.stringify(model)};
    const validate = () => both.validateModel(model).status !== 'failed';
    const compare = () => both.migrationDiff(model, model).report?.classification === 'METADATA_ONLY';
    const order = process.argv[2] === 'validate' ? [validate, compare] : [compare, validate];
    process.stdout.write(String([...order, ...order].every((one) => one())));`;
  for (const first of ['validate', 'compare']) {
    let said;
    try {
      said = execFileSync(process.execPath, ['-e', turns, path.resolve(bundle), first], { encoding: 'utf8', timeout: 60000 });
    } catch (failed) {
      said = String(failed.message);
    }
    if (said !== 'true') unexpected.push({ id: `validator and change in one file, ${first} first`, got: said.slice(0, 300) });
  }
}

fs.writeFileSync(differencesFile, differences.map((d) => JSON.stringify(d)).join('\n') + (differences.length ? '\n' : ''));
for (const total of Object.values(totals)) {
  const ms = total.ms.sort((a, b) => a - b);
  total.medianMs = Math.round(ms[Math.floor(ms.length / 2)] * 10) / 10;
  total.p95Ms = Math.round(ms[Math.floor(ms.length * 0.95)] * 10) / 10;
  total.slowestMs = Math.round(ms[ms.length - 1]);
  delete total.ms;
}
console.log(JSON.stringify({ totals, unexpected }));
