package com.npdev.generator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledPanel;
import com.npdev.dsl.v1.compiled.CompiledFlow;
import com.npdev.generator.emitters.UntrustedExtensionEmitter;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.kernel.security.UntrustedExtensionBytecodeInspector;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UntrustedExtensionSecurityHardeningTest {

    @Test
    void astPolicyBlocksTrustedProcedureSandboxEscapeVectors() throws Exception {
        assertProcedureRejected("etc-passwd-file-read", """
                import java.nio.file.Files;
                import java.nio.file.Path;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) throws Exception {
                        return Map.of("secret", Files.readString(Path.of("/etc/passwd")));
                    }
                }
                """);
        assertProcedureRejected("external-network", """
                import java.util.Map;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) throws Exception {
                        new java.net.URL("https://example.com").openStream();
                        return Map.of();
                    }
                }
                """);
        assertProcedureRejected("system-exit", """
                import java.util.Map;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        System.exit(0);
                        return Map.of();
                    }
                }
                """);
        assertProcedureRejected("reflection", """
                import java.util.Map;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) throws Exception {
                        Class.forName("java.lang.System");
                        return Map.of();
                    }
                }
                """);
        assertProcedureRejected("classloader", """
                import java.util.Map;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        ClassLoader.getSystemClassLoader();
                        return Map.of();
                    }
                }
                """);
        assertProcedureRejected("process-builder", """
                import java.util.Map;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) throws Exception {
                        new ProcessBuilder("sh", "-c", "id").start();
                        return Map.of();
                    }
                }
                """);
    }

    /**
     * D14 F1 (sandbox review 2026-12-10): the policy used to refuse only a QUALIFIED {@code x.getClass()}, so the bare
     * {@code getClass()} (implicit {@code this}) walked straight to {@code Runtime.exec} through {@code var}-typed
     * reflection. Every reflective root is now refused by method name, whatever the receiver.
     */
    @Test
    void astPolicyBlocksBareGetClassAndTheReflectiveChainFromTheDossierPoc() throws Exception {
        assertProcedureRejected("poc-bare-getclass-chain-to-runtime-exec", """
                import java.util.Map;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) throws Exception {
                        var cl = getClass().getClassLoader();
                        var rt = cl.loadClass("java.lang.Runtime");
                        var r = rt.getMethod("getRuntime").invoke(null);
                        rt.getMethod("exec", String.class).invoke(r, "id");
                        return Map.of();
                    }
                }
                """);
        assertProcedureRejected("bare-getclass-alone", """
                import java.util.Map;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        var k = getClass();
                        return Map.of();
                    }
                }
                """);
        assertProcedureRejected("this-getclass", """
                import java.util.Map;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        Object k = this.getClass();
                        return Map.of();
                    }
                }
                """);
        assertProcedureRejected("class-literal-getclassloader", """
                import java.util.Map;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        var cl = String.class.getClassLoader();
                        return Map.of();
                    }
                }
                """);
        assertProcedureRejected("method-reference-getclass", """
                import java.util.Map;
                import java.util.Optional;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        var k = Optional.of("x").map(Object::getClass);
                        return Map.of();
                    }
                }
                """);
        assertProcedureRejected("stackwalker-class-reference", """
                import java.util.Map;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        var k = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).getCallerClass();
                        return Map.of();
                    }
                }
                """);
        assertProcedureRejected("method-handles", """
                import java.util.Map;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        var l = MethodHandles.lookup();
                        return Map.of();
                    }
                }
                """);
    }

    /** Positive control for D14 F1: the narrowing must not refuse the classes real apps ship. */
    @Test
    void astPolicyStillAcceptsLegitimateTrustedClasses() throws Exception {
        assertProcedureAccepted("wmsoffice-style-saveMany", """
                import java.util.List;
                import java.util.Map;
                import java.util.UUID;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        String id = UUID.randomUUID().toString();
                        Map<String, Object> produto = Map.of("id", id, "nome", "Produto " + id.substring(0, 8), "ativo", true);
                        List<Map<String, Object>> saved = ctx.saveMany("Produto", List.of(produto));
                        return Map.of("createdCount", saved.size(), "actorId", ctx.actorId(), "produtos", saved);
                    }
                }
                """);
        assertProcedureAccepted("hello-flow-console-and-var", """
                import java.util.Map;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        System.out.println("hello");
                        var who = ctx.actorId();
                        return Map.of("message", "hello", "actorId", who, "tenantId", ctx.tenantId());
                    }
                }
                """);
    }

    /**
     * D14 F1b: a flow's trusted classes run in the app JVM, so the generator lists them for the boot-time bytecode gate
     * ({@code PluginBytecodeBootGate} reads the same path). The class files must also actually pass the inspector --
     * proven here over the sources real apps use (WmsOffice's procedure, the hello flow).
     */
    @Test
    void generatorListsTrustedClassesForTheBootGateAndRealAppClassesPassTheInspector() throws Exception {
        String wmsOffice = """
                import java.util.List;
                import java.util.Map;
                import java.util.UUID;

                public final class CreateUsersProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        String id = UUID.randomUUID().toString();
                        Map<String, Object> produto = Map.of("id", id, "nome", "Produto Trusted-Source " + id.substring(0, 8), "qtdCaixasPorPallet", 12, "ativo", true);
                        List<Map<String, Object>> saved = ctx.saveMany("Produto", List.of(produto));
                        return Map.of("createdCount", saved.size(), "actorId", ctx.actorId(), "produtos", saved);
                    }
                }
                """;
        String hello = """
                import java.util.Map;

                public final class CreateUsersProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        System.out.println("Estou aqui");
                        return Map.of("message", "hi", "actorId", ctx.actorId(), "tenantId", ctx.tenantId());
                    }
                }
                """;
        for (String source : List.of(wmsOffice, hello)) {
            Path out = emitGeneratedProcedure(source);
            Path listing = out.resolve("src/main/resources/npdev/plugin-bytecode/trusted-owned-classes.txt");
            assertTrue(Files.isRegularFile(listing), "the boot gate's trusted-class listing must be written");
            assertTrue(Files.readString(listing).trim().equals("com/npdev/generated/trusted/CreateUsersProcedure.class"), Files.readString(listing));

            Path classes = Files.createTempDirectory("npdev-trusted-gate-classes-");
            compileJava(classes,
                    out.resolve("src/main/java/com/npdev/generated/trusted/NPDevProcedureContext.java"),
                    out.resolve("src/main/java/com/npdev/generated/trusted/CreateUsersProcedure.java"));
            UntrustedExtensionBytecodeInspector.BytecodeInspectionResult result = new UntrustedExtensionBytecodeInspector()
                    .inspect(classes.resolve("com/npdev/generated/trusted/CreateUsersProcedure.class"));
            assertTrue(result.passed(), result.violations().toString());
        }
    }

    /**
     * Rung 4 / S3.4: the same trusted classes as DATA for the runtime host's sandboxed runner. The capability string must be the
     * one the generated registry uses (the runner looks the entry up by it), the entry must parse the way
     * {@code FlowCodeRefManifestLoader} reads it, and two emissions must be byte-identical.
     */
    @Test
    void generatorWritesTheFlowCodeManifestTheSandboxedRunnerReadsAndItIsDeterministic() throws Exception {
        String source = """
                import java.util.Map;

                public final class CreateUsersProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        return Map.of("actorId", ctx.actorId());
                    }
                }
                """;
        Path out = emitGeneratedProcedure(source);
        Path manifest = out.resolve("src/main/resources/npdev/plugin-runtime/flow-code-refs.json");
        assertTrue(Files.isRegularFile(manifest), "the sandboxed runner's manifest must be written");

        JsonNode entries = new ObjectMapper().readTree(Files.readString(manifest)).path("flowCode");
        assertEquals(1, entries.size());
        JsonNode entry = entries.get(0);
        String capability = entry.path("capability").asText();
        assertTrue(capability.startsWith("generated.action."), capability);
        assertEquals("com.npdev.generated.trusted.CreateUsersProcedure", entry.path("className").asText());
        assertEquals("execute", entry.path("method").asText());
        assertEquals("com.npdev.generated.trusted.NPDevProcedureContext", entry.path("contextInterface").asText());
        assertEquals(0, entry.path("allowedClasses").size());
        assertTrue(entry.path("allowedClasses").isArray(), "the loader iterates it: an absent key is not the same as an empty list");

        String registry = Files.readString(out.resolve("src/main/java/com/npdev/generated/trusted/GeneratedActionRegistry.java"));
        assertTrue(registry.contains("\"" + capability + "\""),
                "the manifest key must be the capability id the generated registry declares: " + capability);

        // Its classes are exactly the ones the boot gate's bytecode listing names.
        Path listing = out.resolve("src/main/resources/npdev/plugin-bytecode/trusted-owned-classes.txt");
        assertEquals(
                entry.path("className").asText().replace('.', '/') + ".class",
                Files.readString(listing).trim());

        // Same model, same source, a second emission: identical bytes, and no platform line separator in them.
        Path again = emitGeneratedProcedure(source);
        String first = Files.readString(manifest);
        assertEquals(first, Files.readString(again.resolve("src/main/resources/npdev/plugin-runtime/flow-code-refs.json")));
        assertFalse(first.contains("\r"), "the manifest uses a fixed line separator");
        assertTrue(first.endsWith("\n"));
    }

    @Test
    void anAppWithNoFlowCodeGetsNoFlowCodeManifest() throws Exception {
        Path modelRoot = Files.createTempDirectory("npdev-trusted-no-flow-model-");
        Path modelPath = modelRoot.resolve("model.json");
        Files.writeString(modelPath, "{}");
        Path panel = modelRoot.resolve("panel/user-admin-panel.html");
        Files.createDirectories(panel.getParent());
        Files.writeString(panel, "<!doctype html><html><body>hi</body></html>\n");
        Files.writeString(modelRoot.resolve("untrusted-extension-manifest.json"), panelManifest(sha256(panel)));
        Path out = Files.createTempDirectory("npdev-trusted-no-flow-out-");

        new UntrustedExtensionEmitter(new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(panelModel(), modelPath);

        assertTrue(Files.isRegularFile(out.resolve("src/main/resources/trusted-source/panel/user-admin-panel.html")),
                "control: the panel was emitted, so the missing manifest is the flow rule's doing");
        assertFalse(Files.exists(out.resolve("src/main/resources/npdev/plugin-runtime/flow-code-refs.json")),
                "absence means 'no flow code' to the loader");
    }

    private static Path emitGeneratedProcedure(String source) throws Exception {
        Path modelRoot = Files.createTempDirectory("npdev-trusted-listing-model-");
        Path modelPath = modelRoot.resolve("model.json");
        Files.writeString(modelPath, "{}");
        Path procedure = modelRoot.resolve("procedure/CreateUsersProcedure.java");
        Files.createDirectories(procedure.getParent());
        Files.writeString(procedure, source);
        Files.writeString(modelRoot.resolve("untrusted-extension-manifest.json"), generatedProcedureManifest(sha256(procedure)));
        Path out = Files.createTempDirectory("npdev-trusted-listing-out-");
        new UntrustedExtensionEmitter(new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(generatedProcedureModel(), modelPath);
        return out;
    }

    /**
     * Rung 4 / S6b (owner, 2026-12-10): a flow class is admitted by the plugin source policy, which looks for ESCAPES, not for names. The
     * old policy refused every import outside a list of seven; that list is gone (the browser-AI relay keeps its own as a paste-time check).
     * So a wildcard and a third-party import are no longer refused AT GENERATION -- a third-party class that is not on the worker's reduced
     * classpath fails when the app compiles, and what the class does is held by the bytecode gate and the sandbox. Pinned here so the change
     * is visible, each acceptance beside a refusal that differs in exactly the escape.
     */
    @Test
    void importsAreNotAListAnyMoreOnlyEscapesAreRefused() throws Exception {
        assertProcedureAccepted("wildcard-import-now-accepted", """
                import java.util.*;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        return Map.of();
                    }
                }
                """);
        assertProcedureAccepted("third-party-import-now-accepted", """
                import java.util.Map;
                import org.example.NotAnEscape;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        return Map.of();
                    }
                }
                """);
        // controls: the same shape with an escape import is still refused, and the message names that import
        assertProcedureRejectedNaming("network-import-still-refused", """
                import java.util.Map;
                import java.net.URL;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        return Map.of();
                    }
                }
                """, "forbidden import java.net.URL");
        assertProcedureRejectedNaming("file-wildcard-import-still-refused", """
                import java.util.Map;
                import java.nio.file.*;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        return Map.of();
                    }
                }
                """, "java.nio.file");
    }

    /** The emitter writes the package line itself, so a flow class that declares one is refused at generation, with a control that has none. */
    @Test
    void aFlowClassMayNotDeclareItsOwnPackage() throws Exception {
        assertProcedureRejectedNaming("own-package", """
                package com.example.mine;

                import java.util.Map;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        return Map.of();
                    }
                }
                """, "package declaration");
        assertProcedureAccepted("no-package", """
                import java.util.Map;

                public final class EscapeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        return Map.of();
                    }
                }
                """);
    }

    @Test
    void trustedPanelSanitizerAndCspRejectActiveEscapeSurface() throws Exception {
        assertPanelRejected("external-fetch", """
                <!doctype html>
                <html><body><script>fetch("https://example.com/steal")</script></body></html>
                """);
        assertPanelRejected("inline-event-handler", """
                <!doctype html>
                <html><body><button onclick="alert(1)">Bad</button></body></html>
                """);
        assertPanelRejected("iframe", """
                <!doctype html>
                <html><body><iframe src="/x"></iframe></body></html>
                """);
    }

    @Test
    void generatedTrustedPanelUsesExternalAssetsAndHardenedCsp() throws Exception {
        Path modelRoot = Files.createTempDirectory("npdev-trusted-source-csp-");
        Path modelPath = modelRoot.resolve("model.json");
        Files.writeString(modelPath, "{}");
        Path panel = modelRoot.resolve("panel/user-admin-panel.html");
        Files.createDirectories(panel.getParent());
        Files.writeString(panel, """
                <!doctype html>
                <html>
                  <head><style>body { color: #111; }</style></head>
                  <body><script>window.NPDev.callProcedure("create-users", {});</script></body>
                </html>
                """);
        Files.writeString(modelRoot.resolve("untrusted-extension-manifest.json"), panelManifest(sha256(panel)));

        Path out = Files.createTempDirectory("npdev-trusted-source-csp-out-");
        new UntrustedExtensionEmitter(new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(panelModel(), modelPath);

        String controller = Files.readString(out.resolve("src/main/java/com/npdev/generated/trusted/GeneratedTrustedSourceRuntimeController.java"));
        assertTrue(controller.contains("object-src 'none'"));
        assertTrue(controller.contains("frame-ancestors 'none'"));
        assertTrue(controller.contains("worker-src 'none'"));
        String html = Files.readString(out.resolve("src/main/resources/trusted-source/panel/user-admin-panel.html"));
        assertTrue(!html.matches("(?s).*<script(?![^>]*\\bsrc\\s*=)[^>]*>.*"));
        assertTrue(!html.contains("<style"));
    }

    @Test
    void productIntegratedBytecodeInspectorAcceptsGeneratedTrustedClassAndRejectsForbiddenOwners() throws Exception {
        Path modelRoot = Files.createTempDirectory("npdev-trusted-bytecode-model-");
        Path modelPath = modelRoot.resolve("model.json");
        Files.writeString(modelPath, "{}");
        Path procedure = modelRoot.resolve("procedure/CreateUsersProcedure.java");
        Files.createDirectories(procedure.getParent());
        Files.writeString(procedure, """
                import java.util.List;
                import java.util.Map;

                public final class CreateUsersProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) {
                        return Map.of("tenantId", ctx.tenantId(), "users", List.of());
                    }
                }
                """);
        Files.writeString(modelRoot.resolve("untrusted-extension-manifest.json"), generatedProcedureManifest(sha256(procedure)));

        Path out = Files.createTempDirectory("npdev-trusted-bytecode-out-");
        new UntrustedExtensionEmitter(new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(generatedProcedureModel(), modelPath);

        Path proofRoot = bytecodeIntegrationProofRoot();
        Path generatedClassRoot = proofRoot == null
                ? Files.createTempDirectory("npdev-trusted-bytecode-classes-")
                : proofRoot.resolve("generated-classes");
        Files.createDirectories(generatedClassRoot);
        compileJava(
                generatedClassRoot,
                out.resolve("src/main/java/com/npdev/generated/trusted/NPDevProcedureContext.java"),
                out.resolve("src/main/java/com/npdev/generated/trusted/CreateUsersProcedure.java")
        );
        Path generatedClass = generatedClassRoot.resolve("com/npdev/generated/trusted/CreateUsersProcedure.class");
        UntrustedExtensionBytecodeInspector inspector = new UntrustedExtensionBytecodeInspector();
        UntrustedExtensionBytecodeInspector.BytecodeInspectionResult generatedResult = inspector.inspect(generatedClass);
        assertTrue(generatedResult.passed(), generatedResult.violations().toString());

        Path unsafeRoot = proofRoot == null
                ? Files.createTempDirectory("npdev-trusted-bytecode-unsafe-")
                : proofRoot.resolve("unsafe-classes");
        Path unsafeSource = unsafeRoot.resolve("com/npdev/generated/trusted/UnsafeBytecodeProcedure.java");
        Files.createDirectories(unsafeSource.getParent());
        Files.writeString(unsafeSource, """
                package com.npdev.generated.trusted;

                import java.util.Map;

                public final class UnsafeBytecodeProcedure {
                    public Map<String, Object> execute(NPDevProcedureContext ctx) throws Exception {
                        new ProcessBuilder("sh", "-c", "id").start();
                        return Map.of();
                    }
                }
                """);
        compileJava(unsafeRoot, out.resolve("src/main/java/com/npdev/generated/trusted/NPDevProcedureContext.java"), unsafeSource);
        Path unsafeClass = unsafeRoot.resolve("com/npdev/generated/trusted/UnsafeBytecodeProcedure.class");
        UntrustedExtensionBytecodeInspector.BytecodeInspectionResult unsafeResult = inspector.inspect(unsafeClass);
        assertTrue(!unsafeResult.passed(), unsafeResult.violations().toString());
        writeBytecodeIntegrationProof(generatedClass, generatedResult, unsafeClass, unsafeResult);
    }

    @Test
    void parserBackedPanelSanitizerRejectsOrStripsMalformedBypassStyleHtml() throws Exception {
        assertPanelRejected("svg-onload", """
                <!doctype html>
                <html><body><svg><g onload="alert(1)"></g></svg></body></html>
                """);
        assertPanelRejected("javascript-url-with-entity", """
                <!doctype html>
                <html><body><a href="java&#x0D;script:alert(1)">Bad</a></body></html>
                """);
        assertPanelSanitized("script-src-bypass", """
                <!doctype html>
                <html><body><scr<script>ipt src="//example.com/x.js"></scr<script>ipt></body></html>
                """);
        assertPanelRejected("style-url-bypass", """
                <!doctype html>
                <html><head><style>body { background: url(//example.com/x.png); }</style></head><body></body></html>
                """);
    }

    @Test
    void manifestRejectsRelativePathTraversalOutsideSourceRoot() throws Exception {
        Path modelRoot = Files.createTempDirectory("npdev-trusted-source-traversal-");
        Path modelPath = modelRoot.resolve("model.json");
        Files.writeString(modelPath, "{}");
        Files.writeString(modelRoot.resolve("untrusted-extension-manifest.json"),
                panelManifestWithRelativePath("../outside.html", "0".repeat(64)));

        Path out = Files.createTempDirectory("npdev-trusted-source-traversal-out-");
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new UntrustedExtensionEmitter(new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(panelModel(), modelPath));
        assertTrue(error.getMessage().contains("Unsafe untrusted extension relative path"), error.getMessage());
    }

    @Test
    void manifestRejectsSymlinkThatResolvesOutsideSourceRoot() throws Exception {
        Path modelRoot = Files.createTempDirectory("npdev-trusted-source-symlink-");
        Path modelPath = modelRoot.resolve("model.json");
        Files.writeString(modelPath, "{}");
        Path outside = Files.createTempDirectory("npdev-trusted-source-symlink-outside-");
        Path secret = outside.resolve("secret-panel.html");
        Files.writeString(secret, "<!doctype html><html><body>secret</body></html>");

        Path linkedPanel = modelRoot.resolve("panel/user-admin-panel.html");
        Files.createDirectories(linkedPanel.getParent());
        try {
            Files.createSymbolicLink(linkedPanel, secret);
        } catch (IOException | UnsupportedOperationException e) {
            // Creating a symlink needs elevated privilege on some Windows configurations
            // (no Developer Mode). The containment check this test exists to prove still runs
            // wherever symlink creation is actually possible, including CI.
            return;
        }
        Files.writeString(modelRoot.resolve("untrusted-extension-manifest.json"), panelManifest(sha256(secret)));

        Path out = Files.createTempDirectory("npdev-trusted-source-symlink-out-");
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new UntrustedExtensionEmitter(new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(panelModel(), modelPath));
        assertTrue(error.getMessage().contains("symlink"), error.getMessage());
    }

    private static String panelManifestWithRelativePath(String relativePath, String hash) {
        return """
                {
                  "schemaVersion": "npdev-untrusted-extension-manifest.v1",
                  "scenarioId": "trusted-source-security-path-escape",
                  "policyVersion": "cp10",
                  "expectedOutcome": "fail",
                  "entries": [
                    {
                      "entryId": "panel-path-escape",
                      "kind": "panel",
                      "relativePath": "%s",
                      "language": "html+javascript",
                      "sha256": "%s",
                      "runtimeBinding": "panel:/users",
                      "requiredRole": "admin",
                      "tenantScoped": true
                    }
                  ]
                }
                """.formatted(relativePath, hash);
    }

    private static void assertProcedureRejected(String caseName, String source) throws Exception {
        Path modelRoot = Files.createTempDirectory("npdev-trusted-source-" + caseName + "-");
        Path modelPath = modelRoot.resolve("model.json");
        Files.writeString(modelPath, "{}");
        Path procedure = modelRoot.resolve("procedure/EscapeProcedure.java");
        Files.createDirectories(procedure.getParent());
        Files.writeString(procedure, source);
        Files.writeString(modelRoot.resolve("untrusted-extension-manifest.json"), procedureManifest(sha256(procedure)));

        Path out = Files.createTempDirectory("npdev-trusted-source-out-" + caseName + "-");
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new UntrustedExtensionEmitter(new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(procedureModel(), modelPath));
        assertTrue(error.getMessage().contains("Forbidden plugin Java source use"), error.getMessage());
    }

    private static void assertProcedureRejectedNaming(String caseName, String source, String expectedViolation) throws Exception {
        // a refusal whose message must name exactly this violation (so a control cannot pass for an unrelated reason)
        Path modelRoot = Files.createTempDirectory("npdev-trusted-source-" + caseName + "-");
        Path modelPath = modelRoot.resolve("model.json");
        Files.writeString(modelPath, "{}");
        Path procedure = modelRoot.resolve("procedure/EscapeProcedure.java");
        Files.createDirectories(procedure.getParent());
        Files.writeString(procedure, source);
        Files.writeString(modelRoot.resolve("untrusted-extension-manifest.json"), procedureManifest(sha256(procedure)));

        Path out = Files.createTempDirectory("npdev-trusted-source-out-" + caseName + "-");
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new UntrustedExtensionEmitter(new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(procedureModel(), modelPath));
        assertTrue(error.getMessage().contains(expectedViolation), error.getMessage());
    }

    private static void assertProcedureAccepted(String caseName, String source) throws Exception {
        Path modelRoot = Files.createTempDirectory("npdev-trusted-source-" + caseName + "-");
        Path modelPath = modelRoot.resolve("model.json");
        Files.writeString(modelPath, "{}");
        Path procedure = modelRoot.resolve("procedure/EscapeProcedure.java");
        Files.createDirectories(procedure.getParent());
        Files.writeString(procedure, source);
        Files.writeString(modelRoot.resolve("untrusted-extension-manifest.json"), procedureManifest(sha256(procedure)));

        Path out = Files.createTempDirectory("npdev-trusted-source-out-" + caseName + "-");
        new UntrustedExtensionEmitter(new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(procedureModel(), modelPath);
    }

    private static void assertPanelRejected(String caseName, String source) throws Exception {
        Path modelRoot = Files.createTempDirectory("npdev-trusted-panel-" + caseName + "-");
        Path modelPath = modelRoot.resolve("model.json");
        Files.writeString(modelPath, "{}");
        Path panel = modelRoot.resolve("panel/user-admin-panel.html");
        Files.createDirectories(panel.getParent());
        Files.writeString(panel, source);
        Files.writeString(modelRoot.resolve("untrusted-extension-manifest.json"), panelManifest(sha256(panel)));

        Path out = Files.createTempDirectory("npdev-trusted-panel-out-" + caseName + "-");
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new UntrustedExtensionEmitter(new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(panelModel(), modelPath));
        assertTrue(error.getMessage().contains("Forbidden panel source use"), error.getMessage());
    }

    private static void assertPanelSanitized(String caseName, String source) throws Exception {
        Path modelRoot = Files.createTempDirectory("npdev-trusted-panel-sanitize-" + caseName + "-");
        Path modelPath = modelRoot.resolve("model.json");
        Files.writeString(modelPath, "{}");
        Path panel = modelRoot.resolve("panel/user-admin-panel.html");
        Files.createDirectories(panel.getParent());
        Files.writeString(panel, source);
        Files.writeString(modelRoot.resolve("untrusted-extension-manifest.json"), panelManifest(sha256(panel)));

        Path out = Files.createTempDirectory("npdev-trusted-panel-sanitize-out-" + caseName + "-");
        new UntrustedExtensionEmitter(new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(panelModel(), modelPath);
        String html = Files.readString(out.resolve("src/main/resources/trusted-source/panel/user-admin-panel.html")).toLowerCase();
        assertTrue(!html.contains("javascript:"), html);
        assertTrue(!html.contains("onclick"), html);
        assertTrue(!html.contains("//example.com"), html);
        assertTrue(!html.matches("(?s).*<script(?![^>]*\\bsrc\\s*=)[^>]*>.*"), html);
    }

    private static CompiledModel procedureModel() {
        CompiledFlow procedure = new CompiledFlow("escape", null, null, List.of(), null, null, null, false, null, null, null, "ui", null, "", Map.of("untrustedExtensionEntrypoint", "procedure/EscapeProcedure.java"));
        return new CompiledModel(
                "trusted.source.security.procedure",
                "1.0.0",
                "1.0",
                Map.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(procedure),
                List.of(),
                List.of()
        );
    }

    private static CompiledModel generatedProcedureModel() {
        CompiledFlow procedure = new CompiledFlow("create-users", null, null, List.of(), null, null, null, false, null, null, null, "ui", null, "", Map.of("untrustedExtensionEntrypoint", "procedure/CreateUsersProcedure.java"));
        return new CompiledModel(
                "trusted.source.security.bytecode",
                "1.0.0",
                "1.0",
                Map.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(procedure),
                List.of(),
                List.of()
        );
    }

    private static CompiledModel panelModel() {
        CompiledPanel panel = new CompiledPanel(
                "user-admin-panel",
                "/users",
                "Users",
                List.of(),
                null,
                List.of(),
                "role:admin",
                "",
                List.of(),
                Map.of(),
                Map.of("untrustedExtensionEntrypoint", "panel/user-admin-panel.html"),
                null
        );
        return new CompiledModel(
                "trusted.source.security.panel",
                "1.0.0",
                "1.0",
                Map.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(panel)
        );
    }

    private static String procedureManifest(String procedureHash) {
        return """
                {
                  "schemaVersion": "npdev-untrusted-extension-manifest.v1",
                  "scenarioId": "trusted-source-security",
                  "policyVersion": "cp10",
                  "expectedOutcome": "fail",
                  "entries": [
                    {
                      "entryId": "procedure-escape",
                      "kind": "flow",
                      "relativePath": "procedure/EscapeProcedure.java",
                      "language": "java",
                      "sha256": "%s",
                      "runtimeBinding": "procedure:escape",
                      "className": "EscapeProcedure",
                      "method": "execute",
                      "requiredRole": "admin",
                      "tenantScoped": true
                    }
                  ]
                }
                """.formatted(procedureHash);
    }

    private static String generatedProcedureManifest(String procedureHash) {
        return """
                {
                  "schemaVersion": "npdev-untrusted-extension-manifest.v1",
                  "scenarioId": "trusted-source-security-bytecode",
                  "policyVersion": "cp10",
                  "expectedOutcome": "pass",
                  "entries": [
                    {
                      "entryId": "procedure-create-users",
                      "kind": "flow",
                      "relativePath": "procedure/CreateUsersProcedure.java",
                      "language": "java",
                      "sha256": "%s",
                      "runtimeBinding": "procedure:create-users",
                      "className": "CreateUsersProcedure",
                      "method": "execute",
                      "requiredRole": "admin",
                      "tenantScoped": true
                    }
                  ]
                }
                """.formatted(procedureHash);
    }

    private static String panelManifest(String panelHash) {
        return """
                {
                  "schemaVersion": "npdev-untrusted-extension-manifest.v1",
                  "scenarioId": "trusted-source-security",
                  "policyVersion": "cp10",
                  "expectedOutcome": "fail",
                  "entries": [
                    {
                      "entryId": "panel-user-admin",
                      "kind": "panel",
                      "relativePath": "panel/user-admin-panel.html",
                      "language": "html+javascript",
                      "sha256": "%s",
                      "runtimeBinding": "panel:/users",
                      "requiredRole": "admin",
                      "tenantScoped": true
                    }
                  ]
                }
                """.formatted(panelHash);
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(Files.readAllBytes(path)));
    }

    private static void compileJava(Path outputRoot, Path... sources) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertTrue(compiler != null, "JDK compiler is required");
        List<String> options = List.of("-encoding", "UTF-8", "-d", outputRoot.toString());
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(null, null, null)) {
            List<Path> sourceList = List.of(sources);
            boolean success = compiler.getTask(
                    null,
                    fileManager,
                    null,
                    options,
                    null,
                    fileManager.getJavaFileObjectsFromPaths(sourceList)
            ).call();
            assertTrue(success, "javac should compile trusted-source bytecode proof sources");
        }
    }

    private static void writeBytecodeIntegrationProof(
            Path generatedClass,
            UntrustedExtensionBytecodeInspector.BytecodeInspectionResult generatedResult,
            Path unsafeClass,
            UntrustedExtensionBytecodeInspector.BytecodeInspectionResult unsafeResult
    ) throws Exception {
        String proofPath = System.getenv("NPDEV_CP10_BYTECODE_INTEGRATION_PROOF_PATH");
        if (proofPath == null || proofPath.isBlank()) {
            return;
        }
        Path output = Path.of(proofPath);
        Files.createDirectories(output.getParent());
        List<String> violations = new ArrayList<>(unsafeResult.violations());
        String proof = """
                {
                  "schemaVersion": "npdev-trusted-source-bytecode-integration-proof.v1",
                  "generatedTrustedClass": "%s",
                  "generatedTrustedClassPassed": %s,
                  "unsafeTrustedClass": "%s",
                  "unsafeTrustedClassRejected": %s,
                  "unsafeViolationCount": %d,
                  "unsafeViolations": [%s]
                }
                """.formatted(
                slash(generatedClass),
                generatedResult.passed(),
                slash(unsafeClass),
                !unsafeResult.passed(),
                violations.size(),
                quotedJsonArray(violations)
        );
        Files.writeString(output, proof);
    }

    private static Path bytecodeIntegrationProofRoot() throws Exception {
        String proofDir = System.getenv("NPDEV_CP10_BYTECODE_INTEGRATION_DIR");
        if (proofDir == null || proofDir.isBlank()) {
            return null;
        }
        Path root = Path.of(proofDir);
        Files.createDirectories(root);
        return root;
    }

    private static String quotedJsonArray(List<String> values) {
        return values.stream()
                .map(value -> "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
                .reduce((left, right) -> left + ", " + right)
                .orElse("");
    }

    private static String slash(Path path) {
        return path.toString().replace("\\", "/").replace("\"", "\\\"");
    }
}
