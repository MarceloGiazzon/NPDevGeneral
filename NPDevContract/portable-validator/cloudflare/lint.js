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
  var FILLS_OWNER = ['$user.id', '$user.actorId', 'parentField(']; // a default that is the caller, or what the parent names
  var IDENT = new RegExp('[A-Za-z_]' + WORD + '*', 'gu');
  // Python's re.I also takes the dotted capital I and the dotless i for an i.
  var PROMISE = /separate|[i\u0130\u0131]solated|segregat|[i\u0130\u0131]mmutable|append-only|cannot be (ed[i\u0130\u0131]ted|deleted)/iu;
  var ROLE_TEST = new RegExp('^' + SPACE + '\\$user\\.roles\\.contains\\(' + SPACE + '(?:role\\(' + SPACE
    + '(?:\'([^\'"]*)\'|"([^\'"]*)")' + SPACE + '\\)|\'([^\'"]*)\'|"([^\'"]*)")' + SPACE + '\\)' + SPACE + '$', 'u');
  var LABEL_KEYS = ['label', 'shortLabel', 'actionLabel']; // schema: localizableLabel
  var LOCALE_TAG = /^[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*$/;
  var NOT_A_LOCAL_FILE = /^(?:[A-Za-z][A-Za-z0-9+.-]*:|[\\/])/;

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

  // A file's content is read into plain objects, or into Maps that keep the keys in the order they were written.
  function get(value, key) { return value instanceof Map ? value.get(key) : value[key]; }
  function keysOf(value) { return value instanceof Map ? Array.from(value.keys()) : Object.keys(value); }

  /** The file a {"$ref": "x.json"} entry names, as a path from the model's folder; null when it names none. */
  function namedFile(item, folder) {
    if (!isObject(item) || keysOf(item).join() !== '$ref') return null;
    var ref = get(item, '$ref');
    if (typeof ref !== 'string' || !/\.json$/i.test(ref) || NOT_A_LOCAL_FILE.test(ref)) return null;
    var out = [], parts = (folder + ref).replace(/\\/g, '/').split('/');
    for (var i = 0; i < parts.length; i++) {
      if (parts[i] === '..') { if (!out.length) return null; out.pop(); }
      else if (parts[i] !== '' && parts[i] !== '.') out.push(parts[i]);
    }
    return out.join('/');
  }

  /** What a file of the author holds; null when it did not come, is no JSON object or is a pack. */
  function fragment(files, path, parse) {
    if (!path || !has(files, path) || typeof files[path] !== 'string') return null;
    var content;
    try { content = parse(files[path]); } catch (broken) { return null; }
    return isObject(content) && typeof get(content, 'pack') !== 'string' ? content : null;
  }

  /**
   * `items` with the $ref entries replaced as the DSL composes them: a file with a list of the same name gives its entries
   * (their own $refs count from its folder), any other file is one entry. A file is read once, so a cycle ends.
   */
  function spliced(items, key, files, main, origin, parse) {
    var out = [], seen = new Set([main]), waiting = [{ items: items, at: 0, folder: main.slice(0, main.lastIndexOf('/') + 1), source: '' }];
    while (waiting.length) {
      var top = waiting[waiting.length - 1];
      if (top.at >= top.items.length) { waiting.pop(); continue; }
      var item = top.items[top.at++], path = namedFile(item, top.folder);
      var content = seen.has(path) ? null : fragment(files, path, parse);
      if (content === null) {
        out.push(item);
        if (top.source && isObject(item)) origin.set(item, top.source);
        continue;
      }
      seen.add(path);
      var inner = get(content, key);
      if (Array.isArray(inner)) waiting.push({ items: inner, at: 0, folder: path.slice(0, path.lastIndexOf('/') + 1), source: path });
      else { out.push(content); origin.set(content, path); }
    }
    return out;
  }

  /** The model with the author's own files put in, and the file of each entry that came from one: { model, origin }. */
  function withFragments(model, files, main, parse) {
    var origin = new Map();
    if (!isObject(files)) return { model: model, origin: origin };
    function copy(value) { return value instanceof Map ? new Map(value) : Object.fromEntries(Object.entries(value)); }
    function put(object, key, value) { if (object instanceof Map) object.set(key, value); else object[key] = value; }
    var whole = copy(model);
    keysOf(model).forEach(function (key) {
      var value = get(model, key);
      if (key !== 'packs' && key !== 'modules' && Array.isArray(value)) put(whole, key, spliced(value, key, files, main, origin, parse));
    });
    var back = get(model, 'backOffice');
    if (isObject(back) && Array.isArray(get(back, 'pages'))) {
      var copied = copy(back);
      put(copied, 'pages', spliced(get(back, 'pages'), 'guidePages', files, main, origin, parse));
      put(whole, 'backOffice', copied);
    }
    return { model: whole, origin: origin };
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

  // Every create path puts a field's own default in before the row check (a literal `default` wins over the expression).
  function filledByDefault(field) {
    var expression = field.defaultExpression;
    return (field.default === undefined || field.default === null) && typeof expression === 'string'
      && FILLS_OWNER.some(function (one) { return expression.indexOf(one) >= 0; });
  }

  // One own-record field that a create may leave blank is enough: the others then name somebody who is set later (a courier,
  // a merchant), and "== null" for them would open every unassigned row to that role.
  function ownerWrite(concept, out) {
    var write = access(concept, 'write');
    var declared = new Map(fieldsOf(concept).map(function (field) { return [field.name, field]; }));
    var owners = Array.from(new Set(Array.from(write.matchAll(OWNER_WRITE), function (found) { return found[1]; })));
    var wayIn = owners.some(function (owner) {
      return filledByDefault(declared.get(owner) || {})
        || new RegExp('(?<!' + WORD + ')' + owner + SPACE + '==' + SPACE + 'null', 'u').test(write);
    });
    if (wayIn) return;
    owners.sort(byCodePoint).forEach(function (field) {
      if (!declared.has(field) && has(concept, 'specializes')) return; // an inherited field: its default cannot be read here
      out.push(diag('warning', 'LINT_OWNER_WRITE_NO_BLANK', '/concepts/' + concept.name + '/access/write',
        concept.name + ".access.write requires '" + field + " == $user.id', and nothing lets a create leave " + field
        + ' blank: ' + field + ' has no defaultExpression $user.id and the rule has no \'' + field
        + " == null', so such a create is refused.",
        'If that role creates its own records, give ' + field + ' defaultExpression $user.id. If somebody else sets ' + field
        + " afterwards, nothing is wrong. Adding '" + field + " == null' also lets the role change rows that have no "
        + field + '.'));
    });
  }

  /** The parts of a rule between the `operator`s that stand outside brackets and quotes. */
  function terms(rule, operator) {
    var parts = [], depth = 0, quote = '', start = 0, at = 0;
    while (at < rule.length) {
      var ch = rule[at];
      if (quote) {
        if (ch === '\\') at++;
        else if (ch === quote) quote = '';
      } else if (ch === "'" || ch === '"') quote = ch;
      else if (ch === '(' || ch === '[') depth++;
      else if (ch === ')' || ch === ']') depth--;
      else if (depth === 0 && rule.startsWith(operator, at)) {
        parts.push(rule.slice(start, at));
        start = at = at + operator.length;
        continue;
      }
      at++;
    }
    parts.push(rule.slice(start));
    return parts;
  }

  /** The role that a term asks for and nothing else, else null. */
  function role(term) {
    var found = ROLE_TEST.exec(term);
    if (!found) return null;
    if (found[3] === undefined && found[4] === undefined) return 'role ' + (found[1] !== undefined ? found[1] : found[2]);
    return found[3] !== undefined ? found[3] : found[4];
  }

  /** True when every way of reading the child goes through a role that reads every row of the parent. */
  function showsNoHiddenRow(parentRead, childRead) {
    if (!childRead || (parentRead + childRead).indexOf('?') >= 0) return false; // a ternary or ?? binds looser than ||
    var everyRow = new Set(terms(parentRead, '||').map(role).filter(function (one) { return one !== null; }));
    return terms(childRead, '||').every(function (term) {
      return terms(term, '&&').some(function (part) { return everyRow.has(role(part)); });
    });
  }

  function children(model, concept, out) {
    if (!ROW_RESTRICTED.test(access(concept, 'read'))) return;
    concepts(model).forEach(function (child) {
      fieldsOf(child).forEach(function (field) {
        var ref = field.reference;
        if (field.type !== 'reference' || !isObject(ref) || ref.target !== concept.name) return;
        if (ROW_FILTER.test(access(child, 'read')) || showsNoHiddenRow(access(concept, 'read'), access(child, 'read'))) return;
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

  // REG-364: a database cascade deletes (nullify rewrites) child rows WITHOUT their own row rules. A parent with its
  // own access.delete is the fix this finding asks for: who may delete the parent decides for its children too.
  function cascade(model, concept, out) {
    var guard = access(concept, 'delete') ? 'access.delete'
      : access(concept, 'write').indexOf('parentField(') >= 0 ? 'the parentField rule in access.write' : '';
    if (!guard) return;
    var guarded = new Set();
    concepts(model).forEach(function (one) { if (access(one, 'delete')) guarded.add(one.name); });
    fieldsOf(concept).forEach(function (field) {
      var ref = field.reference, onDelete = isObject(ref) ? ref.onDelete : undefined;
      if (onDelete !== 'cascade' && onDelete !== 'nullify') return;
      if (guarded.has(ref.target)) return;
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

  /** The entries of a translated label that hold another language: {"default": "Refund", "pt-BR": ...}. */
  function translations(key, value) {
    if (LABEL_KEYS.indexOf(key) < 0 || !isObject(value) || typeof get(value, 'default') !== 'string') return [];
    return keysOf(value).filter(function (tag) {
      return typeof get(value, tag) === 'string' && LOCALE_TAG.test(tag) && tag.split('-')[0].toLowerCase() !== 'en';
    });
  }

  /** The first text with a character beyond ASCII, in the order it stands: { path, text, code, source }, or null. */
  function nonAscii(model, origin) {
    var waiting = [[model, '', null, '']];
    while (waiting.length) {
      var next = waiting.pop(), value = next[0], path = next[1], key = next[2], source = origin.get(value) || next[3];
      if (typeof value === 'string') {
        var found = /[^\x00-\x7f]/u.exec(value);
        if (found) return { path: path, text: value, code: found[0].codePointAt(0), source: source };
      } else if (value !== null && typeof value === 'object') {
        var list = Array.isArray(value), skip = translations(key, value);
        var entries = value instanceof Map || list ? Array.from(value.entries()) : Object.entries(value);
        for (var i = entries.length - 1; i >= 0; i--) {
          if (skip.indexOf(entries[i][0]) < 0) waiting.push([entries[i][1], path + '/' + entries[i][0], list ? null : entries[i][0], source]);
        }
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

  function language(whole, model, text, files, main, out) {
    var found = nonAscii(whole.model, whole.origin);
    if (!found) return;
    if (typeof text === 'string') {
      var written = withFragments(asWritten(text), files, main, function (one) { JSON.parse(one); return asWritten(one); });
      found = nonAscii(written.model, written.origin) || found;
    }
    out.push(diag('warning', 'LINT_NON_ENGLISH', found.path || '/',
      'Non-ASCII character U+' + hex(found.code, 4).toUpperCase() + " in '" + first(found.text, 60) + "'. Everything in a model is English and "
      + 'unaccented.' + (found.source ? ' (in ' + found.source + ')' : ''),
      "Translate it (for example 'correction letter (CC-e)', 'refund'). Only a label holds another language, "
      + 'beside the English one: {"default": "Refund", "pt-BR": "Reembolso"}.'));
  }

  /**
   * All lint diagnostics for one parsed model, in a stable order. Never raises on odd shapes. `text`, when it is at hand, is the
   * JSON that `model` was read from: only with it is the text that LINT_NON_ENGLISH names always the one Python names. `files`:
   * for a model in several files, each one's text under its path from the model's folder; `main` is the model among them.
   */
  function lintModel(model, text, files, main) {
    if (!isObject(model)) return [];
    var home = main || 'model.json', whole = withFragments(model, files, home, JSON.parse), full = whole.model, out = [];
    concepts(full).forEach(function (concept) {
      ownerWrite(concept, out);
      children(full, concept, out);
      derived(concept, out);
      cascade(full, concept, out);
    });
    promise(full, out);
    if (whole.origin.size) {
      var where = new Map();
      concepts(full).forEach(function (concept) { if (!where.has(concept.name)) where.set(concept.name, whole.origin.get(concept)); });
      out.forEach(function (finding) {
        var parts = finding.path.split('/');
        var file = parts.length > 2 && parts[1] === 'concepts' ? where.get(parts[2]) : undefined;
        if (file) finding.message += ' (in ' + file + ')';
      });
    }
    language(whole, model, text, files, home, out);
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
