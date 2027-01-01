// The service's check of a pack.json sent alone: the static checks, then a probe application that imports the pack, for the
// generated validator. The Python twin is stage_pack and _as_pack_payload (NPDevMcp/validation_service.py) over static_errors,
// probe_model and stage_probe (NPDevCli/npdev_relay_pack.py); check_pack.py compares the two.
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.NPDevPack = factory();
})(typeof globalThis === 'object' ? globalThis : this, function () {
  'use strict';
  // Copies of NPDevContract/schemas/pack.schema.json (without its descriptions) and of the "secret" rules of
  // NPDevCli/redaction-rules.json. Do not edit them here: `check_pack.py --fix` rewrites both lines, and the check fails
  // when one differs from its source.
  var SCHEMA = {"type":"object","required":["dslVersion","pack","version"],"properties":{"$schema":{"type":"string"},"dslVersion":{"type":"string","const":"3.0.0"},"pack":{"type":"string","minLength":1,"pattern":"^[a-z][a-z0-9_-]*$"},"namespace":{"type":"string","minLength":1},"version":{"type":"string","minLength":1,"pattern":"^\\d+\\.\\d+\\.\\d+$"},"description":{"type":"string","minLength":1},"packs":{"type":"array","items":{"type":"object","anyOf":[{"required":["pack","version"]},{"required":["from"]},{"required":["$ref"]}],"properties":{"pack":{"type":"string","minLength":1,"pattern":"^[a-z][a-z0-9_-]*$"},"version":{"type":"string","minLength":1,"pattern":"^(\\^)?\\d+\\.\\d+(\\.\\d+)?$"},"from":{"type":"string","minLength":1,"pattern":"^(oci://[A-Za-z0-9][A-Za-z0-9._:/-]*(:[A-Za-z0-9._-]+|@sha256:[0-9a-f]{64})|git\\+(https|http|ssh|file|git)://.+@[A-Za-z0-9][A-Za-z0-9._/-]*)$"},"$ref":{"type":"string","minLength":1,"pattern":"^(?![A-Za-z][A-Za-z0-9+.-]*:)(?!/).*\\.json$"}},"additionalProperties":false}},"requires":{"type":"object","properties":{"roles":{"type":"array","items":{"type":"string","minLength":1}},"capabilities":{"type":"array","items":{"type":"string","minLength":1}},"network":{"type":"array","items":{"type":"string","minLength":1}}},"additionalProperties":false},"concepts":{"type":"array","minItems":1,"items":{"oneOf":[{"$ref":"model.schema.json#/$defs/concept"},{"$ref":"model.schema.json#/$defs/localModelRef"}]}},"domainTypes":{"type":"array","items":{"oneOf":[{"$ref":"model.schema.json#/$defs/domainType"},{"$ref":"model.schema.json#/$defs/localModelRef"}]}},"capabilities":{"type":"array","items":{"oneOf":[{"$ref":"model.schema.json#/$defs/capability"},{"$ref":"model.schema.json#/$defs/localModelRef"}]}},"events":{"type":"array","items":{"oneOf":[{"$ref":"model.schema.json#/$defs/event"},{"$ref":"model.schema.json#/$defs/localModelRef"}]}},"flows":{"type":"array","items":{"oneOf":[{"$ref":"model.schema.json#/$defs/flow"},{"$ref":"model.schema.json#/$defs/localModelRef"}]}},"queries":{"type":"array","items":{"oneOf":[{"$ref":"model.schema.json#/$defs/query"},{"$ref":"model.schema.json#/$defs/localModelRef"}]}},"conversions":{"type":"array","items":{"oneOf":[{"$ref":"model.schema.json#/$defs/conversion"},{"$ref":"model.schema.json#/$defs/localModelRef"}]}},"roles":{"type":"array","items":{"oneOf":[{"$ref":"model.schema.json#/$defs/role"},{"$ref":"model.schema.json#/$defs/localModelRef"}]}},"sequences":{"type":"array","items":{"oneOf":[{"$ref":"model.schema.json#/$defs/sequence"},{"$ref":"model.schema.json#/$defs/localModelRef"}]}},"fieldConventions":{"type":"array","items":{"$ref":"model.schema.json#/$defs/fieldConvention"}},"functions":{"type":"array","items":{"oneOf":[{"$ref":"model.schema.json#/$defs/function"},{"$ref":"model.schema.json#/$defs/localModelRef"}]}},"experiences":{"type":"array","items":{"oneOf":[{"$ref":"model.schema.json#/$defs/experience"},{"$ref":"model.schema.json#/$defs/localModelRef"}]}},"screens":{"type":"array","items":{"oneOf":[{"$ref":"model.schema.json#/$defs/screen"},{"$ref":"model.schema.json#/$defs/localModelRef"}]}},"seeds":{"type":"array","items":{"oneOf":[{"$ref":"model.schema.json#/$defs/seed"},{"$ref":"model.schema.json#/$defs/localModelRef"}]}},"dataImports":{"type":"array","items":{"oneOf":[{"$ref":"model.schema.json#/$defs/dataImport"},{"$ref":"model.schema.json#/$defs/localModelRef"}]}},"propertyScopes":{"type":"array","items":{"oneOf":[{"$ref":"model.schema.json#/$defs/propertyScope"},{"$ref":"model.schema.json#/$defs/localModelRef"}]}},"properties":{"type":"array","items":{"oneOf":[{"$ref":"model.schema.json#/$defs/property"},{"$ref":"model.schema.json#/$defs/localModelRef"}]}},"imports":{"type":"array","items":{"type":"string","minLength":1}},"metadata":{"type":"object"},"augments":{"type":"object","required":["pack","concept"],"properties":{"pack":{"type":"string","minLength":1},"concept":{"type":"string","minLength":1}},"additionalProperties":false},"fragments":{"type":"array","items":{"$ref":"model.schema.json#/$defs/localModelRef"}},"category":{"type":"string","enum":["security","web-ui","crypto","bots","ai-tools","finance","math","other"]},"author":{"type":"string","minLength":1},"forkedFrom":{"type":"object","required":["pack","version"],"properties":{"pack":{"type":"string","minLength":1},"version":{"type":"string","minLength":1},"originAuthor":{"type":"string"}},"additionalProperties":false},"migrations":{"type":"object","propertyNames":{"pattern":"^\\d+\\.\\d+\\.\\d+ -> \\d+\\.\\d+\\.\\d+$"},"additionalProperties":{"type":"array","items":{"oneOf":[{"type":"object","properties":{"op":{"const":"renameField"},"concept":{"type":"string","minLength":1},"from":{"type":"string","minLength":1},"to":{"type":"string","minLength":1}},"required":["op","concept","from","to"],"additionalProperties":false},{"type":"object","properties":{"op":{"const":"renameConcept"},"from":{"type":"string","minLength":1},"to":{"type":"string","minLength":1}},"required":["op","from","to"],"additionalProperties":false},{"type":"object","properties":{"op":{"const":"addField"},"concept":{"type":"string","minLength":1},"field":{"type":"string","minLength":1}},"required":["op","concept","field"],"additionalProperties":false},{"type":"object","properties":{"op":{"const":"dropField"},"concept":{"type":"string","minLength":1},"field":{"type":"string","minLength":1}},"required":["op","concept","field"],"additionalProperties":false}]}}},"firstPublishedVersion":{"type":"string","pattern":"^\\d+\\.\\d+\\.\\d+$"},"private":{"type":"array","items":{"type":"string","minLength":1},"uniqueItems":true},"extensionPoints":{"type":"array","items":{"type":"string","minLength":1},"uniqueItems":true},"signature":{"type":"object","properties":{"algorithm":{"type":"string","enum":["Ed25519","SHA256withRSA"]},"digest":{"type":"string","pattern":"^sha256:[0-9a-f]{64}$"},"value":{"type":"string"},"publicKey":{"type":"string"}},"required":["algorithm","digest","value","publicKey"],"additionalProperties":false},"deprecated":{"type":"object","required":["since","reason"],"properties":{"since":{"type":"string","pattern":"^\\d+\\.\\d+\\.\\d+$"},"reason":{"type":"string","minLength":1},"supersededBy":{"type":"object","required":["pack","version"],"properties":{"pack":{"type":"string","minLength":1,"pattern":"^[a-z][a-z0-9_-]*$"},"version":{"type":"string","minLength":1,"pattern":"^(\\^)?\\d+\\.\\d+(\\.\\d+)?$"}},"additionalProperties":false}},"additionalProperties":false}},"additionalProperties":false};
  var SECRETS = ["(?P<secret>-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----)","(?i)\\b[a-z][a-z0-9+.-]*://[^/\\s:@]+:(?P<secret>[^/\\s@]+)@","(?im)\\b(?:authorization|proxy-authorization|x-api-key|api-key)\\s*:\\s*(?P<secret>[^\\r\\n]+)","(?i)\\b(?:bearer|basic)\\s+(?P<secret>[A-Za-z0-9._~+/=-]{8,})","(?P<secret>\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,})","(?P<secret>\\bsk-ant-[A-Za-z0-9_-]{16,})","(?P<secret>\\bsk-[A-Za-z0-9_-]{16,})","(?P<secret>\\bgsk_[A-Za-z0-9]{16,})","(?P<secret>\\bAIza[0-9A-Za-z_-]{35})","(?P<secret>\\bnvapi-[A-Za-z0-9_-]{20,})","(?P<secret>\\bhf_[A-Za-z0-9]{30,})","(?P<secret>\\b(?:gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{40,}))","(?P<secret>\\bxox[abposr]-[A-Za-z0-9-]{10,})","(?P<secret>\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b)","(?i)\\b[A-Za-z0-9_.-]*?(?:password|passwd|passphrase|pass|pwd|secret|token|api[_-]?key|apikey|(?:secret|access|private)[_-]?key|credentials?)[\\\"']?\\s*[=:]\\s*(?P<secret>\\\"[^\\\"]*\\\"|'[^']*'|[^\\s;&,\\\"'<]+)"];

  var PACK_ID = /^[a-z][a-z0-9_-]{0,63}$/, SEMVER = /^\p{Nd}+\.\p{Nd}+\.\p{Nd}+$/u;
  var NPDEV_OWNED = ['signature', 'migrations', 'firstPublishedVersion', 'forkedFrom'];
  var HUMAN_TEXT = ['label', 'description', 'title', 'placeholder', 'hint', 'message', 'emptyText', 'displayName'];
  var NOT_ENGLISH = /(?![\x00-\x7f])\p{L}/u;
  var EXAMPLES = ['default', 'defaultValue', 'example', 'examples', 'const'];
  var VALUE_KEYS = EXAMPLES.concat('value', 'defaultExpression', 'derivedExpression');
  // What a property's definition says about its value; any other key in it is read as carrying a value.
  var DESCRIPTIVE = ('type format name label shortLabel title description classification required sensitive system nullable unique '
    + 'minLength maxLength min max minimum maximum precision scale digits minItems maxItems uniqueItems pattern regex checksum '
    + '$ref schemaRef conceptRef').split(' ');
  var PROBE = { name: 'Probe', ui: { label: 'Probe' }, access: { read: 'true', write: 'true' },
    fields: [{ name: 'id', type: 'uuid', id: true, required: true }] };

  function isObject(value) { return value !== null && typeof value === 'object' && !Array.isArray(value); }
  function has(object, key) { return Object.prototype.hasOwnProperty.call(object, key); }
  function list(value) { return Array.isArray(value) ? value : []; }
  function add(target, values) { values.forEach(function (one) { if (target.indexOf(one) < 0) target.push(one); }); }
  /** Python's truth: an empty list or object is false there. */
  function truthy(value) { return value !== null && typeof value === 'object' ? Object.keys(value).length > 0 : !!value; }
  /** Python counts and slices text by characters, not by UTF-16 units. */
  function characters(text) { return Array.from(text); }
  /** Python's json.dumps escapes by default everything outside ASCII. */
  function ascii(json) { return json.replace(/[\u007f-\uffff]/g, function (one) { return '\\u' + one.charCodeAt(0).toString(16).padStart(4, '0'); }); }
  /** Python's repr of a text. */
  function repr(text) {
    var quote = text.indexOf("'") >= 0 && text.indexOf('"') < 0 ? '"' : "'";
    return quote + text.replace(/[\\'"]|[\p{C}\p{Z}]/gu, function (one) {
      if (one === '\\' || one === quote) return '\\' + one;
      if (one === ' ' || one === '"' || one === "'") return one;
      if (one === '\t' || one === '\n' || one === '\r') return JSON.stringify(one).slice(1, -1);
      var code = one.codePointAt(0), width = code < 0x100 ? 2 : code < 0x10000 ? 4 : 8;
      return (width === 2 ? '\\x' : width === 4 ? '\\u' : '\\U') + code.toString(16).padStart(width, '0');
    }) + quote;
  }

  // ---- the text of pack.json, as json.dumps(pack, indent=2, ensure_ascii=False) writes it

  /** A number of the file as Python writes it back: 0.0 stays 0.0, 1E-7 becomes 1e-07. */
  function number(literal) {
    if (!/[.eE]/.test(literal)) return literal === '-0' ? '0' : literal;
    var value = Number(literal), size = Math.abs(value);
    if (!isFinite(value)) return literal;
    if (size && (size >= 1e16 || size < 1e-4)) return value.toExponential().replace(/e([+-])(\d)$/, 'e$10$2');
    var short = Object.is(value, -0) ? '-0' : String(value);
    return short.indexOf('.') < 0 ? short + '.0' : short;
  }

  // `source` is the text the pack came as; a parsed object no longer knows how its numbers were written.
  function written(pack, source) {
    if (source === undefined) return JSON.stringify(pack, null, 2);
    var marked = source.replace(/("[^"\\]*(?:\\.[^"\\]*)*")|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/g,
      function (found, text) { return text || '"\\u0000' + number(found) + '"'; });
    return JSON.stringify(JSON.parse(marked), null, 2).replace(/"\\u0000([^"\\]*)"/g, '$1');
  }

  // ---- pack.schema.json (npdev_jsonschema.validate, for the keywords that schema uses)

  var UNCHECKED = {};
  var KEYWORDS = ['type', 'const', 'enum', 'pattern', 'minLength', 'minItems', 'uniqueItems', 'required', 'properties',
    'additionalProperties', 'propertyNames', 'items', 'anyOf', 'oneOf'];

  // errors gets [path, message]. A "$ref" into model.schema.json is not followed: Python raises there, and then the
  // schema says nothing at all about the pack (the validator checks those members on the probe).
  function schemaErrors(schema, value, path, errors) {
    if (!Object.keys(schema).every(function (key) { return KEYWORDS.indexOf(key) >= 0; })) throw UNCHECKED;
    function say(message) { errors.push([path || '/', message]); }
    var kind = value === null ? 'null' : Array.isArray(value) ? 'array' : typeof value;
    if (has(schema, 'type')) {
      var types = [].concat(schema.type);
      if (types.indexOf(kind) < 0 && !(types.indexOf('integer') >= 0 && Number.isInteger(value))) return say('must be ' + types.join(' or '));
    }
    if (has(schema, 'const') && value !== schema.const) say('must equal ' + repr(schema.const));
    if (schema.enum && schema.enum.indexOf(value) < 0) say('must be one of the allowed values');
    ['anyOf', 'oneOf'].forEach(function (keyword) {
      if (!schema[keyword]) return;
      var matched = [], failed = [];
      schema[keyword].some(function (branch, at) {
        var own = [];
        schemaErrors(branch, value, path, own);
        if (own.length) failed.push([at, own]); else matched.push(at);
        return keyword === 'anyOf' && !own.length;
      });
      if (!matched.length) {
        say('matched none of the allowed shapes -- ' + failed.slice(0, 3).map(function (one) {
          return '[' + one[0] + '] ' + one[1].slice(0, 2).map(function (error) { return error[0] + ' ' + error[1]; }).join(', ');
        }).join('; '));
      } else if (keyword === 'oneOf' && matched.length > 1) say('matched more than one allowed shape ([' + matched.join(', ') + '])');
    });
    if (kind === 'string') {
      var length = characters(value).length;
      if (length < schema.minLength) say('must be at least ' + schema.minLength + ' characters (is ' + length + ')');
      // Python's \d is any digit, and its $ also stands before a last line break.
      if (schema.pattern && !new RegExp(schema.pattern.replace(/\\d/g, '\\p{Nd}').replace(/\$$/, '(?=\\n?$)'), 'u').test(value)) {
        say('must match ' + schema.pattern);
      }
    } else if (kind === 'array') {
      if (value.length < schema.minItems) say('must have at least ' + schema.minItems + ' item(s) (has ' + value.length + ')');
      if (schema.uniqueItems && new Set(value.map(function (one) { return JSON.stringify(one); })).size < value.length) say('items must be unique');
      if (schema.items) value.forEach(function (one, at) { schemaErrors(schema.items, one, path + '/' + at, errors); });
    } else if (kind === 'object') {
      (schema.required || []).forEach(function (key) { if (!has(value, key)) say('is missing the required property ' + repr(key)); });
      Object.keys(value).forEach(function (key) {
        if (schema.properties && has(schema.properties, key)) schemaErrors(schema.properties[key], value[key], path + '/' + key, errors);
        else if (schema.additionalProperties === false) say('has an unexpected property ' + repr(key));
        else if (isObject(schema.additionalProperties)) schemaErrors(schema.additionalProperties, value[key], path + '/' + key, errors);
        if (schema.propertyNames) schemaErrors(schema.propertyNames, key, path + '/' + key + '<name>', errors);
      });
    }
  }

  // ---- secrets (has_secret)

  // Python's rules with a limit on each run that would else be tried again from every place: without it one crafted text of
  // 40 kB keeps the public service busy for seconds, and 2 MB for hours. A private key's body holds no "-----".
  var LIMITS = [['[\\s\\S]*?', '(?:(?!-----)[\\s\\S])*?'], ['_.-]*?', '_.-]{0,64}?'], ['+.-]*://', '+.-]{0,64}://'],
    ['eyJ[A-Za-z0-9_-]{8,}', 'eyJ[A-Za-z0-9_-]{8,256}']];
  var secretRules = null;
  function secretIn(text) {
    // Python's \b follows the letters of every language, JavaScript's only the ASCII ones.
    var edge = '(?:(?<![\\p{L}\\p{N}_])(?=[\\p{L}\\p{N}_])|(?<=[\\p{L}\\p{N}_])(?![\\p{L}\\p{N}_]))';
    secretRules = secretRules || SECRETS.map(function (pattern) {
      var flags = /^\(\?([ims]+)\)/.exec(pattern);
      LIMITS.forEach(function (limit) { pattern = pattern.split(limit[0]).join(limit[1]); });
      return new RegExp(pattern.slice(flags ? flags[0].length : 0).replace(/\(\?P</g, '(?<').replace(/\\(["'])/g, '$1').replace(/\\b/g, edge),
        'u' + (flags ? flags[1] : ''));
    });
    return secretRules.some(function (rule) { return rule.test(text); });
  }

  function namedLikeASecret(name, literal) {
    if (typeof literal === 'boolean' || literal === null || literal === '') return false;
    return secretIn(ascii(JSON.stringify(name)) + ': ' + ascii(JSON.stringify(String(literal))));
  }

  function scalars(node, found) {
    if (node !== null && typeof node === 'object') Object.keys(node).forEach(function (key) { scalars(node[key], found); });
    else found.push(node);
    return found;
  }

  /** The literal values a property's definition carries, at any depth (_literals). */
  function literals(node, found) {
    if (Array.isArray(node)) node.forEach(function (one) { literals(one, found); });
    else if (!isObject(node)) found.push(node);
    else Object.keys(node).forEach(function (key) {
      var value = node[key];
      if (key === 'properties' && isObject(value)) Object.keys(value).forEach(function (name) { literals(value[name], found); });
      else if (/Expression$/.test(key) && typeof value === 'string') {
        value.replace(/'([^']+)'|"([^"]+)"/g, function (all, single, double) { found.push(single || double); });
      } else if (EXAMPLES.indexOf(key) >= 0) scalars(value, found);
      else if (DESCRIPTIVE.indexOf(key) >= 0) {
        literals(Array.isArray(value) ? value.filter(function (one) { return one !== null && typeof one === 'object'; }) : isObject(value) ? value : [], found);
      } else literals(value, found);
    });
    return found;
  }

  function carriesSecret(node) {
    if (Array.isArray(node)) return node.some(carriesSecret);
    if (!isObject(node)) return false;
    var name = node.name, values = {};
    Object.keys(node).forEach(function (key) { if (VALUE_KEYS.indexOf(key) >= 0) values[key] = node[key]; });
    if (typeof name === 'string' && name && literals(values, []).some(function (one) { return namedLikeASecret(name, one); })) return true;
    return Object.keys(node).some(function (key) {
      var value = node[key];
      if (typeof value !== 'string' && (value === null || typeof value !== 'object')) return false;
      return literals(value, []).some(function (one) { return namedLikeASecret(key, one); }) || carriesSecret(value);
    });
  }

  // A property NAMED token whose value is its definition is a name, not a secret (REG-394).
  function hasSecret(pack, text) {
    // Every string is taken whole, key or not, so that none is searched again from the quotes inside it.
    var scanned = text.replace(/("[^"\\]*(?:\\.[^"\\]*)*")(\s*:\s*(?=[{\[]))?/g,
      function (all, key, colon) { return colon ? key.slice(0, -1) + '_obj"' + colon : all; });
    return secretIn(scanned) || carriesSecret(pack);
  }

  // ---- the static checks (static_errors): lines "pack.json <where> - <what is wrong> - <how to fix>"

  /** REG-350: roles[] that name the pack's own concepts can never resolve (_roles_errors). */
  function roleLines(pack) {
    var own = new Set(list(pack.concepts).filter(isObject).map(function (one) { return one.name; })
      .filter(function (name) { return typeof name === 'string' && name; }));
    var roles = list(pack.roles);
    for (var i = 0; i < roles.length; i++) {
      var granted = isObject(roles[i]) && isObject(roles[i].concepts) ? Object.keys(roles[i].concepts).filter(function (name) { return own.has(name); }) : [];
      if (granted.length) {
        return ['pack.json roles - a pack cannot grant its own concept "' + granted[0] + '" to a role by name (the name only exists inside '
          + 'the application that imports it) - remove "roles" and write who may read or write inside each concept\'s '
          + '"access", for example $user.roles.contains(\'Manager\')'];
      }
    }
    return [];
  }

  /** REG-347: every text a person reads in a pack is English (_language_errors). */
  function languageLines(pack) {
    var found = [];
    (function walk(node, path) {
      if (node === null || typeof node !== 'object') return;
      Object.keys(node).forEach(function (key) {
        var value = node[key], here = path + '/' + key;
        if (HUMAN_TEXT.indexOf(key) >= 0 && typeof value === 'string') { if (NOT_ENGLISH.test(value)) found.push([here, value]); }
        else walk(value, here);
      });
    })(pack, '');
    var lines = found.slice(0, 4).map(function (one) {
      return 'pack.json ' + one[0] + ' - "' + characters(one[1]).slice(0, 60).join('') + '" is not English: every text in a pack is English '
        + '(it is published for everyone) - write it in English';
    });
    if (found.length > 4) lines.push('pack.json - ' + (found.length - 4) + ' more texts are not English: translate all of them');
    return lines;
  }

  function staticLines(pack, text) {
    var lines = [], errors = [];
    ['dslVersion', 'pack', 'version'].forEach(function (key) {
      if (!has(pack, key)) lines.push('pack.json ' + key + ' - this field is required - add "' + key + '"');
    });
    try {
      schemaErrors(SCHEMA, pack, '', errors);
      errors.forEach(function (one) { lines.push('pack.json ' + one[0] + ' - ' + one[1]); });
    } catch (stopped) { if (stopped !== UNCHECKED) throw stopped; }
    if (typeof pack.version !== 'string' || !SEMVER.test(pack.version.trim())) {
      lines.push('pack.json version - a pack version looks like "1.0.0" (three numbers) - write it that way');
    }
    if (truthy(pack.bindings)) {
      lines.push('pack.json bindings - a reusable pack must not bind to an adapter of one application - '
        + 'remove "bindings" and describe the need as a capabilities contract');
    }
    NPDEV_OWNED.forEach(function (key) {
      if (has(pack, key)) lines.push('pack.json ' + key + ' - NPDev fills this when the pack is published - remove "' + key + '"');
    });
    lines = lines.concat(roleLines(pack), languageLines(pack));
    if (hasSecret(pack, text)) {
      lines.push('pack.json - it contains something that looks like a key, password or token - remove it; a reusable pack never carries secrets');
    }
    return lines;
  }

  /** One line as one diagnostic (_pack_diagnostic): the last part is the hint only when it says what to do. */
  function diagnostic(line) {
    var at = line.indexOf(' - '), where = at < 0 ? line : line.slice(0, at), message = at < 0 ? '' : line.slice(at + 3), hint = '';
    var last = message.lastIndexOf(' - ');
    if (last > 0 && /^(add|remove|write|flatten|start|compare) /.test(message.slice(last + 3))) {
      hint = message.slice(last + 3);
      message = message.slice(0, last);
    }
    var item = { severity: 'error', code: 'pack_check', layer: 'pack', path: where.replace(/^pack\.json/, '').trim() || '/',
      message: message.trim() || where };
    if (hint.trim()) item.hint = hint.trim();
    return item;
  }

  // ---- the probe application (probe_model and stage_probe)

  /** SHA-256 of a text's UTF-8 bytes, in hex, for npdev.lock. Here because crypto.subtle only answers later. */
  function sha256(text) {
    var bytes = new TextEncoder().encode(text), words = new Int32Array(((bytes.length + 8 >> 6) + 1) * 16), w = new Int32Array(64);
    var state = [], round = [], n, d, i;
    function fraction(x) { return (x - Math.floor(x)) * 4294967296 | 0; }
    function turn(x, by) { return x >>> by | x << 32 - by; }
    for (n = 2; round.length < 64; n++) {
      for (d = 2; d * d <= n && n % d; d++);
      if (d * d <= n) continue;
      if (state.length < 8) state.push(fraction(Math.sqrt(n)));
      round.push(fraction(Math.cbrt(n)));
    }
    for (i = 0; i <= bytes.length; i++) words[i >> 2] |= (i < bytes.length ? bytes[i] : 0x80) << 24 - 8 * (i % 4);
    words[words.length - 1] = bytes.length * 8;
    for (var at = 0; at < words.length; at += 16) {
      var v = state.slice();
      for (i = 0; i < 64; i++) {
        if (i < 16) w[i] = words[at + i];
        else {
          var x = w[i - 15], y = w[i - 2];
          w[i] = (turn(x, 7) ^ turn(x, 18) ^ x >>> 3) + w[i - 7] + (turn(y, 17) ^ turn(y, 19) ^ y >>> 10) + w[i - 16] | 0;
        }
        var one = v[7] + (turn(v[4], 6) ^ turn(v[4], 11) ^ turn(v[4], 25)) + (v[4] & v[5] ^ ~v[4] & v[6]) + round[i] + w[i] | 0;
        var two = (turn(v[0], 2) ^ turn(v[0], 13) ^ turn(v[0], 22)) + (v[0] & v[1] ^ v[0] & v[2] ^ v[1] & v[2]) | 0;
        v.pop();
        v.unshift(one + two | 0);
        v[4] = v[4] + one | 0;
      }
      state = state.map(function (value, j) { return value + v[j] | 0; });
    }
    return state.map(function (value) { return (value >>> 0).toString(16).padStart(8, '0'); }).join('');
  }

  function parsed(text) { try { return JSON.parse(text); } catch (broken) { return null; } }
  function capabilities(pack) { return isObject(pack.requires) ? list(pack.requires.capabilities) : []; }
  function addScopes(scopes, pack) { list(pack.properties).forEach(function (one) { if (isObject(one)) add(scopes, list(one.settableAt)); }); }
  function scope(name) { return { name: name }; }

  function probeFiles(id, pack, text, files) {
    var model = { namespace: 'relay.probe', dslVersion: '3.0.0', version: '1.0', packs: [{ $ref: 'packs/' + id + '/pack.json', as: id }],
      concepts: [PROBE] };
    // What the pack requires of an application, and the scopes its properties are settable at, the probe supplies.
    var needed = capabilities(pack).slice(), scopes = [];
    addScopes(scopes, pack);
    if (needed.length) model.provides = { capabilities: needed };
    if (scopes.length) model.propertyScopes = scopes.map(scope);
    // The packs this one needs, directly or through each other, as far as they came in `files`.
    var staged = new Map([[id, { text: text, pack: pack }]]), waiting = [pack];
    function take(need) {
      var other = isObject(need) ? need.pack : null, place = 'packs/' + other + '/pack.json';
      if (typeof other !== 'string' || !PACK_ID.test(other) || staged.has(other) || !has(files, place)) return;
      var given = files[place];
      var content = typeof given === 'string' ? given.replace(/^\uFEFF/, '').replace(/\r\n?/g, '\n') : JSON.stringify(given, null, 2);
      staged.set(other, { text: content, pack: parsed(content) });
      if (isObject(staged.get(other).pack)) waiting.push(staged.get(other).pack);
    }
    while (waiting.length) list(waiting.pop().packs).forEach(take);
    var ids = Array.from(staged.keys()).sort(), out = {}, roles = [];
    // Every role('x') a staged pack names is bound by the application, as any real consumer does.
    ids.forEach(function (one) { staged.get(one).text.replace(/role\('([^']+)'\)/g, function (all, name) { add(roles, [name]); }); });
    if (roles.length) {
      model.provides = model.provides || {};
      model.provides.roleBindings = Object.fromEntries(roles.sort().map(function (name) {
        return [name, 'PROBE_' + name.replace(/[^A-Za-z0-9]+/g, '_').toUpperCase()];
      }));
    }
    ids.forEach(function (one) {
      var other = staged.get(one).pack;
      if (!isObject(other)) return;
      add(needed, capabilities(other));
      addScopes(scopes, other);
    });
    if (needed.length) { model.provides = model.provides || {}; model.provides.capabilities = needed; }
    if (scopes.length) model.propertyScopes = scopes.map(scope);
    ids.forEach(function (one) { out['packs/' + one + '/pack.json'] = staged.get(one).text; });
    out['model.json'] = JSON.stringify(model, null, 2) + '\n';
    if (ids.length > 1) {
      var locked = Object.fromEntries(ids.map(function (one) {
        var other = staged.get(one);
        return [one, { resolvedVersion: isObject(other.pack) && other.pack.version !== undefined ? other.pack.version : null,
          digest: 'sha256:' + sha256(other.text), sourcePath: 'packs/' + one + '/pack.json' }];
      }));
      out['npdev.lock'] = ascii(JSON.stringify({ schemaVersion: 'npdev-lock.v1', packs: locked }, null, 2)) + '\n';
    }
    return out;
  }

  /**
   * stage_pack. pack: a pack.json as its text (numbers keep their spelling) or as an object. files: the packs it needs, each
   * under "packs/<id>/pack.json" (a text or an object); nothing else in it is used.
   * Returns { diagnostics } when the pack stops before the validator, else { files, main } for validator.validateFiles.
   */
  function stage(pack, files) {
    try { return staged(pack, files || {}); }
    catch (deep) {
      if (!(deep instanceof RangeError)) throw deep;  // nesting that no walk here gets to the end of
      return { diagnostics: [diagnostic('pack.json - it is nested too deeply to be checked - flatten it')] };
    }
  }

  function staged(pack, files) {
    var source;
    if (typeof pack === 'string') { source = pack.replace(/^\uFEFF/, ''); pack = JSON.parse(source); }
    if (!isObject(pack)) return { diagnostics: [diagnostic('pack.json - it must be one JSON object - start from the example')] };
    var id = pack.pack;
    if (typeof id !== 'string' || !PACK_ID.test(id)) {
      return { diagnostics: [{ severity: 'error', code: 'pack_check', layer: 'pack', path: '/pack',
        message: 'the pack id "' + characters(String(id)).slice(0, 40).join('') + '" is not valid',
        hint: 'use lowercase letters, digits, "-" or "_", starting with a letter, for example "ratings"' }] };
    }
    var text = written(pack, source), lines = staticLines(pack, text);
    if (lines.length) return { diagnostics: lines.map(diagnostic) };
    return { files: probeFiles(id, pack, text, files), main: 'model.json' };
  }

  /** _as_pack_payload: the service's answer, marked kind "pack", its next step about the pack. */
  function asPack(answer) {
    answer.kind = 'pack';
    answer.nextStep = answer.nextStep.split('The model is valid').join('The pack is valid')
      .split('Send the whole model.json').join('Send the whole pack.json');
    if (answer.status === 'failed') answer.nextStep += ' Send the whole pack.json again, with the same pack id.';
    return answer;
  }

  return { stage: stage, asPack: asPack, SCHEMA: SCHEMA, SECRETS: SECRETS };
});
