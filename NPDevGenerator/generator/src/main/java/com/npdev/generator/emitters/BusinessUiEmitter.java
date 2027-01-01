package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.npdev.dsl.v1.compiled.CompiledAppShell;
import com.npdev.dsl.v1.compiled.CompiledAppShellNavItem;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledContext;
import com.npdev.dsl.v1.compiled.CompiledDocument;
import com.npdev.dsl.v1.compiled.CompiledFlow;
import com.npdev.dsl.v1.compiled.CompiledFlowStep;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledLifecycle;
import com.npdev.dsl.v1.compiled.CompiledStateTransition;
import com.npdev.dsl.v1.compiled.CompiledPanel;
import com.npdev.dsl.v1.compiled.CompiledEnumOption;
import com.npdev.dsl.v1.compiled.FieldWidgetDefaults;
import com.npdev.dsl.v1.compiled.CompiledGuidePage;
import com.npdev.dsl.v1.compiled.CompiledGuidePageGadget;
import com.npdev.dsl.v1.compiled.CompiledGuidePageRegion;
import com.npdev.dsl.v1.compiled.CompiledGuidePageRegions;
import com.npdev.dsl.v1.compiled.CompiledGuidePageTheme;
import com.npdev.dsl.v1.compiled.GuidePageDefaults;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledQueryParameter;
import com.npdev.dsl.v1.compiled.PlatformStrings;
import com.npdev.dsl.v1.compiled.CompiledQuery;
import com.npdev.dsl.v1.compiled.CompiledPanel;
import com.npdev.dsl.v1.compiled.CompiledPanelAction;
import com.npdev.dsl.v1.compiled.CompiledPresentationMetadata;
import com.npdev.dsl.v1.compiled.CompiledSchema;
import com.npdev.dsl.v1.compiled.SqlIdentifierSupport;
import com.npdev.dsl.v1.query.PickerFilterGrammar;
import com.npdev.dsl.v1.settings.NpdevSettings;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingTarget;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.templates.TemplateEngine;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class BusinessUiEmitter extends AbstractEmitter {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    public BusinessUiEmitter(TemplateEngine templates, GeneratedSourceWriter writer) {
        super(templates, writer);
    }

    public void emit(CompiledModel model) {
        emit(model, NpdevSettings.SECURITY_SUPER_USER_ROLE.defaultValue());
    }

    public void emit(CompiledModel model, String superUserRole) {
        emit(model, superUserRole, new SettingResolver(com.npdev.dsl.v1.settings.SettingStore.empty()));
    }

    /**
     * @param settingResolver resolves {@code field.widget} cascade overrides
     *     (selector {@code field:<Concept>.<field>} -> {@code concept:<Concept>} -> {@code app})
     *     ahead of a field's direct model.json {@code ui.widget} attribute. An empty resolver
     *     (every call resolves to the platform default, the empty string) reproduces the prior
     *     behavior exactly, so existing callers/samples are unaffected unless they actually
     *     declare an override.
     */
    public void emit(CompiledModel model, String superUserRole, SettingResolver settingResolver) {
        emit(model, superUserRole, settingResolver, Map.of());
    }

    /**
     * PACK-10 step 4: same as the three-argument {@link #emit(CompiledModel, String,
     * SettingResolver)}, plus {@code extensionFieldOrigins} -- per-concept, per-field extension
     * provenance (as returned by {@code PackExtensionComposer.ExtensionComposition
     * .extensionFieldOrigins()}), threaded into the generated UI manifest so the business UI can
     * visually attribute an extension-added field to the pack that added it (e.g. a small
     * "+clinicext" badge). An empty map (every existing caller's implicit default) reproduces prior
     * behavior exactly -- no field carries an {@code extensionSource}.
     *
     * @param extensionFieldOrigins pack-qualified concept name -> (field name -> extension pack
     *                              alias); {@code null} is treated as empty.
     */
    public void emit(
            CompiledModel model,
            String superUserRole,
            SettingResolver settingResolver,
            Map<String, Map<String, String>> extensionFieldOrigins
    ) {
        SettingResolver resolver = settingResolver == null
                ? new SettingResolver(com.npdev.dsl.v1.settings.SettingStore.empty())
                : settingResolver;
        Map<String, Map<String, String>> fieldOrigins = extensionFieldOrigins == null ? Map.of() : extensionFieldOrigins;
        List<CompiledConcept> persistedConcepts = persistedConcepts(model);
        Map<String, CompiledConcept> conceptsByName = conceptsByName(persistedConcepts);
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("controllerPackage", "com.npdev.generated.controllers");
        ctx.put("servicePackage", "com.npdev.generated.services");
        ctx.put("entityPackage", "com.npdev.generated.entities");
        ctx.put("concepts", conceptTemplateModels(persistedConcepts, conceptsByName, resolver, model.getContexts()));
        ctx.put("superUserRole", superUserRole == null || superUserRole.isBlank() ? "ADMIN" : superUserRole.trim());
        ctx.put("panelRoutes", panelRouteNodes(model));

        writer.writeRelative(
                "src/main/java/com/npdev/generated/controllers/GeneratedConceptCrudController.java",
                templates.render("business-concept-crud-controller.mustache", ctx)
        );
        writer.writeRelative(
                "src/main/java/com/npdev/generated/controllers/GeneratedBusinessUiRouteController.java",
                templates.render("business-ui-route-controller.mustache", ctx)
        );
        writer.writeRelative(
                "src/main/java/com/npdev/generated/controllers/GeneratedMeController.java",
                templates.render("business-ui-me-controller.mustache", ctx)
        );
        // Phase 7: read-only admin surfaces for the pack catalog ("store") and the per-concept
        // truth-level view ("box view"), both gated to superUserRole.
        writer.writeRelative(
                "src/main/java/com/npdev/generated/controllers/GeneratedPackCatalogController.java",
                templates.render("business-ui-pack-catalog-controller.mustache", ctx)
        );
        writer.writeRelative(
                "src/main/java/com/npdev/generated/controllers/GeneratedBoxViewController.java",
                templates.render("business-ui-box-view-controller.mustache", ctx)
        );
        // Move 10 B1 (LC-B1): executes a named declared query (plain or groupBy/aggregate) at
        // REST, alongside the generic /api/concepts/{conceptName} surface above.
        writer.writeRelative(
                "src/main/java/com/npdev/generated/controllers/GeneratedQueryController.java",
                templates.render("business-ui-query-controller.mustache", ctx)
        );
        // Path A P6.1: the shell (index/app/style + shell.js/shell.css) carries zero model data,
        // so this context is identical for every app built against the same platform version --
        // deterministic generation (check-deterministic-generation.ps1) is unaffected. It exists
        // only to stamp a version identity into an otherwise-anonymous copy; see
        // NpdevUiShellVersion and docs/UI_CONTRACT.md's "Shell versioning" section.
        Map<String, Object> shellCtx = Map.of(
                "shellVersion", NpdevUiShellVersion.SHELL_VERSION,
                "uiContractCompatMin", NpdevUiShellVersion.UI_CONTRACT_COMPAT_MIN,
                "uiContractCompatMax", NpdevUiShellVersion.UI_CONTRACT_COMPAT_MAX
        );
        writer.writeRelative(
                "src/main/resources/static/npdev-business-ui/index.html",
                templates.render("business-ui-index.mustache", shellCtx)
        );
        writer.writeRelative(
                "src/main/resources/static/npdev-business-ui/app.js",
                templates.render("business-ui-app.mustache", shellCtx)
        );
        writer.writeRelative(
                "src/main/resources/static/npdev-business-ui/style.css",
                templates.render("business-ui-style.mustache", shellCtx)
        );
        // UI-0: plain (non-Mustache) view assets, copied verbatim; see BUSINESS_UI_VIEW_ASSETS.
        for (String asset : BUSINESS_UI_VIEW_ASSETS) {
            writer.writeRelative(
                    "src/main/resources/static/npdev-business-ui/views/" + asset,
                    // mobile.js has one source, shared with the experience client (/x/)
                    templates.raw((MOBILE_ASSET.equals(asset) ? "experience/" : "static-assets/business-ui/views/") + asset)
            );
        }
        // PROC-3: the "My tasks" page assets are static and model-free (identical for every app); only
        // the manifest's collaboration.humanTasks flag below depends on the model.
        for (String asset : COLLAB_ASSETS) {
            writer.writeRelative(
                    "src/main/resources/static/npdev-business-ui/collab/" + asset,
                    templates.raw("static-assets/collab/" + asset)
            );
        }
        // PROC-7: model-free operator pages (served at /npdev-business-ui/ops/...), verbatim copies.
        for (String asset : BUSINESS_UI_OPS_ASSETS) {
            writer.writeRelative(
                    "src/main/resources/static/npdev-business-ui/ops/" + asset,
                    templates.raw("static-assets/ops/" + asset)
            );
        }
        writer.writeRelative(
                "src/main/resources/static/npdev-business-ui/generated-ui-manifest.json",
                manifestJson(model, persistedConcepts, superUserRole, resolver, fieldOrigins)
        );
        writer.writeRelative(
                "src/main/resources/static/npdev-business-ui/shell-manifest.json",
                shellManifestJson()
        );
        // MOB-1: installable PWA -- manifest, icons and the app-shell service worker, all at the web root
        // so the worker's scope covers every page. Name/colours come from the model's default GuidePage.
        writer.writeRelative(PwaAssets.MANIFEST_PATH, PwaAssets.manifestJson(model));
        writer.writeRelativeBytes(PwaAssets.ICON_192_PATH, PwaAssets.iconPng(192, PwaAssets.accent(model)));
        writer.writeRelativeBytes(PwaAssets.ICON_512_PATH, PwaAssets.iconPng(512, PwaAssets.accent(model)));
        Map<String, Object> swCtx = new LinkedHashMap<>(shellCtx);
        swCtx.put("shellAssetsJson", shellAssetsJson());
        writer.writeRelative("src/main/resources/static/npdev-sw.js", templates.render("npdev-sw.js.mustache", swCtx));

        // The shared frame (top bar + left nav) is now the platform default for EVERY generated
        // app, not just ones that compose the workspace pack -- since Phase 4, the generic
        // business UI itself delegates its own chrome to this same script (NPDevShell.mount in
        // business-ui-index.mustache), so shell.js/shell.css must exist unconditionally. An app
        // without workspace::Menu simply renders an empty System section (its
        // the manifest has no shellData.workspaceMenu, so shell.js never requests
        // GET /api/workspace_menus -- a 404 there would be a red console error -- and uses an empty
        // list); its System section is the ONLY thing gated on that concept's presence.
        writer.writeRelative("src/main/resources/static/shell.css", templates.render("shell.css.mustache", shellCtx));
        writer.writeRelative("src/main/resources/static/shell.js", templates.render("shell.js.mustache", shellCtx));
        // AI-7: the "review proposed changes" dialog a workbench action with review: true opens.
        // Static (no model data), loaded by every workbench page.
        writer.writeRelative("src/main/resources/static/npdev-review.js",
                templates.render("npdev-review.js.mustache", java.util.Map.of()));
        // F6-5: the browser twin of the server expression engine (npdev-expr.js.mustache). Static, loaded by
        // the aggregate workbench page before its own script.
        // FORM P3-T2: the function table is generated from the same functions-stdlib.json the Java side reads.
        writer.writeRelative("src/main/resources/static/npdev-expr.js",
                templates.render("npdev-expr.js.mustache", java.util.Map.of())
                        .replace("/*@stdlib-table*/[]/*@end*/", com.npdev.dsl.v1.expr.StdlibRegistry.functionsJson())
                        // S-3: the app's own zone (admin.timeZone) is what today() and isToday() read in the browser.
                        .replace("/*@time-zone*/\"UTC\"/*@end*/", UiStrings.json(appTimeZone(model))));
        // INT-9: zero-dependency .xlsx writer/reader for the grid's Export Excel / Import dialog.
        // Static (no model data); loaded by the business UI index before app.js.
        // REG-349: the platform text catalogue lookup every page loads before its own script.
        writer.writeRelative("src/main/resources/static/npdev-i18n.js",
                templates.render("npdev-i18n.js.mustache", java.util.Map.of()));
        writer.writeRelative("src/main/resources/static/npdev-xlsx.js",
                templates.render("npdev-xlsx.js.mustache", java.util.Map.of()));
        if (conceptsByName.containsKey(MENU_CONCEPT_NAME)) {
            writer.writeRelative("src/main/resources/npdev-seed/workspace-menu-seed.json",
                    menuSeedJson(persistedConcepts, model));
        }

        emitWorkbenchPages(model);
    }

    /**
     * Emit a self-contained Aggregate Workbench page (ADR-0005) per aggregate-bound AutoPanel
     * (a panel synthesized with {@code metadata.dataVia == "aggregate"}). The page fetches its
     * workbench descriptor + tree from {@code loadWorkbench} and commits via the aggregate POST.
     * Served as a static asset at {@code /npdev-workbench/<PanelName>.html}.
     */
    private void emitWorkbenchPages(CompiledModel model) {
        for (CompiledPanel panel : model.getPanels()) {
            Map<String, Object> metadata = panel.metadata();
            if (metadata == null || !"aggregate".equals(metadata.get("dataVia"))) {
                continue;
            }
            String aggregateName = "";
            Object workbench = metadata.get("workbench");
            if (workbench instanceof Map<?, ?> workbenchMap && workbenchMap.get("aggregate") != null) {
                aggregateName = String.valueOf(workbenchMap.get("aggregate"));
            }
            String selectionPanel = metadata.get("selectionPanel") == null ? "" : String.valueOf(metadata.get("selectionPanel"));
            String filtersJson = "[]";
            try {
                Object filters = metadata.get("filters");
                filtersJson = OBJECT_MAPPER.writeValueAsString(filters == null ? List.of() : filters);
            } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                // fall back to empty filter list
            }
            String stringsJson;
            try {
                stringsJson = OBJECT_MAPPER.writeValueAsString(UiStrings.appStrings(model));
            } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                stringsJson = "{}";
            }
            Map<String, Object> ctx = new LinkedHashMap<>();
            ctx.put("panelName", panel.name());
            ctx.put("aggregateName", aggregateName);
            ctx.put("title", panel.title() == null || panel.title().isBlank() ? panel.name() : panel.title());
            ctx.put("selectionPanel", selectionPanel);
            ctx.put("filtersJson", filtersJson);
            // Move 6 Move A: the app's full resolved string catalogue (platform English defaults
            // merged with any backOffice.strings overrides) -- see CompiledSettings/PlatformStrings.
            ctx.put("stringsJson", stringsJson);
            // REG-349: the whole catalogue (every language), so the page follows the visitor's language.
            ctx.put("i18nJson", UiStrings.catalogueJson(model));
            writer.writeRelative(
                    "src/main/resources/static/npdev-workbench/" + panel.name() + ".html",
                    templates.render("workbench-page.html.mustache", ctx));
        }
    }

    private static final String MENU_CONCEPT_NAME = "workspace::Menu";
    private static final String SHELL_COMPANY_NAME_QUERY = "ShellCompanyName";

    /**
     * MOB-1: every static file the business UI page loads, as a JSON array for the service worker to
     * precache at install (a first load races the worker's activation, so relying on runtime caching
     * alone left the view scripts out and an offline reload failed). Model-free, so deterministic.
     */
    private static String shellAssetsJson() {
        List<String> paths = new ArrayList<>(List.of(
                "/npdev-business-ui/index.html",
                "/npdev-business-ui/app.js",
                "/npdev-business-ui/style.css",
                "/npdev-business-ui/generated-ui-manifest.json",
                "/npdev-business-ui/shell-manifest.json",
                "/npdev-business-ui/privacy.js",
                "/npdev-business-ui/views/views.css",
                "/shell.js",
                "/shell.css",
                "/theme.css",
                "/npdev-theme.js",
                "/npdev-display.js",
                "/npdev-a11y.css",
                "/themes/index.json",
                "/npdev-i18n.js",
                "/npdev-xlsx.js",
                "/npdev-manifest.json",
                "/npdev-icon-192.png",
                "/npdev-icon-512.png"));
        for (String asset : BUSINESS_UI_VIEW_ASSETS) {
            paths.add("/npdev-business-ui/views/" + asset);
        }
        for (String asset : COLLAB_ASSETS) {
            paths.add("/npdev-business-ui/collab/" + asset);
        }
        return paths.stream().distinct().map(path -> "\"" + path + "\"")
                .collect(java.util.stream.Collectors.joining(",\n  ", "[\n  ", "\n]"));
    }

    /**
     * Plain JS/CSS assets under static-assets/business-ui/views/, emitted verbatim to
     * static/npdev-business-ui/views/. Order is documentation only; the load order is the
     * script tags in business-ui-index.mustache (registry.js first). Each new view appends its
     * file here AND adds the matching tag there.
     */
    static final List<String> COLLAB_ASSETS = List.of("tasks.html", "tasks.js", "collab.css", "bell.js");

    /** PROC-7: the Executions operator page: the shell's Administration group links it for SUPERUSER, its Analytics tab for ADMIN. */
    static final List<String> BUSINESS_UI_OPS_ASSETS = List.of(
            "executions.html",
            "executions.js",
            // FLOW-1: the Analytics tab of the same page
            "executions-analytics.js"
    );

    private static final String MOBILE_ASSET = "mobile.js";

    static final List<String> BUSINESS_UI_VIEW_ASSETS = List.of(
            "registry.js",
            MOBILE_ASSET,
            "history.js",
            "comments.js",
            "board.js",
            "search.js",
            "calendar.js",
            "locale.js",
            "admin-panels.js",
            "bulk-actions.js",
            "cell-edit.js",
            "form-inputs.js",
            "csv-io.js",
            "data-imports.js",
            "declared-panels.js",
            "home.js",
            "views.css"
    );

    /**
     * {@code workspace::Menu} starts with zero seeded rows from the generator side -- deliberately.
     * An earlier version of this method auto-derived one BUSINESS row per persisted concept and
     * declared Panel, on the theory that a generic-UI-only app should get a free menu. That was
     * wrong: {@code renderNav()} in business-ui-app.mustache already lists every non-admin concept
     * (the "business" section) and every declared Panel (the "Panels" section) unconditionally,
     * regardless of what's in workspace::Menu -- so auto-seeding the same targets there just
     * duplicated both sections under a redundant "Menu" header (confirmed live: every concept and
     * panel appeared twice in the sidebar). workspace::Menu's real job, per its own original
     * design comment in business-ui-app.mustache, is strictly an *overlay* for things NOT already
     * covered natively -- primarily hand-authored companion pages (kind: PAGE), which
     * Build-NpdevApp.ps1 writes into a SEPARATE seed file from definition/pages.json (never merged
     * into this one -- this file lives under npdev-generated/, which is hash-verified at startup
     * by StrictExecutionValidator and cannot be edited post-generation without tripping it). This
     * file still gets written (empty) so WorkspaceMenuSeeder's {@code @ConditionalOnResource} gate
     * still fires whenever the workspace pack is composed, even for an app with no pages.json.
     */
    private static String menuSeedJson(List<CompiledConcept> persistedConcepts, CompiledModel model) {
        return "[]" + System.lineSeparator();
    }

    private static List<CompiledConcept> persistedConcepts(CompiledModel model) {
        if (model == null) {
            return List.of();
        }
        List<CompiledConcept> out = new ArrayList<>();
        for (CompiledConcept concept : model.getConcepts()) {
            if (concept == null || concept.getName() == null || concept.getName().isBlank()) {
                continue;
            }
            if (concept.getTableName() == null || concept.getTableName().isBlank()) {
                continue;
            }
            if (concept.isSystem()) {
                // FORM P0: a platform-owned concept (the identity pack's Credential, reset tokens, MFA secrets,
                // sessions) gets no REST route, menu entry, manifest entry or UI surface.
                continue;
            }
            idField(concept);
            out.add(concept);
        }
        out.sort(Comparator.comparing(CompiledConcept::getName, String.CASE_INSENSITIVE_ORDER));
        return List.copyOf(out);
    }

    private static Map<String, CompiledConcept> conceptsByName(List<CompiledConcept> concepts) {
        Map<String, CompiledConcept> out = new LinkedHashMap<>();
        for (CompiledConcept concept : concepts) {
            out.put(concept.getName(), concept);
        }
        return out;
    }

    /**
     * A soft-delete concept the kernel controls is the only kind with a Trash: listing deleted rows and restoring them
     * are judged by the gateway, so a concept without it gets neither (the same switch {@code ServiceEmitter} reads).
     */
    private static boolean hasTrash(CompiledConcept concept, SettingResolver settingResolver) {
        if (!concept.isSoftDelete()) {
            return false;
        }
        return settingResolver == null
                || settingResolver.value(NpdevSettings.CRUD_KERNEL_CONTROLLED,
                        SettingTarget.forConcept(concept.getModule(), concept.getName()));
    }

    private static List<Map<String, Object>> conceptTemplateModels(
            List<CompiledConcept> concepts,
            Map<String, CompiledConcept> conceptsByName,
            SettingResolver settingResolver,
            List<CompiledContext> contexts
    ) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (CompiledConcept concept : concepts) {
            CompiledField idField = idField(concept);
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("conceptName", javaString(concept.getName()));
            view.put("displayName", javaString(displayName(concept)));
            view.put("tableName", javaString(concept.getTableName()));
            // PK-2: the generic CRUD controller's REST binding key (business-concept-crud-controller
            // .mustache's bindings.put(...)) must stay decoupled from the physical table name, same
            // as every other route -- found live, via the M1-style real generate/build/boot proof:
            // without this, regenerating an app whose pack gained a physical-qualifier rename (this
            // card's whole point) silently 404s every existing client of
            // /api/concepts/{tableName}. "tableName" above is left alone -- ConceptMetadata's own
            // record of the real physical name, read by other metadata surfaces, not a route.
            view.put("route", javaString(SqlIdentifierSupport.restCollectionName(concept, contexts)));
            view.put("idField", javaString(idField.getName()));
            view.put("endpointBase", javaString(endpointBase(concept, contexts)));
            view.put("className", concept.getClassName());
            view.put("serviceVariable", uncap(concept.getClassName()) + "Service");
            // R5.8: threaded into ConceptMetadata so the generic controller's list() endpoint knows
            // whether an asOf query param applies to this concept -- see business-concept-crud-
            // controller.mustache's register_{{serviceVariable}} and list() for the consumer.
            view.put("temporal", concept.isTemporal());
            // Always present (true or false) so {{#trash}} never falls back to an outer context.
            view.put("trash", hasTrash(concept, settingResolver));
            view.put("fields", fieldTemplateModels(concept, conceptsByName, settingResolver, contexts));
            out.add(view);
        }
        return out;
    }

    /**
     * REG-360 (f): a field the platform keeps is never an input. A {@code derivedExpression} field is
     * recomputed on every write and the target of a concept {@code rollups[]} entry is maintained from the
     * child rows, so a generated create/edit form (and a CSV import or a bulk edit, which use the same
     * filter) must not offer it -- a value typed there is either overwritten or silently ignored. The id
     * has always been read-only for the same reason. List and detail views are not affected: they show it.
     */
    private static boolean isReadOnlyInForms(CompiledConcept concept, CompiledField field) {
        if (field.isId()) {
            return true;
        }
        CompiledSchema schema = field.getSchema();
        if (schema != null && schema.getDerivedExpression() != null && !schema.getDerivedExpression().isBlank()) {
            return true;
        }
        return concept.getRollups().stream().anyMatch(rollup -> field.getName().equals(rollup.field()));
    }

    private static List<Map<String, Object>> fieldTemplateModels(
            CompiledConcept concept,
            Map<String, CompiledConcept> conceptsByName,
            SettingResolver settingResolver,
            List<CompiledContext> contexts
    ) {
        List<Map<String, Object>> out = new ArrayList<>();
        // #18: forms and detail views follow the author's declaration order, not the sorted list.
        for (CompiledField field : concept.getFieldsInDeclaredOrder()) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("name", javaString(field.getName()));
            view.put("label", javaString(fieldLabel(field)));
            view.put("columnName", javaString(toSnake(field.getName())));
            view.put("type", javaString(manifestType(field)));
            view.put("required", field.isRequired());
            view.put("id", field.isId());
            view.put("readOnly", isReadOnlyInForms(concept, field));
            view.put("sortable", isSortable(field));
            view.put("filterable", isFilterable(field));
            view.put("widget", javaString(widget(field, conceptsByName, concept, settingResolver, contexts)));
            view.put("hasEnumValues", field.getEnumValues() != null && !field.getEnumValues().isEmpty());
            view.put("enumValues", enumValuesJava(field));
            view.put("defaultEnumValue", javaString(defaultEnumValue(field)));
            out.add(view);
        }
        return out;
    }

    private static String manifestJson(
            CompiledModel model,
            List<CompiledConcept> concepts,
            String superUserRole,
            SettingResolver settingResolver,
            Map<String, Map<String, String>> extensionFieldOrigins
    ) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schemaVersion", "npdev-generated-ui-manifest.v1");
        root.put("appName", model == null || model.getNamespace() == null ? "NPDev Generated App" : model.getNamespace());
        root.put("superUserRole", superUserRole == null ? "" : superUserRole.trim());
        // Previously hardcoded to apiKey regardless of the app's real npdev.auth.mode setting --
        // for a jwt-mode app (e.g. WmsOffice), this manifest lied about how to authenticate, so
        // the generic business UI's own fetch() calls always sent the wrong header and never
        // actually worked once an app switched to real login. settingResolver already carries the
        // real app-level setting (same AUTH_MODE key NPDevRuntimeHost's own auth wiring reads).
        String authMode = settingResolver.value(NpdevSettings.AUTH_MODE, SettingTarget.app());
        boolean jwtMode = "jwt".equalsIgnoreCase(authMode);
        Map<String, Object> auth = new LinkedHashMap<>();
        auth.put("mode", jwtMode ? "jwt" : "apiKey");
        auth.put("headerName", jwtMode ? "Authorization" : "X-Api-Key");
        auth.put("scheme", jwtMode ? "Bearer" : "");
        if (!jwtMode) {
            auth.put("devKeyHint", "api-dev");
        }
        String loginPath = settingResolver.value(NpdevSettings.AUTH_LOGIN_PATH, SettingTarget.app());
        if (loginPath == null || loginPath.isBlank()) {
            // SEC-11 (Session 3b): the platform emits its own jwt-mode login screen (LoginPageEmitter
            // writes static/login.html), so an app that did not hand-author a login page gets the
            // shell's unauthenticated redirect pointed at it instead of silently disabled.
            loginPath = jwtMode ? "/login.html" : "";
        }
        auth.put("loginPath", loginPath.trim());
        root.put("auth", auth);
        // The shell carries no model data (see shellCtx), so its own chrome strings travel here:
        // PlatformStrings defaults (English) with the model's backOffice.strings merged on top.
        if (model != null && model.getSettings() != null) {
            root.put("strings", UiStrings.appStrings(model));
        }
        // UI-8: the languages the model declares labels for (drives the top-bar language switch) and the
        // shell chrome catalogue per language. `strings` above stays for old shells / "Auto".
        root.put("locales", declaredLocales(model));
        root.put("stringsByLocale", stringsByLocale(model));
        root.put("defaultLanguage", UiStrings.appLanguage(model));

        GuidePageDefaults.Result guidePages = GuidePageDefaults.withBuiltins(model == null ? List.of() : model.getGuidePages());
        Set<String> knownGuidePageNames = new LinkedHashSet<>();
        for (CompiledGuidePage page : guidePages.guidePages()) {
            knownGuidePageNames.add(page.name());
        }
        Map<String, CompiledQuery> queriesByName = new LinkedHashMap<>();
        if (model != null && model.getQueries() != null) {
            for (CompiledQuery query : model.getQueries()) {
                queriesByName.put(query.name(), query);
            }
        }
        root.put("guidePages", guidePageNodes(guidePages.guidePages(), queriesByName));
        root.put("defaultGuidePage", guidePages.defaultGuidePage());
        // Path A W1.1 (NPDEV_ROADMAP_2026-09-12.md Wave 1): appShell was compiled/resolved/threaded
        // through the model but never consumed by the generator (grep for it anywhere under
        // NPDevGenerator/NPDevRuntimeHost/NPDevKernel used to return nothing). Deliberately NOT
        // routed through workspace::Menu/workspace-menu-seed.json -- BusinessUiEmitter.menuSeedJson's
        // own doc comment explains that auto-deriving Menu rows from concepts/Panels was tried once
        // and reverted, because business-ui-app.mustache's deriveNativeGroups() already lists every
        // concept/Panel natively; feeding the SAME targets through workspace::Menu as well would
        // reintroduce that exact double-listing. appShell instead rides the manifest this method
        // already emits, and deriveNativeGroups()/renderSidebar() (business-ui-app.mustache,
        // shell.js.mustache) curate the SAME native nav with it when present, falling back to
        // today's flat auto-derivation for anything appShell doesn't mention.
        root.put("appShell", appShellNode(model));
        root.put("theme", appThemeNode(settingResolver));
        // PROC-3: absent unless the model declares a human task, so manifests of apps without one stay
        // byte-identical. The shell shows "Work > My tasks" only when this flag is present.
        // PROC-4: same map gains notifications:true when a binding's capability is "notify", or a concept takes
        // comments (an @mention is stored for the bell whether or not anything binds "notify") -- the shell then
        // loads collab/bell.js (topbar bell with the unread count).
        boolean humanTasks = declaresHumanTask(model);
        boolean notifications = bindsNotifyCapability(model) || declaresComments(model);
        if (humanTasks || notifications) {
            Map<String, Object> collaboration = new LinkedHashMap<>();
            if (humanTasks) {
                collaboration.put("humanTasks", true);
            }
            if (notifications) {
                collaboration.put("notifications", true);
                if (WebPushAssetsEmitter.enabled(settingResolver)) {
                    collaboration.put("webPush", true);
                }
            }
            root.put("collaboration", collaboration);
        }

        // Optional shell data sources: emitted ONLY for the ones the model declares, so manifests of apps
        // without them stay byte-identical. shell.js requests GET /api/workspace_menus and
        // GET /api/queries/ShellCompanyName only when the matching flag is present (an undeclared
        // endpoint would 404 and log a console error on every page load).
        boolean workspaceMenu = concepts.stream().anyMatch(c -> MENU_CONCEPT_NAME.equals(c.getName()));
        boolean companyNameQuery = queriesByName.containsKey(SHELL_COMPANY_NAME_QUERY);
        if (workspaceMenu || companyNameQuery) {
            Map<String, Object> shellData = new LinkedHashMap<>();
            if (workspaceMenu) {
                shellData.put("workspaceMenu", true);
            }
            if (companyNameQuery) {
                shellData.put("companyNameQuery", true);
            }
            root.put("shellData", shellData);
        }

        // REG-12 Slice 3: index declared `document`s by their bound concept so each concept node
        // below can carry its own (usually 0 or 1) documents -- the toolbar's "Download PDF"
        // affordance is per-document, sitting next to "Export CSV"/"Print".
        Map<String, List<Map<String, Object>>> documentsByConcept = new LinkedHashMap<>();
        if (model != null) {
            for (CompiledDocument document : model.getDocuments()) {
                Map<String, Object> documentNode = new LinkedHashMap<>();
                documentNode.put("name", document.name());
                documentNode.put("title", document.title() == null || document.title().isBlank()
                        ? document.name() : document.title());
                if (document.listReport()) {
                    // REP-1: tells the grid toolbar this document also has a CSV form.
                    documentNode.put("kind", document.kind());
                }
                documentsByConcept.computeIfAbsent(document.concept(), key -> new ArrayList<>()).add(documentNode);
            }
        }

        // An autoPanel's declared selection.columns is the grid's column list, in the declared order
        // (2026-10-07: it compiled but the manifest always listed every field, alphabetically).
        Map<String, List<String>> declaredColumnsByConcept = new LinkedHashMap<>();
        if (model != null) {
            for (com.npdev.dsl.v1.compiled.CompiledAutoPanel autoPanel : model.getAutoPanels()) {
                if (autoPanel.selection() != null && autoPanel.selection().columns() != null
                        && !autoPanel.selection().columns().isEmpty() && autoPanel.concept() != null) {
                    declaredColumnsByConcept.putIfAbsent(autoPanel.concept(), autoPanel.selection().columns());
                }
            }
        }

        List<CompiledContext> contexts = model == null ? List.of() : model.getContexts();
        Set<String> aggregateParts = aggregatePartConcepts(model);
        List<Map<String, Object>> conceptNodes = new ArrayList<>();
        for (CompiledConcept concept : concepts) {
            CompiledField idField = idField(concept);
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("conceptName", concept.getName());
            node.put("displayName", displayName(concept));
            if (concept.getOrigin() != null && concept.getOrigin().packId() != null && !concept.getOrigin().packId().isBlank()) {
                // T6 (UI review 2026-12-08): the pack the concept came from, so the sidebar can group a large app by pack.
                node.put("origin", concept.getOrigin().packId());
            }
            // REG-353: the concept's name per language (a pack's catalogue translation or the author's own label map), so the
            // screen title, menu and sentences that name it follow the visitor's language like the field labels do.
            if (concept.getUi() != null && concept.getUi().getLabelLocales() != null && !concept.getUi().getLabelLocales().isEmpty()) {
                node.put("displayNameLocales", new LinkedHashMap<>(concept.getUi().getLabelLocales()));
            }
            if (!hasDeclaredLabel(concept)) {
                // "Create ride", not "Create Rides": the singular of the derived label. Absent when the author wrote
                // ui.label, which the UI then uses exactly as written.
                node.put("singularName", displayBaseName(concept.getName()));
            }
            if (concept.getAccess() != null && concept.getAccess().getRead() != null
                    && !concept.getAccess().getRead().isBlank()) {
                // An access.read rule shows each caller only their own rows; the UI uses this to explain an empty list.
                node.put("rowScoped", true);
            }
            if (concept.getAccess() != null && concept.getAccess().getDelete() != null
                    && !concept.getAccess().getDelete().isBlank()) {
                // REG-366: an access.delete rule is judged on the stored row, which the browser does not know; the UI asks
                // GET /api/concepts/_can for the rows it shows and does not offer a Delete the server would refuse.
                node.put("deleteRuled", true);
            }
            if (concept.getAccess() != null && concept.getAccess().getWrite() != null
                    && !concept.getAccess().getWrite().isBlank()) {
                // The same question for Edit and the cell pencils: the write rule is judged on the stored row.
                node.put("updateRuled", true);
            }
            node.put("admin", isAdminConcept(concept));
            if (isAnonymisable(concept, model.getConcepts())) {
                // LGPD/GDPR: the record view offers "Anonymise personal data" here (to an administrator).
                // Key present only when true, so other manifests stay byte-identical.
                node.put("anonymisable", true);
            }
            // PK-2: route stays LOGICAL (alias-preserving), deliberately decoupled from the physical
            // SQL table name below -- a pack version bump must never silently rename a client's
            // already-bookmarked REST URL.
            node.put("route", "/" + SqlIdentifierSupport.restCollectionName(concept, contexts));
            node.put("tableName", SqlIdentifierSupport.tableName(concept));
            node.put("idField", idField.getName());
            if (concept.getCollaboration() != null) {
                // PROC-5/PROC-6: key present only when declared, so existing manifests stay byte-identical.
                Map<String, Object> collaboration = new LinkedHashMap<>();
                collaboration.put("comments", concept.getCollaboration().comments());
                collaboration.put("attachments", concept.getCollaboration().attachments());
                node.put("collaboration", collaboration);
            }
            node.put("endpointBase", endpointBase(concept, contexts));
            if (hasTrash(concept, settingResolver)) {
                // Undo after delete and the Trash view; present only when true, so other manifests stay byte-identical.
                node.put("softDelete", true);
            }
            node.put("formColumns", formColumns(concept));
            node.put("displayMode", displayMode(concept));
            node.put("formPresentation", formPresentation(concept));
            if (concept.getUi() != null && Boolean.TRUE.equals(concept.getUi().getOfflineWrite())) {
                // MOB-2: key present only when declared, so existing manifests stay byte-identical.
                node.put("offlineWrite", true);
            }
            if (concept.getUi() != null && Boolean.FALSE.equals(concept.getUi().getSelectionTools())) {
                // The tools are on by default: the key is present only when a concept opts OUT, so existing
                // manifests stay byte-identical.
                node.put("selectionTools", false);
            }
            node.put("frameMode", resolveFrameMode(concept, settingResolver));
            node.put("guidePage", resolveGuidePage(concept, settingResolver, knownGuidePageNames, guidePages.defaultGuidePage()));
            node.put("fields", manifestFields(concept, conceptsByName(concepts), settingResolver, contexts,
                    extensionFieldOrigins.getOrDefault(concept.getName(), Map.of()),
                    aggregateParts.contains(concept.getName())));
            node.put("list", manifestList(concept, idField, declaredColumnsByConcept.get(concept.getName())));
            List<Map<String, Object>> readyLists = model == null || model.getQueries() == null ? List.of()
                    : ReadyLists.of(concept, conceptsByName(concepts), model.getQueries(), Set.of(SHELL_COMPANY_NAME_QUERY));
            if (!readyLists.isEmpty()) {
                // The concept's plain queries, offered beside the search box; absent otherwise, byte-identical.
                node.put("readyLists", readyLists);
            }
            node.put("documents", documentsByConcept.getOrDefault(concept.getName(), List.of()));
            // UI-0: list views the concept offers. Always starts with "table"; board/calendar views
            // (UI-3/UI-6) append their name when the concept qualifies.
            List<String> views = new ArrayList<>();
            views.add("table");
            // UI-3: board (kanban) for lifecycle / enum-defaultGroup concepts. No new DSL.
            Map<String, Object> board = BoardManifestBuilder.build(concept);
            if (board != null) {
                node.put("board", board);
                views.add("board");
            }
            // UI-6: calendar (month) view for any concept with a visible date/datetime field.
            if (concept.getFieldsInDeclaredOrder().stream().anyMatch(f -> isShowInUi(f)
                    && ("date".equals(manifestType(f)) || "datetime".equals(manifestType(f))))) {
                views.add("calendar");
            }
            node.put("views", views);
            Map<String, Object> actions = new LinkedHashMap<>();
            actions.put("list", true);
            actions.put("create", true);
            actions.put("display", true);
            actions.put("update", true);
            actions.put("delete", true);
            node.put("actions", actions);
            conceptNodes.add(node);
        }
        root.put("concepts", conceptNodes);
        root.put("panels", panelNodes(model, knownGuidePageNames));
        try {
            return OBJECT_MAPPER.writeValueAsString(root) + System.lineSeparator();
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to serialize generated business UI manifest", exception);
        }
    }

    /**
     * Path A W1.1: {@code null} when the model declares no {@code appShell} block (matching
     * {@link CompiledModel#getAppShell()}'s own nullability), so the client can test
     * {@code manifest.appShell} truthy the same way it already tests {@code manifest.panels}
     * emptiness. {@code target}/{@code group} are passed through verbatim -- resolving a target to
     * a concept or a declared Panel is left to the SAME client-side lookup
     * {@code resolveHashTarget}/{@code resolveNavTarget} already do for a hash-based deep link,
     * rather than precomputing a "kind" here, so there is one resolution rule instead of two.
     * {@code SemanticValidator}/{@code PanelValidation#validateAppShell} already refuses a model
     * whose {@code defaultRoute}/{@code navigation[].target} does not resolve, so this method does
     * not need to re-check that.
     */
    private static Map<String, Object> appShellNode(CompiledModel model) {
        CompiledAppShell appShell = model == null ? null : model.getAppShell();
        if (appShell == null) {
            return null;
        }
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("defaultRoute", appShell.getDefaultRoute());
        List<Map<String, Object>> navigation = new ArrayList<>();
        for (CompiledAppShellNavItem item : appShell.getNavigation()) {
            Map<String, Object> itemNode = new LinkedHashMap<>();
            itemNode.put("label", item.getLabel());
            itemNode.put("target", item.getTarget());
            itemNode.put("group", item.getGroup());
            navigation.add(itemNode);
        }
        node.put("navigation", navigation);
        return node;
    }

    /**
     * Path A P6.1: a small, model-independent stamp declaring which version of the platform
     * shell this app was generated with, and which runtime UI contract version(s) that shell
     * build is compatible with -- so a generated app references a version instead of embedding
     * an anonymous, unversioned copy. See NpdevUiShellVersion and docs/UI_CONTRACT.md.
     */
    private static String shellManifestJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("shellVersion", NpdevUiShellVersion.SHELL_VERSION);
        Map<String, Object> compat = new LinkedHashMap<>();
        compat.put("min", NpdevUiShellVersion.UI_CONTRACT_COMPAT_MIN);
        compat.put("max", NpdevUiShellVersion.UI_CONTRACT_COMPAT_MAX);
        root.put("uiContractCompat", compat);
        try {
            return OBJECT_MAPPER.writeValueAsString(root) + System.lineSeparator();
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to serialize shell version manifest", exception);
        }
    }

    /**
     * A record of this concept can be the picked person of the anonymise request: it has a field marked
     * {@code personal} (a value, or a reference saying whose record it is), or another concept's personal reference
     * points at it. Twin of the {@code noPersonalData} refusal in runtimehost-core's {@code PrivacyService}.
     */
    static boolean isAnonymisable(CompiledConcept concept, java.util.Collection<CompiledConcept> all) {
        if (concept.getFields().stream().anyMatch(CompiledField::isPersonal)) {
            return true;
        }
        return all.stream().anyMatch(other -> other.getFields().stream()
                .anyMatch(field -> field.isPersonal() && concept.getName().equalsIgnoreCase(declaredTarget(field))));
    }

    /** The reference target the model declares (never an inferred one: the server does not follow those). */
    private static String declaredTarget(CompiledField field) {
        if (field.getReferenceTarget() != null && !field.getReferenceTarget().isBlank()) {
            return field.getReferenceTarget();
        }
        return field.getReferenceSemantics() == null ? null : field.getReferenceSemantics().getTarget();
    }

    /** Every concept an aggregate lists as a collection (at any depth); the roots are not parts. */
    private static Set<String> aggregatePartConcepts(CompiledModel model) {
        Set<String> parts = new LinkedHashSet<>();
        if (model != null && model.getAggregates() != null) {
            for (com.npdev.dsl.v1.compiled.CompiledAggregate aggregate : model.getAggregates()) {
                collectAggregateParts(aggregate.collections(), parts);
            }
        }
        return parts;
    }

    private static void collectAggregateParts(List<com.npdev.dsl.v1.compiled.CompiledAggregateCollection> collections, Set<String> parts) {
        for (com.npdev.dsl.v1.compiled.CompiledAggregateCollection collection : collections) {
            if (collection.concept() != null) {
                parts.add(collection.concept());
            }
            collectAggregateParts(collection.collections(), parts);
        }
    }

    private static List<Map<String, Object>> manifestFields(
            CompiledConcept concept,
            Map<String, CompiledConcept> conceptsByName,
            SettingResolver settingResolver,
            List<CompiledContext> contexts,
            Map<String, String> extensionFieldOrigins,
            boolean aggregatePart
    ) {
        List<Map<String, Object>> fields = new ArrayList<>();
        for (CompiledField field : concept.getFieldsInDeclaredOrder()) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("name", field.getName());
            node.put("concept", concept.getName());
            // PACK-10 step 4: non-blank only for a field an extension pack ADDED (see
            // PackExtensionComposer.ExtensionComposition) -- empty string (never omitted) so every
            // field node has a uniform shape and business-ui-app.mustache can test it with a plain
            // truthiness check.
            node.put("extensionSource", extensionFieldOrigins.getOrDefault(field.getName(), ""));
            node.put("label", fieldLabel(field));
            node.put("columnName", toSnake(field.getName()));
            node.put("type", manifestType(field));
            // Wave 2 (NPDEV_FEATURE_PLAN_2026-09-24.md): min/max already existed on CompiledSchema
            // for a numeric field (validation-only, never reached the UI before) -- the slider and
            // rating widgets are the first renderers to read them client-side.
            if (field.getSchema() != null) {
                if (field.getSchema().getMin() != null) {
                    node.put("min", field.getSchema().getMin());
                }
                if (field.getSchema().getMax() != null) {
                    node.put("max", field.getSchema().getMax());
                }
            }
            if (field.getUi() != null && field.getUi().getCurrency() != null && !field.getUi().getCurrency().isBlank()) {
                node.put("currency", field.getUi().getCurrency());
            }
            node.put("required", field.isRequired());
            // N3 (owner 2026-12-09, no new DSL keyword): the model's own ui.description is the field's help line under the
            // form input (the field's top-level `description` is a developer note and never shown). Present only when written.
            String help = fieldHelpText(field);
            if (!help.isEmpty()) {
                node.put("description", help);
            }
            // ui.placeholder: the model's hint inside an empty text-like input. Present only when the model wrote one.
            String placeholder = fieldPlaceholderText(field);
            if (!placeholder.isEmpty()) {
                node.put("placeholder", placeholder);
            }
            node.put("id", field.isId());
            node.put("readOnly", isReadOnlyInForms(concept, field));
            node.put("sortable", isSortable(field));
            node.put("filterable", isFilterable(field));
            // R5.5/GAP-2: R5.5 shipped SERVER enforcement of `field.access {read, write}` -- a
            // denied write throws FIELD_SCOPE_DENIED, a denied read is stripped from the response
            // entirely -- but left the generated UI with no idea a field was gated at all, so it
            // rendered a normal editable input the server would then reject. These two flags are
            // the "resolved" (DSL-declared -> UI-consumable boolean) form of that rule, never the
            // rule itself: this generic UI has no evaluator for the declared expression (it may
            // reference the caller's role/tenant/row-owner, none of which the tiny values-only
            // evaluator in business-ui-app.mustache's evaluateWhen() has access to), so a field
            // that declares ANY access.write rule is flagged unconditionally -- the UI is a
            // courtesy that renders it read-only rather than guessing who the rule would actually
            // allow; the SERVER remains the only real enforcement point regardless of these flags.
            // accessReadScoped is exposed for symmetry/future use (e.g. a "restricted" hint) --
            // a denied READ is already simply absent from the record the server returns, so no
            // client-side gating is needed for it; every field-value renderer here already
            // tolerates `undefined` (see renderFieldValue/createInput's null-or-undefined checks).
            node.put("accessReadScoped", field.getAccess() != null && field.getAccess().getRead() != null);
            node.put("accessWriteScoped", field.getAccess() != null && field.getAccess().getWrite() != null);
            if (field.getAccess() != null) {
                // The screens lock the field for whoever holds none of these; the server judges the whole rule.
                LifecycleRoleGuard.requiredRoles(field.getAccess().getWrite())
                        .ifPresent(roles -> node.put("accessWriteRoles", roles));
            }
            if (field.isSensitive()) {
                // The list never edits a sensitive field in place (the server may hide its value from this person).
                // Key present only when declared, so existing manifests stay byte-identical.
                node.put("sensitive", true);
            }
            node.put("showInDefaultWebUi", isShowInUi(field));
            node.put("tab", firstNonBlank(fieldUiString(field, CompiledPresentationMetadata::getTab), ""));
            node.put("column", fieldUiInt(field, CompiledPresentationMetadata::getColumn));
            node.put("columnSpan", fieldUiInt(field, CompiledPresentationMetadata::getColumnSpan, 1));
            node.put("visibleWhen", firstNonBlank(fieldUiString(field, CompiledPresentationMetadata::getVisibleWhen), ""));
            node.put("enabledWhen", firstNonBlank(fieldUiString(field, CompiledPresentationMetadata::getEnabledWhen), ""));
            node.put("readonlyWhen", firstNonBlank(fieldUiString(field, CompiledPresentationMetadata::getReadonlyWhen), ""));
            node.put("requiredWhen", firstNonBlank(fieldUiString(field, CompiledPresentationMetadata::getRequiredWhen), ""));
            if ("array".equals(manifestType(field))) {
                CompiledSchema schema = field.getSchema();
                if (schema != null && schema.getItems() != null
                        && (!schema.getItems().getProperties().isEmpty() || "enum".equals(schema.getItems().getType()))) {
                    node.put("itemsSchema", buildItemsSchemaNode(schema.getItems()));
                }
            } else if ("object".equals(manifestType(field))) {
                CompiledSchema schema = field.getSchema();
                if (schema != null && !schema.getProperties().isEmpty()) {
                    node.put("objectSchema", buildItemsSchemaNode(schema));
                }
            }
            Optional<Map<String, Object>> reference = referenceMetadata(field, conceptsByName, concept, contexts);
            node.put("widget", widget(field, conceptsByName, concept, settingResolver, contexts));
            node.put("customWidgetRef", firstNonBlank(field.getUi() == null ? null : field.getUi().getCustomWidgetRef(), ""));
            node.put("enumValues", field.getEnumValues());
            node.put("enumOptions", enumOptionsManifest(field));
            node.put("enumName", enumName(concept, field));
            node.put("defaultEnumValue", defaultEnumValue(field));
            if (isLifecycleStatus(concept, field)) {
                node.put("lifecycleStatus", true);
                // The edit form offers only the moves out of the record's current state that this person may make.
                node.put("lifecycleMoves", lifecycleMoves(concept.getLifecycle()));
            }
            String initialState = initialState(concept, field);
            if (initialState != null) {
                // The only state a plain user's new record may name: the create form offers them nothing else.
                node.put("initialState", initialState);
            }
            Object startsWith = formDefault(concept, field);
            if (startsWith != null) {
                node.put("default", startsWith);
            }
            reference.ifPresent(value -> {
                if (!aggregatePart) {
                    // Label-only lookup: the browser asks GET /api/concepts/_labels?from=<sourceConcept>.<sourceField>
                    // when this person may read the source record but not the target (the plain GET answers 403/404).
                    // Ordinary top-level concept fields only -- an aggregate part is read through its root, so it keeps
                    // today's quiet raw-id / <missing> fallback; nested object/array properties carry no reference at all.
                    value.put("sourceConcept", concept.getName());
                    value.put("sourceField", field.getName());
                }
                node.put("reference", value);
                node.put("tableDisplay", referenceTableDisplayMetadata());
            });
            if ("file".equals(manifestType(field)) && field.getFile() != null) {
                node.put("fileContentTypes", field.getFile().contentTypes());
                node.put("fileMaxSizeBytes", field.getFile().maxSizeBytes());
                node.put("fileMultiple", field.getFile().multiple());
            }
            fields.add(node);
        }
        return fields;
    }

    /** The field the server moves only along declared transitions; history does not offer to put an earlier one back. */
    private static boolean isLifecycleStatus(CompiledConcept concept, CompiledField field) {
        CompiledLifecycle lifecycle = concept.getLifecycle();
        if (lifecycle == null || lifecycle.getTransitions().isEmpty()) {
            return false;
        }
        String statusField = lifecycle.getStatusField() == null || lifecycle.getStatusField().isBlank()
                ? "status" : lifecycle.getStatusField().trim();
        return statusField.equalsIgnoreCase(field.getName());
    }

    /**
     * The declared transitions, as a screen needs them: {@code anyRole} is present only when the transition's guard asks
     * nothing but "does this person hold one of these roles" (see {@link LifecycleRoleGuard}).
     */
    private static List<Map<String, Object>> lifecycleMoves(CompiledLifecycle lifecycle) {
        List<Map<String, Object>> moves = new ArrayList<>();
        for (CompiledStateTransition transition : lifecycle.getTransitions()) {
            if (transition == null) {
                continue;
            }
            Map<String, Object> move = new LinkedHashMap<>();
            move.put("from", transition.getFrom());
            move.put("to", transition.getTo());
            LifecycleRoleGuard.anyRole(transition.getGuard()).ifPresent(roles -> move.put("anyRole", roles));
            moves.add(move);
        }
        return moves;
    }

    /** The lifecycle's initial state when this field is its status field, else null. */
    private static String initialState(CompiledConcept concept, CompiledField field) {
        CompiledLifecycle lifecycle = concept.getLifecycle();
        if (lifecycle == null || lifecycle.getStatusField() == null
                || !lifecycle.getStatusField().trim().equalsIgnoreCase(field.getName())) {
            return null;
        }
        return lifecycle.getStates().stream()
                .filter(state -> state.isInitial())
                .map(state -> state.getValue())
                .findFirst()
                .orElse(null);
    }

    /**
     * What a new record's input starts with: the model's literal {@code default}, else, for the status field of a
     * lifecycle, its initial state (the one a new record may have). A reference or a structured value starts empty.
     */
    private static Object formDefault(CompiledConcept concept, CompiledField field) {
        if (field.getReferenceTarget() != null && !field.getReferenceTarget().isBlank()) {
            return null;
        }
        Object value = field.getSchema() == null ? null : field.getSchema().getDefaultValue();
        if (value instanceof Boolean || value instanceof Number) {
            return value;
        }
        if (value instanceof String written) {
            return "boolean".equals(manifestType(field)) ? (Object) Boolean.valueOf(written) : written;
        }
        if (value == null && isLifecycleStatus(concept, field)) {
            return concept.getLifecycle().getStates().stream()
                    .filter(state -> state.isInitial())
                    .map(state -> state.getValue())
                    .findFirst()
                    .orElse(null);
        }
        return null;
    }

    private static Map<String, Object> referenceTableDisplayMetadata() {
        Map<String, Object> tableDisplay = new LinkedHashMap<>();
        tableDisplay.put("mode", "referenceLabel");
        tableDisplay.put("fallback", "rawId");
        tableDisplay.put("showRawIdTooltip", true);
        return tableDisplay;
    }

    /** Most list columns a concept with no declared selection opens with (the rest sit behind the Columns toggle). */
    static final int DEFAULT_COLUMN_BUDGET = 7;

    private static Map<String, Object> manifestList(CompiledConcept concept, CompiledField idField, List<String> declaredColumns) {
        List<String> shown = concept.getFieldsInDeclaredOrder().stream()
                .filter(BusinessUiEmitter::isShowInUi)
                .map(CompiledField::getName)
                .toList();
        boolean columnsDeclared = declaredColumns != null && !declaredColumns.isEmpty();
        List<String> columns = columnsDeclared
                ? declaredColumns.stream().filter(shown::contains).toList()
                : shown;

        Map<String, Object> list = new LinkedHashMap<>();
        list.put("columns", columns);
        if (!columnsDeclared) {
            // Column budget: key present only when it trims something. The UI opens with these and keeps the rest one
            // click away in the Columns toggle. A generated UUID key means nothing to the person reading the list, so
            // it is the first column to go (T5, UI review 2026-12-08); a natural key (string/number id) stays.
            List<String> opening = hidesUuidIdColumn(idField)
                    ? columns.stream().filter(name -> !name.equals(idField.getName())).toList()
                    : columns;
            if (opening.isEmpty()) {
                opening = columns;
            }
            if (opening.size() > DEFAULT_COLUMN_BUDGET) {
                opening = opening.subList(0, DEFAULT_COLUMN_BUDGET);
            }
            if (opening.size() < columns.size()) {
                list.put("defaultColumns", opening);
            }
        }
        list.put("defaultSort", defaultSort(concept, idField));
        list.put("pageSize", 20);
        list.put("maxPageSize", 100);
        list.put("filterMode", "bounded-in-memory-v1");
        return list;
    }

    /** True for a generated UUID key: the list opens without that column (the Columns toggle brings it back). */
    private static boolean hidesUuidIdColumn(CompiledField idField) {
        return "uuid".equals(manifestType(idField));
    }

    /**
     * The order a list opens in (T5, UI review 2026-12-08). A UUID is random to the person reading the list, so the
     * order is, first match wins: the concept's own {@code ui.defaultSort} ({@code "-field"}, {@code "field desc"},
     * {@code "field asc"}, {@code "field"}); else a date/datetime field, newest first (a created-like name, then an
     * updated-like one, then the first one declared); else the display/label field A-Z; else the id.
     * Derived from declared order only, so the manifest stays byte-stable.
     */
    private static Map<String, Object> defaultSort(CompiledConcept concept, CompiledField idField) {
        String field = idField.getName();
        String direction = "asc";
        Optional<Map.Entry<String, String>> declared = declaredDefaultSort(concept);
        if (declared.isPresent()) {
            field = declared.get().getKey();
            direction = declared.get().getValue();
        } else {
            CompiledField temporal = naturalTemporalField(concept);
            if (temporal != null) {
                field = temporal.getName();
                direction = "desc";
            } else {
                CompiledField labelField = fieldByName(concept, inferReferenceDisplayField(concept));
                if (labelField != null && !labelField.isId() && isSortable(labelField) && isShowInUi(labelField)) {
                    field = labelField.getName();
                }
            }
        }
        Map<String, Object> sort = new LinkedHashMap<>();
        sort.put("field", field);
        sort.put("direction", direction);
        return sort;
    }

    /** The concept's declared {@code ui.defaultSort} as (existing sortable field, asc|desc), or empty when absent/unknown. */
    private static Optional<Map.Entry<String, String>> declaredDefaultSort(CompiledConcept concept) {
        String raw = concept.getUi() == null ? null : concept.getUi().getDefaultSort();
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String text = raw.trim();
        String direction = "asc";
        if (text.startsWith("-")) {
            direction = "desc";
            text = text.substring(1).trim();
        } else if (text.startsWith("+")) {
            text = text.substring(1).trim();
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.endsWith(" desc")) {
            direction = "desc";
            text = text.substring(0, text.length() - 5).trim();
        } else if (lower.endsWith(" asc")) {
            text = text.substring(0, text.length() - 4).trim();
        }
        for (CompiledField field : concept.getFieldsInDeclaredOrder()) {
            if (field.getName().equalsIgnoreCase(text) && isSortable(field)) {
                return Optional.of(Map.entry(field.getName(), direction));
            }
        }
        return Optional.empty();
    }

    /** The date/datetime field a list sorts by, newest first: created-like, then updated-like, then the first declared. */
    private static CompiledField naturalTemporalField(CompiledConcept concept) {
        CompiledField best = null;
        int bestRank = Integer.MAX_VALUE;
        for (CompiledField field : concept.getFieldsInDeclaredOrder()) {
            String type = manifestType(field);
            if (field.isId() || !("date".equals(type) || "datetime".equals(type)) || !isShowInUi(field)) {
                continue;
            }
            String name = field.getName().toLowerCase(Locale.ROOT);
            int rank = name.contains("creat") ? 0 : (name.contains("updat") || name.contains("modif") ? 1 : 2);
            if (rank < bestRank) {
                best = field;
                bestRank = rank;
            }
        }
        return best;
    }

    private static CompiledField idField(CompiledConcept concept) {
        CompiledField found = null;
        for (CompiledField field : concept.getFields()) {
            if (field == null || !field.isId()) {
                continue;
            }
            if (found != null) {
                throw new IllegalStateException("Concept " + concept.getName() + " must have exactly one id field.");
            }
            found = field;
        }
        if (found == null) {
            throw new IllegalStateException("Concept " + concept.getName() + " must have exactly one id field.");
        }
        return found;
    }

    private static String endpointBase(CompiledConcept concept, List<CompiledContext> contexts) {
        // PK-2: stays alias-preserving on purpose -- see the "route" field comment above.
        // B19: delegates to SqlIdentifierSupport.conceptEndpointBase, the SAME helper
        // AutoPanelExpander's no-panel band picker projection uses -- one definition of this route.
        return SqlIdentifierSupport.conceptEndpointBase(concept, contexts);
    }

    private static boolean hasDeclaredLabel(CompiledConcept concept) {
        CompiledPresentationMetadata ui = concept.getUi();
        return ui != null && ui.getLabel() != null && !ui.getLabel().isBlank();
    }

    private static String displayName(CompiledConcept concept) {
        CompiledPresentationMetadata ui = concept.getUi();
        String label = ui == null ? null : ui.getLabel();
        if (label != null && !label.isBlank()) {
            return label.trim();
        }
        return pluralize(displayBaseName(concept.getName()));
    }

    /**
     * Turns a (possibly pack-aliased) concept name into a human display base, folding the alias into
     * a leading category word: {@code "identity::User" -> "Identity User"}, {@code "User" -> "User"}.
     */
    private static String displayBaseName(String conceptName) {
        if (conceptName == null) {
            return "";
        }
        int sep = conceptName.lastIndexOf("::");
        if (sep < 0) {
            return conceptName;
        }
        String alias = conceptName.substring(0, sep);
        String name = conceptName.substring(sep + 2);
        return (humanize(alias) + " " + name).trim();
    }

    /** True for concepts contributed by a built-in platform pack (the internal NPDev tables). */
    private static boolean isAdminConcept(CompiledConcept concept) {
        return concept != null && com.npdev.dsl.v1.compiled.ReferenceLabelSpec.isBuiltinPackConcept(concept.getName());
    }

    /**
     * Move 5 (docs/MOVE5_CLOSE_ALL_OPEN_PLAN.md, Wave 6): {@code panel.route} was threaded through
     * parsing/compiling/canonical-JSON/the manifest built below, but nothing ever registered it as
     * an actual browser-navigable URL -- a panel was reachable only by clicking its left-nav link
     * (keyed by panel {@code name}, not {@code route}); typing the declared route into a browser
     * resolved to nothing. This emits one real {@code @GetMapping(route)} redirect per ordinary
     * declared panel, landing on exactly what that panel's own nav link already goes to: the
     * Aggregate Workbench's dedicated static page for a workbench panel ({@code dataVia:
     * "aggregate"}, ADR-0005), or the SPA's hash-addressed section for every other declared panel
     * (business-ui-app.mustache's own {@code sectionId}/{@code resolveHashTarget} already honor a
     * hash present at page load as a deep link, so no client-side change is needed). Untrusted-
     * extension panels ({@code metadata.untrustedExtensionEntrypoint}) are excluded --
     * {@code UntrustedExtensionControllerTemplate} already emits a real {@code @GetMapping(route)} for
     * those, and registering both would collide on startup.
     */
    private static List<Map<String, Object>> panelRouteNodes(CompiledModel model) {
        List<Map<String, Object>> nodes = new ArrayList<>();
        if (model == null) {
            return nodes;
        }
        Set<String> seenRoutes = new LinkedHashSet<>();
        int index = 0;
        for (CompiledPanel panel : model.getPanels()) {
            String route = panel.route();
            if (route == null || route.isBlank() || !route.startsWith("/") || !seenRoutes.add(route)) {
                continue;
            }
            if (panel.metadata() != null && panel.metadata().get("untrustedExtensionEntrypoint") != null) {
                continue;
            }
            boolean isWorkbench = panel.metadata() != null && "aggregate".equals(panel.metadata().get("dataVia"));
            String redirectTarget = isWorkbench
                    ? "/npdev-workbench/" + panel.name() + ".html"
                    : "/npdev-business-ui/#concept-" + ("__panel-" + panel.name() + "__").replaceAll("[^a-zA-Z0-9_-]", "-");
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("methodName", "panelRoute" + index);
            node.put("routeLiteral", UntrustedExtensionTemplateSupport.quote(route));
            node.put("redirectLiteral", UntrustedExtensionTemplateSupport.quote("redirect:" + redirectTarget));
            nodes.add(node);
            index++;
        }
        return nodes;
    }

    /**
     * Declared Panel Objects surfaced as their own dedicated nav entry + section in the generated
     * business UI, closing the gap where they were metadata the generator validated but the
     * rendered UI never showed. The manifest only carries enough to build the nav entry and each
     * action's button label -- the actual field/data payload is fetched lazily from the existing,
     * already-real generic {@code PanelRuntime} endpoints
     * ({@code GET .../panels/{name}}, {@code POST .../panels/{name}/actions/{action}}) the same way
     * the Store/Box View sections already fetch their own data on demand.
     */
    private static List<Map<String, Object>> panelNodes(CompiledModel model, Set<String> knownGuidePageNames) {
        Map<String, String> platformActionLabelKeys = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : UiStrings.appStrings(model).entrySet()) {
            if (entry.getKey().startsWith("action.")) {
                platformActionLabelKeys.putIfAbsent(entry.getValue(), entry.getKey());
            }
        }
        List<Map<String, Object>> panels = new ArrayList<>();
        if (model == null) {
            return panels;
        }
        for (CompiledPanel panel : model.getPanels()) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("name", panel.name());
            node.put("route", panel.route());
            node.put("title", panel.title() == null || panel.title().isBlank() ? panel.name() : panel.title());
            node.put("visibility", panel.visibility() == null ? "" : panel.visibility());
            node.put("enabledWhen", panel.enabledWhen() == null ? "" : panel.enabledWhen());
            node.put("guidePage", resolvePanelGuidePage(panel, knownGuidePageNames));
            // Aggregate Workbench panels are rendered by their own served page, not the generic
            // panel renderer; the nav links straight to it (ADR-0005).
            boolean aggregateWorkbench = panel.metadata() != null && "aggregate".equals(panel.metadata().get("dataVia"));
            if (aggregateWorkbench) {
                node.put("workbenchUrl", "/npdev-workbench/" + panel.name() + ".html");
            }
            // Pigmentampas friction #20: a generated surface carries its origin so the nav shows ONE
            // entry per screen. The only generated entry point is an aggregate's Workbench page (it
            // lists the roots itself and opens one), which stands in for its root concept's section
            // (deriveNativeGroups). Every other surface -- Selection/Detail/Form of a concept-bound
            // autoPanel, the aggregate's own Selection, a selector's picker -- is reached from a
            // screen and never listed; the concept's own section is the better list for those.
            Object generatedBy = panel.metadata() == null ? null : panel.metadata().get("generatedBy");
            if (generatedBy != null) {
                Object surface = panel.metadata().get("surface");
                Object concept = panel.metadata().get("concept");
                node.put("surface", surface == null ? "" : String.valueOf(surface));
                node.put("concept", concept == null ? "" : String.valueOf(concept));
                node.put("navEntry", "autoPanel".equals(generatedBy) && aggregateWorkbench);
            }
            // REG-216: an aggregate root's Selection panel carries a link to its paired Workbench
            // (AutoPanelExpander's metadata.workbenchPanel) -- the client uses this to route the
            // "New" action to the Workbench's own empty-shell editor instead of a blank
            // conceptMutation create, which can never satisfy a root with a required field beyond id.
            if (panel.metadata() != null && panel.metadata().get("workbenchPanel") != null) {
                node.put("newWorkbenchUrl", "/npdev-workbench/" + panel.metadata().get("workbenchPanel") + ".html?id=new");
            }
            List<Map<String, Object>> actions = new ArrayList<>();
            for (CompiledPanelAction action : panel.actions()) {
                Map<String, Object> actionNode = new LinkedHashMap<>();
                actionNode.put("name", action.name());
                actionNode.put("label", action.label() == null || action.label().isBlank() ? action.name() : action.label());
                // REG-349: a label the compiler baked from the platform catalogue (action.new/save/delete/...) carries its id, so
                // the browser can show it in the visitor's language instead of the app's generation-time one.
                String platformLabelKey = platformActionLabelKeys.get(action.label());
                if (platformLabelKey != null) {
                    actionNode.put("labelKey", platformLabelKey);
                }
                actionNode.put("binding", action.binding());
                actionNode.put("visibleWhen", action.visibleWhen() == null ? "" : action.visibleWhen());
                actionNode.put("enabledWhen", action.enabledWhen() == null ? "" : action.enabledWhen());
                // G2 (docs/MOVE2_PANEL_ACTIONS_PLAN.md): the header-button loop in
                // business-ui-app.mustache needs "scope" on THIS boot-time manifest (not just the
                // richer live GET response's entry.actions) to skip row-scoped actions from its very
                // first render, before any panel data has loaded.
                actionNode.put("scope", action.scope());
                // G3 (docs/MOVE2_PANEL_ACTIONS_PLAN.md): the header loop needs the field list at boot
                // time to render the inline "collect input, then invoke" mini-form for a panel-scoped
                // action (same shape as panelDataSource.addFormFields' add-row form).
                actionNode.put("inputFields", action.inputFields());
                if (needsRecord(action)) {
                    actionNode.put("needsRecord", true);
                }
                actions.add(actionNode);
            }
            node.put("actions", actions);
            panels.add(node);
        }
        return panels;
    }

    /**
     * A panel-level concept save or delete with nothing to type posts an empty body: the server invents a record id and
     * refuses the save (422), or deletes nothing. A row's own Save button uses the action; the panel header must not.
     * Creating is the one such operation that needs no record. A blank operation means save (PanelRuntime).
     */
    private static boolean needsRecord(CompiledPanelAction action) {
        return "conceptMutation".equalsIgnoreCase(action.binding())
                && !"row".equalsIgnoreCase(action.scope())
                && (action.inputFields() == null || action.inputFields().isEmpty())
                && !"create".equalsIgnoreCase(action.operation() == null ? "" : action.operation().trim());
    }

    private static String resolvePanelGuidePage(CompiledPanel panel, Set<String> knownGuidePageNames) {
        String guidePage = panel.guidePage();
        if (guidePage == null || guidePage.isBlank()) {
            return "";
        }
        String trimmed = guidePage.trim();
        if (!knownGuidePageNames.contains(trimmed)) {
            throw new IllegalStateException("Panel " + panel.name() + ": guidePage not found: " + trimmed);
        }
        return trimmed;
    }

    private static List<Map<String, Object>> guidePageNodes(
            List<CompiledGuidePage> guidePages, Map<String, CompiledQuery> queriesByName) {
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (CompiledGuidePage page : guidePages) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("name", page.name());
            node.put("default", page.isDefault());
            node.put("regions", guidePageRegionsNode(page.regions()));
            node.put("theme", guidePageThemeNode(page.theme()));
            List<Map<String, Object>> gadgetNodes = new ArrayList<>();
            for (CompiledGuidePageGadget gadget : page.gadgets()) {
                Map<String, Object> gadgetNode = new LinkedHashMap<>();
                gadgetNode.put("name", gadget.name());
                gadgetNode.put("type", gadget.type());
                gadgetNode.put("title", gadget.title() == null || gadget.title().isBlank() ? gadget.name() : gadget.title());
                // Move 10 B2 (LC-B2): null (not "") for an unset chart binding field, so shell.js's
                // gadget renderers can cheaply check `gadget.query` etc. without a blank-string trap.
                gadgetNode.put("query", blankToNull(gadget.query()));
                gadgetNode.put("x", blankToNull(gadget.x()));
                gadgetNode.put("y", blankToNull(gadget.y()));
                gadgetNode.put("series", blankToNull(gadget.series()));
                gadgetNode.put("url", blankToNull(gadget.url()));
                // UI-9: the bound query's declared parameters, so shell.js can show one dashboard
                // filter input per distinct parameter instead of calling the query bare (a 400).
                List<Map<String, Object>> gadgetParameters = new ArrayList<>();
                CompiledQuery boundQuery = gadget.query() == null ? null : queriesByName.get(gadget.query());
                if (boundQuery != null) {
                    for (CompiledQueryParameter parameter : boundQuery.parameters()) {
                        Map<String, Object> parameterNode = new LinkedHashMap<>();
                        parameterNode.put("name", parameter.name());
                        parameterNode.put("type", parameter.type() == null ? "string" : parameter.type());
                        parameterNode.put("required", parameter.required());
                        gadgetParameters.add(parameterNode);
                    }
                }
                gadgetNode.put("parameters", gadgetParameters);
                gadgetNodes.add(gadgetNode);
            }
            node.put("gadgets", gadgetNodes);
            nodes.add(node);
        }
        return nodes;
    }

    /** The languages the platform catalogue (npdev-i18n/*.json) is translated into. */
    static final List<String> SHIPPED_LOCALES = List.of("en", "pt-BR");

    /**
     * S-3: the IANA zone id the browser's {@code today()}/{@code isToday()} read -- the model's
     * {@code admin.timeZone}, or {@code "UTC"} when it declares none (or an id the validator would have refused).
     */
    static String appTimeZone(CompiledModel model) {
        java.time.ZoneId zone = model == null || model.getSettings() == null
                ? null : com.npdev.dsl.v1.expr.DateFunctions.regionZone(model.getSettings().getTimeZone());
        return zone == null ? "UTC" : zone.getId();
    }

    /**
     * Sorted, de-duplicated union of every locale tag a label map in the model uses (concept/field ui
     * label + shortLabel maps, enum option labels) plus {@code backOffice.locale} when set, plus the languages the
     * platform's own texts ship in ({@link #SHIPPED_LOCALES}, REG-353): a visitor of an app whose model labels are in
     * one language can still choose the platform language. The server's LabelResolver owns resolution; this list only
     * tells the UI which languages to offer.
     */
    static List<String> declaredLocales(CompiledModel model) {
        java.util.TreeSet<String> locales = new java.util.TreeSet<>();
        if (model == null) {
            return new ArrayList<>();
        }
        for (CompiledConcept concept : model.getConcepts()) {
            collectLocales(locales, concept.getUi());
            for (CompiledField field : concept.getFields()) {
                collectLocales(locales, field.getUi());
                for (CompiledEnumOption option : field.getEnumOptions()) {
                    addLocaleKeys(locales, option.getLabelLocales());
                }
            }
        }
        if (model.getSettings() != null && model.getSettings().getLocale() != null
                && !model.getSettings().getLocale().isBlank()) {
            locales.add(model.getSettings().getLocale().trim());
        }
        for (String shipped : SHIPPED_LOCALES) {
            String language = shipped.split("-")[0];
            boolean covered = locales.stream().anyMatch(tag -> tag.split("-")[0].equalsIgnoreCase(language));
            if (!covered) {
                locales.add(shipped);
            }
        }
        return new ArrayList<>(locales);
    }

    private static void collectLocales(java.util.Set<String> locales, CompiledPresentationMetadata ui) {
        if (ui == null) {
            return;
        }
        addLocaleKeys(locales, ui.getLabelLocales());
        addLocaleKeys(locales, ui.getShortLabelLocales());
    }

    private static void addLocaleKeys(java.util.Set<String> locales, Map<String, String> labelLocales) {
        if (labelLocales == null) {
            return;
        }
        for (String tag : labelLocales.keySet()) {
            if (tag != null && !tag.isBlank() && !"default".equalsIgnoreCase(tag.trim())) {
                locales.add(tag.trim());
            }
        }
    }

    /**
     * Shell chrome strings per language: English and Portuguese catalogues (PlatformStrings), with the
     * model's backOffice.strings overrides layered onto the one matching backOffice.locale.
     */
    static Map<String, Map<String, String>> stringsByLocale(CompiledModel model) {
        return UiStrings.byLocale(model);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static Map<String, Object> guidePageRegionsNode(CompiledGuidePageRegions regions) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("top", regions == null || regions.top());
        node.put("left", leftRegionNode(regions == null ? null : regions.left()));
        node.put("right", guidePageRegionNode(regions == null ? null : regions.right()));
        return node;
    }

    /**
     * The left region is the side menu, the app's way around: a page that says nothing about it keeps it (as the
     * built-in Default page does), so only {@code "left": {"enabled": false}} hides it. The right rail stays opt-in.
     */
    private static Map<String, Object> leftRegionNode(CompiledGuidePageRegion region) {
        return guidePageRegionNode(region != null ? region : new CompiledGuidePageRegion(true, true, false, 0));
    }

    private static Map<String, Object> guidePageRegionNode(CompiledGuidePageRegion region) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("enabled", region != null && region.enabled());
        node.put("collapsible", region != null && region.collapsible());
        node.put("defaultCollapsed", region != null && region.defaultCollapsed());
        node.put("width", region == null ? 0 : region.width());
        return node;
    }

    private static Map<String, Object> guidePageThemeNode(CompiledGuidePageTheme theme) {
        // W1.4: mode/density are left null (not defaulted to "light"/"comfortable") when the model
        // does not declare them on this GuidePage, so the app-wide ui.theme.mode/ui.density
        // settings (see appThemeNode) are the ones that actually take effect for every page that
        // hasn't opted into a page-specific override -- a literal always-present default here would
        // silently win the cascade instead, which is exactly why an app-wide "system"/"dark"/
        // "compact" default was unreachable before this task.
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("mode", theme == null ? null : blankToNull(theme.mode()));
        node.put("accent", theme == null || theme.accent() == null ? "" : theme.accent());
        node.put("density", theme == null ? null : blankToNull(theme.density()));
        node.put("logoText", theme == null || theme.logoText() == null ? "" : theme.logoText());
        node.put("logoUrl", theme == null || theme.logoUrl() == null ? "" : theme.logoUrl());
        return node;
    }

    /** W1.4: app-wide theme/density default, resolved from the ui.theme.mode/ui.density settings
     * (config defaults/overrides envelope) -- applied by shell.js before any per-GuidePage override. */
    /** PROC-3: true when any flow step (at any nesting depth) declares a human {@code task}. */
    /** PROC-4: true when any binding names the platform-served {@code notify} capability (case-insensitive). */
    static boolean bindsNotifyCapability(CompiledModel model) {
        if (model == null) {
            return false;
        }
        return model.getBindings().stream()
                .anyMatch(binding -> "notify".equalsIgnoreCase(binding.getCapability()));
    }

    /** PROC-5: true when any concept takes record comments, so an {@code @mention} can reach somebody's bell. */
    private static boolean declaresComments(CompiledModel model) {
        return model != null && model.getConcepts().stream()
                .anyMatch(concept -> concept.getCollaboration() != null && concept.getCollaboration().comments());
    }

    private static boolean declaresHumanTask(CompiledModel model) {
        if (model == null) {
            return false;
        }
        for (CompiledFlow flow : model.getFlows()) {
            if (anyHumanTask(flow.getSteps())) {
                return true;
            }
        }
        return false;
    }

    private static boolean anyHumanTask(List<CompiledFlowStep> steps) {
        for (CompiledFlowStep step : steps) {
            if (step.getTask() != null
                    || anyHumanTask(step.getThenSteps())
                    || anyHumanTask(step.getElseSteps())
                    || anyHumanTask(step.getLoopSteps())
                    || anyHumanTask(step.getOnFailureSteps())
                    || anyHumanTask(step.getOnTimeoutSteps())) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Object> appThemeNode(SettingResolver settingResolver) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("mode", settingResolver.value(NpdevSettings.UI_THEME_MODE, SettingTarget.app()));
        node.put("density", settingResolver.value(NpdevSettings.UI_DENSITY, SettingTarget.app()));
        // THM-6/ACC-5: which theme, which ones an end user may pick, and whether the Display menu shows.
        node.put("name", settingResolver.value(NpdevSettings.UI_THEME_NAME, SettingTarget.app()));
        node.put("choices", ThemeEmitter.parseChoices(settingResolver.value(NpdevSettings.UI_THEME_CHOICES, SettingTarget.app())));
        node.put("a11yMenu", settingResolver.value(NpdevSettings.UI_A11Y_MENU, SettingTarget.app()));
        return node;
    }

    /**
     * Effective GuidePage for a concept section: an explicit {@code ui.guidePage} override (concept
     * -&gt; app cascade) wins; otherwise falls back to the {@code ui.frame.mode} mapping (minimal -&gt;
     * Minimal, none -&gt; None, full -&gt; the app's default GuidePage) so an app that only ever set
     * frame mode keeps rendering exactly as before. An explicit override naming an unknown GuidePage
     * fails generation rather than silently falling back, since that's authoring error, not a
     * missing-feature default.
     */
    private static String resolveGuidePage(
            CompiledConcept concept,
            SettingResolver settingResolver,
            Set<String> knownGuidePageNames,
            String defaultGuidePageName
    ) {
        if (settingResolver == null || concept == null || concept.getName() == null || concept.getName().isBlank()) {
            return defaultGuidePageName;
        }
        String explicit = settingResolver.value(NpdevSettings.UI_GUIDE_PAGE, SettingTarget.forConcept(concept.getModule(), concept.getName()));
        if (explicit != null && !explicit.isBlank()) {
            String trimmed = explicit.trim();
            if (!knownGuidePageNames.contains(trimmed)) {
                throw new IllegalStateException("Concept " + concept.getName() + ": guidePage not found: " + trimmed);
            }
            return trimmed;
        }
        String frameMode = resolveFrameMode(concept, settingResolver);
        return switch (frameMode) {
            case "minimal" -> GuidePageDefaults.MINIMAL_NAME;
            case "none" -> GuidePageDefaults.NONE_NAME;
            default -> defaultGuidePageName;
        };
    }

    private static int formColumns(CompiledConcept concept) {
        CompiledPresentationMetadata ui = concept.getUi();
        Integer columns = ui == null ? null : ui.getFormColumns();
        return columns == null || columns < 1 ? 1 : columns;
    }

    private static String displayMode(CompiledConcept concept) {
        CompiledPresentationMetadata ui = concept.getUi();
        return firstNonBlank(ui == null ? null : ui.getDisplayMode(), "");
    }

    // Controls how the generic business UI's create/edit form for this concept opens: "modal"
    // (the platform's original popup dialog) or "standard" (renders inline in place of the
    // grid, with a Back-to-list action) -- "standard" is the platform default so an author only
    // sets ui.formPresentation="modal" to opt a concept back into the popup.
    private static String formPresentation(CompiledConcept concept) {
        CompiledPresentationMetadata ui = concept.getUi();
        String value = ui == null ? null : ui.getFormPresentation();
        return "modal".equals(value) ? "modal" : "standard";
    }

    private static String fieldUiString(
            CompiledField field,
            java.util.function.Function<CompiledPresentationMetadata, String> accessor
    ) {
        CompiledPresentationMetadata ui = field.getUi();
        return ui == null ? null : accessor.apply(ui);
    }

    private static Integer fieldUiInt(
            CompiledField field,
            java.util.function.Function<CompiledPresentationMetadata, Integer> accessor
    ) {
        return fieldUiInt(field, accessor, null);
    }

    private static Integer fieldUiInt(
            CompiledField field,
            java.util.function.Function<CompiledPresentationMetadata, Integer> accessor,
            Integer fallback
    ) {
        CompiledPresentationMetadata ui = field.getUi();
        Integer value = ui == null ? null : accessor.apply(ui);
        return value == null ? fallback : value;
    }

    private static String fieldLabel(CompiledField field) {
        CompiledPresentationMetadata ui = field.getUi();
        String label = ui == null ? null : ui.getLabel();
        return label == null || label.isBlank() ? humanize(field.getName()) : label.trim();
    }

    private static String widget(
            CompiledField field,
            Map<String, CompiledConcept> conceptsByName,
            CompiledConcept concept,
            SettingResolver settingResolver,
            List<CompiledContext> contexts
    ) {
        String conceptName = concept == null ? null : concept.getName();
        boolean isReference = referenceMetadata(field, conceptsByName, concept, contexts).isPresent();
        boolean isMultiReference = isReference
                && field.getReferenceSemantics() != null
                && field.getReferenceSemantics().isMultiple();
        // A many-to-many bond has exactly one working widget today -- there is no scalar value to
        // "lookup" or render as a "select" (the field isn't even a property on the generated
        // entity; it's a set of junction-table rows). Settled before the cascade check below so an
        // unrelated field.widget override on this field can't silently break it.
        if (isMultiReference) {
            return "multiselect";
        }
        // field.widget cascade (field:<Concept>.<field> -> concept:<Concept> -> app -> platform
        // default) takes priority over the field's own model.json ui.widget when explicitly
        // overridden -- this is the actual personalization mechanism the setting was registered
        // for. An unconfigured app resolves to the platform default (empty string) for every
        // field, so this is a no-op unless an author has actually declared an override. Checked
        // before the reference-field default so a single (N:1/1:1) reference field can opt into a
        // plain "select"/"autocomplete"/"image-select" instead of the picker dialog.
        if (settingResolver != null && conceptName != null && !conceptName.isBlank() && field.getName() != null) {
            String cascadeWidget = settingResolver.value(
                    NpdevSettings.FIELD_WIDGET,
                    SettingTarget.field(conceptName, field.getName())
            );
            if (cascadeWidget != null && !cascadeWidget.isBlank()) {
                String normalized = FieldWidgetDefaults.normalize(cascadeWidget);
                if (isReference) {
                    // "select" (plain <select>, whole candidate set fetched upfront), "autocomplete"
                    // (live-search suggestions, for a candidate set too large for a <select>) and
                    // "image-select" (option cards with an image per candidate) are the only
                    // supported alternatives for a reference field; any other override falls back
                    // to the picker rather than silently rendering a bare text input over a
                    // foreign-key value.
                    if ("select".equals(normalized) || "autocomplete".equals(normalized) || "image-select".equals(normalized)) {
                        return normalized;
                    }
                    return "lookup";
                }
                return normalized;
            }
        }
        // The field's own inline ui.widget (model.json) is honored directly for every field shape,
        // including reference fields -- SemanticValidator's FieldWidgetDefaults.classify() has
        // already rejected any declaration it considers structurally broken for this field's type,
        // so no defensive re-check is needed here.
        CompiledPresentationMetadata ui = field.getUi();
        String declaredWidget = ui == null ? null : ui.getWidget();
        if (declaredWidget != null && !declaredWidget.isBlank()) {
            return FieldWidgetDefaults.normalize(declaredWidget);
        }
        String type = manifestType(field);
        boolean hasEnumValues = field.getEnumValues() != null && !field.getEnumValues().isEmpty();
        return FieldWidgetDefaults.defaultWidget(type, isReference, false, hasEnumValues);
    }

    /**
     * "full" (default: header + #sideNav + #app, today's only behavior) | "minimal" (no header/
     * sidenav, just the section's own content) | "none" (raw -- the section's own markup owns the
     * whole viewport, e.g. a login screen). Resolved via the same concept-scope cascade as every
     * other per-concept setting (concept:&lt;Name&gt; -> app -> platform default "full"), so an
     * unconfigured app's sections all render exactly as before.
     */
    private static String resolveFrameMode(CompiledConcept concept, SettingResolver settingResolver) {
        if (settingResolver == null || concept == null || concept.getName() == null || concept.getName().isBlank()) {
            return NpdevSettings.UI_FRAME_MODE.defaultValue();
        }
        String mode = settingResolver.value(NpdevSettings.UI_FRAME_MODE, SettingTarget.forConcept(concept.getModule(), concept.getName()));
        if (mode == null || mode.isBlank()) {
            return NpdevSettings.UI_FRAME_MODE.defaultValue();
        }
        String normalized = mode.trim().toLowerCase(Locale.ROOT);
        return List.of("full", "minimal", "none").contains(normalized) ? normalized : NpdevSettings.UI_FRAME_MODE.defaultValue();
    }

    private static String manifestType(CompiledField field) {
        String type = field.getDslType();
        if (type == null || type.isBlank()) {
            return "string";
        }
        return type.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isSortable(CompiledField field) {
        return !List.of("object", "array", "file").contains(manifestType(field));
    }

    private static boolean isFilterable(CompiledField field) {
        String type = manifestType(field);
        return "string".equals(type) || "enum".equals(type);
    }

    private static boolean isShowInUi(CompiledField field) {
        CompiledPresentationMetadata ui = field.getUi();
        if (ui != null) {
            Boolean explicit = ui.getShowInDefaultWebUi();
            if (explicit != null) {
                return explicit;
            }
        }
        // A many-to-many bond field has no scalar value on the record (it's junction-table rows,
        // not an entity property) -- a grid column would just read undefined for every row.
        // Hidden from the default grid for the same reason array/object are: showing it would
        // need a per-row async fetch the list view isn't set up to do.
        if (field.getReferenceSemantics() != null && field.getReferenceSemantics().isMultiple()) {
            return false;
        }
        // array and object fields are complex structures; hide by default
        String type = manifestType(field);
        return !"array".equals(type) && !"object".equals(type);
    }


    private static Optional<Map<String, Object>> referenceMetadata(
            CompiledField field,
            Map<String, CompiledConcept> conceptsByName,
            CompiledConcept sourceConcept,
            List<CompiledContext> contexts
    ) {
        String targetName = referenceTarget(field, conceptsByName);
        if (targetName == null || targetName.isBlank()) {
            return Optional.empty();
        }
        CompiledConcept target = conceptsByName.get(targetName);
        if (target == null) {
            throw new IllegalStateException(
                    "Reference field " + field.getName() + " targets non-persisted or unknown concept: " + targetName
            );
        }

        CompiledField targetId = idField(target);
        String displayField = firstExistingField(
                target,
                firstNonBlank(referenceDisplayField(field), inferReferenceDisplayField(target))
        );
        if (displayField == null || displayField.isBlank()) {
            displayField = targetId.getName();
        }

        List<String> searchFields = effectiveReferenceSearchFields(field, target, displayField);
        List<String> displayFields = effectiveReferenceDisplayFields(field, target, displayField, searchFields);
        List<String> pickerColumns = effectiveReferencePickerColumns(field, target, displayFields);
        String defaultFilter = referenceDefaultFilter(field);
        String via = field.getReferenceSemantics() == null ? "" : firstNonBlank(field.getReferenceSemantics().getVia(), "");
        String onDelete = field.getReferenceSemantics() == null ? "restrict" : firstNonBlank(field.getReferenceSemantics().getOnDelete(), "restrict");
        CompiledField anchorField = via.isBlank() ? targetId : fieldByName(target, via);
        if (anchorField == null) {
            anchorField = targetId;
        }

        Map<String, Object> reference = new LinkedHashMap<>();
        reference.put("targetConcept", target.getName());
        // A built-in platform concept (an account): the label-only route never names it, so a person whose role may not
        // read it is not sent to ask at all (app.js, hiddenReferenceLabel). Written only when true.
        if (isAdminConcept(target)) {
            reference.put("builtinTarget", true);
        }
        reference.put("targetIdField", targetId.getName());
        reference.put("via", via);
        reference.put("onDelete", onDelete);
        reference.put("anchorField", anchorField.getName());
        reference.put("anchorType", anchorField.getDslType());
        reference.put("endpointBase", endpointBase(target, contexts));
        reference.put("displayField", displayField);
        reference.put("displayFields", displayFields);
        reference.put("imageField", firstNonBlank(field.getUi() == null ? null : field.getUi().getImageField(), ""));
        reference.put("searchFields", searchFields);
        reference.put("pickerColumns", pickerColumns);
        reference.put("displayTemplate", firstNonBlank(referenceDisplayTemplate(field), ""));
        reference.put("previewFields", effectiveReferencePreviewFields(field, target, displayFields));
        labelVia(target, conceptsByName, contexts).ifPresent(hop -> reference.put("labelVia", hop));
        // EDIT-18 (REAL_LIFT_PLAN_2026-09-03 package C2): only ever non-empty when picker.selectorRef
        // resolved -- ModelCompiler is the only writer of CompiledFieldPicker.orderBy().
        if (field.getPicker() != null && !field.getPicker().orderBy().isEmpty()) {
            reference.put("orderBy", existingFields(target, field.getPicker().orderBy()));
        }
        reference.put("defaultFilter", firstNonBlank(defaultFilter, ""));
        // B16/B19 (Move 9 A3): referenceSemantics.defaultFilter's older colon/bare-equals grammar
        // wins if declared (unchanged, existing corpus behavior); picker.filter's visibleWhen-style
        // AND-composed "field == 'literal'" / "field != 'literal'" grammar (BOUNDARY_LIFT_PLAN
        // 2026-09-02 Wave 4 4.3/B16 Step 1: now multi-clause, optionally referencing $root.<field> --
        // for a plain FK field with no enclosing aggregate, "root" is the field's own concept,
        // sourceConcept) is the fallback -- one target shape (defaultFilterExpression, always a list
        // of clauses), two accepted authoring syntaxes.
        List<Map<String, Object>> filterClauses = parseDefaultFilterExpression(defaultFilter, target)
                .<List<Map<String, Object>>>map(List::of)
                .orElseGet(() -> parsePickerFilterClauses(
                        field.getPicker() == null ? null : field.getPicker().filter(), target, sourceConcept));
        if (!filterClauses.isEmpty()) {
            reference.put("defaultFilterExpression", filterClauses);
        }
        reference.put("filterMode", "bounded-lookup-v1.1");
        // F11 (REG-372 in the UI): the server lets a writer link a target row it cannot read; the form then offers a
        // "paste the id" box instead of a list the account is refused. Written only when declared, so every other
        // manifest is byte-identical.
        if (field.getReferenceSemantics() != null && field.getReferenceSemantics().isLinkWithoutRead()) {
            reference.put("linkWithoutRead", true);
        }
        boolean multiple = (field.getReferenceSemantics() != null && field.getReferenceSemantics().isMultiple())
                || (field.getPicker() != null && field.getPicker().multiSelect());
        reference.put("multiple", multiple);
        if (multiple && sourceConcept != null) {
            // The many-to-many bond's own member list/add/remove/replace routes
            // (controller-custom.mustache's {{#manyToManyBonds}} block) are generated onto the
            // PER-ENTITY controller, route "/api/" + tableName (ControllerEmitter.java) -- a
            // DIFFERENT base than endpointBase()'s "/api/concepts/" + tableName, which only the
            // generic binding-map GeneratedConceptCrudController serves (regular CRUD, reference
            // lookups). Confirmed live: PUT /api/concepts/notes/{id}/tags 404s; PUT
            // /api/notes/{id}/tags is the real route. The {id} is a runtime value the generator
            // doesn't have, so this is a base for the frontend to complete itself
            // (bondEndpointBase + "/" + recordId + "/" + bondFieldName).
            // PK-2: must match ControllerEmitter.java's own "route" derivation exactly (this base is
            // documented above as the per-entity controller's real route) -- alias-preserving, not
            // the physical table name.
            reference.put("bondEndpointBase", "/api/" + SqlIdentifierSupport.restCollectionName(sourceConcept, contexts));
            reference.put("bondFieldName", field.getName());
        }
        return Optional.of(reference);
    }

    /** One definition with the runtime's label-only lookup ({@code GET /api/concepts/_labels}): see ReferenceLabelSpec. */
    private static String referenceTarget(CompiledField field, Map<String, CompiledConcept> conceptsByName) {
        return com.npdev.dsl.v1.compiled.ReferenceLabelSpec.referenceTarget(field, conceptsByName);
    }

    private static CompiledField fieldByName(CompiledConcept concept, String fieldName) {
        if (concept == null || fieldName == null || fieldName.isBlank()) {
            return null;
        }
        for (CompiledField field : concept.getFields()) {
            if (field != null && fieldName.equalsIgnoreCase(field.getName())) {
                return field;
            }
        }
        return null;
    }

    /**
     * REG-336: a reference to a SATELLITE (Customer {@code satelliteOf} contacts::Organization) would label each record
     * with the satellite's own display field -- its code -- while the human name lives one hop away on the base record.
     * The satellite declares that hop itself: its one field referencing the base (the validator guarantees exactly one),
     * and that field's own displayField names what to show. No DSL keyword: this is derived from {@code satelliteOf}.
     * Published as {@code reference.labelVia = {field, endpointBase, targetIdField, displayField}} for the UI, which
     * follows it for a label only (search, sort and pickers' columns stay on the satellite) and falls back to the
     * satellite's own label when the base record cannot be read. Empty for anything that is not a satellite.
     */
    private static Optional<Map<String, Object>> labelVia(
            CompiledConcept target,
            Map<String, CompiledConcept> conceptsByName,
            List<CompiledContext> contexts
    ) {
        String satelliteOf = target.getSatelliteOf();
        if (satelliteOf == null || satelliteOf.isBlank()) {
            return Optional.empty();
        }
        for (CompiledField link : target.getFields()) {
            String linkTarget = link == null ? null : link.getReferenceTarget();
            if (linkTarget == null || !satelliteOf.trim().equalsIgnoreCase(linkTarget.trim())) {
                continue;
            }
            CompiledConcept base = conceptsByName.get(linkTarget.trim());
            if (base == null) {
                return Optional.empty();
            }
            String shown = firstExistingField(base, firstNonBlank(referenceDisplayField(link), inferReferenceDisplayField(base)));
            if (shown == null || shown.isBlank()) {
                return Optional.empty();
            }
            Map<String, Object> hop = new LinkedHashMap<>();
            hop.put("field", link.getName());
            hop.put("endpointBase", endpointBase(base, contexts));
            hop.put("targetIdField", idField(base).getName());
            hop.put("displayField", shown);
            return Optional.of(hop);
        }
        return Optional.empty();
    }

    private static String referenceDisplayField(CompiledField field) {
        return field.getReferenceSemantics() == null ? null : firstNonBlank(field.getReferenceSemantics().getDisplayField(), null);
    }

    private static String referenceDisplayTemplate(CompiledField field) {
        return field.getReferenceSemantics() == null ? null : firstNonBlank(field.getReferenceSemantics().getDisplayTemplate(), null);
    }

    private static String referenceDefaultFilter(CompiledField field) {
        return field.getReferenceSemantics() == null ? null : firstNonBlank(field.getReferenceSemantics().getDefaultFilter(), null);
    }

    private static List<String> effectiveReferenceSearchFields(
            CompiledField field,
            CompiledConcept target,
            String displayField
    ) {
        List<String> explicit = field.getReferenceSemantics() == null
                ? List.of()
                : field.getReferenceSemantics().getSearchFields();
        List<String> searchFields = existingFields(target, explicit);
        if (!searchFields.isEmpty()) {
            return searchFields;
        }
        // EDIT-18 (REAL_LIFT_PLAN_2026-09-03 package C2): a resolved selectorRef's search fields,
        // when referenceSemantics did not already declare its own (more specific wins).
        List<String> fromSelector = field.getPicker() == null ? List.of() : existingFields(target, field.getPicker().searchFields());
        if (!fromSelector.isEmpty()) {
            return fromSelector;
        }
        List<String> inferred = target.getFields().stream()
                .filter(candidate -> isFilterable(candidate) && !candidate.isId())
                .map(CompiledField::getName)
                .limit(3)
                .toList();
        if (!inferred.isEmpty()) {
            return inferred;
        }
        return List.of(displayField);
    }

    private static List<String> effectiveReferenceDisplayFields(
            CompiledField field,
            CompiledConcept target,
            String displayField,
            List<String> searchFields
    ) {
        List<String> previewFields = field.getReferenceSemantics() == null
                ? List.of()
                : field.getReferenceSemantics().getPreviewFields();
        List<String> explicitPreview = existingFields(target, previewFields);
        if (!explicitPreview.isEmpty()) {
            return explicitPreview;
        }
        // EDIT-18 (REAL_LIFT_PLAN_2026-09-03 package C2): a resolved selectorRef's display columns.
        List<String> fromSelector = field.getPicker() == null ? List.of() : existingFields(target, field.getPicker().displayFields());
        if (!fromSelector.isEmpty()) {
            return fromSelector;
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (displayField != null && !displayField.isBlank()) {
            out.add(displayField);
        }
        out.addAll(searchFields);
        if (out.isEmpty()) {
            out.add(idField(target).getName());
        }
        return List.copyOf(out);
    }

    private static List<String> effectiveReferencePickerColumns(
            CompiledField field,
            CompiledConcept target,
            List<String> displayFields
    ) {
        List<String> explicit = field.getReferenceSemantics() == null
                ? List.of()
                : field.getReferenceSemantics().getPickerColumns();
        List<String> pickerColumns = existingFields(target, explicit);
        return pickerColumns.isEmpty() ? displayFields : pickerColumns;
    }

    private static List<String> effectiveReferencePreviewFields(
            CompiledField field,
            CompiledConcept target,
            List<String> displayFields
    ) {
        List<String> explicit = field.getReferenceSemantics() == null
                ? List.of()
                : field.getReferenceSemantics().getPreviewFields();
        List<String> previewFields = existingFields(target, explicit);
        return previewFields.isEmpty() ? displayFields : previewFields;
    }

    /**
     * BOUNDARY_LIFT_PLAN_2026-09-02.md Wave 4 package 4.3 (B16) Step 1: translates {@code
     * picker.filter}'s grammar -- AND-composed {@code "field == 'literal'"} / {@code "field !=
     * 'literal'"} clauses, an optional {@code $row.} prefix on a field (a no-op naming the picker's
     * own target row, per the boundary's own example) and an optional {@code $root.<field>}
     * reference to {@code rootConcept} -- via the shared {@link PickerFilterGrammar} into the SAME
     * list-of-{@code {field, operator, value|rootRef}} shape {@link #parseDefaultFilterExpression}
     * already produces (wrapped in a one-element list) from {@code referenceSemantics.defaultFilter}'s
     * older colon/bare-equals grammar -- one target shape the client/server filtering pipeline
     * already consumes, two accepted authoring syntaxes. Silently returns an empty list for an
     * unparseable expression, a clause naming a field {@code target} does not declare, or a {@code
     * $root} reference a field {@code rootConcept} does not declare -- matching this path's own
     * precedent (a bad filter drops the whole filter, it does not fail compilation).
     */
    private static List<Map<String, Object>> parsePickerFilterClauses(
            String expression, CompiledConcept target, CompiledConcept rootConcept) {
        if (expression == null || expression.isBlank()) {
            return List.of();
        }
        List<PickerFilterGrammar.Clause> clauses;
        try {
            clauses = PickerFilterGrammar.parse(expression);
        } catch (PickerFilterGrammar.UnsupportedFilterException ignored) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (PickerFilterGrammar.Clause clause : clauses) {
            if (clause.field().isEmpty() || firstExistingField(target, clause.field()) == null) {
                return List.of();
            }
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("field", clause.field());
            map.put("operator", clause.operator() == PickerFilterGrammar.Operator.NEQ ? "ne" : "eq");
            if (clause.literal() instanceof PickerFilterGrammar.Literal.RootReference rootRef) {
                if (rootConcept == null || firstExistingField(rootConcept, rootRef.field()) == null) {
                    return List.of();
                }
                map.put("rootRef", rootRef.field());
            } else {
                map.put("value", ((PickerFilterGrammar.Literal.Value) clause.literal()).value());
            }
            out.add(map);
        }
        return List.copyOf(out);
    }

    private static Optional<Map<String, Object>> parseDefaultFilterExpression(String expression, CompiledConcept target) {
        if (expression == null || expression.isBlank()) {
            return Optional.empty();
        }
        String trimmed = expression.trim();
        String field;
        String operator;
        String value;
        String[] colonParts = trimmed.split(":", 3);
        if (colonParts.length == 3) {
            field = colonParts[0].trim();
            operator = colonParts[1].trim().toLowerCase(Locale.ROOT);
            value = colonParts[2].trim();
        } else {
            int equalsIndex = trimmed.indexOf('=');
            if (equalsIndex < 1) {
                return Optional.empty();
            }
            field = trimmed.substring(0, equalsIndex).trim();
            operator = "eq";
            value = trimmed.substring(equalsIndex + 1).trim();
        }
        if (!List.of("eq", "ne", "contains").contains(operator)) {
            return Optional.empty();
        }
        if (firstExistingField(target, field) == null) {
            return Optional.empty();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("field", field);
        out.put("operator", operator);
        out.put("value", value);
        return Optional.of(out);
    }

    private static List<String> existingFields(CompiledConcept concept, List<String> names) {
        if (names == null || names.isEmpty()) {
            return List.of();
        }
        Set<String> existing = concept.getFields().stream()
                .map(CompiledField::getName)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        List<String> out = new ArrayList<>();
        for (String name : names) {
            if (name != null && existing.contains(name)) {
                out.add(name);
            }
        }
        return List.copyOf(out);
    }

    private static String firstExistingField(CompiledConcept concept, String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        for (CompiledField field : concept.getFields()) {
            if (field.getName().equals(name)) {
                return field.getName();
            }
        }
        return null;
    }

    /** One definition with the runtime's label-only lookup ({@code GET /api/concepts/_labels}): see ReferenceLabelSpec. */
    private static String inferReferenceDisplayField(CompiledConcept target) {
        return com.npdev.dsl.v1.compiled.ReferenceLabelSpec.inferDisplayField(target);
    }

    /** Purely a guard against a pathological/self-referential schema hanging generation -- not a
     *  semantic limit on how deep an author can legitimately nest object/array fields. */
    private static final int MAX_SCHEMA_NESTING_DEPTH = 5;

    private static Map<String, Object> buildItemsSchemaNode(CompiledSchema items) {
        return buildItemsSchemaNode(items, 0);
    }

    /**
     * Recursively mirrors a nested object/array field's full shape into the manifest, the same
     * way a top-level field does (objectSchema/itemsSchema) -- so a property that is itself an
     * object or an array gets its OWN nested objectSchema/itemsSchema instead of a flat
     * {@code {"type": "object"}} the renderer can't actually edit past one level.
     */
    private static Map<String, Object> buildItemsSchemaNode(CompiledSchema items, int depth) {
        Map<String, Object> node = new LinkedHashMap<>();
        String type = items.getType() != null ? items.getType() : "object";
        node.put("type", type);
        Map<String, Object> propsNode = new LinkedHashMap<>();
        for (Map.Entry<String, CompiledSchema> entry : items.getProperties().entrySet()) {
            propsNode.put(entry.getKey(), buildNestedPropertyNode(entry.getValue(), depth));
        }
        node.put("properties", propsNode);
        if ("enum".equals(type)) {
            node.put("enumValues", items.getEnumValues() == null ? List.of() : items.getEnumValues());
        }
        if ("array".equals(type) && items.getItems() != null && depth < MAX_SCHEMA_NESTING_DEPTH) {
            node.put("items", buildItemsSchemaNode(items.getItems(), depth + 1));
        }
        return node;
    }

    private static Map<String, Object> buildNestedPropertyNode(CompiledSchema propertySchema, int depth) {
        String propType = propertySchema.getType() != null ? propertySchema.getType() : "string";
        Map<String, Object> propNode = new LinkedHashMap<>();
        propNode.put("type", propType);
        if (depth >= MAX_SCHEMA_NESTING_DEPTH) {
            return propNode;
        }
        if ("object".equals(propType) && !propertySchema.getProperties().isEmpty()) {
            propNode.put("objectSchema", buildItemsSchemaNode(propertySchema, depth + 1));
        } else if ("array".equals(propType) && propertySchema.getItems() != null
                && !propertySchema.getItems().getProperties().isEmpty()) {
            propNode.put("itemsSchema", buildItemsSchemaNode(propertySchema.getItems(), depth + 1));
        }
        return propNode;
    }

    /**
     * The author's help text for a field: {@code ui.description} ONLY; "" when none. The field's own top-level
     * {@code description} is a developer note (owner 2026-12-09) and is never shown to the person filling the form.
     */
    static String fieldHelpText(CompiledField field) {
        String fromUi = field.getUi() == null ? null : field.getUi().getDescription();
        return firstNonBlank(fromUi, "");
    }

    /** The author's placeholder for a form input: {@code ui.placeholder}; "" when none. Model text, shown as written. */
    static String fieldPlaceholderText(CompiledField field) {
        String fromUi = field.getUi() == null ? null : field.getUi().getPlaceholder();
        return firstNonBlank(fromUi, "");
    }

    private static String firstNonBlank(String first, String fallback) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        return fallback;
    }

    private static String pluralize(String value) {
        if (value == null || value.isBlank()) {
            return "Records";
        }
        // REG-270: one shared English rule (also used for the REST collection name).
        return com.npdev.dsl.v1.compiled.EnglishPlurals.pluralize(value.trim());
    }

    private static String humanize(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        return com.npdev.dsl.v1.compiled.DisplayLabels.humanize(value);
    }

    private static String uncap(String value) {
        if (value == null || value.isBlank()) {
            return value;
        }
        return Character.toLowerCase(value.charAt(0)) + value.substring(1);
    }

    private static String toSnake(String value) {
        return SqlIdentifierSupport.toSnake(value);
    }

    private static String javaString(String value) {
        if (value == null) {
            return "";
        }
        return value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"");
    }


    private static String enumName(CompiledConcept concept, CompiledField field) {
        if (field == null || !"enum".equals(manifestType(field))) {
            return "";
        }
        String conceptName = concept == null || concept.getName() == null ? "" : concept.getName().trim();
        String fieldName = field.getName() == null ? "" : field.getName().trim();
        if (conceptName.isBlank() || fieldName.isBlank()) {
            return "";
        }
        return conceptName + fieldName.substring(0, 1).toUpperCase(Locale.ROOT) + fieldName.substring(1);
    }

    private static List<Map<String, Object>> enumOptionsManifest(CompiledField field) {
        if (field == null || field.getEnumValues() == null || field.getEnumValues().isEmpty()) {
            return List.of();
        }

        List<Map<String, Object>> out = new ArrayList<>();
        if (field.getEnumOptions() != null && !field.getEnumOptions().isEmpty()) {
            List<CompiledEnumOption> options = new ArrayList<>(field.getEnumOptions());
            options.sort(Comparator
                    .comparing((CompiledEnumOption option) -> option.getOrder() == null ? Integer.MAX_VALUE : option.getOrder())
                    .thenComparing(option -> option.getValue() == null ? "" : option.getValue(), String.CASE_INSENSITIVE_ORDER));
            for (CompiledEnumOption option : options) {
                if (option == null || option.getValue() == null || option.getValue().isBlank()) {
                    continue;
                }
                Map<String, Object> node = new LinkedHashMap<>();
                node.put("value", option.getValue());
                node.put("label", enumLabel(option.getValue(), option.getLabel()));
                node.put("order", option.getOrder());
                node.put("group", firstNonBlank(option.getGroup(), ""));
                node.put("default", option.isDefaultValue());
                node.put("deprecated", option.isDeprecated());
                node.put("iconHint", firstNonBlank(option.getIconHint(), ""));
                node.put("badgeHint", firstNonBlank(option.getBadgeHint(), ""));
                node.put("description", firstNonBlank(option.getDescription(), ""));
                out.add(node);
            }
            return List.copyOf(out);
        }

        for (String value : field.getEnumValues()) {
            if (value == null || value.isBlank()) {
                continue;
            }
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("value", value);
            node.put("label", humanize(value));
            node.put("order", null);
            node.put("group", "");
            node.put("default", false);
            node.put("deprecated", false);
            node.put("iconHint", "");
            node.put("badgeHint", "");
            node.put("description", "");
            out.add(node);
        }
        return List.copyOf(out);
    }

    private static String enumLabel(String value, String explicitLabel) {
        if (explicitLabel != null && !explicitLabel.isBlank()) {
            return explicitLabel.trim();
        }
        return humanize(value);
    }

    private static String defaultEnumValue(CompiledField field) {
        if (field == null || field.getEnumValues() == null || field.getEnumValues().isEmpty()) {
            return "";
        }
        if (field.getEnumOptions() != null) {
            for (CompiledEnumOption option : field.getEnumOptions()) {
                if (option != null && option.isDefaultValue()
                        && option.getValue() != null
                        && !option.getValue().isBlank()) {
                    return option.getValue();
                }
            }
        }
        return "";
    }

    private static String enumValuesJava(CompiledField field) {
        if (field.getEnumValues() == null || field.getEnumValues().isEmpty()) {
            return "java.util.List.of()";
        }
        List<String> values = field.getEnumValues().stream()
                .map(value -> "\"" + javaString(value) + "\"")
                .toList();
        return "java.util.List.of(" + String.join(", ", values) + ")";
    }
}
