// What the validation service answers, over the generated validator: the contract npdev-validation-service.v1 and the MCP
// messages. The page (in the visitor's browser) and the Worker (for chat AIs) use this same file. The Python twin is
// NPDevMcp/validation_service.py; check.py compares the two.
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.NPDevService = factory();
})(typeof globalThis === 'object' ? globalThis : this, function () {
  'use strict';
  var CONTRACT = 'npdev-validation-service.v1', VERSION = '1.0.0', MAX_CHARACTERS = 2 * 1024 * 1024;
  var FIELDS = ['severity', 'code', 'path', 'message', 'suggestedFix', 'hint', 'layer', 'concept', 'section', 'helpKey',
    'boundaryId', 'location', 'why'];

  function plural(count, word) { return count + ' ' + word + (count === 1 ? '' : 's'); }
  function isObject(value) { return value !== null && typeof value === 'object' && !Array.isArray(value); }

  function nextStep(status, summary) {
    if (status === 'passed') return 'The model is valid. You can stop.';
    if (status === 'warning') return 'The model is valid. The ' + plural(summary.warnings, 'warning') + ' are optional improvements.';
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

  /** input: JSON text or an object, also wrapped as { model: ... }. options: maxDiagnostics, severity ('all' or 'error'). */
  function validate(validator, input, options) {
    var started = Date.now(), settings = options || {}, model = input, text;
    if (typeof input === 'string') {
      if (input.length > MAX_CHARACTERS) {
        return rejected('too_large', 'The model is larger than the 2 MB limit.', 'The model is larger than the 2 MB limit. Send a smaller model.', started);
      }
      text = input.replace(/^\uFEFF/, '');
      try { model = JSON.parse(text); } catch (broken) { return brokenJson(validator, text, started); }
    }
    if (isObject(model) && Object.keys(model).length === 1 && 'model' in model) { model = model.model; text = undefined; }
    if (!isObject(model)) {
      return rejected('not_an_object', 'The body must be one JSON object holding the whole model.json.',
        'The model must be one JSON object ({...}) holding the whole model.json. Send the whole model.json.', started);
    }
    if (typeof model.pack === 'string') {
      return rejected('bad_request', 'This is a pack.json. This service checks a model.json only.',
        'Check the pack inside a model that imports it, or with the NPDev validation service on a computer.', started);
    }
    // The text goes in as it was written, so a key written twice is still seen.
    var report = validator.validateModel(text === undefined ? model : text);
    var summary = { errors: report.summary.errors, warnings: report.summary.warnings };
    var answer = envelope(report.status, summary, nextStep(report.status, summary), started);
    var ordered = ['error', 'warning'].flatMap(function (severity) {
      return settings.severity === 'error' && severity !== 'error' ? []
        : report.diagnostics.filter(function (d) { return d.severity === severity; });
    });
    var limit = Math.max(1, Math.min(parseInt(settings.maxDiagnostics, 10) || 50, 500));
    answer.diagnostics = ordered.slice(0, limit).map(function (d) {
      var item = {};
      FIELDS.forEach(function (field) { if (d[field] !== undefined && d[field] !== null && d[field] !== '') item[field] = d[field]; });
      return item;
    });
    if (ordered.length > limit) answer.truncated = { shown: limit, omitted: ordered.length - limit };
    return answer;
  }

  // Every engine words a JSON error its own way; the validator's own reader says the same everywhere, with line and column.
  function brokenJson(validator, text, started) {
    var found = validator.validateModel(text).diagnostics[0], said = found ? found.message : '';
    var at = / at line (\d+), column (\d+)/.exec(said);
    var where = at ? { line: Number(at[1]), column: Number(at[2]) } : null;
    return rejected('invalid_json', said || 'Invalid JSON.', 'The body is not valid JSON'
      + (where ? ': line ' + where.line + ', column ' + where.column : '') + '. Send the whole model.json as JSON.', started, where);
  }

  /** One JSON-RPC message to its answer, or null for a notification. facts: what build.py took from the Python service. */
  function mcp(validator, facts, message) {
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
        capabilities: { tools: { listChanged: false } }, serverInfo: { name: 'npdev-validator', version: VERSION }, instructions: facts.instructions
      });
    }
    if (message.method === 'ping') return give({});
    if (message.method === 'tools/list') return give({ tools: facts.tools });
    if (message.method !== 'tools/call') return fail(-32601, 'method not found: ' + message.method);
    var given = isObject(params.arguments) ? params.arguments : {};
    if (params.name === 'npdev_core_context') return give(text(given.variant === 'full' ? facts.context.full : facts.context.compact));
    if (params.name === 'npdev_get_schema') {
      var wanted = given.schema_name || 'model', schema = Object.prototype.hasOwnProperty.call(facts.schemas, wanted) ? facts.schemas[wanted] : null;
      return give(schema ? text(schema) : text("Only the 'model' and 'pack' schemas are available here.", true));
    }
    if (params.name !== 'npdev_validate') return fail(-32602, 'unknown tool: ' + params.name);
    var answer = validate(validator, given.model, { maxDiagnostics: given.maxDiagnostics || 20, severity: given.severity });
    var result = text(JSON.stringify(answer), answer.status === 'rejected');
    result.structuredContent = answer;
    return give(result);
  }

  return { validate: validate, mcp: mcp, rejected: rejected };
});
