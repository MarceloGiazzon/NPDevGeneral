package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.parser.ModelSourceResolver;
import com.npdev.dsl.v1.parser.ResolvedModelSource;
import com.npdev.dsl.v1.validation.SemanticValidator;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What ModelMapEmitter writes for a real (compiled) model: the page and its scripts as the exact classpath bytes, the
 * vendored ELK matching its pinned sha256, a modelmap-only ASCII catalogue, the graph on the classpath (never under static/),
 * the views shipped next to model.json, a loud failure for a broken shipped view, and byte-identical regeneration.
 */
class ModelMapEmitterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String RES = "src/main/resources/";

    @TempDir
    Path temp;

    private Path writeModel(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path path = dir.resolve("model.json");
        Files.writeString(path, """
                {
                  "namespace": "mm.emitter.test",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    { "name": "Customer", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "name", "type": "string", "required": true } ] },
                    { "name": "Order", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "customer", "type": "reference", "required": true, "reference": { "target": "Customer" } } ] }
                  ]
                }
                """);
        return path;
    }

    private CompiledModel compile(Path modelPath) throws Exception {
        ResolvedModelSource resolved = new ModelSourceResolver().resolve(modelPath);
        ModelAst ast = new JsonModelParser().parse(resolved);
        List<String> errors = new SemanticValidator().validate(ast);
        assertTrue(errors.isEmpty(), "Expected the model to validate, got: " + errors);
        return new ModelCompiler().compile(ast);
    }

    private Path emit(Path modelPath, String outName) throws Exception {
        Path out = temp.resolve(outName);
        new ModelMapEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(compile(modelPath), modelPath);
        return out;
    }

    private static byte[] classpath(String path) throws Exception {
        try (InputStream in = ModelMapEmitterTest.class.getClassLoader().getResourceAsStream(path)) {
            assertTrue(in != null, path + " must be on the generator classpath");
            return in.readAllBytes();
        }
    }

    @Test
    void writesThePageItsScriptsAndTheGraph() throws Exception {
        Path out = emit(writeModel(temp.resolve("def")), "gen");
        assertArrayEquals(classpath("npdev-templates/model-map/model-map.html"), Files.readAllBytes(out.resolve(RES + "static/model-map.html")));
        String page = Files.readString(out.resolve(RES + "static/model-map.html"), StandardCharsets.UTF_8);
        for (String script : ModelMapEmitter.PAGE_SCRIPTS) {
            assertArrayEquals(classpath("npdev-templates/model-map/" + script), Files.readAllBytes(out.resolve(RES + "static/npdev-model-map/" + script)), script);
            assertTrue(page.contains("<script src=\"/npdev-model-map/" + script + "\"></script>"), "the page loads " + script);
        }
        assertTrue(Files.readString(out.resolve(RES + "static/npdev-model-map/npdev-i18n.js")).contains("window.NPDevI18n"));
        assertArrayEquals(classpath("npdev-templates/model-map/" + ModelMapEmitter.PACKED_LOADER),
                Files.readAllBytes(out.resolve(RES + "static/npdev-model-map/" + ModelMapEmitter.PACKED_LOADER)), "the packed-page loader is shipped");
        assertFalse(page.contains(ModelMapEmitter.PACKED_LOADER), "the app's own page never loads the packed-page loader");

        byte[] elk = Files.readAllBytes(out.resolve(RES + "static/npdev-model-map/elk.bundled.js"));
        String pinned = MAPPER.readTree(classpath("npdev-vendor/elkjs/VERSION.json")).get("fileSha256").asText();
        assertEquals(pinned, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(elk)), "ELK copied byte for byte");

        String strings = Files.readString(out.resolve(RES + "static/npdev-model-map/strings.js"), StandardCharsets.UTF_8);
        assertTrue(strings.startsWith("NPDevI18n.use(") && strings.endsWith(");\n"), strings.substring(0, 40));
        assertTrue(strings.chars().allMatch(c -> c < 0x80), "strings.js is ASCII only");
        JsonNode catalogue = MAPPER.readTree(strings.substring("NPDevI18n.use(".length(), strings.length() - ");\n".length()));
        assertEquals("Mapa do modelo", catalogue.path("stringsByLocale").path("pt").path("modelmap.page.title").asText());
        catalogue.path("stringsByLocale").forEach(language -> language.fieldNames()
                .forEachRemaining(id -> assertTrue(id.startsWith("modelmap."), "only modelmap ids, found " + id)));

        JsonNode graph = MAPPER.readTree(out.resolve(RES + "npdev/model-graph.json").toFile());
        assertEquals("npdev-model-graph.v1", graph.get("schema").asText());
        assertEquals(2, graph.get("concepts").size());
        String ref = null; // look the field up by name: the compiler may add or reorder fields
        for (JsonNode concept : graph.get("concepts")) {
            for (JsonNode field : concept.get("fields")) {
                if ("Order".equals(concept.get("name").asText()) && "customer".equals(field.get("name").asText())) {
                    ref = field.get("ref").asText();
                }
            }
        }
        assertEquals("Customer", ref);
        // the Tables view: every concept names its table, every field its column, and a reference points at the table of its target
        java.util.Map<String, String> tableOf = new java.util.HashMap<>();
        for (JsonNode concept : graph.get("concepts")) {
            assertTrue(concept.get("table").asText().length() > 0, "table of " + concept.get("name"));
            tableOf.put(concept.get("name").asText(), concept.get("table").asText());
        }
        for (JsonNode concept : graph.get("concepts")) {
            for (JsonNode field : concept.get("fields")) {
                assertTrue(field.get("column").asText().length() > 0, "column of " + field.get("name"));
                String target = field.get("ref").isNull() ? null : field.get("ref").asText();
                assertEquals(target == null ? null : tableOf.get(target), field.get("refTable").isNull() ? null : field.get("refTable").asText(),
                        "refTable of " + concept.get("name") + "." + field.get("name"));
            }
        }
        assertFalse(Files.exists(out.resolve(RES + "static/model-graph.json")), "the graph is never a public static file");
        assertFalse(Files.exists(out.resolve(RES + "npdev/model-map")), "no shipped views without a definition model-map folder");
    }

    @Test
    void copiesTheViewsShippedWithTheDefinition() throws Exception {
        Path def = temp.resolve("def-views");
        Path model = writeModel(def);
        Files.createDirectories(def.resolve("model-map"));
        String view = "{\"schema\":\"npdev-diagram-view.v1\",\"name\":\"Orders first\",\"modelDigest\":\"abc\",\"concepts\":[],"
                + "\"positions\":{},\"hidden\":[],\"filter\":{\"q\":\"\",\"mode\":\"dim\",\"neighbours\":false},\"viewport\":{\"s\":1,\"tx\":0,\"ty\":0}}";
        Files.writeString(def.resolve("model-map/orders.view.json"), view);
        Files.writeString(def.resolve("model-map/notes.txt"), "ignored: not a .view.json");
        Path out = emit(model, "gen-views");
        assertEquals(view, Files.readString(out.resolve(RES + "npdev/model-map/views/orders.view.json")));
        JsonNode index = MAPPER.readTree(out.resolve(RES + "npdev/model-map/views/index.json").toFile());
        assertEquals("orders", index.at("/views/0/id").asText());
        assertEquals("Orders first", index.at("/views/0/name").asText());
        assertEquals(1, index.get("views").size());
    }

    @Test
    void aBrokenShippedViewFailsTheGenerationByName() throws Exception {
        Path def = temp.resolve("def-broken");
        Path model = writeModel(def);
        Files.createDirectories(def.resolve("model-map"));
        Files.writeString(def.resolve("model-map/broken.view.json"), "{\"hello\":1}");
        IllegalStateException notAView = assertThrows(IllegalStateException.class, () -> emit(model, "gen-broken"));
        assertTrue(notAView.getMessage().contains("broken.view.json"), notAView.getMessage());
        Files.delete(def.resolve("model-map/broken.view.json"));
        Files.writeString(def.resolve("model-map/Bad Name.view.json"), "{\"schema\":\"npdev-diagram-view.v1\"}");
        IllegalStateException badName = assertThrows(IllegalStateException.class, () -> emit(model, "gen-bad-name"));
        assertTrue(badName.getMessage().contains("Bad Name.view.json"), badName.getMessage());
    }

    @Test
    void twoGenerationsAreByteIdentical() throws Exception {
        Path model = writeModel(temp.resolve("def-twice"));
        Path a = emit(model, "gen-a");
        Path b = emit(model, "gen-b");
        List<String> files = new java.util.ArrayList<>(List.of("static/model-map.html", "static/npdev-model-map/elk.bundled.js",
                "static/npdev-model-map/npdev-i18n.js", "static/npdev-model-map/strings.js", "static/npdev-model-map/packed-loader.js",
                "static/npdev-model-map/elk.bundled.LICENSE.md",
                "npdev/model-graph.json"));
        ModelMapEmitter.PAGE_SCRIPTS.forEach(script -> files.add("static/npdev-model-map/" + script));
        for (String rel : files) {
            assertArrayEquals(Files.readAllBytes(a.resolve(RES + rel)), Files.readAllBytes(b.resolve(RES + rel)), rel);
        }
    }

    @Test
    void theShellListsTheModelMapForExactlyTheRolesItsApiAdmits() {
        String shell = new TemplateEngine("npdev-templates/").render("shell.js.mustache", java.util.Map.of(
                "shellVersion", "t", "uiContractCompatMin", "1", "uiContractCompatMax", "2"));
        // T6 (UI review 2026-12-08): the link sits in the shut "Administration" group, with the other platform surfaces
        assertTrue(shell.contains("if (modelMap) addLeafLink(links, \"/model-map.html\", shellString(\"shell.nav.modelMap\", \"Model map\"), path);"),
                "the Administration group links the model map page");
        // ModelMapController.requireAdmin admits the literal ADMIN or SUPERUSER role; the link must not offer more or less
        assertTrue(shell.contains("var modelMap = state.roles.indexOf(\"ADMIN\") !== -1 || state.roles.indexOf(\"SUPERUSER\") !== -1;"));
        assertTrue(shell.contains("if (!state.isSuperUser && !modelMap) return;"), "a plain ADMIN still gets the section");
    }
}
