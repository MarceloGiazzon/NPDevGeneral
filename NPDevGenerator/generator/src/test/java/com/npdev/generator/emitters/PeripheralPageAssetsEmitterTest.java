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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LOTE 3: the shared assets of the peripheral pages. Pins: the four files exist; np-page.css carries exactly the shell's
 * token block (one token source, no drift) and no leftover slot; LF only; np-page.js never calls the server; the
 * catalogue script holds only the peripheral prefixes (pages.chrome.backToApp in English and Portuguese, nothing of the
 * business UI); two runs write identical bytes.
 */
class PeripheralPageAssetsEmitterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String STATIC = "src/main/resources/static/";
    private static final List<String> FILES = List.of("np-page.css", "np-page.js", "npdev-i18n.js", "np-page-i18n.js");

    @Test
    void writesTheFourAssets(@TempDir Path dir) throws Exception {
        Path out = emit(dir.resolve("a"));
        for (String file : FILES) {
            assertTrue(Files.isRegularFile(out.resolve(STATIC + file)), file + " is written");
        }
    }

    @Test
    void theStylesheetCarriesTheShellTokenBlockVerbatim(@TempDir Path dir) throws Exception {
        String css = read(emit(dir.resolve("a")), "np-page.css");
        String shell = new TemplateEngine("npdev-templates/").raw("shell.css.mustache").replace("\r\n", "\n");
        String block = PeripheralPageAssetsEmitter.tokenBlock(shell);
        assertTrue(block.contains(":root {") && block.contains(":root[data-np-theme=\"dark\"]")
                && block.contains("prefers-color-scheme: dark") && block.contains("data-np-density=\"compact\""),
                "the block spans light, dark, the OS-dark media query and the compact density");
        assertTrue(css.contains(block), "np-page.css holds the shell's token block verbatim");
        assertFalse(css.contains("/*@np-tokens*/"), "the slot is filled");
        assertFalse(css.contains("{{"), "no Mustache tag");
        assertFalse(css.contains("\r"), "LF only, so Windows and CI write the same bytes");
    }

    @Test
    void thePageScriptNeverCallsTheServer(@TempDir Path dir) throws Exception {
        String js = read(emit(dir.resolve("a")), "np-page.js");
        assertFalse(js.contains("fetch(") || js.contains("XMLHttpRequest") || js.contains("/api/"), "np-page.js stays offline");
        assertTrue(js.contains("a[data-np-back]") && js.contains("labelCells"), "back link and stacked-table helper are there");
    }

    @Test
    void theCatalogueScriptHoldsOnlyThePeripheralIds(@TempDir Path dir) throws Exception {
        String script = read(emit(dir.resolve("a")), "np-page-i18n.js");
        int open = script.indexOf("use(") + 4;
        JsonNode payload = MAPPER.readTree(script.substring(open, script.lastIndexOf(");")));
        assertEquals("Back to app", payload.path("stringsByLocale").path("en").path("pages.chrome.backToApp").asText());
        assertEquals("Voltar ao app", payload.path("stringsByLocale").path("pt").path("pages.chrome.backToApp").asText());
        for (JsonNode texts : List.of(payload.path("strings"), payload.path("stringsByLocale").path("en"),
                payload.path("stringsByLocale").path("pt"))) {
            texts.fieldNames().forEachRemaining(id -> assertTrue(
                    List.of(PeripheralPageAssetsEmitter.PAGE_PREFIXES).stream().anyMatch(id::startsWith),
                    id + " is not a peripheral-page id"));
        }
        assertFalse(script.contains("</"), "nothing can close a script element");
    }

    @Test
    void twoRunsWriteIdenticalBytes(@TempDir Path dir) throws Exception {
        Path first = emit(dir.resolve("a"));
        Path second = emit(dir.resolve("b"));
        for (String file : FILES) {
            assertEquals(read(first, file), read(second, file), file + " is deterministic");
        }
    }

    private static String read(Path out, String file) throws Exception {
        return Files.readString(out.resolve(STATIC + file));
    }

    private static Path emit(Path dir) throws Exception {
        Files.createDirectories(dir);
        ObjectNode root = MAPPER.createObjectNode();
        root.put("namespace", "Orders App");
        root.put("dslVersion", "3.0.0");
        root.put("version", "1.0");
        ArrayNode fields = root.putArray("concepts").addObject().put("name", "Note").putArray("fields");
        fields.addObject().put("name", "id").put("type", "uuid").put("id", true).put("required", true);
        Path modelPath = dir.resolve("model.json");
        Files.writeString(modelPath, MAPPER.writeValueAsString(root));
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        Path out = Files.createDirectories(dir.resolve("out"));
        new PeripheralPageAssetsEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(model);
        return out;
    }
}
