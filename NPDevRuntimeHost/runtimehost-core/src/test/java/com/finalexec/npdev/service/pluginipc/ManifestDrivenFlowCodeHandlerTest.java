package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityErrorKind;
import com.npdev.kernel.CapabilityResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S3.2 -- the child side of a sandboxed flow: {@link ManifestDrivenFlowCodeHandler} runs a flow's author class
 * against a Proxy context whose only power is the host. The host is a REAL fake on the real frame codec (piped streams): every
 * callback frame the child sends is recorded and answered, so what is asserted about a callback is what a real host would see.
 * Each refusal sits next to a positive control that runs the same path successfully, so a green refusal cannot be a green for
 * the wrong reason (a manifest that never loaded would fail every test the same way).
 */
class ManifestDrivenFlowCodeHandlerTest {

    private static final String FIXTURES = "com.npdev.generated.trusted.FlowCodeFixtures$";
    private static final String CONTEXT = "com.npdev.generated.trusted.NPDevProcedureContext";

    @TempDir
    Path tempRoot;

    private ClassLoader originalContextClassLoader;
    private FakeHost host;

    @BeforeEach
    void captureClassLoader() {
        originalContextClassLoader = Thread.currentThread().getContextClassLoader();
    }

    @AfterEach
    void restoreAndClose() throws Exception {
        Thread.currentThread().setContextClassLoader(originalContextClassLoader);
        if (host != null) {
            host.close();
        }
    }

    @Test
    void anAuthorClassRunsAgainstAProxyContextAndItsSaveBecomesAHostCallback() throws Exception {
        manifest(entry("generated.action.saveProduct", "SaveProduct", "execute", CONTEXT));
        host = new FakeHost(callback -> PluginIpcFrame.ResponseFrame.success(callback.callbackId(), callback.args().get(1)));

        CapabilityResult result = handler().invoke(call("generated.action.saveProduct"), Map.of());

        assertTrue(result.ok(), String.valueOf(result));
        Map<?, ?> value = assertInstanceOf(Map.class, result.value());
        assertEquals(1, value.get("createdCount"));
        assertEquals("user-1", value.get("actorId"));
        assertEquals(1, host.callbacks.size(), "exactly one save must reach the host");
        PluginIpcFrame.CallbackFrame callback = host.callbacks.get(0);
        assertEquals("flow-ctx", callback.capability());
        assertEquals("saveMany", callback.operation());
        assertEquals("Produto", callback.args().get(0));
        assertEquals(List.of(Map.of("id", "p-1", "nome", "Caneta")), callback.args().get(1));
    }

    @Test
    void positiveControlTheSnapshotIsExactlyWhatTheHostSentAndNothingIsCalledBack() throws Exception {
        manifest(entry("generated.action.echo", "EchoSnapshot", "execute", CONTEXT));
        host = new FakeHost(callback -> PluginIpcFrame.ResponseFrame.success(callback.callbackId(), List.of()));

        CapabilityResult result = handler().invoke(call("generated.action.echo"), Map.of());

        assertTrue(result.ok(), String.valueOf(result));
        assertEquals(Map.of("tenantId", "acme", "actorId", "user-1"), result.value());
        assertTrue(host.callbacks.isEmpty(), "reading the snapshot must never cost a round trip");
    }

    @Test
    void javaTimeSetsAndOptionalsCrossTheWireAsPlainJson() throws Exception {
        manifest(entry("generated.action.wire", "WireTypes", "execute", CONTEXT));
        host = new FakeHost(callback -> PluginIpcFrame.ResponseFrame.success(callback.callbackId(), List.of()));

        CapabilityResult result = handler().invoke(call("generated.action.wire"), Map.of());

        assertTrue(result.ok(), String.valueOf(result));
        Map<?, ?> value = assertInstanceOf(Map.class, result.value());
        assertEquals("2026-12-10T10:15:30Z", value.get("at"));
        assertEquals("2026-12-10T10:15:30", value.get("localAt"));
        assertEquals(List.of("a", "b"), value.get("tags"));
        assertEquals("x", value.get("maybe"));
        assertNull(value.get("none"));
        assertTrue(PluginIpcJsonSafeValues.isJsonSafe(result.value()), "what leaves the child must be wire-safe");
    }

    @Test
    void aValueThatCannotCrossTheWireIsAClearFailureNotAWorkerCrash() throws Exception {
        manifest(entry("generated.action.bad", "ReturnsNotWireSafe", "execute", CONTEXT));
        host = new FakeHost(callback -> PluginIpcFrame.ResponseFrame.success(callback.callbackId(), List.of()));

        CapabilityResult result = handler().invoke(call("generated.action.bad"), Map.of());

        assertFalse(result.ok());
        assertEquals(ManifestDrivenFlowCodeHandler.VALUE_NOT_WIRE_SAFE, result.error().code(), String.valueOf(result));
        assertEquals(CapabilityErrorKind.PERMANENT, result.error().kind());
        assertTrue(result.error().message().contains("flow-code.result.bad"), "the path must name the field: " + result.error().message());
        assertTrue(result.error().message().contains("java.lang.Object"), "and the offending type: " + result.error().message());
    }

    @Test
    void aValueTheAuthorSendsInACallbackThatIsNotWireSafeIsTheSameClearFailureAndNothingReachesTheHost() throws Exception {
        manifest(entry("generated.action.badsave", "SavesNotWireSafe", "execute", CONTEXT));
        host = new FakeHost(callback -> PluginIpcFrame.ResponseFrame.success(callback.callbackId(), List.of()));

        CapabilityResult result = handler().invoke(call("generated.action.badsave"), Map.of());

        assertFalse(result.ok());
        assertEquals(ManifestDrivenFlowCodeHandler.VALUE_NOT_WIRE_SAFE, result.error().code(), String.valueOf(result));
        assertTrue(host.callbacks.isEmpty(), "a record that cannot be sent must not be half-sent");
    }

    @Test
    void theAuthorsOwnExceptionIsAPermanentFailureCarryingItsType() throws Exception {
        manifest(entry("generated.action.throws", "Throws", "execute", CONTEXT));
        host = new FakeHost(callback -> PluginIpcFrame.ResponseFrame.success(callback.callbackId(), List.of()));

        CapabilityResult result = handler().invoke(call("generated.action.throws"), Map.of());

        assertFalse(result.ok());
        assertEquals(ManifestDrivenFlowCodeHandler.FAILED, result.error().code());
        assertEquals("boom", result.error().message());
        assertEquals(CapabilityErrorKind.PERMANENT, result.error().kind());
        assertEquals("java.lang.IllegalStateException", result.error().details().get("exceptionType"));
    }

    @Test
    void anAuthorExceptionWithABlankMessageIsStillReportedNotThrownInsideTheWorker() throws Exception {
        // Found by FlowCodeOutcomeTest (S3.4): CapabilityError refuses a blank message, so building this failure used to
        // throw IllegalArgumentException out of the handler instead of reporting the author's exception.
        manifest(entry("generated.action.throwsBlank", "ThrowsBlank", "execute", CONTEXT));
        host = new FakeHost(callback -> PluginIpcFrame.ResponseFrame.success(callback.callbackId(), List.of()));

        CapabilityResult result = handler().invoke(call("generated.action.throwsBlank"), Map.of());

        assertFalse(result.ok());
        assertEquals(ManifestDrivenFlowCodeHandler.FAILED, result.error().code());
        assertEquals("java.lang.IllegalStateException", result.error().message());
        assertEquals("java.lang.IllegalStateException", result.error().details().get("exceptionType"));
    }

    @Test
    void aHostRefusalOfASaveReachesTheAuthorAsAnExceptionAndEndsTheCallAsAFailure() throws Exception {
        manifest(entry("generated.action.saveProduct", "SaveProduct", "execute", CONTEXT));
        host = new FakeHost(callback -> PluginIpcFrame.ResponseFrame.failure(
                callback.callbackId(), "FLOW_CTX_CONCEPT_NOT_ALLOWED", "Produto is not an affected concept", "PERMANENT", Map.of()));

        CapabilityResult result = handler().invoke(call("generated.action.saveProduct"), Map.of());

        assertFalse(result.ok());
        assertEquals(ManifestDrivenFlowCodeHandler.FAILED, result.error().code());
        assertTrue(result.error().message().contains("FLOW_CTX_CONCEPT_NOT_ALLOWED"), result.error().message());
        assertEquals(1, host.callbacks.size(), "the author asked once, was refused, and that was the end of it");
    }

    @Test
    void aContextMethodTheHostDoesNotServeIsRefusedNotGuessedAt() throws Exception {
        manifest(entry("generated.action.wide", "UsesAMethodTheHostDoesNotServe", "execute",
                "com.npdev.generated.trusted.FlowCodeFixtures$WiderContext"));
        host = new FakeHost(callback -> PluginIpcFrame.ResponseFrame.success(callback.callbackId(), List.of()));

        CapabilityResult result = handler().invoke(call("generated.action.wide"), Map.of());

        assertFalse(result.ok());
        assertEquals(ManifestDrivenFlowCodeHandler.FAILED, result.error().code(), String.valueOf(result));
        assertEquals("java.lang.UnsupportedOperationException", result.error().details().get("exceptionType"));
        assertTrue(host.callbacks.isEmpty(), "an unknown method must never become a host call");
    }

    @Test
    void aPackagePrivateAuthorClassAndMethodStillRun() throws Exception {
        manifest(entry("generated.action.hidden", "Hidden", "execute", CONTEXT));
        host = new FakeHost(callback -> PluginIpcFrame.ResponseFrame.success(callback.callbackId(), List.of()));

        CapabilityResult result = handler().invoke(call("generated.action.hidden"), Map.of());

        assertTrue(result.ok(), String.valueOf(result));
        assertEquals(Map.of("hidden", true), result.value());
    }

    @Test
    void aNullReturnIsAnEmptyResultButANonMapReturnIsRefused() throws Exception {
        manifest(entry("generated.action.null", "ReturnsNull", "execute", CONTEXT),
                entry("generated.action.string", "ReturnsString", "execute", CONTEXT));
        host = new FakeHost(callback -> PluginIpcFrame.ResponseFrame.success(callback.callbackId(), List.of()));

        CapabilityResult nullResult = handler().invoke(call("generated.action.null"), Map.of());
        CapabilityResult stringResult = handler().invoke(call("generated.action.string"), Map.of());

        assertTrue(nullResult.ok(), String.valueOf(nullResult));
        assertEquals(Map.of(), nullResult.value());
        assertFalse(stringResult.ok());
        assertEquals(ManifestDrivenFlowCodeHandler.RESULT_INVALID, stringResult.error().code(), String.valueOf(stringResult));
    }

    @Test
    void aMissingMethodIsADispatchErrorNotACrash() throws Exception {
        manifest(entry("generated.action.nomethod", "EchoSnapshot", "doesNotExist", CONTEXT));
        host = new FakeHost(callback -> PluginIpcFrame.ResponseFrame.success(callback.callbackId(), List.of()));

        CapabilityResult result = handler().invoke(call("generated.action.nomethod"), Map.of());

        assertFalse(result.ok());
        assertEquals(ManifestDrivenFlowCodeHandler.DISPATCH_ERROR, result.error().code(), String.valueOf(result));
    }

    @Test
    void anUnknownCapabilityAndACallWithoutASnapshotAreRefusedWhileTheKnownOneRuns() throws Exception {
        manifest(entry("generated.action.echo", "EchoSnapshot", "execute", CONTEXT));
        host = new FakeHost(callback -> PluginIpcFrame.ResponseFrame.success(callback.callbackId(), List.of()));

        CapabilityResult unknown = handler().invoke(call("generated.action.nope"), Map.of());
        CapabilityResult noSnapshot = handler().invoke(new CapabilityCall(
                "generated.action.echo", "generatedAction", "flow-code", "execute", List.of()), Map.of());
        CapabilityResult known = handler().invoke(call("generated.action.echo"), Map.of());

        assertEquals(ManifestDrivenFlowCodeHandler.REF_NOT_FOUND, unknown.error().code(), String.valueOf(unknown));
        assertEquals(ManifestDrivenFlowCodeHandler.SNAPSHOT_INVALID, noSnapshot.error().code(), String.valueOf(noSnapshot));
        assertTrue(known.ok(), "the same manifest must still serve the listed capability: " + known);
    }

    @Test
    void aManifestThatListsAClassOutsideTheTrustedPackageFailsTheWholeCallClosed() throws Exception {
        writeRawManifest("""
                {"flowCode":[{"capability":"generated.action.evil","className":"java.io.File","method":"execute",
                              "contextInterface":"%s","allowedClasses":[]}]}
                """.formatted(CONTEXT));
        host = new FakeHost(callback -> PluginIpcFrame.ResponseFrame.success(callback.callbackId(), List.of()));

        CapabilityResult result = handler().invoke(call("generated.action.evil"), Map.of());

        assertFalse(result.ok());
        assertEquals(ManifestDrivenFlowCodeHandler.MANIFEST_INVALID, result.error().code(), String.valueOf(result));
        assertTrue(result.error().message().contains("java.io.File"), result.error().message());
    }

    // ---------------------------------------------------------------- harness

    private ManifestDrivenFlowCodeHandler handler() {
        return new ManifestDrivenFlowCodeHandler(host.client());
    }

    private static CapabilityCall call(String capability) {
        return new CapabilityCall(capability, "generatedAction", ManifestDrivenFlowCodeHandler.ADAPTER_ID, "execute",
                List.of(Map.of("tenantId", "acme", "actorId", "user-1")));
    }

    private static String entry(String capability, String nestedClass, String method, String contextInterface) {
        return """
                {"capability":"%s","className":"%s%s","method":"%s","contextInterface":"%s","allowedClasses":[]}"""
                .formatted(capability, FIXTURES, nestedClass, method, contextInterface);
    }

    private void manifest(String... entries) throws Exception {
        writeRawManifest("{\"flowCode\":[" + String.join(",", entries) + "]}");
    }

    private void writeRawManifest(String json) throws Exception {
        Path dir = tempRoot.resolve("npdev/plugin-runtime");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("flow-code-refs.json"), json, StandardCharsets.UTF_8);
        // Isolated from the real classpath (platform parent): a flow-code-refs.json that happens to sit on the test
        // classpath for the real-child test must not shadow, or be shadowed by, the fixture manifest of this test.
        Thread.currentThread().setContextClassLoader(
                new URLClassLoader(new URL[] {tempRoot.toUri().toURL()}, ClassLoader.getPlatformClassLoader()));
    }

    /**
     * The host end of the wire, on the real frame codec: records every callback the child sends and answers it. Pipes are
     * large enough that no frame here can block a writer.
     */
    private static final class FakeHost implements AutoCloseable {

        final List<PluginIpcFrame.CallbackFrame> callbacks = new CopyOnWriteArrayList<>();
        private final PipedInputStream childIn = new PipedInputStream(1 << 16);
        private final PipedOutputStream toChild;
        private final PipedInputStream hostIn = new PipedInputStream(1 << 16);
        private final PipedOutputStream childOut;
        private final Function<PluginIpcFrame.CallbackFrame, PluginIpcFrame.ResponseFrame> answer;
        private final Thread thread;

        FakeHost(Function<PluginIpcFrame.CallbackFrame, PluginIpcFrame.ResponseFrame> answer) throws IOException {
            this.answer = answer;
            this.toChild = new PipedOutputStream(childIn);
            this.childOut = new PipedOutputStream(hostIn);
            this.thread = new Thread(this::serve, "fake-flow-code-host");
            this.thread.setDaemon(true);
            this.thread.start();
        }

        PluginIpcCallbackClient client() {
            return new PluginIpcCallbackClient("req-1", childIn, childOut);
        }

        private void serve() {
            try {
                while (true) {
                    PluginIpcFrame frame = PluginIpcFrameCodec.readFrame(hostIn);
                    if (frame == null) {
                        return;
                    }
                    if (frame instanceof PluginIpcFrame.CallbackFrame callback) {
                        callbacks.add(callback);
                        PluginIpcFrameCodec.writeResponse(toChild, answer.apply(callback));
                    }
                }
            } catch (IOException ignoredBecauseTheTestEnded) {
                // the pipes are closed when the test ends
            }
        }

        @Override
        public void close() throws Exception {
            childOut.close();
            thread.join(5000);
            toChild.close();
        }
    }
}
