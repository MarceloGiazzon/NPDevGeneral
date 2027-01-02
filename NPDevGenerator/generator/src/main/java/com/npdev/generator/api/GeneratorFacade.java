package com.npdev.generator.api;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.parser.ResolvedModelSource;
import com.npdev.dsl.v1.settings.NpdevSettings;
import com.npdev.dsl.v1.settings.ResolvedSetting;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.dsl.v1.settings.SettingTarget;
import com.npdev.generator.emitters.BusinessUiEmitter;
import com.npdev.generator.emitters.ExtensionContainmentWarning;
import com.npdev.generator.emitters.SeedFilesEmitter;
import com.npdev.generator.emitters.CompanionPagesMenuEmitter;
import com.npdev.generator.emitters.AgentLinkPageEmitter;
import com.npdev.generator.emitters.OAuthConsentPageEmitter;
import com.npdev.generator.emitters.ChangePasswordPageEmitter;
import com.npdev.generator.emitters.InviteUserPageEmitter;
import com.npdev.generator.emitters.ResetPasswordPageEmitter;
import com.npdev.generator.emitters.SecurityPageEmitter;
import com.npdev.generator.emitters.UsersPageEmitter;
import com.npdev.generator.emitters.ControllerEmitter;
import com.npdev.generator.emitters.DtoEmitter;
import com.npdev.generator.emitters.EntityEmitter;
import com.npdev.generator.emitters.ErrorPagesEmitter;
import com.npdev.generator.emitters.ExtensionInventoryEmitter;
import com.npdev.generator.emitters.GeneratedFolderSignatureEmitter;
import com.npdev.generator.emitters.InfoPageEmitter;
import com.npdev.generator.emitters.LoginPageEmitter;
import com.npdev.generator.emitters.ThemeEmitter;
import com.npdev.generator.emitters.MetadataManifestAssetEmitter;
import com.npdev.generator.emitters.ModelAuthoringEmitter;
import com.npdev.generator.emitters.ModelMapEmitter;
import com.npdev.generator.emitters.ModelSurfaceEmitter;
import com.npdev.generator.emitters.PluginRequirementAssetEmitter;
import com.npdev.generator.emitters.RuntimeApiEmitter;
import com.npdev.generator.emitters.RuntimeAuthPropertiesEmitter;
import com.npdev.generator.emitters.RuntimeLogPropertiesEmitter;
import com.npdev.generator.emitters.SemanticGraphEmitter;
import com.npdev.generator.emitters.ServiceEmitter;
import com.npdev.generator.emitters.UntrustedExtensionEmitter;
import com.npdev.generator.emitters.GpuCheckEmitter;
import com.npdev.generator.emitters.WidgetCatalogueEmitter;
import com.npdev.generator.emitters.XrefEmitter;
import com.npdev.generator.guard.GeneratedProjectionGuard;
import com.npdev.generator.packs.LinkedSealedPack;
import com.npdev.generator.dbconfig.ConversionHookEmitter;
import com.npdev.generator.dbconfig.GeneratedDatabasePlan;
import com.npdev.generator.dbconfig.SchemaRealizationEmitter;
import com.npdev.generator.dbconfig.DatabaseEngine;
import com.npdev.generator.dbconfig.SchemaLifecyclePolicy;
import com.npdev.generator.dbconfig.SchemaLifecycleStrategy;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.provenance.BoxManifestEmitter;
import com.npdev.generator.provenance.PackCatalogEmitter;
import com.npdev.generator.provenance.ProvenanceIndexEmitter;
import com.npdev.generator.settings.SettingsManifestEmitter;
import com.npdev.generator.templates.TemplateEngine;

import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

public final class GeneratorFacade {

    private final TemplateEngine templates;
    private final GeneratedSourceWriter writer;
    private final SettingResolver settingResolver;
    private final List<String> installedPackAliases;
    /** F12: the platform packs directory GeneratorMain resolved (null = let the Store catalogue find it from the CWD). */
    private java.nio.file.Path platformPacksDir;

    /** F12: hand over the platform packs directory the caller already resolved (see PackCatalogEmitter). */
    public GeneratorFacade withPlatformPacksDir(java.nio.file.Path packsDir) {
        this.platformPacksDir = packsDir;
        return this;
    }

    public GeneratorFacade(TemplateEngine templates, GeneratedSourceWriter writer) {
        this(templates, writer, new SettingResolver(SettingStore.empty()));
    }

    public GeneratorFacade(TemplateEngine templates, GeneratedSourceWriter writer, SettingResolver settingResolver) {
        this(templates, writer, settingResolver, List.of());
    }

    /** {@code installedPackAliases} mirrors config.json's packs.included list (see GeneratorMain) --
     *  threaded through only so PackCatalogEmitter can mark these packs "included" in the Store
     *  catalog; composition itself already happened before this class runs. */
    public GeneratorFacade(
            TemplateEngine templates,
            GeneratedSourceWriter writer,
            SettingResolver settingResolver,
            List<String> installedPackAliases
    ) {
        this.templates = templates;
        this.writer = writer;
        this.settingResolver = settingResolver == null ? new SettingResolver(SettingStore.empty()) : settingResolver;
        this.installedPackAliases = installedPackAliases == null ? List.of() : List.copyOf(installedPackAliases);
    }

    public void generate(CompiledModel model, Path outRoot, Path schemaRealizationDir) throws Exception {
        generate(model, outRoot, schemaRealizationDir, (Path) null, legacyInMemoryPlan(model, outRoot, schemaRealizationDir, null));
    }

    public void generate(CompiledModel model, Path outRoot, Path schemaRealizationDir, Path modelSourcePath) throws Exception {
        generate(model, outRoot, schemaRealizationDir, modelSourcePath, legacyInMemoryPlan(model, outRoot, schemaRealizationDir, modelSourcePath));
    }

    /**
     * BUILD-2: convenience twin of the 4-arg {@link #generate(CompiledModel, Path, Path, Path)}
     * above, for callers/tests that want {@code linkedSealedPacks} without also having to
     * construct a real {@link ResolvedModelSource}/{@link GeneratedDatabasePlan} -- see the widest
     * overload's own doc for what the link list does.
     */
    public void generate(
            CompiledModel model,
            Path outRoot,
            Path schemaRealizationDir,
            Path modelSourcePath,
            List<LinkedSealedPack> linkedSealedPacks
    ) throws Exception {
        generate(model, outRoot, schemaRealizationDir, null, modelSourcePath,
                legacyInMemoryPlan(model, outRoot, schemaRealizationDir, modelSourcePath),
                List.of(), null, linkedSealedPacks, Map.of(), null);
    }

    /**
     * GAP-1: convenience twin of the 5-arg overload directly above, for callers/tests that ALSO want
     * {@code extensionFieldOrigins} (see the 9-arg overload's own doc) threaded into the generated UI
     * manifest without constructing a real {@link ResolvedModelSource}/{@link GeneratedDatabasePlan}.
     */
    public void generate(
            CompiledModel model,
            Path outRoot,
            Path schemaRealizationDir,
            Path modelSourcePath,
            List<LinkedSealedPack> linkedSealedPacks,
            Map<String, Map<String, String>> extensionFieldOrigins
    ) throws Exception {
        generate(model, outRoot, schemaRealizationDir, null, modelSourcePath,
                legacyInMemoryPlan(model, outRoot, schemaRealizationDir, modelSourcePath),
                List.of(), null, linkedSealedPacks, extensionFieldOrigins, null);
    }

    public void generate(CompiledModel model, Path outRoot, Path schemaRealizationDir, GeneratedDatabasePlan databasePlan) throws Exception {
        generate(model, outRoot, schemaRealizationDir, (Path) null, databasePlan);
    }

    public void generate(
            CompiledModel model,
            Path outRoot,
            Path schemaRealizationDir,
            Path modelSourcePath,
            GeneratedDatabasePlan databasePlan
    ) throws Exception {
        generate(model, outRoot, schemaRealizationDir, null, modelSourcePath, databasePlan);
    }

    public void generate(
            CompiledModel model,
            Path outRoot,
            Path schemaRealizationDir,
            ResolvedModelSource resolvedModelSource,
            GeneratedDatabasePlan databasePlan
    ) throws Exception {
        generate(model, outRoot, schemaRealizationDir, resolvedModelSource, databasePlan, List.of());
    }

    /**
     * LNCH-1 P6 (task 6.1/6.3): {@code migrationPlanDestructiveItemStableStrings} is
     * {@code com.npdev.generator.schemaevolution.MigrationPlan#destructiveItemStableStrings()},
     * threaded down to {@link SchemaRealizationEmitter}'s manifest (task 6.3's agreement-check
     * enrichment) when {@code GeneratorMain} computed a migration plan this generation pass (its
     * new, optional {@code --previous-compiled-model}/{@code --migration-plan-out} flags). Empty
     * for every existing caller -- zero behavior change when no plan was computed.
     */
    public void generate(
            CompiledModel model,
            Path outRoot,
            Path schemaRealizationDir,
            ResolvedModelSource resolvedModelSource,
            GeneratedDatabasePlan databasePlan,
            List<String> migrationPlanDestructiveItemStableStrings
    ) throws Exception {
        generate(model, outRoot, schemaRealizationDir, resolvedModelSource, databasePlan,
                migrationPlanDestructiveItemStableStrings, null);
    }

    /**
     * LNCH-1 P6 (task 6.2b): {@code destructiveAcknowledgmentToken} is
     * {@code GeneratorMain}'s new, optional {@code --destructiveAcknowledgment} CLI flag, threaded
     * down to {@link SchemaRealizationEmitter}'s manifest verbatim as the {@code destructiveAcknowledgment}
     * key -- the value {@code SchemaLifecycleExecutor}'s Phase 4 token check reads at boot. {@code null}
     * for every existing caller -- zero behavior change (the manifest key is emitted as {@code ""},
     * matching the shape every prior phase already produced).
     */
    public void generate(
            CompiledModel model,
            Path outRoot,
            Path schemaRealizationDir,
            ResolvedModelSource resolvedModelSource,
            GeneratedDatabasePlan databasePlan,
            List<String> migrationPlanDestructiveItemStableStrings,
            String destructiveAcknowledgmentToken
    ) throws Exception {
        generate(
                model,
                outRoot,
                schemaRealizationDir,
                resolvedModelSource,
                databasePlan,
                migrationPlanDestructiveItemStableStrings,
                destructiveAcknowledgmentToken,
                List.of()
        );
    }

    /**
     * BUILD-2 (BT-2's own "the linking" follow-on, ledger item BUILD-2): {@code linkedSealedPacks}
     * names the packs (see {@link LinkedSealedPack}) whose concepts this app links as a precompiled
     * sealed jar (see {@code com.npdev.generator.packs.SealedPackJarBuilder}) rather than generating
     * their own entity/repository sources. Empty for every existing caller -- zero behavior change.
     *
     * <p><b>Narrow by design, not by accident.</b> Only {@link EntityEmitter} and {@link
     * BusinessUiEmitter} skip a linked pack's concepts entirely -- the entity class already exists
     * in the sealed jar (re-emitting it would collide at compile time), and business-UI generation
     * for a linked concept is deferred (BUILD-2's own ledger item names it explicitly). {@link
     * DtoEmitter}, {@link ServiceEmitter}, {@link ControllerEmitter} and {@link RuntimeApiEmitter}
     * see the FULL model INCLUDING linked concepts -- a linked concept still needs its own generated
     * DTO/service/controller (referencing the sealed jar's REAL entity package/class name via {@link
     * LinkedSealedPack#resolve}, not the app's own default) to actually be reachable over HTTP, and
     * its CRUD permission grants/compiled-model metadata (both {@link RuntimeApiEmitter} concerns)
     * must cover it or every request 403s / "unknown entity"s at runtime even once a controller
     * exists. Every OTHER emitter in this method (schema realization, the model-xref, the model
     * surface, the metadata manifest, ...) already saw the FULL model before BUILD-2 touched
     * anything, because a linked pack's physical tables/DDL and cross-catalog metadata are unrelated
     * to whether its Java sources are generated locally or linked from a jar.
     */
    public void generate(
            CompiledModel model,
            Path outRoot,
            Path schemaRealizationDir,
            ResolvedModelSource resolvedModelSource,
            GeneratedDatabasePlan databasePlan,
            List<String> migrationPlanDestructiveItemStableStrings,
            String destructiveAcknowledgmentToken,
            List<LinkedSealedPack> linkedSealedPacks
    ) throws Exception {
        generate(
                model,
                outRoot,
                schemaRealizationDir,
                resolvedModelSource,
                databasePlan,
                migrationPlanDestructiveItemStableStrings,
                destructiveAcknowledgmentToken,
                linkedSealedPacks,
                Map.of()
        );
    }

    /**
     * PACK-10 step 4/GAP-1 wiring: {@code extensionFieldOrigins} is {@code
     * com.npdev.generator.packs.PackExtensionComposer.ExtensionComposition#extensionFieldOrigins()} --
     * per-concept, per-field attribution of which extension pack added a field, threaded straight into
     * {@link BusinessUiEmitter}'s {@code extensionSource} manifest attribute. Empty for every existing
     * caller (the 8-arg overload above delegates here with {@code Map.of()}) -- zero behavior change
     * when the app composes no extension packs.
     */
    public void generate(
            CompiledModel model,
            Path outRoot,
            Path schemaRealizationDir,
            ResolvedModelSource resolvedModelSource,
            GeneratedDatabasePlan databasePlan,
            List<String> migrationPlanDestructiveItemStableStrings,
            String destructiveAcknowledgmentToken,
            List<LinkedSealedPack> linkedSealedPacks,
            Map<String, Map<String, String>> extensionFieldOrigins
    ) throws Exception {
        generate(model, outRoot, schemaRealizationDir, resolvedModelSource, databasePlan,
                migrationPlanDestructiveItemStableStrings, destructiveAcknowledgmentToken,
                linkedSealedPacks, extensionFieldOrigins, null);
    }

    /**
     * W0.1 (NPDEV_ROADMAP_2026-09-12.md): {@code webAssetsRoot} is {@code GeneratorMain}'s
     * {@code --webAssetsRoot} CLI flag, threaded down to {@link ExtensionInventoryEmitter} so the
     * generated {@code handwrittenScreen} inventory category can see the same {@code web/} directory
     * {@code FinalAppAssembler} mounts into {@code static/} during assembly (a separate, later phase
     * with no visibility into this method's {@code outRoot}). {@code null} for every existing caller
     * (the 9-arg overload above delegates here) -- zero behavior change for an app with no {@code
     * web/} directory.
     */
    public void generate(
            CompiledModel model,
            Path outRoot,
            Path schemaRealizationDir,
            ResolvedModelSource resolvedModelSource,
            GeneratedDatabasePlan databasePlan,
            List<String> migrationPlanDestructiveItemStableStrings,
            String destructiveAcknowledgmentToken,
            List<LinkedSealedPack> linkedSealedPacks,
            Map<String, Map<String, String>> extensionFieldOrigins,
            Path webAssetsRoot
    ) throws Exception {
        generate(
                model,
                outRoot,
                schemaRealizationDir,
                resolvedModelSource,
                resolvedModelSource == null ? null : resolvedModelSource.rootModelPath(),
                databasePlan,
                migrationPlanDestructiveItemStableStrings,
                destructiveAcknowledgmentToken,
                linkedSealedPacks,
                extensionFieldOrigins,
                webAssetsRoot
        );
    }

    private void generate(
            CompiledModel model,
            Path outRoot,
            Path schemaRealizationDir,
            ResolvedModelSource resolvedModelSource,
            Path modelSourcePath,
            GeneratedDatabasePlan databasePlan
    ) throws Exception {
        generate(model, outRoot, schemaRealizationDir, resolvedModelSource, modelSourcePath, databasePlan,
                List.of(), null, List.of(), Map.of(), null);
    }

    private void generate(
            CompiledModel model,
            Path outRoot,
            Path schemaRealizationDir,
            ResolvedModelSource resolvedModelSource,
            Path modelSourcePath,
            GeneratedDatabasePlan databasePlan,
            List<String> migrationPlanDestructiveItemStableStrings,
            String destructiveAcknowledgmentToken,
            List<LinkedSealedPack> linkedSealedPacks,
            Map<String, Map<String, String>> extensionFieldOrigins,
            Path webAssetsRoot
    ) throws Exception {
        // REG-44: fail BEFORE emitting anything. A model that declares row-level access rules while
        // crud.kernelControlled is false would generate an app that silently enforces neither them nor
        // any coarse CRUD permission check -- see UnenforceableAccessRuleCheck for why that is an error
        // rather than a warning, and why the check cannot live in SemanticValidator.
        UnenforceableAccessRuleCheck.verify(model, settingResolver);
        AgentAccessChannelCheck.verify(model, settingResolver);
        com.npdev.generator.emitters.WebPushAssetsEmitter.verify(model, settingResolver);

        boolean kernelControlled = settingResolver.value(NpdevSettings.CRUD_KERNEL_CONTROLLED, SettingTarget.app());
        String superUserRole = settingResolver.value(NpdevSettings.SECURITY_SUPER_USER_ROLE, SettingTarget.app());
        boolean internalTablesEnabled = settingResolver.value(NpdevSettings.INTERNAL_TABLES, SettingTarget.app());

        // BUILD-2: EntityEmitter and BusinessUiEmitter below see a NARROWER model when a pack is
        // linked as a sealed jar (its entity class already exists in the jar; business UI for it is
        // deferred) -- Dto/Service/Controller/RuntimeApi see the FULL `model` instead, since a linked
        // concept still needs those to actually be reachable over HTTP. See this method's own
        // overload doc for exactly why.
        CompiledModel appOwnedSourceModel = excludeLinkedSealedPackConcepts(model, linkedSealedPacks);

        new EntityEmitter(templates, writer).emit(appOwnedSourceModel);
        new DtoEmitter(templates, writer).emit(model);
        new ServiceEmitter(templates, writer).emit(model, kernelControlled, settingResolver, linkedSealedPacks);
        new ControllerEmitter(templates, writer).emit(model, linkedSealedPacks);

        new RuntimeApiEmitter(templates, writer).emit(model, resolvedModelSource, modelSourcePath, superUserRole,
                settingResolver.value(NpdevSettings.UI_GENERATE_BUSINESS_UI, SettingTarget.app()));
        new SeedFilesEmitter(writer).emit(model, modelSourcePath);
        new CompanionPagesMenuEmitter(writer).emit(modelSourcePath);
        // login.html exists only for a jwt-mode app that generates the business UI (LoginPageEmitter, below): the info page
        // lists it under exactly that condition, so an api-key app no longer shows a link to a 404. The two flags are read
        // ONCE here and drive both the info page and the business-UI block below, so they cannot drift apart.
        boolean generateBusinessUi = settingResolver.value(NpdevSettings.UI_GENERATE_BUSINESS_UI, SettingTarget.app());
        boolean jwtMode = "jwt".equalsIgnoreCase(settingResolver.value(NpdevSettings.AUTH_MODE, SettingTarget.app()));
        boolean loginPageEmitted = generateBusinessUi && jwtMode;
        new InfoPageEmitter(templates, writer).emit(model, databasePlan, loginPageEmitted);
        // Beta 2026-12-08: friendly 404 / 4xx / 5xx pages (Spring serves static/error/<status>.html instead of the
        // Whitelabel Error Page). Unconditional and model-free, like info.html.
        new ErrorPagesEmitter(templates, writer).emit(model);
        // LOTE 3: np-page.css / np-page.js / npdev-i18n.js / np-page-i18n.js for every peripheral page (info, model
        // surface, model authoring, widget catalogue, build-time pages, operator console). Unconditional, like info.html.
        new com.npdev.generator.emitters.PeripheralPageAssetsEmitter(templates, writer).emit(model);
        // R10.2: schema-driven model surface, emitted unconditionally (like info.html) rather than
        // gated on UI_GENERATE_BUSINESS_UI -- it walks the canonical model JSON itself, not the
        // business UI's panels, so it has no dependency on that flag being on.
        new ModelSurfaceEmitter(templates, writer).emit(model);
        // EDIT-12: minimal client-side model-authoring replacement for AuthoringApp.js's
        // scaffolding/import-export capability -- also unconditional, also independent of
        // UI_GENERATE_BUSINESS_UI, for the same reason as ModelSurfaceEmitter above.
        new ModelAuthoringEmitter(templates, writer).emit(model);
        // REG-368: the model map (/model-map) -- the page, its scripts and the vendored ELK under static/, the graph
        // (npdev/model-graph.json) and the views shipped with the definition on the classpath only. Unconditional,
        // like ModelSurfaceEmitter: it describes the model, not the business UI.
        new ModelMapEmitter(templates, writer).emit(model, modelSourcePath);
        // FORM P5-T2: the resolved experiences/screens (+ the client files) -- writes nothing for a model without them.
        new com.npdev.generator.emitters.ExperienceEmitter(templates, writer)
                .emit(model, com.npdev.generator.emitters.WebPushAssetsEmitter.enabled(settingResolver));
        // Wave 2.2: widget reference page, also unconditional -- it describes the widget SYSTEM
        // (FieldWidgetDefaults.catalogue()), not this app's own panels.
        new WidgetCatalogueEmitter(templates, writer).emit(model);
        // GPU-1 (G2.4): the data-rule check manifest + WGSL shaders, opt-in only (checks.gpuArtifacts
        // defaults false) -- independent of UI_GENERATE_BUSINESS_UI, since the sweep checks the
        // concepts' own data rules, not generated screens.
        if (settingResolver.value(NpdevSettings.CHECKS_GPU_ARTIFACTS, SettingTarget.app())) {
            new GpuCheckEmitter(templates, writer).emit(model);
        }
        // THM-6: the app's themes -- validated here (an invalid theme fails generation), then shipped. NOT gated on the business UI:
        // npdev-display.js / npdev-theme.js / themes/index.json are loaded by every peripheral page (info, model surface, ...), which
        // are emitted unconditionally, so a ui.generateBusinessUi=false app must serve them too (LOTE 3 O8: a 404 on every page).
        new ThemeEmitter(templates, writer).emit(settingResolver, modelSourcePath);
        if (generateBusinessUi) {
            new BusinessUiEmitter(templates, writer).emit(
                    appOwnedSourceModel, superUserRole, settingResolver, extensionFieldOrigins);
            // SEC-11 (Session 3b): the jwt-mode login/signup screen, emitted only when the app
            // authenticates with JWT (apiKey apps sign in through the inline key field instead).
            new LoginPageEmitter(templates, writer).emit(
                    model == null ? "" : model.getNamespace(),
                    jwtMode, model);
            // WMS-9 N6: logged-in self-service "change my password" screen, same jwt-mode gating
            // as the login/signup screen above (an apiKey app has no user session to change).
            new ChangePasswordPageEmitter(templates, writer).emit(
                    model == null ? "" : model.getNamespace(),
                    jwtMode, model);
            // SEC-7: tenant-admin "Invite user" screen (backed by SEC-6's InvitationController), jwt-mode only.
            new InviteUserPageEmitter(templates, writer).emit(
                    model == null ? "" : model.getNamespace(),
                    jwtMode, model);
            // SEC-12: signed-in account-security screen (authenticator-app second factor), same gating.
            new SecurityPageEmitter(templates, writer).emit(
                    model == null ? "" : model.getNamespace(),
                    jwtMode, model);
            // The tenant administrator's Users screen (backed by AppUsersController), same jwt-mode gating.
            new UsersPageEmitter(templates, writer).emit(
                    model == null ? "" : model.getNamespace(),
                    jwtMode, model);
            // SEC-4: logged-out "forgot password" screen (mailed single-use code), same jwt-mode gating.
            new ResetPasswordPageEmitter(templates, writer).emit(
                    model == null ? "" : model.getNamespace(),
                    jwtMode, model);
            // AGENT-1 (A6.4): the Telegram/WhatsApp/MCP self-service page, same jwt-mode gating,
            // only when the model declares an agentAccess block at all.
            new AgentLinkPageEmitter(templates, writer).emit(
                    model, jwtMode);
            // SURF-8: the consent screen of the MCP connector's OAuth flow, only with mcp.oauth.enabled in jwt mode.
            new OAuthConsentPageEmitter(templates, writer).emit(
                    model, jwtMode, settingResolver.value(NpdevSettings.AUTH_LOGIN_PATH, SettingTarget.app()));
            // Phase 7: provenance/store/box-view admin surfaces ride along with the business UI,
            // since they are only reachable through its super-user admin nav.
            // P3.3: also computes and attaches each specialized concept's lineage (parent,
            // version/digest, inherits/adds/changes/removes) -- needs the model SOURCE, not just
            // the compiled model, since specialization provenance is already flattened away by
            // the time CompiledModel exists.
            new BoxManifestEmitter().emit(model, writer, resolvedModelSource, modelSourcePath);
            new PackCatalogEmitter().emit(writer, internalTablesEnabled, installedPackAliases, platformPacksDir);
        }
        // Web push (notify.webPush.enabled): the runtime switch always, the browser assets only when it is on. Outside
        // the business-UI block because an app can serve only /x/ experiences. Writes nothing for every other app.
        new com.npdev.generator.emitters.WebPushAssetsEmitter(templates, writer)
                .emit(model, settingResolver, generateBusinessUi);
        Map<String, List<String>> untrustedExtensionGeneratedPaths =
                new UntrustedExtensionEmitter(writer).emit(model, modelSourcePath);
        new MetadataManifestAssetEmitter(writer).emit(model, resolvedModelSource, modelSourcePath);

        // Stage 3: emit deterministic plugin requirement asset derived from the model source.
        new PluginRequirementAssetEmitter(writer).emit(resolvedModelSource, modelSourcePath);

        // XREF-1: the model-wide reference index, npdev/model-xref.json. Emitted from the same
        // model source the two emitters above read, so an app carries the answer to "what
        // references this field?" without a rebuild.
        new XrefEmitter(writer).emit(resolvedModelSource, modelSourcePath);

        // P2.2 (Path A Phase 2): the semantic relationship graph, npdev/semantic-graph.json --
        // XrefEmitter's own edges relabeled with a semantic verb, not a second traversal.
        new SemanticGraphEmitter(writer).emit(resolvedModelSource, modelSourcePath);

        // Auth: when the model personalizes auth.mode, emit the runtime auth properties that drive it.
        ResolvedSetting<String> authMode = settingResolver.resolve(NpdevSettings.AUTH_MODE, SettingTarget.app());
        if (authMode.isOverridden()) {
            new RuntimeAuthPropertiesEmitter(writer).emit(authMode.value(), model, superUserRole);
        }

        // Logging: when the model personalizes log.enabled/log.level, emit the real
        // logging.level.root property that drives them. Unpersonalized apps emit nothing and keep
        // the RuntimeHost profile defaults -- these settings used to resolve in
        // resolved-settings.json without affecting anything; this is their real consumer.
        ResolvedSetting<Boolean> logEnabled = settingResolver.resolve(NpdevSettings.LOG_ENABLED, SettingTarget.app());
        ResolvedSetting<String> logLevel = settingResolver.resolve(NpdevSettings.LOG_LEVEL, SettingTarget.app());
        if (logEnabled.isOverridden() || logLevel.isOverridden()) {
            new RuntimeLogPropertiesEmitter(writer).emit(logEnabled.value(), logLevel.value());
        }

        // Provenance: record the resolved settings cascade so it is inspectable in the generated app.
        new SettingsManifestEmitter(writer).emit(settingResolver);

        new SchemaRealizationEmitter().emit(model, outRoot, databasePlan, modelSourcePath,
                migrationPlanDestructiveItemStableStrings, destructiveAcknowledgmentToken);
        // SER-P7.2: operator-authored conversion hooks (definition/migrations/<ordinal>-<slug>/), opt-in
        // -- a no-op when the app declares none. S7 Phase B (B13): also compiles model.conversions[]
        // (the declarative vocabulary) to the same destination -- one execution path, not two.
        // W1.3: the engine, from the plan already in scope two lines above. Before this the
        // emitter asked H2 unconditionally, which was the narrower of the only two engines
        // that existed -- and stops being safe with a third (MySQL has no native UUID).
        new ConversionHookEmitter(databasePlan == null ? null : databasePlan.engine())
                .emit(model, modelSourcePath, outRoot);

        // Path A / P0.3: the escape surface (trusted-source assets, conversions[].javaHook,
        // plugin-mounted in-process controllers, plugin packages) made visible as a generated
        // artifact instead of only discoverable by grep. W0.1: plus handwrittenScreen, the 5th
        // category -- everything under the app's own web/ (--webAssetsRoot), the one escape hatch
        // that previously reported zero unconditionally.
        new ExtensionInventoryEmitter(writer).emit(model, resolvedModelSource, modelSourcePath, outRoot,
                untrustedExtensionGeneratedPaths, webAssetsRoot);

        // S14 (Track B): the spec-node -> emitted-artifact provenance index, emitted before the
        // folder signature so the signature's tree hash covers it too (a non-deterministic index
        // would fail check-deterministic-generation.ps1 exactly like any other non-deterministic
        // artifact).
        // LF first: the index records the SHA-256 of each emitted file, so it must hash the bytes the app will
        // really carry, not the CRLF a template brought from a Windows checkout (and rewritten just below).
        new com.npdev.generator.emitters.GeneratedLineEndingNormalizer().normalize(outRoot);
        new ProvenanceIndexEmitter().emit(model, outRoot);
        // "What a concept becomes" (Front 2): joins the index just written with the semantic graph, for the model map's
        // view; before the folder signature, so the signature covers it too.
        new com.npdev.generator.provenance.ConceptTraceEmitter().emit(model, outRoot);

        // Again, for what the emitters since the first pass wrote (several end a file with System.lineSeparator(),
        // CRLF on Windows). Every text file ends its lines with LF before the signature hashes the bytes: a template carries the
        // line endings of the checkout it was built from, so the same model used to generate CRLF on a Windows
        // checkout and LF on a Linux one, and a copy that went through Git autocrlf then failed the signature.
        new com.npdev.generator.emitters.GeneratedLineEndingNormalizer().normalize(outRoot);

        new GeneratedFolderSignatureEmitter().emit(outRoot);

        // Path A / P0.2: the Stage 0 constitutional guardrail (never previously called from any
        // production path) now runs after every emission -- the model is the durable truth,
        // generated Java must stay thin glue over it, never hardcode adapter/plugin selection.
        new GeneratedProjectionGuard().assertThinProjection(outRoot);

        // B30: last, because plugin mounts, conversion hooks and flow classes each write their class list along the way.
        ExtensionContainmentWarning.forGeneratedApp(outRoot, System.getProperty("os.name"))
                .ifPresent(System.out::println);
    }

    /**
     * BUILD-2: returns {@code model} unchanged when {@code linkedSealedPacks} is empty (every
     * existing caller) -- otherwise a copy with every concept whose qualified name starts with one
     * of the links' {@link LinkedSealedPack#conceptPrefix()} (the SAME alias-prefix convention
     * {@code BuiltinPackComposer} already establishes for {@code identity::User}-style names)
     * removed, so {@link EntityEmitter}/{@link BusinessUiEmitter} (the only two callers of this
     * method) never see that pack's concepts.
     */
    private static CompiledModel excludeLinkedSealedPackConcepts(CompiledModel model, List<LinkedSealedPack> linkedSealedPacks) {
        if (linkedSealedPacks == null || linkedSealedPacks.isEmpty()) {
            return model;
        }
        List<String> prefixes = linkedSealedPacks.stream()
                .filter(link -> link != null)
                .map(LinkedSealedPack::conceptPrefix)
                .toList();
        if (prefixes.isEmpty()) {
            return model;
        }

        java.util.LinkedHashMap<String, com.npdev.dsl.v1.compiled.CompiledConcept> filtered = new java.util.LinkedHashMap<>();
        for (com.npdev.dsl.v1.compiled.CompiledConcept concept : model.getConcepts()) {
            String name = concept.getName();
            boolean linked = name != null && prefixes.stream().anyMatch(name::startsWith);
            if (!linked) {
                filtered.put(name, concept);
            }
        }

        // Same widest constructor BuiltinPackComposer.merge already uses (and the same comment about
        // WHY it must be the widest one -- a narrower overload has silently dropped whole model
        // catalogs in the past, see that class's own note): every OTHER catalog is carried over
        // unchanged, only `concepts` differs.
        return new CompiledModel(
                model.getNamespace(),
                model.getDslVersion(),
                model.getVersion(),
                filtered,
                model.getDomainTypes(),
                model.getCapabilities(),
                model.getBindings(),
                model.getEvents(),
                model.getFlows(),
                model.getQueries(),
                model.getPanels(),
                model.getGuidePages(),
                model.getAggregates(),
                model.getAutoPanels(),
                model.getDocuments(),
                model.getExternalAi(),
                model.getSettings(),
                model.getRoles(),
                model.getPropertyScopes(),
                model.getProperties(),
                model.getContexts(),
                model.getConversions(),
                model.getWebhooks(),
                model.getSequences(),
                model.getSeeds(),
                model.getAppShell(),
                model.getAgentAccess(),
                model.getExperiences(),
                model.getScreens()
        );
    }

    private static GeneratedDatabasePlan legacyInMemoryPlan(
            CompiledModel model,
            Path outRoot,
            Path schemaRealizationDir,
            Path modelSourcePath
    ) {
        Path definitionHint = firstNonNull(modelSourcePath, schemaRealizationDir, outRoot, Path.of("."))
                .toAbsolutePath()
                .normalize();
        List<String> fingerprintInputs = List.of(
                "legacyGeneratorFacade=true",
                "engine=" + DatabaseEngine.IN_MEMORY.externalName(),
                "storageMode=" + DatabaseEngine.IN_MEMORY.storageMode(),
                "namespace=" + (model == null ? "" : model.getNamespace()),
                "modelSourcePath=" + (modelSourcePath == null ? "" : modelSourcePath.toAbsolutePath().normalize())
        );
        return new GeneratedDatabasePlan(
                "legacy-generator-facade",
                DatabaseEngine.IN_MEMORY,
                DatabaseEngine.IN_MEMORY.storageMode(),
                false,
                false, // externallyProvisioned -- InMemory has no server to be external (STOR-14)
                "",
                "",
                "none",
                "",
                "",
                "",
                "",
                0,
                0,
                "",
                "",
                "",
                "",
                "",
                0,
                "",
                "",
                true,
                true,
                new SchemaLifecyclePolicy(
                        SchemaLifecycleStrategy.KEEP_EXISTING_IF_COMPATIBLE,
                        false,
                        "",
                        SchemaLifecyclePolicy.NPDEV_STORE_SCOPE
                ),
                "sha256:" + sha256(String.join("\n", fingerprintInputs)),
                definitionHint,
                fingerprintInputs
        );
    }

    private static Path firstNonNull(Path first, Path second, Path third, Path fallback) {
        if (first != null) {
            return first;
        }
        if (second != null) {
            return second;
        }
        return third == null ? fallback : third;
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException("Unable to compute legacy schema fingerprint", exception);
        }
    }
}
