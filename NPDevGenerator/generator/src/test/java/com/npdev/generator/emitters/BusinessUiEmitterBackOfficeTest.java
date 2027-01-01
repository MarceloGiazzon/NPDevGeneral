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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FORM P0-T7 back-office quick wins: the manifest carries the facts the UI needs for a column budget, a singular
 * label and an honest empty list, and GET /api/me/permissions exists so the menu can hide what a role can never open.
 */
public class BusinessUiEmitterBackOfficeTest {

    private static Path out;
    private static JsonNode manifest;

    @BeforeAll
    static void emit() throws Exception {
        Path modelPath = Files.createTempFile("npdev-backoffice-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "backoffice.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    {
                      "name": "Ride",
                      "access": { "read": "riderId == $user.id" },
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "riderId", "type": "string" },
                        { "name": "driverId", "type": "string" },
                        { "name": "status", "type": "string" },
                        { "name": "pickup", "type": "string" },
                        { "name": "dropoff", "type": "string" },
                        { "name": "fare", "type": "decimal" },
                        { "name": "currency", "type": "string" },
                        { "name": "notes", "type": "string" }
                      ]
                    },
                    {
                      "name": "Vehicle",
                      "ui": { "label": "Fleet" },
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "plate", "type": "string" }
                      ]
                    }
                  ]
                }
                """);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        out = Files.createTempDirectory("npdev-backoffice-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        manifest = new ObjectMapper().readTree(Files.readString(
                out.resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json")));
    }

    private static JsonNode concept(String name) {
        for (JsonNode concept : manifest.get("concepts")) {
            if (name.equals(concept.get("conceptName").asText())) {
                return concept;
            }
        }
        throw new AssertionError("no concept " + name);
    }

    @Test
    void aConceptWithMoreFieldsThanTheBudgetOpensWithSevenColumnsAndKeepsAllOfThemAvailable() {
        JsonNode list = concept("Ride").get("list");
        assertEquals(9, list.get("columns").size(), "every field stays available to the Columns toggle");
        assertEquals(BusinessUiEmitter.DEFAULT_COLUMN_BUDGET, list.get("defaultColumns").size());
        // T5: the generated UUID key is the first column to go, so the budget is spent on real fields.
        assertEquals("riderId", list.get("defaultColumns").get(0).asText());
    }

    @Test
    void aSmallConceptOnlyLosesItsUuidIdColumnFromTheOpeningSet() {
        JsonNode list = concept("Vehicle").get("list");
        assertEquals(2, list.get("columns").size());
        assertEquals(1, list.get("defaultColumns").size());
        assertEquals("plate", list.get("defaultColumns").get(0).asText());
    }

    @Test
    void singularNameIsDerivedOnlyWhenTheAuthorDidNotWriteALabel() {
        assertEquals("Ride", concept("Ride").get("singularName").asText());
        assertEquals("Rides", concept("Ride").get("displayName").asText());
        assertFalse(concept("Vehicle").has("singularName"), "an author-written ui.label is used exactly as written");
        assertEquals("Fleet", concept("Vehicle").get("displayName").asText());
    }

    @Test
    void rowScopedIsSetOnlyForAConceptWithAnAccessReadRule() {
        assertTrue(concept("Ride").get("rowScoped").asBoolean());
        assertFalse(concept("Vehicle").has("rowScoped"));
    }

    @Test
    void theMeControllerAnswersPermissionsFromTheSameCheckTheServicesEnforce() throws Exception {
        String controller = Files.readString(out.resolve("src/main/java/com/npdev/generated/controllers/GeneratedMeController.java"));
        assertTrue(controller.contains("@GetMapping(\"/api/me/permissions\")"));
        assertTrue(controller.contains("concepts.put(\"Ride\", permissionsOf(\"Ride\", context));"));
        assertTrue(controller.contains("concepts.put(\"Vehicle\", permissionsOf(\"Vehicle\", context));"));
        assertTrue(controller.contains("runtimeSupport.isCrudPermitted(conceptName, \"READ\", context)"));
        // With sign-in on, identity rows are changed on the Users screen: no create/update/delete is offered here.
        assertTrue(controller.contains("boolean writable = !(signInOn && conceptName.startsWith(\"identity::\")"));
        for (String operation : new String[] {"create", "update", "delete"}) {
            assertTrue(controller.contains("operations.put(\"" + operation + "\", writable &&"), operation);
        }
    }

    @Test
    void everyWayToChangeARecordIsOfferedOnlyWhenThePermissionsAllowIt() throws Exception {
        String js = CarvedUiModules.appJsWithModules(out);
        for (String gate : new String[] {
                "if (conceptAllows(concept, \"update\") && rowMayBeUpdated(concept, record)) {\n          rowAction(platformString(\"app.row.edit\"",
                "if (conceptAllows(concept, \"delete\") && !(panel.deleteHints",
                "if (conceptAllows(concept, \"create\")) {\n      actions.appendChild(button(platformString(\"app.toolbar.importCsv\"",
                "if (conceptAllows(concept, \"update\")) {\n        bar.appendChild(button(NPDevI18n.t(\"panels.bulk.setFieldOpen\"",
                "if (conceptAllows(concept, \"delete\")) {\n        bar.appendChild(button(NPDevI18n.t(\"panels.bulk.deleteSelected\""}) {
            assertTrue(js.replace("\r\n", "\n").contains(gate), gate);
        }
        assertTrue(js.contains("app.error.identityManaged"), "the refusal has its own sentence in both languages");
    }

    @Test
    void theUiHidesWhatTheRoleCannotOpenAndSaysWhyAListIsEmpty() throws Exception {
        String js = CarvedUiModules.appJsWithModules(out);
        assertTrue(js.contains("/api/me/permissions"));
        assertTrue(js.contains("&& conceptAllows(c, \"list\")"), "navigation drops concepts the role cannot list");
        assertTrue(js.contains("conceptAllows(concept, \"create\")"), "no Create button for a role that cannot create");
        assertTrue(js.contains("{ name: singularLabel(concept) }"), "the form title names the singular label");
        assertFalse(js.contains("\"Create \" + concept.displayName"), "no hand-concatenated English title");
        assertTrue(js.contains("only sees the ones that belong to it"));
        assertTrue(js.contains("function defaultHiddenColumns(concept)"));
    }

    @Test
    void theColumnsToggleIsAlwaysOfferedAndRemembersTheChoice() throws Exception {
        // T1 (UI review 2026-12-08): the column budget hides columns beyond list.defaultColumns on every concept,
        // so the toggle that brings them back must not depend on the model declaring views__<Concept>.
        String js = CarvedUiModules.appJsWithModules(out).replace("\r\n", "\n");
        int gate = js.indexOf("if (savedViewsSupported(concept)) {\n      section.appendChild(buildViewsBar(concept, panel));\n    }");
        assertTrue(gate >= 0, "the views bar alone stays behind the views__<Concept> gate");
        assertTrue(js.contains("select.className = \"views-select\";")
                        && js.contains("select.setAttribute(\"aria-label\", label.textContent);"),
                "the saved-view select is named by its visible \"View:\" text (axe select-name, critical)");
        int toggle = js.indexOf("const columnsToggle = buildColumnsToggle(concept, panel);");
        assertTrue(toggle > gate, "the Columns toggle is built after, and outside, the saved-views gate");
        assertTrue(js.contains("hiddenColumns: storedHiddenColumns(concept) || defaultHiddenColumns(concept)"),
                "a grid opens with the columns this browser chose last, else the budget");
        assertTrue(js.contains("storeHiddenColumns(concept, hidden);"), "a toggle click is remembered");
        assertTrue(js.contains("const COLUMNS_STORAGE_PREFIX = \"npdev.businessUi.columns.\";"));
    }

    @Test
    void listCellsAndTheDetailShowReadableDatesAndOnlyTheListClampsLongText() throws Exception {
        // T4 + C1 (UI review 2026-12-08); T4 extended to the record detail by the owner, 2026-12-09.
        String js = CarvedUiModules.appJsWithModules(out);
        assertTrue(js.contains("function formatDateValue(field, rawValue)"));
        assertTrue(js.contains("(field.type === \"date\" || field.type === \"datetime\") && !forPrint"),
                "the list cell AND the detail view show a localized date; only print keeps the stored one");
        assertFalse(js.contains("(field.type === \"date\" || field.type === \"datetime\") && !includeRawId"),
                "the detail view must not keep the ISO text any more");
        assertTrue(js.contains("rawValue.length > LONG_TEXT_CHARS && !includeRawId && !forPrint"),
                "print and the detail view keep the whole text");
        assertTrue(js.contains("new Date(Number(dateOnly[1]), Number(dateOnly[2]) - 1, Number(dateOnly[3]))"),
                "a date-only value is built from its parts, never parsed as UTC midnight");
    }

    @Test
    void anAccountThatMayOpenNothingIsToldSoAndAnEnumOffersAChoosePrompt() throws Exception {
        // T2 + F3 (UI review 2026-12-08).
        String js = CarvedUiModules.appJsWithModules(out);
        assertTrue(js.contains("platformString(\"app.empty.nothingForYou\""), "zero-access state, from the catalogue");
        assertTrue(js.contains("concepts.length === 0 && !state.isSuperUser && state.permissions"),
                "shown only once the permissions are known, never while they load");
        assertTrue(js.contains("new Option(NPDevI18n.t(\"panels.form.choose\", \"— choose —\"), \"\")"),
                "the empty enum choice says what to do");
    }

    @Test
    void thePlatformSurfacesSitInOneAdministrationGroupShutByDefault() throws Exception {
        // T6 (UI review 2026-12-08).
        String shell;
        try (var walk = Files.walk(out)) {
            shell = Files.readString(walk.filter(p -> p.getFileName().toString().equals("shell.js")).findFirst().orElseThrow());
        }
        assertTrue(shell.contains("addCollapsibleSection(container, \"npdev-administration\","));
        assertTrue(shell.contains("shellString(\"shell.nav.administration\", \"Administration\"), true);"),
                "the Administration group starts collapsed");
        assertTrue(shell.contains("var links = addCollapsibleSection(container, \"native-\" + label, label, !!collapsedByDefault);"),
                "a native group starts open unless the sidebar is long enough to ask for it shut");
        // T6 half 2: only a long sidebar starts its later groups shut (and never the first), and past a dozen links it
        // gets a filter box, so nothing a routine used to see right away is hidden on a short menu.
        assertTrue(shell.contains("nativeItems > SIDEBAR_FOLD_ITEMS && nativeGroups.length > 2 && index > 0"),
                "groups after the first start shut only past the fold threshold");
        assertTrue(shell.contains("var SIDEBAR_FILTER_MIN_LINKS = 12;") && shell.contains("var SIDEBAR_FOLD_ITEMS = 40;"));
        assertTrue(shell.contains("npdev-shell-nav-filter-input") && shell.contains("shellString(\"shell.nav.filterLabel\""),
                "the sidebar filter box, labelled from the catalogue");
        assertFalse(shell.contains("addSectionHeader(container, \"NPDev\");"), "no bare NPDev header any more");
        assertTrue(shell.contains("openIfActive(links);"), "the group holding the current page is shown open");
    }

    @Test
    void aLongFormFoldsItsOptionalFieldsAndAListKeepsItsColumnFiltersShutUntilAsked() throws Exception {
        // T3 + T7 (UI review 2026-12-08): behaviour is proven in a real browser (Playwright on a 54-pack app); this pins
        // the pieces so a template edit cannot drop one silently.
        String js = CarvedUiModules.appJsWithModules(out);
        assertTrue(js.contains("const FORM_MORE_THRESHOLD = 8;"));
        assertTrue(js.contains("platformString(\"app.form.moreFields\", \"More fields ({count})\""),
                "the fold is labelled from the catalogue");
        assertTrue(js.contains("more.className = \"form-more\";"));
        assertTrue(js.contains("const folded = wrapper.closest(\"details.form-more\");"),
                "a refused save on a folded field opens the block (revealFieldTab)");
        // Whitespace-insensitive: the Linux CI build emitted this function with different spacing than Windows.
        assertTrue(java.util.regex.Pattern.compile(
                        "function isOptionalFormField\\(field\\)\\s*\\{\\s*return\\s+!field\\.required\\s*&&\\s*!field\\.requiredWhen\\s*;")
                        .matcher(js).find(),
                "a required-when field is never folded away");
        assertTrue(js.contains("columnFilterRow.hidden = Boolean(ready) || !columnFiltersVisible(panel);"),
                "the column filter row is shut unless asked or a filter is active, and always on a ready list");
        // T3 (passo 0): the button that opens the row and what it promises, one assertion per piece (a failing message names it).
        assertTrue(js.replace("\r\n", "\n").contains("function columnFiltersVisible(panel) {\n    return panel.columnFiltersOpen === true || (panel.columnFiltersOpen !== false && columnFiltersActive(panel));"),
                "the row is open when asked, or by itself while a column filter has a value, until the user shuts it on purpose");
        assertTrue(js.contains("iconButton(platformString(\"app.filter.columnFilters\", \"Filters\"), \"column-filters-toggle\", \"filter\", function () {"),
                "the Filters button itself: an icon button labelled from the catalogue, class column-filters-toggle");
        assertTrue(js.contains("const columnFiltersToggle = buildColumnFiltersToggle(panel, section);")
                        && js.contains("filters.appendChild(columnFiltersToggle);"),
                "the Filters button sits in the filter bar next to Search");
        assertTrue(js.contains("panel.columnFiltersOpen = !columnFiltersVisible(panel);")
                        && js.contains("row.hidden = !panel.columnFiltersOpen;"),
                "a click flips what is shown now (not what was stored) and shows or hides tr.filter-row");
        assertTrue(js.contains("toggle.setAttribute(\"aria-expanded\", columnFiltersVisible(panel) ? \"true\" : \"false\");"),
                "aria-expanded follows the row when the grid is drawn");
        assertTrue(js.contains("toggle.setAttribute(\"aria-expanded\", panel.columnFiltersOpen ? \"true\" : \"false\");"),
                "aria-expanded follows the row when the button is clicked");
        assertTrue(js.contains("const first = panel.columnFiltersOpen ? row.querySelector(\".column-filter-value\") : null;")
                        && js.contains("first.focus();"),
                "opening the row puts the focus in its first value box");
        assertTrue(js.contains("badge.className = \"column-filters-count\";") && js.contains("toggle.appendChild(badge);"),
                "the active-filter counter is a .column-filters-count inside the button");
        assertTrue(js.contains("toggle.title = platformString(\"app.filter.columnFiltersActive\", \"{count} column filters are active\", { count: active });"),
                "the button's title says how many column filters are active");
        assertTrue(js.contains("wrap.dataset.field = field.name;"),
                ".column-filter[data-field] is the hook browser routines use while the row is shut: it stays in the DOM");
        String css = Files.readString(out.resolve("src/main/resources/static/npdev-business-ui/style.css")).replace("\r\n", "\n");
        assertTrue(css.contains(".form-grid--auto {\n  grid-template-columns: repeat(auto-fill, minmax(260px, 1fr));"));
        assertTrue(css.contains(".form-more {") && css.contains(".column-filters-toggle {"));
        assertTrue(css.contains(".records tr.filter-row[hidden] {\n  display: none !important;\n}"),
                "a display rule on the filter row must not reopen it while it is hidden");
        assertTrue(css.contains(".column-filters-count {"), "the counter has its own style");
        assertTrue(css.contains(":where(.concept-panel.as-cards) .records tbody td.cell-long {\n  display: block;"),
                "a long-text cell is a block in card mode so its clamp still ellipsizes");
    }

    @Test
    void theGridPagerOffersARowsPerPageChoiceAndAJumpToAPage() throws Exception {
        // N5 + L8 (UI review 2026-12-08): behaviour is proven in a real browser; this pins the pieces so a template edit
        // cannot drop one silently.
        String js = CarvedUiModules.appJsWithModules(out).replace("\r\n", "\n");
        assertTrue(js.contains("const PAGE_SIZE_CHOICES = [10, 20, 50, 100];"), "the server caps a page at 100");
        assertTrue(js.contains("size: tablePageSize(concept),"), "a grid opens with the size this browser chose, else list.pageSize");
        assertTrue(js.contains("panel.size = view ? Math.min(100, view.pageSize || 100) : tablePageSize(concept);"),
                "going back to the table restores the chosen size, not a hard-coded 20");
        assertTrue(js.contains("pager.appendChild(buildPageSizePicker(concept, panel));")
                && js.contains("pager.appendChild(buildPageJump(concept, panel, totalPages));"), "both controls sit in the pager");
        assertTrue(js.contains("if (activeViewName(concept) === \"table\") {\n      pager.appendChild(buildPageSizePicker"),
                "a board or calendar view keeps its own fixed window, so only the grid offers a size");
        assertTrue(js.contains("panel.page = Math.floor((panel.page * panel.size) / chosen);"),
                "a new size keeps the row the person was looking at");
        assertTrue(js.contains("platformString(\"app.pager.pageSize\", \"Rows per page\")")
                && js.contains("platformString(\"app.pager.ofPages\", \"of {pages}\""), "labelled from the catalogue");
        assertTrue(js.contains("input.dataset.filterKey = \"__pager.jump\";"), "focus survives the rebuild after a load");
        assertTrue(js.contains("rememberPagerFocus(\"__pager.size\", concept);") && js.contains("rememberPagerFocus(\"__pager.jump\", concept);")
                && js.contains("if (pendingPagerFocus) {"), "the skeleton render (no pager) must not cost the control its focus");
        assertTrue(js.contains("panel.page = Math.max(0, panel.page - 1);") && js.contains("iconButton(platformString(\"app.pager.next\""),
                "Previous/Next are unchanged");
        String css = Files.readString(out.resolve("src/main/resources/static/npdev-business-ui/style.css")).replace("\r\n", "\n");
        assertTrue(css.contains(".pager-size-select,\n.pager-jump-input {") && css.contains(".pager-jump-input {\n  width: 4.5em;"));
    }
}
