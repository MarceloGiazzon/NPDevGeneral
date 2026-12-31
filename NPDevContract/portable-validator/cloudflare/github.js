// Packs that a model names by a public GitHub address (packs[].from: git+https://github.com/<owner>/<repo>[//<folder>]@<tag>).
// On a computer `npdev pack add` clones them into the pack cache and writes npdev.lock. Here their files are read from GitHub and
// added to the files of the model: the pack cache under .npdev-packs/, and an npdev.lock that points to it, which service.js then
// completes. Only raw.githubusercontent.com is ever asked, and it learns the address of the pack, nothing about the model.
// Runs in the Worker, in the page and in Node.
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.NPDevGitHubPacks = factory();
})(typeof globalThis === 'object' ? globalThis : this, function () {
  'use strict';
  var CACHE = '.npdev-packs/';
  // Cloudflare's free plan allows 50 requests to other sites while it answers one.
  var MAX_REQUESTS = 45, MAX_CHARACTERS = 1024 * 1024, KEEP_MS = 10 * 60 * 1000, KEEP_FILES = 100, WAIT_MS = 8000;
  var kept = new Map();

  function isObject(value) { return value !== null && typeof value === 'object' && !Array.isArray(value); }
  function parsed(text) { try { return JSON.parse(text); } catch (broken) { return null; } }

  /** { base, folder, tag } of an address on GitHub, or null for any other. GitCoordinate.java: the tag follows the LAST @. */
  function address(from) {
    var found = /^git\+https:\/\/github\.com\/([A-Za-z0-9-]+)\/([A-Za-z0-9._-]+?)(?:\.git)?\/?(?:\/\/(.*))?@([A-Za-z0-9][A-Za-z0-9._\/-]*)$/i.exec(from);
    if (!found) return null;
    var folder = (found[3] || '').split('/').filter(function (part) { return part && part !== '.'; });
    if (/^\.+$/.test(found[2]) || folder.concat(found[4].split('/')).some(function (part) { return !part || part === '..' || part === '.'; })) return null;
    return { base: 'https://raw.githubusercontent.com/' + found[1] + '/' + found[2] + '/', folder: folder, tag: found[4].split('/') };
  }

  function encoded(parts) { return parts.map(encodeURIComponent).join('/'); }

  /** The addresses that a model or a pack names. */
  function named(content) {
    return (isObject(content) && Array.isArray(content.packs) ? content.packs : []).map(function (one) {
      return isObject(one) && typeof one.from === 'string' ? one.from.trim() : '';
    }).filter(function (from) { return /^git\+https:\/\/github\.com\//i.test(from); });
  }

  /** The files that a JSON file points to by "$ref", as paths from the pack's folder. */
  function pointedTo(plainPath, content, folder) {
    var out = [];
    (function look(value) {
      if (Array.isArray(value)) return value.forEach(look);
      if (!isObject(value)) return;
      var ref = value.$ref;
      if (typeof ref === 'string' && /\.json$/i.test(ref) && !/^([a-z][a-z0-9+.-]*:|[\\/])/i.test(ref)) {
        var path = plainPath(folder + ref);
        if (path) out.push(path);
      }
      Object.keys(value).forEach(function (key) { look(value[key]); });
    })(content);
    return out;
  }

  /** The text at an address; null when GitHub has nothing there. */
  async function read(url, budget) {
    var before = kept.get(url);
    if (before && Date.now() - before.at < KEEP_MS) return before.text;
    if (budget.requests-- <= 0) throw new Error('the packs have too many files to read here');
    var answer;
    try {
      answer = await budget.fetch(url, { redirect: 'manual', signal: AbortSignal.timeout(WAIT_MS) });
    } catch (failed) { throw new Error('GitHub did not answer'); }
    if (answer.status === 404) return null;
    if (answer.status !== 200) throw new Error('GitHub answered ' + (answer.status || 'with another address'));
    if (Number(answer.headers.get('Content-Length')) > MAX_CHARACTERS) throw new Error('a file of it is larger than 1 MB');
    var text;
    try { text = await answer.text(); } catch (failed) { throw new Error('GitHub did not answer'); }
    if (text.length > MAX_CHARACTERS) throw new Error('a file of it is larger than 1 MB');
    if (kept.size >= KEEP_FILES) kept.delete(kept.keys().next().value);
    kept.set(url, { at: Date.now(), text: text });
    return text;
  }

  /** The files of one pack: { 'pack.json': text, ... }. git clone --branch takes a tag or a branch, so both are tried. */
  async function packAt(from, budget, plainPath) {
    var where = address(from);
    if (!where) throw new Error('its address is not git+https://github.com/<owner>/<repository>//<folder>@<tag>');
    var files = {}, kinds = ['tags', 'heads'], first = null, start;
    for (var i = 0; i < kinds.length && first === null; i++) {
      start = where.base + 'refs/' + kinds[i] + '/' + encoded(where.tag) + '/' + (where.folder.length ? encoded(where.folder) + '/' : '');
      first = await read(start + 'pack.json', budget);
    }
    if (first === null) throw new Error('GitHub has no public pack.json there: check the owner, the repository, the folder and the tag, and that the repository is not private');
    files['pack.json'] = first;
    var waiting = ['pack.json'];
    while (waiting.length) {
      var next = [];
      waiting.forEach(function (path) {
        pointedTo(plainPath, parsed(files[path]), path.slice(0, path.lastIndexOf('/') + 1)).forEach(function (one) {
          if (!(one in files) && next.indexOf(one) < 0) next.push(one);
        });
      });
      var texts = await Promise.all(next.map(function (path) { return read(start + encoded(path.split('/')), budget); }));
      next.forEach(function (path, at) {
        if (texts[at] === null) throw new Error('it points to ' + path + ', which GitHub does not have');
        files[path] = texts[at];
      });
      waiting = next;
    }
    return files;
  }

  /** PackCache.sha256OfTree over the files that were read. */
  async function digestOf(files) {
    var text = Object.keys(files).sort().map(function (path) { return path + '\0' + files[path] + '\0'; }).join('');
    var hash = new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(text)));
    return Array.from(hash, function (b) { return b.toString(16).padStart(2, '0'); }).join('');
  }

  /**
   * given: { model, files } as a call brings it. The same when it names no pack on GitHub; otherwise { files }, with the packs in it.
   * What could not be read is told in .npdev-packs/not-read.json, for service.missingNote. get: fetch, or a test's own.
   */
  async function withPacks(service, given, get) {
    if (!isObject(given) || !/git\+https:\/\/github\.com\//i.test(JSON.stringify([given.model, given.files]))) return given;
    var model = given.model;
    if (typeof model === 'string') model = parsed(model.replace(/^\uFEFF/, ''));
    var alone = isObject(model) && isObject(model.model) && Object.keys(model).length === 1 ? model.model : given.model;
    var several = service.bundle(alone, given.files === undefined || given.files === null ? {} : given.files);
    if (several.problem) return given;

    var all = Object.assign({}, several.files), locked = {}, failed = {}, seen = {};
    var budget = { requests: MAX_REQUESTS, fetch: get || function (url, options) { return fetch(url, options); } };
    var waiting = Object.keys(all).flatMap(function (path) {
      if (all[path].indexOf('git+') < 0) return [];
      var content = parsed(all[path]);
      return path === several.main || (isObject(content) && typeof content.pack === 'string') ? named(content) : [];
    });
    while (waiting.length) {
      waiting = waiting.filter(function (from) { return seen[from] ? false : (seen[from] = true); });
      var found = await Promise.all(waiting.map(function (from) {
        return packAt(from, budget, service.plainPath).then(async function (files) { return { files: files, digest: await digestOf(files) }; },
          function (problem) { return { problem: problem.message }; });
      }));
      waiting = found.flatMap(function (one, at) {
        var from = waiting[at];
        if (one.problem) { failed[from] = one.problem; return []; }
        var pack = parsed(one.files['pack.json']), more = {};
        Object.keys(one.files).forEach(function (path) { more[CACHE + 'sha256/' + one.digest + '/' + path] = one.files[path]; });
        if (service.tooMuch(Object.assign({}, all, more))) { failed[from] = 'the model and its packs together are over the limit of 2 MB'; return []; }
        Object.assign(all, more);
        locked[from] = { resolvedVersion: String(pack && pack.version || ''), digest: 'sha256:' + one.digest,
          sourcePath: 'sha256/' + one.digest + '/pack.json', from: from };
        return named(pack);
      });
    }
    // Under the address, not the pack's id, so that service.check always sees a lock that does not fit yet and works it out.
    if (Object.keys(locked).length) {
      all[several.main.slice(0, several.main.lastIndexOf('/') + 1) + 'npdev.lock'] = JSON.stringify({ schemaVersion: 'npdev-lock.v1', packs: locked });
    }
    if (Object.keys(failed).length) all[CACHE + 'not-read.json'] = JSON.stringify(failed);
    return { files: all };
  }

  /** The same for a body: the text of a model, or of { model, files }. Broken JSON stays as it is, for service.validate to explain. */
  async function bodyWithPacks(service, text, get) {
    if (!/git\+https:/i.test(text)) return text;
    var body = parsed(text.replace(/^\uFEFF/, ''));
    if (!isObject(body)) return text;
    var several = isObject(body.files) && Object.keys(body).every(function (key) { return key === 'model' || key === 'files'; });
    var given = several ? body : { model: text }, answer = await withPacks(service, given, get);
    return answer === given ? text : answer;
  }

  return { withPacks: withPacks, bodyWithPacks: bodyWithPacks };
});
