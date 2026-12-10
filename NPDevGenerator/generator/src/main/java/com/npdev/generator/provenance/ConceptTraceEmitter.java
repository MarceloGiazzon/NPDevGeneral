package com.npdev.generator.provenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.SqlIdentifierSupport;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * "What a concept becomes" (owner decision 2026-12-08, Front 2): emits {@code npdev/concept-trace.json}
 * ({@code npdev-concept-trace.v1}), the data of the model map's "What it becomes" view. For every concept it joins what
 * the app already carries but never showed a person:
 * <ul>
 *   <li>{@code routes}: the REST routes the concept is served on -- the generic records API
 *       ({@link SqlIdentifierSupport#conceptEndpointBase}) and, when its generated controller exists, the per-entity one;
 *       plus the business-UI screen it appears on, when the UI manifest lists it;</li>
 *   <li>{@code artifacts}: the files generated for it, read from the provenance index written just before this
 *       emitter (path, kind, digest) with the generator step that wrote each one ({@link #madeBy});</li>
 *   <li>{@code usedBy}: who uses the concept or one of its fields -- the semantic graph's edges whose target is it.</li>
 * </ul>
 * The concept's own declaration (fields, access, lifecycle) is NOT repeated: the page already holds the model graph.
 *
 * <p>Runs after {@link ProvenanceIndexEmitter} and before the folder signature, so the signature covers this file and
 * the provenance index does not list it (it describes the app's code, not its documentation). Deterministic: no
 * timestamps, sorted lists, digests copied from the index.
 */
public final class ConceptTraceEmitter {

    public static final String RELATIVE_PATH = "src/main/resources/npdev/concept-trace.json";
    static final String SCHEMA_VERSION = "npdev-concept-trace.v1";
    private static final String SEMANTIC_GRAPH = "src/main/resources/npdev/semantic-graph.json";
    private static final String UI_MANIFEST = "src/main/resources/static/npdev-business-ui/generated-ui-manifest.json";

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    /**
     * The generator step that wrote an artifact, from where the provenance index found it (the same conventions
     * ProvenanceIndexEmitter discovers them by). Order matters: the first matching prefix wins. An unknown path is ""
     * -- never a guess.
     */
    private static final List<String[]> MADE_BY = List.of(
            new String[] {"src/main/java/com/npdev/generated/entities/", "EntityEmitter"},
            new String[] {"src/main/java/com/npdev/generated/dtos/", "DtoEmitter"},
            new String[] {"src/main/java/com/npdev/generated/services/", "ServiceEmitter"},
            new String[] {"src/main/java/com/npdev/generated/controllers/", "ControllerEmitter"},
            new String[] {"src/main/java/com/npdev/generated/repositories/", "RepositoryEmitter"},
            new String[] {"src/main/resources/db/schema-realization/", "SchemaRealizationEmitter"},
            new String[] {"src/main/resources/static/npdev-business-ui/", "BusinessUiEmitter"});

    static String madeBy(String path) {
        String p = path == null ? "" : path.replace('\\', '/');
        for (String[] rule : MADE_BY) {
            if (p.startsWith(rule[0])) {
                return rule[1];
            }
        }
        return "";
    }

    public void emit(CompiledModel model, Path generatedRoot) throws IOException {
        if (model == null || generatedRoot == null || !Files.isDirectory(generatedRoot)) {
            return;
        }
        JsonNode provenance = readJson(generatedRoot.resolve(ProvenanceIndexEmitter.RELATIVE_PATH));
        JsonNode semantic = readJson(generatedRoot.resolve(SEMANTIC_GRAPH));
        String uiManifest = readText(generatedRoot.resolve(UI_MANIFEST));

        List<CompiledConcept> concepts = new ArrayList<>(model.getConcepts());
        concepts.removeIf(c -> c == null || c.getName() == null || c.getName().isBlank());
        concepts.sort(Comparator.comparing(CompiledConcept::getName));

        List<Map<String, Object>> out = new ArrayList<>();
        for (CompiledConcept concept : concepts) {
            String name = concept.getName();
            JsonNode node = provenance == null ? null : provenance.path("specNodes").path(name);
            List<Map<String, Object>> artifacts = artifactsOf(node);

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", name);
            entry.put("table", SqlIdentifierSupport.tableName(concept));
            entry.put("routes", routesOf(concept, model, artifacts, uiManifest));
            entry.put("artifacts", artifacts);
            entry.put("usedBy", usedBy(name, semantic));
            out.add(entry);
        }

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schemaVersion", SCHEMA_VERSION);
        root.put("concepts", out);
        Path target = generatedRoot.resolve(RELATIVE_PATH);
        Files.createDirectories(target.getParent());
        // "\n", never the platform separator: the file must be byte-identical wherever the app is generated.
        Files.writeString(target, MAPPER.writeValueAsString(root).replace("\r\n", "\n") + "\n", StandardCharsets.UTF_8);
    }

    private static List<Map<String, Object>> artifactsOf(JsonNode node) {
        List<Map<String, Object>> artifacts = new ArrayList<>();
        if (node == null || !node.path("artifacts").isArray()) {
            return artifacts;
        }
        for (JsonNode a : node.path("artifacts")) {
            String path = a.path("path").asText("");
            if (path.isEmpty()) {
                continue;
            }
            Map<String, Object> artifact = new LinkedHashMap<>();
            artifact.put("path", path);
            artifact.put("kind", a.path("type").asText(""));
            artifact.put("madeBy", madeBy(path));
            artifact.put("digest", a.path("digest").asText(""));
            if (a.hasNonNull("note")) {
                artifact.put("note", a.path("note").asText());
            }
            artifacts.add(artifact);
        }
        artifacts.sort(Comparator.comparing((Map<String, Object> a) -> (String) a.get("path"))
                .thenComparing(a -> (String) a.get("kind")));
        return artifacts;
    }

    private static List<Map<String, Object>> routesOf(
            CompiledConcept concept, CompiledModel model, List<Map<String, Object>> artifacts, String uiManifest) {
        List<Map<String, Object>> routes = new ArrayList<>();
        routes.add(route("records", SqlIdentifierSupport.conceptEndpointBase(concept, model.getContexts())));
        String controllerSuffix = "/" + concept.getClassName() + "Controller.java";
        boolean hasController = artifacts.stream().anyMatch(a -> ((String) a.get("path")).endsWith(controllerSuffix));
        if (hasController) {
            routes.add(route("entity", "/api/" + SqlIdentifierSupport.restCollectionName(concept, model.getContexts())));
        }
        boolean onScreen = artifacts.stream().anyMatch(a -> "frontend-route".equals(a.get("kind")));
        if (onScreen && uiManifest != null) {
            routes.add(route("screen", "/npdev-business-ui/#concept-" + concept.getName().replaceAll("[^a-zA-Z0-9_-]", "-")));
        }
        return routes;
    }

    private static Map<String, Object> route(String kind, String path) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("kind", kind);
        r.put("path", path);
        return r;
    }

    /** Edges of the semantic graph that land on the concept or on one of its fields, from something else. */
    private static List<Map<String, Object>> usedBy(String concept, JsonNode semantic) {
        Set<String> seen = new LinkedHashSet<>();
        List<Map<String, Object>> uses = new ArrayList<>();
        if (semantic == null || !semantic.path("edges").isArray()) {
            return uses;
        }
        String fieldPrefix = concept + ".";
        for (JsonNode edge : semantic.path("edges")) {
            JsonNode to = edge.path("to");
            String toKind = to.path("kind").asText("");
            String toName = to.path("name").asText("");
            boolean onConcept = "concept".equals(toKind) && concept.equals(toName);
            boolean onField = "field".equals(toKind) && toName.startsWith(fieldPrefix);
            if (!onConcept && !onField) {
                continue;
            }
            String fromKind = edge.path("from").path("kind").asText("");
            String fromName = edge.path("from").path("name").asText("");
            if ("concept".equals(fromKind) && concept.equals(fromName)) {
                continue; // the concept pointing at itself says nothing about who uses it
            }
            String verb = edge.path("verb").asText("");
            String field = onField ? toName.substring(fieldPrefix.length()) : "";
            if (!seen.add(fromKind + "|" + fromName + "|" + verb + "|" + field)) {
                continue;
            }
            Map<String, Object> use = new LinkedHashMap<>();
            use.put("fromKind", fromKind);
            use.put("from", fromName);
            use.put("verb", verb);
            use.put("field", field);
            uses.add(use);
        }
        uses.sort(Comparator.comparing((Map<String, Object> u) -> (String) u.get("fromKind"))
                .thenComparing(u -> (String) u.get("from"))
                .thenComparing(u -> (String) u.get("verb"))
                .thenComparing(u -> (String) u.get("field")));
        return uses;
    }

    private static JsonNode readJson(Path path) throws IOException {
        return Files.isRegularFile(path) ? MAPPER.readTree(path.toFile()) : null;
    }

    private static String readText(Path path) throws IOException {
        return Files.isRegularFile(path) ? Files.readString(path, StandardCharsets.UTF_8) : null;
    }
}
