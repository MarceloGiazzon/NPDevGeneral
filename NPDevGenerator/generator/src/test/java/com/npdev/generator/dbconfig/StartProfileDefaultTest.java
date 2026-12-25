package com.npdev.generator.dbconfig;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** REG-392: with no declared profile an app starts on its own database, and a run in memory says so first. */
class StartProfileDefaultTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static Path emitOps(Path tempDir, boolean inMemory, String declaredProfile) throws Exception {
        Path appDir = Files.createDirectories(tempDir.resolve("src").resolve("reg392-app"));
        Files.writeString(appDir.resolve("manifest.json"), "{\"id\": \"reg392-app\", \"title\": \"reg392-app\"}\n");
        Path definition = appDir.resolve("db.definition.json");
        Files.writeString(definition, inMemory ? """
                {
                  "database": { "engine": "InMemory", "createInternalTables": true, "createBusinessTables": true },
                  "schemaLifecycle": { "strategy": "Ephemeral", "allowDestructiveRecreate": true,
                                        "destructiveRecreateConfirmation": "I_UNDERSTAND_INMEMORY_DATA_IS_EPHEMERAL",
                                        "scope": "NpdevOwnedLogicalStoresOnly" }
                }
                """ : """
                {
                  "database": { "engine": "H2Local", "username": "sa", "password": "",
                                 "createInternalTables": true, "createBusinessTables": true },
                  "schemaLifecycle": { "strategy": "KeepExistingIfCompatible", "allowDestructiveRecreate": false,
                                        "destructiveRecreateConfirmation": "", "scope": "NpdevOwnedTablesOnly" }
                }
                """);
        GeneratedDatabasePlan plan = new UserDatabaseDefinitionLoader().load(definition, null);
        JsonNode config = declaredProfile == null ? null
                : JSON.readTree("{\"runtime\": {\"springProfile\": \"" + declaredProfile + "\"}}");
        Path appRoot = Files.createDirectories(tempDir.resolve("FinalApp"));
        return new OperationalRunbookEmitter().emit(null, config, appRoot, plan);
    }

    private static String planProfile(Path ops) throws Exception {
        return JSON.readTree(Files.readString(ops.resolve("resolved-db-plan.json"))).path("defaultSpringProfiles").asText();
    }

    @Test
    void anAppWithItsOwnDatabaseStartsOnIt(@TempDir Path tempDir) throws Exception {
        Path ops = emitOps(tempDir, false, null);
        assertEquals("dev,trial", planProfile(ops));
        String posix = Files.readString(ops.resolve("start-app.sh"));
        assertTrue(posix.contains("PROFILE=\"${1:-dev,trial}\""), posix);
        assertTrue(posix.contains("npdev_in_memory_notice \"$PROFILE\" true"), posix);
    }

    @Test
    void anAppWithoutADatabaseKeepsStep0(@TempDir Path tempDir) throws Exception {
        Path ops = emitOps(tempDir, true, null);
        assertEquals("dev,step0,trial", planProfile(ops));
        assertTrue(Files.readString(ops.resolve("start-app.sh")).contains("npdev_in_memory_notice \"$PROFILE\" false"));
    }

    @Test
    void aDeclaredProfileIsKept(@TempDir Path tempDir) throws Exception {
        assertEquals("dev,step0,trial", planProfile(emitOps(tempDir, false, "dev,step0,trial")));
    }

    /** A rebuild wipes _ops/ and keeps secrets/; only the key's hash is stored, so the file must stay in secrets/. */
    @Test
    void theStartScriptsLeaveTheSuperUserKeyInSecrets(@TempDir Path tempDir) throws Exception {
        Path ops = emitOps(tempDir, false, null);
        for (String[] launcher : new String[][] {
                {"Start-App.ps1", "secrets\\SUPER_USER_KEY.txt", "Move-Item"},
                {"start-app.sh", "secrets/SUPER_USER_KEY.txt", "mv -f \"$KEY_FILE"}}) {
            String script = Files.readString(ops.resolve(launcher[0]));
            assertTrue(script.contains(launcher[1]), launcher[0] + " does not say where the key is: " + script);
            assertFalse(script.contains(launcher[2]), launcher[0] + " still moves the key: " + script);
        }
    }

    @Test
    void everyLauncherGivesTheNoticeBeforeItStartsJava(@TempDir Path tempDir) throws Exception {
        Path ops = emitOps(tempDir, false, null);
        for (String[] launcher : new String[][] {
                {"Start-App.ps1", "Write-NpdevInMemoryNotice -Profiles", "Start-Process -FilePath 'java'"},
                {"Run-FinalApp.ps1", "Write-NpdevInMemoryNotice -Profiles", "java -jar"},
                {"start-app.sh", "npdev_in_memory_notice \"$PROFILE\"", "nohup java -jar"},
                {"run-final-app.sh", "npdev_in_memory_notice \"$PROFILE\"", "\njava -jar"}}) {
            String script = Files.readString(ops.resolve(launcher[0]));
            assertFalse(script.contains("__NPDEV_"), launcher[0] + " kept an unfilled token");
            int notice = script.indexOf(launcher[1]);
            assertTrue(notice > 0 && notice < script.indexOf(launcher[2], notice), launcher[0] + ": " + script);
        }
    }
}
