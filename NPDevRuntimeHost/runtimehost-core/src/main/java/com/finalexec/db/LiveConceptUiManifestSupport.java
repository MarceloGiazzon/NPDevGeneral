package com.finalexec.db;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledContext;
import com.npdev.dsl.v1.compiled.CompiledDocument;
import com.npdev.dsl.v1.compiled.CompiledEnumOption;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledFieldAccess;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledPresentationMetadata;
import com.npdev.dsl.v1.compiled.CompiledSchema;
import com.npdev.dsl.v1.compiled.FieldWidgetDefaults;
import com.npdev.dsl.v1.compiled.SqlIdentifierSupport;
import com.npdev.dsl.v1.settings.NpdevSettings;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * REG-244 Phase 4D: adds a manifest node for a brand-new, live-provisioned concept to the served
 * {@code generated-ui-manifest.json}, so the generic business UI can render its
 * list/create/display/update/delete screens with no regenerate/rebuild/restart.
 *
 * <p><b>The file itself is never written.</b> It is one of the signed generated files
 * ({@code StrictExecutionValidator} hashes the whole tree at start-up), so rewriting it made the app
 * refuse to start again; and a restart boots the old model, which knows nothing of the addition.
 * The additions are kept in memory and merged into the file's content each time it is served
 * ({@link #served}).
 *
 * <p>Deliberately a MIRROR of (not a shared call with, and not a full port of) {@code
 * BusinessUiEmitter.manifestJson}'s per-concept node loop -- that class lives in {@code
 * NPDevGenerator}, a build-time-only Gradle project RuntimeHost does not depend on at runtime.
 * Rebuilding the WHOLE manifest at reload time is deliberately avoided too: {@code manifestJson}
 * re-resolves every EXISTING concept through a {@code SettingResolver} (field-widget cascade) and
 * pack {@code extensionFieldOrigins}, neither of which has a live equivalent anywhere in
 * RuntimeHost today -- doing so would silently drop cascade overrides/extension attribution for
 * every concept already in the manifest, not just the new one. So this class only ever builds and
 * appends ONE node per newly-provisioned concept, leaving every existing node untouched.
 *
 * <p>Only ever called with concept names that already appear in {@link
 * NewConceptSchemaProvisioner.Result#provisioned()} -- i.e. concepts that genuinely have a live
 * table (REG-245). That guarantee is exactly what let this class originally skip {@code
 * manifestJson}'s largest dependency, reference-field metadata ({@code referenceMetadata} and its
 * helpers, ~500 lines): before Wave 6.3, {@link NewConceptSchemaProvisioner#outOfScopeReason}
 * refused any concept with a reference field before it could ever reach 4B's provisioning.
 *
 * <p><b>Wave 6.3 (NPDEV_FEATURE_PLAN_2026-09-24.md)</b> widened that scope to a reference targeting
 * an ALREADY-EXISTING concept, so {@link #fieldNodes} now emits a {@code reference} node for one --
 * deliberately a MINIMAL subset of {@code BusinessUiEmitter}'s ~500-line version, not a port of it:
 * {@code targetConcept}/{@code targetIdField}/{@code endpointBase}/{@code displayField} only, which
 * is everything {@code business-ui-app.mustache}'s lookup control (@code createLookupInput},
 * {@code loadReferenceLabel}, {@code openPickerDialog}) actually requires to render and resolve a
 * working picker -- confirmed by reading those functions, not assumed: every OTHER reference
 * property they read (@code displayFields}, {@code searchFields}, {@code pickerColumns}, {@code via},
 * {@code defaultFilterExpression}, ...) already falls back safely to {@code displayField}/{@code
 * targetIdField} or an empty list when absent. A live-provisioned reference field is therefore a
 * working, if plain, lookup -- one search-by-id-or-default-filter picker, not the richer
 * search-fields/columns/filter-expression a REGENERATED app can declare. Widening this further (a
 * declared {@code picker}/{@code referenceSemantics} on the live field) is real future work, not
 * silently claimed here.
 */
@Component
public final class LiveConceptUiManifestSupport {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final int MAX_SCHEMA_NESTING_DEPTH = 5;

    private final Set<String> liveConcepts = new LinkedHashSet<>();
    private final Set<LiveFieldDiff.AddedField> liveFields = new LinkedHashSet<>();
    private CompiledModel model;

    /** {@code failed} maps a concept name to why it got no manifest node -- an unreadable manifest
     *  file, or a concept not found in {@code newModel}. A concept already served (a repeated
     *  reload) counts as {@code refreshed}, not failed -- same idempotency posture as {@link
     *  NewConceptSchemaProvisioner}'s own {@code IF NOT EXISTS} DDL: the postcondition ("this
     *  concept has a manifest node") already holds, so calling it a failure would be misleading. */
    public record Result(List<String> refreshed, Map<String, String> failed) {
    }

    /** The model the app now runs: later additions, labels and widgets are built from it. */
    public synchronized void modelReloaded(CompiledModel newModel) {
        this.model = newModel;
    }

    public synchronized Result refresh(Path manifestFile, CompiledModel newModel, List<String> provisionedConceptNames) {
        if (provisionedConceptNames == null || provisionedConceptNames.isEmpty()) {
            return new Result(List.of(), Map.of());
        }
        modelReloaded(newModel);
        Map<String, Object> root;
        try {
            root = servedRoot(Files.readAllBytes(manifestFile));
        } catch (IOException failure) {
            String reason = "could not read existing manifest at " + manifestFile + ": " + failure.getMessage();
            Map<String, String> failed = new LinkedHashMap<>();
            for (String name : provisionedConceptNames) {
                failed.put(name, reason);
            }
            return new Result(List.of(), Map.copyOf(failed));
        }
        Result result = mergeConcepts(root, newModel, provisionedConceptNames);
        liveConcepts.addAll(result.refreshed());
        return result;
    }

    /**
     * LIVE-1: adds the manifest field node (and, when it shows by default, the list column) for
     * each NEW field a reload added to a concept that ALREADY has a manifest node -- the existing-
     * concept twin of {@link #refresh}. Same additive-only discipline: every existing field node and
     * every other part of the node stays untouched (a full rebuild would drop the
     * widget-cascade/extension attribution a live process cannot recompute, see the class javadoc),
     * and a field already present counts as refreshed (a repeated reload is a no-op, not a failure).
     * {@code failed} maps {@code Concept.field} to why it was not added (no manifest node for the
     * concept, concept/field missing from the model, unreadable manifest).
     */
    public synchronized Result refreshFields(Path manifestFile, CompiledModel newModel, List<LiveFieldDiff.AddedField> added) {
        if (added == null || added.isEmpty()) {
            return new Result(List.of(), Map.of());
        }
        modelReloaded(newModel);
        Map<String, Object> root;
        try {
            root = servedRoot(Files.readAllBytes(manifestFile));
        } catch (IOException failure) {
            String reason = "could not read existing manifest at " + manifestFile + ": " + failure.getMessage();
            Map<String, String> failed = new LinkedHashMap<>();
            for (LiveFieldDiff.AddedField field : added) {
                failed.put(field.label(), reason);
            }
            return new Result(List.of(), Map.copyOf(failed));
        }
        Result result = mergeFields(root, newModel, added);
        for (LiveFieldDiff.AddedField field : added) {
            if (result.refreshed().contains(field.label())) {
                liveFields.add(field);
            }
        }
        return result;
    }

    /** The manifest file's bytes with what live reloads added; the same array when they added nothing
     *  or the file cannot be read as a manifest. */
    public synchronized byte[] served(byte[] onDisk) {
        if (liveConcepts.isEmpty() && liveFields.isEmpty()) {
            return onDisk;
        }
        try {
            return OBJECT_MAPPER.writeValueAsBytes(servedRoot(onDisk));
        } catch (IOException unreadable) {
            return onDisk;
        }
    }

    private Map<String, Object> servedRoot(byte[] onDisk) throws IOException {
        Map<String, Object> root = OBJECT_MAPPER.readValue(onDisk, new TypeReference<LinkedHashMap<String, Object>>() {
        });
        mergeConcepts(root, model, List.copyOf(liveConcepts));
        mergeFields(root, model, List.copyOf(liveFields));
        return root;
    }

    @SuppressWarnings("unchecked")
    private static Result mergeConcepts(Map<String, Object> root, CompiledModel newModel, List<String> names) {
        List<String> refreshed = new ArrayList<>();
        Map<String, String> failed = new LinkedHashMap<>();
        if (names.isEmpty()) {
            return new Result(List.of(), Map.of());
        }
        Object conceptsRaw = root.get("concepts");
        List<Map<String, Object>> concepts = conceptsRaw instanceof List
                ? (List<Map<String, Object>>) (List<?>) conceptsRaw
                : new ArrayList<>();
        root.put("concepts", concepts);

        Set<String> existingConceptNames = new LinkedHashSet<>();
        for (Map<String, Object> node : concepts) {
            Object name = node.get("conceptName");
            if (name != null) {
                existingConceptNames.add(String.valueOf(name));
            }
        }

        Map<String, CompiledConcept> byName = new LinkedHashMap<>();
        for (CompiledConcept concept : newModel.getConcepts()) {
            byName.put(concept.getName(), concept);
        }

        Object defaultGuidePageRaw = root.get("defaultGuidePage");
        String defaultGuidePage = defaultGuidePageRaw == null ? "" : String.valueOf(defaultGuidePageRaw);
        List<CompiledContext> contexts = newModel.getContexts();
        for (String name : names) {
            if (existingConceptNames.contains(name)) {
                refreshed.add(name);
                continue;
            }
            CompiledConcept concept = byName.get(name);
            if (concept == null) {
                failed.put(name, "concept not found in the reloaded model");
                continue;
            }
            concepts.add(conceptNode(concept, newModel, contexts, defaultGuidePage));
            refreshed.add(name);
        }
        return new Result(List.copyOf(refreshed), Map.copyOf(failed));
    }

    @SuppressWarnings("unchecked")
    private static Result mergeFields(Map<String, Object> root, CompiledModel newModel, List<LiveFieldDiff.AddedField> added) {
        List<String> refreshed = new ArrayList<>();
        Map<String, String> failed = new LinkedHashMap<>();
        if (added.isEmpty()) {
            return new Result(List.of(), Map.of());
        }
        Object conceptsRaw = root.get("concepts");
        List<Map<String, Object>> nodes = conceptsRaw instanceof List
                ? (List<Map<String, Object>>) (List<?>) conceptsRaw : new ArrayList<>();
        List<CompiledContext> contexts = newModel.getContexts();
        for (LiveFieldDiff.AddedField addedField : added) {
            Map<String, Object> node = null;
            for (Map<String, Object> candidate : nodes) {
                if (addedField.concept().equals(String.valueOf(candidate.get("conceptName")))) {
                    node = candidate;
                    break;
                }
            }
            CompiledConcept concept = newModel.findConcept(addedField.concept()).orElse(null);
            CompiledField field = null;
            if (concept != null) {
                for (CompiledField candidate : concept.getFields()) {
                    if (addedField.field().equals(candidate.getName())) {
                        field = candidate;
                        break;
                    }
                }
            }
            if (node == null) {
                failed.put(addedField.label(), "the concept has no node in the served UI manifest");
                continue;
            }
            if (field == null) {
                failed.put(addedField.label(), "concept or field not found in the reloaded model");
                continue;
            }
            Object fieldsRaw = node.get("fields");
            List<Map<String, Object>> fieldNodes = fieldsRaw instanceof List
                    ? (List<Map<String, Object>>) (List<?>) fieldsRaw : new ArrayList<>();
            node.put("fields", fieldNodes);
            boolean present = false;
            for (Map<String, Object> existing : fieldNodes) {
                if (addedField.field().equals(String.valueOf(existing.get("name")))) {
                    present = true;
                    break;
                }
            }
            if (present) {
                refreshed.add(addedField.label());
                continue;
            }
            for (Map<String, Object> built : fieldNodes(concept, newModel, contexts)) {
                if (addedField.field().equals(String.valueOf(built.get("name")))) {
                    fieldNodes.add(built);
                    break;
                }
            }
            if (isShowInUi(field) && node.get("list") instanceof Map<?, ?> listRaw) {
                Map<String, Object> list = (Map<String, Object>) listRaw;
                Object columnsRaw = list.get("columns");
                List<Object> columns = columnsRaw instanceof List ? new ArrayList<>((List<Object>) columnsRaw) : new ArrayList<>();
                if (!columns.contains(field.getName())) {
                    columns.add(field.getName());
                }
                list.put("columns", columns);
            }
            refreshed.add(addedField.label());
        }
        return new Result(List.copyOf(refreshed), Map.copyOf(failed));
    }

    private static Map<String, Object> conceptNode(
            CompiledConcept concept, CompiledModel model, List<CompiledContext> contexts, String defaultGuidePage
    ) {
        CompiledField idField = idField(concept);
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("conceptName", concept.getName());
        node.put("displayName", displayName(concept));
        node.put("admin", false);
        node.put("route", "/" + SqlIdentifierSupport.restCollectionName(concept, contexts));
        node.put("tableName", SqlIdentifierSupport.tableName(concept));
        node.put("idField", idField.getName());
        node.put("endpointBase", SqlIdentifierSupport.conceptEndpointBase(concept, contexts));
        node.put("formColumns", formColumns(concept));
        node.put("displayMode", displayMode(concept));
        node.put("formPresentation", formPresentation(concept));
        if (concept.getUi() != null && Boolean.FALSE.equals(concept.getUi().getSelectionTools())) {
            node.put("selectionTools", false);
        }
        node.put("frameMode", NpdevSettings.UI_FRAME_MODE.defaultValue());
        node.put("guidePage", defaultGuidePage);
        node.put("fields", fieldNodes(concept, model, contexts));
        node.put("list", listNode(concept, idField));
        node.put("documents", documentNodes(model, concept.getName()));
        Map<String, Object> actions = new LinkedHashMap<>();
        actions.put("list", true);
        actions.put("create", true);
        actions.put("display", true);
        actions.put("update", true);
        actions.put("delete", true);
        node.put("actions", actions);
        return node;
    }

    private static CompiledField idField(CompiledConcept concept) {
        for (CompiledField field : concept.getFields()) {
            if (field.isId()) {
                return field;
            }
        }
        throw new IllegalStateException("Concept " + concept.getName() + " must have exactly one id field.");
    }

    private static List<Map<String, Object>> documentNodes(CompiledModel model, String conceptName) {
        List<Map<String, Object>> documents = new ArrayList<>();
        for (CompiledDocument document : model.getDocuments()) {
            if (!conceptName.equals(document.concept())) {
                continue;
            }
            Map<String, Object> documentNode = new LinkedHashMap<>();
            documentNode.put("name", document.name());
            documentNode.put("title", document.title() == null || document.title().isBlank()
                    ? document.name() : document.title());
            if (document.listReport()) {
                documentNode.put("kind", document.kind()); // REP-1: same node the generated manifest carries
            }
            documents.add(documentNode);
        }
        return documents;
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

    private static String formPresentation(CompiledConcept concept) {
        CompiledPresentationMetadata ui = concept.getUi();
        String value = ui == null ? null : ui.getFormPresentation();
        return "modal".equals(value) ? "modal" : "standard";
    }

    private static Map<String, Object> listNode(CompiledConcept concept, CompiledField idField) {
        List<String> columns = new ArrayList<>();
        for (CompiledField field : concept.getFieldsInDeclaredOrder()) {
            if (isShowInUi(field)) {
                columns.add(field.getName());
            }
        }
        Map<String, Object> sort = new LinkedHashMap<>();
        sort.put("field", idField.getName());
        sort.put("direction", "asc");

        Map<String, Object> list = new LinkedHashMap<>();
        list.put("columns", columns);
        list.put("defaultSort", sort);
        list.put("pageSize", 20);
        list.put("maxPageSize", 100);
        list.put("filterMode", "bounded-in-memory-v1");
        return list;
    }

    private static List<Map<String, Object>> fieldNodes(
            CompiledConcept concept, CompiledModel model, List<CompiledContext> contexts
    ) {
        List<Map<String, Object>> fields = new ArrayList<>();
        for (CompiledField field : concept.getFieldsInDeclaredOrder()) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("name", field.getName());
            node.put("concept", concept.getName());
            // No live extensionFieldOrigins to attribute a pack-added field to -- a brand-new
            // concept has no such provenance to report yet.
            node.put("extensionSource", "");
            node.put("label", fieldLabel(field));
            node.put("columnName", SqlIdentifierSupport.toSnake(field.getName()));
            node.put("type", manifestType(field));
            node.put("required", field.isRequired());
            // as the generated manifest (BusinessUiEmitter): the screen offers no in-cell editing of a secret
            if (field.isSensitive()) {
                node.put("sensitive", true);
            }
            node.put("id", field.isId());
            node.put("readOnly", field.isId());
            node.put("sortable", isSortable(field));
            node.put("filterable", isFilterable(field));
            CompiledFieldAccess access = field.getAccess();
            node.put("accessReadScoped", access != null && access.getRead() != null);
            node.put("accessWriteScoped", access != null && access.getWrite() != null);
            node.put("showInDefaultWebUi", isShowInUi(field));
            node.put("tab", firstNonBlank(fieldUiString(field, CompiledPresentationMetadata::getTab), ""));
            node.put("column", fieldUiInt(field, CompiledPresentationMetadata::getColumn));
            node.put("columnSpan", fieldUiIntOr(field, CompiledPresentationMetadata::getColumnSpan, 1));
            node.put("visibleWhen", firstNonBlank(fieldUiString(field, CompiledPresentationMetadata::getVisibleWhen), ""));
            node.put("enabledWhen", firstNonBlank(fieldUiString(field, CompiledPresentationMetadata::getEnabledWhen), ""));
            node.put("readonlyWhen", firstNonBlank(fieldUiString(field, CompiledPresentationMetadata::getReadonlyWhen), ""));
            node.put("requiredWhen", firstNonBlank(fieldUiString(field, CompiledPresentationMetadata::getRequiredWhen), ""));
            if ("array".equals(manifestType(field))) {
                CompiledSchema schema = field.getSchema();
                if (schema != null && schema.getItems() != null
                        && (!schema.getItems().getProperties().isEmpty() || "enum".equals(schema.getItems().getType()))) {
                    node.put("itemsSchema", buildItemsSchemaNode(schema.getItems(), 0));
                }
            } else if ("object".equals(manifestType(field))) {
                CompiledSchema schema = field.getSchema();
                if (schema != null && !schema.getProperties().isEmpty()) {
                    node.put("objectSchema", buildItemsSchemaNode(schema, 0));
                }
            }
            // Wave 6.3: a reference field IS possible now (see class javadoc) -- referenceNode
            // resolves it (null for any non-reference field, or one outOfScopeReason would have
            // already refused, so this always resolves when non-null).
            Map<String, Object> referenceNode = referenceNode(field, model, contexts);
            if (referenceNode != null) {
                node.put("reference", referenceNode);
            }
            node.put("widget", widget(field, referenceNode != null));
            node.put("customWidgetRef", firstNonBlank(field.getUi() == null ? null : field.getUi().getCustomWidgetRef(), ""));
            node.put("enumValues", field.getEnumValues());
            node.put("enumOptions", enumOptionsManifest(field));
            node.put("enumName", enumName(concept, field));
            node.put("defaultEnumValue", defaultEnumValue(field));
            if ("file".equals(manifestType(field)) && field.getFile() != null) {
                node.put("fileContentTypes", field.getFile().contentTypes());
                node.put("fileMaxSizeBytes", field.getFile().maxSizeBytes());
                node.put("fileMultiple", field.getFile().multiple());
            }
            fields.add(node);
        }
        return fields;
    }

    static String widget(CompiledField field, boolean isReference) {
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
     * Wave 6.3: {@code null} for a non-reference field. For a reference field, a MINIMAL {@code
     * reference} node -- see this class's own javadoc for exactly which four keys and why they are
     * enough for a working (if plain) lookup. {@code outOfScopeReason} already proved the target
     * resolves in {@code model} before this concept could reach {@link #refresh} at all, so {@code
     * findConcept} here is never expected to come back empty -- if it somehow did (a model mutated
     * between provisioning and this call), this field is skipped as non-reference rather than
     * thrown, since a missing lookup on one field must not fail the whole concept's manifest node.
     */
    private static Map<String, Object> referenceNode(
            CompiledField field, CompiledModel model, List<CompiledContext> contexts
    ) {
        String target = field.getReferenceTarget();
        if (target == null || target.isBlank()) {
            return null;
        }
        CompiledConcept targetConcept = model.findConcept(target).orElse(null);
        if (targetConcept == null) {
            return null;
        }
        String targetIdField = idField(targetConcept).getName();
        Map<String, Object> reference = new LinkedHashMap<>();
        reference.put("targetConcept", targetConcept.getName());
        reference.put("targetIdField", targetIdField);
        reference.put("endpointBase", SqlIdentifierSupport.conceptEndpointBase(targetConcept, contexts));
        reference.put("displayField", targetIdField);
        return reference;
    }

    private static String fieldUiString(CompiledField field, Function<CompiledPresentationMetadata, String> accessor) {
        CompiledPresentationMetadata ui = field.getUi();
        return ui == null ? null : accessor.apply(ui);
    }

    private static Integer fieldUiInt(CompiledField field, Function<CompiledPresentationMetadata, Integer> accessor) {
        return fieldUiIntOr(field, accessor, null);
    }

    private static Integer fieldUiIntOr(
            CompiledField field, Function<CompiledPresentationMetadata, Integer> accessor, Integer fallback
    ) {
        CompiledPresentationMetadata ui = field.getUi();
        Integer value = ui == null ? null : accessor.apply(ui);
        return value == null ? fallback : value;
    }

    static String fieldLabel(CompiledField field) {
        CompiledPresentationMetadata ui = field.getUi();
        String label = ui == null ? null : ui.getLabel();
        return label == null || label.isBlank() ? humanize(field.getName()) : label.trim();
    }

    static String manifestType(CompiledField field) {
        String type = field.getDslType();
        if (type == null || type.isBlank()) {
            return "string";
        }
        return type.trim().toLowerCase(Locale.ROOT);
    }

    static boolean isSortable(CompiledField field) {
        return !List.of("object", "array", "file").contains(manifestType(field));
    }

    static boolean isFilterable(CompiledField field) {
        String type = manifestType(field);
        return "string".equals(type) || "enum".equals(type);
    }

    static boolean isShowInUi(CompiledField field) {
        CompiledPresentationMetadata ui = field.getUi();
        if (ui != null) {
            Boolean explicit = ui.getShowInDefaultWebUi();
            if (explicit != null) {
                return explicit;
            }
        }
        String type = manifestType(field);
        return !"array".equals(type) && !"object".equals(type);
    }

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
                        && option.getValue() != null && !option.getValue().isBlank()) {
                    return option.getValue();
                }
            }
        }
        return "";
    }

    private static String displayName(CompiledConcept concept) {
        CompiledPresentationMetadata ui = concept.getUi();
        String label = ui == null ? null : ui.getLabel();
        if (label != null && !label.isBlank()) {
            return label.trim();
        }
        return pluralize(displayBaseName(concept.getName()));
    }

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

    private static String firstNonBlank(String first, String fallback) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        return fallback;
    }
}
