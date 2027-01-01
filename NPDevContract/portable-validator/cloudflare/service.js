// What the validation service answers, over the generated validator: the contract npdev-validation-service.v1 and the MCP
// messages. The page (in the visitor's browser) and the Worker (for chat AIs) use this same file. The Python twin is
// NPDevMcp/validation_service.py; check.py compares the two.
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory(require('./lint.js'), require('./pack.js'));
  else root.NPDevService = factory(root.NPDevLint, root.NPDevPack);
})(typeof globalThis === 'object' ? globalThis : this, function (lint, packs) {
  'use strict';
  var CONTRACT = 'npdev-validation-service.v1', VERSION = '1.5.0', MAX_CHARACTERS = 2 * 1024 * 1024, MAX_FILES = 512;
  var FIELDS = ['severity', 'code', 'path', 'message', 'suggestedFix', 'hint', 'layer', 'concept', 'section', 'helpKey',
    'boundaryId', 'location', 'why'];

  function plural(count, word) { return count + ' ' + word + (count === 1 ? '' : 's'); }
  function isObject(value) { return value !== null && typeof value === 'object' && !Array.isArray(value); }

  function nextStep(status, summary) {
    if (status === 'passed') return 'The model is valid. You can stop.';
    if (status === 'warning') return 'The model is valid. The ' + plural(summary.warnings, 'warning') + (summary.warnings === 1 ? ' is an optional improvement.' : ' are optional improvements.');
    return 'Fix the ' + plural(summary.errors, 'error') + ' below and validate again. Warnings are optional.';
  }

  function envelope(status, summary, next, started) {
    return { contractVersion: CONTRACT, status: status, summary: summary, nextStep: next, diagnostics: [], truncated: null,
      autoFixable: [], service: { elapsedMs: Math.max(0, Date.now() - started), validator: 'javascript', serviceVersion: VERSION } };
  }

  function rejected(code, message, next, started, where) {
    var answer = envelope('rejected', { errors: 0, warnings: 0 }, next, started);
    answer.code = code;
    answer.message = message;
    if (where) { answer.line = where.line; answer.column = where.column; }
    return answer;
  }

  // ---- a model in several files (validation_service.bundle_files and missing_files)

  /** `./a/../b.json` to `b.json`; null for a name that is no plain relative path. */
  function plainPath(name) {
    var out = [], parts = String(name).replace(/\\/g, '/').split('/');
    for (var i = 0; i < parts.length; i++) {
      if (parts[i] === '' || parts[i] === '.') continue;
      if (parts[i] === '..') { if (!out.pop()) return null; continue; }
      if (!/^[^\u0000-\u001f<>:"|?*]*[^\u0000-\u001f<>:"|?*. ]$/.test(parts[i])) return null;
      out.push(parts[i]);
    }
    return out.join('/') || null;
  }

  /**
   * The files of one model as texts, and which one is the model: { files, main }, or { problem }. `files` holds the files that
   * the model names by "$ref", each under its path from the model's folder; without `model`, the model.json among them is the model.
   */
  function bundle(model, files) {
    var texts = {}, names = isObject(files) ? Object.keys(files) : null, size = 0, main = 'model.json';
    if (!names) return { problem: '`files` must be an object: {"fragments/orders.json": <its content>, ...}.' };
    if (names.length > MAX_FILES) return { problem: 'More than ' + MAX_FILES + ' files.' };
    for (var i = 0; i < names.length; i++) {
      var path = plainPath(names[i]), content = files[names[i]];
      if (!path) return { problem: 'Not a relative path inside the model\'s folder: ' + names[i] };
      if (typeof content !== 'string' && (content === null || typeof content !== 'object')) return { problem: 'The content of ' + path + ' must be JSON.' };
      texts[path] = typeof content === 'string' ? content.replace(/^\uFEFF/, '') : JSON.stringify(content);
      size += texts[path].length;
    }
    if (model !== undefined && model !== null) texts[main] = typeof model === 'string' ? model.replace(/^\uFEFF/, '') : JSON.stringify(model);
    else {
      var depth = function (path) { return path.split('/').length; };
      var found = Object.keys(texts).filter(function (path) { return /(^|\/)model\.json$/.test(path); })
        .sort(function (a, b) { return depth(a) - depth(b); });
      if (!found.length) return { problem: 'No model.json: send it as `model`, and in `files` the files it points to.' };
      if (found[1] && depth(found[1]) === depth(found[0])) return { problem: 'Two models: ' + found[0] + ' and ' + found[1] + '. Send one.' };
      main = found[0];
    }
    if (size + texts[main].length > MAX_CHARACTERS) return { tooLarge: true, problem: 'The model is larger than the 2 MB limit.' };
    return { files: texts, main: main };
  }

  /**
   * The report about a model in several files. npdev.lock holds the digest of every pack's exact bytes, and a chat AI never
   * sends the same bytes again: a lock that does not fit, or did not come, is worked out from the packs that arrived.
   */
  function check(validator, files, main) {
    var report = validator.validateFiles(files, main);
    var locked = withLock(validator, files, main, report.diagnostics.map(function (d) { return d.message; }).join(' '));
    return locked ? { report: validator.validateFiles(locked, main), relocked: true } : { report: report, relocked: false };
  }

  /** The files with an npdev.lock that fits, when `said` complains about it and every pack arrived; otherwise null. */
  function withLock(validator, files, main, said) {
    if (!/npdev\.lock/.test(said)) return null;
    var made = validator.lockFiles(files, main), all = {};
    if (!made.lock) return null;
    Object.keys(files).forEach(function (path) { all[path] = files[path]; });
    all[main.slice(0, main.lastIndexOf('/') + 1) + 'npdev.lock'] = made.lock;
    return all;
  }

  /** Files under .npdev-packs/ came from GitHub (github.js): the packs, and not-read.json with the reason for each that did not come. */
  var FROM_GITHUB = /^\.npdev-packs\/sha256\/[^\/]+\/pack\.json$/, NOT_READ = '.npdev-packs/not-read.json';

  function tooMuch(files) {
    var names = Object.keys(files);
    return names.length > MAX_FILES || names.reduce(function (size, name) { return size + files[name].length; }, 0) > MAX_CHARACTERS;
  }

  /** Files that are pointed to from the model, or from a file it points to, and did not arrive. */
  function missingFiles(files, main) {
    var missing = [], seen = {}, waiting = [main], home = main.slice(0, main.lastIndexOf('/') + 1), packs = {}, needed = {};
    function has(path) { return Object.prototype.hasOwnProperty.call(files, path); }
    function look(value, folder) {
      if (Array.isArray(value)) return value.forEach(function (one) { look(one, folder); });
      if (!isObject(value)) return;
      var ref = value.$ref;
      if (typeof ref === 'string' && /\.json$/i.test(ref) && !/^([a-z][a-z0-9+.-]*:|[\\/])/i.test(ref)) {
        var path = plainPath(folder + ref);
        if (path && !seen[path]) {
          seen[path] = true;
          if (has(path)) waiting.push(path); else missing.push(path);
        }
      }
      Object.keys(value).forEach(function (key) { look(value[key], folder); });
    }
    seen[main] = true;
    Object.keys(files).forEach(function (path) { if (FROM_GITHUB.test(path)) { seen[path] = true; waiting.push(path); } });
    while (waiting.length) {
      var path = waiting.shift(), content;
      try { content = JSON.parse(files[path]); } catch (broken) { continue; }
      look(content, path.slice(0, path.lastIndexOf('/') + 1));
      if (!isObject(content) || typeof content.pack !== 'string') continue;
      packs[content.pack] = true;
      // A pack that a pack needs stands at packs/<id>/pack.json beside the model, unless the model imports it itself.
      (Array.isArray(content.packs) ? content.packs : []).forEach(function (one) {
        if (!isObject(one) || typeof one.pack !== 'string' || one.from || one.$ref) return;
        var place = home + 'packs/' + one.pack + '/pack.json';
        if (seen[place]) return;
        seen[place] = true;
        if (has(place)) waiting.push(place); else needed[one.pack] = place;
      });
    }
    return missing.concat(Object.keys(needed).filter(function (id) { return !packs[id]; }).map(function (id) { return needed[id]; }));
  }

  /** What to add to an answer whose errors say that a file is not there; empty when nothing is missing. */
  function missingNote(errors, files, main) {
    if (errors.some(function (said) { return /pack 'from: /.test(said); }) && files[NOT_READ]) {
      var reasons = JSON.parse(files[NOT_READ]);
      return ' Not read from GitHub: ' + Object.keys(reasons).slice(0, 10).map(function (from) { return from + ' (' + reasons[from] + ')'; }).join('; ') + '.';
    }
    if (errors.some(function (said) { return /pack 'from: /.test(said); })) return ' A pack named by `from` is not fetched here: check this model on a computer, after `npdev pack add`.';
    if (!errors.some(function (said) { return /not found/i.test(said); })) return '';
    var missing = missingFiles(files, main);
    return missing.length ? ' The model points to ' + plural(missing.length, 'file') + ' that did not arrive: ' + missing.slice(0, 30).join(', ')
      + (missing.length > 30 ? ', ...' : '') + '. Send each one in `files`, under exactly that path.'
      + (Object.keys(files).some(function (path) { return FROM_GITHUB.test(path); }) ? ' A pack that is also on GitHub: name it in `packs` by `from` instead.' : '') : '';
  }

  /** input: JSON text or an object, also wrapped as { model: ... } or { model: ..., files: { path: content } }. options: maxDiagnostics, severity ('all' or 'error'). */
  function validate(validator, input, options) {
    var started = Date.now(), settings = options || {}, model = input, text;
    if (typeof input === 'string') {
      if (input.length > MAX_CHARACTERS) {
        return rejected('too_large', 'The model is larger than the 2 MB limit.', 'The model is larger than the 2 MB limit. Send a smaller model.', started);
      }
      text = input.replace(/^\uFEFF/, '');
      try { model = JSON.parse(text); } catch (broken) { return brokenJson(validator, text, started); }
    }
    if (isObject(model) && isObject(model.files) && Object.keys(model).every(function (key) { return key === 'model' || key === 'files'; })) {
      var several = bundle(model.model, model.files);
      if (several.problem) {
        return several.tooLarge ? rejected('too_large', several.problem, several.problem + ' Send a smaller model.', started)
          : rejected('bad_request', several.problem, several.problem, started);
      }
      text = several.files[several.main];
      try { model = JSON.parse(text); } catch (broken) { return brokenJson(validator, text, started); }
    }
    if (isObject(model) && Object.keys(model).length === 1 && 'model' in model) { model = model.model; text = undefined; }
    if (!isObject(model)) {
      return rejected('not_an_object', 'The body must be one JSON object holding the whole model.json.',
        'The model must be one JSON object ({...}) holding the whole model.json. Send the whole model.json.', started);
    }
    // The text goes in as it was written, so a key written twice is still seen.
    var files = several ? several.files : { 'model.json': text === undefined ? model : text }, main = several ? several.main : 'model.json';
    var packed = typeof model.pack === 'string', checked, report;
    if (packed) report = packReport(validator, files, main, model, text);
    else {
      checked = check(validator, files, main);
      // The access-rule and promise mistakes the validator cannot see; about the model and its own files, never packs or
      // modules, as validation_service.py does.
      report = lint.mergeIntoReport(checked.report, lint.lintModel(model, text, files, main));
    }
    var summary = { errors: report.summary.errors, warnings: report.summary.warnings };
    var answer = envelope(report.status, summary, nextStep(report.status, summary), started);
    var remote = Object.keys(files).filter(function (path) { return FROM_GITHUB.test(path); }).length;
    if (remote) answer.nextStep += ' ' + plural(remote, 'pack') + (remote === 1 ? ' was' : ' were') + ' read from GitHub.';
    if (checked && checked.relocked) answer.nextStep += ' npdev.lock was worked out again from the packs that arrived. On a computer, `npdev pack update` does it, before the app is generated.';
    if (!packed) answer.nextStep += missingNote(report.diagnostics.filter(function (d) { return d.severity === 'error'; }).map(function (d) { return d.message; }),
      several ? files : { 'model.json': text === undefined ? JSON.stringify(model) : text }, main);
    var rank = { error: 0, warning: 1 };
    var ordered = report.diagnostics.filter(function (d) { return settings.severity !== 'error' || d.severity === 'error'; })
      .sort(function (a, b) { return (rank[a.severity] ?? 2) - (rank[b.severity] ?? 2); });
    var limit = Math.max(1, Math.min(parseInt(settings.maxDiagnostics, 10) || 50, 500));
    answer.diagnostics = ordered.slice(0, limit).map(function (d) {
      var item = {};
      FIELDS.forEach(function (field) { if (d[field] !== undefined && d[field] !== null && d[field] !== '') item[field] = d[field]; });
      return item;
    });
    if (ordered.length > limit) answer.truncated = { shown: limit, omitted: ordered.length - limit };
    return packed ? packs.asPack(answer) : answer;
  }

  /**
   * The report about a pack.json: pack.js's checks, else the validator's report on the probe application (stage_pack) with
   * the lint findings about the pack itself, never about the packs it needs. `text` is the pack as it was written.
   */
  function packReport(validator, files, main, model, text) {
    var others = {};
    Object.keys(files).forEach(function (path) { if (path !== main) others[path] = files[path]; });
    var staged = packs.stage(text === undefined ? model : text, others);
    if (!staged.files) return { status: 'failed', summary: { errors: staged.diagnostics.length, warnings: 0 }, diagnostics: staged.diagnostics };
    // Packs that came from GitHub (github.js), with their lock, go along; service.check works the lock out again.
    Object.keys(others).forEach(function (path) { if (FROM_GITHUB.test(path) || /^\.npdev-packs\//.test(path)) staged.files[path] = others[path]; });
    if (others['npdev.lock'] && Object.keys(others).some(function (path) { return FROM_GITHUB.test(path); })) staged.files['npdev.lock'] = others['npdev.lock'];
    return lint.mergeIntoReport(check(validator, staged.files, staged.main).report, lint.lintModel(model, text));
  }

  // Every engine words a JSON error its own way; the validator's own reader says the same everywhere, with line and column.
  function brokenJson(validator, text, started) {
    var found = validator.validateModel(text).diagnostics[0], said = found ? found.message : '';
    var at = / at line (\d+), column (\d+)/.exec(said);
    var where = at ? { line: Number(at[1]), column: Number(at[2]) } : null;
    return rejected('invalid_json', said || 'Invalid JSON.', 'The body is not valid JSON'
      + (where ? ': line ' + where.line + ', column ' + where.column : '') + '. Send the whole model.json as JSON.', started, where);
  }

  /**
   * One JSON-RPC message to its answer, or null for a notification. facts: what build.py took from the Python service.
   * otherTool(name, arguments): { text, isError } from knowledge.js, or null for a name it does not know.
   */
  function mcp(validator, facts, message, otherTool) {
    function fail(code, text) { return { jsonrpc: '2.0', id: message && message.id !== undefined ? message.id : null, error: { code: code, message: text } }; }
    function give(result) { return { jsonrpc: '2.0', id: message.id, result: result }; }
    function text(value, isError) { return { content: [{ type: 'text', text: value }], isError: !!isError }; }
    if (Array.isArray(message)) { message = null; return fail(-32600, 'Batching is not supported'); }
    if (!isObject(message)) { message = null; return fail(-32600, 'Invalid request'); }
    if (message.id === undefined || message.id === null) return null;
    var params = isObject(message.params) ? message.params : {};
    if (message.method === 'initialize') {
      return give({
        protocolVersion: facts.protocolVersions.indexOf(params.protocolVersion) < 0 ? facts.protocolVersions[0] : params.protocolVersion,
        capabilities: { tools: { listChanged: false } }, serverInfo: { name: 'npdev', title: 'NPDev', version: VERSION }, instructions: facts.instructions
      });
    }
    if (message.method === 'ping') return give({});
    if (message.method === 'tools/list') return give({ tools: facts.tools });
    if (message.method !== 'tools/call') return fail(-32601, 'method not found: ' + message.method);
    var given = isObject(params.arguments) ? params.arguments : {};
    if (params.name !== 'npdev_validate') {
      var other = otherTool(params.name, given);
      return other ? give(text(other.text, other.isError)) : fail(-32602, 'unknown tool: ' + params.name);
    }
    var answer = validate(validator, given.files === undefined || given.files === null ? given.model : { model: given.model, files: given.files }, { maxDiagnostics: given.maxDiagnostics || 20, severity: given.severity });
    var result = text(JSON.stringify(answer), answer.status === 'rejected');
    result.structuredContent = answer;
    return give(result);
  }

  return { validate: validate, mcp: mcp, rejected: rejected, bundle: bundle, check: check, withLock: withLock, missingNote: missingNote, plainPath: plainPath, tooMuch: tooMuch };
});
