// The LINT_* diagnostics: mistakes in access rules and promises that the schema and the validator cannot see. The Python original
// is NPDevMcp/pack_lint.py, which says what each code means and why; check_lint.py compares the two.
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.NPDevLint = factory();
})(typeof globalThis === 'object' ? globalThis : this, function () {
  'use strict';
  // In Python \w, \s, \b and re.I are Unicode; here \w, \s and \b mean something else, so they are written out.
  var WORD = '[\\p{L}\\p{N}_]', SPACE = '[\\t-\\r\\x1c-\\x20\\x85\\xa0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000]*';
  var RESTRICTION = '&&' + SPACE + WORD + '+' + SPACE + '==';
  var OWNER_WRITE = new RegExp('&&' + SPACE + '(' + WORD + '+)' + SPACE + '==' + SPACE + '\\$user\\.id', 'gu');
  var ROW_RESTRICTED = new RegExp(RESTRICTION + SPACE + '(\\$user\\.id|false|true)', 'u');
  var ROW_FILTER = new RegExp(RESTRICTION, 'u');
  var IDENT = new RegExp('[A-Za-z_]' + WORD + '*', 'gu');
  // Python's re.I also takes the dotted capital I and the dotless i for an i.
  var PROMISE = /separate|[i\u0130\u0131]solated|segregat|[i\u0130\u0131]mmutable|append-only|cannot be (ed[i\u0130\u0131]ted|deleted)/iu;

  function isObject(value) { return value !== null && typeof value === 'object' && !Array.isArray(value); }
  function has(object, key) { return Object.prototype.hasOwnProperty.call(object, key); }
  /** Python's truth: an empty list or object is false there. */
  function truthy(value) {
    if (value !== null && typeof value === 'object') return Object.keys(value).length > 0;
    return value !== undefined && value !== null && value !== false && value !== 0 && value !== '';
  }
  /** Python slices text by characters, not by UTF-16 units. */
  function first(text, count) { return Array.from(text.slice(0, 2 * count)).slice(0, count).join(''); }
  /** The order of Python's sorted(): by code point. */
  function byCodePoint(a, b) {
    for (var i = 0; i < a.length && i < b.length; i++) {
      var x = a.codePointAt(i), y = b.codePointAt(i);
      if (x !== y) return x - y;
      if (x > 0xffff) i++;
    }
    return a.length - b.length;
  }
  function hex(number, width) { return number.toString(16).padStart(width, '0'); }

  /** What Python writes for a value read from JSON: a reference target that is no text still appears in a message. */
  function pythonText(value) { return typeof value === 'string' ? value : pythonRepr(value); }
  function pythonRepr(value) {
    if (value === undefined || value === null) return 'None';
    if (typeof value === 'boolean') return value ? 'True' : 'False';
    if (typeof value === 'number') {
      if (!isFinite(value)) return value > 0 ? 'inf' : '-inf';
      if (Number.isInteger(value)) return BigInt(value).toString();
      return Math.abs(value) < 1e-4 ? value.toExponential().replace(/-(\d)$/, '-0$1') : String(value);
    }
    if (Array.isArray(value)) return '[' + value.map(pythonRepr).join(', ') + ']';
    if (typeof value !== 'string') return '{' + Object.keys(value).map(function (key) { return pythonRepr(key) + ': ' + pythonRepr(value[key]); }).join(', ') + '}';
    var quote = value.indexOf("'") >= 0 && value.indexOf('"') < 0 ? '"' : "'";
    return quote + value.replace(/[\\'"]|[\p{C}\p{Z}]/gu, function (one) {
      if (one === ' ') return one;
      if (one === '\\' || one === quote) return '\\' + one;
      if (one === '"' || one === "'") return one;
      if (one === '\t' || one === '\n' || one === '\r') return JSON.stringify(one).slice(1, -1);
      var code = one.codePointAt(0);
      return code < 0x100 ? '\\x' + hex(code, 2) : code < 0x10000 ? '\\u' + hex(code, 4) : '\\U' + hex(code, 8);
    }) + quote;
  }

  function diag(severity, code, path, message, fix) {
    return { severity: severity, code: code, path: path, message: message, suggestedFix: fix, layer: 'lint' };
  }
  function named(list) {
    return Array.isArray(list) ? list.filter(function (one) { return isObject(one) && typeof one.name === 'string'; }) : [];
  }
  function concepts(model) { return named(model.concepts); }
  function fieldsOf(concept) { return named(concept.fields); }
  function access(concept, key) {
    var value = isObject(concept.access) ? concept.access[key] : undefined;
    return typeof value === 'string' ? value : '';
  }

  function ownerWrite(concept, out) {
    var write = access(concept, 'write');
    var fields = new Set(Array.from(write.matchAll(OWNER_WRITE), function (found) { return found[1]; }));
    Array.from(fields).sort(byCodePoint).forEach(function (field) {
      if (new RegExp('(?<!' + WORD + ')' + field + SPACE + '==' + SPACE + 'null', 'u').test(write)) return;
      out.push(diag('error', 'LINT_OWNER_WRITE_NO_BLANK', '/concepts/' + concept.name + '/access/write',
        concept.name + ".access.write requires '" + field + " == $user.id' but has no '" + field + " == null' alternative. "
        + 'The row check runs before field defaults are applied, so a create that leaves ' + field + ' blank is refused '
        + 'even when ' + field + ' has defaultExpression $user.id.',
        "Add \"|| $user.roles.contains(role('<role>')) && " + field + ' == null" to the write rule (see the leave pack).'));
    });
  }

  function children(model, concept, out) {
    if (!ROW_RESTRICTED.test(access(concept, 'read'))) return;
    concepts(model).forEach(function (child) {
      fieldsOf(child).forEach(function (field) {
        var ref = field.reference;
        if (field.type !== 'reference' || !isObject(ref) || ref.target !== concept.name) return;
        if (ROW_FILTER.test(access(child, 'read'))) return;
        out.push(diag('warning', 'LINT_CHILD_LESS_RESTRICTED', '/concepts/' + child.name + '/access/read',
          child.name + ' points to ' + concept.name + ', whose read rule restricts rows, but ' + child.name + ' has no row '
          + 'restriction of its own: anyone who may read ' + child.name + ' sees children of rows they cannot see.',
          'Copy the restricting field (owner login or flag) onto ' + child.name + ' and use it in its access.read, '
          + 'or state the limit in metadata.reviewNotes.'));
      });
    });
  }

  function derived(concept, out) {
    var fields = new Map(); // not an object: a field may be named `constructor`
    fieldsOf(concept).forEach(function (field) { fields.set(field.name, field); });
    fields.forEach(function (field) {
      if (typeof field.derivedExpression !== 'string') return;
      new Set(field.derivedExpression.match(IDENT)).forEach(function (name) {
        var used = fields.get(name);
        if (!used || truthy(used.required) || (used.type !== 'decimal' && used.type !== 'integer')
          || has(used, 'default') || has(used, 'defaultExpression')) return;
        out.push(diag('warning', 'LINT_DERIVED_OPTIONAL', '/concepts/' + concept.name + '/fields/' + field.name,
          concept.name + '.' + field.name + " derivedExpression uses optional number '" + name + "': an empty value makes "
          + 'the result null or an error.',
          "Make '" + name + "' required with default 0, or guard the expression."));
      });
    });
  }

  // REG-364: a database cascade deletes (nullify rewrites) child rows WITHOUT their own row rules.
  function cascade(concept, out) {
    var guard = access(concept, 'delete') ? 'access.delete'
      : access(concept, 'write').indexOf('parentField(') >= 0 ? 'the parentField rule in access.write' : '';
    if (!guard) return;
    fieldsOf(concept).forEach(function (field) {
      var ref = field.reference, onDelete = isObject(ref) ? ref.onDelete : undefined;
      if (onDelete !== 'cascade' && onDelete !== 'nullify') return;
      var target = pythonText(ref.target);
      out.push(diag('warning', 'LINT_CASCADE_BYPASSES_RULE', '/concepts/' + concept.name + '/fields/' + field.name,
        concept.name + ': ' + guard + ' is not consulted when ' + target + ' is deleted (onDelete ' + onDelete + ': the database '
        + (onDelete === 'cascade' ? 'deletes' : 'rewrites') + ' the ' + concept.name + ' rows).',
        'Guard ' + target + ' with access.delete, or use onDelete restrict.'));
    });
  }

  function promise(model, out) {
    var summary = isObject(model.metadata) ? model.metadata.summary : undefined;
    if (typeof summary !== 'string') return;
    var sentence = summary.split('. ').find(function (one) { return PROMISE.test(one); });
    if (sentence === undefined) return;
    out.push(diag('warning', 'LINT_UNENFORCED_PROMISE', '/metadata/summary',
      "The summary claims '" + first(sentence, 80) + "'. Make sure an access rule, invariant or terminal lifecycle state "
      + 'enforces it; a reviewNotes sentence does not.',
      'Enforce it in the model, or reword the summary to say what the model really does.'));
  }

  /** The first text with a character beyond ASCII, in the order it stands: { path, text, code }, or null. */
  function nonAscii(model) {
    var waiting = [[model, '']];
    while (waiting.length) {
      var next = waiting.pop(), value = next[0], path = next[1];
      if (typeof value === 'string') {
        var found = /[^\x00-\x7f]/u.exec(value);
        if (found) return { path: path, text: value, code: found[0].codePointAt(0) };
      } else if (value !== null && typeof value === 'object') {
        var entries = value instanceof Map || Array.isArray(value) ? Array.from(value.entries()) : Object.entries(value);
        for (var i = entries.length - 1; i >= 0; i--) waiting.push([entries[i][1], path + '/' + entries[i][0]]);
      }
    }
    return null;
  }

  // An object here lists keys like "2" before all others, Python keeps them where they were written: the same text read into Maps.
  function asWritten(text) {
    var tokens = text.match(/"[^"\\]*(?:\\.[^"\\]*)*"|[{}\[\]]|[^\s{}\[\],:"]+/g), at = 0, top = [], open = [top], keys = [];
    while (at < tokens.length) {
      var into = open[open.length - 1], token = tokens[at++], value;
      if (token === '}' || token === ']') { open.pop(); continue; }
      var key = into instanceof Map ? JSON.parse(token) : undefined;
      if (key !== undefined) token = tokens[at++];
      value = token === '{' ? new Map() : token === '[' ? [] : JSON.parse(token);
      if (key === undefined) into.push(value); else into.set(key, value);
      if (token === '{' || token === '[') open.push(value);
    }
    return top[0];
  }

  function language(model, text, out) {
    var found = nonAscii(model);
    if (!found) return;
    if (typeof text === 'string') found = nonAscii(asWritten(text)) || found;
    out.push(diag('warning', 'LINT_NON_ENGLISH', found.path || '/',
      'Non-ASCII character U+' + hex(found.code, 4).toUpperCase() + " in '" + first(found.text, 60) + "'. Everything in a model is English and unaccented.",
      "Translate it (for example 'correction letter (CC-e)', 'refund')."));
  }

  /**
   * All lint diagnostics for one parsed model, in a stable order. Never raises on odd shapes. `text`, when it is at hand, is the
   * JSON that `model` was read from: only with it is the text that LINT_NON_ENGLISH names always the one Python names.
   */
  function lintModel(model, text) {
    if (!isObject(model)) return [];
    var out = [];
    concepts(model).forEach(function (concept) {
      ownerWrite(concept, out);
      children(model, concept, out);
      derived(concept, out);
      cascade(concept, out);
    });
    promise(model, out);
    language(model, text, out);
    return out;
  }

  /** A copy of a validation report with the lint diagnostics appended and the summary and status worked out again. */
  function mergeIntoReport(report, findings) {
    if (!findings.length) return report;
    var summary = Object.assign({}, isObject(report.summary) ? report.summary : {});
    function total(had, severity) {
      return (Math.trunc(Number(had)) || 0) + findings.filter(function (d) { return d.severity === severity; }).length;
    }
    summary.errors = total(summary.errors, 'error');
    summary.warnings = total(summary.warnings, 'warning');
    return Object.assign({}, report, {
      diagnostics: (Array.isArray(report.diagnostics) ? report.diagnostics : []).filter(isObject).concat(findings),
      summary: summary,
      status: summary.errors ? 'failed' : summary.warnings ? 'warning' : 'passed'
    });
  }

  return { lintModel: lintModel, mergeIntoReport: mergeIntoReport };
});
