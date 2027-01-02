package com.npdev.generator.dbconfig;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R9.1: every emitted {@code backup.sh}/{@code restore.sh} failed on first use, on every engine,
 * always -- they exec'd into a compose service named {@code postgres} (the compose file
 * {@link DockerDeploymentEmitter} emits has always called it {@code database}) and read
 * {@code POSTGRES_DB}/{@code POSTGRES_USER}, variables {@code .env.example} never defines. These
 * pin the fix: the script must target the service the compose file actually names, and read the
 * vars {@code .env.example} actually writes -- for every engine whose profile declares the
 * commands, not just Postgres.
 */
class DockerDeploymentEmitterTest {

    private static Path writeDefinition(Path directory, String engine, String host, int port) throws Exception {
        Path path = directory.resolve("db.definition.json");
        Files.writeString(path, """
                {
                  "database": { "engine": "%s", "host": "%s", "port": %d, "username": "npdev",
                                 "password": "secret", "createInternalTables": true, "createBusinessTables": true,
                                 "externallyProvisioned": false },
                  "schemaLifecycle": { "strategy": "KeepExistingIfCompatible", "scope": "NpdevOwnedTablesOnly" }
                }
                """.formatted(engine, host, port));
        return path;
    }

    private static GeneratedDatabasePlan loadPlan(Path tempDir, String engine, int port) throws Exception {
        Path definitionPath = writeDefinition(tempDir, engine, "localhost", port);
        return new UserDatabaseDefinitionLoader().load(definitionPath, null);
    }

    @Test
    void postgresBackupAndRestoreTargetTheDatabaseServiceAndTheDeclaredEnvVars(@TempDir Path tempDir) throws Exception {
        GeneratedDatabasePlan plan = loadPlan(tempDir, "Postgres", 5432);
        Path appRoot = tempDir.resolve("app");

        new DockerDeploymentEmitter().emit(null, appRoot, plan);

        String backup = Files.readString(appRoot.resolve("deploy").resolve("backup.sh"));
        String restore = Files.readString(appRoot.resolve("deploy").resolve("restore.sh"));

        for (String script : new String[] {backup, restore}) {
            assertTrue(script.contains("docker compose exec -T database"),
                    "must exec into the 'database' service, the one the compose file actually names: " + script);
            assertFalse(script.contains("exec -T postgres"),
                    "must not exec into a service named 'postgres' -- it has never existed in the emitted compose file");
            assertTrue(script.contains("DB_NAME"), "must read DB_NAME, the var .env.example actually defines");
            assertTrue(script.contains("DB_USER"), "must read DB_USER, the var .env.example actually defines");
            assertFalse(script.contains("POSTGRES_DB"), "must not read POSTGRES_DB -- .env.example never defines it");
            assertFalse(script.contains("POSTGRES_USER"), "must not read POSTGRES_USER -- .env.example never defines it");
            assertFalse(script.contains("source .env"),
                    ".env is read, not executed: a value such as key=tenant:subject:ADMIN|USER is a command line to source");
            assertTrue(script.contains("done < .env"), "the script must read its DB_* settings from .env: " + script);
        }
        String compose = Files.readString(appRoot.resolve("docker-compose.yml"));
        for (String name : new String[] {"NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS", "NPDEV_SECURITY_HEADERS_FRAME_ANCESTORS",
                "NPDEV_API_DOCS_PUBLIC", "NPDEV_PUBLIC_BASE_URL"}) {
            assertTrue(compose.contains(name + ": ${" + name), "a value in .env reaches the app only if compose passes it: " + name);
        }
        assertTrue(backup.contains("pg_dump"), "Postgres backup must use pg_dump: " + backup);
        assertTrue(restore.contains("psql"), "Postgres restore must use psql: " + restore);
    }

    /**
     * A value in .env reaches the app only when compose lists it, so sign-in, signup and signing settings used to be
     * silently ignored, STARTTLS was off by default against a real mail server, and an OpenID Connect provider
     * (named per provider) had no way in at all.
     */
    @Test
    void bothComposeFilesPassSignInSignatureAndMailSettingsAndAnOptionalExtraFile(@TempDir Path tempDir) throws Exception {
        for (String engine : new String[] {"Postgres", "H2Local"}) {
            Path directory = Files.createDirectories(tempDir.resolve(engine));
            Path appRoot = directory.resolve("app");

            new DockerDeploymentEmitter().emit(null, appRoot, loadPlan(directory, engine, 5432));

            String compose = Files.readString(appRoot.resolve("docker-compose.yml")).replace("\r\n", "\n");
            // The two compose templates do not share a left margin, and a mapping is only one mapping when its keys sit
            // in the same column: everything below is matched at the app service's own columns.
            Matcher environment = Pattern.compile("(?m)^( *)environment:\n( *)SPRING_PROFILES_ACTIVE:").matcher(compose);
            assertTrue(environment.find(), engine + ": no app environment in:\n" + compose);
            String key = environment.group(1);
            String entry = environment.group(2);
            for (String line : new String[] {
                    "NPDEV_OAUTH_GOOGLE_CLIENT_ID: ${NPDEV_OAUTH_GOOGLE_CLIENT_ID:-}",
                    "NPDEV_OAUTH_GITHUB_CLIENT_SECRET: ${NPDEV_OAUTH_GITHUB_CLIENT_SECRET:-}",
                    "NPDEV_AUTH_OAUTH_GOOGLE_ALLOWED_DOMAINS: ${NPDEV_AUTH_OAUTH_GOOGLE_ALLOWED_DOMAINS:-}",
                    "NPDEV_AUTH_OAUTH_SIGNUP_ENABLED: ${NPDEV_AUTH_OAUTH_SIGNUP_ENABLED:-false}",
                    "NPDEV_AUTH_SIGNUP_ENABLED: ${NPDEV_AUTH_SIGNUP_ENABLED:-false}",
                    "NPDEV_AUTH_PASSWORD_MIN_LENGTH: ${NPDEV_AUTH_PASSWORD_MIN_LENGTH:-8}",
                    "NPDEV_AUTH_INVITE_EXPIRY_HOURS: ${NPDEV_AUTH_INVITE_EXPIRY_HOURS:-168}",
                    "NPDEV_SIGNATURE_PASSWORD: ${NPDEV_SIGNATURE_PASSWORD:-}",
                    "NPDEV_SIGNATURE_PDF: ${NPDEV_SIGNATURE_PDF:-pades}",
                    "NPDEV_NOTIFY_WEBPUSH_KEYFILE: ${NPDEV_NOTIFY_WEBPUSH_KEYFILE:-/app/data/webpush/vapid.properties}",
                    "NPDEV_NOTIFY_WEBPUSH_VAPIDPRIVATEKEY: ${NPDEV_NOTIFY_WEBPUSH_VAPIDPRIVATEKEY:-}",
                    "NPDEV_MAIL_SMTP_STARTTLS: ${NPDEV_MAIL_SMTP_STARTTLS:-true}"}) {
                assertTrue(compose.contains("\n" + entry + line + "\n"), engine + ": not under app.environment: " + line);
            }
            assertTrue(compose.contains("\n" + key + "env_file:\n" + key + "  - path: .env.app\n" + key
                            + "    required: false\n" + key + "environment:\n"),
                    engine + ": the app service needs the optional .env.app:\n" + compose);
            assertFalse(compose.contains("__APP_"), engine + ": an unfilled marker:\n" + compose);

            // Every setting .env.example offers must reach a service, or writing it in .env does nothing.
            String example = Files.readString(appRoot.resolve(".env.example")).replace("\r\n", "\n");
            Matcher offered = Pattern.compile("(?m)^(?:# )?(NPDEV_[A-Z0-9_]+)=").matcher(example);
            while (offered.find()) {
                assertTrue(compose.contains("${" + offered.group(1)),
                        engine + ": .env.example offers a setting compose never passes: " + offered.group(1));
            }
            assertTrue(Files.readString(appRoot.resolve(".dockerignore")).replace("\r\n", "\n").contains("\n.env.*\n"),
                    engine + ": .env.app holds secrets and must stay out of the image");
            assertTrue(Files.readString(appRoot.resolve(".dockerignore")).replace("\r\n", "\n").contains("\ndata/\n"),
                    engine + ": data/ holds the embedded database and dropped rows and must stay out of a build");
        }
    }

    /**
     * The directories under /app that the running app writes: data/ (embedded database, imports, backups, saved
     * views, revocation cache, drop snapshots), data/files (uploads), logs/, runtime-data/ (governance records),
     * npdev-external-ai-packs/ (packs waiting for a person) and secrets/ (keys, bind-mounted from the host).
     */
    private static final List<String> APP_STATE_DIRECTORIES = List.of(
            "data", "data/files", "logs", "runtime-data", "npdev-external-ai-packs", "secrets");

    /** A volume line of a compose service, `- <source>:<target>[:ro]`, with a target at or under /app. */
    private static final Pattern APP_MOUNT = Pattern.compile("(?m)^\\s*- ([^\\s:]+):(/app(?:/[^\\s:]+)?)(?::ro)?\\s*$");

    @Test
    void composeKeepsOnlyWhatTheAppWritesAndNeverMountsOverTheJar(@TempDir Path tempDir) throws Exception {
        for (String engine : new String[] {"Postgres", "H2Local"}) {
            Path directory = Files.createDirectories(tempDir.resolve(engine));
            GeneratedDatabasePlan plan = loadPlan(directory, engine, 5432);
            Path appRoot = directory.resolve("app");

            new DockerDeploymentEmitter().emit(null, appRoot, plan);

            String compose = Files.readString(appRoot.resolve("docker-compose.yml")).replace("\r\n", "\n");
            Map<String, String> mounts = new LinkedHashMap<>();
            Matcher matcher = APP_MOUNT.matcher(compose);
            while (matcher.find()) {
                mounts.put(matcher.group(2), matcher.group(1));
            }
            // A named volume is filled from the image only while it is empty: one over /app keeps the FIRST jar
            // forever, and every later deploy still looks healthy.
            assertFalse(mounts.containsKey("/app"), engine + ": no volume over /app, where app.jar lives: " + compose);
            assertFalse(mounts.containsKey("/app/npdev-generated"),
                    engine + ": npdev-generated is the code of this version, it must come from the image");
            assertEquals(APP_STATE_DIRECTORIES.stream().map(d -> "/app/" + d).collect(Collectors.toSet()),
                    mounts.keySet(), engine + ": exactly what the app writes survives a redeploy");
            assertEquals("./secrets", mounts.get("/app/secrets"), engine + ": keys stay readable on the host");
            String declared = compose.substring(compose.lastIndexOf("volumes:\n"));
            mounts.values().stream().filter(source -> !source.startsWith("./")).forEach(source -> assertTrue(
                    Pattern.compile("(?m)^\\s*" + Pattern.quote(source) + ":\\s*$").matcher(declared).find(),
                    engine + ": named volume not declared: " + source + " in " + declared));
            // The old whole-/app volume was called app-data: a new one must not inherit its content.
            assertFalse(mounts.containsValue("app-data"), engine + ": the old volume name holds a whole old /app");

            // A volume takes the ownership of the image directory it covers; a missing one is created root-owned.
            for (String dockerfileName : new String[] {"Dockerfile", "Dockerfile.build"}) {
                String dockerfile = Files.readString(appRoot.resolve(dockerfileName)).replace("\r\n", "\n");
                String prepare = dockerfile.lines().filter(line -> line.startsWith("RUN mkdir -p ")).findFirst()
                        .orElse("");
                assertTrue(prepare.endsWith(" && chown -R npdev:npdev /app"),
                        dockerfileName + " must create the mount points and then hand /app to npdev: " + dockerfile);
                Set<String> created = Set.of(prepare.substring("RUN mkdir -p ".length(), prepare.indexOf(" && "))
                        .split(" "));
                for (String directoryName : APP_STATE_DIRECTORIES) {
                    // `mkdir -p` creates the parents too: data/files also makes data.
                    assertTrue(created.stream().anyMatch(c -> c.equals(directoryName) || c.startsWith(directoryName + "/")),
                            dockerfileName + " is missing the mount point " + directoryName + ": " + prepare);
                }
                assertTrue(dockerfile.indexOf(prepare) < dockerfile.indexOf("\nUSER npdev"),
                        dockerfileName + " must prepare the directories while still root");
            }
        }
    }

    @Test
    void selfBuildingDockerfileRunsGradlewThroughShSoAWindowsMadeRepositoryStillBuilds(@TempDir Path tempDir)
            throws Exception {
        GeneratedDatabasePlan plan = loadPlan(tempDir, "Postgres", 5432);
        Path appRoot = tempDir.resolve("app");

        new DockerDeploymentEmitter().emit(null, appRoot, plan);

        // Hosting analysis H-2: `git add` on NTFS records gradlew as mode 100644, so the Linux build
        // host (Render, Koyeb) answers "permission denied" to a direct `./gradlew`. `sh ./gradlew`
        // needs no executable bit.
        String dockerfile = Files.readString(appRoot.resolve("Dockerfile.build"));
        assertTrue(dockerfile.lines().anyMatch(line -> line.equals("RUN sh ./gradlew --no-daemon bootJar")),
                dockerfile);
        assertFalse(dockerfile.lines().anyMatch(line -> line.startsWith("RUN ./gradlew")),
                "a direct ./gradlew needs the executable bit a Windows-made repository lacks: " + dockerfile);
    }

    @Test
    void selfBuildingDockerfileListensOnThePortThePlatformInjectsNotTheBakedInOne(@TempDir Path tempDir)
            throws Exception {
        GeneratedDatabasePlan plan = loadPlan(tempDir, "Postgres", 5432);
        Path appRoot = tempDir.resolve("app");

        new DockerDeploymentEmitter().emit(null, appRoot, plan);

        // Hosting proof 2026-12-14 (Render): `ENV SERVER_PORT=<plan port>` outranks application.properties'
        // `${PORT:${SERVER_PORT:8080}}` (an environment variable beats a file), so the app listened on the baked-in
        // port, Render saw "a new open port ... restarting deploy" and every deploy booted more than once. A
        // command-line argument beats both, so the entrypoint must hand java $PORT when the platform sets it.
        String dockerfile = Files.readString(appRoot.resolve("Dockerfile.build"));
        assertTrue(dockerfile.lines().anyMatch(line -> line.equals(
                "ENTRYPOINT [\"sh\", \"-c\", \"exec java -jar /app/app.jar --server.port=${PORT:-${SERVER_PORT}}\"]")),
                dockerfile);
        assertTrue(dockerfile.lines().anyMatch(line -> line.startsWith("ENV SERVER_PORT=")),
                "the baked-in port stays as the fallback when the platform injects none: " + dockerfile);
        // The plain Dockerfile is for docker compose, where nothing injects PORT: it keeps the exec form.
        String plain = Files.readString(appRoot.resolve("Dockerfile"));
        assertTrue(plain.lines().anyMatch(line -> line.equals("ENTRYPOINT [\"java\", \"-jar\", \"/app/app.jar\"]")),
                plain);
    }

    @Test
    void selfBuildingDockerfileBuildsWithTheJdkTheAppOwnToolchainAsksFor(@TempDir Path tempDir) throws Exception {
        GeneratedDatabasePlan plan = loadPlan(tempDir, "Postgres", 5432);

        // Hosting proof 2026-12-14 (Render): the build stage was fixed at JDK 21 while the app's
        // build.gradle asks for Java 17; Gradle then tried to download a 17 and that failed on Alpine
        // ("Unpacked JDK archive does not contain a Java home"). The build image must be the app's own.
        String[][] cases = {
                // gradle.properties text, expected build image, expected runtime image
                {"npdevAppJavaVersion=17\n", "eclipse-temurin:17-jdk-alpine AS build", "eclipse-temurin:21-jre-alpine"},
                {"org.gradle.jvmargs=-Xmx1g\nnpdevAppJavaVersion=21\n", "eclipse-temurin:21-jdk-alpine AS build",
                        "eclipse-temurin:21-jre-alpine"},
                // a JRE cannot run bytecode newer than itself, so the runtime follows a newer app
                {"npdevAppJavaVersion=25\n", "eclipse-temurin:25-jdk-alpine AS build", "eclipse-temurin:25-jre-alpine"},
                // the assembler appends, so a later line wins
                {"npdevAppJavaVersion=17\nnpdevAppJavaVersion=21\n", "eclipse-temurin:21-jdk-alpine AS build",
                        "eclipse-temurin:21-jre-alpine"},
        };
        int index = 0;
        for (String[] c : cases) {
            Path appRoot = tempDir.resolve("app" + index++);
            Files.createDirectories(appRoot);
            Files.writeString(appRoot.resolve("gradle.properties"), c[0]);

            new DockerDeploymentEmitter().emit(null, appRoot, plan);

            String dockerfile = Files.readString(appRoot.resolve("Dockerfile.build"));
            assertTrue(dockerfile.lines().anyMatch(line -> line.equals("FROM " + c[1])), c[0] + " -> " + dockerfile);
            assertTrue(dockerfile.lines().anyMatch(line -> line.equals("FROM " + c[2])), c[0] + " -> " + dockerfile);
        }

        // No gradle.properties (or no line): the same 17 build.gradle falls back to.
        Path bare = tempDir.resolve("bare");
        new DockerDeploymentEmitter().emit(null, bare, plan);
        String dockerfile = Files.readString(bare.resolve("Dockerfile.build"));
        assertTrue(dockerfile.lines().anyMatch(line -> line.equals("FROM eclipse-temurin:17-jdk-alpine AS build")),
                dockerfile);
    }

    @Test
    void mySqlBackupAndRestoreUseTheMySqlClientToolsAgainstTheDatabaseService(@TempDir Path tempDir) throws Exception {
        GeneratedDatabasePlan plan = loadPlan(tempDir, "MySQL", 3306);
        Path appRoot = tempDir.resolve("app");

        new DockerDeploymentEmitter().emit(null, appRoot, plan);

        String backup = Files.readString(appRoot.resolve("deploy").resolve("backup.sh"));
        String restore = Files.readString(appRoot.resolve("deploy").resolve("restore.sh"));

        assertTrue(backup.contains("docker compose exec -T database"), backup);
        assertTrue(restore.contains("docker compose exec -T database"), restore);
        assertTrue(backup.contains("mysqldump"), "MySQL backup must use mysqldump: " + backup);
        assertTrue(restore.contains("mysql "), "MySQL restore must use the mysql client: " + restore);
    }

    @Test
    void sqlServerShipsFileBasedBackupAndRestoreScripts(@TempDir Path tempDir) throws Exception {
        // BKP-1: SQL Server's BACKUP DATABASE writes INSIDE the container, so its scripts are the
        // file-based pair (run T-SQL in the `database` service, move the .bak with `docker compose cp`),
        // not the stdout/stdin stream the other engines use. DockerDeploymentEmitterSqlServerBackupTest
        // holds the detail.
        GeneratedDatabasePlan plan = loadPlan(tempDir, "SqlServer", 1433);
        Path appRoot = tempDir.resolve("app");

        new DockerDeploymentEmitter().emit(null, appRoot, plan);

        String backup = Files.readString(appRoot.resolve("deploy").resolve("backup.sh"));
        String restore = Files.readString(appRoot.resolve("deploy").resolve("restore.sh"));
        assertTrue(backup.contains("BACKUP DATABASE"), backup);
        assertTrue(restore.contains("RESTORE DATABASE"), restore);
    }

    @Test
    void embeddedEngineShipsNoBackupOrRestoreScript(@TempDir Path tempDir) throws Exception {
        // H2Local runs inside the app process itself -- there is no separate service to dump.
        Path definitionPath = writeDefinition(tempDir, "H2Local", "", 0);
        GeneratedDatabasePlan plan = new UserDatabaseDefinitionLoader().load(definitionPath, null);
        Path appRoot = tempDir.resolve("app");

        new DockerDeploymentEmitter().emit(null, appRoot, plan);

        assertFalse(Files.exists(appRoot.resolve("deploy").resolve("backup.sh")));
        assertFalse(Files.exists(appRoot.resolve("deploy").resolve("restore.sh")));
    }

    @Test
    void everyComposeServiceDeclaresACappedLogDriver(@TempDir Path tempDir) throws Exception {
        // R9.2: Docker's default json-file log driver has no cap of its own -- an emitted compose
        // service with no `logging:` block grows its container's captured stdout/stderr without
        // bound for as long as the container exists. Every service in both compose flavors (the
        // server-engine one with database/proxy/minio/mailhog, and the standalone one used for
        // InMemory/H2Local/H2Server apps) must declare one. Counted against `restart:
        // unless-stopped`, which every service block already carries one-for-one, rather than
        // parsing YAML structure or hardcoding indentation.
        Path serverSrc = Files.createDirectories(tempDir.resolve("server-src"));
        GeneratedDatabasePlan serverPlan = loadPlan(serverSrc, "Postgres", 5432);
        String serverCompose = Files.readString(emitCompose(tempDir.resolve("server-app"), serverPlan));
        assertLogCapPerService(serverCompose);

        Path standaloneSrc = Files.createDirectories(tempDir.resolve("standalone-src"));
        Path definitionPath = writeDefinition(standaloneSrc, "H2Local", "", 0);
        GeneratedDatabasePlan standalonePlan = new UserDatabaseDefinitionLoader().load(definitionPath, null);
        String standaloneCompose = Files.readString(emitCompose(tempDir.resolve("standalone-app"), standalonePlan));
        assertLogCapPerService(standaloneCompose);
    }

    @Test
    void mailhogPublishesSmtpForAHostRunApp(@TempDir Path tempDir) throws Exception {
        // Pigmentampas P7: an app started on the host (_ops/Start-App.ps1) reaches MailHog only
        // through a published 1025 -- the UI port alone left mail-smtp with nothing to connect to.
        Path serverSrc = Files.createDirectories(tempDir.resolve("server-src"));
        String serverCompose = Files.readString(emitCompose(tempDir.resolve("server-app"),
                loadPlan(serverSrc, "Postgres", 5432)));
        assertTrue(serverCompose.contains("- \"127.0.0.1:1025:1025\""), serverCompose);

        Path standaloneSrc = Files.createDirectories(tempDir.resolve("standalone-src"));
        GeneratedDatabasePlan standalonePlan = new UserDatabaseDefinitionLoader()
                .load(writeDefinition(standaloneSrc, "H2Local", "", 0), null);
        String standaloneCompose = Files.readString(emitCompose(tempDir.resolve("standalone-app"), standalonePlan));
        assertTrue(standaloneCompose.contains("- \"127.0.0.1:1025:1025\""), standaloneCompose);
    }

    private static Path emitCompose(Path appRoot, GeneratedDatabasePlan plan) throws Exception {
        new DockerDeploymentEmitter().emit(null, appRoot, plan);
        return appRoot.resolve("docker-compose.yml");
    }

    private static void assertLogCapPerService(String compose) {
        int serviceCount = countOccurrences(compose, "restart: unless-stopped");
        assertTrue(serviceCount >= 3, "expected at least app/proxy/mailhog to declare restart: " + compose);
        assertTrue(compose.contains("driver: json-file"), "must cap logs with the json-file driver: " + compose);
        assertTrue(compose.contains("max-size: \"10m\""), "must set a log size cap: " + compose);
        assertTrue(compose.contains("max-file: \"5\""), "must set a rolled-file count cap: " + compose);
        assertTrue(countOccurrences(compose, "driver: json-file") == serviceCount,
                "every service ('restart: unless-stopped', " + serviceCount
                        + " of them) must carry its own log cap: " + compose);
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int index = 0;
        while ((index = haystack.indexOf(needle, index)) != -1) {
            count++;
            index += needle.length();
        }
        return count;
    }

    @Test
    void proxyHostPortsAreConfigurableViaEnvVarsNotHardcoded(@TempDir Path tempDir) throws Exception {
        // R9.7: a box running the shared multi-app ingress already owns the host's 80/443, so this
        // app's own single-app `proxy` sidecar must be able to move onto different host ports rather
        // than fail to bind. Previously the compose file spelled the literal host-side "80:80" /
        // "443:443" with no way to override it short of hand-editing the generated file.
        Path serverSrc = Files.createDirectories(tempDir.resolve("server-src"));
        GeneratedDatabasePlan serverPlan = loadPlan(serverSrc, "Postgres", 5432);
        String serverCompose = Files.readString(emitCompose(tempDir.resolve("server-app"), serverPlan));
        assertProxyPortsConfigurable(serverCompose);

        Path standaloneSrc = Files.createDirectories(tempDir.resolve("standalone-src"));
        Path definitionPath = writeDefinition(standaloneSrc, "H2Local", "", 0);
        GeneratedDatabasePlan standalonePlan = new UserDatabaseDefinitionLoader().load(definitionPath, null);
        String standaloneCompose = Files.readString(emitCompose(tempDir.resolve("standalone-app"), standalonePlan));
        assertProxyPortsConfigurable(standaloneCompose);
    }

    private static void assertProxyPortsConfigurable(String compose) {
        assertTrue(compose.contains("\"${PROXY_HTTP_PORT:-80}:80\""),
                "the proxy service's HTTP host port must be overridable via PROXY_HTTP_PORT: " + compose);
        assertTrue(compose.contains("\"${PROXY_HTTPS_PORT:-443}:443\""),
                "the proxy service's HTTPS host port must be overridable via PROXY_HTTPS_PORT: " + compose);
        assertFalse(compose.contains("\"80:80\""), "the literal hardcoded host port must be gone: " + compose);
        assertFalse(compose.contains("\"443:443\""), "the literal hardcoded host port must be gone: " + compose);
        // The container's OWN listen port (the right-hand side, matching deploy/Caddyfile's ':443')
        // is a fixed protocol fact, not a deployment choice -- only the host side is configurable.
        assertTrue(compose.contains(":80\""), "container-side port 80 must still be published: " + compose);
        assertTrue(compose.contains(":443\""), "container-side port 443 must still be published: " + compose);
    }

    @Test
    void envExamplesDocumentTheConfigurableProxyPorts(@TempDir Path tempDir) throws Exception {
        GeneratedDatabasePlan serverPlan = loadPlan(Files.createDirectories(tempDir.resolve("server-src2")), "Postgres", 5432);
        String serverEnv = Files.readString(emitAndReadEnvExample(tempDir.resolve("server-app2"), serverPlan));
        assertTrue(serverEnv.contains("PROXY_HTTP_PORT"), serverEnv);
        assertTrue(serverEnv.contains("PROXY_HTTPS_PORT"), serverEnv);

        Path definitionPath = writeDefinition(Files.createDirectories(tempDir.resolve("standalone-src2")), "H2Local", "", 0);
        GeneratedDatabasePlan standalonePlan = new UserDatabaseDefinitionLoader().load(definitionPath, null);
        String standaloneEnv = Files.readString(emitAndReadEnvExample(tempDir.resolve("standalone-app2"), standalonePlan));
        assertTrue(standaloneEnv.contains("PROXY_HTTP_PORT"), standaloneEnv);
        assertTrue(standaloneEnv.contains("PROXY_HTTPS_PORT"), standaloneEnv);
    }

    private static Path emitAndReadEnvExample(Path appRoot, GeneratedDatabasePlan plan) throws Exception {
        new DockerDeploymentEmitter().emit(null, appRoot, plan);
        return appRoot.resolve(".env.example");
    }

    /** The server-engine and the standalone flavour: they are two templates, so every sign-in rule is checked on both. */
    private static final String[] BOTH_FLAVOURS = {"Postgres", "H2Local"};

    private static final String COMPOSE = "docker-compose.yml";
    private static final String ENV_EXAMPLE = ".env.example";

    private static JsonNode config(String authMode) throws Exception {
        return authMode == null ? null
                : new ObjectMapper().readTree("{\"defaults\":{\"auth.mode\":\"" + authMode + "\"}}");
    }

    private static String emitted(Path directory, String engine, JsonNode config, String file) throws Exception {
        Files.createDirectories(directory);
        Path appRoot = directory.resolve("app");
        new DockerDeploymentEmitter().emit(config, appRoot, loadPlan(directory, engine, 5432));
        return Files.readString(appRoot.resolve(file)).replace("\r\n", "\n");
    }

    @Test
    void envExampleShipsNoUsableApiKeyAndSaysHowToMakeOne(@TempDir Path tempDir) throws Exception {
        for (String engine : BOTH_FLAVOURS) {
            String example = emitted(tempDir.resolve(engine), engine, null, ENV_EXAMPLE);

            // Copying the file to .env unchanged must not give anybody a working key.
            example.lines().filter(line -> !line.strip().startsWith("#"))
                    .filter(line -> line.matches("\\s*(export\\s+)?NPDEV_AUTH_API_?KEYS\\s*=.*"))
                    .forEach(line -> assertEquals("", line.substring(line.indexOf('=') + 1).strip(),
                            engine + ": a shipped API key is a key everybody knows: " + line));
            assertTrue(example.lines().anyMatch("NPDEV_AUTH_APIKEYS="::equals),
                    engine + ": the empty line to fill in must be there:\n" + example);
            assertTrue(example.contains("npdev host keys --new"), engine + ": how to make a key:\n" + example);
            assertTrue(example.contains("openssl rand -hex 32"), engine + ": how to make a key without npdev");

            // ...and compose refuses to start while it is still empty.
            String compose = emitted(tempDir.resolve(engine + "-compose"), engine, null, COMPOSE);
            assertTrue(compose.contains("NPDEV_AUTH_APIKEYS: ${NPDEV_AUTH_APIKEYS:?"), engine + ":\n" + compose);
        }
    }

    @Test
    void composeAndEnvExampleUseTheSignInModeTheAppWasConfiguredWith(@TempDir Path tempDir) throws Exception {
        // config.json defaults.auth.mode -> the mode both deployment files must say (null = no config at all)
        String[][] cases = {{null, "apikey"}, {"apiKey", "apikey"}, {"jwt", "jwt"}, {"JWT", "jwt"}};
        for (String engine : BOTH_FLAVOURS) {
            for (String[] c : cases) {
                Path directory = tempDir.resolve(engine + "-" + c[0] + "-" + c[1]);
                String compose = emitted(directory, engine, config(c[0]), COMPOSE);
                String example = Files.readString(directory.resolve("app").resolve(ENV_EXAMPLE)).replace("\r\n", "\n");

                assertTrue(compose.contains("NPDEV_AUTH_MODE: ${NPDEV_AUTH_MODE:-" + c[1] + "}\n"),
                        engine + " configured " + c[0] + ":\n" + compose);
                assertEquals(List.of("NPDEV_AUTH_MODE=" + c[1]),
                        example.lines().filter(line -> line.startsWith("NPDEV_AUTH_MODE=")).toList(),
                        engine + " configured " + c[0] + ":\n" + example);
            }
        }
    }

    @Test
    void aJwtAppStartsWithWorkingSignInDefaultsAndNeedsNoApiKey(@TempDir Path tempDir) throws Exception {
        for (String engine : BOTH_FLAVOURS) {
            Path directory = tempDir.resolve(engine);
            String compose = emitted(directory, engine, config("jwt"), COMPOSE);

            assertTrue(compose.contains("NPDEV_AUTH_APIKEYS: ${NPDEV_AUTH_APIKEYS:-}\n"), engine + ":\n" + compose);
            assertTrue(compose.contains("NPDEV_AUTH_JWT_ISSUER: ${NPDEV_AUTH_JWT_ISSUER:-npdev-app}\n"), compose);
            assertTrue(compose.contains("NPDEV_AUTH_JWT_AUDIENCE: ${NPDEV_AUTH_JWT_AUDIENCE:-npdev-runtime}\n"), compose);
            String publicKey = "/app/data/jwt/jwt-public.pem";
            String privateKey = "/app/data/jwt/jwt-private-pkcs8.pem";
            assertTrue(compose.contains("NPDEV_AUTH_JWT_PUBLICKEYPATH: ${NPDEV_AUTH_JWT_PUBLICKEYPATH:-" + publicKey
                    + "}\n"), compose);
            // '-' and not ':-': an empty value in .env must stay empty (an app that only verifies tokens).
            assertTrue(compose.contains("NPDEV_AUTH_JWT_PRIVATEKEYPATH: ${NPDEV_AUTH_JWT_PRIVATEKEYPATH-" + privateKey
                    + "}\n"), compose);
            // The app writes the key pair on its first start, so it needs a volume the container user can write and
            // that outlives the container: a named one, never a host folder.
            assertTrue(Pattern.compile("(?m)^\\s*- app-data-dir:/app/data\\s*$").matcher(compose).find(), compose);

            String example = Files.readString(directory.resolve("app").resolve(ENV_EXAMPLE)).replace("\r\n", "\n");
            assertTrue(example.lines().noneMatch(line -> line.startsWith("NPDEV_AUTH_APIKEYS=")), example);
            assertTrue(example.lines().noneMatch(line -> line.startsWith("NPDEV_AUTH_JWT_")),
                    "an uncommented empty line would override the compose default: " + example);
            assertTrue(example.contains("# NPDEV_AUTH_JWT_PRIVATEKEYPATH=" + privateKey + "\n"), example);
        }
    }

    @Test
    void anApikeyAppKeepsTheJwtSettingsEmpty(@TempDir Path tempDir) throws Exception {
        for (String engine : BOTH_FLAVOURS) {
            String compose = emitted(tempDir.resolve(engine), engine, config("apiKey"), COMPOSE);
            for (String name : new String[] {"ISSUER", "AUDIENCE", "PUBLICKEYPATH", "PRIVATEKEYPATH"}) {
                assertTrue(compose.contains("NPDEV_AUTH_JWT_" + name + ": ${NPDEV_AUTH_JWT_" + name + ":-}\n"), compose);
            }
        }
    }

    @Test
    void onlyTheProxyPublishesAPortOutsideThisMachine(@TempDir Path tempDir) throws Exception {
        for (String engine : BOTH_FLAVOURS) {
            Path directory = tempDir.resolve(engine);
            String compose = emitted(directory, engine, null, COMPOSE);
            List<String> published = compose.lines().map(String::strip)
                    .filter(line -> line.matches("- \"[^\"]*:\\d+\"")).toList();
            assertTrue(published.size() >= 7, engine + ": app, proxy, mail and monitoring ports: " + published);
            for (String port : published) {
                boolean proxy = port.contains("PROXY_HTTP");
                boolean local = port.startsWith("- \"127.0.0.1:") || port.startsWith("- \"${APP_BIND:-127.0.0.1}:");
                assertEquals(!proxy, local, engine + ": " + port);
            }
            String example = Files.readString(directory.resolve("app").resolve(ENV_EXAMPLE)).replace("\r\n", "\n");
            assertTrue(example.contains("# APP_BIND=0.0.0.0\n"), engine + ":\n" + example);
        }
    }

    @Test
    void grafanaHasNoDefaultPassword(@TempDir Path tempDir) throws Exception {
        for (String engine : BOTH_FLAVOURS) {
            Path directory = tempDir.resolve(engine);
            String compose = emitted(directory, engine, null, COMPOSE);
            assertFalse(compose.contains("change-me"), compose);
            assertFalse(compose.contains("admin/admin"), compose);
            // Compose reads every service, active or not: a required variable here would stop a plain `up`.
            assertTrue(compose.contains("GF_SECURITY_ADMIN_PASSWORD: ${GRAFANA_ADMIN_PASSWORD:-}\n"), compose);
            assertTrue(compose.contains("test -n \"$$GF_SECURITY_ADMIN_PASSWORD\""), compose);
            String example = Files.readString(directory.resolve("app").resolve(ENV_EXAMPLE)).replace("\r\n", "\n");
            assertTrue(example.contains("# GRAFANA_ADMIN_PASSWORD=\n"), example);
        }
    }

    @Test
    void anAppWithoutSignInAsksForAnExplicitYesAndForNoApiKey(@TempDir Path tempDir) throws Exception {
        for (String engine : BOTH_FLAVOURS) {
            Path directory = tempDir.resolve(engine);
            String compose = emitted(directory, engine, config("none"), COMPOSE);

            assertFalse(compose.contains("NPDEV_AUTH_APIKEYS"), engine + ":\n" + compose);
            assertFalse(compose.contains("NPDEV_AUTH_MODE"), engine + ":\n" + compose);
            assertTrue(compose.contains("NPDEV_OPEN_APP: ${NPDEV_OPEN_APP:?This app has no sign-in"), compose);
            // Any other word than yes stops the app too.
            assertTrue(compose.contains("test \"$$NPDEV_OPEN_APP\" = yes"), compose);

            String example = Files.readString(directory.resolve("app").resolve(ENV_EXAMPLE)).replace("\r\n", "\n");
            assertTrue(example.lines().anyMatch("NPDEV_OPEN_APP="::equals), example);
            assertTrue(example.lines().noneMatch(line -> line.startsWith("NPDEV_AUTH_APIKEYS=")), example);
            assertFalse(example.contains("__"), example);

            String withSignIn = emitted(tempDir.resolve(engine + "-key"), engine, config("apiKey"), COMPOSE);
            assertFalse(withSignIn.contains("NPDEV_OPEN_APP"), withSignIn);
        }
    }

    @Test
    void anOlderHostDefinitionDoesNotChangeTheAppsSignInMode(@TempDir Path tempDir) throws Exception {
        for (String engine : BOTH_FLAVOURS) {
            Path directory = Files.createDirectories(tempDir.resolve(engine));
            Files.writeString(directory.resolve("host.definition.json"),
                    "{\"schemaVersion\":\"npdev-host-definition.v1\",\"rung\":1,\"authMode\":\"jwt\"}");

            String compose = emitted(directory, engine, config("apiKey"), COMPOSE);

            assertTrue(compose.contains("NPDEV_AUTH_MODE: ${NPDEV_AUTH_MODE:-apikey}\n"), compose);

            Files.writeString(directory.resolve("host.definition.json"),
                    "{\"schemaVersion\":\"npdev-host-definition.v1\",\"rung\":1,\"authMode\":\"apikey\"}");

            compose = emitted(directory, engine, config("jwt"), COMPOSE);

            assertTrue(compose.contains("NPDEV_AUTH_MODE: ${NPDEV_AUTH_MODE:-jwt}\n"), compose);
        }
    }

    @Test
    void theComposeFileNamesTheServiceThatBackupAndRestoreTarget(@TempDir Path tempDir) throws Exception {
        // Locks the two together: whatever service name docker-compose.yml actually emits for the
        // database is the one backup.sh/restore.sh must exec into. This is the exact seam R9.1 found
        // diverged (compose said "database", the scripts said "postgres").
        GeneratedDatabasePlan plan = loadPlan(tempDir, "Postgres", 5432);
        Path appRoot = tempDir.resolve("app");

        new DockerDeploymentEmitter().emit(null, appRoot, plan);

        String compose = Files.readString(appRoot.resolve("docker-compose.yml"));
        assertTrue(Pattern.compile("(?m)^[ \\t]*database:[ \\t]*$").matcher(compose).find(),
                "compose file must declare a service literally named 'database': " + compose);
    }
}
