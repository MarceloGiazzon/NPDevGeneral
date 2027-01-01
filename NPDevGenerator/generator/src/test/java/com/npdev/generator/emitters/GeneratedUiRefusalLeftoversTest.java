package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.parser.ModelSourceResolver;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Four places where the generated UI offered or showed something the server then refused, or showed nothing readable:
 * a lifecycle state on a panel's add row and on a workbench create, a board card the row rule refuses to move, an
 * {@code @mention} with no bell to show it, and an account reference for a person who may not read accounts. The shipped
 * client scripts are run in node.
 */
class GeneratedUiRefusalLeftoversTest {

    private static final TemplateEngine TEMPLATES = new TemplateEngine("npdev-templates/");
    private static final String UI = "src/main/resources/static/npdev-business-ui/";

    /** A stand-in for the few DOM members these scripts use. */
    private static final String DOM = """
            const vm = require('vm'), fs = require('fs'), assert = require('assert');
            function makeEl(tag) {
              return { tagName: String(tag).toUpperCase(), children: [], attrs: {}, dataset: {}, style: {}, value: '',
                className: '', draggable: false, listeners: {},
                classList: { add() {}, remove() {}, toggle() {}, contains() { return false; } },
                appendChild(c) { this.children.push(c); return c; },
                append(...c) { this.children.push(...c); },
                setAttribute(k, v) { this.attrs[k] = String(v); },
                addEventListener(t, f) { (this.listeners[t] = this.listeners[t] || []).push(f); } };
            }
            """;

    private static boolean nodeAvailable() {
        try {
            Process p = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    /** The source of each named function declared at this indentation; a name that is not there is skipped. */
    private static String functions(String source, int indent, String... names) {
        String pad = " ".repeat(indent);
        StringBuilder out = new StringBuilder();
        for (String name : names) {
            int at = source.indexOf("\n" + pad + "function " + name + "(");
            if (at < 0) {
                at = source.indexOf("\n" + pad + "async function " + name + "(");
            }
            if (at >= 0) {
                int end = source.indexOf("\n" + pad + "}\n", at);
                out.append(source, at, end + indent + 3);
            }
        }
        return out.toString();
    }

    private static String template(String name) {
        return TEMPLATES.raw(name).replace("\r\n", "\n");
    }

    private static void node(String script, String... sources) throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        Path dir = Files.createTempDirectory("npdev-leftovers-node-");
        Path harness = dir.resolve("harness.js");
        Files.writeString(harness, DOM + script, StandardCharsets.UTF_8);
        java.util.List<String> command = new java.util.ArrayList<>(java.util.List.of("node", harness.toString()));
        for (int i = 0; i < sources.length; i++) {
            Path src = dir.resolve("src" + i + ".js");
            Files.writeString(src, sources[i], StandardCharsets.UTF_8);
            command.add(src.toString());
        }
        Process run = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertTrue(run.waitFor(30, TimeUnit.SECONDS), output);
        assertEquals(0, run.exitValue(), output);
        assertTrue(output.endsWith("done"), output);
    }

    // ---------------------------------------------------------------- the manifest --

    private static Path emit(String concepts, boolean identity) throws Exception {
        Path source = Files.createTempDirectory("npdev-leftovers-model-");
        String packs = "";
        if (identity) {
            Path pack = Path.of("..", "..", "NPDevContract", "packs", "identity", "pack.json").toAbsolutePath().normalize();
            Files.createDirectories(source.resolve("packs/identity"));
            Files.copy(pack, source.resolve("packs/identity/pack.json"));
            packs = "\"packs\": [ { \"$ref\": \"packs/identity/pack.json\", \"as\": \"identity\" } ],";
        }
        Files.writeString(source.resolve("model.json"), "{ \"dslVersion\": \"3.0.0\", \"namespace\": \"left.overs\","
                + " \"version\": \"1.0\", " + packs + " \"concepts\": [" + concepts + "] }");
        CompiledModel model = new ModelCompiler().compile(
                new JsonModelParser().parse(new ModelSourceResolver().resolve(source.resolve("model.json"))));
        Path out = Files.createTempDirectory("npdev-leftovers-out-");
        new BusinessUiEmitter(TEMPLATES, new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        return out;
    }

    private static JsonNode manifest(Path out) throws Exception {
        return new ObjectMapper().readTree(Files.readString(out.resolve(UI + "generated-ui-manifest.json")));
    }

    private static final String ID = "{ \"name\": \"id\", \"type\": \"uuid\", \"id\": true, \"required\": true }";

    @Test
    @DisplayName("record comments alone turn the bell on: a mention is stored whether or not anything binds notify")
    void commentsTurnTheBellOn() throws Exception {
        JsonNode commented = manifest(emit("{ \"name\": \"Req\", \"collaboration\": { \"comments\": true },"
                + " \"fields\": [" + ID + "] }", false));
        assertTrue(commented.path("collaboration").path("notifications").asBoolean(), commented.path("collaboration").toString());

        JsonNode silent = manifest(emit("{ \"name\": \"Req\", \"collaboration\": { \"attachments\": true },"
                + " \"fields\": [" + ID + "] }", false));
        assertFalse(silent.has("collaboration"), "attachments alone notify nobody");
    }

    @Test
    @DisplayName("a reference to a built-in concept says so, and no other reference does")
    void builtInTargetsAreMarked() throws Exception {
        JsonNode manifest = manifest(emit("{ \"name\": \"Desk\", \"fields\": [" + ID + ", { \"name\": \"label\", \"type\": \"string\" } ] },"
                + "{ \"name\": \"Ticket\", \"fields\": [" + ID + ","
                + " { \"name\": \"owner\", \"type\": \"reference\", \"reference\": { \"target\": \"identity::User\" } },"
                + " { \"name\": \"desk\", \"type\": \"reference\", \"reference\": { \"target\": \"Desk\" } } ] }", true));
        Map<String, Boolean> builtIn = new LinkedHashMap<>();
        manifest.path("concepts").forEach(concept -> {
            if ("Ticket".equals(concept.path("conceptName").asText())) {
                concept.path("fields").forEach(field -> {
                    if (field.has("reference")) {
                        builtIn.put(field.path("name").asText(), field.path("reference").has("builtinTarget"));
                    }
                });
            }
        });
        assertEquals(Map.of("owner", true, "desk", false), builtIn);
    }

    // ---------------------------------------------------------------- panel add row --

    @Test
    @DisplayName("a panel's add row offers a plain user the initial state only, an administrator every state")
    void thePanelAddRowOffersTheStatesThisPersonMayCreateWith() throws Exception {
        String panels = template("static-assets/business-ui/views/declared-panels.js");
        String source = functions(panels, 4, "humanizeKey", "manifestConceptMatches", "conceptFieldFor", "fieldLabelFor",
                "createDeclaredPanelTextInput", "labelDeclaredPanelInput", "declaredPanelDataSourceMeta",
                "createDeclaredPanelStateInput", "renderDeclaredPanelAddRowForm");
        node("""
                let admin = false, sent = null;
                const ctx = { document: { createElement: makeEl }, NPDevI18n: { t: (id, text) => text },
                  mayStartInAnyState: () => admin,
                  writeRefused: () => false,
                  button: (label, cls, onClick) => Object.assign(makeEl('button'), { click: onClick }),
                  createDeclaredPanelRow: (panel, ds, data) => { sent = data; },
                  state: { manifest: { concepts: [ { conceptName: 'Ticket', fields: [
                    { name: 'title', label: 'Title' },
                    { name: 'status', label: 'Status', initialState: 'NEW', enumValues: ['DOING', 'NEW'],
                      enumOptions: [ { value: 'DOING', label: 'Doing' }, { value: 'NEW', label: 'New' } ] } ] } ] } } };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8') + ';this.form = renderDeclaredPanelAddRowForm;', ctx);
                const entry = { dataSources: [ { name: 'tickets', concept: 'Ticket', rowOps: ['add'], addFormFields: ['title', 'status'] } ] };
                const render = () => ctx.form({ name: 'Desk' }, entry, 'tickets', []);

                let form = render();
                let [title, status, add] = form.children;
                assert.strictEqual(title.tagName, 'TEXTAREA', 'an ordinary field stays free text');
                assert.strictEqual(status.tagName, 'SELECT', 'the status is a choice, not free text');
                assert.deepStrictEqual(status.children.map((o) => [o.value, o.textContent]), [['NEW', 'New']]);
                assert.strictEqual(status.value, 'NEW');
                assert.strictEqual(status.attrs['data-field'], 'status');
                add.click();
                assert.strictEqual(sent.status, 'NEW');

                admin = true;
                status = render().children[1];
                assert.deepStrictEqual(status.children.map((o) => o.value), ['DOING', 'NEW']);
                assert.strictEqual(status.value, 'NEW', 'preselected on the initial one');
                console.log('done');
                """, source);
        String app = template("business-ui-app.mustache");
        assertTrue(app.contains("isImageFileValue, mayStartInAnyState, notify,"), "app.js hands the rule to the module");
    }

    // ---------------------------------------------------------------- board --

    @Test
    @DisplayName("a board card this person may not change is not draggable, has no Move to, and a drop of it does nothing")
    void theBoardDoesNotMoveARefusedRow() throws Exception {
        String app = template("business-ui-app.mustache");
        node("""
                const moved = [];
                let allowed = true, impl = null;
                const ctx = { document: { createElement: makeEl, querySelectorAll: () => [] },
                  NPDevI18n: { t: (id, text) => text }, NPDevViews: { register: (name, view) => { impl = view; } },
                  renderReadFailure() {}, notify() {}, fetchJson() {}, headers() {},
                  conceptAllows: () => allowed, panelState: () => ({ updateHints: { b: false } }) };
                ctx.window = ctx;
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8'), ctx);
                vm.runInContext(fs.readFileSync(process.argv[3], 'utf8') + ';this.viewContext = viewContext;', ctx);

                const concept = { idField: 'id', fields: [], list: { columns: ['title'] },
                  board: { groupBy: 'status', restricted: false, columns: [ { value: 'NEW' }, { value: 'DONE' } ] } };
                const view = ctx.viewContext(concept, { records: [ { id: 'a', status: 'NEW' }, { id: 'b', status: 'NEW' } ], totalElements: 2 });
                view.helpers.setField = async (record) => { moved.push(record.id); };
                const draw = () => impl.render(view);

                let lanes = draw().children;
                const [free, refused] = lanes[0].children.slice(1);
                const hasMoveTo = (card) => card.children.some((c) => c.tagName === 'SELECT');
                assert.strictEqual(free.draggable, true);
                assert.ok(hasMoveTo(free));
                assert.strictEqual(refused.draggable, false, 'the row rule refuses this one');
                assert.ok(!hasMoveTo(refused));
                const drop = (id) => lanes[1].listeners.drop[0]({ preventDefault() {}, dataTransfer: { getData: () => id } });
                drop('b');
                assert.deepStrictEqual(moved, []);
                drop('a');
                assert.deepStrictEqual(moved, ['a']);

                allowed = false;
                assert.strictEqual(draw().children[0].children[1].draggable, false, 'no update permission: nothing moves');
                console.log('done');
                """, template("static-assets/business-ui/views/board.js"),
                functions(app, 2, "viewContext", "rowMayBeUpdated", "mayTakeTransition"));
    }

    // ---------------------------------------------------------------- account references --

    private static final String ACCOUNT = "3f1d2c4b-1111-4222-8333-44449a1b2c3d";
    private static final String WAREHOUSE = "7a7a7a7a-1111-4222-8333-55550e0e0e0e";

    @Test
    @DisplayName("an account reference reads as such for a person who may not read accounts, and nothing is requested")
    void anAccountThisPersonMayNotReadIsNamedWithoutAsking() throws Exception {
        String app = template("business-ui-app.mustache");
        node("""
                const asked = [], labelled = [];
                let labelHit = null;
                const ctx = { state: { referenceLabels: {}, manifest: { concepts: [ { conceptName: 'Warehouse', displayName: 'Warehouse' } ] },
                    permissions: { concepts: { 'identity::User': { read: false }, Warehouse: { read: false }, Product: { read: true } } } },
                  UUID_TEXT: /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i,
                  platformString: (id, text, vars) => text.replace(/\\{(\\w+)\\}/g, (m, k) => vars && k in vars ? vars[k] : m),
                  referenceCacheKey: (reference, id) => reference.targetConcept + ':' + id,
                  headers: () => ({}), setStatus: () => assert.fail('no banner'), text: (v) => v == null ? '' : String(v),
                  fetchJson: async (url) => { asked.push(url); return { id: 'x', name: 'Tea' }; },
                  labelRows: async () => {}, lookupLabel: (reference, row) => row.name,
                  labelOnlyLookup: async (reference, id) => { labelled.push(id); return labelHit; },
                  labelFromLabelOnlyAnswer: (reference, hit) => hit.row.name };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8') + ';this.load = loadReferenceLabel;', ctx);
                const field = (targetConcept, extra) => ({ name: 'ref', reference: Object.assign(
                  { targetConcept, targetIdField: 'id', endpointBase: '/api/' + targetConcept, sourceConcept: 'Ticket', sourceField: 'ref' }, extra) });
                (async () => {
                  const account = field('identity::User', { builtinTarget: true });
                  assert.strictEqual(await ctx.load(account, process.argv[3]), 'Account \\u20269a1b2c3d (name hidden)');
                  assert.deepStrictEqual([asked, labelled], [[], []], 'no request that is known to be refused');

                  labelHit = { row: { name: 'Main store' } };
                  assert.strictEqual(await ctx.load(field('Warehouse'), process.argv[4]), 'Main store');
                  assert.deepStrictEqual(asked, [], 'the record GET is skipped');
                  assert.deepStrictEqual(labelled, [process.argv[4]], 'the label route is still asked');

                  labelHit = null;
                  ctx.state.referenceLabels = {};
                  assert.strictEqual(await ctx.load(field('Warehouse'), process.argv[4]), 'Warehouse \\u20260e0e0e0e (no access)');
                  assert.strictEqual(await ctx.load(field('Warehouse'), 'WH-01'), 'WH-01', 'a business key already reads');

                  assert.strictEqual(await ctx.load(field('Product'), 'p1'), 'Tea');
                  assert.deepStrictEqual(asked, ['/api/Product/p1'], 'a readable target is asked as before');
                  console.log('done');
                })().catch((e) => { console.error(e); process.exit(1); });
                """.replace("process.argv[3]", "'" + ACCOUNT + "'").replace("process.argv[4]", "'" + WAREHOUSE + "'"),
                functions(app, 2, "targetReadRefused", "hiddenReferenceLabel", "loadReferenceLabel"));
    }

    @Test
    @DisplayName("the workbench's selection list shows the same stand-in and asks only for the permissions")
    void theWorkbenchListDoesNotAskForARefusedAccount() throws Exception {
        String page = template("workbench-page.html.mustache");
        node("""
                const asked = [];
                const ctx = { NPDevI18n: { t: (id, text, vars) => text.replace(/\\{(\\w+)\\}/g, (m, k) => vars[k]) },
                  refLabelCache: {}, permissionsAnswer: null, authHeaders: () => ({}), referenceLabel: (ref, row) => row.name,
                  labelOnlyRow: async () => null,
                  fetch: async (url) => { asked.push(url); return url === '/api/me/permissions'
                    ? { ok: true, json: async () => ({ concepts: { 'identity::User': { read: false } } }) }
                    : { ok: false, status: 403 }; } };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8') + ';this.resolve = resolveReference;', ctx);
                (async () => {
                  const ref = { targetConcept: 'identity::User', builtinTarget: true, endpointBase: '/api/users', targetIdField: 'id' };
                  assert.strictEqual(await ctx.resolve(ref, 'ID'), 'Account \\u20269a1b2c3d (name hidden)');
                  assert.strictEqual(await ctx.resolve(ref, 'ID'), 'Account \\u20269a1b2c3d (name hidden)');
                  assert.deepStrictEqual(asked, ['/api/me/permissions']);
                  console.log('done');
                })().catch((e) => { console.error(e); process.exit(1); });
                """.replace("'ID'", "'" + ACCOUNT + "'"),
                functions(page, 2, "isViaReference", "fetchReferenceRow", "accountReadRefused", "hiddenReferenceLabel",
                        "resolveReference"));
    }

    // ---------------------------------------------------------------- workbench create --

    @Test
    @DisplayName("a workbench create starts in the initial state and offers a plain user no other, rows included")
    void aWorkbenchCreateOffersTheInitialStateOnly() throws Exception {
        String page = template("workbench-page.html.mustache");
        String source = "var stateRules = {}; var mayStartAnywhere = false; var activeFocusKey = null; var EDITABLE = true;\n"
                + functions(page, 2, "stateRulesOf", "stateRule", "loadStateRules", "seedState", "createStore",
                        "stateCell", "rowCell");
        node("""
                let roles = [], ids = 0;
                const manifest = { concepts: [
                  { conceptName: 'Project', fields: [ { name: 'status', initialState: 'PLANNED', enumValues: ['ACTIVE', 'PLANNED'],
                      enumOptions: [ { value: 'PLANNED', label: 'Planned' } ] } ] },
                  { conceptName: 'Task', fields: [ { name: 'status', initialState: 'TODO', enumValues: ['DONE', 'TODO'] } ] } ] };
                const resp = { rootConcept: 'Project', data: {}, workbench: { root: 'Project', header: { fields: ['name', 'status'] },
                  sections: [ { collection: 'tasks', concept: 'Task', columns: ['title', 'status'] } ] } };
                const ctx = { document: { createElement: makeEl }, el: (html) => makeEl(/^<(\\w+)/.exec(html)[1]),
                  clone: (v) => v === undefined ? undefined : JSON.parse(JSON.stringify(v)),
                  pick: (o, fs) => Object.fromEntries((fs || []).map((f) => [f, o[f]])), genId: () => 'new-' + (++ids),
                  seedUiState() {}, cell: () => makeEl('input'), updateLiveComputed() {}, scheduleRecompute() {}, authHeaders: () => ({}),
                  fetch: async (url) => ({ ok: true, json: async () => url === '/api/me' ? { roles } : manifest }) };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8') + ';this.load = loadStateRules; this.create = createStore;'
                  + 'this.rule = stateRule; this.state = stateCell; this.row = rowCell;', ctx);
                const states = (control) => control.children.map((o) => o.value);
                (async () => {
                  await ctx.load(resp);
                  let store = ctx.create(resp);
                  assert.strictEqual(store.headerValue('status'), 'PLANNED', 'a new record starts in the initial state');
                  store.markLoaded();
                  assert.ok(!store.hasUserChanges(), 'which is not a change of the person\\u2019s own');
                  store.addRow('tasks');
                  const row = store.view().sections[0].rows[0];
                  assert.strictEqual(row.values.status, 'TODO', 'and so does a new row');

                  const header = ctx.state(ctx.rule('Project'), 'PLANNED', () => {}, 'h:status');
                  assert.strictEqual(header.tagName, 'SELECT');
                  assert.deepStrictEqual(states(header), ['PLANNED']);
                  assert.strictEqual(header.children[0].textContent, 'Planned');
                  const added = ctx.row('Task', row.id, 'status', 'TODO', () => {}, 's:tasks:' + row.id + ':status');
                  assert.deepStrictEqual(states(added), ['TODO']);
                  assert.strictEqual(ctx.row('Task', 'stored-id', 'status', 'TODO', () => {}, 'k').tagName, 'INPUT', 'a saved row is left alone');
                  assert.strictEqual(ctx.row('Task', row.id, 'title', '', () => {}, 'k').tagName, 'INPUT');

                  roles = ['ADMIN'];
                  await ctx.load(resp);
                  assert.deepStrictEqual(states(ctx.state(ctx.rule('Project'), 'PLANNED', () => {}, 'h:status')), ['ACTIVE', 'PLANNED']);
                  console.log('done');
                })().catch((e) => { console.error(e); process.exit(1); });
                """, source);
        assertTrue(page.contains("return loadStateRules(resp).then(function () { return resp; });"), "loaded before the first render");
        assertTrue(page.contains("if (lc && lc.statusField && si.value && !createInitialOnly) {"),
                "no button that would create a record further on");
    }

    @Test
    @DisplayName("the workbench page's script still parses")
    void theWorkbenchPageScriptParses() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        // the two JSON literals the emitter always fills; left out, the script would not be JavaScript at all
        String page = TEMPLATES.render("workbench-page.html.mustache", Map.of("filtersJson", "[]", "stringsJson", "{}"))
                .replace("\r\n", "\n");
        int start = page.lastIndexOf("<script>") + "<script>".length();
        Path script = Files.createTempFile("npdev-workbench-", ".js");
        Files.writeString(script, page.substring(start, page.indexOf("</script>", start)), StandardCharsets.UTF_8);
        Process run = new ProcessBuilder("node", "--check", script.toString()).redirectErrorStream(true).start();
        String output = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(run.waitFor(30, TimeUnit.SECONDS), output);
        assertEquals(0, run.exitValue(), output);
    }
}
