package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Editing a cell of the main list. The save is the record's ordinary update with one field and the version the person
 * was looking at, so it may only be offered where the edit form would let them change that field. The shipped client
 * code is run in node, over a small stand-in for the page.
 */
class BusinessUiCellEditTest {

    private static final TemplateEngine TEMPLATES = new TemplateEngine("npdev-templates/");

    private static boolean nodeAvailable() {
        try {
            Process p = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static String app() {
        return TEMPLATES.raw("business-ui-app.mustache").replace("\r\n", "\n");
    }

    /** One top-level function of app.js, as shipped; empty when there is none of that name. */
    private static String function(String app, String name) {
        int at = app.indexOf("\n  function " + name + "(");
        if (at < 0) {
            at = app.indexOf("\n  async function " + name + "(");
        }
        return at < 0 ? "" : app.substring(at, app.indexOf("\n  }\n", at) + 5);
    }

    private static JsonNode runNode(String sources, String harness) throws Exception {
        Path dir = Files.createTempDirectory("npdev-cell-edit-");
        Path src = dir.resolve("src.js");
        Files.writeString(src, sources, StandardCharsets.UTF_8);
        Path script = dir.resolve("harness.js");
        Files.writeString(script, harness, StandardCharsets.UTF_8);
        Process run = new ProcessBuilder("node", script.toString(), src.toString()).redirectErrorStream(true).start();
        String output = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertTrue(run.waitFor(30, TimeUnit.SECONDS), output);
        assertEquals(0, run.exitValue(), output);
        return new ObjectMapper().readTree(output.substring(output.lastIndexOf('\n') + 1));
    }

    @Test
    @DisplayName("the edit form sends what the person emptied and the record's version; unreadable text is never a clear")
    void theFormSendsAFieldThePersonEmptied() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        String app = app();
        String sources = function(app, "controlValue") + function(app, "typedValue")
                + function(app, "hasFormValue") + function(app, "text") + function(app, "submitForm");
        JsonNode sent = runNode(sources, """
                const fs = require('fs'), vm = require('vm');
                const bodies = [], refused = [];
                const fields = [ { name: 'name', type: 'string', required: true }, { name: 'price', type: 'decimal' },
                  { name: 'note', type: 'string' }, { name: 'due', type: 'date' }, { name: 'owner', type: 'uuid' },
                  { name: 'boss', type: 'string' } ];
                const offered = [];
                let stale = false;
                const ctx = {
                  currentFormValues: () => ({}), formFields: () => fields, isFieldVisible: () => true,
                  writeRefused: (f) => f.name === 'boss',
                  isFieldRequiredNow: (f) => Boolean(f.required), clearFormRefusal: () => {},
                  applyFieldErrors: (form, errors) => refused.push(...errors.map((e) => e.field)),
                  clearFieldErrorsIn: () => {}, notify: () => {}, platformString: (id, english) => english,
                  headers: () => ({}), reloadAfterMutation: async () => {}, fieldViolations: () => [],
                  friendlyServerMessage: (p, m) => m, queueOfflineWrite: () => false, render: () => {},
                  datetimeLocalToInstant: (c) => c.value,
                  offerTheirChanges: (concept, record) => offered.push(record.version),
                  fetchJson: async (url, options) => { bodies.push(JSON.parse(options.body));
                    if (stale) { const e = new Error('stale'); e.status = 409; e.payload = { code: 'version_conflict' }; throw e; }
                    return { version: 8 }; } };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8') + ';this.submit = submitForm;', ctx);
                const record = { id: 'r1', name: 'Tea', price: 6.75, note: 'old', due: '2026-12-01', owner: 'u1', version: 4 };
                const box = (value) => ({ type: 'text', value });
                const save = (elements, edited) => ctx.submit({ idField: 'id', endpointBase: '/api/items' }, 'edit', record,
                  { dataset: {}, querySelector: () => null, elements, _npdevEdited: edited }, () => {});
                (async () => {
                  // note emptied; owner shows nothing because its options never loaded
                  // boss is a field this person may not write: never sent, whatever its box holds
                  await save({ name: box('Tea'), price: box('6.75'), note: box(''), due: box('2026-12-01'), owner: box(''),
                    boss: box('typed') }, { note: true });
                  record.version = 4;
                  await save({ name: box('Tea'), price: box(''), note: box('old'), due: box(''), owner: box('u1') },
                    { price: true, due: true });
                  const afterSave = record.version;
                  // letters in a number box read as empty
                  await save({ name: box('Tea'), price: { type: 'number', value: '', validity: { badInput: true } },
                    note: box('old'), due: box('2026-12-01'), owner: box('u1') }, { price: true });
                  stale = true;
                  await save({ name: box('Mine'), price: box('6.75'), note: box('old'), due: box('2026-12-01'),
                    owner: box('u1') }, { name: true });
                  console.log(JSON.stringify({ first: bodies[0], second: bodies[1], sent: bodies.length, refused, offered,
                    afterSave }));
                })();
                """);
        assertEquals("{\"name\":\"Tea\",\"price\":\"6.75\",\"note\":\"\",\"due\":\"2026-12-01\",\"version\":4}",
                sent.get("first").toString());
        assertEquals("{\"name\":\"Tea\",\"price\":\"\",\"note\":\"old\",\"due\":\"\",\"owner\":\"u1\",\"version\":4}",
                sent.get("second").toString(), "a number and a date can be emptied");
        assertEquals(8, sent.get("afterSave").asInt(), "a second submit of the open form does not collide with the first");
        assertEquals("[\"price\"]", sent.get("refused").toString(), "unreadable text is refused, never sent as a clear");
        assertEquals(3, sent.get("sent").asInt());
        assertEquals("[8]", sent.get("offered").toString(), "a stale save offers to bring their changes in");
        assertTrue(app.contains("form._npdevEdited[field.name] = true"),
                "the form remembers which fields the person touched");
    }

    @Test
    @DisplayName("after a stale save, their changes come in underneath what the person typed")
    void theirChangesAreLoadedAndMineAreKept() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        String app = app();
        String sources = function(app, "controlValue") + function(app, "typedValue") + function(app, "formSnapshot")
                + function(app, "text") + function(app, "typedChanges") + function(app, "loadTheirChanges");
        JsonNode out = runNode(sources, """
                const fs = require('fs'), vm = require('vm');
                const fields = [ { name: 'name', type: 'string' }, { name: 'note', type: 'string' },
                  { name: 'price', type: 'decimal' }, { name: 'owner', type: 'uuid' }, { name: 'urgent', type: 'boolean' } ];
                const opened = [], notes = [];
                const next = { _npdevEdited: {} };
                const theirs = { id: 'r1', version: 9, name: 'Theirs', note: 'old', price: 12, owner: 'u2', urgent: false };
                const ctx = { formFields: () => fields, headers: () => ({}), notify: (m) => notes.push(m),
                  platformString: (id, english) => english, friendlyServerMessage: (p, m) => m,
                  datetimeLocalToInstant: (c) => c.value, fetchJson: async () => theirs,
                  openForm: (concept, mode, record) => { opened.push([mode, record]); return next; } };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8') + ';this.load = loadTheirChanges;', ctx);
                const control = (name, value, type) => ({ name, value, type: type || 'text', checked: false });
                const elements = [ control('name', 'Tea'), control('note', 'old'), control('price', '6.75', 'number'),
                  control('owner', '', 'hidden'), control('urgent', 'on', 'checkbox') ];
                elements.forEach((c) => { elements[c.name] = c; });
                const form = { elements };
                form._npdevBaseline = JSON.stringify(elements.map((c) => [c.name, c.type === 'checkbox' ? c.checked : c.value]));
                elements.name.value = 'Mine';
                elements.note.value = '';
                elements.urgent.checked = true;
                elements.owner.value = 'u1'; // a label lookup filled this one: the person never used it
                form._npdevEdited = { name: true, note: true };
                form._npdevClicked = { urgent: true };
                (async () => {
                  await ctx.load({ idField: 'id', endpointBase: '/api/items' }, { id: 'r1' }, form);
                  console.log(JSON.stringify({ opened, stored: next._npdevStored, edited: next._npdevEdited,
                    dirty: [next._npdevTouched, next._npdevBaseline], notes }));
                })();
                """);
        assertEquals("[[\"edit\",{\"id\":\"r1\",\"version\":9,\"name\":\"Mine\",\"note\":\"\",\"price\":12,\"owner\":\"u2\","
                + "\"urgent\":true}]]", out.get("opened").toString());
        assertEquals(9, out.get("stored").get("version").asInt(), "the next save is judged against theirs");
        assertEquals("Theirs", out.get("stored").get("name").asText());
        assertEquals("{\"name\":true,\"note\":true,\"urgent\":true}", out.get("edited").toString());
        assertEquals("[true,\"\"]", out.get("dirty").toString(), "still unsaved: leaving asks first");
    }

    @Test
    @DisplayName("an offline edit the server refuses is explained in the person's words, not the server's")
    void aRefusedReplayIsSaidInPlainWords() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        JsonNode out = runNode(function(app(), "syncPendingWrites"), """
                const fs = require('fs'), vm = require('vm');
                const updates = [];
                const queue = [ { id: 'q1', status: 'pending', concept: 'Item', method: 'PUT', url: '/x', body: {} } ];
                const ctx = {
                  pendingSyncRunning: false, headers: () => ({}), loadPanel: () => {}, render: () => {},
                  state: { manifest: { concepts: [ { conceptName: 'Item' } ] } },
                  shellOffline: () => ({ queueList: () => queue, queueRemove: () => {},
                    queueUpdate: (id, change) => updates.push(change) }),
                  friendlyServerMessage: (payload, message, concept) =>
                    payload.code === 'version_conflict' ? 'Someone else changed this ' + concept.conceptName : message,
                  fetchJson: async () => { const e = new Error('expected=1 actual=2'); e.status = 409;
                    e.payload = { code: 'version_conflict' }; throw e; } };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8') + ';this.sync = syncPendingWrites;', ctx);
                (async () => { await ctx.sync(); console.log(JSON.stringify(updates)); })();
                """);
        assertEquals("[{\"status\":\"rejected\",\"message\":\"Someone else changed this Item\"}]", out.toString());
    }

    @Test
    @DisplayName("restoring a past value that was empty really empties the field")
    void restoringAnEmptyPastValueSendsABlank() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        JsonNode out = runNode(function(app(), "restoreFieldValue"), """
                const fs = require('fs'), vm = require('vm');
                const bodies = [];
                const ctx = {
                  headers: () => ({}), notify: () => {}, platformString: (id, english) => english,
                  friendlyServerMessage: (p, m) => m, closeModal: () => {}, reloadAfterMutation: async () => {},
                  openRecordById: async () => {},
                  fetchJson: async (url, options) => { bodies.push(JSON.parse(options.body)); return {}; } };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8') + ';this.restore = restoreFieldValue;', ctx);
                const concept = { idField: 'id', endpointBase: '/api/items', conceptName: 'Item' };
                const record = { id: 'r1', version: 3 };
                (async () => {
                  // an update reads null as "not sent", so an empty past value goes as ""
                  await ctx.restore(concept, record, { name: 'since', type: 'date' }, null);
                  await ctx.restore(concept, record, { name: 'visits', type: 'integer' }, 0);
                  console.log(JSON.stringify(bodies));
                })();
                """);
        assertEquals("[{\"since\":\"\",\"version\":3},{\"visits\":0,\"version\":3}]", out.toString());
    }

    @Test
    @DisplayName("a restore refused because the record moved on shows the record as it is now")
    void aStaleRestoreReopensTheRecord() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        JsonNode out = runNode(function(app(), "restoreFieldValue"), """
                const fs = require('fs'), vm = require('vm');
                const done = [];
                const ctx = {
                  headers: () => ({}), platformString: (id, english) => english,
                  notify: (message) => done.push('say ' + message), friendlyServerMessage: () => 'moved on',
                  closeModal: () => done.push('close'), reloadAfterMutation: async () => done.push('reload'),
                  openRecordById: async (concept, id) => done.push('open ' + id),
                  fetchJson: async () => { const e = new Error('stale'); e.status = 409;
                    e.payload = { code: 'version_conflict' }; throw e; } };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8') + ';this.restore = restoreFieldValue;', ctx);
                (async () => {
                  await ctx.restore({ idField: 'id', endpointBase: '/api/items', conceptName: 'Item' },
                    { id: 'r1', version: 3 }, { name: 'city', type: 'string' }, 'Old');
                  console.log(JSON.stringify(done));
                })();
                """);
        assertEquals("[\"say moved on\",\"close\",\"reload\",\"open r1\"]", out.toString());
    }

    /** The page stand-in, the real rules of app.js around the real cell editor, and a server that keeps a version. */
    private static final String HARNESS = """
            const fs = require('fs'), vm = require('vm');
            let root;
            class Node_ {
              constructor(tag) {
                this.tagName = tag.toUpperCase(); this.children = []; this.parentNode = null; this.dataset = {}; this.attrs = {};
                this.listeners = {}; this.className = ''; this.hidden = false; this.value = ''; this.type = ''; this.name = '';
                this.checked = false; this.disabled = false; this._text = ''; this.tabIndex = 0;
                const self = this;
                const list = () => self.className.split(/\\s+/).filter(Boolean);
                this.classList = {
                  contains: (c) => list().includes(c),
                  add: (...c) => { self.className = [...new Set([...list(), ...c])].join(' '); },
                  remove: (...c) => { self.className = list().filter((x) => !c.includes(x)).join(' '); } };
              }
              set textContent(v) { this.children = []; this._text = String(v); }
              get textContent() { return this._text + this.children.map((c) => c.textContent).join(''); }
              appendChild(c) { if (c.parentNode) c.parentNode.removeChild(c); c.parentNode = this; this.children.push(c); return c; }
              removeChild(c) { this.children = this.children.filter((x) => x !== c); c.parentNode = null; return c; }
              replaceChildren(...c) { this.children.slice().forEach((x) => this.removeChild(x)); this._text = ''; c.forEach((x) => this.appendChild(x)); }
              setAttribute(k, v) { this.attrs[k] = String(v); }
              getAttribute(k) { return k in this.attrs ? this.attrs[k] : null; }
              removeAttribute(k) { delete this.attrs[k]; }
              addEventListener(t, f) { (this.listeners[t] = this.listeners[t] || []).push(f); }
              all() { return this.children.flatMap((c) => [c, ...c.all()]); }
              matches(selector) {
                return selector.split(',').some((part) => {
                  const m = /^([a-z]*)((?:\\.[\\w-]+)*)((?:\\[data-[\\w-]+\\])*)$/.exec(part.trim());
                  if (!m) return false;
                  if (m[1] && m[1].toUpperCase() !== this.tagName) return false;
                  if (!m[2].split('.').filter(Boolean).every((c) => this.classList.contains(c))) return false;
                  return (m[3].match(/data-[\\w-]+/g) || []).every((a) =>
                    a.slice(5).replace(/-(\\w)/g, (x, l) => l.toUpperCase()) in this.dataset);
                });
              }
              querySelectorAll(s) { return this.all().filter((n) => n.matches(s)); }
              querySelector(s) { return this.querySelectorAll(s)[0] || null; }
              closest(s) { let n = this; while (n) { if (n.matches(s)) return n; n = n.parentNode; } return null; }
              contains(o) { while (o) { if (o === this) return true; o = o.parentNode; } return false; }
              get elements() { const m = {}; this.all().forEach((n) => { if (n.name) m[n.name] = n; }); return m; }
              get isConnected() { let n = this; while (n.parentNode) n = n.parentNode; return n === root; }
              focus() { document.activeElement = this; this.emit('focusin'); }
              select() {}
              emit(type, ev) {
                ev = ev || {}; ev.target = this; ev.type = type; ev.defaultPrevented = Boolean(ev.defaultPrevented);
                ev.preventDefault = () => { ev.defaultPrevented = true; }; ev.stopPropagation = () => { ev.stopped = true; };
                let n = this; while (n && !ev.stopped) { (n.listeners[type] || []).forEach((f) => f(ev)); n = n.parentNode; }
                return ev;
              }
              click() { return this.emit('click'); }
            }
            const document = { activeElement: null, createElement: (tag) => new Node_(tag),
              querySelectorAll: (s) => root.querySelectorAll(s) };
            root = new Node_('body');

            const fields = [ { name: 'id', type: 'uuid', readOnly: true },
              { name: 'name', type: 'string', required: true, label: 'Name' }, { name: 'price', type: 'decimal', label: 'Price' },
              { name: 'memo', type: 'string', widget: 'textarea' }, { name: 'urgent', type: 'boolean' },
              { name: 'total', type: 'decimal', readOnly: true }, { name: 'status', type: 'enum', lifecycleStatus: true },
              { name: 'secret', type: 'string', sensitive: true }, { name: 'pin', type: 'string', widget: 'password' },
              { name: 'body', type: 'string', widget: 'richtext' }, { name: 'photo', type: 'file' }, { name: 'tags', type: 'array' },
              { name: 'scoped', type: 'string', accessWriteScoped: true }, { name: 'unseen', type: 'string', accessReadScoped: true },
              { name: 'seen', type: 'string', accessReadScoped: true }, { name: 'frozen', type: 'string', readonlyWhen: 'always' },
              { name: 'internal', type: 'string', showInDefaultWebUi: false } ];
            const concept = { conceptName: 'Item', idField: 'id', endpointBase: '/api/items', fields };
            const shown = ['name', 'price', 'memo', 'urgent', 'total', 'status'];

            const server = { r1: { id: 'r1', version: 3, name: 'Tea', price: 6.75, memo: 'old', urgent: false, total: 10, status: 'NEW', seen: 'a' },
                             r2: { id: 'r2', version: 1, name: 'Coffee', price: 9, memo: '', urgent: false, total: 9, status: 'NEW' } };
            const panel = { records: [], loading: false };
            const sent = [], notes = [], loads = [], opened = [], forms = [];
            let refuse = null, hold = false;
            const load = async (c, keepRows) => { loads.push(Boolean(keepRows)); panel.records = Object.values(server).map((r) => Object.assign({}, r)); render(); };

            const ctx = { document, window: {}, state: { permissions: null },
              NPDevViews: null, NPDevI18n: { t: (id, english, vars) => english.replace(/\\{(\\w+)\\}/g, (m, k) => vars[k]) },
              evaluateWhen: (expression) => Boolean(expression === undefined || expression === '' || expression === 'always'),
              datetimeLocalToInstant: (c) => c.value };
            let factory;
            ctx.NPDevViews = { registerModule: (name, build) => { factory = build; } };
            ctx.window.NPDevViews = ctx.NPDevViews;
            vm.createContext(ctx);
            vm.runInContext(fs.readFileSync(process.argv[2], 'utf8')
              + ';this.rules = { canRestoreField, isFieldRequiredNow, controlValue, typedValue };', ctx);
            // the harness's readonlyWhen is true only when the field declares one
            ctx.evaluateWhen = (expression) => true;
            ctx.isFieldReadonlyByCondition = (f) => Boolean(f.accessWriteScoped || f.readonlyWhen);

            const button = (label, className, onClick) => { const b = document.createElement('button'); b.type = 'button';
              b.textContent = label; b.className = className || ''; b.addEventListener('click', onClick); return b; };
            const cells = factory(Object.assign({
              button, createInput: (field, value) => {
                const input = document.createElement(field.widget === 'textarea' ? 'textarea' : 'input');
                input.name = field.name;
                input.type = field.type === 'boolean' ? 'checkbox' : field.type === 'decimal' ? 'number' : 'text';
                if (input.type === 'checkbox') input.checked = Boolean(value); else input.value = value === null || value === undefined ? '' : String(value);
                input.validity = { valid: true, badInput: false };
                return input; },
              fetchJson: async (url, options) => {
                const body = JSON.parse(options.body); sent.push({ url, method: options.method, body });
                const id = url.split('/').pop(), row = server[id];
                if (refuse) { const error = new Error(refuse); error.status = 422; error.payload = { code: 'invariant_failed', message: refuse }; throw error; }
                if (body.version !== undefined && body.version !== row.version) {
                  const error = new Error('conflict'); error.status = 409; error.payload = { code: 'version_conflict' }; throw error; }
                Object.assign(row, body, { version: row.version + 1 }); return row; },
              friendlyServerMessage: (payload, message) => message, headers: () => ({}), loadPanel: load,
              notify: (message) => notes.push(message), npIcon: () => document.createElement('span'),
              openForm: (c, mode, record) => opened.push([mode, record.name]), panelState: () => panel,
              queueOfflineWrite: () => false, recordDisplayLabel: (c, r) => r.name,
              registerOpenForm: (form) => forms.push(form),
              reloadAfterMutation: async (c, keepRows) => (hold ? new Promise(() => {}) : load(c, keepRows)),
              render: () => render(),
              renderFieldValue: (target, field, value) => { target.textContent = value === null || value === undefined ? '-' : String(value); },
              isFieldReadonlyByCondition: ctx.isFieldReadonlyByCondition
            }, ctx.rules));

            function render() {
              root.replaceChildren();
              const table = document.createElement('table');
              panel.records.forEach((record) => {
                const tr = document.createElement('tr');
                shown.forEach((name) => {
                  const td = document.createElement('td');
                  const field = fields.find((f) => f.name === name);
                  td.textContent = String(record[name]);
                  cells.decorateCell(td, concept, record, field);
                  tr.appendChild(td);
                });
                table.appendChild(tr);
              });
              cells.decorateTable(table, concept);
              root.appendChild(table);
            }
            const settle = () => new Promise((resolve) => setTimeout(resolve, 5));
            const pencil = (id, name) => root.querySelectorAll('td[data-cell-field]')
              .find((td) => td.dataset.cellRecord === id && td.dataset.cellField === name).querySelector('.cell-edit-btn');
            const editor = () => root.querySelector('form.cell-editor');
            const where = () => { const f = editor(); return f ? f.parentNode.dataset.cellRecord + '.' + f.parentNode.dataset.cellField : null; };
            const box = () => editor() && editor().elements[editor().parentNode.dataset.cellField];
            const type = (value) => { box().value = value; box().emit('input'); };
            const key = (k, extra) => box().emit('keydown', Object.assign({ key: k }, extra || {}));
            const said = () => { const e = editor() && editor().querySelector('.cell-error'); return e && !e.hidden ? e.textContent : ''; };
            const open = async (id, name) => { pencil(id, name).click(); await settle(); };
            const out = {};
            """;

    private static JsonNode cellHarness(String scenario) throws Exception {
        String app = app();
        String sources = function(app, "text") + function(app, "conceptAllows") + function(app, "formFields")
                + function(app, "isFieldVisible") + function(app, "isFieldEnabled") + function(app, "canRestoreField")
                + function(app, "isFieldRequiredNow") + function(app, "controlValue") + function(app, "typedValue")
                + TEMPLATES.raw("static-assets/business-ui/views/cell-edit.js");
        return runNode(sources, HARNESS + "(async () => {\n" + scenario + "\nconsole.log(JSON.stringify(out));\n})();\n");
    }

    @Test
    @DisplayName("a cell is editable only where the edit form would let this person change that field")
    void onlyWhatTheFormAllowsIsEditable() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        JsonNode out = cellHarness("""
                const record = server.r1;
                const editable = (c) => fields.filter((f) => cells.canEditCell(c, record, f)).map((f) => f.name);
                out.editable = editable(concept);
                out.admin = editable(Object.assign({}, concept, { admin: true }));
                ctx.state.permissions = { concepts: { Item: { update: false } } };
                out.noUpdate = editable(concept);
                """);
        assertEquals("[\"name\",\"price\",\"memo\",\"urgent\",\"seen\"]", out.get("editable").toString(), out.toString());
        assertEquals("[]", out.get("admin").toString());
        assertEquals("[]", out.get("noUpdate").toString());
    }

    @Test
    @DisplayName("a save sends one field and the version read when the editor opened; a refusal stays in the cell")
    void aSaveSendsOneFieldAndTheVersion() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        JsonNode out = cellHarness("""
                await load(concept); loads.length = 0;
                await open('r1', 'name'); out.opened = where(); out.guarded = forms.length;
                key('Enter'); await settle(); out.unchanged = [sent.length, where()];
                await open('r1', 'urgent'); key('Enter'); await settle(); out.untouchedBox = sent.length;
                await open('r1', 'name'); type('Green tea'); key('Enter'); await settle();
                out.saved = sent.splice(0); out.after = [where(), pencil('r1', 'name').parentNode.textContent];
                out.focused = document.activeElement === pencil('r1', 'name'); out.quiet = loads.splice(0);

                await open('r1', 'memo'); type(''); key('Enter'); await settle(); out.emptied = sent.splice(0).map((s) => s.body);
                await open('r1', 'price'); type(''); key('Enter'); await settle(); out.emptiedNumber = sent.splice(0).map((s) => s.body);
                await open('r1', 'price'); box().validity = { valid: false, badInput: true }; key('Enter'); await settle();
                out.badNumber = [sent.length, said()]; key('Escape'); await settle();
                await open('r1', 'name'); type(''); key('Enter'); await settle(); out.required = [sent.length, said()];
                key('Escape'); await settle();

                refuse = 'Stock cannot go below zero.';
                await open('r1', 'name'); type('Bad'); key('Enter'); await settle();
                out.refused = [sent.splice(0).length, where(), box().value, said()];
                editor().querySelector('.cell-open-form').click(); await settle();
                out.asForm = [where(), opened]; refuse = null;

                await open('r1', 'name'); type('Mine');
                server.r1.name = 'Theirs'; server.r1.version = 20;
                key('Enter'); await settle();
                out.conflict = [sent.splice(0).map((s) => s.body), where(), box().value, said()];
                key('Enter'); await settle(); out.second = [sent.splice(0).map((s) => s.body), where(), server.r1.name];
                """);
        assertEquals("r1.name", out.get("opened").asText(), out.toString());
        assertEquals(1, out.get("guarded").asInt(), "leaving the screen with a change asks first");
        assertEquals("[0,null]", out.get("unchanged").toString(), out.toString());
        assertEquals(0, out.get("untouchedBox").asInt(), out.toString());
        assertEquals("[{\"url\":\"/api/items/r1\",\"method\":\"PUT\",\"body\":{\"name\":\"Green tea\",\"version\":3}}]",
                out.get("saved").toString());
        assertEquals("[null,\"Green tea\"]", out.get("after").toString(), out.toString());
        assertTrue(out.get("focused").asBoolean(), "focus returns to the cell's button");
        assertEquals("[true]", out.get("quiet").toString(), "the list is refreshed without blanking it");
        assertEquals("[{\"memo\":\"\",\"version\":4}]", out.get("emptied").toString());
        assertEquals("[{\"price\":\"\",\"version\":5}]", out.get("emptiedNumber").toString(), "a number can be emptied");
        assertEquals("[0,\"That is not a valid value.\"]", out.get("badNumber").toString());
        assertEquals("[0,\"Name is required.\"]", out.get("required").toString());
        assertEquals("[1,\"r1.name\",\"Bad\",\"Stock cannot go below zero.\"]", out.get("refused").toString());
        assertEquals("[null,[[\"edit\",\"Bad\"]]]", out.get("asForm").toString());
        JsonNode conflict = out.get("conflict");
        assertEquals("Mine", conflict.get(0).get(0).get("name").asText(), out.toString());
        assertEquals("r1.name", conflict.get(1).asText(), "the editor stays open");
        assertEquals("Mine", conflict.get(2).asText(), "what was typed is kept");
        assertTrue(conflict.get(3).asText().contains("Theirs"), conflict.toString());
        assertEquals("[[{\"name\":\"Mine\",\"version\":20}],null,\"Mine\"]", out.get("second").toString());
    }

    @Test
    @DisplayName("a second cell saved before the list is back does not collide with the person's own first save")
    void theNextSaveDoesNotConflictWithTheLastOne() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        JsonNode out = cellHarness("""
                await load(concept);
                hold = true; // the list's refresh has not come back yet
                await open('r1', 'name'); type('Green tea'); key('Enter'); await settle();
                out.shown = [where(), pencil('r1', 'name').parentNode.textContent];
                await open('r1', 'memo'); type('new'); key('Enter'); await settle();
                out.bodies = sent.map((s) => s.body);
                """);
        assertEquals("[null,\"Green tea\"]", out.get("shown").toString(), "the saved cell shows its value at once");
        assertEquals("[{\"name\":\"Green tea\",\"version\":3},{\"memo\":\"new\",\"version\":4}]",
                out.get("bodies").toString(), out.toString());
    }

    @Test
    @DisplayName("Enter saves, Escape cancels, Tab moves to the next cell, and the list has one tab stop")
    void theKeyboardSavesCancelsAndMoves() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        JsonNode out = cellHarness("""
                await load(concept);
                const stops = () => root.querySelectorAll('.cell-edit-btn').filter((b) => b.tabIndex === 0).length;
                out.stops = stops();
                pencil('r1', 'name').focus(); pencil('r1', 'name').emit('keydown', { key: 'ArrowRight' });
                out.right = [document.activeElement === pencil('r1', 'price'), stops()];
                document.activeElement.emit('keydown', { key: 'ArrowDown' });
                out.down = document.activeElement === pencil('r2', 'price');

                await open('r1', 'name'); type('Oolong'); key('Escape'); await settle();
                out.escaped = [sent.length, where(), server.r1.name];
                await open('r1', 'name'); type('Oolong'); key('Tab'); await settle(); out.tabbed = [sent.length, where()];
                key('Tab', { shiftKey: true }); await settle(); out.back = [sent.length, where()];
                key('Enter', { defaultPrevented: true }); await settle(); out.pickerKey = where();
                key('Escape'); await settle();
                await open('r1', 'memo'); type('two'); key('Enter', { shiftKey: true }); await settle();
                out.newLine = [sent.length, where()];
                await open('r2', 'name'); out.elsewhere = [sent.length, where()];
                """);
        assertEquals(1, out.get("stops").asInt(), out.toString());
        assertEquals("[true,1]", out.get("right").toString());
        assertTrue(out.get("down").asBoolean(), out.toString());
        assertEquals("[0,null,\"Tea\"]", out.get("escaped").toString());
        assertEquals("[1,\"r1.price\"]", out.get("tabbed").toString());
        assertEquals("[1,\"r1.name\"]", out.get("back").toString());
        assertEquals("r1.name", out.get("pickerKey").asText(), "a key the control itself took is left to it");
        assertEquals("[1,\"r1.memo\"]", out.get("newLine").toString());
        assertEquals("[2,\"r2.name\"]", out.get("elsewhere").toString(), "opening another cell saves the changed one");
    }

    @Test
    @DisplayName("the UI manifest says which fields are sensitive, and the list wires the cell editor in")
    void theManifestAndTheListCarryIt() throws Exception {
        Path modelPath = Files.createTempFile("npdev-cell-edit-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "cell.edit.demo", "dslVersion": "3.0.0", "version": "1.0",
                  "concepts": [
                    { "name": "Person", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "name", "type": "string", "required": true },
                        { "name": "taxId", "type": "string", "sensitive": true } ] }
                  ]
                }
                """, StandardCharsets.UTF_8);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        Path out = Files.createTempDirectory("npdev-cell-edit-out-");
        new BusinessUiEmitter(TEMPLATES, new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        JsonNode manifest = new ObjectMapper().readTree(Files.readString(
                out.resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json")));
        Map<String, Boolean> sensitive = new LinkedHashMap<>();
        for (JsonNode concept : manifest.get("concepts")) {
            if ("Person".equals(concept.get("conceptName").asText())) {
                for (JsonNode field : concept.get("fields")) {
                    sensitive.put(field.get("name").asText(), field.has("sensitive") && field.get("sensitive").asBoolean());
                }
            }
        }
        assertEquals(Boolean.TRUE, sensitive.get("taxId"), sensitive.toString());
        assertEquals(Boolean.FALSE, sensitive.get("name"), sensitive.toString());
        assertTrue(Files.exists(out.resolve("src/main/resources/static/npdev-business-ui/views/cell-edit.js")));
        String app = app();
        String table = function(app, "renderTable");
        assertTrue(table.contains("decorateCell(td, concept, record, field)"), "each cell is offered to the editor");
        assertTrue(table.contains("decorateTable(table, concept)"));
        assertTrue(table.contains(".cell-editing"), "a click inside the editor does not open the record");
    }

    @Test
    @DisplayName("the concept API hands the screen the record's version, so a stale save can be refused")
    void theConceptApiSendsTheVersion() throws Exception {
        // Booted-app proof: browser-routines/starter-shop/cell-edit-verify-routine.json (the conflict steps).
        String controller = TEMPLATES.raw("business-concept-crud-controller.mustache").replace("\r\n", "\n");
        String fromStore = controller.substring(controller.indexOf("Map<String, Object> toRecordFromConceptRecord("),
                controller.indexOf("@GetMapping(\"/{conceptName}/{id}\")"));
        assertTrue(fromStore.contains("putVersion(out, record.data().get(\"version\"));"), "the list's rows");
        String fromEntity = controller.substring(controller.indexOf("Map<String, Object> toRecord(ConceptMetadata"),
                controller.indexOf("private static Object readValue("));
        assertTrue(fromEntity.contains("putVersion(out, readValue(source, \"version\"));"), "one record, and a write's answer");
    }
}
