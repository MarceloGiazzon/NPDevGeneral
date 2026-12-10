package com.npdev.generator.provenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.packs.BuiltinPackComposer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Emits {@code npdev/store/pack-catalog.json}: the "app store" view — every built-in platform pack
 * found under {@code NPDevContract/packs} (name, version, description, concept count), flagged
 * {@code included} when {@code internal.tables} composed it into this app. Read-only and
 * informational: it does not install/compose anything itself (that already happens at generation
 * time via {@link BuiltinPackComposer}) — it just makes the catalog of what's available, and
 * what's already in this app, inspectable from the admin UI.
 *
 * <p>Best-effort: if the platform packs directory can't be located (e.g. a generator invocation far
 * from a real NPDev workspace checkout), the catalog is emitted as empty with
 * {@code discoverable:false} rather than failing generation.</p>
 */
public final class PackCatalogEmitter {

    public static final String RELATIVE_PATH = "src/main/resources/npdev/store/pack-catalog.json";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    public void emit(GeneratedSourceWriter writer, boolean internalTablesEnabled) {
        emit(writer, internalTablesEnabled, List.of());
    }

    /** {@code installedPackAliases} mirrors config.json's packs.included list (see GeneratorMain) --
     *  a pack named there is "included" exactly like a built-in pack, even though it composes as an
     *  ordinary (non-admin-gated) business concept rather than an internal table. */
    public void emit(GeneratedSourceWriter writer, boolean internalTablesEnabled, List<String> installedPackAliases) {
        emit(writer, internalTablesEnabled, installedPackAliases, null);
    }

    /**
     * F12 (UI triage item 4): {@code packsDirHint} is the platform packs directory the caller already resolved. The
     * CWD walk below only works when the generator runs inside a checkout; AppGen's isolated generator-runtime runs
     * outside one, so the Store came out empty there ({@code discoverable:false}) while the same run composed the very
     * packs it should list. GeneratorMain resolves them the way it does for internal.tables (CWD, then
     * --runtimeHostTemplate) and hands the result here; null keeps the CWD walk.
     */
    public void emit(GeneratedSourceWriter writer, boolean internalTablesEnabled, List<String> installedPackAliases, Path packsDirHint) {
        writer.writeRelative(RELATIVE_PATH, toJson(internalTablesEnabled, installedPackAliases, packsDirHint));
    }

    private static String toJson(boolean internalTablesEnabled, List<String> installedPackAliases, Path packsDirHint) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schemaVersion", "npdev-pack-catalog.v1");
        Path packsDir = packsDirHint != null && Files.isDirectory(packsDirHint)
                ? packsDirHint
                : locatePlatformPacksDir(Path.of("").toAbsolutePath().normalize());
        root.put("discoverable", packsDir != null);
        root.put("packs", packsDir == null ? List.of() : readCatalog(packsDir, internalTablesEnabled, installedPackAliases));
        try {
            return OBJECT_MAPPER.writeValueAsString(root) + System.lineSeparator();
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to serialize pack catalog", exception);
        }
    }

    private static List<Map<String, Object>> readCatalog(Path packsDir, boolean internalTablesEnabled, List<String> installedPackAliases) {
        List<Map<String, Object>> packs = new ArrayList<>();
        try (var stream = Files.list(packsDir)) {
            List<Path> packDirs = new ArrayList<>();
            stream.filter(Files::isDirectory).forEach(packDirs::add);
            packDirs.sort(Comparator.comparing(p -> p.getFileName().toString()));
            for (Path packDir : packDirs) {
                Path packJson = packDir.resolve("pack.json");
                if (!Files.isRegularFile(packJson)) {
                    continue;
                }
                packs.add(readPackEntry(packDir.getFileName().toString(), packJson, internalTablesEnabled, installedPackAliases));
            }
        } catch (IOException exception) {
            return List.of();
        }
        return packs;
    }

    private static Map<String, Object> readPackEntry(
            String alias, Path packJson, boolean internalTablesEnabled, List<String> installedPackAliases) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("alias", alias);
        try {
            JsonNode root = OBJECT_MAPPER.readTree(packJson.toFile());
            entry.put("name", root.path("pack").asText(alias));
            entry.put("version", root.path("version").asText("UNKNOWN"));
            entry.put("description", root.path("description").asText(""));
            entry.put("conceptCount", root.path("concepts").isArray() ? root.path("concepts").size() : 0);
            entry.put("conceptNames", conceptNames(root.path("concepts")));
            entry.put("concepts", conceptDetails(root.path("concepts")));
            entry.put("category", root.path("category").asText(""));
            entry.put("author", root.path("author").asText(""));
            Map<String, Object> forkedFrom = forkedFrom(root.path("forkedFrom"));
            entry.put("forkedFrom", forkedFrom);
            Path packsRootDir = packJson.getParent().getParent();
            Boolean originExists = forkedFrom == null
                    ? null : packExists(packsRootDir, String.valueOf(forkedFrom.get("pack")));
            entry.put("forkedFromExists", originExists);
            // Consistency check beyond mere existence: has the origin pack moved to a newer version
            // since this fork declared what it was forked FROM? A fork is expected to differ in
            // CONTENT from its origin (that's the point of forking) so comparing concept sets would
            // be noisy and wrong; comparing versions instead answers a genuinely useful question --
            // "is this fork based on a stale snapshot of its origin" -- without penalizing legitimate
            // divergence. Best-effort/local only: not lineage verification, just a version check.
            String originCurrentVersion = Boolean.TRUE.equals(originExists)
                    ? readOriginVersion(packsRootDir, String.valueOf(forkedFrom.get("pack")))
                    : null;
            entry.put("forkedFromCurrentVersion", originCurrentVersion);
            String declaredForkVersion = forkedFrom == null ? null : String.valueOf(forkedFrom.get("version"));
            entry.put("forkedFromVersionDrift", originCurrentVersion == null || originCurrentVersion.isBlank()
                    ? null
                    : !originCurrentVersion.equals(declaredForkVersion));
        } catch (IOException exception) {
            entry.put("name", alias);
            entry.put("version", "UNKNOWN");
            entry.put("description", "");
            entry.put("conceptCount", 0);
            entry.put("conceptNames", List.of());
            entry.put("concepts", List.of());
            entry.put("category", "");
            entry.put("author", "");
            entry.put("forkedFrom", null);
            entry.put("forkedFromExists", null);
            entry.put("forkedFromCurrentVersion", null);
            entry.put("forkedFromVersionDrift", null);
        }
        boolean isBuiltinIncluded = internalTablesEnabled && BuiltinPackComposer.BUILTIN_PACK_ALIASES.contains(alias);
        entry.put("included", isBuiltinIncluded || installedPackAliases.contains(alias));
        return entry;
    }

    private static List<String> conceptNames(JsonNode conceptsNode) {
        List<String> names = new ArrayList<>();
        if (conceptsNode != null && conceptsNode.isArray()) {
            for (JsonNode concept : conceptsNode) {
                String name = concept.path("name").asText("");
                if (!name.isBlank()) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    /**
     * Field-level detail per concept (name/type/reference target), for the Store's box-authoring
     * drill-down and visual graph view: a read-only way to browse a candidate pack's concepts down
     * to their fields (and bond/reference relationships between them) before installing it -- not
     * an editor of the pack's own declared fields, which stay exactly as authored in pack.json.
     */
    private static List<Map<String, Object>> conceptDetails(JsonNode conceptsNode) {
        List<Map<String, Object>> concepts = new ArrayList<>();
        if (conceptsNode == null || !conceptsNode.isArray()) {
            return concepts;
        }
        for (JsonNode concept : conceptsNode) {
            String name = concept.path("name").asText("");
            if (name.isBlank()) {
                continue;
            }
            Map<String, Object> conceptEntry = new LinkedHashMap<>();
            conceptEntry.put("name", name);
            List<Map<String, Object>> fields = new ArrayList<>();
            JsonNode fieldsNode = concept.path("fields");
            if (fieldsNode.isArray()) {
                for (JsonNode field : fieldsNode) {
                    String fieldName = field.path("name").asText("");
                    if (fieldName.isBlank()) {
                        continue;
                    }
                    Map<String, Object> fieldEntry = new LinkedHashMap<>();
                    fieldEntry.put("name", fieldName);
                    fieldEntry.put("type", field.path("type").asText(""));
                    String referenceTarget = field.path("reference").path("target").asText("");
                    if (!referenceTarget.isBlank()) {
                        fieldEntry.put("referenceTarget", referenceTarget);
                    }
                    fields.add(fieldEntry);
                }
            }
            conceptEntry.put("fields", fields);
            concepts.add(conceptEntry);
        }
        return concepts;
    }

    /** Best-effort local existence check for a forked-from pack's declared alias under packsDir. */
    private static Boolean packExists(Path packsDir, String forkedFromAlias) {
        if (packsDir == null || forkedFromAlias == null || forkedFromAlias.isBlank()) {
            return null;
        }
        return Files.isDirectory(packsDir.resolve(forkedFromAlias))
                && Files.isRegularFile(packsDir.resolve(forkedFromAlias).resolve("pack.json"));
    }

    /** Best-effort read of an origin pack's own current declared version, for the fork-drift check. */
    private static String readOriginVersion(Path packsDir, String originAlias) {
        if (packsDir == null || originAlias == null || originAlias.isBlank()) {
            return null;
        }
        Path originPackJson = packsDir.resolve(originAlias).resolve("pack.json");
        if (!Files.isRegularFile(originPackJson)) {
            return null;
        }
        try {
            JsonNode originRoot = OBJECT_MAPPER.readTree(originPackJson.toFile());
            return originRoot.path("version").asText("");
        } catch (IOException exception) {
            return null;
        }
    }

    private static Map<String, Object> forkedFrom(JsonNode forkedFromNode) {
        if (forkedFromNode == null || !forkedFromNode.isObject()) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pack", forkedFromNode.path("pack").asText(""));
        out.put("version", forkedFromNode.path("version").asText(""));
        out.put("originAuthor", forkedFromNode.path("originAuthor").asText(""));
        return out;
    }

    private static Path locatePlatformPacksDir(Path start) {
        Path current = start;
        while (current != null) {
            if (Files.isDirectory(current.resolve("NPDevContract"))
                    && Files.isDirectory(current.resolve("NPDevGenerator"))
                    && Files.isDirectory(current.resolve("NPDevKernel"))
                    && Files.isDirectory(current.resolve("NPDevRuntimeHost"))) {
                Path packsDir = current.resolve("NPDevContract").resolve("packs");
                return Files.isDirectory(packsDir) ? packsDir : null;
            }
            current = current.getParent();
        }
        return null;
    }
}
