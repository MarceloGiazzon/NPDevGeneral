package com.npdev.generator.assembly;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.npdev.generator.testsupport.WorkspaceRootLocator;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The pre-drop snapshot is the only recovery copy of what a destructive schema change deleted, so it
 * has to sit in a directory that regenerating the app does not delete. The path lives in RuntimeHost
 * and the spared lists live here and in two PowerShell build scripts, none of which can see each
 * other, so this reads them as source.
 */
final class SchemaSnapshotDirectoryIsSparedContractTest {

    private static final Path SNAPSHOT_WRITER = Path.of(
            "NPDevRuntimeHost", "runtimehost-core", "src", "main", "java", "com", "finalexec", "db",
            "SchemaDropSnapshotWriter.java");
    private static final Pattern SNAPSHOT_BASE = Pattern.compile("SNAPSHOT_BASE\\s*=\\s*Paths\\.get\\(\\s*\"([^\"]+)\"");

    @Test
    @DisplayName("the pre-drop schema snapshot is written under a directory every regeneration seam spares")
    void snapshotBaseStaysInsideASparedDirectory() throws Exception {
        Path root = WorkspaceRootLocator.resolveWorkspaceRoot();
        Matcher declared = SNAPSHOT_BASE.matcher(Files.readString(root.resolve(SNAPSHOT_WRITER)));
        assertTrue(declared.find(), "no SNAPSHOT_BASE = Paths.get(\"...\") in " + SNAPSHOT_WRITER
                + " -- if its shape changed, update this test");
        String topDirectory = declared.group(1).split("/")[0];

        var spared = FinalAppAssembler.class.getDeclaredField("PRESERVED_APP_DIRECTORIES");
        spared.setAccessible(true);
        assertTrue(((java.util.Set<?>) spared.get(null)).contains(topDirectory),
                "snapshots are written under '" + topDirectory + "', which FinalAppAssembler deletes on "
                        + "regeneration (it spares " + spared.get(null) + ")");

        for (String script : new String[] {"Build-NpdevApp.ps1", "Build-ClaudeApp.ps1"}) {
            assertSparedByScript(root.resolve("scripts").resolve("appgen").resolve(script), topDirectory);
        }
    }

    @Test
    @DisplayName("both build scripts spare exactly what FinalAppAssembler spares")
    void buildScriptsSpareTheSameNames() throws Exception {
        var spared = FinalAppAssembler.class.getDeclaredField("PRESERVED_APP_DIRECTORIES");
        spared.setAccessible(true);
        Path scripts = WorkspaceRootLocator.resolveWorkspaceRoot().resolve("scripts").resolve("appgen");
        for (String script : new String[] {"Build-NpdevApp.ps1", "Build-ClaudeApp.ps1"}) {
            Matcher list = Pattern.compile("\\$SparedInsideApp\\s*=\\s*@\\(([^)]*)\\)")
                    .matcher(Files.readString(scripts.resolve(script)));
            assertTrue(list.find(), "no $SparedInsideApp list in " + script);
            var names = new java.util.HashSet<String>();
            for (String name : list.group(1).split(",")) {
                names.add(name.trim().replace("'", ""));
            }
            assertEquals(spared.get(null), names, script);
        }
    }

    private static void assertSparedByScript(Path script, String directory) throws IOException {
        Matcher list = Pattern.compile("\\$SparedInsideApp\\s*=\\s*@\\(([^)]*)\\)").matcher(Files.readString(script));
        assertTrue(list.find(), "no $SparedInsideApp list in " + script);
        assertTrue(list.group(1).contains("'" + directory + "'"),
                script.getFileName() + " does not spare '" + directory + "', where schema snapshots are written");
    }
}
