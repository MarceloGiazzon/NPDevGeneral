package com.npdev.generator.emitters;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * N1 (UI review 2026-12-08, finding F4): a single reference field is a combobox, not a grey read-only box with a Browse
 * button. These are the guards of that change: the control keeps the WAI-ARIA combobox contract, searches the way the
 * server can answer it correctly (a pushed-down where clause, never an aborted fetch), remembers recents under the
 * prefix the shell wipes at sign-out, and keeps the class names and sibling order the browser routines, the explorer
 * and the Browse dialog depend on. The behaviour itself is proven in a real browser (see the N1 proof folder); this
 * class pins the shape so a refactor cannot drop it silently.
 */
class BusinessUiEmitterReferenceComboboxTest {

    private static final String STATIC = "src/main/resources/static/npdev-business-ui/";

    private static final String MODEL = """
            {
              "namespace": "ref.combobox.demo",
              "dslVersion": "3.0.0",
              "version": "1.0",
              "concepts": [
                {
                  "name": "Warehouse",
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "name", "type": "string", "required": true }
                  ]
                },
                {
                  "name": "Lot",
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "warehouseId", "type": "reference", "required": true,
                      "reference": { "target": "Warehouse", "displayField": "name" } }
                  ]
                }
              ]
            }
            """;

    private static Path emitted;

    private static synchronized Path emit() throws Exception {
        if (emitted == null) {
            Path modelPath = Files.createTempFile("npdev-ref-combobox-", ".json");
            Files.writeString(modelPath, MODEL);
            CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
            Path out = Files.createTempDirectory("npdev-ref-combobox-out-");
            new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                    .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
            emitted = out;
        }
        return emitted;
    }

    private static String formInputs() throws Exception {
        return Files.readString(emit().resolve(STATIC + "views/form-inputs.js"));
    }

    private static String appJs() throws Exception {
        return Files.readString(emit().resolve(STATIC + "app.js"));
    }

    private static String styleCss() throws Exception {
        return Files.readString(emit().resolve(STATIC + "style.css"));
    }

    /** The text of one source function, from its header up to (not including) the next header. */
    private static String between(String source, String from, String to) {
        int start = source.indexOf(from);
        assertTrue(start >= 0, "missing: " + from);
        int end = source.indexOf(to, start + from.length());
        assertTrue(end > start, "missing: " + to);
        return source.substring(start, end);
    }

    private static String combobox() throws Exception {
        return between(formInputs(), "function createReferenceCombobox(", "function createLookupInput(");
    }

    private static String resource(String path) throws IOException {
        try (InputStream in = BusinessUiEmitterReferenceComboboxTest.class.getResourceAsStream(path)) {
            assertTrue(in != null, path + " is on the classpath");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void theReferenceBoxIsAnAriaComboboxWithAListboxAndOptions() throws Exception {
        String js = combobox();
        assertTrue(js.contains("input.setAttribute(\"role\", \"combobox\");"), "the visible input is the combobox");
        assertTrue(js.contains("\"aria-expanded\""));
        assertTrue(js.contains("\"aria-controls\""));
        assertTrue(js.contains("\"aria-activedescendant\""), "DOM focus stays in the input, the active option is announced");
        assertTrue(js.contains("\"aria-autocomplete\", \"list\""));
        assertTrue(js.contains("listbox.setAttribute(\"role\", \"listbox\");"));
        assertTrue(js.contains("option.setAttribute(\"role\", \"option\");"));
        assertTrue(js.contains("input.setAttribute(\"aria-label\", comboLabel);"),
                "the control sits inside the field's label element, whose text would swallow every option: it needs its own name");
        assertTrue(js.contains("live.setAttribute(\"role\", \"status\");"), "the result count is announced");
        assertTrue(js.contains("popup.hidden = true;"), "the list is always in the DOM so aria-controls resolves");
    }

    @Test
    void theKeyboardMapFollowsTheAriaPracticesAndEscapeClosesOnlyTheList() throws Exception {
        String js = combobox();
        for (String key : List.of("ArrowDown", "ArrowUp", "PageDown", "PageUp", "Enter", "Escape", "Tab")) {
            assertTrue(js.contains("case \"" + key + "\":"), key + " is handled");
        }
        String escape = between(js, "case \"Escape\":", "case \"Tab\":");
        assertTrue(escape.contains("event.stopPropagation();"),
                "Escape inside a dialog closes the dialog: the combobox must consume it while the list is open or text is uncommitted");
        String enter = between(js, "case \"Enter\":", "case \"Escape\":");
        assertTrue(enter.contains("event.preventDefault();"), "Enter picks the highlighted option and must not submit the form");
        assertTrue(js.contains("\"compositionstart\"") && js.contains("\"compositionend\""),
                "no search while an input method is composing");
    }

    @Test
    void aSearchIsPushedDownAndAStaleAnswerIsDroppedByASequenceNumberNeverAborted() throws Exception {
        String all = formInputs();
        assertTrue(all.contains("\":contains:\""), "where=<displayField>:contains:<text>: the filter parameter only reads 1000 rows");
        assertTrue(all.contains("params.set(\"filter\", q);"), "the filter is the fallback, not the first choice");
        assertTrue(all.contains("function referenceSearchParams("));
        assertFalse(all.contains("AbortController"), "an aborted fetch looks like a dead connection to fetchJson");
        String js = combobox();
        assertTrue(js.contains("const mine = ++seq;") && js.contains("if (mine !== seq) { return; }"));
        assertTrue(js.contains("REF_DEBOUNCE_MS"));
        String shared = between(formInputs(), "async function loadReferenceChoices(", "function referenceRecentsKey(");
        assertTrue(shared.contains("referenceInvalidSort(error)"), "an unsortable display field is retried without sort");
    }

    @Test
    void browseSharesTheComboboxSearchStartsFromTheTypedTextShowsTheTotalAndHandsTheFocusBack() throws Exception {
        String all = formInputs().replace("\r\n", "\n");
        String shared = between(all, "async function loadReferenceChoices(", "function referenceRecentsKey(");
        assertTrue(shared.contains("referenceSearchParams(reference, query, declaredWhere,"),
                "one search rule (where=contains, then the filter fallback) for the list and the dialog");
        String js = between(all, "function createReferenceCombobox(", "function createLookupInput(");
        assertTrue(js.contains("return loadReferenceChoices(reference, query,"), "the combobox list uses the shared search");
        assertTrue(js.contains("openPickerDialog(field, function (id, label) { setValue(id, label); input.focus(); }, browseBtn, query);"),
                "Browse opens on the text already typed, and a pick hands the focus back to the combobox");
        assertTrue(js.contains("if (next && wrapper.contains(next)) {\n          if (typed) { browseQuery = currentQuery(); }")
                        && between(js, "case \"Tab\":", "default:").contains("if (typed) { browseQuery = currentQuery(); }")
                        && js.contains("browseBtn.addEventListener(\"mousedown\", function () { browseQuery = currentQuery(); });"),
                "leaving the box for Browse settles it back to the committed label: the typed text is kept before that");
        String picker = between(all, "function openPickerDialog(", "    return {\n");
        assertTrue(picker.contains("function openPickerDialog(field, onSelect, contextElement, initialQuery)"));
        assertTrue(picker.contains("searchInput.value = text(initialQuery);"), "the dialog's search box starts with the typed text");
        assertTrue(picker.contains("await loadReferenceChoices(reference, normalizedFilter, where, PICKER_PAGE_SIZE);"),
                "the dialog no longer sends the free-text filter first (it reads only the first 1000 rows of a target)");
        assertFalse(picker.contains("params.set(\"filter\", normalizedFilter);"));
        assertEquals(2, picker.split("if \\(mine !== pickerSeq\\) \\{ return; \\}", -1).length - 1,
                "a stale dialog answer, rows or failure, is dropped and never drawn over a newer one");
        assertTrue(picker.contains("footer.className = \"picker-footer\";")
                && picker.contains("NPDevI18n.t(\"panels.form.refMore\", \"Showing {shown} of {total}. Keep typing to narrow down.\""),
                "a truncated dialog says how many rows exist, with the combobox's own sentence");
        String pick = between(picker, "function pickRow() {", "tr.addEventListener(\"click\", pickRow);");
        assertTrue(pick.indexOf("closeModalIn(el.pickerModalRoot);") >= 0
                && pick.indexOf("closeModalIn(el.pickerModalRoot);") < pick.indexOf("onSelect(id, label);"),
                "the dialog closes (and refocuses its opener) BEFORE onSelect, so the caller's focus wins");
    }

    @Test
    void aPickFiresInputAndChangeSoTheDirtyGuardAndVisibleWhenRulesRun() throws Exception {
        String js = combobox();
        assertTrue(js.contains("hidden.dispatchEvent(new Event(\"input\", { bubbles: true }));"));
        assertTrue(js.contains("hidden.dispatchEvent(new Event(\"change\", { bubbles: true }));"));
        assertTrue(js.contains("option.addEventListener(\"click\", function () { pick(item); });"),
                "an option is picked on click, so a touch scroll never selects");
        assertTrue(js.contains("popup.addEventListener(\"click\", function (event) { event.preventDefault(); });"),
                "the list sits inside a label: a click on it must not become a click on the input");
        assertTrue(js.contains("popup.addEventListener(\"mousedown\", function (event) { event.preventDefault(); });"));
    }

    @Test
    void recentsAreKeptPerPersonUnderThePrefixTheShellWipesAtSignOut() throws Exception {
        String all = formInputs();
        assertTrue(all.contains("\"npdev.offline.v1:recent:\""));
        String shell = Files.readString(emit().resolve("src/main/resources/static/shell.js"));
        assertTrue(shell.contains("\"npdev.offline.v1:\""), "the shell still wipes everything under that prefix");
        assertTrue(combobox().contains("Array.isArray(reference.defaultFilterExpression)"),
                "a declared picker filter hides recents: a remembered row might not satisfy it any more");
    }

    @Test
    void theClassNamesAndSiblingOrderTheRoutinesAndTheExplorerRelyOnSurvive() throws Exception {
        String js = combobox();
        assertTrue(js.contains("wrapper.className = \"lookup-control ref-combobox\";"));
        int hidden = js.indexOf("hidden.type = \"hidden\";");
        int display = js.indexOf("input.className = \"lookup-display\";");
        int clear = js.indexOf("button(\"×\", \"lookup-clear\"");
        int browse = js.indexOf("\"lookup-browse\"");
        assertTrue(hidden >= 0 && hidden < display && display < clear && clear < browse,
                "flat order: hidden id, display input, clear, browse (the explorer uses the sibling combinator)");
        assertTrue(js.contains("hidden.name = field.name;"));
        assertFalse(js.contains("input.name ="), "only the hidden input is named: form.elements and the dirty snapshot see one control");
        String all = formInputs();
        assertTrue(all.contains("function openPickerDialog("));
        assertTrue(all.contains("searchInput.className = \"picker-search\";"));
        assertTrue(all.contains("table.className = \"records picker-records\";"));
        assertTrue(all.contains("tr.className = \"picker-row\";"));
    }

    @Test
    void autocompleteAndLookupAreOneControlAndTheOldReadOnlyBoxIsGone() throws Exception {
        String all = formInputs();
        assertTrue(all.contains("return createReferenceCombobox(field, value, { browse: true });"));
        assertTrue(all.contains("return createReferenceCombobox(field, value, { browse: false });"));
        assertFalse(all.contains("display.readOnly = true"), "the visible box is an editable combobox now");
        String referenceAutocomplete = between(all, "function createAutocompleteInput(", "function createEnumAutocompleteInput(");
        assertFalse(referenceAutocomplete.contains("autocomplete-suggestion"), "the reference autocomplete no longer builds its own suggestion list");
        assertTrue(all.indexOf("autocomplete-suggestion") > all.indexOf("function createEnumAutocompleteInput("),
                "only the ENUM autocomplete still uses the autocomplete-* markup, so those CSS rules are not dead");
        assertTrue(all.contains("referenceConceptNoun(reference)"), "the placeholder noun carries no namespace");
    }

    @Test
    void theFormHooksCarryTheStateAndTheErrorsToTheVisibleBox() throws Exception {
        String app = appJs();
        assertTrue(app.contains("control._npdevSetState(control.disabled, readonly);"),
                "disabled and read-only by rule reach the visible box, Browse and clear, not only the hidden id");
        assertTrue(app.contains("const ariaTarget = control._npdevProxy || control;"));
        assertTrue(app.contains("shown.setAttribute(\"aria-invalid\", \"true\");"));
        // a rejected save focuses the error summary; its links must point at the visible box, not at a hidden input
        assertTrue(app.contains("wrapper.querySelector(\"input:not([type=hidden]), select, textarea, button\")"),
                "an error on a widget whose value sits in a hidden input goes to its visible control");
        assertTrue(app.contains("control: shown,"), "the error summary links to that control");
        String hook = formInputs();
        assertTrue(hook.contains("hidden._npdevSetState = function (isDisabled, isReadOnly) {"));
        assertTrue(hook.contains("hidden._npdevProxy = input;"));
    }

    @Test
    void theStyleIsTokenOnlyHasAPhoneLayoutAndNoLongerPaintsTheBoxAsDisabled() throws Exception {
        String css = styleCss();
        String region = between(css, "/* N1 combobox */", "/* /N1 combobox */");
        for (String token : List.of("var(--np-radius-lg", "var(--np-elev-lg)", "var(--np-border)", "var(--np-accent)",
                "var(--np-surface", "var(--np-row-hover)", "var(--np-text-muted)")) {
            assertTrue(region.contains(token), token + " themes the list");
        }
        assertFalse(Pattern.compile("#[0-9a-fA-F]{3,8}\\b").matcher(region).find(), "no hard-coded colour in the combobox region");
        assertFalse(region.contains("rgba(") || region.contains("rgb("), "no hard-coded colour in the combobox region");
        Matcher radius = Pattern.compile("border-radius:\\s*([^;]+);").matcher(region);
        while (radius.find()) {
            assertTrue(radius.group(1).startsWith("var(--np-radius"), "radius comes from the theme: " + radius.group(1));
        }
        assertTrue(region.contains("@media (max-width: 768px)") && region.contains("min-height: 44px;"), "touch targets on a phone");
        assertTrue(region.contains("@media (forced-colors: active)") && region.contains("Highlight"));
        assertTrue(region.contains(".modal .ref-popup") && region.contains("position: static;"),
                "inside a dialog the list is part of the flow");
        // the plain rule (the one every reference box got before N1); a denied target may legitimately use the default cursor
        Matcher display = Pattern.compile("(?m)^\\.lookup-display\\s*\\{([^}]*)\\}").matcher(css);
        assertTrue(display.find(), "the plain .lookup-display rule is still emitted");
        assertFalse(display.group(1).contains("cursor: default") || display.group(1).contains("background: var(--np-bg)"),
                "the box must not read as a disabled field");
    }

    @Test
    void everyNewTextIsInTheCatalogueInEnglishAndPortuguese() throws Exception {
        List<String> ids = List.of("refRecent", "refAll", "refLoading", "refSearching", "refCountOne", "refCountMany", "refMore",
                "refEmpty", "refNoAccess", "refRetry", "refTryBrowse", "browseAria", "comboAria");
        String en = resource("/npdev-i18n/panels.en.json");
        String pt = resource("/npdev-i18n/panels.pt.json");
        String js = formInputs();
        for (String id : ids) {
            String key = "\"panels.form." + id + "\"";
            assertTrue(en.contains(key), key + " in panels.en.json");
            assertTrue(pt.contains(key), key + " in panels.pt.json");
            assertTrue(js.contains("NPDevI18n.t(\"panels.form." + id + "\""), id + " is used through the catalogue");
        }
        assertTrue(pt.contains("Todas as opções") && pt.contains("Você não tem acesso à lista de {concept}."), "pt carries its accents");
    }

    private static boolean nodeOnPath() {
        try {
            Process process = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    @Test
    void thePureHelpersBuildTheQueryRecentsAndKeysAsDesigned() throws Exception {
        Assumptions.assumeTrue(nodeOnPath(), "node is not on PATH");
        Path out = emit();
        Path script = out.resolve("reference-combobox-model-test.js");
        Files.writeString(script, """
                const vm = require("vm"); const fs = require("fs"); const assert = require("assert");
                globalThis.window = globalThis;
                let factory = null;
                globalThis.NPDevViews = { registerModule: function (name, f) { assert.strictEqual(name, "formInputs"); factory = f; } };
                globalThis.NPDevI18n = { t: function (id, en, vars) { let out = en; Object.keys(vars || {}).forEach(function (k) { out = out.split("{" + k + "}").join(vars[k]); }); return out; } };
                vm.runInThisContext(fs.readFileSync(process.argv[2], "utf8"));
                assert.ok(factory, "form-inputs.js registers the formInputs module");
                const host = {
                  text: function (v) { return v === null || v === undefined ? "" : String(v); },
                  humanize: function (s) { return String(s).replace(/([a-z0-9])([A-Z])/g, "$1 $2").replace(/^./, function (c) { return c.toUpperCase(); }).trim(); },
                  referenceCacheKey: function (r, id) { return [r.targetConcept || "", r.targetIdField || "", id, r.displayField || ""].join("|"); },
                  state: { referenceLabels: {} }
                };
                const api = factory(host);
                const ref = { targetConcept: "Approvals::ApprovalRequest", targetIdField: "id", displayField: "name", endpointBase: "/api/concepts/approval_request" };

                // the noun never carries the namespace
                assert.strictEqual(api.referenceConceptNoun(ref), "Approval Request");
                assert.strictEqual(api.referenceConceptNoun({ targetConcept: "Invoice" }), "Invoice");
                assert.strictEqual(api.referenceConceptNoun({}), "");

                // empty query: first page, sorted by the display field, nothing else
                let p = api.referenceSearchParams(ref, "", "", {});
                assert.strictEqual(p.get("page"), "0"); assert.strictEqual(p.get("size"), "20");
                assert.strictEqual(p.get("sort"), "name"); assert.strictEqual(p.get("direction"), "asc");
                assert.strictEqual(p.get("where"), null); assert.strictEqual(p.get("filter"), null);

                // a typed query is PUSHED DOWN (the free-text filter only reads the first 1000 rows of a target)
                p = api.referenceSearchParams(ref, "  ab ", "", {});
                assert.strictEqual(p.get("where"), "name:contains:ab"); assert.strictEqual(p.get("filter"), null);

                // the declared picker filter is ANDed with the typed text, and orderBy[0] wins the sort
                p = api.referenceSearchParams(Object.assign({}, ref, { orderBy: ["code", "name"] }), "ab", "status:eq:ACTIVE", {});
                assert.strictEqual(p.get("where"), "status:eq:ACTIVE,name:contains:ab"); assert.strictEqual(p.get("sort"), "code");
                p = api.referenceSearchParams(ref, "", "status:eq:ACTIVE", {});
                assert.strictEqual(p.get("where"), "status:eq:ACTIVE");

                // a value a where clause cannot carry (comma, semicolon), a forced fallback, and a target with no display field use the filter
                p = api.referenceSearchParams(ref, "a,b", "", {});
                assert.strictEqual(p.get("filter"), "a,b"); assert.strictEqual(p.get("where"), null);
                assert.strictEqual(api.referenceSearchParams(ref, "a;b", "", {}).get("filter"), "a;b");
                p = api.referenceSearchParams(ref, "ab", "x:eq:1", { forceFilter: true });
                assert.strictEqual(p.get("filter"), "ab"); assert.strictEqual(p.get("where"), "x:eq:1");
                p = api.referenceSearchParams({ targetIdField: "id", displayField: "id" }, "ab", "", {});
                assert.strictEqual(p.get("filter"), "ab"); assert.strictEqual(p.get("where"), null);
                p = api.referenceSearchParams(ref, "ab", "", { dropSort: true });
                assert.strictEqual(p.get("sort"), null); assert.strictEqual(p.get("direction"), null);
                assert.strictEqual(api.referenceCanPushDown(ref, "ab"), true);
                assert.strictEqual(api.referenceCanPushDown(ref, "a,b"), false);
                assert.strictEqual(api.referenceCanPushDown({ displayField: "" }, "ab"), false);

                // colons inside the typed value are fine: the server splits a clause into at most three parts
                assert.strictEqual(api.referenceSearchParams(ref, "a:b", "", {}).get("where"), "name:contains:a:b");

                // recents: newest first, no duplicate, capped at 5, a different actor and a different display rule are different keys
                let list = [];
                ["a", "b", "c", "d", "e", "f"].forEach(function (id) { list = api.referenceRecentsAdd(list, id, "L" + id, 5); });
                assert.deepStrictEqual(list.map(function (e) { return e.id; }), ["f", "e", "d", "c", "b"]);
                list = api.referenceRecentsAdd(list, "d", "renamed", 5);
                assert.deepStrictEqual(list.map(function (e) { return e.id; }), ["d", "f", "e", "c", "b"]);
                assert.strictEqual(list[0].label, "renamed");
                assert.deepStrictEqual(api.referenceRecentsAdd(null, "x", "X", 5), [{ id: "x", label: "X" }]);
                const key = api.referenceRecentsKey("actor-1", ref);
                assert.ok(key.indexOf("npdev.offline.v1:recent:actor-1:") === 0, key);
                assert.notStrictEqual(key, api.referenceRecentsKey("actor-2", ref));
                assert.notStrictEqual(key, api.referenceRecentsKey("actor-1", Object.assign({}, ref, { displayField: "code" })));

                // the muted second line shows only picker columns the label does not already show; never the id
                assert.strictEqual(api.referenceOptionDetail({ displayField: "name", pickerColumns: ["name", "city", "id", "zip"], targetIdField: "id" }, { name: "A", city: "Rio", id: "1", zip: 123 }), "Rio · 123");
                assert.strictEqual(api.referenceOptionDetail({ displayField: "name", pickerColumns: ["name"], targetIdField: "id" }, { name: "A" }), "");
                assert.strictEqual(api.referenceOptionDetail({ displayField: "name", displayTemplate: "{name}", pickerColumns: ["city"] }, { city: "x" }), "");
                console.log("reference combobox model test: OK");
                """);
        Process process = new ProcessBuilder("node", script.toString(), out.resolve(STATIC + "views/form-inputs.js").toString())
                .directory(out.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "node timed out");
        assertEquals(0, process.exitValue(), output);
    }
}
