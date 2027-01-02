package com.npdev.generator.emitters;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A flow's class is a file in the generator's own package: its name may not write over another file there. */
class UntrustedExtensionFlowNameTest {

    @TempDir
    Path sourceRoot;

    @Test
    void aNameOfTheGeneratorsOwnIsRefusedWhateverTheCase() {
        for (String name : List.of("GeneratedActionRegistry", "generatedtrustedsourceruntimecontroller",
                "NPDevProcedureContext")) {
            IllegalStateException refused = assertThrows(IllegalStateException.class, () -> read(name), name);
            assertTrue(refused.getMessage().contains("may not start with"), refused.getMessage());
        }
    }

    @Test
    void twoFlowsMayNotDeclareTheSameClass() {
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> read("PlanFlow", "planflow"));
        assertTrue(refused.getMessage().contains("declared twice"), refused.getMessage());
    }

    @Test
    void ordinaryNamesAreRead() throws Exception {
        assertEquals(2, read("PlanFlow", "SaveLabelFlow"));
    }

    private int read(String... classNames) throws Exception {
        List<String> entries = new ArrayList<>();
        for (int i = 0; i < classNames.length; i++) {
            String relative = "flow/F" + i + ".java";
            Files.createDirectories(sourceRoot.resolve("flow"));
            Files.writeString(sourceRoot.resolve(relative), "public final class F" + i + " {\n}\n");
            entries.add("{\"entryId\":\"e" + i + "\",\"kind\":\"flow\",\"relativePath\":\"" + relative
                    + "\",\"language\":\"java\",\"sha256\":\"" + "0".repeat(64) + "\",\"className\":\"" + classNames[i]
                    + "\",\"requiredRole\":\"admin\"}");
        }
        Path manifest = sourceRoot.resolve("untrusted-extension-manifest.json");
        Files.writeString(manifest, "{\"schemaVersion\":\"npdev-untrusted-extension-manifest.v1\",\"entries\":["
                + String.join(",", entries) + "]}");
        return UntrustedExtensionManifest.readManifest(manifest, sourceRoot).size();
    }
}
