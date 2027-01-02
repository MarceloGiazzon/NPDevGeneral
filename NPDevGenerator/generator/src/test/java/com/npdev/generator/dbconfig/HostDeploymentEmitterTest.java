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

/**
 * H13: HostPlanEmitter writes {@code _ops/host-plan.json} on EVERY generation (with or without a
 * {@code host.definition.json}); HostDeploymentEmitter writes deployment manifests ONLY when the
 * plan names an external target, and refuses (writes nothing) on an engine/target mismatch --
 * that refusal is `npdev host deploy`'s (H14) responsibility, this emitter simply never reaches an
 * external-target branch for an engine that does not match, because {@code npdev host plan} (H4)
 * is what refuses to WRITE such a definition in the first place. This test locks the emitter's own
 * contract: correct file set, byte-identical across two runs (LANDMINES #8), and nothing written
 * for a local (no-target) plan.
 */
class HostDeploymentEmitterTest {

    private static Path writeDbDefinition(Path directory, String engine) throws Exception {
        Path path = directory.resolve("db.definition.json");
        Files.writeString(path, """
                {
                  "database": { "engine": "%s", "host": "localhost", "port": 5432, "username": "npdev",
                                 "password": "secret", "createInternalTables": true, "createBusinessTables": true,
                                 "externallyProvisioned": false },
                  "schemaLifecycle": { "strategy": "KeepExistingIfCompatible", "scope": "NpdevOwnedTablesOnly" }
                }
                """.formatted(engine));
        return path;
    }

    private static void writeHostDefinition(Path directory, int rung, String target) throws Exception {
        String targetJson = target == null ? "null" : "\"" + target + "\"";
        Files.writeString(directory.resolve("host.definition.json"), """
                { "schemaVersion": "npdev-host-definition.v1", "rung": %d, "target": %s,
                  "reachableBy": { "kind": "platform-edge" } }
                """.formatted(rung, targetJson));
    }

    private static GeneratedDatabasePlan loadPlan(Path definitionDir, String engine) throws Exception {
        Path definitionPath = writeDbDefinition(definitionDir, engine);
        return new UserDatabaseDefinitionLoader().load(definitionPath, null);
    }

    @Test
    void hostPlanEmitterWritesAPlanEvenWithNoHostDefinitionYet(@TempDir Path tempDir) throws Exception {
        Path definitionDir = Files.createDirectories(tempDir.resolve("src"));
        Path appRoot = tempDir.resolve("app");
        GeneratedDatabasePlan plan = loadPlan(definitionDir, "H2Server");

        Path hostPlanPath = new HostPlanEmitter().emit(null, null, appRoot, plan);

        assertTrue(Files.isRegularFile(hostPlanPath));
        JsonNode json = new ObjectMapper().readTree(hostPlanPath.toFile());
        assertEquals(0, json.path("rung").asInt());
        assertTrue(json.path("target").isNull());
        assertEquals("nobody", json.path("reachableBy").path("kind").asText());
    }

    @Test
    void hostPlanEmitterResolvesAnExternalTargetFromHostDefinition(@TempDir Path tempDir) throws Exception {
        Path definitionDir = Files.createDirectories(tempDir.resolve("src"));
        Path appRoot = tempDir.resolve("app");
        GeneratedDatabasePlan plan = loadPlan(definitionDir, "Postgres");
        writeHostDefinition(definitionDir, 3, "render-neon");

        Path hostPlanPath = new HostPlanEmitter().emit(null, null, appRoot, plan);

        JsonNode json = new ObjectMapper().readTree(hostPlanPath.toFile());
        assertEquals(3, json.path("rung").asInt());
        assertEquals("render-neon", json.path("target").asText());
        assertEquals("managed", json.path("dataLivesOn").path("kind").asText());
        assertTrue(json.path("dataLivesOn").path("survivesRestart").asBoolean());
        assertTrue(json.path("requiredEnv").has("SPRING_DATASOURCE_URL"));
        assertEquals("you", json.path("requiredEnv").path("SPRING_DATASOURCE_URL").path("source").asText());
        assertEquals("npdev", json.path("requiredEnv").path("SPRING_PROFILES_ACTIVE").path("source").asText());

        // SEC-10: the key that encrypts authenticator-app secrets -- a `you` secret, recommended not required, and
        // made ONCE. Word for word what npdev_host.required_env says (NPDevCli/tests/test_host_plan.py compares them).
        JsonNode mfa = json.path("requiredEnv").path("NPDEV_AUTH_MFA_SECRET_KEY");
        assertEquals("you", mfa.path("source").asText());
        assertTrue(mfa.path("value").isNull(), "NPDev never bakes a key value into the plan: " + mfa);
        assertEquals(HostPlanEmitter.MFA_SECRET_KEY_WHY, mfa.path("why").asText());
        for (String phrase : new String[] {"Recommended, not required", "openssl rand -base64 32", "ONCE",
                "Never change it on a later deploy"}) {
            assertTrue(mfa.path("why").asText().contains(phrase), phrase);
        }
        java.util.List<String> order = new java.util.ArrayList<>();
        json.path("requiredEnv").fieldNames().forEachRemaining(order::add);
        assertEquals(order.indexOf("NPDEV_AUTH_APIKEYS") + 1, order.indexOf("NPDEV_AUTH_MFA_SECRET_KEY"),
                "same key order as npdev_host.required_env: " + order);
    }

    @Test
    void aPlanNobodyCanReachNeedsNoMfaKeyEither(@TempDir Path tempDir) throws Exception {
        Path definitionDir = Files.createDirectories(tempDir.resolve("src"));
        Path appRoot = tempDir.resolve("app");
        GeneratedDatabasePlan plan = loadPlan(definitionDir, "H2Server");

        JsonNode json = new ObjectMapper().readTree(new HostPlanEmitter().emit(null, null, appRoot, plan).toFile());

        assertFalse(json.path("requiredEnv").has("NPDEV_AUTH_APIKEYS"));
        assertFalse(json.path("requiredEnv").has("NPDEV_AUTH_MFA_SECRET_KEY"));
    }

    /** SEC-APPS-6: the app trusts no proxy by default, so the plan of a host that runs one says so. */
    @Test
    void aPlatformHostIsToldThereIsOneProxyInFrontAndAPersonsOwnMachineIsNot(@TempDir Path tempDir) throws Exception {
        for (String target : new String[] {"render-neon", "koyeb-tidb", "cloudflared", "vps"}) {
            Path definitionDir = Files.createDirectories(tempDir.resolve(target + "-src"));
            GeneratedDatabasePlan plan = loadPlan(definitionDir, "Postgres");
            writeHostDefinition(definitionDir, 3, target);

            JsonNode hops = new ObjectMapper()
                    .readTree(new HostPlanEmitter().emit(null, jwtConfig(), tempDir.resolve(target), plan).toFile())
                    .path("requiredEnv").path("NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS");

            if (target.startsWith("render") || target.startsWith("koyeb")) {
                assertEquals("1", hops.path("value").asText(), target);
                assertEquals("npdev", hops.path("source").asText(), target);
            } else {
                assertTrue(hops.isMissingNode(), target);
            }
        }
    }

    private static JsonNode jwtConfig() throws Exception {
        return new ObjectMapper().readTree("{\"defaults\":{\"auth.mode\":\"jwt\"}}");
    }

    @Test
    void aJwtAppAsksForNoApiKeyAndCarriesWorkingSignInSettings(@TempDir Path tempDir) throws Exception {
        Path definitionDir = Files.createDirectories(tempDir.resolve("src"));
        Path appRoot = tempDir.resolve("app");
        GeneratedDatabasePlan plan = loadPlan(definitionDir, "Postgres");
        writeHostDefinition(definitionDir, 3, "render-neon");

        JsonNode json = new ObjectMapper()
                .readTree(new HostPlanEmitter().emit(null, jwtConfig(), appRoot, plan).toFile());

        assertEquals("jwt", json.path("authMode").asText());
        assertFalse(json.path("requiredEnv").has("NPDEV_AUTH_APIKEYS"), json.path("requiredEnv").toString());
        // Word for word and in the same order as npdev_host.required_env (NPDevCli/tests/test_host_plan.py).
        java.util.List<String> order = new java.util.ArrayList<>();
        json.path("requiredEnv").fieldNames().forEachRemaining(order::add);
        assertEquals(java.util.List.of("NPDEV_AUTH_JWT_ISSUER", "NPDEV_AUTH_JWT_AUDIENCE",
                        "NPDEV_AUTH_JWT_PUBLICKEYPATH", "NPDEV_AUTH_JWT_PRIVATEKEYPATH", "NPDEV_AUTH_MFA_SECRET_KEY"),
                order.subList(0, 5));
        for (String name : order.subList(0, 4)) {
            assertEquals("npdev", json.path("requiredEnv").path(name).path("source").asText(), name);
            assertFalse(json.path("requiredEnv").path(name).path("value").asText().isBlank(), name);
        }
        assertEquals("/app/data/jwt/jwt-private-pkcs8.pem",
                json.path("requiredEnv").path("NPDEV_AUTH_JWT_PRIVATEKEYPATH").path("value").asText());
    }

    @Test
    void anAppWithoutSignInIsPlannedAsNoneAndAsksForNoKey(@TempDir Path tempDir) throws Exception {
        Path definitionDir = Files.createDirectories(tempDir.resolve("src"));
        Path appRoot = tempDir.resolve("app");
        GeneratedDatabasePlan plan = loadPlan(definitionDir, "Postgres");
        writeHostDefinition(definitionDir, 3, "render-neon");

        JsonNode json = new ObjectMapper().readTree(new HostPlanEmitter().emit(null,
                new ObjectMapper().readTree("{\"defaults\":{\"auth.mode\":\"none\"}}"), appRoot, plan).toFile());

        assertEquals("none", json.path("authMode").asText());
        assertFalse(json.path("requiredEnv").has("NPDEV_AUTH_APIKEYS"));
        assertFalse(json.path("requiredEnv").has("NPDEV_AUTH_MFA_SECRET_KEY"));
        assertFalse(json.path("requiredEnv").has("NPDEV_AUTH_JWT_ISSUER"));
    }

    @Test
    void anOlderHostDefinitionDoesNotChangeTheAppsSignInMode(@TempDir Path tempDir) throws Exception {
        Path definitionDir = Files.createDirectories(tempDir.resolve("src"));
        Path appRoot = tempDir.resolve("app");
        GeneratedDatabasePlan plan = loadPlan(definitionDir, "Postgres");
        Files.writeString(definitionDir.resolve("host.definition.json"), """
                { "schemaVersion": "npdev-host-definition.v1", "rung": 3, "target": "render-neon",
                  "reachableBy": { "kind": "platform-edge" }, "authMode": "apikey" }
                """);

        JsonNode json = new ObjectMapper()
                .readTree(new HostPlanEmitter().emit(null, jwtConfig(), appRoot, plan).toFile());

        assertEquals("jwt", json.path("authMode").asText());
        assertFalse(json.path("requiredEnv").has("NPDEV_AUTH_APIKEYS"));
        assertTrue(json.path("requiredEnv").has("NPDEV_AUTH_JWT_ISSUER"));
    }

    @Test
    void deploymentEmitterWritesNothingWhenThePlanNamesNoTarget(@TempDir Path tempDir) throws Exception {
        Path definitionDir = Files.createDirectories(tempDir.resolve("src"));
        Path appRoot = tempDir.resolve("app");
        GeneratedDatabasePlan plan = loadPlan(definitionDir, "H2Server");
        Path hostPlanPath = new HostPlanEmitter().emit(null, null, appRoot, plan);

        new HostDeploymentEmitter().emit(null, appRoot, plan, hostPlanPath);

        assertFalse(Files.exists(appRoot.resolve("render.yaml")));
        assertFalse(Files.exists(appRoot.resolve("koyeb.yaml")));
        assertFalse(Files.exists(appRoot.resolve(".env.render-neon.example")));
    }

    @Test
    void deploymentEmitterWritesRenderYamlAndEnvExampleForRenderNeon(@TempDir Path tempDir) throws Exception {
        Path definitionDir = Files.createDirectories(tempDir.resolve("src"));
        Path appRoot = tempDir.resolve("app");
        GeneratedDatabasePlan plan = loadPlan(definitionDir, "Postgres");
        writeHostDefinition(definitionDir, 3, "render-neon");
        Path hostPlanPath = new HostPlanEmitter().emit(null, null, appRoot, plan);

        new HostDeploymentEmitter().emit(null, appRoot, plan, hostPlanPath);

        Path renderYaml = appRoot.resolve("render.yaml");
        assertTrue(Files.isRegularFile(renderYaml));
        String yaml = Files.readString(renderYaml);
        assertTrue(yaml.contains("dockerfilePath: ./Dockerfile.build"), yaml);
        // H-1: Render's default plan is `starter`, which is PAID; a free-tier target asks for `free`,
        // read from hosting-targets.json (`renderPlan`), never a literal in the emitter.
        assertTrue(yaml.lines().anyMatch(line -> line.trim().equals("plan: free")), yaml);
        assertFalse(yaml.contains("starter"), "a free-tier target must never ask for a paid plan: " + yaml);
        assertTrue(yaml.contains("SPRING_DATASOURCE_URL"), yaml);
        assertTrue(yaml.contains("sync: false"), "a you-sourced var must not be baked a literal value: " + yaml);
        // Hosting analysis 2026-12-13: 0.1 CPU makes JVM start-up CPU-bound, so a free-tier target sets its own
        // JAVA_TOOL_OPTIONS; the value REPLACES the Dockerfile's, so it repeats the Dockerfile's options.
        assertTrue(yaml.contains("- key: JAVA_TOOL_OPTIONS"), yaml);
        assertTrue(yaml.contains("-XX:TieredStopAtLevel=1"), yaml);
        assertTrue(yaml.contains("-XX:MaxRAMPercentage=65"), yaml);

        Path envExample = appRoot.resolve(".env.render-neon.example");
        assertTrue(Files.isRegularFile(envExample));
        String env = Files.readString(envExample);
        assertTrue(env.contains("SPRING_PROFILES_ACTIVE=prod,postgres"), env);
        assertTrue(env.contains("JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=65 -XX:+ExitOnOutOfMemoryError -Xss256k "
                + "-XX:TieredStopAtLevel=1"), env);
        // write()'s platform line-ending conversion (System.lineSeparator(), matching every other
        // emitter's own write() helper) means this must not assume a literal LF -- check the LINE
        // itself, not a raw "KEY=\n" substring.
        assertTrue(env.lines().anyMatch(line -> line.equals("SPRING_DATASOURCE_URL=")),
                "an unresolved var must be left blank: " + env);

        // The MFA encryption key: asked for (sync: false -> Render prompts once), never baked in, and its example line
        // is preceded by the sentence that says "make it ONCE".
        java.util.List<String> yamlLines = yaml.lines().map(String::stripTrailing).toList();
        int mfaAt = yamlLines.indexOf("        - key: NPDEV_AUTH_MFA_SECRET_KEY");
        assertTrue(mfaAt >= 0, yaml);
        assertEquals("          sync: false", yamlLines.get(mfaAt + 1), yaml);
        java.util.List<String> envLines = env.lines().map(String::stripTrailing).toList();
        int envAt = envLines.indexOf("NPDEV_AUTH_MFA_SECRET_KEY=");
        assertTrue(envAt > 0, env);
        assertEquals("# " + HostPlanEmitter.MFA_SECRET_KEY_WHY, envLines.get(envAt - 1));
    }

    @Test
    void deploymentEmitterWritesKoyebYamlForKoyebTidb(@TempDir Path tempDir) throws Exception {
        Path definitionDir = Files.createDirectories(tempDir.resolve("src"));
        Path appRoot = tempDir.resolve("app");
        GeneratedDatabasePlan plan = loadPlan(definitionDir, "MySQL");
        writeHostDefinition(definitionDir, 3, "koyeb-tidb");
        Path hostPlanPath = new HostPlanEmitter().emit(null, null, appRoot, plan);

        new HostDeploymentEmitter().emit(null, appRoot, plan, hostPlanPath);

        Path koyebYaml = appRoot.resolve("koyeb.yaml");
        assertTrue(Files.isRegularFile(koyebYaml));
        String yaml = Files.readString(koyebYaml);
        assertTrue(yaml.contains("dockerfilePath") || yaml.contains("koyeb"), yaml);
        assertTrue(yaml.contains("- name: JAVA_TOOL_OPTIONS"), yaml);
        assertTrue(yaml.contains("-XX:TieredStopAtLevel=1"), yaml);
        assertTrue(yaml.contains("does not pick this file up"), "the sheet must say Koyeb does not read it: " + yaml);
        assertTrue(Files.isRegularFile(appRoot.resolve(".env.koyeb-tidb.example")));
        // The MFA encryption key is on the sheet with an empty value (the person types it into Koyeb once).
        java.util.List<String> yamlLines = yaml.lines().map(String::stripTrailing).toList();
        int mfaAt = yamlLines.indexOf("      - name: NPDEV_AUTH_MFA_SECRET_KEY");
        assertTrue(mfaAt >= 0, yaml);
        assertEquals("        value: \"\"", yamlLines.get(mfaAt + 1), yaml);
    }

    /**
     * Owner decision D20 (2026-12-13): a manifest for a target that sleeps says so right under its first line, in
     * the SAME words the CLI's {@code npdev_host.demo_lines} writes (NPDevCli/tests/test_host_target_facts.py asserts
     * the same lines word for word; twin-pair rule {@code host-demo-wake-measurement}). A target that was also woken
     * up on the provider (render-neon, 2026-12-16 owner decision: show both numbers) leads with that range.
     */
    private static void assertDemonstrationHeader(String yaml, int sleepsAfterMin, boolean measuredOnProvider) {
        java.util.List<String> lines = yaml.lines().toList();
        assertTrue(lines.get(0).startsWith("# Hosting (H13): generated for target"), yaml);
        assertEquals("# Demonstration, not production: this host puts the app to sleep after " + sleepsAfterMin
                + " minutes without traffic.", lines.get(1), yaml);
        if (measuredOnProvider) {
            assertEquals("# The first visit after that waited 81 to 124 seconds for the app to start, measured 4 times "
                    + "on 2026-12-16 on Render's free plan with a Neon database, after the service had gone to sleep.",
                    lines.get(2), yaml);
            assertEquals("# A slower test measured about 4 minutes (247 seconds), once on 2026-12-13 in a container "
                    + "limited to 0.1 CPU and 512 MB, not on the provider itself.", lines.get(3), yaml);
            return;
        }
        assertEquals("# The first visit after that waits about 4 minutes (247 seconds) for the app to start.",
                lines.get(2), yaml);
        assertEquals("# Measured once on 2026-12-13 in a container limited to 0.1 CPU and 512 MB, "
                + "not on the provider itself.", lines.get(3), yaml);
    }

    @Test
    void renderYamlHeaderSaysTheHostIsADemonstrationWithTheMeasuredWakeTime(@TempDir Path tempDir) throws Exception {
        for (String targetId : new String[] {"render-neon", "render-h2"}) {
            Path definitionDir = Files.createDirectories(tempDir.resolve(targetId + "-src"));
            Path appRoot = tempDir.resolve(targetId + "-app");
            GeneratedDatabasePlan plan = loadPlan(definitionDir, "render-neon".equals(targetId) ? "Postgres" : "H2Server");
            writeHostDefinition(definitionDir, 3, targetId);
            Path hostPlanPath = new HostPlanEmitter().emit(null, null, appRoot, plan);

            new HostDeploymentEmitter().emit(null, appRoot, plan, hostPlanPath);

            assertDemonstrationHeader(Files.readString(appRoot.resolve("render.yaml")), 15, "render-neon".equals(targetId));
        }
    }

    @Test
    void koyebYamlHeaderSaysTheHostIsADemonstrationWithTheMeasuredWakeTime(@TempDir Path tempDir) throws Exception {
        Path definitionDir = Files.createDirectories(tempDir.resolve("src"));
        Path appRoot = tempDir.resolve("app");
        GeneratedDatabasePlan plan = loadPlan(definitionDir, "MySQL");
        writeHostDefinition(definitionDir, 3, "koyeb-tidb");
        Path hostPlanPath = new HostPlanEmitter().emit(null, null, appRoot, plan);

        new HostDeploymentEmitter().emit(null, appRoot, plan, hostPlanPath);

        String yaml = Files.readString(appRoot.resolve("koyeb.yaml"));
        assertDemonstrationHeader(yaml, 60, false);
        assertTrue(yaml.contains("does not pick this file up"), "the reference-sheet note must stay: " + yaml);
    }

    @Test
    void aTargetThatNeverSleepsHasNoDemonstrationLinesAndAnUnmeasuredOneSaysSo() {
        assertTrue(HostDeploymentEmitter.demoLines(HostTargetProfiles.of("vps").orElseThrow()).isEmpty());
        HostTargetProfile unmeasured = new HostTargetProfile("x", "x", 3, null, 512, 30, "ephemeral", false, null,
                true, true, null, "demo-only", java.util.List.of(), null, null, null, null);
        assertEquals(java.util.List.of(
                "Demonstration, not production: this host puts the app to sleep after 30 minutes without traffic.",
                "Nobody has measured how long the first visit after that waits for the app to start."),
                HostDeploymentEmitter.demoLines(unmeasured));
    }

    @Test
    void wakeMinutesRoundsHalfAMinuteUpAndNeverBelowOne() {
        // Same table as test_wake_minutes_rounds_half_a_minute_up_like_java_and_javascript (Python twin).
        int[][] cases = {{10, 1}, {29, 1}, {30, 1}, {89, 1}, {90, 2}, {150, 3}, {247, 4}, {270, 5}};
        for (int[] c : cases) {
            assertEquals(c[1], HostDeploymentEmitter.wakeMinutes(c[0]), "seconds=" + c[0]);
        }
    }

    @Test
    void deploymentEmitterWritesNothingForALocalMachineTarget(@TempDir Path tempDir) throws Exception {
        Path definitionDir = Files.createDirectories(tempDir.resolve("src"));
        Path appRoot = tempDir.resolve("app");
        GeneratedDatabasePlan plan = loadPlan(definitionDir, "H2Server");
        writeHostDefinition(definitionDir, 1, "cloudflared");
        Path hostPlanPath = new HostPlanEmitter().emit(null, null, appRoot, plan);

        new HostDeploymentEmitter().emit(null, appRoot, plan, hostPlanPath);

        assertFalse(Files.exists(appRoot.resolve("render.yaml")));
        assertFalse(Files.exists(appRoot.resolve("koyeb.yaml")));
    }

    @Test
    void deploymentEmitterWritesNothingForVpsSinceDockerComposeAlreadyIsTheDeployment(@TempDir Path tempDir)
            throws Exception {
        Path definitionDir = Files.createDirectories(tempDir.resolve("src"));
        Path appRoot = tempDir.resolve("app");
        GeneratedDatabasePlan plan = loadPlan(definitionDir, "Postgres");
        writeHostDefinition(definitionDir, 4, "vps");
        Path hostPlanPath = new HostPlanEmitter().emit(null, null, appRoot, plan);

        new HostDeploymentEmitter().emit(null, appRoot, plan, hostPlanPath);

        assertFalse(Files.exists(appRoot.resolve("render.yaml")));
        assertFalse(Files.exists(appRoot.resolve("koyeb.yaml")));
    }

    @Test
    void twoGenerationRunsProduceByteIdenticalManifests(@TempDir Path tempDir) throws Exception {
        Path definitionDirA = Files.createDirectories(tempDir.resolve("srcA"));
        Path appRootA = tempDir.resolve("appA");
        GeneratedDatabasePlan planA = loadPlan(definitionDirA, "Postgres");
        writeHostDefinition(definitionDirA, 3, "render-neon");
        Path hostPlanPathA = new HostPlanEmitter().emit(null, null, appRootA, planA);
        new HostDeploymentEmitter().emit(null, appRootA, planA, hostPlanPathA);

        Path definitionDirB = Files.createDirectories(tempDir.resolve("srcB"));
        Path appRootB = tempDir.resolve("appB");
        GeneratedDatabasePlan planB = loadPlan(definitionDirB, "Postgres");
        writeHostDefinition(definitionDirB, 3, "render-neon");
        Path hostPlanPathB = new HostPlanEmitter().emit(null, null, appRootB, planB);
        new HostDeploymentEmitter().emit(null, appRootB, planB, hostPlanPathB);

        assertEquals(Files.readString(appRootA.resolve("render.yaml")), Files.readString(appRootB.resolve("render.yaml")));
        assertEquals(Files.readString(appRootA.resolve(".env.render-neon.example")),
                Files.readString(appRootB.resolve(".env.render-neon.example")));
    }
}
