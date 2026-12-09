package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Beta 2026-12-08: the friendly browser error pages {@code static/error/404.html}, {@code 4xx.html} and
 * {@code 5xx.html} (Spring Boot serves them instead of the Whitelabel Error Page). Pins: the three files and their
 * variant, the app name substituted (and escaped), no placeholder left behind, the English and Portuguese texts
 * embedded, and the app's own default language written into the page -- never the browser's.
 */
class ErrorPagesEmitterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ERROR_DIR = "src/main/resources/static/error/";

    private static final List<String> PAGES = List.of("404.html", "4xx.html", "5xx.html");
    private static final List<String> VARIANTS = List.of("notFound", "client", "server");
    private static final List<String> IDS = List.of(
            "pages.error.notFoundTitle", "pages.error.notFoundBody",
            "pages.error.clientTitle", "pages.error.clientBody",
            "pages.error.serverTitle", "pages.error.serverBody",
            "pages.error.backToApp");

    private static final Pattern TEXTS = Pattern.compile("var texts = (\\{.*\\});");

    @Test
    void emitsTheThreePagesEachWithItsVariantAndTheAppName(@TempDir Path tempDir) throws Exception {
        Path out = emit(tempDir, "Orders App", null);
        for (int i = 0; i < PAGES.size(); i++) {
            String html = page(out, PAGES.get(i));
            assertTrue(html.contains("data-variant=\"" + VARIANTS.get(i) + "\""), PAGES.get(i) + " carries its variant");
            assertTrue(html.contains("<title>Orders App</title>"), PAGES.get(i) + " title is the app name");
            assertTrue(html.contains("id=\"appName\">Orders App</div>"), PAGES.get(i) + " names the app on the card");
            assertTrue(html.contains("href=\"/\""), PAGES.get(i) + " links back to the app root");
        }
        try (var written = Files.list(out.resolve(ERROR_DIR))) {
            assertEquals(3, written.count(), "exactly the three pages are written");
        }
    }

    @Test
    void leavesNoPlaceholderBehind(@TempDir Path tempDir) throws Exception {
        Path out = emit(tempDir, "Orders App", "pt-BR");
        for (String file : PAGES) {
            String html = page(out, file);
            for (String token : List.of("@variant@", "@appName@", "/*@error-texts*/", "/*@error-default*/", "/*@end*/")) {
                assertFalse(html.contains(token), file + " still contains " + token);
            }
        }
    }

    @Test
    void carriesEnglishAndPortugueseTextsForEveryErrorId(@TempDir Path tempDir) throws Exception {
        Path out = emit(tempDir, "Orders App", null);
        for (String file : PAGES) {
            String html = page(out, file);
            JsonNode texts = embeddedTexts(html);
            for (String language : List.of("en", "pt")) {
                for (String id : IDS) {
                    assertTrue(texts.path(language).path(id).asText().length() > 0, file + " lacks " + language + " " + id);
                }
                // Only this page's own ids are shipped, not the whole catalogue.
                texts.path(language).fieldNames().forEachRemaining(id ->
                        assertTrue(id.startsWith(ErrorPagesEmitter.ID_PREFIX), file + " ships a foreign id " + id));
            }
            // The markup carries the English text, so a language without an entry keeps it.
            assertTrue(html.contains(texts.path("en").path("pages.error.notFoundTitle").asText()));
            assertTrue(html.contains("data-i18n=\"pages.error.backToApp\""));
            // Portuguese keeps its accents (UTF-8 end to end).
            assertEquals("Página não encontrada", texts.path("pt").path("pages.error.notFoundTitle").asText());
            assertEquals("Voltar ao aplicativo", texts.path("pt").path("pages.error.backToApp").asText());
            assertTrue(texts.path("pt").path("pages.error.clientTitle").asText().contains("Não foi possível"));
        }
    }

    @Test
    void writesTheAppsDefaultLanguageAndNeverConsultsTheBrowsersOne(@TempDir Path tempDir) throws Exception {
        assertTrue(page(emit(tempDir.resolve("none"), "Orders App", null), "404.html").contains("var appLanguage = \"en\";"),
                "no declared locale: English");
        assertTrue(page(emit(tempDir.resolve("pt"), "Orders App", "pt-BR"), "404.html").contains("var appLanguage = \"pt\";"),
                "a pt-BR app: pt");
        assertTrue(page(emit(tempDir.resolve("unknown"), "Orders App", "fr-FR"), "404.html").contains("var appLanguage = \"en\";"),
                "a locale the platform does not ship: English");
        String html = page(emit(tempDir.resolve("order"), "Orders App", "pt-BR"), "5xx.html");
        assertTrue(html.contains("localStorage.getItem(\"npdev.ui.locale\")"), "the visitor's stored choice comes first");
        assertTrue(html.indexOf("localStorage.getItem") < html.indexOf("candidates.push(appLanguage)"),
                "then the app's default language");
        assertFalse(html.contains("navigator.language"), "the browser's language is not consulted");
    }

    @Test
    void aSpecialCharacterAppNameCannotBreakThePage(@TempDir Path tempDir) throws Exception {
        String name = "Tom & \"Jerry\" <b>$1 */ </script>";
        String escaped = "Tom &amp; &quot;Jerry&quot; &lt;b&gt;$1 */ &lt;/script&gt;";
        Path out = emit(tempDir, name, null);
        for (String file : PAGES) {
            String html = page(out, file);
            assertTrue(html.contains("<title>" + escaped + "</title>"), file + " title is escaped, `$1` is literal");
            assertTrue(html.contains("id=\"appName\">" + escaped + "</div>"), file + " card line is escaped");
            assertFalse(html.contains("<b>"), file + " has no injected markup");
            assertEquals(1, count(html, "</script>"), file + " only the template's own script end tag");
            assertTrue(html.trim().endsWith("</html>"), file + " is a whole document");
            embeddedTexts(html); // still parses
        }
    }

    @Test
    void aMissingModelFallsBackToTheDefaultAppNameAndEnglish(@TempDir Path tempDir) throws Exception {
        Path out = Files.createDirectories(tempDir.resolve("out"));
        new ErrorPagesEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(null);
        for (String file : PAGES) {
            String html = page(out, file);
            assertTrue(html.contains("<title>NPDev Generated App</title>"));
            assertTrue(html.contains("var appLanguage = \"en\";"));
        }
    }

    @Test
    void twoRunsProduceTheSameBytes(@TempDir Path tempDir) throws Exception {
        Path first = emit(tempDir.resolve("a"), "Orders App", "pt-BR");
        Path second = emit(tempDir.resolve("b"), "Orders App", "pt-BR");
        for (String file : PAGES) {
            assertEquals(page(first, file), page(second, file), file + " is deterministic");
        }
    }

    // ---------------------------------------------------------------- helpers

    private static Path emit(Path dir, String namespace, String locale) throws Exception {
        Files.createDirectories(dir);
        ObjectNode root = MAPPER.createObjectNode();
        root.put("namespace", namespace);
        root.put("dslVersion", "3.0.0");
        root.put("version", "1.0");
        if (locale != null) {
            // The app's default language is declared on the admin experience (the root backOffice key is deprecated).
            ObjectNode experience = root.putArray("experiences").addObject().put("name", "admin");
            experience.putObject("admin").put("locale", locale);
        }
        ArrayNode fields = root.putArray("concepts").addObject().put("name", "Note").putArray("fields");
        fields.addObject().put("name", "id").put("type", "uuid").put("id", true).put("required", true);
        Path modelPath = dir.resolve("model.json");
        Files.writeString(modelPath, MAPPER.writeValueAsString(root));
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));

        Path out = Files.createDirectories(dir.resolve("out"));
        new ErrorPagesEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(model);
        return out;
    }

    private static String page(Path out, String file) throws Exception {
        return Files.readString(out.resolve(ERROR_DIR + file));
    }

    private static JsonNode embeddedTexts(String html) throws Exception {
        Matcher matcher = TEXTS.matcher(html);
        assertTrue(matcher.find(), "the page embeds its texts table");
        return MAPPER.readTree(matcher.group(1));
    }

    private static int count(String haystack, String needle) {
        int count = 0;
        for (int at = haystack.indexOf(needle); at >= 0; at = haystack.indexOf(needle, at + needle.length())) {
            count++;
        }
        return count;
    }
}
