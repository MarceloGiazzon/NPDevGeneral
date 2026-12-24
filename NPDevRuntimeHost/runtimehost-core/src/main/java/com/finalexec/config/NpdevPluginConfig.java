package com.finalexec.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.npdev.model.RuntimePluginManifest;
import com.finalexec.npdev.service.ClasspathArtifactRealizationProvider;
import com.finalexec.npdev.service.FileRuntimePluginExecutionSummaryStore;
import com.finalexec.npdev.service.FilesystemArtifactRealizationProvider;
import com.finalexec.npdev.service.GenericCustomProcedureCapabilityAdapter;
import com.finalexec.npdev.service.GenericMountedCapabilityHandler;
import com.finalexec.npdev.service.JavaSourceArtifactRealizationProvider;
import com.finalexec.npdev.service.PluginExecutionPolicyEvaluator;
import com.finalexec.npdev.service.PluginManifestSchemaValidator;
import com.finalexec.npdev.service.pluginipc.FlowCodeBootGate;
import com.finalexec.npdev.service.pluginipc.FlowCodeHost;
import com.finalexec.npdev.service.pluginipc.FlowCodeHostSettings;
import com.finalexec.npdev.service.pluginipc.FlowCodeRefManifest;
import com.finalexec.npdev.service.pluginipc.FlowCodeRefManifestLoader;
import com.finalexec.npdev.service.pluginipc.JavaSourceRuntimeRefManifest;
import com.finalexec.npdev.service.pluginipc.JavaSourceRuntimeRefManifestLoader;
import com.finalexec.npdev.service.pluginipc.PluginChildClasspath;
import com.finalexec.npdev.service.pluginipc.PluginContainmentTierLog;
import com.finalexec.npdev.service.pluginipc.PluginControllerRouteManifest;
import com.finalexec.npdev.service.pluginipc.PluginControllerRouteManifestLoader;
import com.finalexec.npdev.service.pluginipc.PluginIpcChildProcessPool;
import com.finalexec.npdev.service.pluginipc.PluginIpcPoolTimeouts;
import com.finalexec.npdev.service.pluginipc.PluginProcessResourceLimiter;
import com.finalexec.npdev.service.pluginipc.PluginProcessResourceLimits;
import com.finalexec.npdev.service.pluginipc.PluginSandboxBootGate;
import com.finalexec.npdev.service.pluginipc.PluginSandboxMode;
import com.finalexec.npdev.service.PluginPackageSchemaValidator;
import com.finalexec.npdev.service.RuntimePluginAdapterRegistry;
import com.finalexec.npdev.service.RuntimePluginArtifactRealizationProvider;
import com.finalexec.npdev.service.RuntimePluginExecutionSummaryStore;
import com.finalexec.npdev.service.RuntimePluginManifestLoader;
import com.finalexec.npdev.service.RuntimePluginPackageAdmissionEvaluator;
import com.finalexec.npdev.service.RuntimePluginPackageCatalog;
import com.finalexec.npdev.service.RuntimePluginPackageCompatibilityEvaluator;
import com.finalexec.npdev.service.RuntimePluginPackageDescriptorLoader;
import com.finalexec.npdev.service.RuntimePluginPackageDiscoveryService;
import com.finalexec.npdev.service.RuntimePluginPackageRealizationService;
import com.finalexec.npdev.service.RuntimePluginPackageTrustEvaluator;
import com.finalexec.npdev.service.RuntimePluginPackagedArtifactHandlerResolver;
import com.finalexec.npdev.service.RuntimePluginProfileDiagnostics;
import com.finalexec.npdev.service.RuntimePluginProfileResolver;
import com.finalexec.npdev.service.RuntimePluginRealizationProvider;
import com.finalexec.npdev.service.RuntimePluginRealizationProviderCatalog;
import com.finalexec.npdev.service.RuntimePluginRuntimeRefResolver;
import com.finalexec.npdev.service.RuntimePluginStatusSummary;
import com.finalexec.npdev.service.RuntimeRefArtifactRealizationProvider;
import com.finalexec.npdev.service.TimeBoundedPluginExecutionEngine;
import com.npdev.adapters.geo.inproc.InProcGeoCapabilityAdapter;
import com.npdev.adapters.mail.inproc.InProcMailCapabilityAdapter;
import com.npdev.adapters.mail.smtp.SmtpMailCapabilityAdapter;
import com.npdev.adapters.notification.inproc.InProcNotificationCapabilityAdapter;
import com.npdev.adapters.notification.inproc.InProcWarningNotificationCapabilityAdapter;
import com.npdev.adapters.persistence.inproc.InMemoryPersistenceCapabilityAdapter;
import com.npdev.adapters.persistence.postgres.PostgresPersistenceCapabilityAdapter;
import com.npdev.adapters.signature.inproc.InProcSignatureCapabilityAdapter;
import com.npdev.adapters.signature.x509.PdfFormat;
import com.npdev.adapters.signature.x509.RevocationSettings;
import com.npdev.adapters.signature.x509.TimestampSettings;
import com.npdev.adapters.signature.x509.X509SignatureCapabilityAdapter;
import com.npdev.adapters.signature.x509.X509Settings;
import com.npdev.adapters.webhook.inproc.InProcWebhookCapabilityAdapter;
import com.npdev.dsl.v1.compiled.CompiledCapability;
import com.npdev.dsl.v1.compiled.CompiledCapabilityBinding;
import com.npdev.kernel.capabilities.CapabilityBindingResolver;
import com.npdev.kernel.concepts.ConceptGatewaySemanticPolicy;
import com.npdev.kernel.ports.ConceptStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Configuration
public class NpdevPluginConfig {

    @Bean
    public RuntimePluginProfileResolver.ResolvedRuntimePluginProfile runtimePluginProfile(
            @Value("${npdev.runtime.deployment-profile:${npdev.runtime.plugin-profile:default}}") String deploymentProfile,
            @Value("${npdev.runtime.deployment.bindings-manifest:${npdev.runtime.bindings-manifest:}}") String bindingsManifest,
            @Value("${npdev.runtime.deployment.plugin-manifest:${npdev.runtime.plugin-manifest:}}") String pluginManifest,
            @Value("${npdev.runtime.execution-environment:${npdev.runtime.environment:}}") String executionEnvironment
    ) {
        return new RuntimePluginProfileResolver(
                deploymentProfile,
                bindingsManifest,
                pluginManifest,
                executionEnvironment
        ).resolve();
    }

    @Bean
    public PluginManifestSchemaValidator pluginManifestSchemaValidator() {
        return new PluginManifestSchemaValidator();
    }

    @Bean
    public RuntimePluginManifestLoader runtimePluginManifestLoader(
            ObjectMapper objectMapper,
            PluginManifestSchemaValidator pluginManifestSchemaValidator
    ) {
        return new RuntimePluginManifestLoader(objectMapper, pluginManifestSchemaValidator);
    }

    @Bean
    public RuntimePluginManifest runtimePluginManifest(
            RuntimePluginManifestLoader runtimePluginManifestLoader,
            RuntimePluginProfileResolver.ResolvedRuntimePluginProfile runtimePluginProfile
    ) {
        return runtimePluginManifestLoader.load(runtimePluginProfile.pluginManifestPath());
    }

    @Bean
    public PluginPackageSchemaValidator pluginPackageSchemaValidator() {
        return new PluginPackageSchemaValidator();
    }

    @Bean
    public RuntimePluginPackageDescriptorLoader runtimePluginPackageDescriptorLoader(
            ObjectMapper objectMapper,
            PluginPackageSchemaValidator pluginPackageSchemaValidator
    ) {
        return new RuntimePluginPackageDescriptorLoader(objectMapper, pluginPackageSchemaValidator);
    }

    @Bean
    public RuntimePluginPackageDiscoveryService runtimePluginPackageDiscoveryService(
            ObjectMapper objectMapper,
            @Value("${npdev.runtime.plugin-package-location:npdev/plugin-packages}") String discoveryLocation,
            @Value("${npdev.runtime.plugin-package-directory:}") String pluginPackageDirectory,
            @Value("${npdev.runtime.plugin-package-discovery-mode:}") String pluginPackageDiscoveryMode
    ) {
        return new RuntimePluginPackageDiscoveryService(
                objectMapper,
                discoveryLocation,
                pluginPackageDirectory,
                pluginPackageDiscoveryMode
        );
    }

    @Bean
    public RuntimePluginPackageCompatibilityEvaluator runtimePluginPackageCompatibilityEvaluator(
            @Value("${npdev.runtime.plugin-package-runtime-api-version:1.0}") String runtimeApiVersion,
            @Value("${npdev.runtime.plugin-package-bootstrap-version:1.0.0}") String bootstrapVersion,
            @Value("${npdev.runtime.plugin-package-npdev-version:0.1.0}") String runtimeNpdevVersion,
            RuntimePluginProfileResolver.ResolvedRuntimePluginProfile runtimePluginProfile
    ) {
        return new RuntimePluginPackageCompatibilityEvaluator(
                runtimeApiVersion,
                bootstrapVersion,
                runtimeNpdevVersion,
                "1.0",
                runtimePluginProfile.pluginManifestPath()
        );
    }

    @Bean
    public RuntimePluginPackageTrustEvaluator runtimePluginPackageTrustEvaluator() {
        return new RuntimePluginPackageTrustEvaluator(List.of("internal", "local-dev"), true);
    }

    @Bean
    public RuntimePluginPackageAdmissionEvaluator runtimePluginPackageAdmissionEvaluator(
            RuntimePluginPackageCompatibilityEvaluator runtimePluginPackageCompatibilityEvaluator,
            RuntimePluginPackageTrustEvaluator runtimePluginPackageTrustEvaluator
    ) {
        return new RuntimePluginPackageAdmissionEvaluator(
                runtimePluginPackageCompatibilityEvaluator,
                runtimePluginPackageTrustEvaluator
        );
    }

    @Bean
    public RuntimePluginPackageCatalog runtimePluginPackageCatalog(
            RuntimePluginPackageDiscoveryService runtimePluginPackageDiscoveryService,
            RuntimePluginPackageDescriptorLoader runtimePluginPackageDescriptorLoader,
            RuntimePluginPackageAdmissionEvaluator runtimePluginPackageAdmissionEvaluator
    ) {
        RuntimePluginPackageDiscoveryService.DiscoveryResult discoveryResult = runtimePluginPackageDiscoveryService.discover();
        List<RuntimePluginPackageCatalog.PackageCatalogEntry> entries = discoveryResult.candidates().stream()
                .map(candidate -> buildPluginPackageCatalogEntry(
                        candidate,
                        runtimePluginPackageDescriptorLoader,
                        runtimePluginPackageAdmissionEvaluator
                ))
                .toList();
        return new RuntimePluginPackageCatalog(
                discoveryResult,
                runtimePluginPackageAdmissionEvaluator.toSummary(),
                runtimePluginPackageAdmissionEvaluator.trustPolicySummary(),
                entries
        );
    }

    @Bean
    public RuntimePluginAdapterRegistry runtimePluginAdapterRegistry(RuntimePluginManifest runtimePluginManifest) {
        return new RuntimePluginAdapterRegistry(runtimePluginManifest);
    }

    @Bean
    public RuntimePluginRuntimeRefResolver runtimePluginRuntimeRefResolver(
            RuntimePluginRealizationProviderCatalog runtimePluginRealizationProviderCatalog
    ) {
        return new RuntimePluginRuntimeRefResolver(runtimePluginRealizationProviderCatalog);
    }

    @Bean
    public RuntimePluginRealizationProviderCatalog runtimePluginRealizationProviderCatalog(
            List<RuntimePluginRealizationProvider> runtimePluginRealizationProviders
    ) {
        return new RuntimePluginRealizationProviderCatalog(runtimePluginRealizationProviders);
    }

    @Bean
    public RuntimePluginPackagedArtifactHandlerResolver runtimePluginPackagedArtifactHandlerResolver(
            RuntimePluginRuntimeRefResolver runtimePluginRuntimeRefResolver
    ) {
        return new RuntimePluginPackagedArtifactHandlerResolver(runtimePluginRuntimeRefResolver);
    }

    @Bean
    public RuntimePluginArtifactRealizationProvider classpathArtifactRealizationProvider(
            RuntimePluginPackagedArtifactHandlerResolver runtimePluginPackagedArtifactHandlerResolver
    ) {
        return new ClasspathArtifactRealizationProvider(runtimePluginPackagedArtifactHandlerResolver);
    }

    @Bean
    public RuntimePluginArtifactRealizationProvider filesystemArtifactRealizationProvider(
            RuntimePluginPackagedArtifactHandlerResolver runtimePluginPackagedArtifactHandlerResolver
    ) {
        return new FilesystemArtifactRealizationProvider(runtimePluginPackagedArtifactHandlerResolver);
    }

    @Bean
    public RuntimePluginArtifactRealizationProvider runtimeRefArtifactRealizationProvider(
            RuntimePluginRuntimeRefResolver runtimePluginRuntimeRefResolver
    ) {
        return new RuntimeRefArtifactRealizationProvider(runtimePluginRuntimeRefResolver);
    }

    @Bean
    public RuntimePluginArtifactRealizationProvider javaSourceArtifactRealizationProvider(
            RuntimePluginRuntimeRefResolver runtimePluginRuntimeRefResolver
    ) {
        return new JavaSourceArtifactRealizationProvider(runtimePluginRuntimeRefResolver);
    }

    /**
     * SEC-5: the app-wide pool of OS-process-isolated workers {@code PluginIpcCapabilityHandler} routes
     * every {@code plugin:java-source} invoke through, and (B30/SEC-9) {@code PluginControllerProxyHandler}
     * routes every {@code plugin:java-controller} HTTP request through. Returns {@code null} (no bean
     * instance, per Spring's own {@code @Bean}-returning-null contract) when BOTH
     * {@code java-source-runtime-refs.json} and {@code plugin-controller-routes.json} are absent/empty
     * -- the SAME graceful-absence signal {@link JavaSourceRuntimeRefManifestLoader} and
     * {@link PluginControllerRouteManifestLoader} already use -- so an app with no isolated mount of
     * either kind never spawns a single idle child JVM. Rung 4 / S3.4 + S6: flow code counts as a third kind, always -- there
     * is no in-process mode any more, so a {@code flow-code-refs.json} with entries gets the pool.
     */
    @Bean(destroyMethod = "close")
    public PluginIpcChildProcessPool pluginIpcChildProcessPool(
            ObjectMapper objectMapper,
            @Value("${npdev.runtime.plugin-ipc-pool.size:2}") int poolSize,
            @Value("${npdev.runtime.plugin-ipc-pool.max-invocations-per-worker:200}") int maxInvocationsPerWorker,
            @Value("${npdev.runtime.plugin-ipc-pool.idle-timeout-ms:600000}") long idleTimeoutMs,
            @Value("${npdev.runtime.plugin-ipc-pool.memory-limit-mb:0}") int memoryLimitMb,
            @Value("${npdev.runtime.plugin-ipc-pool.cpu-rate-percent:0}") int cpuRatePercent,
            @Value("${npdev.runtime.plugin-ipc-pool.sandbox:}") String sandbox,
            @Value("${npdev.runtime.plugin-ipc-pool.invoke-timeout-ms:30000}") long invokeTimeoutMs,
            @Value("${npdev.runtime.plugin-ipc-pool.acquire-timeout-ms:5000}") long acquireTimeoutMs,
            @Value("${npdev.runtime.flow-code.isolation:}") String flowCodeIsolation,
            Environment environment
    ) throws java.io.IOException {
        JavaSourceRuntimeRefManifest javaSourceManifest = new JavaSourceRuntimeRefManifestLoader(objectMapper).load();
        PluginControllerRouteManifest controllerRouteManifest = new PluginControllerRouteManifestLoader(objectMapper).load();
        // Rung 4 / S3.4 + S6: a flow's trusted-source code is a third kind of isolated mount, and the only way it runs. A stale
        // 'off' (or any other value) of the retired selector refuses the boot here, before any worker is spawned.
        boolean prodProfile = environment.acceptsProfiles(Profiles.of("prod"));
        FlowCodeBootGate.check(flowCodeIsolation);
        FlowCodeRefManifest flowCodeManifest = new FlowCodeRefManifestLoader(objectMapper).load();
        if (javaSourceManifest.byRuntimeRef().isEmpty() && controllerRouteManifest.isEmpty()
                && flowCodeManifest.byCapability().isEmpty()) {
            return null;
        }
        // Rung 4 / S2: off|auto|required, unset = required in the prod profile and auto elsewhere; anything else
        // (including the old 'on') refuses the boot rather than being read as something it is not.
        PluginSandboxMode sandboxMode = PluginSandboxBootGate.parseMode(sandbox, prodProfile);
        PluginProcessResourceLimits limits = new PluginProcessResourceLimits(
                memoryLimitMb > 0 ? memoryLimitMb : null,
                cpuRatePercent > 0 ? cpuRatePercent : null,
                sandboxMode);
        // The gate runs only here -- after the "no plugin mounted" null return above -- so an app with no plugin
        // code is never blocked by a sandbox it does not need.
        PluginSandboxBootGate.check(limits, PluginProcessResourceLimiter.forCurrentOs(), prodProfile);
        // SEC-10 (B30 lift): a pooled worker no longer runs on the host's own full classpath -- only
        // the entries containing something the child genuinely needs (PluginIpcChildProcessMain,
        // kernel, Jackson, the app's own compiled output, Spring's web-annotation classes when a
        // plugin:java-controller mount exists, and -- 2026-09-06 fix -- any third-party class a
        // mounted plugin's own compiled code genuinely references). See PluginChildClasspath's own
        // javadoc.
        List<String> pluginOwnedClassNames = Stream.concat(
                javaSourceManifest.byRuntimeRef().values().stream().map(JavaSourceRuntimeRefManifest.Entry::mainClass),
                Stream.concat(
                        controllerRouteManifest.byCapability().values().stream().map(PluginControllerRouteManifest.Entry::controllerClassName),
                        flowCodeManifest.byCapability().values().stream().map(FlowCodeRefManifest.Entry::className))
        ).toList();
        String restrictedClasspath = PluginChildClasspath.compute(
                System.getProperty("java.class.path"), !controllerRouteManifest.isEmpty(), pluginOwnedClassNames);
        PluginContainmentTierLog.logAtBoot(restrictedClasspath, limits);
        return new PluginIpcChildProcessPool(
                poolSize,
                maxInvocationsPerWorker,
                Duration.ofMillis(idleTimeoutMs),
                restrictedClasspath,
                limits,
                PluginIpcPoolTimeouts.ofMillis(invokeTimeoutMs, acquireTimeoutMs)
        );
    }

    /**
     * Rung 4 / S3.4 + S6: the host side of a sandboxed flow run. Returns {@code null} (no bean, so the generated adapter's
     * {@code Optional<FlowCodeHost>} is empty) only when the app declares no flow code at all ({@code flow-code-refs.json}
     * absent or empty) -- then there is nothing to run. An app WITH flow code and no worker pool refuses the boot: the author's
     * class never falls back to running in the host JVM.
     */
    @Bean
    public FlowCodeHost flowCodeHost(
            ObjectMapper objectMapper,
            ObjectProvider<PluginIpcChildProcessPool> pool,
            @Value("${npdev.runtime.flow-code.isolation:}") String isolation,
            @Value("${npdev.runtime.flow-code.max-callbacks-per-invocation:" + FlowCodeHostSettings.DEFAULT_MAX_CALLBACKS + "}") int maxCallbacks,
            @Value("${npdev.runtime.flow-code.max-records-per-invocation:" + FlowCodeHostSettings.DEFAULT_MAX_RECORDS + "}") int maxRecords,
            @Value("${npdev.runtime.flow-code.concept-allowlist:enforce}") String conceptAllowlist
    ) {
        // Same gate as the pool bean, on purpose: Spring creates the two in no fixed order and either one must refuse a stale
        // 'off' by itself, never rely on the other having run first.
        FlowCodeBootGate.check(isolation);
        FlowCodeRefManifest declared = new FlowCodeRefManifestLoader(objectMapper).load();
        // Read before anything is spawned: a typo of 'enforce' must not boot as 'warn'.
        FlowCodeHostSettings.ConceptAllowlistMode allowlistMode = parseConceptAllowlist(conceptAllowlist);
        if (declared.byCapability().isEmpty()) {
            return null;
        }
        PluginIpcChildProcessPool workerPool = pool.getIfAvailable();
        if (workerPool == null) {
            throw new IllegalStateException("B30:flow_code_pool_missing: the app declares flow code but no worker pool exists "
                    + "for it, and flow code never runs in the host JVM");
        }
        return new FlowCodeHost(workerPool, new FlowCodeHostSettings(maxCallbacks, maxRecords, allowlistMode));
    }

    /** Package-visible for its unit test. An empty value is the default, and the default is ENFORCE (owner decision G8, REG-385). */
    static FlowCodeHostSettings.ConceptAllowlistMode parseConceptAllowlist(String raw) {
        String text = raw == null ? "" : raw.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (text) {
            case "warn" -> FlowCodeHostSettings.ConceptAllowlistMode.WARN;
            case "", "enforce" -> FlowCodeHostSettings.ConceptAllowlistMode.ENFORCE;
            default -> throw new IllegalStateException("npdev.runtime.flow-code.concept-allowlist='" + raw.trim()
                    + "' is not one of warn|enforce");
        };
    }

    @Bean
    public RuntimePluginPackageRealizationService runtimePluginPackageRealizationService(
            RuntimePluginPackageCatalog runtimePluginPackageCatalog,
            RuntimePluginProfileResolver.ResolvedRuntimePluginProfile runtimePluginProfile,
            List<RuntimePluginArtifactRealizationProvider> runtimePluginArtifactRealizationProviders
    ) {
        return new RuntimePluginPackageRealizationService(
                runtimePluginPackageCatalog,
                runtimePluginProfile.pluginManifestPath(),
                runtimePluginArtifactRealizationProviders
        );
    }

    @Bean
    public RuntimePluginRealizationProvider notificationInProcRuntimePluginRealizationProvider() {
        return namedRuntimePluginRealizationProvider(
                "notificationInProcCapabilityAdapter",
                InProcNotificationCapabilityAdapter::new
        );
    }

    @Bean
    public RuntimePluginRealizationProvider notificationWarningRuntimePluginRealizationProvider() {
        return namedRuntimePluginRealizationProvider(
                "notificationWarningCapabilityAdapter",
                InProcWarningNotificationCapabilityAdapter::new
        );
    }

    // The built-in `geo` capability (distance + nearest candidate): pure arithmetic, so nothing to configure.
    @Bean
    public RuntimePluginRealizationProvider geoInProcRuntimePluginRealizationProvider() {
        return namedRuntimePluginRealizationProvider(
                "geoInProcCapabilityAdapter",
                InProcGeoCapabilityAdapter::new
        );
    }

    // REG-383: the built-in `signature` capability (sign / verify a document with an Ed25519 key kept in the app's
    // secrets directory). The key pair is created on the first sign, never at boot, so an app that does not bind it
    // pays nothing; <app>/secrets is one of the directories regeneration never deletes.
    @Bean
    public RuntimePluginRealizationProvider signatureInProcRuntimePluginRealizationProvider(
            @Value("${npdev.signature.key-dir:${user.dir}/secrets/signature}") String keyDir
    ) {
        return namedRuntimePluginRealizationProvider(
                "signatureInProcCapabilityAdapter",
                () -> new InProcSignatureCapabilityAdapter(java.nio.file.Path.of(keyDir))
        );
    }

    // REG-384: the certificate-based `signature` adapter (signature-x509). The PKCS#12 certificate, its password and the trust
    // anchors live under <app>/secrets/signature (never in the model); the password may instead come from the environment
    // variable NPDEV_SIGNATURE_PASSWORD. Nothing is read until the first call, so an app that does not bind it pays nothing.
    @Bean
    public RuntimePluginRealizationProvider signatureX509RuntimePluginRealizationProvider(
            @Value("${npdev.signature.provider:pkcs12}") String provider,
            @Value("${npdev.signature.pkcs12.file:${user.dir}/secrets/signature/certificate.pfx}") String pkcs12File,
            @Value("${npdev.signature.pkcs12.password-file:${user.dir}/secrets/signature/certificate.pass}") String passwordFile,
            @Value("${npdev.signature.trust-dir:${user.dir}/secrets/signature/trust}") String trustDir,
            @Value("${npdev.signature.revocation:soft}") String revocationMode,
            @Value("${npdev.signature.revocation-cache-dir:${user.dir}/data/signature/revocation-cache}") String revocationCacheDir,
            @Value("${npdev.signature.revocation-timeout-ms:5000}") long revocationTimeoutMs,
            @Value("${npdev.signature.timestamp.url:}") String timestampUrl,
            @Value("${npdev.signature.timestamp.timeout-ms:10000}") long timestampTimeoutMs,
            @Value("${npdev.signature.pdf:pades}") String pdfFormat
    ) {
        // Parsed now, not on first use: a typo of `hard` must refuse the boot, never quietly become `soft`.
        RevocationSettings revocation = RevocationSettings.defaults()
                .withMode(RevocationSettings.Mode.parse(revocationMode))
                .withCacheDir(java.nio.file.Path.of(revocationCacheDir))
                .withTimeout(java.time.Duration.ofMillis(revocationTimeoutMs));
        // Same rule for the time stamp authority (RFC 3161): blank = none; anything that is not an http(s) address refuses the boot.
        // Its certificate goes in <trust-dir>/tsa/ (or in any trust folder); sign then fails, never silently skips the time stamp.
        TimestampSettings timestamp = TimestampSettings.of(timestampUrl, java.time.Duration.ofMillis(timestampTimeoutMs));
        // What sign does with a PDF: pades (default, the signature is written into the PDF) or detached (a CMS beside the file).
        // Parsed now like the others: a typo refuses the boot instead of silently choosing a format.
        PdfFormat pdf = PdfFormat.parse(pdfFormat);
        return namedRuntimePluginRealizationProvider(
                "signatureX509CapabilityAdapter",
                () -> {
                    if (!"pkcs12".equalsIgnoreCase(provider == null ? "" : provider.trim())) {
                        throw new IllegalStateException("npdev.signature.provider='" + provider
                                + "' is not supported by signature-x509 (only 'pkcs12')");
                    }
                    return new X509SignatureCapabilityAdapter(new X509Settings(
                            java.nio.file.Path.of(pkcs12File),
                            java.nio.file.Path.of(passwordFile),
                            System.getenv(X509Settings.PASSWORD_ENVIRONMENT_VARIABLE),
                            java.nio.file.Path.of(trustDir),
                            revocation,
                            timestamp,
                            pdf));
                }
        );
    }

    @Bean
    public RuntimePluginRealizationProvider mailInProcRuntimePluginRealizationProvider() {
        return namedRuntimePluginRealizationProvider(
                "mailInProcCapabilityAdapter",
                InProcMailCapabilityAdapter::new
        );
    }

    // LNCH-11: constructed lazily (realize() is only invoked if a model actually binds a
    // capability to adapterId "mail-smtp") -- same reason persistencePostgresRuntimePluginRealizationProvider
    // can require a DataSource unconditionally without breaking in-memory-only apps.
    @Bean
    public RuntimePluginRealizationProvider mailSmtpRuntimePluginRealizationProvider(
            @Value("${npdev.mail.smtp.host:}") String host,
            @Value("${npdev.mail.smtp.port:25}") int port,
            @Value("${npdev.mail.smtp.username:}") String username,
            @Value("${npdev.mail.smtp.password:}") String password,
            @Value("${npdev.mail.smtp.from:no-reply@example.com}") String from,
            @Value("${npdev.mail.smtp.starttls:true}") boolean startTls,
            // R8d (RUN-4): adapter-owned deadline, independent of CapabilityExecutionPolicy (see
            // SmtpMailCapabilityAdapter's javadoc). connectTimeoutMs bounds the TCP handshake;
            // ioTimeoutMs bounds every subsequent read/write on the session; maxRetries is retries
            // AFTER the first attempt, only for a MessagingException wrapping an IOException.
            @Value("${npdev.mail.smtp.connectTimeoutMs:10000}") long connectTimeoutMs,
            @Value("${npdev.mail.smtp.ioTimeoutMs:30000}") long ioTimeoutMs,
            @Value("${npdev.mail.smtp.maxRetries:2}") int maxRetries,
            @Value("${npdev.mail.smtp.retryBackoffMs:1000}") long retryBackoffMs
    ) {
        return namedRuntimePluginRealizationProvider(
                "mailSmtpCapabilityAdapter",
                () -> new SmtpMailCapabilityAdapter(
                        host, port, username, password, from, startTls,
                        Duration.ofMillis(connectTimeoutMs),
                        Duration.ofMillis(ioTimeoutMs),
                        maxRetries,
                        Duration.ofMillis(retryBackoffMs)
                )
        );
    }

    /** REG-208 (B28 lift): {@code modelHolder.get()} is deferred INSIDE the lazy {@code realize()}
     * supplier, not captured eagerly here -- an adapter not yet realized at reload time picks up
     * the CURRENT model the first time it actually is. An already-realized adapter's own internal
     * snapshot (if any) is a named residual, same shape as {@code NpdevCapabilityBindingConfig
     * #invariantEngine}. */
    @Bean
    public RuntimePluginRealizationProvider persistenceInMemoryRuntimePluginRealizationProvider(
            ModelHolder modelHolder,
            ConceptStore conceptStore,
            ObjectProvider<ConceptGatewaySemanticPolicy> semanticPolicyProvider
    ) {
        return namedRuntimePluginRealizationProvider(
                "persistenceInMemoryCapabilityAdapter",
                // REG-187: inject the SAME ConceptStore the generated service's CRUD reads, so a
                // flow-driven create is visible to the service's post-flow findById under InMemory.
                () -> {
                    InMemoryPersistenceCapabilityAdapter adapter =
                            new InMemoryPersistenceCapabilityAdapter(modelHolder.get(), conceptStore);
                    // ENG-6: flow creates get the same defaulting pass as the CRUD API.
                    adapter.setSemanticPolicy(semanticPolicyProvider.getIfAvailable());
                    return adapter;
                }
        );
    }

    @Bean
    public RuntimePluginRealizationProvider persistencePostgresRuntimePluginRealizationProvider(
            ObjectProvider<DataSource> dataSourceProvider,
            @Value("${npdev.storage.mode:in-memory}") String storageMode,
            ModelHolder modelHolder,
            ConceptStore conceptStore,
            ObjectProvider<ConceptGatewaySemanticPolicy> semanticPolicyProvider
    ) {
        return namedRuntimePluginRealizationProvider(
                "persistencePostgresCapabilityAdapter",
                () -> {
                    DataSource dataSource = dataSourceProvider.getIfAvailable();
                    if ("in-memory".equalsIgnoreCase(storageMode)) {
                        InMemoryPersistenceCapabilityAdapter inMemory =
                                new InMemoryPersistenceCapabilityAdapter(modelHolder.get(), conceptStore);
                        inMemory.setSemanticPolicy(semanticPolicyProvider.getIfAvailable());
                        return inMemory;
                    }
                    if (dataSource == null) {
                        throw new IllegalStateException("DataSource is required for postgres persistence adapter");
                    }
                    // REG-231: a transaction-aware proxy so this adapter's own dataSource.getConnection()
                    // joins the ambient Spring transaction when one is active on the calling thread (same
                    // mechanism JdbcBusinessConceptStore's DataSourceUtils.getConnection uses) -- applied
                    // here, not inside the adapter itself, because persistence-postgres is a deliberately
                    // Spring-free module (see its build.gradle). Only takes effect once the capability
                    // dispatch that calls this adapter also runs synchronously on that same thread.
                    PostgresPersistenceCapabilityAdapter postgres = new PostgresPersistenceCapabilityAdapter(
                            new TransactionAwareDataSourceProxy(dataSource), modelHolder.get());
                    // ENG-6: flow creates get the same defaulting pass as the CRUD API.
                    postgres.setSemanticPolicy(semanticPolicyProvider.getIfAvailable());
                    // Flow writes are this adapter's own SQL: they pass through the one ConceptStore so rollups and
                    // live-change notices follow them like every other write.
                    postgres.setConceptStore(conceptStore);
                    return postgres;
                }
        );
    }

    @Bean
    public RuntimePluginRealizationProvider webhookInProcRuntimePluginRealizationProvider() {
        return namedRuntimePluginRealizationProvider(
                "webhookInProcCapabilityAdapter",
                InProcWebhookCapabilityAdapter::new
        );
    }

    @Bean
    public RuntimePluginRealizationProvider customProcedureRuntimePluginRealizationProvider() {
        return namedRuntimePluginRealizationProvider(
                "genericCustomProcedureCapabilityAdapter",
                GenericCustomProcedureCapabilityAdapter::new
        );
    }

    @Bean
    public RuntimePluginRealizationProvider genericMountedCapabilityRuntimePluginRealizationProvider() {
        return namedRuntimePluginRealizationProvider(
                "genericMountedCapabilityHandler",
                GenericMountedCapabilityHandler::new
        );
    }

    @Bean
    public PluginExecutionPolicyEvaluator pluginExecutionPolicyEvaluator(
            Environment environment,
            RuntimePluginProfileResolver.ResolvedRuntimePluginProfile runtimePluginProfile,
            @Value("${npdev.runtime.plugin-policy.deny-plugin-ids:}") String deniedPluginIds,
            @Value("${npdev.runtime.plugin-policy.deny-adapter-ids:}") String deniedAdapterIds,
            @Value("${npdev.runtime.plugin-policy.allow-plugin-ids:}") String allowedPluginIds,
            @Value("${npdev.runtime.plugin-policy.allow-adapter-ids:}") String allowedAdapterIds
    ) {
        return new PluginExecutionPolicyEvaluator(
                environment,
                runtimePluginProfile.executionEnvironment(),
                deniedPluginIds,
                deniedAdapterIds,
                allowedPluginIds,
                allowedAdapterIds
        );
    }

    @Bean
    public RuntimePluginExecutionSummaryStore runtimePluginExecutionSummaryStore(
            ObjectMapper objectMapper,
            @Value("${npdev.runtime.plugin-execution-summary-path:runtime-data/plugin-executions.jsonl}") String executionSummaryPath
    ) {
        return new FileRuntimePluginExecutionSummaryStore(objectMapper, java.nio.file.Path.of(executionSummaryPath));
    }

    @Bean(destroyMethod = "close")
    public TimeBoundedPluginExecutionEngine timeBoundedPluginExecutionEngine(
            PluginExecutionPolicyEvaluator pluginExecutionPolicyEvaluator,
            RuntimePluginExecutionSummaryStore runtimePluginExecutionSummaryStore,
            @Value("${npdev.runtime.plugin-timeout-ms:1000}") long pluginTimeoutMs
    ) {
        return new TimeBoundedPluginExecutionEngine(
                pluginTimeoutMs,
                pluginExecutionPolicyEvaluator,
                runtimePluginExecutionSummaryStore
        );
    }

    /** REG-208 (B28 lift): a boot-time diagnostic snapshot, same posture as {@code
     * NpdevObservabilityConfig#startupValidator} -- computed once from {@code modelHolder.get()} at
     * construction; not reload-aware, and not expected to be (a diagnostics report of the profile
     * this instance BOOTED with). */
    @Bean
    public RuntimePluginProfileDiagnostics runtimePluginProfileDiagnostics(
            RuntimePluginProfileResolver.ResolvedRuntimePluginProfile runtimePluginProfile,
            ModelHolder modelHolder,
            CapabilityBindingResolver capabilityBindingResolver,
            RuntimePluginManifest runtimePluginManifest,
            PluginExecutionPolicyEvaluator pluginExecutionPolicyEvaluator
    ) {
        Map<String, String> selectedAdapterIds = new LinkedHashMap<>();
        java.util.List<String> unresolvedCapabilities = new java.util.ArrayList<>();

        Map<String, CompiledCapability> capabilitiesByName = modelHolder.get().getCapabilities().stream()
                .collect(Collectors.toMap(
                        CompiledCapability::getName,
                        Function.identity(),
                        (left, right) -> right,
                        LinkedHashMap::new
                ));

        for (CompiledCapabilityBinding binding : modelHolder.get().getBindings()) {
            // externalAi (P4/G3) and fileStore (P5) are platform-served (ExternalAiPromptRunner,
            // FileStoreCapabilityHandler), never a plugin contribution -- registered directly by
            // NpdevCapabilityBindingConfig, like eventbus. INT-2: so is every capability bound to
            // adapter 'http-connector' (HttpConnectorCapabilityHandler), whatever its name.
            if ("eventbus".equalsIgnoreCase(binding.getCapability())
                    || "externalai".equalsIgnoreCase(binding.getCapability())
                    || "filestore".equalsIgnoreCase(binding.getCapability())
                    || "notify".equalsIgnoreCase(binding.getCapability())
                    || com.finalexec.connector.HttpConnectorCapabilityHandler.ADAPTER_ID.equalsIgnoreCase(binding.getAdapter())
                    // INT-5: outbound webhooks are platform-served too (QueuedWebhookCapabilityHandler).
                    || com.finalexec.webhook.QueuedWebhookCapabilityHandler.ADAPTER_ID.equalsIgnoreCase(binding.getAdapter())) {
                continue;
            }
            CompiledCapability capability = capabilitiesByName.get(binding.getCapability());
            if (capability == null) {
                continue;
            }
            var resolvedBinding = capabilityBindingResolver.resolve(
                    capability.getName(),
                    capability.getType(),
                    "",
                    pluginExecutionPolicyEvaluator.runtimeEnvironment()
            );
            if (resolvedBinding.isEmpty()) {
                unresolvedCapabilities.add(capability.getName());
                continue;
            }
            selectedAdapterIds.put(capability.getName(), resolvedBinding.get().adapterId());
        }

        List<String> admittedAdapterIds = runtimePluginManifest.toSummary().activeAdapterIds();
        List<String> missingAdapterIds = selectedAdapterIds.values().stream()
                .filter(adapterId -> admittedAdapterIds.stream().noneMatch(admitted -> admitted.equalsIgnoreCase(adapterId)))
                .distinct()
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .toList();

        RuntimePluginProfileDiagnostics diagnostics = new RuntimePluginProfileDiagnostics(
                runtimePluginProfile.activeProfile(),
                runtimePluginProfile.selectionMode(),
                runtimePluginProfile.bindingsManifestPath(),
                runtimePluginProfile.pluginManifestPath(),
                runtimePluginProfile.executionEnvironment(),
                admittedAdapterIds,
                selectedAdapterIds,
                unresolvedCapabilities.stream().sorted(String.CASE_INSENSITIVE_ORDER).toList(),
                missingAdapterIds,
                pluginExecutionPolicyEvaluator.policySummary()
        );
        diagnostics.assertCoherent();
        return diagnostics;
    }

    @Bean
    public RuntimePluginStatusSummary runtimePluginStatusSummary(
            RuntimePluginProfileResolver.ResolvedRuntimePluginProfile runtimePluginProfile,
            RuntimePluginManifest runtimePluginManifest,
            RuntimePluginProfileDiagnostics runtimePluginProfileDiagnostics,
            RuntimePluginPackageCatalog runtimePluginPackageCatalog,
            RuntimePluginPackageRealizationService runtimePluginPackageRealizationService,
            RuntimePluginPackagedArtifactHandlerResolver runtimePluginPackagedArtifactHandlerResolver,
            RuntimePluginRealizationProviderCatalog runtimePluginRealizationProviderCatalog,
            PluginExecutionPolicyEvaluator pluginExecutionPolicyEvaluator,
            TimeBoundedPluginExecutionEngine timeBoundedPluginExecutionEngine
    ) {
        return new RuntimePluginStatusSummary(
                runtimePluginProfile,
                runtimePluginManifest,
                runtimePluginProfileDiagnostics,
                runtimePluginPackageCatalog,
                runtimePluginPackageRealizationService,
                runtimePluginPackagedArtifactHandlerResolver,
                runtimePluginRealizationProviderCatalog,
                pluginExecutionPolicyEvaluator,
                timeBoundedPluginExecutionEngine
        );
    }

    private static RuntimePluginRealizationProvider namedRuntimePluginRealizationProvider(
            String runtimeRef,
            java.util.function.Supplier<Object> supplier
    ) {
        return new RuntimePluginRealizationProvider() {
            @Override
            public String runtimeRef() {
                return runtimeRef;
            }

            @Override
            public Object realize() {
                return supplier.get();
            }
        };
    }

    private static RuntimePluginPackageCatalog.PackageCatalogEntry buildPluginPackageCatalogEntry(
            RuntimePluginPackageDiscoveryService.DiscoveredPackageCandidate candidate,
            RuntimePluginPackageDescriptorLoader runtimePluginPackageDescriptorLoader,
            RuntimePluginPackageAdmissionEvaluator runtimePluginPackageAdmissionEvaluator
    ) {
        try {
            var descriptor = runtimePluginPackageDescriptorLoader.load(candidate.resourcePath());
            return new RuntimePluginPackageCatalog.PackageCatalogEntry(
                    candidate,
                    descriptor,
                    runtimePluginPackageAdmissionEvaluator.evaluate(descriptor)
            );
        } catch (RuntimeException exception) {
            return new RuntimePluginPackageCatalog.PackageCatalogEntry(
                    candidate,
                    null,
                    RuntimePluginPackageAdmissionEvaluator.AdmissionDecision.reject(
                            "DESCRIPTOR_LOAD_FAILED",
                            exception.getMessage()
                    )
            );
        }
    }
}
