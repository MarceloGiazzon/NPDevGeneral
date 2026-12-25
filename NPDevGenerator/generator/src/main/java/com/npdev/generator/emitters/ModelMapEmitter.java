package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledModelCanonicalJson;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.templates.TemplateEngine;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The model map (/model-map): an ADMIN page that draws the app's concepts, references, lifecycles and processes with
 * ELK, plus the data it draws. Unconditional, like {@link ModelSurfaceEmitter} and {@link ModelAuthoringEmitter}: it
 * describes the model, not the business UI, so it does not depend on {@code UI_GENERATE_BUSINESS_UI}.
 *
 * <p>Writes (paths relative to the generated module root):
 * <ul>
 *   <li>{@code static/model-map.html} and {@link #PAGE_SCRIPTS} under {@code static/npdev-model-map/} (the map itself
 *       and its extra views): copied as bytes from {@code npdev-templates/model-map/} (static, no Mustache tags);</li>
 *   <li>{@code static/npdev-model-map/packed-loader.js}: the loader of a packed standalone page (only {@code npdev model-map
 *       bake} and "Share as page" use it; see the file's own header);</li>
 *   <li>{@code static/npdev-model-map/elk.bundled.js}: the vendored ELK build, copied as bytes from
 *       {@code npdev-vendor/elkjs/} (pinned by {@code VERSION.json}; never re-encoded);</li>
 *   <li>{@code static/npdev-model-map/npdev-i18n.js}: the platform text lookup (same template as the business UI's
 *       copy), so the page also works in an app generated without the business UI;</li>
 *   <li>{@code static/npdev-model-map/strings.js}: {@code NPDevI18n.use(...)} with the {@code modelmap.*} ids only, every
 *       shipped language, ASCII only;</li>
 *   <li>{@code npdev/model-graph.json}: {@link ModelMapGraph} of this model -- on the classpath, NOT under static/:
 *       the browser gets it only through the ADMIN-only {@code ModelMapController};</li>
 *   <li>{@code npdev/model-map/views/<id>.view.json} + {@code index.json}: the views shipped with the app definition
 *       ({@code definition/model-map/*.view.json}, a sibling of model.json like pages.json). An invalid file fails
 *       the generation with its name, because a silently skipped view is a view the author thinks exists.</li>
 * </ul>
 * Nothing here holds a timestamp or a machine path, so two generations of the same model are byte-identical.
 */
public final class ModelMapEmitter extends AbstractEmitter {

    static final String STATIC = "src/main/resources/static/";
    static final String SCRIPTS = STATIC + "npdev-model-map/";
    static final String GRAPH = "src/main/resources/npdev/model-graph.json";
    static final String VIEWS = "src/main/resources/npdev/model-map/views/";
    static final String VIEW_SCHEMA = "npdev-diagram-view.v1";
    static final String DEFINITION_FOLDER = "model-map";
    static final Pattern VIEW_ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    /** The page's own scripts, in the order model-map.html loads them: the map, then each extra view. */
    static final List<String> PAGE_SCRIPTS = List.of("model-map.js", "access-matrix.js", "event-map.js", "version-diff.js", "concept-trace.js", "table-view.js");
    /** The loader of a packed standalone page (bake / Share as page inline it); the app's own page never loads it. */
    static final String PACKED_LOADER = "packed-loader.js";
    private static final String ID_PREFIX = "modelmap.";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public ModelMapEmitter(TemplateEngine templates, GeneratedSourceWriter writer) {
        super(templates, writer);
    }

    /** @param modelSourcePath the model.json the app was generated from; may be null (then no shipped views). */
    public void emit(CompiledModel model, Path modelSourcePath) {
        writer.writeRelativeBytes(STATIC + "model-map.html", classpath("npdev-templates/model-map/model-map.html"));
        for (String script : PAGE_SCRIPTS) {
            writer.writeRelativeBytes(SCRIPTS + script, classpath("npdev-templates/model-map/" + script));
        }
        writer.writeRelativeBytes(SCRIPTS + PACKED_LOADER, classpath("npdev-templates/model-map/" + PACKED_LOADER));
        writer.writeRelativeBytes(SCRIPTS + "elk.bundled.js", classpath("npdev-vendor/elkjs/elk.bundled.js"));
        writer.writeRelativeBytes(SCRIPTS + "elk.bundled.LICENSE.md", classpath("npdev-vendor/elkjs/LICENSE.md"));
        writer.writeRelative(SCRIPTS + "npdev-i18n.js", templates.render("npdev-i18n.js.mustache", Map.of()));
        writer.writeRelative(SCRIPTS + "strings.js", stringsJs(model));
        writer.writeRelative(GRAPH, ModelMapGraph.toJson(CompiledModelCanonicalJson.toJson(model)));
        emitShippedViews(modelSourcePath);
    }

    /** Same shape and ASCII escaping as ExperienceEmitter.writeClientStrings, restricted to the modelmap.* ids. */
    static String stringsJs(CompiledModel model) {
        ObjectNode catalogue = MAPPER.createObjectNode();
        catalogue.set("strings", MAPPER.valueToTree(only(UiStrings.appStrings(model))));
        ObjectNode byLocale = catalogue.putObject("stringsByLocale");
        UiStrings.byLocale(model).forEach((language, strings) -> byLocale.set(language, MAPPER.valueToTree(only(strings))));
        catalogue.put("defaultLanguage", UiStrings.appLanguage(model));
        String json = UiStrings.json(catalogue);
        StringBuilder ascii = new StringBuilder(json.length() + 64);
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c < 0x80) {
                ascii.append(c);
            } else {
                ascii.append(String.format("\\u%04x", (int) c));
            }
        }
        return "NPDevI18n.use(" + ascii + ");\n";
    }

    private static Map<String, String> only(Map<String, String> strings) {
        Map<String, String> out = new LinkedHashMap<>();
        if (strings != null) {
            strings.forEach((key, text) -> {
                if (key.startsWith(ID_PREFIX)) {
                    out.put(key, text);
                }
            });
        }
        return out;
    }

    private void emitShippedViews(Path modelSourcePath) {
        if (modelSourcePath == null) {
            return;
        }
        Path parent = modelSourcePath.toAbsolutePath().normalize().getParent();
        Path dir = parent == null ? null : parent.resolve(DEFINITION_FOLDER);
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        List<Path> files;
        try (Stream<Path> listing = Files.list(dir)) {
            files = listing.filter(p -> p.getFileName().toString().endsWith(".view.json")).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException("model map: cannot list " + dir, e);
        }
        ArrayNode index = MAPPER.createArrayNode();
        for (Path file : files) {
            String fileName = file.getFileName().toString();
            String id = fileName.substring(0, fileName.length() - ".view.json".length());
            if (!VIEW_ID.matcher(id).matches()) {
                throw new IllegalStateException("model map: " + file + ": the file name must be <id>.view.json with an id of"
                        + " lower-case letters, digits and '-' (at most 64)");
            }
            byte[] bytes;
            JsonNode doc;
            try {
                bytes = Files.readAllBytes(file);
                doc = MAPPER.readTree(bytes);
            } catch (IOException e) {
                throw new IllegalStateException("model map: " + file + " is not valid JSON: " + e.getMessage(), e);
            }
            if (doc == null || !doc.isObject() || !VIEW_SCHEMA.equals(doc.path("schema").asText())) {
                throw new IllegalStateException("model map: " + file + " is not a " + VIEW_SCHEMA + " document"
                        + " (save one from the page with 'Save view file')");
            }
            writer.writeRelativeBytes(VIEWS + fileName, bytes);
            ObjectNode entry = index.addObject();
            entry.put("id", id);
            String name = doc.path("name").asText("");
            entry.put("name", name.isEmpty() ? id : name);
            entry.put("modelDigest", doc.hasNonNull("modelDigest") ? doc.get("modelDigest").asText() : null);
        }
        if (!index.isEmpty()) {
            ObjectNode root = MAPPER.createObjectNode();
            root.set("views", index);
            writer.writeRelative(VIEWS + "index.json", UiStrings.json(root) + "\n");
        }
    }

    private static byte[] classpath(String path) {
        try (InputStream in = ModelMapEmitter.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("model map: " + path + " is not on the generator classpath");
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("model map: failed reading " + path, e);
        }
    }
}
