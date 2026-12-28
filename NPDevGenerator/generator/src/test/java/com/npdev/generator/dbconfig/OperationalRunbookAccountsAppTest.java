package com.npdev.generator.dbconfig;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An app configured with {@code auth.mode=jwt} signs people in with accounts: its launchers make no API key, and they
 * say which file holds the first username and password. An API-key app's launchers do what they did.
 */
class OperationalRunbookAccountsAppTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> LAUNCHERS =
            List.of("Start-App.ps1", "Run-FinalApp.ps1", "start-app.sh", "run-final-app.sh");

    private static Path emitOps(Path tempDir, String authMode) throws Exception {
        Path appDir = Files.createDirectories(tempDir.resolve("src").resolve("accounts-app"));
        Files.writeString(appDir.resolve("manifest.json"), "{\"id\": \"accounts-app\", \"title\": \"accounts-app\"}\n");
        Path definition = appDir.resolve("db.definition.json");
        Files.writeString(definition, """
                {
                  "database": { "engine": "H2Local", "username": "sa", "password": "",
                                 "createInternalTables": true, "createBusinessTables": true },
                  "schemaLifecycle": { "strategy": "KeepExistingIfCompatible", "allowDestructiveRecreate": false,
                                        "destructiveRecreateConfirmation": "", "scope": "NpdevOwnedTablesOnly" }
                }
                """);
        GeneratedDatabasePlan plan = new UserDatabaseDefinitionLoader().load(definition, null);
        JsonNode config = authMode == null ? null
                : JSON.readTree("{\"defaults\": {\"auth.mode\": \"" + authMode + "\"}}");
        return new OperationalRunbookEmitter().emit(
                null, config, Files.createDirectories(tempDir.resolve("FinalApp")), plan);
    }

    private static String read(Path ops, String name) throws IOException {
        return Files.readString(ops.resolve(name));
    }

    @Test
    void aJwtAppMakesNoApiKeyAndSaysWhereThePasswordIs(@TempDir Path tempDir) throws Exception {
        Path ops = emitOps(tempDir, "jwt");

        assertEquals("jwt", JSON.readTree(read(ops, "resolved-db-plan.json")).path("authMode").asText());
        for (String launcher : LAUNCHERS) {
            String script = read(ops, launcher);
            assertTrue(script.contains("FIRST_ADMIN.txt"), launcher + " does not say where the password is");
            assertFalse(script.contains("__NPDEV_"), launcher + " kept an unfilled token");
            boolean guarded = launcher.endsWith(".ps1")
                    ? script.contains("if ($plan.authMode -ne 'jwt') { Ensure-NpdevApiKey -AppRoot $appRoot }")
                    : script.contains("if [ \"jwt\" != \"jwt\" ]; then ensure_npdev_api_key \"$APP_ROOT\"; fi");
            assertTrue(guarded, launcher + " still makes an API key for a jwt app");
        }
        assertTrue(read(ops, "start-app.sh").contains("cd \"$APP_ROOT\""), "secrets/ is looked up in the app folder");
        assertTrue(read(ops, "Smoke-Test.ps1").contains("/api/auth/login"));
        assertTrue(read(ops, "smoke-test.sh").contains("/api/auth/login"));
        // the password must not reach a proxy, which PowerShell 7 and curl use for localhost too
        assertTrue(read(ops, "Smoke-Test.ps1").contains("$PSDefaultParameterValues['Invoke-RestMethod:NoProxy'] = $true"));
        assertTrue(read(ops, "smoke-test.sh").contains("no_proxy=\"localhost${no_proxy:+,$no_proxy}\""));
        String runbook = read(ops, "README_RUNBOOK.md");
        assertTrue(runbook.contains("secrets/FIRST_ADMIN.txt"), runbook);
        assertFalse(runbook.contains("seeds no admin API key"), runbook);
        assertFalse(runbook.contains("__NPDEV_"), runbook);
    }

    @Test
    void anApiKeyAppKeepsItsKey(@TempDir Path tempDir) throws Exception {
        Path ops = emitOps(tempDir, null);

        assertEquals("apikey", JSON.readTree(read(ops, "resolved-db-plan.json")).path("authMode").asText());
        assertTrue(read(ops, "start-app.sh")
                .contains("if [ \"apikey\" != \"jwt\" ]; then ensure_npdev_api_key \"$APP_ROOT\"; fi"));
        assertTrue(read(ops, "run-final-app.sh")
                .contains("if [ \"apikey\" != \"jwt\" ]; then ensure_npdev_api_key \"$APP_ROOT\"; fi"));
        assertTrue(read(ops, "README_RUNBOOK.md").contains("seeds no admin API key"));
    }

    @Test
    void thePosixScriptsOfAJwtAppParse(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(Arrays.stream(System.getenv("PATH").split(File.pathSeparator))
                .anyMatch(dir -> new File(dir, "sh").exists() || new File(dir, "sh.exe").exists()), "no sh on PATH");
        Path ops = emitOps(tempDir, "jwt");

        for (String script : List.of("start-app.sh", "run-final-app.sh", "smoke-test.sh")) {
            Process process = new ProcessBuilder("sh", "-n", ops.resolve(script).toString())
                    .redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes());
            assertEquals(0, process.waitFor(), script + ": " + output);
        }
    }
}
