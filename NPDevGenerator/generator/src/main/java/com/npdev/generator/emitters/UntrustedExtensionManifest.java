package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledFlow;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledPanel;
import com.npdev.dsl.v1.compiled.CompiledPresentationMetadata;
import com.npdev.generator.emitters.trustedsource.model.ManifestEntry;
import com.npdev.generator.emitters.trustedsource.model.PanelAssets;
import com.npdev.generator.emitters.trustedsource.model.TrustedFlow;
import com.npdev.generator.emitters.trustedsource.model.TrustedPanel;
import com.npdev.generator.emitters.trustedsource.model.TrustedProcedure;
import com.npdev.generator.emitters.trustedsource.model.TrustedReference;
import com.npdev.generator.emitters.trustedsource.model.TrustedWidget;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static com.npdev.generator.emitters.PluginJavaSourcePolicy.validatePluginJavaSource;
import static com.npdev.generator.emitters.TrustedPanelSourcePolicy.externalizePanelAssets;
import static com.npdev.generator.emitters.TrustedPanelSourcePolicy.validatePanelJavaScript;
import static com.npdev.generator.emitters.TrustedPanelSourcePolicy.validatePanelSource;
import static com.npdev.generator.emitters.UntrustedExtensionTemplateSupport.metadataText;

/**
 * Trusted-source manifest handling: turning a compiled model's procedure/panel/widget
 * references into {@link TrustedReference}s, reading and validating the sibling
 * {@code trusted-source-manifest.json}, hashing/loading/validating each referenced source file
 * into its model record, and (at the end of generation) writing the generated-side manifest.
 *
 * <p>Split out of {@code UntrustedExtensionEmitter} (2.B.2).
 */
final class UntrustedExtensionManifest {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final Pattern JAVA_IDENTIFIER = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");

    private UntrustedExtensionManifest() {
    }

    static List<TrustedReference> referencesFrom(CompiledModel model) {
        List<TrustedReference> references = new ArrayList<>();
        if (model == null) {
            return references;
        }
        // REG-342: a flow whose metadata names an untrusted extension is implemented by that hash-pinned Java class (its
        // declared steps are only the schema-required placeholder). Same trust gate as a procedure; its role comes from
        // the manifest entry's requiredRole (a flow has no permissionRequirements of its own).
        for (CompiledFlow flow : model.getFlows()) {
            String entrypoint = flow == null ? "" : metadataText(flow.getMetadata(), "untrustedExtensionEntrypoint");
            if (!entrypoint.isBlank()) {
                references.add(new TrustedReference(
                        "flow",
                        flow.getName(),
                        "",
                        entrypoint,
                        "",
                        flow
                ));
            }
        }
        for (CompiledPanel panel : model.getPanels()) {
            String entrypoint = metadataText(panel.metadata(), "untrustedExtensionEntrypoint");
            if (!entrypoint.isBlank()) {
                references.add(new TrustedReference(
                        "panel",
                        panel.name(),
                        panel.route(),
                        entrypoint,
                        requiredRoleFromVisibility(panel.visibility()),
                        panel
                ));
            }
        }
        Set<String> widgetPaths = new LinkedHashSet<>();
        for (CompiledConcept concept : model.getConcepts()) {
            for (CompiledField field : concept.getFields()) {
                CompiledPresentationMetadata ui = field.getUi();
                String customWidgetRef = ui == null ? null : ui.getCustomWidgetRef();
                if (customWidgetRef != null && !customWidgetRef.isBlank() && widgetPaths.add(customWidgetRef.trim())) {
                    references.add(new TrustedReference("widget", customWidgetRef.trim(), "", customWidgetRef.trim(), "", null));
                }
            }
        }
        return references;
    }

    static List<TrustedFlow> trustedFlowsFrom(CompiledModel model) {
        List<TrustedFlow> flows = new ArrayList<>();
        if (model == null) {
            return flows;
        }
        for (CompiledFlow flow : model.getFlows()) {
            // The same rule as the runtime's FlowStartRule.startableFromScreen: this route starts a flow by name.
            if (flow != null && flow.isStartEndpoint()
                    && !"internal".equals(flow.getExpose()) && !"system".equals(flow.getRunAs())) {
                flows.add(new TrustedFlow(
                        flow.getName(),
                        firstGeneratedActionName(flow)
                ));
            }
        }
        return flows;
    }

    private static String firstGeneratedActionName(CompiledFlow flow) {
        if (flow == null) {
            return "";
        }
        for (com.npdev.dsl.v1.compiled.CompiledFlowStep step : flow.getSteps()) {
            String actionName = step.getGeneratedActionName();
            if (actionName != null && !actionName.isBlank()) {
                return actionName.trim();
            }
        }
        return "";
    }

    private static final Set<String> TRUTH_STATUSES = Set.of("T0", "T1", "T2", "T3", "T4", "T5", "T6");
    private static final Set<String> TRUTH_STATUSES_REQUIRING_TESTS = Set.of("T4", "T5", "T6");
    private static final String DEFAULT_TRUTH_STATUS = "T2";

    static List<ManifestEntry> readManifest(Path manifestPath, Path sourceRoot) throws IOException {
        JsonNode root = OBJECT_MAPPER.readTree(manifestPath.toFile());
        if (!"npdev-untrusted-extension-manifest.v1".equals(root.path("schemaVersion").asText())) {
            throw new IllegalStateException("Unsupported untrusted extension manifest schemaVersion.");
        }
        if (!root.path("entries").isArray()) {
            throw new IllegalStateException("Untrusted extension manifest entries must be an array.");
        }
        List<ManifestEntry> entries = new ArrayList<>();
        Set<String> flowClassNames = new LinkedHashSet<>();
        for (JsonNode node : root.path("entries")) {
            ManifestEntry entry = new ManifestEntry(
                    text(node, "entryId"),
                    text(node, "kind"),
                    text(node, "relativePath"),
                    text(node, "language"),
                    text(node, "sha256"),
                    text(node, "runtimeBinding"),
                    text(node, "className"),
                    firstNonBlank(text(node, "method"), "execute"),
                    text(node, "requiredRole"),
                    node.path("tenantScoped").asBoolean(false),
                    stringArray(node, "inputs"),
                    stringArray(node, "outputs"),
                    stringArray(node, "dependencies"),
                    stringArray(node, "tests"),
                    firstNonBlank(text(node, "truthStatus"), DEFAULT_TRUTH_STATUS)
            );
            validateManifestEntry(sourceRoot, entry);
            if ("flow".equals(entry.kind())) {
                requireOwnFileName(entry, flowClassNames);
            }
            entries.add(entry);
        }
        return entries;
    }

    /**
     * A flow's class is written as {@code <className>.java} into the package that also holds the generator's own
     * classes. A name of the generator's, or of another flow's, would write one file over the other (on Windows and
     * macOS whatever the case of the letters).
     */
    private static void requireOwnFileName(ManifestEntry entry, Set<String> flowClassNames) {
        String folded = entry.className().toLowerCase(Locale.ROOT);
        if (folded.startsWith("generated") || folded.startsWith("npdev")) {
            throw new IllegalStateException("Untrusted extension flow className may not start with Generated or NPDev,"
                    + " those names are the generator's: " + entry.relativePath() + " (" + entry.className() + ")");
        }
        if (!flowClassNames.add(folded)) {
            throw new IllegalStateException("Untrusted extension flow className is declared twice: "
                    + entry.className() + " (" + entry.relativePath() + ")");
        }
    }

    private static void validateManifestEntry(Path sourceRoot, ManifestEntry entry) {
        if (!Set.of("flow", "panel", "widget").contains(entry.kind())) {
            throw new IllegalStateException("Unsupported untrusted extension kind: " + entry.kind());
        }
        if (!entry.sha256().matches("[a-f0-9]{64}")) {
            throw new IllegalStateException("Untrusted extension manifest entry has invalid SHA-256: " + entry.relativePath());
        }
        resolveWithinSourceRoot(sourceRoot, entry.relativePath());
        if ("flow".equals(entry.kind())) {
            if (!isJavaIdentifier(entry.className()) || !isJavaIdentifier(entry.method())) {
                throw new IllegalStateException("Untrusted extension flow className/method must be Java identifiers: " + entry.relativePath());
            }
            if (!"java".equals(entry.language())) {
                throw new IllegalStateException("Untrusted extension flow language must be java: " + entry.relativePath());
            }
        }
        if ("panel".equals(entry.kind()) && !entry.runtimeBinding().startsWith("panel:")) {
            throw new IllegalStateException("Untrusted extension panel runtimeBinding must use panel:<route>: " + entry.relativePath());
        }
        if ("widget".equals(entry.kind()) && !"javascript".equals(entry.language())) {
            throw new IllegalStateException("Untrusted extension widget language must be javascript: " + entry.relativePath());
        }
        // A widget is a shared script embedded in whatever form renders it, not a routed page of
        // its own -- it has no independent access-control role to require, unlike a procedure/panel.
        if (!"widget".equals(entry.kind()) && entry.requiredRole().isBlank()) {
            throw new IllegalStateException("Untrusted extension entry requiredRole is required: " + entry.relativePath());
        }
        if (!TRUTH_STATUSES.contains(entry.truthStatus())) {
            throw new IllegalStateException("Untrusted extension truthStatus must be one of "
                    + TRUTH_STATUSES + ": " + entry.relativePath());
        }
        for (String test : entry.tests()) {
            resolveWithinSourceRoot(sourceRoot, test);
        }
        // Path A P5.1 (docs/architecture/NPDEV_BOX_OBJECT_TRUTH_VISION.md's Truth Classification):
        // "truth classification should never block creation, it only blocks false claims" -- T0-T3
        // need no evidence, but a T4+ claim (Tested/EvidenceBacked/ReleaseApproved) with no declared
        // test is exactly the false claim the rule means to block.
        if (TRUTH_STATUSES_REQUIRING_TESTS.contains(entry.truthStatus()) && entry.tests().isEmpty()) {
            throw new IllegalStateException("Untrusted extension truthStatus " + entry.truthStatus()
                    + " requires at least one declared test: " + entry.relativePath());
        }
    }

    private static List<String> stringArray(JsonNode node, String fieldName) {
        JsonNode value = node == null ? null : node.get(fieldName);
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw new IllegalStateException("Untrusted extension manifest entry field must be an array: " + fieldName);
        }
        List<String> result = new ArrayList<>();
        for (JsonNode item : value) {
            String text = item.asText("").trim();
            if (!text.isEmpty()) {
                result.add(text);
            }
        }
        return List.copyOf(result);
    }

    static TrustedProcedure toProcedure(TrustedReference reference, ManifestEntry entry, Path sourceRoot) throws IOException {
        Path sourcePath = resolveWithinSourceRoot(sourceRoot, entry.relativePath());
        String source = Files.readString(sourcePath, StandardCharsets.UTF_8);
        // Rung 4 / S6b: a flow class is admitted by the same source policy as plugin code (one policy); no package line of its own.
        validatePluginJavaSource(
                source, entry.relativePath(), true, Set.of("com.npdev.generated.trusted." + entry.className()));
        return new TrustedProcedure(
                reference.id(),
                entry.relativePath(),
                entry.className(),
                entry.method(),
                normalizeRole(firstNonBlank(entry.requiredRole(), reference.requiredRole())),
                entry.tenantScoped(),
                reference.source() instanceof CompiledFlow compiledFlow
                        ? compiledFlow.getMetadata()
                        : Map.of(),
                source
        );
    }

    static TrustedPanel toPanel(TrustedReference reference, ManifestEntry entry, Path sourceRoot) throws IOException {
        Path sourcePath = resolveWithinSourceRoot(sourceRoot, entry.relativePath());
        String source = Files.readString(sourcePath, StandardCharsets.UTF_8);
        validatePanelSource(source, entry.relativePath());
        String route = firstNonBlank(reference.route(), entry.runtimeBinding().substring("panel:".length()));
        if (!route.startsWith("/")) {
            throw new IllegalStateException("Untrusted extension panel route must start with /: " + route);
        }
        String resourcePrefix = safeResourceName(reference.id());
        PanelAssets assets = externalizePanelAssets(source, resourcePrefix);
        return new TrustedPanel(
                reference.id(),
                route,
                entry.relativePath(),
                resourcePrefix + ".html",
                resourcePrefix + ".css",
                resourcePrefix + ".js",
                normalizeRole(firstNonBlank(entry.requiredRole(), reference.requiredRole())),
                entry.tenantScoped(),
                assets.html(),
                assets.css(),
                assets.js()
        );
    }

    static TrustedWidget toWidget(ManifestEntry entry, Path sourceRoot) throws IOException {
        Path sourcePath = resolveWithinSourceRoot(sourceRoot, entry.relativePath());
        String source = Files.readString(sourcePath, StandardCharsets.UTF_8);
        validatePanelJavaScript(source, entry.relativePath());
        return new TrustedWidget(entry.relativePath(), source);
    }

    static void validateHash(Path sourceRoot, ManifestEntry entry) throws IOException {
        String actual = sha256(resolveWithinSourceRoot(sourceRoot, entry.relativePath()));
        if (!actual.equals(entry.sha256())) {
            throw new IllegalStateException("Untrusted extension SHA-256 mismatch for " + entry.relativePath());
        }
    }

    /**
     * Resolves {@code relativePath} against {@code sourceRoot} and rejects anything that would
     * escape it: syntactic traversal/absolute/UNC forms (via {@link #isSafeRelativePath}) and, since
     * that check cannot see through the filesystem, a symlink whose real target lands outside the
     * real source root (checked via {@link Path#toRealPath}).
     */
    private static Path resolveWithinSourceRoot(Path sourceRoot, String relativePath) {
        if (!isSafeRelativePath(relativePath)) {
            throw new IllegalStateException("Unsafe untrusted extension relative path: " + relativePath);
        }
        Path candidate = sourceRoot.resolve(relativePath).normalize();
        if (!candidate.startsWith(sourceRoot) || !Files.isRegularFile(candidate)) {
            throw new IllegalStateException("Untrusted extension file is missing or outside the model directory: " + relativePath);
        }
        try {
            Path realSourceRoot = sourceRoot.toRealPath();
            Path realCandidate = candidate.toRealPath();
            if (!realCandidate.startsWith(realSourceRoot)) {
                throw new IllegalStateException(
                        "Untrusted extension file resolves outside the model directory via a symlink: " + relativePath);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Untrusted extension file could not be resolved: " + relativePath, e);
        }
        return candidate;
    }

    static String generationManifest(
            List<ManifestEntry> entries,
            List<TrustedProcedure> procedures,
            List<TrustedPanel> panels,
            List<TrustedWidget> widgets,
            Path manifestPath
    ) throws IOException {
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("schemaVersion", "npdev-generated-trusted-source-manifest.v1");
        output.put("manifestPath", manifestPath.toString());
        output.put("overlayHarnessUsed", false);
        output.put("procedureCount", procedures.size());
        output.put("panelCount", panels.size());
        output.put("widgetCount", widgets.size());
        output.put("entries", entries);
        return OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(output);
    }

    private static String requiredRoleFromVisibility(String visibility) {
        String value = visibility == null ? "" : visibility.trim();
        if (value.toLowerCase(Locale.ROOT).startsWith("role:")) {
            return value.substring("role:".length()).trim();
        }
        return "";
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String value : values) {
            if (value != null && !value.trim().isBlank()) {
                return value.trim();
            }
        }
        return "";
    }

    private static String firstNonBlank(List<String> values) {
        if (values == null) {
            return "";
        }
        for (String value : values) {
            if (value != null && !value.trim().isBlank()) {
                return value.trim();
            }
        }
        return "";
    }

    private static String normalizeRole(String role) {
        String normalized = firstNonBlank(role);
        return normalized.isBlank() ? "ADMIN" : normalized.toUpperCase(Locale.ROOT);
    }

    private static String text(JsonNode node, String fieldName) {
        JsonNode value = node == null ? null : node.get(fieldName);
        return value == null || value.isNull() ? "" : value.asText("").trim();
    }

    private static boolean isSafeRelativePath(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return false;
        }
        String normalized = relativePath.replace('\\', '/');
        return !normalized.startsWith("/")
                && !normalized.matches("^[A-Za-z]:.*")
                && !normalized.contains("://")
                && !normalized.contains("//")
                && !normalized.contains("../")
                && !normalized.equals("..")
                && !normalized.startsWith("../");
    }

    private static boolean isJavaIdentifier(String value) {
        return value != null && JAVA_IDENTIFIER.matcher(value).matches();
    }

    private static String sha256(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(Files.readAllBytes(path)));
        } catch (Exception e) {
            throw new IOException("Failed to hash untrusted extension: " + path, e);
        }
    }

    private static String safeResourceName(String value) {
        String normalized = value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
        normalized = normalized.replaceAll("^-+|-+$", "");
        return normalized.isBlank() ? "trusted-panel" : normalized;
    }
}
