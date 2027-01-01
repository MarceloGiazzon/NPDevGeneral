// The change tools over the converted Java (npdevCore, defined above by the build). Each side of a change is either one model
// (an object or JSON text) or { files: { 'model.json': text, 'fragments/x.json': text, ... }, main: 'model.json' }, the same
// shape service.bundle gives. Every answer is { report: {...} } or { problem: text }.
(function (root, factory) {
  var change = factory();
  if (typeof module === 'object' && module.exports) Object.assign(module.exports, change);
  else root.NPDevChange = change;
})(typeof globalThis === 'object' ? globalThis : this, function () {
  'use strict';
  var PREFIX = '/files-in-memory/', CACHE = '.npdev-packs/';

  function has(map, key) { return Object.prototype.hasOwnProperty.call(map, key); }
  function isObject(value) { return value !== null && typeof value === 'object' && !Array.isArray(value); }
  function asText(content) { return typeof content === 'string' ? content : JSON.stringify(content); }

  function side(given) {
    if (isObject(given) && isObject(given.files) && typeof given.main === 'string') return given;
    return { files: { 'model.json': given }, main: 'model.json' };
  }

  /** Puts the files of both sides in the converted Java's file system and asks until no file is missing. */
  function ask(sides, question) {
    var texts = {}, folders = {}, mains = sides.map(function (one) {
      var files = side(one.given).files, main = side(one.given).main, prefix = PREFIX + one.name + '/';
      Object.keys(files).forEach(function (name) {
        var plain = name.replace(/\\/g, '/').replace(/^\.?\//, '');
        // Packs read from GitHub. The sides share them: the folder of a pack is named by the digest of its files.
        texts[(plain.indexOf(CACHE) === 0 ? PREFIX : prefix) + plain] = asText(files[name]);
      });
      return prefix + main.replace(/^\.?\//, '');
    });
    Object.keys(texts).forEach(function (path) {
      var parts = path.split('/');
      for (var i = parts.length - 1; i > 0; i--) {
        var folder = parts.slice(0, i).join('/') || '/';
        if (!has(folders, folder)) folders[folder] = Object.create(null);
        folders[folder][parts[i]] = true;
      }
    });
    npdevCore.clearSides();
    if (Object.keys(texts).some(function (path) { return path.indexOf(PREFIX + CACHE) === 0; })) {
      npdevCore.usePackCache(PREFIX + CACHE.slice(0, -1));
    }
    Object.keys(texts).forEach(function (path) { npdevCore.putSideText(path, texts[path]); });
    Object.keys(folders).forEach(function (path) { npdevCore.putSideDirectory(path, Object.keys(folders[path]).join('\n')); });
    var missing = Object.create(null);
    for (;;) {
      var answer = JSON.parse(question(mains));
      if (answer.needs === undefined) return outside(answer);
      if (missing[answer.needs]) return { problem: 'cannot read ' + answer.needs.split(PREFIX).join('') };
      missing[answer.needs] = true;
      npdevCore.putSideMissing(answer.needs);
    }
  }

  /** Paths are shown as baseline/model.json, not as where the converted Java keeps them. */
  function outside(value) {
    if (typeof value === 'string') return value.split(PREFIX).join('');
    if (Array.isArray(value)) return value.map(outside);
    if (!isObject(value)) return value;
    var out = {};
    Object.keys(value).forEach(function (key) { out[key] = outside(value[key]); });
    return out;
  }

  /** `npdev migration diff`: baseline left out means a fresh install. */
  function migrationDiff(baseline, current) {
    var fresh = baseline === undefined || baseline === null;
    var sides = fresh ? [{ name: 'current', given: current }]
      : [{ name: 'current', given: current }, { name: 'baseline', given: baseline }];
    return ask(sides, function (mains) { return npdevCore.migrationDiff(fresh ? '' : mains[1], mains[0]); });
  }

  /** `npdev author diff-gate`. manifest: an object or JSON text, or left out. */
  function authorDiffGate(previous, submitted, manifest) {
    var sides = [{ name: 'previous', given: previous }, { name: 'submitted', given: submitted }];
    var given = manifest !== undefined && manifest !== null && manifest !== '';
    if (given) sides.push({ name: 'manifest', given: { files: { 'manifest.json': manifest }, main: 'manifest.json' } });
    return ask(sides, function (mains) { return npdevCore.authorDiffGate(mains[0], mains[1], given ? mains[2] : ''); });
  }

  /** `npdev pack diff`: two pack.json documents. */
  function packDiff(oldPack, newPack) {
    return ask([{ name: 'baseline', given: oldPack }, { name: 'current', given: newPack }],
      function (mains) { return npdevCore.packDiff(mains[0], mains[1]); });
  }

  // ---- `npdev impact` (npdev_cli.run_impact and the helpers it uses). parity/run.py compares this with the Python.

  var USAGE_TARGET_KINDS = ['field', 'concept', 'query', 'procedure', 'flow', 'event', 'capability', 'generatedAction',
    'aggregate', 'guidePage', 'dataSource', 'domainType', 'invariant', 'parameter'];

  var LIMITATIONS = [
    'xref usage cannot see a reference embedded as a literal INSIDE an expression string, e.g. '
      + 'nextNumber(\'name\') inside a defaultExpression -- the target is real but invisible to '
      + 'reference-rewriting/discovery (R5.3\'s finding, reproduced live for that exact case).',
    'an UNDECIDABLE xref edge (an expression outside the interaction grammar, an untyped $var, '
      + '...) means \'could not be checked\', never \'checked and safe\' -- see this report\'s own '
      + 'xrefUsage.report.counts.undecidable.',
    'pack diff (PACK-13) refuses a broken reference by NAME rather than silently dropping it, '
      + 'but only for references INSIDE the exported/diffed pack\'s own declared members -- a '
      + 'reference from outside the pack pointing INTO it is outside this report\'s view entirely.'];

  function section(status, reason, report) { return { status: status, reason: reason, report: report }; }

  function kindOf(given) {
    var one = side(given), content = has(one.files, one.main) ? one.files[one.main] : undefined, raw = content;
    if (typeof content === 'string') {
      try { raw = JSON.parse(content.replace(/^\uFEFF/, '')); } catch (broken) { return { problem: 'not valid JSON: ' + one.main }; }
    }
    if (!isObject(raw)) return { problem: one.main + ': must be a JSON object' };
    return { kind: typeof raw.pack === 'string' && raw.pack.trim() ? 'pack' : 'model', main: one.main };
  }

  function quoted(text) { // Python's repr of a string
    var mark = text.indexOf("'") >= 0 && text.indexOf('"') < 0 ? '"' : "'";
    return mark + text.replace(/\\/g, '\\\\').split(mark).join('\\' + mark)
      .replace(/\n/g, '\\n').replace(/\r/g, '\\r').replace(/\t/g, '\\t') + mark;
  }

  function knownConcept(names, of) {
    var wanted = of.trim();
    if (wanted.indexOf(':') >= 0 && wanted.indexOf('::') !== 0
        && USAGE_TARGET_KINDS.indexOf(wanted.slice(0, wanted.indexOf(':'))) >= 0) return null;
    return names.indexOf(wanted.split('.')[0]) >= 0;
  }

  function usageMatches(edge, target) {
    var wanted = target.trim();
    if (wanted.indexOf(':') >= 0 && wanted.indexOf('::') !== 0) {
      var prefix = wanted.slice(0, wanted.indexOf(':')), rest = wanted.slice(wanted.indexOf(':') + 1);
      if (USAGE_TARGET_KINDS.indexOf(prefix) >= 0) return edge.toKind === prefix && edge.toName === rest;
    }
    if (edge.toName === wanted) return true;
    if (edge.toKind === 'field') {
      return edge.ownerConcept === wanted || String(edge.toName || '').indexOf(wanted + '.') === 0;
    }
    return false;
  }

  function usage(report, label, of) {
    var edges = report.edges || [], selected = of ? edges.filter(function (e) { return usageMatches(e, of); }) : edges;
    function of_(resolution) { return selected.filter(function (e) { return e.resolution === resolution; }).length; }
    var unresolved = of_('UNRESOLVED'), undecidable = of_('UNDECIDABLE');
    return { model: label, mode: of ? 'usagesOf:' + of : 'all', of: of,
      counts: { matched: selected.length, resolved: selected.length - unresolved - undecidable, unresolved: unresolved,
        undecidable: undecidable },
      modelTotals: report.summary === undefined ? null : report.summary, edges: selected };
  }

  function orNull(value) { return value === undefined ? null : value; }

  // Without a generated app there is no provenance index, so no table names its files (_artifact_impact with {}).
  function artifactImpact(migration) {
    var items = (migration.items || []).filter(function (item) { return isObject(item) && item.table; });
    if (!items.length) return { joined: false, tables: [] };
    var byTable = new Map();
    items.forEach(function (item) {
      var table = String(item.table), entry = byTable.get(table);
      if (!entry) byTable.set(table, entry = { table: table, concept: null, destructive: false, items: [], affected: [] });
      if (item.destructive) entry.destructive = true;
      entry.items.push({ kind: item.kind || '?', column: orNull(item.column), destructive: !!item.destructive,
        description: orNull(item.description) });
    });
    var tables = Array.from(byTable.values()).sort(function (a, b) {
      return (b.destructive - a.destructive) || (a.table < b.table ? -1 : a.table > b.table ? 1 : 0);
    });
    return { joined: false, destructiveCount: tables.filter(function (t) { return t.destructive; }).length, tables: tables };
  }

  /** `npdev impact`. options: { of: 'Concept.field', manifest: {...} }. */
  function impact(baseline, current, options) {
    var of = (options && options.of) || null, manifest = options && options.manifest;
    var withManifest = manifest !== undefined && manifest !== null && manifest !== '';
    var before = kindOf(baseline), after = kindOf(current);
    if (before.problem || after.problem) return { problem: before.problem || after.problem };
    var baselineLabel = 'baseline/' + before.main, currentLabel = 'current/' + after.main;
    if (before.kind !== after.kind) {
      return { problem: '--baseline (' + baselineLabel + ') looks like a ' + before.kind + '.json and --current ('
        + currentLabel + ') looks like a ' + after.kind + '.json -- both must be the same kind of document '
        + '(a model.json pair, or a pack.json pair).' };
    }
    if (after.kind === 'pack' && of) return { problem: '--of only applies to a model.json pair (xref usage has no pack.json input).' };
    if (after.kind === 'pack' && withManifest) {
      return { problem: '--manifest only applies to a model.json pair (the AI Authoring Contract diff-gate has no pack.json input).' };
    }
    var limitations = LIMITATIONS.slice(), problemsFound = false;
    var migrationSection, xrefSection, packSection, authoringSection, artifactSection;
    if (after.kind === 'model') {
      var composed = ask([{ name: 'current', given: current }], function (mains) { return npdevCore.conceptNames(mains[0]); });
      if (composed.problem) return composed;
      if (of && knownConcept(composed.report.concepts, of) === false) {
        limitations.push('--of ' + quoted(of) + ' does not name a concept found in --current\'s fragment-composed '
          + 'view -- xrefUsage below will report 0 matches; this is not necessarily wrong '
          + '(an empty answer is a real answer), but check for a typo or a missing fragment $ref first.');
      }
      var migration = migrationDiff(baseline, current);
      if (migration.problem) return migration;
      migrationSection = section('ran', null, migration.report);
      var xref = ask([{ name: 'current', given: current }], function (mains) { return npdevCore.xref(mains[0]); });
      if (xref.problem) return xref;
      xrefSection = section('ran', null, usage(xref.report, currentLabel, of));
      if (Number((xref.report.summary || {}).unresolved || 0)) problemsFound = true;
      var gate = authorDiffGate(baseline, current, manifest);
      if (gate.problem) return gate;
      authoringSection = section('ran', withManifest ? null
        : 'ran with no --manifest, so it reports the same AUTHORING_MANIFEST_MISSING refusal '
          + '`author diff-gate` itself would without one -- pass --manifest for a real compliance '
          + 'check (renames/removals/security-relevant deltas all declared).', gate.report);
      if (gate.report.status !== 'passed') problemsFound = true;
      packSection = section('notApplicable',
        '--baseline/--current are model.json, not pack.json -- pack diff (PackDiffEngine) has '
        + 'no model.json input. If this app depends on packs, diff their own pack.json files '
        + 'directly with `npdev pack diff`.', null);
      var artifacts = artifactImpact(migration.report);
      artifactSection = section('ran', null, artifacts);
      if (artifacts.destructiveCount) problemsFound = true;
    } else {
      var packs = packDiff(baseline, current);
      if (packs.problem) return packs;
      packSection = section('ran', null, packs.report);
      var reason = '--baseline/--current are pack.json, not model.json -- JsonModelParser cannot parse a '
        + 'pack.json (different required top-level shape), so migration classification / xref '
        + 'usage / the AI Authoring Contract diff-gate have no input here.';
      migrationSection = section('notApplicable', reason, null);
      xrefSection = section('notApplicable', reason, null);
      authoringSection = section('notApplicable', reason, null);
      artifactSection = section('notApplicable', '--baseline/--current are pack.json, not model.json -- provenance joining needs a '
        + 'migration plan, and pack diff has no table-level items to join.', null);
    }
    return { report: { schemaVersion: 'npdev-impact-report.v1', subjectKind: after.kind, baseline: baselineLabel,
      current: currentLabel, of: of, migrationClassification: migrationSection, xrefUsage: xrefSection, packDiff: packSection,
      authoringGate: authoringSection, artifactImpact: artifactSection, limitations: limitations,
      problemsFound: problemsFound } };
  }

  return { migrationDiff: migrationDiff, authorDiffGate: authorDiffGate, packDiff: packDiff, impact: impact };
});
