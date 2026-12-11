package com.finalexec.npdev.service.pluginipc;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S3.2 -- the flow-code manifest is the list of what the sandboxed child may load for a flow, so a malformed or
 * over-reaching entry must fail the load, never be skipped or half-honoured. Every rejection is paired with the accepted
 * entry it differs from by one thing.
 */
class FlowCodeRefManifestLoaderTest {

    private static final String PREFIX = "com.npdev.generated.trusted.";
    private static final String VALID_ENTRY = """
            {"capability":"generated.action.a","className":"com.npdev.generated.trusted.A","method":"execute",
             "contextInterface":"com.npdev.generated.trusted.NPDevProcedureContext",
             "allowedClasses":["com.npdev.generated.trusted.Helper","com.npdev.generated.trusted.Outer$Nested"]}""";

    @TempDir
    Path tempRoot;

    @Test
    void noResourceMeansNoFlowCode() throws Exception {
        assertTrue(loaderOver(null).load().byCapability().isEmpty());
    }

    @Test
    void anEntryIsParsedAndItsClassAndContextInterfaceAreAlwaysAllowedEvenIfUnlisted() throws Exception {
        FlowCodeRefManifest manifest = loaderOver("{\"flowCode\":[" + VALID_ENTRY + "]}").load();

        FlowCodeRefManifest.Entry entry = manifest.entryForCapability("generated.action.a").orElseThrow();
        assertEquals(PREFIX + "A", entry.className());
        assertEquals("execute", entry.method());
        assertEquals(Set.of(PREFIX + "A", PREFIX + "NPDevProcedureContext", PREFIX + "Helper", PREFIX + "Outer$Nested"),
                entry.allowedClasses());
    }

    @Test
    void aCapabilityIsMatchedExactlyNeverByPattern() throws Exception {
        FlowCodeRefManifest manifest = loaderOver("{\"flowCode\":[" + VALID_ENTRY + "]}").load();

        assertTrue(manifest.entryForCapability("generated.action.a").isPresent());
        assertTrue(manifest.entryForCapability("generated.action.A").isEmpty());
        assertTrue(manifest.entryForCapability("generated.action.").isEmpty());
        assertTrue(manifest.entryForCapability(null).isEmpty());
    }

    @Test
    void anEntryNamingAClassOutsideTheTrustedPackageFailsTheLoad() throws Exception {
        for (String outside : new String[] {
                "java.io.File", "com.finalexec.config.ModelHolder", "com.npdev.generated.runtime.KernelFacade",
                "com.npdev.generated.plugin.Anything", "com.npdev.kernel.CapabilityCall", "com.npdev.generated.trusted.",
                "com.npdev.generated.trusted..X", "com.npdev.generated.trusted.X Y", "com.npdev.generated.trusted/X"}) {
            String entry = VALID_ENTRY.replace("\"com.npdev.generated.trusted.A\"", "\"" + outside + "\"");
            IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> loaderOver("{\"flowCode\":[" + entry + "]}").load(), outside);
            assertTrue(refused.getMessage().contains("className"), refused.getMessage());
        }
    }

    @Test
    void anAllowedClassOrContextInterfaceOutsideTheTrustedPackageFailsTheLoad() throws Exception {
        String extra = VALID_ENTRY.replace("com.npdev.generated.trusted.Helper", "java.lang.Runtime");
        String context = VALID_ENTRY.replace("com.npdev.generated.trusted.NPDevProcedureContext", "java.net.Socket");

        assertThrows(IllegalStateException.class, () -> loaderOver("{\"flowCode\":[" + extra + "]}").load());
        assertThrows(IllegalStateException.class, () -> loaderOver("{\"flowCode\":[" + context + "]}").load());
    }

    @Test
    void aMissingOrNonIdentifierMethodAndAMissingCapabilityFailTheLoad() throws Exception {
        for (String broken : new String[] {
                VALID_ENTRY.replace("\"method\":\"execute\",", ""),
                VALID_ENTRY.replace("\"execute\"", "\"exe cute\""),
                VALID_ENTRY.replace("\"execute\"", "\"1execute\""),
                VALID_ENTRY.replace("\"capability\":\"generated.action.a\",", "")}) {
            assertThrows(IllegalStateException.class, () -> loaderOver("{\"flowCode\":[" + broken + "]}").load(), broken);
        }
    }

    @Test
    void theSameCapabilityListedTwiceFailsTheLoadInsteadOfOneSilentlyWinning() throws Exception {
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> loaderOver("{\"flowCode\":[" + VALID_ENTRY + "," + VALID_ENTRY + "]}").load());

        assertTrue(refused.getMessage().contains("generated.action.a"), refused.getMessage());
    }

    private FlowCodeRefManifestLoader loaderOver(String json) throws Exception {
        if (json != null) {
            Path dir = tempRoot.resolve("npdev/plugin-runtime");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("flow-code-refs.json"), json, StandardCharsets.UTF_8);
        }
        return new FlowCodeRefManifestLoader(new ObjectMapper(),
                new URLClassLoader(new URL[] {tempRoot.toUri().toURL()}, ClassLoader.getPlatformClassLoader()));
    }
}
