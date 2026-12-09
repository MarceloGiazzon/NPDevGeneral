package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The info page lists {@code /login.html} only for an app that really ships it (jwt auth AND the business UI, see
 * {@link LoginPageEmitter}); an api-key app has no such page, and listing it sent the reader to a 404.
 */
class InfoPageEmitterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String INFO_JSON = "src/main/resources/static/info.json";
    private static final String INFO_HTML = "src/main/resources/static/info.html";

    private static final String MODEL = """
            {
              "namespace": "info.demo", "dslVersion": "3.0.0", "version": "1.0",
              "concepts": [
                { "name": "Widget", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] }
              ]
            }
            """;

    @Test
    void theLoginLinkIsListedWhenTheLoginPageIsEmitted(@TempDir Path tempDir) throws Exception {
        Path out = emit(tempDir, true);
        JsonNode login = record(MAPPER.readTree(Files.readString(out.resolve(INFO_JSON))), "Login");
        assertEquals("/login.html", login.path("path").asText());
        assertTrue(login.path("openable").asBoolean());
        assertTrue(Files.readString(out.resolve(INFO_HTML)).contains("/login.html"),
                "the page embeds the same records as info.json");
    }

    @Test
    void theLoginLinkIsNotShownWhenTheLoginPageIsNotEmitted(@TempDir Path tempDir) throws Exception {
        Path out = emit(tempDir, false);
        String json = Files.readString(out.resolve(INFO_JSON));
        assertTrue(record(MAPPER.readTree(json), "Login").isMissingNode(), "no Login row for an app without login.html");
        assertFalse(json.contains("/login.html"));
        assertFalse(Files.readString(out.resolve(INFO_HTML)).contains("/login.html"));
        // The rest of the URL list is untouched.
        JsonNode info = MAPPER.readTree(json);
        assertEquals("/", record(info, "Home").path("path").asText());
        assertEquals("/info.html", record(info, "Info page (this page)").path("path").asText());
        assertTrue(record(info, "CRUD Widget").path("path").asText().startsWith("/api/"));
    }

    @Test
    void buildInfoDropsOnlyTheLoginRowWhenTheFlagIsOff() throws Exception {
        CompiledModel model = compile(Files.createTempDirectory("npdev-info-model-"));
        JsonNode with = MAPPER.valueToTree(InfoPageEmitter.buildInfo(model, null, true));
        JsonNode without = MAPPER.valueToTree(InfoPageEmitter.buildInfo(model, null, false));
        assertEquals(with.path("records").size() - 1, without.path("records").size());
        assertFalse(record(with, "Login").isMissingNode());
        assertTrue(record(without, "Login").isMissingNode());
    }

    @Test
    void everyRowCarriesItsCatalogueIdsWhileItsEnglishStaysStable(@TempDir Path tempDir) throws Exception {
        JsonNode info = MAPPER.readTree(Files.readString(emit(tempDir, true).resolve(INFO_JSON)));
        for (JsonNode row : info.path("records")) {
            assertTrue(row.path("labelId").asText().startsWith("info.row."), row.path("property") + " has a labelId");
            assertTrue(row.path("sectionId").asText().startsWith("info.section."), row.path("property") + " has a sectionId");
        }
        JsonNode crud = record(info, "CRUD Widget");
        assertEquals("Concepts", crud.path("section").asText(), "section stays the stable English the CLI reads");
        assertEquals("info.row.crudConcept", crud.path("labelId").asText());
        assertEquals("Widget", crud.path("labelVars").path("name").asText());
    }

    @Test
    void thePageIsSelfContainedForFileUseAndTranslated(@TempDir Path tempDir) throws Exception {
        String html = Files.readString(emit(tempDir, false).resolve(INFO_HTML));
        // file:// (starter.html): the stylesheet, the catalogue runtime and np-page.js are inline, never fetched
        assertFalse(html.contains("href=\"/np-page.css\"") || html.contains("src=\"/npdev-i18n.js\"")
                || html.contains("src=\"/np-page.js\""), "no absolute asset link that file:// cannot resolve");
        assertTrue(html.contains("--np-bg"), "the shell tokens are inline");
        assertTrue(html.contains("window.NPDevI18n = {"), "the catalogue runtime is inline");
        assertTrue(html.contains("window.NPPage = {"), "np-page.js is inline");
        assertTrue(html.contains("\"pages.chrome.backToApp\":\"Voltar ao app\""), "the inline catalogue carries Portuguese");
        assertTrue(html.contains("\"info.row.home\":\"In"), "the inline catalogue carries the page's own ids");
        assertFalse(html.contains("\"app.") || html.contains("\"shell."), "only the page's own ids, not the whole catalogue");
        assertTrue(html.contains("<a class=\"npp-back\" data-np-back href=\"/\""), "back to the app root");
        assertTrue(html.contains("<body class=\"npp\">"));
        assertFalse(html.contains("{{"), "no Mustache tag left behind");
        // the ops wrapper injects #npdev-local just before </body>: rendering must wait for the whole document
        assertTrue(html.contains("addEventListener('DOMContentLoaded', render)"));
        assertEquals(html.indexOf("</body>"), html.lastIndexOf("</body>"),
                "exactly one closing body tag: New-AppInfoPage.ps1 injects the overlay before it");
        int bare = html.indexOf("<script>");
        assertTrue(bare > html.indexOf("id=\"npdev-info\""), "the page's own script is the first bare one, after the data");
    }

    // ---------------------------------------------------------------- helpers

    private static JsonNode record(JsonNode info, String property) {
        for (JsonNode row : info.path("records")) {
            if (property.equals(row.path("property").asText())) {
                return row;
            }
        }
        return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }

    private static CompiledModel compile(Path dir) throws Exception {
        Path modelPath = dir.resolve("model.json");
        Files.writeString(modelPath, MODEL);
        return new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
    }

    private static Path emit(Path tempDir, boolean loginPageEmitted) throws Exception {
        CompiledModel model = compile(tempDir);
        Path out = Files.createTempDirectory("npdev-info-page-out-");
        new InfoPageEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(model, null, loginPageEmitted);
        return out;
    }
}
