(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.NPDevValidator = factory();
})(typeof globalThis === 'object' ? globalThis : this, function () {
  'use strict';
  var core = (function () { var module = { exports: {} }, exports = module.exports; /*CORE*/
    return module.exports; })();

  // Paths inside the validator always look like Linux ones; a Windows path D:\a\b is /D:/a/b there.
  function inside(path) {
    var p = String(path);
    if (/^[A-Za-z]:[\\/]/.test(p)) p = '/' + p;
    else if (p.charAt(0) !== '/') return p;
    return p.replace(/\\/g, '/');
  }
  function outside(path) {
    return /^\/[A-Za-z]:(\/|$)/.test(path) ? path.slice(1).replace(/\//g, '\\') : path;
  }

  /**
   * One validation. next() answers { needs: <path> } while a file is missing, then { report: {...} }. The caller answers a
   * need with give(path, entry): { text }, { base64 }, { children: [names] }, or null when nothing is there; `real` is the
   * path after links are followed, when it differs.
   */
  function session(modelPath, options) {
    var start = inside(modelPath), known = [], settings = options || {};
    core.clear();
    core.setProperty('npdev.pack.cache.root', inside(settings.packCache || '/no-pack-cache'));
    core.setProperty('npdev.pack.mirrors', (settings.packMirrors || []).map(inside).join(':'));

    function give(path, entry) {
      var p = inside(path), real = entry && entry.real ? inside(entry.real) : p;
      known.push(p);
      if (real !== p) known.push(real);
      if (!entry) core.putMissing(p);
      else if (entry.children) core.putDirectory(p, entry.children.join('\n'), real);
      else if (entry.base64 !== undefined) core.putBytes(p, entry.base64, real);
      else core.putText(p, entry.text, real);
    }

    function next() {
      var answer = JSON.parse(core[settings.ask || 'run'](start));
      if (answer.needs !== undefined) return { needs: outside(answer.needs) };
      if (settings.ask) return { report: answer };
      return { report: restorePaths(answer.report) };
    }

    // Findings quote file paths; on Windows they go back to the way the person knows them. Longest first, so a folder never
    // rewrites the beginning of a file inside it.
    function restorePaths(report) {
      var windows = known.filter(function (p) { return outside(p) !== p; }).sort(function (a, b) { return b.length - a.length; });
      if (!windows.length) return report;
      function fix(text) {
        return windows.reduce(function (t, p) { return t.indexOf(p) < 0 ? t : t.split(p).join(outside(p)); }, text);
      }
      return changeTexts(report, fix);
    }

    return { give: give, next: next };
  }

  function changeTexts(report, change) {
    report.model = change(report.model);
    report.diagnostics.forEach(function (d) { Object.keys(d).forEach(function (k) { d[k] = change(d[k]); }); });
    return report;
  }

  /** Validates files that are only in memory: { 'model.json': text, 'packs/x/pack.json': text }. Files under .npdev-packs/ are the pack cache. */
  function validateFiles(files, model) {
    return changeTexts(inMemory(files, model), function (text) { return text.split(PREFIX).join(''); });
  }

  var PREFIX = '/files-in-memory/';
  function inMemory(files, model, options) {
    var entry = model || 'model.json', prefix = PREFIX, texts = {}, folders = {}, settings = Object.assign({ packCache: PREFIX + '.npdev-packs' }, options);
    Object.keys(files).forEach(function (name) {
      var path = prefix + name.replace(/\\/g, '/').replace(/^\.?\//, ''), parts = path.split('/');
      texts[path] = typeof files[name] === 'string' ? files[name] : JSON.stringify(files[name]);
      for (var i = parts.length - 1; i > 0; i--) {
        var folder = parts.slice(0, i).join('/') || '/';
        (folders[folder] = folders[folder] || {})[parts[i]] = true;
      }
    });
    var run = session(prefix + entry.replace(/^\.?\//, ''), settings);
    return drive(run, function (path) {
      if (Object.prototype.hasOwnProperty.call(texts, path)) return { text: texts[path] };
      if (Object.prototype.hasOwnProperty.call(folders, path)) return { children: Object.keys(folders[path]) };
      return null;
    });
  }

  /** Validates one model given as JSON text or as an object. */
  function validateModel(model) {
    return validateFiles({ 'model.json': model }, 'model.json');
  }

  /** What points at what in one model: { graph: { nodes, edges, ... } }, or { problem: text } when it cannot be read. */
  function modelGraph(model) {
    return filesGraph({ 'model.json': model });
  }

  /** The same for a model in several files. */
  function filesGraph(files, model) {
    return withoutPrefix(inMemory(files, model, { ask: 'graph' }));
  }

  /** The model with its fragments, modules and packs put in: { model: {...} }, or { problem: text }. */
  function composeFiles(files, model) {
    return withoutPrefix(inMemory(files, model, { ask: 'compose' }));
  }

  /** The npdev.lock that `npdev pack update` would write for these files: { lock: text }, or { problem: text }. */
  function lockFiles(files, model) {
    return withoutPrefix(inMemory(files, model, { ask: 'lock' }));
  }

  function withoutPrefix(answer) {
    if (answer.problem) answer.problem = answer.problem.split(PREFIX).join('');
    return answer;
  }

  /** Node only: validates a model on disk, with its fragments and packs. */
  function validateFile(path, options) {
    var fs = nodeModule('fs'), files = nodeModule('path'), os = nodeModule('os'), env = process.env, settings = options || {};
    var mirrors = settings.packMirrors || (env.NPDEV_PACK_MIRRORS ? env.NPDEV_PACK_MIRRORS.split(files.delimiter).filter(Boolean) : []);
    var run = session(files.resolve(path), {
      packCache: files.resolve(settings.packCache || env.NPDEV_PACK_CACHE_ROOT || files.join(os.homedir(), '.npdev', 'packs')),
      packMirrors: mirrors.map(function (m) { return files.resolve(m); }),
      ask: settings.ask
    });
    return drive(run, settings.read || function (wanted) {
      try {
        var real = fs.realpathSync.native(wanted);
        if (fs.statSync(real).isDirectory()) return { children: fs.readdirSync(real), real: real };
        return { base64: fs.readFileSync(real).toString('base64'), real: real };
      } catch (gone) {
        return null;
      }
    });
  }

  function drive(run, read) {
    for (;;) {
      var answer = run.next();
      if (answer.report) return answer.report;
      run.give(answer.needs, read(answer.needs));
    }
  }

  function nodeModule(name) {
    if (typeof process !== 'object' || !process.getBuiltinModule) {
      throw new Error('validateFile needs Node 22.3 or later; use validateFiles or validateModel here');
    }
    return process.getBuiltinModule(name);
  }

  return { session: session, modelGraph: modelGraph, filesGraph: filesGraph, composeFiles: composeFiles, lockFiles: lockFiles, validateModel: validateModel, validateFiles: validateFiles, validateFile: validateFile };
});
