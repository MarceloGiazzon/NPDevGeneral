package com.npdev.generator.dbconfig;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LNCH-7: emits a Dockerfile + docker-compose.yml + a Caddy TLS-reverse-proxy recipe into every
 * generated FinalApp, so "deploy this app" has an actual answer beyond a Windows dev machine
 * running H2-over-TCP. Config is entirely environment-variable-driven (never baked into the image),
 * so the same image is promotable across environments.
 *
 * <p>The Dockerfile packages an ALREADY-BUILT bootJar rather than running Gradle inside the image.
 * The reason this design was originally chosen -- generated apps depend on locally-staged NPDev
 * platform jars ({@code runtimehost-libs}, synced via {@code sync-runtimehost-libs.ps1}), not a
 * published Maven repository, so a Docker-internal build would need that whole jar cache copied
 * into the build stage -- is HISTORICAL since D1 (Cold Clone Audit 2026-08-28): the generator now
 * stages the platform jars INSIDE the app at {@code libs/npdev-runtime/}, so a Docker-internal
 * {@code ./gradlew bootJar} would work. Prebuilt-jar packaging is kept anyway: building outside
 * Docker (as the existing {@code _ops} scripts already do) is simpler, faster, and matches how
 * every other NPDev build step works -- Docker's job here is packaging and orchestration, not
 * compilation.</p>
 *
 * <p>R9.2: every LONG-RUNNING service in every emitted compose file (both {@link #dockerComposeServer}
 * and {@link #dockerComposeStandalone}, including the opt-in {@code backup}/{@code observability}
 * profile services added by R9.9/R9.10) also declares {@code logging: driver: json-file, options:
 * {max-size: 10m, max-file: 5}}. The one deliberate exception is {@code backup-verify} -- a ONE-SHOT
 * job meant to be run with {@code docker compose run --rm} and exit, not accumulate logs across
 * restarts it never has. Docker's default json-file driver has NO cap on its own -- before
 * this, a container's captured stdout/stderr (which is everything the app or an engine image logs,
 * regardless of what the runtime host's own rolling {@code logs/app.log} does INSIDE the
 * container) grew without bound on disk for as long as the container existed, the same unbounded
 * growth this item fixed for the bare-launcher path (see {@code OperationalRunbookEmitter}'s
 * {@code app-*.log} retention pruning) and for the runtime host's own file logging
 * (application.properties). 10m x 5 files = 50MB per service before the oldest segment is
 * discarded; {@code docker compose logs -f} still tails live output the same way regardless of
 * driver options. Literal, not sourced from {@link DockerEngineProfile} -- these caps apply to
 * every service (including non-database ones like {@code proxy}/{@code mailhog}/{@code objectstore})
 * identically regardless of engine, so there is no per-engine value to declare in
 * {@code engine-profiles.json}; putting a uniform literal in a profile would be indirection with
 * nothing behind it.</p>
 */
public final class DockerDeploymentEmitter {

    /** One newline. Built from a char code so no escape layer between here and the file
     *  can turn it into a real line break inside a string literal. */
    private static final String NEWLINE = String.valueOf((char) 10);

    /**
     * App settings both compose files hand from .env to the app: a value there reaches the container only if it is
     * listed under {@code environment:}. Defaults are application.properties' own; a number or a boolean needs a real
     * one, because an empty string does not parse. Settings with no fixed name (generic OpenID Connect providers are
     * named per provider) go in the optional {@code .env.app} ({@link #APP_ENV_FILE}).
     */
    private static final String APP_SETTINGS_ENV = """
            # Social sign-in: blank leaves the provider off; blank allowed domains = any.
            NPDEV_OAUTH_GOOGLE_CLIENT_ID: ${NPDEV_OAUTH_GOOGLE_CLIENT_ID:-}
            NPDEV_OAUTH_GOOGLE_CLIENT_SECRET: ${NPDEV_OAUTH_GOOGLE_CLIENT_SECRET:-}
            NPDEV_OAUTH_GITHUB_CLIENT_ID: ${NPDEV_OAUTH_GITHUB_CLIENT_ID:-}
            NPDEV_OAUTH_GITHUB_CLIENT_SECRET: ${NPDEV_OAUTH_GITHUB_CLIENT_SECRET:-}
            NPDEV_AUTH_OAUTH_GOOGLE_ALLOWED_DOMAINS: ${NPDEV_AUTH_OAUTH_GOOGLE_ALLOWED_DOMAINS:-}
            NPDEV_AUTH_OAUTH_GITHUB_ALLOWED_DOMAINS: ${NPDEV_AUTH_OAUTH_GITHUB_ALLOWED_DOMAINS:-}
            NPDEV_AUTH_OAUTH_SIGNUP_ENABLED: ${NPDEV_AUTH_OAUTH_SIGNUP_ENABLED:-false}
            # Public self-signup by e-mail (needs the mail capability).
            NPDEV_AUTH_SIGNUP_ENABLED: ${NPDEV_AUTH_SIGNUP_ENABLED:-false}
            NPDEV_AUTH_SIGNUP_DEFAULT_ROLES: ${NPDEV_AUTH_SIGNUP_DEFAULT_ROLES:-USER}
            NPDEV_AUTH_SIGNUP_ALLOWED_DOMAINS: ${NPDEV_AUTH_SIGNUP_ALLOWED_DOMAINS:-}
            NPDEV_AUTH_PASSWORD_MIN_LENGTH: ${NPDEV_AUTH_PASSWORD_MIN_LENGTH:-8}
            NPDEV_AUTH_INVITE_EXPIRY_HOURS: ${NPDEV_AUTH_INVITE_EXPIRY_HOURS:-168}
            # PDF signing: a blank password falls back to secrets/signature/certificate.pass.
            NPDEV_SIGNATURE_PASSWORD: ${NPDEV_SIGNATURE_PASSWORD:-}
            NPDEV_SIGNATURE_REVOCATION: ${NPDEV_SIGNATURE_REVOCATION:-soft}
            NPDEV_SIGNATURE_TIMESTAMP_URL: ${NPDEV_SIGNATURE_TIMESTAMP_URL:-}
            NPDEV_SIGNATURE_PDF: ${NPDEV_SIGNATURE_PDF:-pades}
            # Web push (an app with notify.webPush.enabled): blank keys = a pair made on first start, in the data volume.
            NPDEV_NOTIFY_WEBPUSH_KEYFILE: ${NPDEV_NOTIFY_WEBPUSH_KEYFILE:-/app/data/webpush/vapid.properties}
            NPDEV_NOTIFY_WEBPUSH_VAPIDPUBLICKEY: ${NPDEV_NOTIFY_WEBPUSH_VAPIDPUBLICKEY:-}
            NPDEV_NOTIFY_WEBPUSH_VAPIDPRIVATEKEY: ${NPDEV_NOTIFY_WEBPUSH_VAPIDPRIVATEKEY:-}
            """;

    /** The app service's optional extra settings file. {@code .env.*} is already kept out of Git and of the image. */
    private static final String APP_ENV_FILE = """
            # Optional: any setting not listed under environment: (one listed there is ignored here). Docker Compose 2.24+.
            env_file:
              - path: .env.app
                required: false
            """;

    /**
     * Fills the two markers of a compose template, each block indented as its marker line is: the two compose text
     * blocks do not have the same left margin, so a block cannot carry an indentation of its own.
     */
    private static String withAppSettings(String compose) {
        return splice(splice(compose, "__APP_ENV_FILE__", APP_ENV_FILE), "__APP_SETTINGS_ENV__", APP_SETTINGS_ENV);
    }

    private static String splice(String compose, String marker, String block) {
        int at = compose.indexOf(marker);
        int lineStart = compose.lastIndexOf(NEWLINE, at) + 1;
        return compose.substring(0, lineStart)
                + block.indent(at - lineStart).stripTrailing()
                + compose.substring(at + marker.length());
    }

    /** The sign-in settings of both compose files for an app configured with API keys (see {@link AppAuthMode}). */
    private static final String APIKEY_AUTH_ENV = """
            NPDEV_AUTH_MODE: ${NPDEV_AUTH_MODE:-apikey}
            # NOTE the missing underscore before KEYS: Spring Boot's relaxed env-var
            # binding strips hyphens from the property name entirely rather than mapping
            # them to underscores, so 'npdev.auth.api-keys' binds from NPDEV_AUTH_APIKEYS,
            # not the more intuitive NPDEV_AUTH_API_KEYS (which would silently no-op).
            NPDEV_AUTH_APIKEYS: ${NPDEV_AUTH_APIKEYS:?NPDEV_AUTH_APIKEYS must be set in .env}
            # REG-9: JWT signing/verification keys, supplied by env var so no key file is
            # baked into the image. Only consumed when NPDEV_AUTH_MODE=jwt (harmless empty
            # in the default apikey mode), so these are optional rather than fail-fast.
            # Same relaxed-binding hyphen-stripping as APIKEYS above: 'private-key-path'
            # binds from NPDEV_AUTH_JWT_PRIVATEKEYPATH (no underscore before KEYPATH), NOT
            # NPDEV_AUTH_JWT_PRIVATE_KEY_PATH (which silently no-ops). Point these at files
            # mounted into the container (e.g. via a secrets volume), not into the image.
            # A verify-only deployment sets only the PUBLIC key; a full issuer sets both.
            # StartupValidator fails fast at boot if a path is set but unreadable.
            NPDEV_AUTH_JWT_ISSUER: ${NPDEV_AUTH_JWT_ISSUER:-}
            NPDEV_AUTH_JWT_AUDIENCE: ${NPDEV_AUTH_JWT_AUDIENCE:-}
            NPDEV_AUTH_JWT_PUBLICKEYPATH: ${NPDEV_AUTH_JWT_PUBLICKEYPATH:-}
            NPDEV_AUTH_JWT_PRIVATEKEYPATH: ${NPDEV_AUTH_JWT_PRIVATEKEYPATH:-}
            """;

    /**
     * The same settings for an app configured with {@code jwt} sign-in: it starts with working defaults and needs no API
     * key. The private key path uses {@code -} and not {@code :-}, so an empty value in .env stays empty (an app that
     * only verifies tokens).
     */
    private static final String JWT_AUTH_ENV = """
            # This app was configured with jwt sign-in (accounts with a password), so that is the default here.
            NPDEV_AUTH_MODE: ${NPDEV_AUTH_MODE:-jwt}
            # Not used while the mode is jwt; with NPDEV_AUTH_MODE=apikey the app refuses to start without a key.
            # No underscore before KEYS: Spring Boot strips hyphens from 'npdev.auth.api-keys'.
            NPDEV_AUTH_APIKEYS: ${NPDEV_AUTH_APIKEYS:-}
            # The app signs its own sign-in tokens. With no file at these paths it makes an RSA pair on its first start,
            # under /app/data (a named volume: kept across restarts and redeploys; removing it signs everyone out).
            # Your own keys: put them in ./secrets and point the paths at /app/secrets/. An app that only verifies
            # tokens sets the private key path to nothing in .env.
            NPDEV_AUTH_JWT_ISSUER: ${NPDEV_AUTH_JWT_ISSUER:-%s}
            NPDEV_AUTH_JWT_AUDIENCE: ${NPDEV_AUTH_JWT_AUDIENCE:-%s}
            NPDEV_AUTH_JWT_PUBLICKEYPATH: ${NPDEV_AUTH_JWT_PUBLICKEYPATH:-%s}
            NPDEV_AUTH_JWT_PRIVATEKEYPATH: ${NPDEV_AUTH_JWT_PRIVATEKEYPATH-%s}
            """.formatted(AppAuthMode.JWT_ISSUER, AppAuthMode.JWT_AUDIENCE,
            AppAuthMode.JWT_PUBLIC_KEY_PATH, AppAuthMode.JWT_PRIVATE_KEY_PATH);

    /**
     * The mode and API key lines of both {@code .env.example} files. The key line is EMPTY on purpose: a value shipped
     * here would be a key everybody knows, in every app copied from this file.
     */
    private static final String APIKEY_AUTH_EXAMPLE = """
            NPDEV_AUTH_MODE=apikey
            # The API keys this app accepts, sent as X-Api-Key. Empty on purpose: compose refuses to start until you set
            # one, and the app refuses a 'change-me' key and, under the prod profile, a key shorter than 24 characters.
            # Make your own with one of:
            #   npdev host keys --new --app <this app's folder>    (prints it; also rewrites its secrets/api-key.env)
            #   openssl rand -hex 32
            # and write it as <key>=tenant:actor:ROLE, for example NPDEV_AUTH_APIKEYS=<your key>=prod:deploy:ADMIN
            # Format: key=tenant:actor:ROLE1|ROLE2;another-key=tenant:actor:ROLE
            # NOTE: the env var name has no underscore before "APIKEYS" -- Spring Boot's relaxed
            # binding strips hyphens from 'npdev.auth.api-keys' rather than mapping them to
            # underscores. See the comment in docker-compose.yml if this looks like a typo.
            NPDEV_AUTH_APIKEYS=
            """;

    private static final String JWT_AUTH_EXAMPLE = """
            # This app signs people in with accounts (jwt): that is what it was configured with.
            NPDEV_AUTH_MODE=jwt
            # API keys are not used while the mode is jwt. Only if you change NPDEV_AUTH_MODE to apikey, make a key
            # (`npdev host keys --new --app <this app's folder>` or `openssl rand -hex 32`) and set it:
            # NPDEV_AUTH_APIKEYS=<your key>=prod:deploy:ADMIN
            """;

    /**
     * An app generated without sign-in ({@code auth.mode} none). Compose refuses to start until somebody writes the
     * yes, because everyone who reaches the app reads and changes its data; the start command refuses any other word.
     */
    private static final String NONE_AUTH_ENV = """
            # This app was configured without sign-in: whoever reaches it can read and change all of its data.
            NPDEV_OPEN_APP: ${NPDEV_OPEN_APP:?This app has no sign-in, so anyone who reaches it can read and change its data. To run it like that, set NPDEV_OPEN_APP=yes in .env}
            """;

    /** Same command as the Dockerfile's ENTRYPOINT, behind the check. */
    private static final String OPEN_APP_GUARD = """
            entrypoint:
              - /bin/sh
              - -c
              - 'test "$$NPDEV_OPEN_APP" = yes || { echo "This app has no sign-in. To run it like that, set NPDEV_OPEN_APP=yes in .env"; exit 1; }; exec java -jar /app/app.jar'
            """;

    private static final String NONE_AUTH_EXAMPLE = """
            # This app has NO sign-in (auth.mode none in its config.json): whoever reaches it can read and change all of
            # its data. To run it like that, write yes. For accounts or API keys, change auth.mode and generate it again.
            NPDEV_OPEN_APP=
            """;

    private static final String NONE_JWT_EXAMPLE = """
            # No sign-in keys: this app has no sign-in.
            """;

    /** The JWT key lines of the {@code .env.example} of an API-key app: all off. */
    private static final String APIKEY_JWT_EXAMPLE = """
            # REG-9: JWT keys -- only used when NPDEV_AUTH_MODE=jwt (leave blank for apikey mode).
            # Supply keys via mounted files so nothing is baked into the image. Same relaxed-binding
            # hyphen stripping as APIKEYS: use NPDEV_AUTH_JWT_PRIVATEKEYPATH / _PUBLICKEYPATH (no
            # underscore before KEYPATH), NOT ..._PRIVATE_KEY_PATH (silently no-ops). A verify-only
            # deployment sets only the PUBLIC key; a full token issuer sets both. Startup fails fast
            # if a path is set but unreadable.
            # NPDEV_AUTH_JWT_ISSUER=https://issuer.example.com
            # NPDEV_AUTH_JWT_AUDIENCE=npdev-runtime
            # NPDEV_AUTH_JWT_PUBLICKEYPATH=/run/secrets/jwt-public.pem
            # NPDEV_AUTH_JWT_PRIVATEKEYPATH=/run/secrets/jwt-private.pem
            """;

    /** The same lines for a jwt app: the compose defaults, commented so nothing here overrides them. */
    private static final String JWT_JWT_EXAMPLE = """
            # Sign-in tokens (jwt). Nothing to set: with no key at these paths the app makes its own RSA signing pair on
            # its first start, in the data volume, and keeps it across restarts and redeploys (removing that volume signs
            # everyone out). These are the defaults:
            # NPDEV_AUTH_JWT_ISSUER=%s
            # NPDEV_AUTH_JWT_AUDIENCE=%s
            # NPDEV_AUTH_JWT_PUBLICKEYPATH=%s
            # NPDEV_AUTH_JWT_PRIVATEKEYPATH=%s
            # Your own keys instead: put them in ./secrets, readable by the container user (chmod 644), and point the two
            # paths at /app/secrets/<file>. An app that only checks tokens another system issues needs the public key only:
            # set the private key path with nothing after the '='. Same hyphen stripping as APIKEYS: the name ends in
            # PRIVATEKEYPATH, not PRIVATE_KEY_PATH (which silently does nothing).
            """.formatted(AppAuthMode.JWT_ISSUER, AppAuthMode.JWT_AUDIENCE,
            AppAuthMode.JWT_PUBLIC_KEY_PATH, AppAuthMode.JWT_PRIVATE_KEY_PATH);

    /** The commented form of {@link #APP_SETTINGS_ENV} for both {@code .env.example} files. */
    private static final String APP_SETTINGS_ENV_EXAMPLE = """

            # Social sign-in (Google, GitHub): set both lines of a provider; blank = off. Allowed domains: a comma
            # list of e-mail domains (blank = any).
            # NPDEV_OAUTH_GOOGLE_CLIENT_ID=
            # NPDEV_OAUTH_GOOGLE_CLIENT_SECRET=
            # NPDEV_OAUTH_GITHUB_CLIENT_ID=
            # NPDEV_OAUTH_GITHUB_CLIENT_SECRET=
            # NPDEV_AUTH_OAUTH_GOOGLE_ALLOWED_DOMAINS=
            # NPDEV_AUTH_OAUTH_GITHUB_ALLOWED_DOMAINS=
            # A provider sign-in works only for people who already have an account. true = it also creates the
            # account for anyone with a Google or GitHub login (limit them with the allowed domains above).
            # NPDEV_AUTH_OAUTH_SIGNUP_ENABLED=false
            # Public self-signup by e-mail (needs the mail capability).
            # NPDEV_AUTH_SIGNUP_ENABLED=false
            # NPDEV_AUTH_SIGNUP_DEFAULT_ROLES=USER
            # NPDEV_AUTH_SIGNUP_ALLOWED_DOMAINS=
            # NPDEV_AUTH_PASSWORD_MIN_LENGTH=8
            # NPDEV_AUTH_INVITE_EXPIRY_HOURS=168
            # PDF signing: a blank password falls back to secrets/signature/certificate.pass.
            # NPDEV_SIGNATURE_PASSWORD=
            # NPDEV_SIGNATURE_REVOCATION=soft
            # NPDEV_SIGNATURE_TIMESTAMP_URL=
            # NPDEV_SIGNATURE_PDF=pades
            # Web push (only with notify.webPush.enabled): your own key pair instead of the one made on first start.
            # NPDEV_NOTIFY_WEBPUSH_VAPIDPUBLICKEY=
            # NPDEV_NOTIFY_WEBPUSH_VAPIDPRIVATEKEY=
            # Real mail servers: STARTTLS is used whenever the server offers it.
            # NPDEV_MAIL_SMTP_STARTTLS=true

            # Any other setting goes in a .env.app file next to this one (optional, Docker Compose 2.24+).
            # Generic OpenID Connect providers are set there, for one:
            #   NPDEV_AUTH_OIDC_PROVIDERS=kc
            #   NPDEV_AUTH_OIDC_KC_ISSUER=https://idp.example.com/realms/main
            #   NPDEV_AUTH_OIDC_KC_CLIENT_ID=my-app
            #   NPDEV_AUTH_OIDC_KC_CLIENT_SECRET=
            """;

    public void emit(JsonNode config, Path finalAppRoot, GeneratedDatabasePlan plan) throws Exception {
        if (finalAppRoot == null) {
            return;
        }
        Path root = finalAppRoot.toAbsolutePath().normalize();
        Files.createDirectories(root);

        int serverPort = readInt(config, 8080, "runtime", "serverPort");
        String appId = plan == null ? "npdev-app" : plan.appId();
        if (appId == null || appId.isBlank()) {
            appId = "npdev-app";
        }
        String jarName = "FinalExec-0.1.0.jar";
        // Only a model generated with db.engine=Postgres actually has the JDBC/DataSource wiring
        // StartupValidator requires for npdev.runtime.mode=postgres (confirmed live: an InMemory-
        // engine app throws "DataSource bean is required when mode=postgres" even with a healthy
        // Postgres container sitting right next to it -- the two engines are baked in at generation
        // time, not swappable via env vars alone). Apps generated with InMemory/H2Local/H2Server
        // get a standalone compose that runs them in their own native (dev/test-only) storage mode.
        // E15/P1: was `plan.engine() == DatabaseEngine.POSTGRES`, which is why a MySQL app got the
        // STANDALONE compose -- no database service at all -- while its _ops toolbox threw. The
        // question is not "is this Postgres" but "does this engine run in a container we can
        // compose", and the profile answers it for every engine at once.
        DockerEngineProfile profile = plan == null ? null : DockerEngineProfiles.of(plan.engine());
        boolean serverEngine = profile != null && profile.isContainerBacked();
        // Backup ships only where the profile declares both commands (validate() enforces
        // both-or-neither). SQL Server's BACKUP DATABASE writes INSIDE the container, so its dump is
        // a file rather than a stream: its profile is backupMode "server-file" (BKP-1) and the
        // scripts below move the .bak out with `docker compose cp` / the data-volume mount.
        boolean hasBackup = serverEngine && profile.backupCommand() != null && !profile.backupCommand().isBlank()
                && profile.restoreCommand() != null && !profile.restoreCommand().isBlank();

        write(root.resolve("Dockerfile"), dockerfile(jarName, serverPort));
        // Hosting (P6): additive, self-building variant for platforms whose onboarding is "connect
        // your repository and we will build it" (Render, Koyeb, Fly) rather than accepting a
        // pre-built image. The plain Dockerfile above stays the default -- building outside Docker
        // is faster and matches every other NPDev build step.
        write(root.resolve("Dockerfile.build"), dockerfileSelfBuilding(jarName, serverPort, readAppJavaVersion(root)));
        String authMode = AppAuthMode.of(config);
        boolean noSignIn = AppAuthMode.NONE.equals(authMode);
        boolean jwtSignIn = AppAuthMode.JWT.equals(authMode);
        String compose = withAppSettings(splice(
                serverEngine ? dockerComposeServer(appId, serverPort, profile) : dockerComposeStandalone(appId, serverPort),
                "__AUTH_ENV__", noSignIn ? NONE_AUTH_ENV : jwtSignIn ? JWT_AUTH_ENV : APIKEY_AUTH_ENV));
        compose = noSignIn ? splice(compose, "__OPEN_APP_GUARD__", OPEN_APP_GUARD)
                : compose.replaceFirst("(?m)^ *__OPEN_APP_GUARD__\\R", "");
        // R9.9/R9.10: both the scheduled-backup profile (server-engine apps only -- there is no
        // `database` service to back up on a standalone/embedded engine) and the observability
        // profile (every engine -- it only scrapes the `app` service) are spliced into the base
        // compose text rather than templated into dockerComposeServer/dockerComposeStandalone
        // directly, so those two methods stay focused on ONE concern (the app + its storage engine)
        // and the two opt-in profiles stay independently readable/testable. The splice point's
        // indentation is DETECTED from the base template (see topLevelIndent) rather than assumed --
        // dockerComposeServer's own top-level 'services:'/'volumes:' keys are NOT at column 0 (a
        // %s placeholder that itself starts at column 0, for the per-engine containerEnv block,
        // forces the whole text block's common-indentation strip to 0), while dockerComposeStandalone
        // has no such placeholder and IS stripped to column 0. Hardcoding either assumption here
        // would silently misindent one of the two flavors' spliced services.
        int baseIndent = topLevelIndent(compose);
        StringBuilder extraServices = new StringBuilder();
        StringBuilder extraVolumes = new StringBuilder();
        if (hasBackup) {
            extraServices.append(backupSidecarComposeBlock(profile, baseIndent));
            extraServices.append(backupVerifyDbComposeBlock(profile, baseIndent));
            extraServices.append(backupVerifyComposeBlock(profile, baseIndent));
            extraVolumes.append(line(baseIndent + 2, "backup-verify-scratch:"));
        }
        extraServices.append(observabilityProxyComposeBlock(serverPort, baseIndent));
        extraServices.append(observabilityPrometheusComposeBlock(baseIndent));
        extraServices.append(observabilityAlertmanagerComposeBlock(baseIndent));
        extraServices.append(observabilityGrafanaComposeBlock(baseIndent));
        extraVolumes.append(line(baseIndent + 2, "prometheus-data:"));
        extraVolumes.append(line(baseIndent + 2, "grafana-data:"));
        compose = insertBeforeTopLevelKey(compose, baseIndent, "volumes", extraServices.toString());
        compose = compose + extraVolumes;
        write(root.resolve("docker-compose.yml"), compose);
        String dbName = serverEngine && plan.resolvedDatabaseName() != null && !plan.resolvedDatabaseName().isBlank()
                ? plan.resolvedDatabaseName()
                : appId.replace('-', '_');
        String envExample = serverEngine ? envExampleServer(dbName, profile) : envExampleStandalone();
        write(root.resolve(".env.example"), splice(
                splice(envExample, "__AUTH_EXAMPLE__",
                        noSignIn ? NONE_AUTH_EXAMPLE : jwtSignIn ? JWT_AUTH_EXAMPLE : APIKEY_AUTH_EXAMPLE),
                "__JWT_EXAMPLE__", noSignIn ? NONE_JWT_EXAMPLE : jwtSignIn ? JWT_JWT_EXAMPLE : APIKEY_JWT_EXAMPLE));
        write(root.resolve("deploy").resolve("Caddyfile"), caddyfile(serverPort));
        write(root.resolve(".dockerignore"), dockerIgnore());
        if (hasBackup) {
            // LNCH-9/R9.1: backup/restore ships for every container-backed engine whose profile
            // declares the commands (Postgres, MySQL today) -- InMemory/H2Local/H2Server are
            // dev/test engines embedded in the app process (see the standalone compose comment
            // above); their "backup" story is documented file-copy semantics (docs/DEPLOYMENT.md),
            // not a script, since there's no separate service to dump.
            write(root.resolve("deploy").resolve("backup.sh"), backupScript(profile));
            write(root.resolve("deploy").resolve("restore.sh"), restoreScript(profile));
            // R9.9: the scheduled sidecar (nightly dump + retention pruning) and the scratch-restore
            // verify mode, both opt-in via `docker compose --profile backup ...` -- see the compose
            // blocks above for the services that mount and run these.
            write(root.resolve("deploy").resolve("backup-sidecar.sh"), backupSidecarScript(profile));
            write(root.resolve("deploy").resolve("backup-verify.sh"), backupVerifyScript(profile));
        }
        // R9.10: the observability profile -- opt-in via `docker compose --profile observability
        // ...` -- ships for EVERY engine (it only scrapes the `app` service's actuator endpoint, not
        // the database), so these are emitted unconditionally, unlike the backup profile above.
        // prometheus.yml/alert-rules.yml are mounted read-only VERBATIM (no runtime substitution --
        // they hold no secret): Prometheus scrapes the `actuator-proxy` sidecar, not the app
        // directly, and that sidecar is the only piece holding the per-app SUPER_USER_KEY secret --
        // see actuator-proxy.conf.template's own comment for why IT does need runtime substitution.
        write(root.resolve("deploy").resolve("observability").resolve("prometheus.yml"), observabilityPrometheusConfigYaml());
        write(root.resolve("deploy").resolve("observability").resolve("alert-rules.yml"), observabilityAlertRulesYaml());
        write(root.resolve("deploy").resolve("observability").resolve("alertmanager.yml"), observabilityAlertmanagerYaml());
        write(root.resolve("deploy").resolve("observability").resolve("actuator-proxy.conf.template"),
                observabilityActuatorProxyConfTemplate(serverPort));
        write(root.resolve("deploy").resolve("observability").resolve("grafana").resolve("provisioning")
                .resolve("datasources").resolve("datasource.yml"), observabilityGrafanaDatasourceYaml());
        write(root.resolve("deploy").resolve("observability").resolve("grafana").resolve("provisioning")
                .resolve("dashboards").resolve("dashboards.yml"), observabilityGrafanaDashboardProviderYaml());
        write(root.resolve("deploy").resolve("observability").resolve("grafana").resolve("dashboards")
                .resolve("npdev-app-overview.json"), observabilityGrafanaDashboardJson());
    }

    /** Renders one indented YAML line, ending in {@link #NEWLINE}. */
    private static String line(int indent, String content) {
        return " ".repeat(indent) + content + NEWLINE;
    }

    private static final Pattern TOP_LEVEL_COMPOSE_KEY = Pattern.compile("(?m)^( *)services:$");

    /**
     * The actual left margin of {@code dockerComposeServer}/{@code dockerComposeStandalone}'s
     * top-level {@code services:}/{@code volumes:} keys, DETECTED rather than assumed -- see the
     * caller's comment for why the two flavors do not share one hardcoded value.
     */
    private static int topLevelIndent(String compose) {
        Matcher matcher = TOP_LEVEL_COMPOSE_KEY.matcher(compose);
        if (!matcher.find()) {
            throw new IllegalStateException("compose template has no top-level 'services:' key to anchor on");
        }
        return matcher.group(1).length();
    }

    /**
     * Splices {@code block} in just before the top-level {@code key:} section of an already-rendered
     * compose YAML string, at the SAME left margin that section already uses -- used to add opt-in
     * profile services after the base {@code dockerComposeServer}/{@code dockerComposeStandalone}
     * template without threading more {@code %s} placeholders through those already-large
     * {@code .formatted()} calls.
     */
    private static String insertBeforeTopLevelKey(String yaml, int indent, String key, String block) {
        if (block.isEmpty()) {
            return yaml;
        }
        String marker = NEWLINE + " ".repeat(indent) + key + ":" + NEWLINE;
        int idx = yaml.indexOf(marker);
        if (idx < 0) {
            throw new IllegalStateException(
                    "compose template has no top-level '" + key + ":' section to splice services before");
        }
        return yaml.substring(0, idx + 1) + block + yaml.substring(idx + 1);
    }

    private static String dockerfile(String jarName, int serverPort) {
        return """
                # LNCH-7: packages an already-built bootJar (see class javadoc for why this is not a
                # multi-stage Gradle build). Build the jar first: ./gradlew bootJar (or the existing
                # _ops/Build-FinalApp.ps1), THEN docker compose build/up.
                FROM eclipse-temurin:21-jre-alpine

                # A non-root runtime user: the image never needs root once the jar is copied in.
                RUN addgroup -S npdev && adduser -S npdev -G npdev
                WORKDIR /app
                COPY build/libs/%s app.jar
                # StrictExecutionValidator (governed-mode integrity guard) needs the actual
                # npdev-generated/ source tree present on disk at runtime, not just compiled into
                # the jar -- it hashes this directory against a signature file to detect post-
                # generation tampering (confirmed live: "Strict execution requires a generated root
                # in governed mode" when this COPY was missing). It's small (JSON manifests + a
                # handful of generated .java files), so shipping it alongside the jar is cheap.
                COPY npdev-generated ./npdev-generated
                # These are the directories the app writes; docker-compose.yml mounts a volume on each. A new
                # named volume takes the content AND ownership of the image directory it covers, and a mount
                # point missing from the image is created root-owned, so create them all and hand /app to the
                # non-root user before the first run (else: AccessDeniedException at boot).
                RUN mkdir -p data/files logs runtime-data npdev-external-ai-packs secrets && chown -R npdev:npdev /app
                USER npdev

                EXPOSE %d
                ENV SERVER_PORT=%d
                # Hosting (P3): the JVM reads JAVA_TOOL_OPTIONS itself, so this works with the
                # exec-form ENTRYPOINT below. A JAVA_OPTS variable would NOT -- there is no shell in
                # the entrypoint to expand it, which is why the usual hosting advice silently
                # does nothing here. 65%% of the container beats the 25%% default and fits a
                # 512 MB free tier; override by setting JAVA_TOOL_OPTIONS in the environment.
                ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=65 -XX:+ExitOnOutOfMemoryError -Xss256k"

                # Config is entirely environment-variable-driven (see .env.example) -- nothing
                # environment-specific is baked into the image, so the same image promotes across
                # environments unchanged.
                ENTRYPOINT ["java", "-jar", "/app/app.jar"]
                """.formatted(jarName, serverPort, serverPort);
    }

    /**
     * Hosting (P6): additive self-building variant of {@link #dockerfile}, for platforms whose
     * onboarding is "connect your repository and we will build it" (Render, Koyeb, Fly) rather than
     * accepting a pre-built image. The original reason this never worked -- generated apps depended
     * on locally-staged platform jars -- is historical: {@code FinalAppAssembler} now stages the
     * platform jars inside the app at {@code libs/npdev-runtime/} and bakes an app-relative
     * {@code npdevRuntimeHostLibsDir=libs/npdev-runtime} into {@code gradle.properties}, so a
     * Docker-internal {@code ./gradlew bootJar} needs nothing outside the copied source tree.
     */
    private static String dockerfileSelfBuilding(String jarName, int serverPort, int appJavaVersion) {
        // The runtime stays on JRE 21 (it runs code compiled for 17); it only moves up when the app's
        // own toolchain is newer than 21, because a JRE cannot run bytecode newer than itself.
        int runtimeJavaVersion = Math.max(21, appJavaVersion);
        return """
                # Hosting (P6): self-building variant of ../Dockerfile, for platforms that build from
                # your repository (Render, Koyeb, Fly "connect your repo" onboarding) rather than
                # accepting a pre-built image. Keep BOTH files -- the plain Dockerfile stays the
                # default because building outside Docker is faster and matches every other NPDev
                # build step; this one is additive, only for platforms that require it.
                # The build stage's JDK is the app's OWN Java toolchain (npdevAppJavaVersion in
                # gradle.properties). A different JDK here makes Gradle try to download the one the app
                # asks for, and that download fails on Alpine ("Unpacked JDK archive does not contain a
                # Java home"), which is what Render's first build of this file hit.
                FROM eclipse-temurin:%4$d-jdk-alpine AS build
                WORKDIR /src
                COPY . .
                # `sh ./gradlew`, not `./gradlew`: a repository made on Windows stores gradlew without
                # its executable bit (git add on NTFS records mode 100644), and the Linux build host
                # would answer "permission denied" for the direct call.
                RUN sh ./gradlew --no-daemon bootJar

                FROM eclipse-temurin:%5$d-jre-alpine

                # A non-root runtime user: the image never needs root once the jar is copied in.
                RUN addgroup -S npdev && adduser -S npdev -G npdev
                WORKDIR /app
                COPY --from=build /src/build/libs/%s app.jar
                # StrictExecutionValidator (governed-mode integrity guard) needs the actual
                # npdev-generated/ source tree present on disk at runtime -- see ../Dockerfile's
                # comment on the identical COPY. Copied from the build stage here since there is no
                # local checkout in the runtime stage to copy it from directly.
                COPY --from=build /src/npdev-generated ./npdev-generated
                # The directories the app writes -- see ../Dockerfile's comment on the identical line.
                RUN mkdir -p data/files logs runtime-data npdev-external-ai-packs secrets && chown -R npdev:npdev /app
                USER npdev

                EXPOSE %d
                ENV SERVER_PORT=%d
                # Hosting (P3): the JVM reads JAVA_TOOL_OPTIONS itself, so this works with the
                # ENTRYPOINT below. A JAVA_OPTS variable would NOT -- the entrypoint never passes it
                # to java, which is why the usual hosting advice silently does nothing here. 65%% of
                # the container beats the 25%% default and fits a 512 MB free
                # tier; override by setting JAVA_TOOL_OPTIONS in the environment.
                ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=65 -XX:+ExitOnOutOfMemoryError -Xss256k"

                # Config is entirely environment-variable-driven (see .env.example) -- nothing
                # environment-specific is baked into the image, so the same image promotes across
                # environments unchanged.
                # The port is the one thing the PLATFORM decides: Render, Koyeb and the like inject PORT.
                # `ENV SERVER_PORT` above would beat application.properties' ${PORT:${SERVER_PORT:8080}}
                # (an environment variable outranks a file), so the app listened on %2$d while the host
                # waited on $PORT, and Render restarted the deploy once it noticed the open port. A
                # command-line argument outranks both, so the entrypoint hands the app the port to use:
                # $PORT when the platform sets it, else SERVER_PORT. `exec` keeps java as PID 1 so it
                # still receives the stop signal; JAVA_TOOL_OPTIONS is read by the JVM itself.
                ENTRYPOINT ["sh", "-c", "exec java -jar /app/app.jar --server.port=${PORT:-${SERVER_PORT}}"]
                """.formatted(jarName, serverPort, serverPort, appJavaVersion, runtimeJavaVersion);
    }

    /**
     * The Java version the generated app's Gradle build asks for: the last {@code npdevAppJavaVersion}
     * line of the app's {@code gradle.properties} (the assembler appends it, and Gradle lets a later
     * duplicate win), or 17 -- the fallback {@code build.gradle} itself uses -- when the file or the
     * line is missing.
     */
    private static int readAppJavaVersion(Path root) {
        Path props = root.resolve("gradle.properties");
        if (Files.isRegularFile(props)) {
            try {
                Matcher m = Pattern.compile("(?m)^\\s*npdevAppJavaVersion\\s*=\\s*(\\d+)\\s*$")
                        .matcher(Files.readString(props, StandardCharsets.UTF_8));
                String last = null;
                while (m.find()) {
                    last = m.group(1);
                }
                if (last != null) {
                    return Integer.parseInt(last);
                }
            } catch (java.io.IOException | NumberFormatException ignored) {
                // fall through to the default
            }
        }
        return 17;
    }

    /**
     * The deployment compose, for ANY container-backed engine.
     *
     * <p>E15/P1. Everything engine-specific -- the service image, its environment, its healthcheck,
     * its data volume path and the app's JDBC URL -- comes from {@link DockerEngineProfile}. The
     * service is still called {@code database} rather than {@code postgres} so the compose file
     * reads the same on every engine, which is the point: a user following the same instructions
     * with a different engine should see the same words.
     */
    private static String dockerComposeServer(String appId, int serverPort, DockerEngineProfile profile) {
        return """
                # LNCH-7: Postgres-first deployment. `docker compose up --build` runs the app +
                # Postgres, both healthchecked, app waiting on Postgres before starting. The optional
                # `proxy` profile (`docker compose --profile proxy up`) adds a Caddy TLS-terminating
                # reverse proxy in front (see deploy/Caddyfile) -- generated apps never terminate TLS
                # themselves. The optional `objectstore` profile
                # (`docker compose --profile objectstore up`) adds a local S3-compatible service for
                # LNCH-14's file-store adapter -- set NPDEV_FILESTORE_PROVIDER=objectstore in
                # .env to point the app at it instead of the default in-process file store (see
                # docs/DEPLOYMENT.md for the one-time bucket-creation step, and for production
                # alternatives -- the bundled service is a dev/test convenience, not for production
                # data). The optional `smtp`
                # profile (`docker compose --profile smtp up`) adds a MailHog SMTP catcher for
                # LNCH-11's mail-smtp adapter -- which adapter a given app actually uses is decided
                # by the model's own capability binding (adapter: mail-inproc vs mail-smtp,
                # authored at generation time, same as persistence's repository/postgres/memory
                # choice), not by an env var; this profile just gives an app built against
                # mail-smtp a real SMTP endpoint to hit. View caught mail at http://localhost:8025.
                #
                # First run: copy .env.example to .env and set real secrets before `docker compose up`.
                name: %s

                services:
                  app:
                    build: .
                    depends_on:
                      database:
                        condition: service_healthy
                    __APP_ENV_FILE__
                    environment:
                      SPRING_PROFILES_ACTIVE: ${SPRING_PROFILES_ACTIVE:-prod,postgres}
                      # StartupValidator requires this whenever the 'postgres' Spring profile is
                      # active (confirmed live: "Spring profile 'postgres' requires
                      # npdev.runtime.mode=postgres") -- the two are deliberately independent knobs
                      # (Spring profile selects config files, runtime.mode selects the adapter), so
                      # both must agree.
                      # `postgres` here names the JDBC STORAGE MODE, not the engine -- it is the
                      # value CapabilityAdapterResolver and PluginExecutionPolicyEvaluator test for
                      # on every JDBC engine. Which engine this app actually speaks is pinned by
                      # npdev.database.engine in application-npdev-db.properties, baked at
                      # generation time. Renaming the mode to `jdbc` would be a platform-wide
                      # breaking change with its own codemod; it is not smuggled into this one.
                      NPDEV_RUNTIME_MODE: postgres
                      NPDEV_DATABASE_ENGINE: %s
                      SPRING_DATASOURCE_URL: %s
                      SPRING_DATASOURCE_DRIVER_CLASS_NAME: %s
                      SPRING_DATASOURCE_USERNAME: ${DB_USER:-npdev}
                      SPRING_DATASOURCE_PASSWORD: ${DB_PASSWORD:?DB_PASSWORD must be set in .env}
                      __AUTH_ENV__
                      # SEC-10: base64 of 32 random bytes; encrypts the authenticator-app (MFA) secrets
                      # at rest. Blank = stored unencrypted, with a warning at boot. Never change it
                      # once set: secrets encrypted with the old key can no longer be read.
                      NPDEV_AUTH_MFA_SECRET_KEY: ${NPDEV_AUTH_MFA_SECRET_KEY:-}
                      # Trusted proxies in front of the app: the login limits read that many entries of X-Forwarded-For.
                      NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS: ${NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS:-1}
                      # Which other sites may show the app in a frame ('self' = none); true opens /v3/api-docs to anyone.
                      NPDEV_SECURITY_HEADERS_FRAME_ANCESTORS: ${NPDEV_SECURITY_HEADERS_FRAME_ANCESTORS:-'self'}
                      NPDEV_API_DOCS_PUBLIC: ${NPDEV_API_DOCS_PUBLIC:-false}
                      # The app's public https address (OAuth and MCP discovery, social sign-in, chat links). Unset:
                      # https://NPDEV_PUBLIC_HOST when that is set, else only loopback requests get those features.
                      NPDEV_PUBLIC_BASE_URL: ${NPDEV_PUBLIC_BASE_URL:-${NPDEV_PUBLIC_HOST:+https://${NPDEV_PUBLIC_HOST}}}
                      # LNCH-14: defaults to the in-process file store (unchanged behavior) --
                      # set NPDEV_FILESTORE_PROVIDER=objectstore in .env (with the `objectstore`
                      # compose profile active) to switch to the S3-compatible adapter against the
                      # objectstore service below. Blank values are harmless when provider=inproc.
                      NPDEV_FILESTORE_PROVIDER: ${NPDEV_FILESTORE_PROVIDER:-inproc}
                      NPDEV_FILESTORE_OBJECTSTORE_BUCKET: ${NPDEV_FILESTORE_OBJECTSTORE_BUCKET:-npdev-files}
                      NPDEV_FILESTORE_OBJECTSTORE_ENDPOINT: ${NPDEV_FILESTORE_OBJECTSTORE_ENDPOINT:-http://objectstore:4566}
                      NPDEV_FILESTORE_OBJECTSTORE_REGION: ${NPDEV_FILESTORE_OBJECTSTORE_REGION:-us-east-1}
                      NPDEV_FILESTORE_OBJECTSTORE_ACCESSKEYID: ${OBJECTSTORE_ACCESS_KEY:-test}
                      NPDEV_FILESTORE_OBJECTSTORE_SECRETACCESSKEY: ${OBJECTSTORE_SECRET_KEY:-test}
                      # LNCH-11: only consumed if this app's model bound the "mail" capability to
                      # adapter mail-smtp -- harmless if it's on mail-inproc (or unbound) instead.
                      # NPDEV_MAIL_SMTP_HOST defaults to the MailHog service below; point it
                      # elsewhere for a real mail provider.
                      NPDEV_MAIL_SMTP_HOST: ${NPDEV_MAIL_SMTP_HOST:-mailhog}
                      NPDEV_MAIL_SMTP_PORT: ${NPDEV_MAIL_SMTP_PORT:-1025}
                      NPDEV_MAIL_SMTP_USERNAME: ${NPDEV_MAIL_SMTP_USERNAME:-}
                      NPDEV_MAIL_SMTP_PASSWORD: ${NPDEV_MAIL_SMTP_PASSWORD:-}
                      NPDEV_MAIL_SMTP_FROM: ${NPDEV_MAIL_SMTP_FROM:-no-reply@example.com}
                      NPDEV_MAIL_SMTP_STARTTLS: ${NPDEV_MAIL_SMTP_STARTTLS:-true}
                      __APP_SETTINGS_ENV__
                      # D3: writes SUPER_USER_KEY.txt to the bind-mounted ./secrets below (a host-visible
                      # file) instead of a named volume, which only docker compose exec can read.
                      NPDEV_SUPERUSER_KEYFILEDIR: /app/secrets
                    __OPEN_APP_GUARD__
                    ports:
                      # This machine only: people reach the app through the `proxy` service, which has the
                      # certificate. APP_BIND=0.0.0.0 in .env publishes this port on the network, without TLS.
                      - "${APP_BIND:-127.0.0.1}:${APP_PORT:-%d}:%d"
                    volumes:
                      # One volume per directory the app writes, never one over /app: app.jar and npdev-generated/
                      # live there, and a named volume is filled from the image only while it is empty, so it
                      # would keep running the FIRST jar after every redeploy.
                      # data/: imports, saved model-map views, backups, snapshots taken before a column drop; data/files: uploaded files.
                      - app-data-dir:/app/data
                      - npdev-files:/app/data/files
                      - app-logs:/app/logs
                      # runtime-data/: governance and publication records.
                      - app-runtime-data:/app/runtime-data
                      - app-ai-packs:/app/npdev-external-ai-packs
                      # The Super User key has no config-file/env-var equivalent -- SuperUserBootstrapper
                      # generates one on first boot (if none is active yet) and, per
                      # NPDEV_SUPERUSER_KEYFILEDIR above, writes it to SUPER_USER_KEY.txt here -- a
                      # host-visible bind mount. Retrieve it with:
                      # cat ./secrets/SUPER_USER_KEY.txt (this directory is also where an
                      # agent-proxy.env you create by hand is read from).
                      - ./secrets:/app/secrets
                    healthcheck:
                      test: ["CMD", "wget", "-qO-", "http://localhost:%d/actuator/health"]
                      interval: 10s
                      timeout: 5s
                      retries: 10
                      start_period: 30s
                    logging:
                      driver: json-file
                      options:
                        max-size: "10m"
                        max-file: "5"
                    restart: unless-stopped

                  database:
                    image: %s
                    environment:
%s
                    volumes:
                      - dbdata:%s
                    healthcheck:
                      # The engine's OWN readiness probe, the same one the _ops toolbox uses -- so
                      # "ready" means the same thing in deployment as it does locally. start_period
                      # is per-engine: SQL Server routinely needs 30-60s, and giving it Postgres's
                      # budget reports a healthy engine as broken.
                      test: %s
                      interval: 5s
                      timeout: 5s
                      retries: 20
                      start_period: %ds
                    logging:
                      driver: json-file
                      options:
                        max-size: "10m"
                        max-file: "5"
                    restart: unless-stopped

                  proxy:
                    image: caddy:2-alpine
                    profiles: ["proxy"]
                    depends_on:
                      - app
                    ports:
                      # R9.7: configurable, not hardcoded -- a box running the shared multi-app
                      # ingress (`npdev monitor ingress`, see deploy/Caddyfile's own header) already
                      # owns the host's 80/443, so THIS app's own single-app proxy sidecar must be
                      # able to move aside onto different host ports rather than fail to bind. Set
                      # PROXY_HTTP_PORT/PROXY_HTTPS_PORT in .env; the container's own listen ports
                      # (the right-hand side, matching deploy/Caddyfile's ':443') are unaffected.
                      - "${PROXY_HTTP_PORT:-80}:80"
                      - "${PROXY_HTTPS_PORT:-443}:443"
                    environment:
                      # Real HTTPS: set both in .env and Caddy obtains a Let's Encrypt certificate.
                      # Leave unset for the self-signed ':443' (see deploy/Caddyfile).
                      NPDEV_PUBLIC_HOST: ${NPDEV_PUBLIC_HOST:-}
                      NPDEV_ACME_EMAIL: ${NPDEV_ACME_EMAIL:-}
                    volumes:
                      - ./deploy/Caddyfile:/etc/caddy/Caddyfile:ro
                      - caddy-data:/data
                    logging:
                      driver: json-file
                      options:
                        max-size: "10m"
                        max-file: "5"
                    restart: unless-stopped

                  # LNCH-14: S3-compatible object storage for the file-store-objectstore adapter
                  # (proven against a real S3-compatible endpoint in the adapter's own Testcontainers
                  # test -- this service is the same idea, wired into the deployment story). This is
                  # a LOCAL DEV/TEST CONVENIENCE, not a production object store -- for production,
                  # point NPDEV_FILESTORE_OBJECTSTORE_ENDPOINT at a real provider (AWS S3, Cloudflare
                  # R2, a production object-store deployment, ...) and skip this profile entirely.
                  # Opt in with `docker compose --profile objectstore up` AND
                  # NPDEV_FILESTORE_PROVIDER=objectstore in .env; the app ignores this service
                  # entirely otherwise. The bucket is NOT auto-created -- see docs/DEPLOYMENT.md
                  # for the one-time bucket-creation step after first bringing it up.
                  # Was MinIO; switched to LocalStack 2026-09-29 after MinIO deleted minio/minio from
                  # Docker Hub (2026-09-11) and its quay.io mirror stopped allowing anonymous pulls
                  # shortly after. LocalStack accepts any access key/secret in community mode, so no
                  # real secret is required here.
                  objectstore:
                    image: localstack/localstack:3.8.1
                    profiles: ["objectstore"]
                    environment:
                      SERVICES: s3
                      DEFAULT_REGION: us-east-1
                    volumes:
                      - objectstore-data:/var/lib/localstack
                    healthcheck:
                      test: ["CMD", "curl", "-f", "http://localhost:4566/_localstack/health"]
                      interval: 5s
                      timeout: 5s
                      retries: 10
                    logging:
                      driver: json-file
                      options:
                        max-size: "10m"
                        max-file: "5"
                    restart: unless-stopped

                  # LNCH-11: SMTP catcher for the mail-smtp adapter (proven against a real
                  # GreenMail instance in the adapter's own test -- MailHog here is the same idea,
                  # wired into the deployment story). Opt in with `docker compose --profile smtp
                  # up`; only reachable by an app whose model bound "mail" to adapter mail-smtp
                  # (see NPDEV_MAIL_SMTP_HOST above). Caught mail is never actually delivered --
                  # view it at http://localhost:8025.
                  mailhog:
                    image: mailhog/mailhog:v1.0.1
                    profiles: ["smtp"]
                    ports:
                      - "127.0.0.1:8025:8025"
                      # SMTP too, so an app started on the host (_ops/Start-App.ps1, with
                      # NPDEV_MAIL_SMTP_HOST=localhost) can reach the catcher, not only the
                      # compose app service.
                      - "127.0.0.1:1025:1025"
                    logging:
                      driver: json-file
                      options:
                        max-size: "10m"
                        max-file: "5"
                    restart: unless-stopped

                volumes:
                  dbdata:
                  app-data-dir:
                  npdev-files:
                  app-logs:
                  app-runtime-data:
                  app-ai-packs:
                  caddy-data:
                  objectstore-data:
                """.formatted(
                appId,
                profile.engine().externalName(),
                composeJdbcUrl(profile),
                profile.driverClass(),
                serverPort, serverPort, serverPort,
                profile.composeImage(),
                composeEnvBlock(profile),
                profile.dataVolumePath(),
                composeHealthcheck(profile),
                profile.readyProbe().timeoutSeconds());
    }

    /**
     * The app's JDBC URL inside the compose network -- the profile's own template, with the service
     * name as host.
     *
     * <p>Built from {@link DockerEngineProfile#jdbcUrlTemplate()} rather than hand-written per
     * engine, because it is the SAME template the runtime uses. Two spellings of one URL is how they
     * come to disagree -- MySQL's needs {@code characterEncoding} and SQL Server's needs
     * {@code encrypt}, and a compose-only copy would quietly lose them.
     */
    private static String composeJdbcUrl(DockerEngineProfile profile) {
        return profile.jdbcUrlTemplate()
                .replace("{host}", "database")
                .replace("{port}", String.valueOf(profile.defaultPort()))
                .replace("{database}", "${DB_NAME:-npdev}");
    }

    /** The engine's container environment, indented for the compose service block. */
    private static String composeEnvBlock(DockerEngineProfile profile) {
        StringBuilder out = new StringBuilder();
        profile.containerEnv().forEach((name, value) -> {
            String resolved = value
                    .replace("{database}", "${DB_NAME:-npdev}")
                    .replace("{username}", "${DB_USER:-npdev}")
                    .replace("{password}", "${DB_PASSWORD:?DB_PASSWORD must be set in .env}");
            out.append("                      ").append(name).append(": ").append(resolved).append("\n");
        });
        // Trailing newline would produce a blank line inside the YAML block; the template supplies
        // the line break after the placeholder.
        return out.length() == 0 ? "" : out.substring(0, out.length() - 1);
    }

    /** The engine's readiness probe as a compose healthcheck exec array. */
    private static String composeHealthcheck(DockerEngineProfile profile) {
        StringBuilder out = new StringBuilder("[\"CMD\"");
        for (String part : profile.readyProbe().exec()) {
            String resolved = part
                    .replace("{username}", "${DB_USER:-npdev}")
                    .replace("{password}", "${DB_PASSWORD}")
                    .replace("{database}", "${DB_NAME:-npdev}");
            out.append(", \"").append(resolved.replace("\"", "\\\"")).append('"');
        }
        return out.append(']').toString();
    }

    private static String dockerComposeStandalone(String appId, int serverPort) {
        return """
                # LNCH-7: this app was generated with a non-Postgres storage engine (InMemory,
                # H2Local, or H2Server) -- those are dev/test engines, embedded in the app process
                # itself, not a separately deployable service, so there is no Postgres container
                # here. This compose packages the app standalone for containerized dev/test use.
                # To deploy this app with the Postgres-first production path (a separate Postgres
                # container, durable across restarts), regenerate it with db.engine=Postgres in
                # db.definition.json -- see docs/DEPLOYMENT.md.
                #
                # The optional `proxy` profile (`docker compose --profile proxy up`) adds a Caddy
                # TLS-terminating reverse proxy in front (see deploy/Caddyfile). The optional
                # `smtp` profile (`docker compose --profile smtp up`) adds a MailHog SMTP catcher
                # for LNCH-11's mail-smtp adapter -- which adapter a given app actually uses is
                # decided by the model's own capability binding, not an env var; view caught mail
                # at http://localhost:8025.
                #
                # First run: copy .env.example to .env and set real secrets before `docker compose up`.
                name: %s

                services:
                  app:
                    build: .
                    __APP_ENV_FILE__
                    environment:
                      SPRING_PROFILES_ACTIVE: ${SPRING_PROFILES_ACTIVE:-prod}
                      __AUTH_ENV__
                      # SEC-10: see the single-container compose -- MFA secrets encryption key.
                      NPDEV_AUTH_MFA_SECRET_KEY: ${NPDEV_AUTH_MFA_SECRET_KEY:-}
                      # Trusted proxies in front of the app: the login limits read that many entries of X-Forwarded-For.
                      NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS: ${NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS:-1}
                      # Which other sites may show the app in a frame ('self' = none); true opens /v3/api-docs to anyone.
                      NPDEV_SECURITY_HEADERS_FRAME_ANCESTORS: ${NPDEV_SECURITY_HEADERS_FRAME_ANCESTORS:-'self'}
                      NPDEV_API_DOCS_PUBLIC: ${NPDEV_API_DOCS_PUBLIC:-false}
                      # The app's public https address (OAuth and MCP discovery, social sign-in, chat links). Unset:
                      # https://NPDEV_PUBLIC_HOST when that is set, else only loopback requests get those features.
                      NPDEV_PUBLIC_BASE_URL: ${NPDEV_PUBLIC_BASE_URL:-${NPDEV_PUBLIC_HOST:+https://${NPDEV_PUBLIC_HOST}}}
                      # LNCH-11: only consumed if this app's model bound the "mail" capability to
                      # adapter mail-smtp -- harmless if it's on mail-inproc (or unbound) instead.
                      # NPDEV_MAIL_SMTP_HOST defaults to the MailHog service below; point it
                      # elsewhere for a real mail provider.
                      NPDEV_MAIL_SMTP_HOST: ${NPDEV_MAIL_SMTP_HOST:-mailhog}
                      NPDEV_MAIL_SMTP_PORT: ${NPDEV_MAIL_SMTP_PORT:-1025}
                      NPDEV_MAIL_SMTP_USERNAME: ${NPDEV_MAIL_SMTP_USERNAME:-}
                      NPDEV_MAIL_SMTP_PASSWORD: ${NPDEV_MAIL_SMTP_PASSWORD:-}
                      NPDEV_MAIL_SMTP_FROM: ${NPDEV_MAIL_SMTP_FROM:-no-reply@example.com}
                      NPDEV_MAIL_SMTP_STARTTLS: ${NPDEV_MAIL_SMTP_STARTTLS:-true}
                      __APP_SETTINGS_ENV__
                      # D3: writes SUPER_USER_KEY.txt to the bind-mounted ./secrets below (a host-visible
                      # file) instead of a named volume, which only docker compose exec can read.
                      NPDEV_SUPERUSER_KEYFILEDIR: /app/secrets
                    __OPEN_APP_GUARD__
                    ports:
                      # This machine only: people reach the app through the `proxy` service, which has the
                      # certificate. APP_BIND=0.0.0.0 in .env publishes this port on the network, without TLS.
                      - "${APP_BIND:-127.0.0.1}:${APP_PORT:-%d}:%d"
                    volumes:
                      # One volume per directory the app writes, never one over /app: app.jar and npdev-generated/
                      # live there, and a named volume is filled from the image only while it is empty, so it
                      # would keep running the FIRST jar after every redeploy.
                      # data/: the embedded database, imports, saved model-map views, backups, snapshots taken before a column drop; data/files: uploads.
                      - app-data-dir:/app/data
                      - npdev-files:/app/data/files
                      - app-logs:/app/logs
                      # runtime-data/: governance and publication records.
                      - app-runtime-data:/app/runtime-data
                      - app-ai-packs:/app/npdev-external-ai-packs
                      # The Super User key has no config-file/env-var equivalent -- SuperUserBootstrapper
                      # generates one on first boot (if none is active yet) and, per
                      # NPDEV_SUPERUSER_KEYFILEDIR above, writes it to SUPER_USER_KEY.txt here -- a
                      # host-visible bind mount. Retrieve it with:
                      # cat ./secrets/SUPER_USER_KEY.txt (this directory is also where an
                      # agent-proxy.env you create by hand is read from).
                      - ./secrets:/app/secrets
                    healthcheck:
                      test: ["CMD", "wget", "-qO-", "http://localhost:%d/actuator/health"]
                      interval: 10s
                      timeout: 5s
                      retries: 10
                      start_period: 30s
                    logging:
                      driver: json-file
                      options:
                        max-size: "10m"
                        max-file: "5"
                    restart: unless-stopped

                  proxy:
                    image: caddy:2-alpine
                    profiles: ["proxy"]
                    depends_on:
                      - app
                    ports:
                      # R9.7: configurable, not hardcoded -- see the identical comment in
                      # dockerComposeServer's proxy service for why.
                      - "${PROXY_HTTP_PORT:-80}:80"
                      - "${PROXY_HTTPS_PORT:-443}:443"
                    environment:
                      # Real HTTPS: set both in .env and Caddy obtains a Let's Encrypt certificate.
                      # Leave unset for the self-signed ':443' (see deploy/Caddyfile).
                      NPDEV_PUBLIC_HOST: ${NPDEV_PUBLIC_HOST:-}
                      NPDEV_ACME_EMAIL: ${NPDEV_ACME_EMAIL:-}
                    volumes:
                      - ./deploy/Caddyfile:/etc/caddy/Caddyfile:ro
                      - caddy-data:/data
                    logging:
                      driver: json-file
                      options:
                        max-size: "10m"
                        max-file: "5"
                    restart: unless-stopped

                  # LNCH-11: SMTP catcher for the mail-smtp adapter -- opt in with `docker compose
                  # --profile smtp up`; only reachable by an app whose model bound "mail" to
                  # adapter mail-smtp (see NPDEV_MAIL_SMTP_HOST above). Caught mail is never
                  # actually delivered -- view it at http://localhost:8025.
                  mailhog:
                    image: mailhog/mailhog:v1.0.1
                    profiles: ["smtp"]
                    ports:
                      - "127.0.0.1:8025:8025"
                      # SMTP too, so an app started on the host (_ops/Start-App.ps1, with
                      # NPDEV_MAIL_SMTP_HOST=localhost) can reach the catcher, not only the
                      # compose app service.
                      - "127.0.0.1:1025:1025"
                    logging:
                      driver: json-file
                      options:
                        max-size: "10m"
                        max-file: "5"
                    restart: unless-stopped

                volumes:
                  app-data-dir:
                  npdev-files:
                  app-logs:
                  app-runtime-data:
                  app-ai-packs:
                  caddy-data:
                """.formatted(appId, serverPort, serverPort, serverPort);
    }

    private static String envExampleStandalone() {
        return """
                # LNCH-7: copy this file to .env and fill in real values before `docker compose up`.
                # Never commit a real .env -- it holds secrets.
                # This app uses a non-Postgres (dev/test) storage engine -- see the comment atop
                # docker-compose.yml to switch to the Postgres-first production path.

                APP_PORT=8080
                # The app's port answers on this machine only; people come in through the `proxy` profile below. To
                # publish the port on the network instead, without TLS (then read NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS):
                # APP_BIND=0.0.0.0
                # R9.7: host ports for THIS app's own optional `proxy` profile
                # (`docker compose --profile proxy up`, see deploy/Caddyfile). Leave at the defaults
                # for a single app on this box. If this box already runs the shared multi-app ingress
                # (`npdev monitor ingress`), that ingress owns 80/443 instead -- either move this
                # app's own sidecar aside with different values here, or skip the `proxy` profile
                # entirely and let the shared ingress reverse-proxy straight to APP_PORT above.
                # PROXY_HTTP_PORT=80
                # PROXY_HTTPS_PORT=443
                # Real HTTPS (Let's Encrypt) for the `proxy` profile: point a DNS name at this server,
                # set both lines, make ports 80 and 443 reachable from the internet. Unset = self-signed.
                # NPDEV_PUBLIC_HOST=app.example.com
                # NPDEV_ACME_EMAIL=you@example.com
                SPRING_PROFILES_ACTIVE=prod
                __AUTH_EXAMPLE__

                # SEC-10: encrypts authenticator-app (MFA) secrets at rest. Base64 of exactly 32 random
                # bytes, e.g. `openssl rand -base64 32`. Set it once and never change it.
                # `npdev host deploy --ssh` fills it in for you.
                NPDEV_AUTH_MFA_SECRET_KEY=

                # How many trusted proxies sit in front of the app (default 1: the Caddy this compose file runs). The login
                # limits take the client address that many entries from the right of X-Forwarded-For; 0 ignores the header.
                # Set 0 if clients can reach APP_PORT directly, without a proxy: they would choose their own address.
                # NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS=1

                # Another site may show this app in a frame only if it is listed here, quotes included.
                # NPDEV_SECURITY_HEADERS_FRAME_ANCESTORS="'self' https://portal.example.com"
                # The API description (/v3/api-docs) needs an ADMIN credential unless this is true.
                # NPDEV_API_DOCS_PUBLIC=false
                # The public https address of this app. Unset, it is https://NPDEV_PUBLIC_HOST; set it when people reach
                # the app another way (another domain, a tunnel, a port). Without either, OAuth sign-in for AI clients
                # and social sign-in refuse.
                # NPDEV_PUBLIC_BASE_URL=https://app.example.com

                __JWT_EXAMPLE__

                # The ControlPanel Super User key is NOT set here -- it has no config property at all.
                # SuperUserBootstrapper generates one automatically on first boot (if none is active
                # yet) and writes it to SUPER_USER_KEY.txt in the ./secrets bind mount (see
                # docker-compose.yml). After first `docker compose up`, retrieve it with:
                #   cat ./secrets/SUPER_USER_KEY.txt
                # Only the observability profile (`docker compose --profile observability up`) reads it from here:
                # NPDEV_SUPER_USER_KEY=
                # The same profile's Grafana (http://localhost:3000, user admin) does not start without a password:
                # GRAFANA_ADMIN_PASSWORD=

                # LNCH-11: SMTP config for the mail-smtp adapter -- OPTIONAL, only consumed if this
                # app's model bound the "mail" capability to adapter mail-smtp. Defaults point at
                # the MailHog catcher (`docker compose --profile smtp up`); caught mail is never
                # actually delivered -- view it at http://localhost:8025.
                # NPDEV_MAIL_SMTP_HOST=mailhog
                # NPDEV_MAIL_SMTP_PORT=1025
                # NPDEV_MAIL_SMTP_FROM=no-reply@example.com
                """ + APP_SETTINGS_ENV_EXAMPLE;
    }

    /**
     * The {@code .env.example} for any container-backed engine.
     *
     * <p>E15/P1. The variables are named {@code DB_*} rather than {@code POSTGRES_*} so the file
     * reads identically on every engine -- that is the parity requirement, not cosmetics: a user
     * following the same instructions with a different engine must see the same words. The engine's
     * own name appears once, as a comment, so they still know what they are running.
     */
    private static String envExampleServer(String dbName, DockerEngineProfile profile) {
        return """
                # LNCH-7: copy this file to .env and fill in real values before `docker compose up`.
                # Never commit a real .env -- it holds secrets.

                # Database (%s)
                # DB_NAME defaults to this app's resolved database name (db.definition.json /
                # resolved-db-plan.json) -- DatabaseIdentityStartupValidator refuses to start if the
                # name it connects to doesn't match what the model was generated against (confirmed
                # live: "Configured database is 'X', but connected database is 'Y'"). If
                # db.definition.json leaves databaseName unset, the generator appends a fresh
                # timestamp on every regeneration -- set an explicit databaseName there for a stable
                # production identity across redeploys.
                DB_NAME=%s
                DB_USER=npdev
                DB_PASSWORD=change-me-to-a-real-secret%s

                # App
                APP_PORT=8080
                # The app's port answers on this machine only; people come in through the `proxy` profile below. To
                # publish the port on the network instead, without TLS (then read NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS):
                # APP_BIND=0.0.0.0
                # R9.7: host ports for THIS app's own optional `proxy` profile
                # (`docker compose --profile proxy up`, see deploy/Caddyfile). Leave at the defaults
                # for a single app on this box. If this box already runs the shared multi-app ingress
                # (`npdev monitor ingress`), that ingress owns 80/443 instead -- either move this
                # app's own sidecar aside with different values here, or skip the `proxy` profile
                # entirely and let the shared ingress reverse-proxy straight to APP_PORT above.
                # PROXY_HTTP_PORT=80
                # PROXY_HTTPS_PORT=443
                # Real HTTPS (Let's Encrypt) for the `proxy` profile: point a DNS name at this server,
                # set both lines, make ports 80 and 443 reachable from the internet. Unset = self-signed.
                # NPDEV_PUBLIC_HOST=app.example.com
                # NPDEV_ACME_EMAIL=you@example.com
                SPRING_PROFILES_ACTIVE=prod,postgres
                __AUTH_EXAMPLE__

                # SEC-10: encrypts authenticator-app (MFA) secrets at rest. Base64 of exactly 32 random
                # bytes, e.g. `openssl rand -base64 32`. Set it once and never change it.
                # `npdev host deploy --ssh` fills it in for you.
                NPDEV_AUTH_MFA_SECRET_KEY=

                # How many trusted proxies sit in front of the app (default 1: the Caddy this compose file runs). The login
                # limits take the client address that many entries from the right of X-Forwarded-For; 0 ignores the header.
                # Set 0 if clients can reach APP_PORT directly, without a proxy: they would choose their own address.
                # NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS=1

                # Another site may show this app in a frame only if it is listed here, quotes included.
                # NPDEV_SECURITY_HEADERS_FRAME_ANCESTORS="'self' https://portal.example.com"
                # The API description (/v3/api-docs) needs an ADMIN credential unless this is true.
                # NPDEV_API_DOCS_PUBLIC=false
                # The public https address of this app. Unset, it is https://NPDEV_PUBLIC_HOST; set it when people reach
                # the app another way (another domain, a tunnel, a port). Without either, OAuth sign-in for AI clients
                # and social sign-in refuse.
                # NPDEV_PUBLIC_BASE_URL=https://app.example.com

                __JWT_EXAMPLE__

                # The ControlPanel Super User key is NOT set here -- it has no config property at all.
                # SuperUserBootstrapper generates one automatically on first boot (if none is active
                # yet) and writes it to SUPER_USER_KEY.txt in the ./secrets bind mount (see
                # docker-compose.yml). After first `docker compose up`, retrieve it with:
                #   cat ./secrets/SUPER_USER_KEY.txt
                # Only the observability profile (`docker compose --profile observability up`) reads it from here:
                # NPDEV_SUPER_USER_KEY=
                # The same profile's Grafana (http://localhost:3000, user admin) does not start without a password:
                # GRAFANA_ADMIN_PASSWORD=

                # LNCH-14: object storage -- OPTIONAL. Leave NPDEV_FILESTORE_PROVIDER unset (defaults
                # to inproc) unless you bring the `objectstore` compose profile up (`docker compose
                # --profile objectstore up`). The bundled service is LocalStack, a local S3-compatible
                # dev/test emulator -- it accepts any access key/secret in community mode, so the
                # defaults below need no real secret. For production, point
                # NPDEV_FILESTORE_OBJECTSTORE_ENDPOINT at a real provider instead and skip this
                # profile entirely -- see docs/DEPLOYMENT.md for the one-time bucket-creation step
                # and production alternatives.
                # NPDEV_FILESTORE_PROVIDER=objectstore
                # OBJECTSTORE_ACCESS_KEY=test
                # OBJECTSTORE_SECRET_KEY=test

                # LNCH-11: SMTP config for the mail-smtp adapter -- OPTIONAL, only consumed if this
                # app's model bound the "mail" capability to adapter mail-smtp. Defaults point at
                # the MailHog catcher (`docker compose --profile smtp up`); caught mail is never
                # actually delivered -- view it at http://localhost:8025.
                # NPDEV_MAIL_SMTP_HOST=mailhog
                # NPDEV_MAIL_SMTP_PORT=1025
                # NPDEV_MAIL_SMTP_FROM=no-reply@example.com
                """.formatted(profile.guiLabel(), dbName, quirkNotes(profile)) + APP_SETTINGS_ENV_EXAMPLE;
    }

    private static String caddyfile(int serverPort) {
        return """
                # LNCH-7: TLS-terminating reverse proxy recipe for THIS app alone -- generated apps
                # never terminate TLS themselves (see docs/DEPLOYMENT.md).
                #
                # Both NPDEV_PUBLIC_HOST and NPDEV_ACME_EMAIL unset (the default): Caddy listens on
                # ':443' with 'tls internal' -- its own locally-trusted, self-signed certificate, so
                # HTTPS termination itself is provable without owning a domain.
                #
                # Set NPDEV_PUBLIC_HOST to a DNS name pointing at this server and NPDEV_ACME_EMAIL to
                # your e-mail (both in .env) and Caddy obtains a real Let's Encrypt certificate
                # automatically. Ports 80 and 443 must be reachable from the internet.
                #
                # R9.7: running MORE THAN ONE generated app on the same box? Exactly one app can bind
                # host ports 80/443 this way. `npdev monitor ingress` (see npdev_monitor.py) generates
                # a SEPARATE, single, shared Caddyfile from the Monitor's live app inventory that
                # fronts every healthy app at once by hostname-or-path -- use that instead of this
                # per-app recipe when more than one app needs to be reachable simultaneously.

                {$NPDEV_PUBLIC_HOST::443} {
                	tls {$NPDEV_ACME_EMAIL:internal}
                	encode zstd gzip
                	reverse_proxy app:%d
                }
                """.formatted(serverPort);
    }

    /**
     * The engine's measured quirks, as comments in the .env the operator is already editing.
     *
     * <p>Declared at the point of choice rather than discovered later -- MySQL's utf8mb4 is not
     * optional, and SQL Server's SA password policy makes the container EXIT during startup, which
     * surfaces downstream as "connection refused" and reads like a networking fault.
     */
    private static String quirkNotes(DockerEngineProfile profile) {
        if (profile.quirks() == null || profile.quirks().isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(NEWLINE + NEWLINE + "                # Notes for ")
                .append(profile.guiLabel()).append(":");
        for (String quirk : profile.quirks()) {
            out.append(NEWLINE).append("                #   - ").append(quirk);
        }
        return out.toString();
    }

    /**
     * R9.1: engine-generic -- {@code backupCommand} comes from the profile ({@code pg_dump} for
     * Postgres, {@code mysqldump} for MySQL), and it execs into the {@code database} service, the
     * name every compose file in this class actually emits (see {@link #dockerComposeServer}).
     * Previously hardcoded {@code postgres} (a service name that has never existed in the emitted
     * compose file -- it is always {@code database}) and read {@code POSTGRES_DB}/{@code
     * POSTGRES_USER}, variables {@code .env.example} never defines (it defines {@code DB_NAME}/
     * {@code DB_USER}/{@code DB_PASSWORD}, see {@link #envExampleServer}) -- so every emitted
     * backup.sh failed on first use, on every engine, always.
     */
    private static String backupScript(DockerEngineProfile profile) {
        if (profile.isServerFileBackup()) {
            return serverFileBackupScript(profile);
        }
        return """
                #!/usr/bin/env bash
                # LNCH-9/R9.1: dumps the compose stack's %s database, run INSIDE the `database`
                # service (docker compose exec -T), so it works identically regardless of whether
                # the client tools are installed on the host. Run from the FinalApp root (where
                # docker-compose.yml and .env live).
                set -euo pipefail
                cd "$(dirname "$0")/.."

                if [ ! -f .env ]; then
                    echo "backup.sh: .env not found -- copy .env.example to .env first" >&2
                    exit 1
                fi
                __LOAD_DB_ENV__
                DB_NAME="${DB_NAME:-npdev}"
                DB_USER="${DB_USER:-npdev}"

                mkdir -p backups
                out="backups/${DB_NAME}-$(date -u +%%Y%%m%%dT%%H%%M%%SZ).sql"
                echo "Backing up ${DB_NAME} to ${out} ..."
                docker compose exec -T database %s > "$out"
                echo "Done: ${out}"
                """.formatted(profile.guiLabel(), profile.backupCommand()).replace("__LOAD_DB_ENV__\n", LOAD_DB_ENV);
    }

    /**
     * R9.1: engine-generic restore, the {@code restoreCommand} twin of {@link #backupScript}. See
     * that method's javadoc for what was broken before -- the same service-name and env-var
     * defects, doubled, since restore is destructive and a silently-wrong target is worse than a
     * silently-wrong source.
     */
    private static String restoreScript(DockerEngineProfile profile) {
        if (profile.isServerFileBackup()) {
            return serverFileRestoreScript(profile);
        }
        return """
                #!/usr/bin/env bash
                # LNCH-9/R9.1: restores a `backup.sh` dump into the compose stack's %s database.
                # DESTRUCTIVE: this replaces the target database's contents. Requires an explicit
                # --yes flag as a deliberate confirmation step -- there is no prompt to bypass by
                # accident in a scripted/CI context.
                set -euo pipefail
                cd "$(dirname "$0")/.."

                dump_file="${1:-}"
                confirm="${2:-}"
                if [ -z "$dump_file" ] || [ "$confirm" != "--yes" ]; then
                    echo "Usage: deploy/restore.sh <dump-file.sql> --yes" >&2
                    echo "  (the --yes flag is required: this REPLACES the target database's data)" >&2
                    exit 1
                fi
                if [ ! -f "$dump_file" ]; then
                    echo "restore.sh: dump file not found: ${dump_file}" >&2
                    exit 1
                fi
                if [ ! -f .env ]; then
                    echo "restore.sh: .env not found -- copy .env.example to .env first" >&2
                    exit 1
                fi
                __LOAD_DB_ENV__
                DB_NAME="${DB_NAME:-npdev}"
                DB_USER="${DB_USER:-npdev}"

                echo "Restoring ${dump_file} into ${DB_NAME} ..."
                docker compose exec -T database %s < "$dump_file"
                echo "Done. Restart the app so it re-validates against the restored data: docker compose restart app"
                """.formatted(profile.guiLabel(), profile.restoreCommand()).replace("__LOAD_DB_ENV__\n", LOAD_DB_ENV);
    }

    // ------------------------------------------------------------------------------------------
    // R9.9: scheduled backups + retention + restore-verification (compose `backup` profile).
    // ------------------------------------------------------------------------------------------

    /**
     * How the host scripts read their settings from {@code .env}: never {@code source .env}. A value that is fine for
     * compose ({@code NPDEV_AUTH_APIKEYS=key=tenant:subject:ADMIN|USER}) is a shell command line to {@code source}, which
     * stops a {@code set -e} script -- and with it every redeploy, which takes a backup first.
     */
    private static final String LOAD_DB_ENV = """
            while IFS= read -r line || [ -n "$line" ]; do
                line="${line%$'\\r'}"
                line="${line#"${line%%[![:space:]]*}"}"
                line="${line#export }"
                case "$line" in DB_*=*) ;; *) continue ;; esac
                key="${line%%=*}"; key="${key%"${key##*[![:space:]]}"}"
                value="${line#*=}"; value="${value#"${value%%[![:space:]]*}"}"
                case "$value" in
                    \\"*) value="${value#\\"}"; value="${value%%\\"*}" ;;
                    \\'*) value="${value#\\'}"; value="${value%%\\'*}" ;;
                    *) value="${value%%[[:space:]]#*}"; value="${value%"${value##*[![:space:]]}"}" ;;
                esac
                export "$key=$value"
            done < .env
            """;

    private static final int BACKUP_RETENTION_COUNT_DEFAULT = 14;
    private static final int BACKUP_INTERVAL_SECONDS_DEFAULT = 86400; // nightly

    /** The engine's {@code containerEnv} (its OWN init vars -- database/username/password), as
     *  indented compose YAML lines starting at {@code indent}. The generic twin of the fixed-column
     *  {@link #composeEnvBlock}, used where the splice point's column isn't known until runtime. */
    private static String composeContainerEnvLines(DockerEngineProfile profile, int indent) {
        StringBuilder out = new StringBuilder();
        profile.containerEnv().forEach((name, value) -> {
            String resolved = value
                    .replace("{database}", "${DB_NAME:-npdev}")
                    .replace("{username}", "${DB_USER:-npdev}")
                    .replace("{password}", "${DB_PASSWORD:?DB_PASSWORD must be set in .env}");
            out.append(line(indent, name + ": " + resolved));
        });
        return out.toString();
    }

    /**
     * The engine's {@code backupClientEnv} (R9.9) resolved for a specific compose service as the
     * connection target -- {@code hostService} is a compose service name (e.g. {@code database} or
     * {@code backup-verify-db}), never a real hostname, since the backup/verify sidecars only ever
     * reach the engine over the compose network.
     */
    private static String composeClientEnvLines(DockerEngineProfile profile, String hostService, int indent) {
        StringBuilder out = new StringBuilder();
        profile.backupClientEnv().forEach((name, value) -> {
            String resolved = value
                    .replace("{host}", hostService)
                    .replace("{port}", String.valueOf(profile.defaultPort()))
                    .replace("{password}", "${DB_PASSWORD:?DB_PASSWORD must be set in .env}");
            out.append(line(indent, name + ": " + resolved));
        });
        return out.toString();
    }

    /** A {@code driver: json-file} logging block matching {@link #dockerComposeServer}'s per-service
     *  cap (R9.2), at the given property-level indent. */
    private static String composeLoggingBlock(int propIndent, int childIndent, int grandIndent) {
        StringBuilder out = new StringBuilder();
        out.append(line(propIndent, "logging:"));
        out.append(line(childIndent, "driver: json-file"));
        out.append(line(childIndent, "options:"));
        out.append(line(grandIndent, "max-size: \"10m\""));
        out.append(line(grandIndent, "max-file: \"5\""));
        return out.toString();
    }

    /**
     * The SQL Server image sets {@code USER mssql} (uid 10001), unlike the postgres and mysql images,
     * which run as root. A fresh Linux checkout has {@code ./backups} and {@code ./logs} root-owned
     * (Docker creates a missing bind source as root), so the backup sidecar and the verify job failed
     * with {@code Permission denied} on those mounts (seen in CI, engine-support.yml). They only run
     * {@code sqlcmd} and move files, so on the server-file engine they run as root, as on the others.
     */
    private static String serverFileBackupUserLines(DockerEngineProfile profile, int prop) {
        return profile.isServerFileBackup() ? line(prop, "user: \"0:0\"") : "";
    }

    /**
     * The nightly backup sidecar (long-running, so it carries {@code restart: unless-stopped} +
     * R9.2's log cap like every other persistent service in this file). Runs {@code backup-sidecar.sh}
     * against the SAME {@code database} service {@code backup.sh} targets, over the compose network
     * (see {@code backupClientEnv}'s javadoc in {@link DockerEngineProfile} for why that needs
     * different env vars than the {@code docker compose exec} path).
     */
    private static String backupSidecarComposeBlock(DockerEngineProfile profile, int base) {
        int svc = base + 2;
        int prop = base + 4;
        int child = base + 6;
        int grand = base + 8;
        StringBuilder out = new StringBuilder();
        out.append(line(svc, "backup:"));
        out.append(line(prop, "# R9.9: nightly dump + retention pruning, opt-in via `docker compose --profile backup up -d backup`."));
        out.append(line(prop, "image: " + profile.composeImage()));
        out.append(line(prop, "profiles: [\"backup\"]"));
        out.append(serverFileBackupUserLines(profile, prop));
        out.append(line(prop, "depends_on:"));
        out.append(line(child, "database:"));
        out.append(line(grand, "condition: service_healthy"));
        out.append(line(prop, "environment:"));
        out.append(line(child, "DB_NAME: ${DB_NAME:-npdev}"));
        out.append(line(child, "DB_USER: ${DB_USER:-npdev}"));
        out.append(line(child, "BACKUP_RETENTION_COUNT: ${BACKUP_RETENTION_COUNT:-" + BACKUP_RETENTION_COUNT_DEFAULT + "}"));
        out.append(line(child, "BACKUP_INTERVAL_SECONDS: ${BACKUP_INTERVAL_SECONDS:-" + BACKUP_INTERVAL_SECONDS_DEFAULT + "}"));
        out.append(composeClientEnvLines(profile, "database", child));
        out.append(line(prop, "entrypoint: [\"/bin/sh\", \"/deploy/backup-sidecar.sh\"]"));
        out.append(line(prop, "volumes:"));
        out.append(line(child, "- ./deploy/backup-sidecar.sh:/deploy/backup-sidecar.sh:ro"));
        out.append(line(child, "- ./backups:/backups"));
        if (profile.isServerFileBackup()) {
            // BKP-1: the server writes the .bak INSIDE its own container, so the sidecar mounts the same
            // data volume to move it out into ./backups.
            out.append(line(child, "- dbdata:" + profile.dataVolumePath()));
        }
        out.append(line(child, "# MON-6: sidecar output lands beside the app's own logs, not only in `docker compose logs`."));
        out.append(line(child, "- ./logs:/logs"));
        out.append(composeLoggingBlock(prop, child, grand));
        out.append(line(prop, "restart: unless-stopped"));
        out.append(NEWLINE);
        return out.toString();
    }

    /**
     * A DISPOSABLE database, never the real {@code database} service, that {@code backup-verify}
     * restores the latest dump into -- proving a dump actually restores without touching production
     * data. Its own volume ({@code backup-verify-scratch}) is separate from {@code dbdata}; wipe it
     * with {@code docker compose --profile backup down -v}.
     */
    private static String backupVerifyDbComposeBlock(DockerEngineProfile profile, int base) {
        int svc = base + 2;
        int prop = base + 4;
        int child = base + 6;
        int grand = base + 8;
        StringBuilder out = new StringBuilder();
        out.append(line(svc, "backup-verify-db:"));
        out.append(line(prop, "# R9.9: a DISPOSABLE database for the restore-verification below -- never the real `database` service."));
        out.append(line(prop, "image: " + profile.composeImage()));
        out.append(line(prop, "profiles: [\"backup\"]"));
        out.append(line(prop, "environment:"));
        out.append(composeContainerEnvLines(profile, child));
        out.append(line(prop, "volumes:"));
        out.append(line(child, "- backup-verify-scratch:" + profile.dataVolumePath()));
        out.append(line(prop, "healthcheck:"));
        out.append(line(child, "test: " + composeHealthcheck(profile)));
        out.append(line(child, "interval: 5s"));
        out.append(line(child, "timeout: 5s"));
        out.append(line(child, "retries: 20"));
        out.append(line(child, "start_period: " + profile.readyProbe().timeoutSeconds() + "s"));
        out.append(composeLoggingBlock(prop, child, grand));
        out.append(line(prop, "restart: unless-stopped"));
        out.append(NEWLINE);
        return out.toString();
    }

    /**
     * The verify-mode job itself -- a ONE-SHOT container (no {@code restart:}, so it is exempt from
     * R9.2's per-service log-cap count in {@code DockerDeploymentEmitterTest}, the same way a job
     * that runs once and exits legitimately differs from every long-running service in this file).
     * Run with {@code docker compose --profile backup run --rm backup-verify}; its exit code (and the
     * PASS/FAIL line in its output -- see {@code backup-verify.sh}) is the verification result.
     */
    private static String backupVerifyComposeBlock(DockerEngineProfile profile, int base) {
        int svc = base + 2;
        int prop = base + 4;
        int child = base + 6;
        int grand = base + 8;
        StringBuilder out = new StringBuilder();
        out.append(line(svc, "backup-verify:"));
        out.append(line(prop, "# R9.9: restores the LATEST dump into backup-verify-db and reports pass/fail. One-shot:"));
        out.append(line(prop, "# `docker compose --profile backup run --rm backup-verify`."));
        out.append(line(prop, "image: " + profile.composeImage()));
        out.append(line(prop, "profiles: [\"backup\"]"));
        out.append(serverFileBackupUserLines(profile, prop));
        out.append(line(prop, "depends_on:"));
        out.append(line(child, "backup-verify-db:"));
        out.append(line(grand, "condition: service_healthy"));
        out.append(line(prop, "environment:"));
        out.append(line(child, "DB_NAME: ${DB_NAME:-npdev}"));
        out.append(line(child, "DB_USER: ${DB_USER:-npdev}"));
        out.append(composeClientEnvLines(profile, "backup-verify-db", child));
        out.append(line(prop, "entrypoint: [\"/bin/sh\", \"/deploy/backup-verify.sh\"]"));
        out.append(line(prop, "volumes:"));
        out.append(line(child, "- ./deploy/backup-verify.sh:/deploy/backup-verify.sh:ro"));
        out.append(line(child, "- ./backups:/backups:ro"));
        if (profile.isServerFileBackup()) {
            // BKP-1: the scratch server reads the .bak from ITS filesystem, so the verify job stages the
            // latest backup into the scratch server's own data volume.
            out.append(line(child, "- backup-verify-scratch:" + profile.dataVolumePath()));
        }
        out.append(line(child, "- ./logs:/logs"));
        out.append(NEWLINE);
        return out.toString();
    }

    /**
     * R9.9: the nightly loop -- dumps {@code database} on an interval, prunes dumps beyond the
     * retention cap. Engine-generic: {@code %s}/{@code %s} below are {@code profile.guiLabel()} and
     * {@code profile.backupCommand()}, the SAME command {@code backup.sh} uses (see that method's
     * javadoc for what R9.1 fixed) -- only the connection path differs (env vars, not
     * {@code docker compose exec}), per {@code backupClientEnv}.
     */
    private static String backupSidecarScript(DockerEngineProfile profile) {
        if (profile.isServerFileBackup()) {
            return serverFileSidecarScript(profile);
        }
        return """
                #!/bin/sh
                # R9.9: nightly backup sidecar for the compose `backup` profile -- dumps the %s
                # `database` service on a schedule and prunes dumps beyond the retention cap. Uses the
                # SAME backup command backup.sh uses, connecting over the compose network instead of
                # `docker compose exec` (see DockerEngineProfile#backupClientEnv).
                set -eu

                DB_NAME="${DB_NAME:-npdev}"
                BACKUP_DIR="${BACKUP_DIR:-/backups}"
                RETENTION_COUNT="${BACKUP_RETENTION_COUNT:-14}"
                INTERVAL_SECONDS="${BACKUP_INTERVAL_SECONDS:-86400}"
                LOG_FILE="/logs/backup-sidecar.log"

                mkdir -p "$BACKUP_DIR" /logs

                log() {
                    msg="[backup-sidecar] $(date -u +%%Y-%%m-%%dT%%H:%%M:%%SZ) $1"
                    printf '%%s\\n' "$msg" | tee -a "$LOG_FILE"
                }

                prune() {
                    count=$(ls -1t "$BACKUP_DIR"/*.sql 2>/dev/null | wc -l)
                    if [ "$count" -gt "$RETENTION_COUNT" ]; then
                        ls -1t "$BACKUP_DIR"/*.sql | tail -n "+$((RETENTION_COUNT + 1))" | while IFS= read -r stale; do
                            log "pruning ${stale} (retention: ${RETENTION_COUNT} dumps)"
                            rm -f "$stale"
                        done
                    fi
                }

                run_backup() {
                    out="$BACKUP_DIR/${DB_NAME}-$(date -u +%%Y%%m%%dT%%H%%M%%SZ).sql"
                    log "backing up ${DB_NAME} to ${out} ..."
                    if %s > "$out"; then
                        log "done: ${out}"
                    else
                        log "FAILED: ${out}"
                        rm -f "$out"
                    fi
                    prune
                }

                log "starting -- interval ${INTERVAL_SECONDS}s, retention ${RETENTION_COUNT} dumps"
                while true; do
                    run_backup
                    sleep "$INTERVAL_SECONDS"
                done
                """.formatted(profile.guiLabel(), profile.backupCommand());
    }

    /**
     * R9.9: restores the MOST RECENT dump into the disposable {@code backup-verify-db} service and
     * reports PASS/FAIL by exit code and a parseable log line -- proving a dump actually restores,
     * not just that the dump command exited zero. Uses the SAME restore command {@code restore.sh}
     * uses (see that method's javadoc), against the scratch database rather than production.
     */
    private static String backupVerifyScript(DockerEngineProfile profile) {
        if (profile.isServerFileBackup()) {
            return serverFileVerifyScript(profile);
        }
        return """
                #!/bin/sh
                # R9.9: restores the LATEST dump from backup.sh/backup-sidecar.sh into the disposable
                # backup-verify-db service (NEVER the real `database` service) and reports pass/fail.
                set -u

                BACKUP_DIR="${BACKUP_DIR:-/backups}"
                DB_NAME="${DB_NAME:-npdev}"
                LOG_FILE="/logs/backup-verify.log"
                mkdir -p /logs

                log() {
                    printf '[backup-verify] %%s\\n' "$1" | tee -a "$LOG_FILE"
                }

                latest=$(ls -1t "$BACKUP_DIR"/*.sql 2>/dev/null | head -n 1)
                if [ -z "$latest" ]; then
                    log "FAIL: no dump found in ${BACKUP_DIR}"
                    exit 1
                fi

                log "restoring ${latest} into scratch database ${DB_NAME} ..."
                if %s < "$latest"; then
                    log "PASS: ${latest} restored successfully into the scratch database"
                    exit 0
                else
                    log "FAIL: restore of ${latest} into the scratch database failed"
                    exit 1
                fi
                """.formatted(profile.restoreCommand());
    }

    // ------------------------------------------------------------------------------------------
    // BKP-1: backupMode "server-file" (SQL Server). BACKUP DATABASE / RESTORE DATABASE run on the
    // server and read or write a file in the server's own filesystem, so the stream scripts above
    // (`cmd > dump`, `cmd < dump`) do not apply. The profile's backupCommand/restoreCommand are the
    // T-SQL statements with {database}/{file} placeholders; credentials come from the environment
    // (DB_PASSWORD from .env on the host path, SQLCMDPASSWORD/SQLCMDSERVER on the sidecar path) and the
    // login is the engine's admin user -- a per-app database user may not hold BACKUP/RESTORE rights.
    // ------------------------------------------------------------------------------------------

    private static String serverFileStatement(String template, String databaseExpr, String fileExpr) {
        return template.replace("{database}", databaseExpr).replace("{file}", fileExpr);
    }

    private static String serverFileBackupScript(DockerEngineProfile profile) {
        String statement = serverFileStatement(profile.backupCommand(), "${DB_NAME}", "${server_path}");
        return """
                #!/usr/bin/env bash
                # BKP-1: backs up the compose stack's %1$s database. BACKUP DATABASE writes the .bak INSIDE
                # the `database` service, so this runs it there and then copies the file out with
                # `docker compose cp` into ./backups. Run from the FinalApp root (where docker-compose.yml
                # and .env live).
                set -euo pipefail
                cd "$(dirname "$0")/.."

                if [ ! -f .env ]; then
                    echo "backup.sh: .env not found -- copy .env.example to .env first" >&2
                    exit 1
                fi
                __LOAD_DB_ENV__
                DB_NAME="${DB_NAME:-npdev}"

                mkdir -p backups
                file="${DB_NAME}-$(date -u +%%Y%%m%%dT%%H%%M%%SZ).bak"
                server_path="%2$s/${file}"
                echo "Backing up ${DB_NAME} to backups/${file} ..."
                docker compose exec -T database %3$s -U %4$s -P "$DB_PASSWORD" -Q "%5$s"
                docker compose cp "database:${server_path}" "backups/${file}"
                docker compose exec -T database rm -f "${server_path}"
                echo "Done: backups/${file}"
                """.formatted(profile.guiLabel(), profile.backupServerDir(), profile.backupClientCommand(),
                profile.adminUser(), statement).replace("__LOAD_DB_ENV__\n", LOAD_DB_ENV);
    }

    private static String serverFileRestoreScript(DockerEngineProfile profile) {
        String restore = serverFileStatement(profile.restoreCommand(), "${DB_NAME}", "${server_path}");
        return """
                #!/usr/bin/env bash
                # BKP-1: restores a `backup.sh` .bak into the compose stack's %1$s database.
                # DESTRUCTIVE: this replaces the target database's contents. Requires an explicit
                # --yes flag as a deliberate confirmation step. The .bak is copied into the `database`
                # service and restored from there (the profile's restore statement closes open connections
                # first and returns the database to MULTI_USER afterwards).
                set -euo pipefail
                cd "$(dirname "$0")/.."

                dump_file="${1:-}"
                confirm="${2:-}"
                if [ -z "$dump_file" ] || [ "$confirm" != "--yes" ]; then
                    echo "Usage: deploy/restore.sh <backup-file.bak> --yes" >&2
                    echo "  (the --yes flag is required: this REPLACES the target database's data)" >&2
                    exit 1
                fi
                if [ ! -f "$dump_file" ]; then
                    echo "restore.sh: backup file not found: ${dump_file}" >&2
                    exit 1
                fi
                if [ ! -f .env ]; then
                    echo "restore.sh: .env not found -- copy .env.example to .env first" >&2
                    exit 1
                fi
                __LOAD_DB_ENV__
                DB_NAME="${DB_NAME:-npdev}"

                server_path="%2$s/restore-$$.bak"
                echo "Restoring ${dump_file} into ${DB_NAME} ..."
                docker compose cp "$dump_file" "database:${server_path}"
                docker compose exec -T database %3$s -U %4$s -P "$DB_PASSWORD" -Q "%5$s" || { docker compose exec -T database rm -f "${server_path}"; exit 1; }
                docker compose exec -T database rm -f "${server_path}"
                echo "Done. Restart the app so it re-validates against the restored data: docker compose restart app"
                """.formatted(profile.guiLabel(), profile.backupServerDir(), profile.backupClientCommand(),
                profile.adminUser(), restore).replace("__LOAD_DB_ENV__\n", LOAD_DB_ENV);
    }

    private static String serverFileSidecarScript(DockerEngineProfile profile) {
        String statement = serverFileStatement(profile.backupCommand(), "${DB_NAME}", "${server_path}");
        return """
                #!/bin/sh
                # BKP-1: nightly backup sidecar for the compose `backup` profile -- %1$s BACKUP DATABASE
                # runs on the `database` service over the compose network (SQLCMDSERVER/SQLCMDPASSWORD) and
                # writes the .bak into the data volume this container shares; the file is then moved into
                # /backups and backups beyond the retention cap are pruned.
                set -eu

                DB_NAME="${DB_NAME:-npdev}"
                BACKUP_DIR="${BACKUP_DIR:-/backups}"
                RETENTION_COUNT="${BACKUP_RETENTION_COUNT:-14}"
                INTERVAL_SECONDS="${BACKUP_INTERVAL_SECONDS:-86400}"
                LOG_FILE="/logs/backup-sidecar.log"

                mkdir -p "$BACKUP_DIR" /logs

                log() {
                    msg="[backup-sidecar] $(date -u +%%Y-%%m-%%dT%%H:%%M:%%SZ) $1"
                    printf '%%s\\n' "$msg" | tee -a "$LOG_FILE"
                }

                prune() {
                    count=$(ls -1t "$BACKUP_DIR"/*.bak 2>/dev/null | wc -l)
                    if [ "$count" -gt "$RETENTION_COUNT" ]; then
                        ls -1t "$BACKUP_DIR"/*.bak | tail -n "+$((RETENTION_COUNT + 1))" | while IFS= read -r stale; do
                            log "pruning ${stale} (retention: ${RETENTION_COUNT} backups)"
                            rm -f "$stale"
                        done
                    fi
                }

                run_backup() {
                    file="${DB_NAME}-$(date -u +%%Y%%m%%dT%%H%%M%%SZ).bak"
                    server_path="%2$s/${file}"
                    out="$BACKUP_DIR/${file}"
                    log "backing up ${DB_NAME} to ${out} ..."
                    if %3$s -U %4$s -Q "%5$s" && mv "$server_path" "$out"; then
                        log "done: ${out}"
                    else
                        log "FAILED: ${out}"
                        rm -f "$server_path" "$out"
                    fi
                    prune
                }

                log "starting -- interval ${INTERVAL_SECONDS}s, retention ${RETENTION_COUNT} backups"
                while true; do
                    run_backup
                    sleep "$INTERVAL_SECONDS"
                done
                """.formatted(profile.guiLabel(), profile.backupServerDir(), profile.backupClientCommand(),
                profile.adminUser(), statement);
    }

    private static String serverFileVerifyScript(DockerEngineProfile profile) {
        String restore = serverFileStatement(profile.restoreCommand(), "${DB_NAME}", "${server_path}");
        return """
                #!/bin/sh
                # BKP-1: restores the LATEST .bak from backup.sh/backup-sidecar.sh into the disposable
                # backup-verify-db service (NEVER the real `database` service) and reports pass/fail. The
                # .bak is staged into the scratch server's own data volume, restored with RESTORE
                # DATABASE ... CHECKSUM, and the restored database is then integrity-checked (DBCC CHECKDB).
                set -u

                BACKUP_DIR="${BACKUP_DIR:-/backups}"
                DB_NAME="${DB_NAME:-npdev}"
                LOG_FILE="/logs/backup-verify.log"
                mkdir -p /logs

                log() {
                    printf '[backup-verify] %%s\\n' "$1" | tee -a "$LOG_FILE"
                }

                latest=$(ls -1t "$BACKUP_DIR"/*.bak 2>/dev/null | head -n 1)
                if [ -z "$latest" ]; then
                    log "FAIL: no backup found in ${BACKUP_DIR}"
                    exit 1
                fi

                server_path="%1$s/verify-restore.bak"
                log "restoring ${latest} into scratch database ${DB_NAME} ..."
                # This job runs as root (compose `user:`), so the staged copy is root-owned; the scratch
                # server runs as `mssql` and must be able to read it.
                if cp "$latest" "$server_path" \\
                    && chmod 0644 "$server_path" \\
                    && %2$s -U %3$s -Q "%4$s" \\
                    && %2$s -U %3$s -Q "DBCC CHECKDB ([${DB_NAME}]) WITH NO_INFOMSGS"; then
                    rm -f "$server_path"
                    log "PASS: ${latest} restored successfully into the scratch database and passed DBCC CHECKDB"
                    exit 0
                else
                    rm -f "$server_path"
                    log "FAIL: restore of ${latest} into the scratch database failed"
                    exit 1
                fi
                """.formatted(profile.backupServerDir(), profile.backupClientCommand(),
                profile.adminUser(), restore);
    }

    // ------------------------------------------------------------------------------------------
    // R9.10: observability profile -- Prometheus + provisioned Grafana + a liveness alert wired
    // to the mail path (compose `observability` profile).
    // ------------------------------------------------------------------------------------------

    private static final String PROMETHEUS_IMAGE = "prom/prometheus:v2.54.1";
    private static final String ALERTMANAGER_IMAGE = "prom/alertmanager:v0.27.0";
    private static final String GRAFANA_IMAGE = "grafana/grafana:11.2.0";
    private static final String ACTUATOR_PROXY_IMAGE = "nginx:1.27-alpine";

    /**
     * {@code /actuator/prometheus} is SUPERUSER-gated ({@code ActuatorAdminGuardFilter}), on
     * purpose -- it exposes internal counts, tenant tags and capability/flow names, not something to
     * open up for scraping. Prometheus itself cannot present the {@code X-Super-User-Key} header (no
     * generic per-app secret templating in its own config), so this sidecar holds that ONE secret
     * and Prometheus scrapes IT instead of the app directly -- nginx's official image auto-renders
     * any {@code /etc/nginx/templates/*.template} file with {@code envsubst} at container start
     * (stable since nginx 1.19, no custom entrypoint needed), which is exactly the "inject a runtime
     * secret into a static config file" problem this profile has. {@code NGINX_ENVSUBST_FILTER}
     * restricts substitution to ONLY the one variable this template intentionally uses, so nginx's
     * OWN {@code $variables} (none are used here, but future edits might add one) can never be
     * mistaken for a substitution target.
     */
    private static String observabilityProxyComposeBlock(int serverPort, int base) {
        int svc = base + 2;
        int prop = base + 4;
        int child = base + 6;
        int grand = base + 8;
        StringBuilder out = new StringBuilder();
        out.append(line(svc, "actuator-proxy:"));
        out.append(line(prop, "# R9.10: holds the SUPER_USER_KEY needed to read /actuator/prometheus so Prometheus itself"));
        out.append(line(prop, "# never has to. Retrieve the key first: cat ./secrets/SUPER_USER_KEY.txt"));
        out.append(line(prop, "image: " + ACTUATOR_PROXY_IMAGE));
        out.append(line(prop, "profiles: [\"observability\"]"));
        out.append(line(prop, "depends_on:"));
        out.append(line(child, "app:"));
        out.append(line(grand, "condition: service_healthy"));
        out.append(line(prop, "environment:"));
        // Compose interpolates every service, active profile or not: a required `${VAR:?}` here stopped a plain
        // `docker compose up`. The sidecar refuses to start instead.
        out.append(line(child, "NPDEV_SUPER_USER_KEY: ${NPDEV_SUPER_USER_KEY:-}"));
        out.append(line(child, "NGINX_ENVSUBST_FILTER: NPDEV_SUPER_USER_KEY"));
        out.append(line(prop, "entrypoint:"));
        out.append(line(child, "- /bin/sh"));
        out.append(line(child, "- -c"));
        out.append(line(child, "- 'test -n \"$$NPDEV_SUPER_USER_KEY\" || { echo \"Set NPDEV_SUPER_USER_KEY in .env to use the observability profile: cat ./secrets/SUPER_USER_KEY.txt\"; exit 1; }; exec /docker-entrypoint.sh nginx -g \"daemon off;\"'"));
        out.append(line(prop, "volumes:"));
        out.append(line(child, "- ./deploy/observability/actuator-proxy.conf.template:/etc/nginx/templates/default.conf.template:ro"));
        out.append(composeLoggingBlock(prop, child, grand));
        out.append(line(prop, "restart: unless-stopped"));
        out.append(NEWLINE);
        return out.toString();
    }

    private static String observabilityPrometheusComposeBlock(int base) {
        int svc = base + 2;
        int prop = base + 4;
        int child = base + 6;
        int grand = base + 8;
        StringBuilder out = new StringBuilder();
        out.append(line(svc, "prometheus:"));
        out.append(line(prop, "image: " + PROMETHEUS_IMAGE));
        out.append(line(prop, "profiles: [\"observability\"]"));
        out.append(line(prop, "depends_on:"));
        out.append(line(child, "- actuator-proxy"));
        out.append(line(prop, "volumes:"));
        out.append(line(child, "- ./deploy/observability/prometheus.yml:/etc/prometheus/prometheus.yml:ro"));
        out.append(line(child, "- ./deploy/observability/alert-rules.yml:/etc/prometheus/alert-rules.yml:ro"));
        out.append(line(child, "- prometheus-data:/prometheus"));
        out.append(line(prop, "ports:"));
        out.append(line(child, "- \"127.0.0.1:${PROMETHEUS_PORT:-9090}:9090\""));
        out.append(composeLoggingBlock(prop, child, grand));
        out.append(line(prop, "restart: unless-stopped"));
        out.append(NEWLINE);
        return out.toString();
    }

    private static String observabilityAlertmanagerComposeBlock(int base) {
        int svc = base + 2;
        int prop = base + 4;
        int child = base + 6;
        int grand = base + 8;
        StringBuilder out = new StringBuilder();
        out.append(line(svc, "alertmanager:"));
        out.append(line(prop, "image: " + ALERTMANAGER_IMAGE));
        out.append(line(prop, "profiles: [\"observability\"]"));
        out.append(line(prop, "volumes:"));
        out.append(line(child, "- ./deploy/observability/alertmanager.yml:/etc/alertmanager/alertmanager.yml:ro"));
        out.append(line(prop, "ports:"));
        out.append(line(child, "- \"127.0.0.1:${ALERTMANAGER_PORT:-9093}:9093\""));
        out.append(composeLoggingBlock(prop, child, grand));
        out.append(line(prop, "restart: unless-stopped"));
        out.append(NEWLINE);
        return out.toString();
    }

    private static String observabilityGrafanaComposeBlock(int base) {
        int svc = base + 2;
        int prop = base + 4;
        int child = base + 6;
        int grand = base + 8;
        StringBuilder out = new StringBuilder();
        out.append(line(svc, "grafana:"));
        out.append(line(prop, "# R9.10: datasource + dashboard are PROVISIONED (files below), so this works on first `up`"));
        out.append(line(prop, "# with no manual clicking. http://localhost:3000 on this machine; set GRAFANA_ADMIN_PASSWORD in .env."));
        out.append(line(prop, "image: " + GRAFANA_IMAGE));
        out.append(line(prop, "profiles: [\"observability\"]"));
        out.append(line(prop, "depends_on:"));
        out.append(line(child, "- prometheus"));
        out.append(line(prop, "environment:"));
        out.append(line(child, "GF_SECURITY_ADMIN_USER: ${GRAFANA_ADMIN_USER:-admin}"));
        out.append(line(child, "GF_SECURITY_ADMIN_PASSWORD: ${GRAFANA_ADMIN_PASSWORD:-}"));
        out.append(line(child, "GF_AUTH_ANONYMOUS_ENABLED: \"false\""));
        // Not `${VAR:?}`: see actuator-proxy above.
        out.append(line(prop, "entrypoint:"));
        out.append(line(child, "- /bin/sh"));
        out.append(line(child, "- -c"));
        out.append(line(child, "- 'test -n \"$$GF_SECURITY_ADMIN_PASSWORD\" || { echo \"Set GRAFANA_ADMIN_PASSWORD in .env to use the observability profile\"; exit 1; }; exec /run.sh'"));
        out.append(line(prop, "volumes:"));
        out.append(line(child, "- ./deploy/observability/grafana/provisioning:/etc/grafana/provisioning:ro"));
        out.append(line(child, "- ./deploy/observability/grafana/dashboards:/var/lib/grafana/dashboards:ro"));
        out.append(line(child, "- grafana-data:/var/lib/grafana"));
        out.append(line(prop, "ports:"));
        out.append(line(child, "- \"127.0.0.1:${GRAFANA_PORT:-3000}:3000\""));
        out.append(composeLoggingBlock(prop, child, grand));
        out.append(line(prop, "restart: unless-stopped"));
        out.append(NEWLINE);
        return out.toString();
    }

    private static String observabilityPrometheusConfigYaml() {
        return """
                # R9.10: provisioned Prometheus config -- static, no runtime secret needed, since this
                # scrapes the actuator-proxy sidecar (which holds the SUPER_USER_KEY), never the app
                # directly. See docker-compose.yml's `prometheus`/`actuator-proxy` service comments.
                global:
                  scrape_interval: 15s
                  evaluation_interval: 15s

                rule_files:
                  - /etc/prometheus/alert-rules.yml

                alerting:
                  alertmanagers:
                    - static_configs:
                        - targets: ["alertmanager:9093"]

                scrape_configs:
                  - job_name: npdev-app
                    metrics_path: /actuator/prometheus
                    static_configs:
                      - targets: ["actuator-proxy:9091"]
                """;
    }

    private static String observabilityAlertRulesYaml() {
        return """
                # R9.10: liveness/down alert. `up` is Prometheus's own per-target gauge -- 1 if the
                # last scrape succeeded, 0 otherwise (a failed scrape, a non-2xx response from
                # actuator-proxy, or the app itself being down all set it to 0), so this fires whether
                # the app process crashed, its healthcheck fails, or the proxy can't reach it.
                groups:
                  - name: npdev-app
                    rules:
                      - alert: NPDevAppDown
                        expr: up{job="npdev-app"} == 0
                        for: 1m
                        labels:
                          severity: critical
                        annotations:
                          summary: "NPDev app is not responding to metrics scraping"
                          description: "Prometheus has failed to scrape the npdev-app target for at least 1 minute -- the app may be down, or actuator-proxy/NPDEV_SUPER_USER_KEY may be misconfigured."
                """;
    }

    private static String observabilityAlertmanagerYaml() {
        return """
                # R9.10: delivers the NPDevAppDown alert by email. STATIC config, matching the SAME
                # defaults docker-compose.yml's own NPDEV_MAIL_SMTP_* variables use (the `mailhog`
                # service, opt in with `docker compose --profile smtp up`) -- Alertmanager reads its
                # OWN config file, not the app's environment variables, so if you point the app's mail
                # adapter at a real SMTP server (NPDEV_MAIL_SMTP_HOST/_PORT/_FROM in .env) for
                # production, mirror the same values below by hand; there is no shared source for both
                # today. See docs/DEPLOYMENT.md for the mail-smtp adapter this reuses the endpoint of.
                global:
                  smtp_smarthost: "mailhog:1025"
                  smtp_from: "no-reply@example.com"
                  smtp_require_tls: false

                route:
                  receiver: npdev-mail
                  group_wait: 30s
                  group_interval: 5m
                  repeat_interval: 4h

                receivers:
                  - name: npdev-mail
                    email_configs:
                      - to: "ops@example.com"
                        send_resolved: true
                """;
    }

    private static String observabilityActuatorProxyConfTemplate(int serverPort) {
        return """
                # R9.10: nginx renders this into /etc/nginx/conf.d/default.conf at container start,
                # substituting ${NPDEV_SUPER_USER_KEY} via envsubst (NGINX_ENVSUBST_FILTER in
                # docker-compose.yml restricts substitution to that one variable). Deliberately uses
                # NO nginx-native $variables, so nothing else here is ever mistaken for one.
                server {
                    listen 9091;

                    location /actuator/prometheus {
                        proxy_set_header X-Super-User-Key "${NPDEV_SUPER_USER_KEY}";
                        proxy_pass http://app:%d/actuator/prometheus;
                    }

                    location /actuator/health {
                        proxy_pass http://app:%d/actuator/health;
                    }
                }
                """.formatted(serverPort, serverPort);
    }

    private static String observabilityGrafanaDatasourceYaml() {
        return """
                # R9.10: provisioned datasource -- present on first `up`, no manual "Add data source" click.
                apiVersion: 1
                datasources:
                  - name: Prometheus
                    type: prometheus
                    access: proxy
                    url: http://prometheus:9090
                    isDefault: true
                    editable: false
                """;
    }

    private static String observabilityGrafanaDashboardProviderYaml() {
        return """
                # R9.10: tells Grafana to load every dashboard JSON under this directory on boot.
                apiVersion: 1
                providers:
                  - name: npdev
                    orgId: 1
                    folder: ""
                    type: file
                    disableDeletion: false
                    updateIntervalSeconds: 30
                    options:
                      path: /var/lib/grafana/dashboards
                """;
    }

    private static String observabilityGrafanaDashboardJson() {
        return """
                {
                  "uid": "npdev-app-overview",
                  "title": "NPDev App Overview",
                  "schemaVersion": 39,
                  "version": 1,
                  "editable": true,
                  "timezone": "browser",
                  "time": { "from": "now-1h", "to": "now" },
                  "refresh": "30s",
                  "panels": [
                    {
                      "id": 1,
                      "title": "App Up",
                      "type": "stat",
                      "gridPos": { "h": 6, "w": 6, "x": 0, "y": 0 },
                      "targets": [ { "expr": "up{job=\\"npdev-app\\"}", "refId": "A" } ]
                    },
                    {
                      "id": 2,
                      "title": "JVM Heap Used",
                      "type": "timeseries",
                      "gridPos": { "h": 6, "w": 9, "x": 6, "y": 0 },
                      "targets": [ { "expr": "jvm_memory_used_bytes{area=\\"heap\\", job=\\"npdev-app\\"}", "refId": "A" } ]
                    },
                    {
                      "id": 3,
                      "title": "HTTP Request Rate",
                      "type": "timeseries",
                      "gridPos": { "h": 6, "w": 9, "x": 15, "y": 0 },
                      "targets": [ { "expr": "sum(rate(http_server_requests_seconds_count{job=\\"npdev-app\\"}[5m])) by (uri)", "refId": "A" } ]
                    },
                    {
                      "id": 4,
                      "title": "Process CPU Usage",
                      "type": "timeseries",
                      "gridPos": { "h": 6, "w": 12, "x": 0, "y": 6 },
                      "targets": [ { "expr": "process_cpu_usage{job=\\"npdev-app\\"}", "refId": "A" } ]
                    }
                  ]
                }
                """;
    }

    private static String dockerIgnore() {
        return """
                .gradle/
                build/reports/
                build/test-results/
                build/tmp/
                .env
                .env.*
                secrets/
                data/
                """;
    }

    private static void write(Path path, String content) throws Exception {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content.replace("\n", System.lineSeparator()), StandardCharsets.UTF_8);
    }

    private static int readInt(JsonNode root, int fallback, String... path) {
        JsonNode current = root;
        if (current == null) {
            return fallback;
        }
        for (String element : path) {
            current = current.path(element);
            if (current == null || current.isMissingNode() || current.isNull()) {
                return fallback;
            }
        }
        return current.canConvertToInt() ? current.asInt() : fallback;
    }
}
