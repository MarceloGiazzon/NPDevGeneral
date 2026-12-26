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
 * UI review 2026-12-08, T5 and T9.
 *
 * <p>T5: a list opens in a natural order (newest first, else the name A-Z) instead of by its random UUID, an explicit
 * {@code ui.defaultSort} always wins, and a generated UUID key is the first column to leave the opening set (the Columns
 * toggle keeps it one click away). T9: the one-record detail leads with the record's name and Edit / Delete.
 */
public class BusinessUiEmitterNaturalSortAndDetailTest {

    private static Path out;
    private static JsonNode manifest;

    @BeforeAll
    static void emit() throws Exception {
        Path modelPath = Files.createTempFile("npdev-natural-sort-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "naturalsort.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    {
                      "name": "Invoice",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "number", "type": "string" },
                        { "name": "dueDate", "type": "date" },
                        { "name": "createdAt", "type": "datetime" }
                      ]
                    },
                    {
                      "name": "Ticket",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "title", "type": "string" },
                        { "name": "openedOn", "type": "date" },
                        { "name": "lastUpdatedAt", "type": "datetime" }
                      ]
                    },
                    {
                      "name": "Appointment",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "title", "type": "string" },
                        { "name": "scheduledOn", "type": "date" },
                        { "name": "bookedOn", "type": "date" }
                      ]
                    },
                    {
                      "name": "Person",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "age", "type": "int" },
                        { "name": "name", "type": "string" },
                        { "name": "email", "type": "string" }
                      ]
                    },
                    {
                      "name": "Counter",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "total", "type": "int" }
                      ]
                    },
                    {
                      "name": "Booking",
                      "ui": { "defaultSort": "-scheduledOn" },
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "name", "type": "string" },
                        { "name": "scheduledOn", "type": "date" },
                        { "name": "createdAt", "type": "datetime" }
                      ]
                    },
                    {
                      "name": "Roster",
                      "ui": { "defaultSort": "name desc" },
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "name", "type": "string" },
                        { "name": "createdAt", "type": "datetime" }
                      ]
                    },
                    {
                      "name": "Registry",
                      "ui": { "defaultSort": "noSuchField" },
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "name", "type": "string" },
                        { "name": "createdAt", "type": "datetime" }
                      ]
                    },
                    {
                      "name": "Sku",
                      "fields": [
                        { "name": "code", "type": "string", "id": true, "required": true },
                        { "name": "name", "type": "string" }
                      ]
                    },
                    {
                      "name": "Wide",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "a", "type": "string" },
                        { "name": "b", "type": "string" },
                        { "name": "c", "type": "string" },
                        { "name": "d", "type": "string" },
                        { "name": "e", "type": "string" },
                        { "name": "f", "type": "string" },
                        { "name": "g", "type": "string" },
                        { "name": "h", "type": "string" }
                      ]
                    }
                  ]
                }
                """);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        out = Files.createTempDirectory("npdev-natural-sort-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        manifest = new ObjectMapper().readTree(Files.readString(
                out.resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json")));
    }

    private static JsonNode list(String concept) {
        for (JsonNode node : manifest.get("concepts")) {
            if (concept.equals(node.get("conceptName").asText())) {
                return node.get("list");
            }
        }
        throw new AssertionError("no concept " + concept);
    }

    private static void assertSort(String concept, String field, String direction) {
        JsonNode sort = list(concept).get("defaultSort");
        assertEquals(field, sort.get("field").asText(), concept + " sort field");
        assertEquals(direction, sort.get("direction").asText(), concept + " sort direction");
    }

    @Test
    void aListWithADateOpensNewestFirstPreferringACreatedFieldThenAnUpdatedOneThenAnyDate() {
        assertSort("Invoice", "createdAt", "desc");
        assertSort("Ticket", "lastUpdatedAt", "desc");
        assertSort("Appointment", "scheduledOn", "desc");
    }

    @Test
    void aListWithNoDateOpensOnItsNameAscending() {
        assertSort("Person", "name", "asc");
        assertSort("Sku", "name", "asc");
    }

    @Test
    void aListWithNothingNaturalToSortByFallsBackToTheIdAsALastResort() {
        assertSort("Counter", "id", "asc");
    }

    @Test
    void anExplicitDefaultSortAlwaysWinsInEitherSpelling() {
        assertSort("Booking", "scheduledOn", "desc");
        assertSort("Roster", "name", "desc");
    }

    @Test
    void anExplicitDefaultSortNamingNoFieldFallsBackToTheNaturalOrder() {
        assertSort("Registry", "createdAt", "desc");
    }

    @Test
    void aGeneratedUuidIdLeavesTheOpeningColumnsButStaysAvailableToTheColumnsToggle() {
        JsonNode invoice = list("Invoice");
        assertEquals(4, invoice.get("columns").size(), "nothing is removed from the model's columns");
        assertEquals("id", invoice.get("columns").get(0).asText());
        assertEquals(3, invoice.get("defaultColumns").size());
        for (JsonNode column : invoice.get("defaultColumns")) {
            assertFalse("id".equals(column.asText()), "the UUID is not in the opening set");
        }
    }

    @Test
    void theColumnBudgetIsSpentOnRealFieldsNotOnTheUuid() {
        JsonNode wide = list("Wide");
        assertEquals(9, wide.get("columns").size());
        assertEquals(BusinessUiEmitter.DEFAULT_COLUMN_BUDGET, wide.get("defaultColumns").size());
        assertEquals("a", wide.get("defaultColumns").get(0).asText());
        assertEquals("g", wide.get("defaultColumns").get(6).asText());
    }

    @Test
    void aNaturalKeyIdIsAColumnTheReaderUsesSoItStaysInTheOpeningSet() {
        JsonNode sku = list("Sku");
        assertEquals("code", sku.get("columns").get(0).asText());
        assertFalse(sku.has("defaultColumns"), "a small concept with a natural key trims nothing");
    }

    @Test
    void aDefaultColumnsKeyNeverLeavesTheListWithNoColumnAtAll() {
        for (JsonNode node : manifest.get("concepts")) {
            JsonNode defaults = node.get("list").get("defaultColumns");
            if (defaults != null) {
                assertTrue(defaults.size() > 0, node.get("conceptName").asText() + " opens with at least one column");
            }
        }
    }

    @Test
    void theDetailViewLeadsWithTheRecordNameAndTheGridsOwnEditAndDeleteChecks() throws Exception {
        String js = CarvedUiModules.appJsWithModules(out).replace("\r\n", "\n");
        assertTrue(js.contains("openModal(concept.displayName, buildDetailsContent(concept, record, { header: true }));"),
                "only the one-record view asks for the header");
        assertTrue(js.contains("function buildDetailsHeader(concept, record)"));
        assertTrue(js.contains("if (conceptAllows(concept, \"update\") && rowMayBeUpdated(concept, record)) {\n      actions.appendChild(iconButton(platformString(\"app.row.edit\", \"Edit\")"),
                "Edit is offered only where the role may update this row");
        assertTrue(js.contains("conceptAllows(concept, \"delete\") && !(hints && hints[recordId] === false)"),
                "Delete follows the role and the server's per-row delete hint, like the grid's row button");
        assertTrue(js.contains("deleteRecord(concept, record).then(function (deleted) {"),
                "the dialog closes after a Delete that really happened");
        assertTrue(js.contains("return deleted;"), "deleteRecord reports whether the record is gone");
        assertTrue(js.contains("title.textContent = shown === recordId ? humanize("),
                "a record with no name-like field is titled by what it is, not by its UUID");
        assertTrue(js.contains("function buildDetailsContent(concept, record, options)"));
        assertTrue(js.contains("content.classList.add(\"details-record\");"));
        assertTrue(js.contains("row.classList.add(\"detail-row-id\");"), "the id row is flagged so it can be demoted");
        // "Open selected" stacks records under their own headings with the plain rows: no header, no actions.
        assertTrue(js.contains("section.appendChild(buildDetailsContent(concept, record));"));
    }

    @Test
    void theDetailStylesGiveTwoColumnsFromNineHundredPixelsAndAMutedSmallId() throws Exception {
        String css = Files.readString(out.resolve("src/main/resources/static/npdev-business-ui/style.css")).replace("\r\n", "\n");
        assertTrue(css.contains(".details > .details-header {"));
        assertTrue(css.contains("@media (min-width: 900px) {\n  .modal:has(.details-record) {"));
        assertTrue(css.contains("grid-template-columns: repeat(2, minmax(0, 1fr));"));
        assertTrue(css.contains(".details-record > .detail-row.detail-row-id {"));
        assertTrue(css.contains("var(--np-text-muted)"));
    }

    @Test
    void theDetailOpensOnCloseAndTheIdRowReadsAsOneLine() throws Exception {
        String js = CarvedUiModules.appJsWithModules(out).replace("\r\n", "\n");
        assertTrue(js.contains("const close = el.modalRoot.querySelector(\".modal-close\");\n    if (close) { close.focus(); }"),
                "a read-only detail opens on Close, never on Edit");
        String css = Files.readString(out.resolve("src/main/resources/static/npdev-business-ui/style.css")).replace("\r\n", "\n");
        int at = css.indexOf(".details-record > .detail-row.detail-row-id {");
        assertTrue(at > 0);
        String rule = css.substring(at, css.indexOf("}", at));
        assertTrue(rule.contains("grid-template-columns: auto minmax(0, 1fr);"),
                "the id row is label + value on one line, not the 32% column: " + rule);
    }
}
