package com.npdev.dsl.v1.validation;

import com.npdev.dsl.v1.ast.CapabilityAst;
import com.npdev.dsl.v1.ast.ConceptAccessAst;
import com.npdev.dsl.v1.ast.PublicReadAst;
import com.npdev.dsl.v1.ast.RollupAst;
import com.npdev.dsl.v1.ast.CapabilityOperationAst;
import com.npdev.dsl.v1.ast.DomainTypeAst;
import com.npdev.dsl.v1.ast.CapabilityPolicyAst;
import com.npdev.dsl.v1.ast.ConceptAst;
import com.npdev.dsl.v1.ast.EventAst;
import com.npdev.dsl.v1.ast.EventPayloadAst;
import com.npdev.dsl.v1.ast.ExternalAiAst;
import com.npdev.dsl.v1.ast.EnumOptionAst;
import com.npdev.dsl.v1.ast.FieldAccessAst;
import com.npdev.dsl.v1.ast.FieldAst;
import com.npdev.dsl.v1.ast.FlowAst;
import com.npdev.dsl.v1.ast.FlowScheduleAst;
import com.npdev.dsl.v1.ast.InvariantAst;
import com.npdev.dsl.v1.ast.LifecycleAst;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.ast.AggregateAst;
import com.npdev.dsl.v1.ast.AggregateCollectionAst;
import com.npdev.dsl.v1.ast.AutoPanelAst;
import com.npdev.dsl.v1.ast.AutoPanelComputedAst;
import com.npdev.dsl.v1.ast.AutoPanelSurfaceAst;
import com.npdev.dsl.v1.ast.SelectorAst;
import com.npdev.dsl.v1.ast.GuidePageAst;
import com.npdev.dsl.v1.expr.ComputedExpression;
import com.npdev.dsl.v1.expr.UserReferences;
import com.npdev.dsl.v1.ast.GuidePageGadgetAst;
import com.npdev.dsl.v1.compiled.FieldWidgetDefaults;
import com.npdev.dsl.v1.compiled.GuidePageDefaults;
import com.npdev.dsl.v1.ast.PanelActionAst;
import com.npdev.dsl.v1.ast.PanelAst;
import com.npdev.dsl.v1.ast.PanelDataSourceAst;
import com.npdev.dsl.v1.ast.PresentationMetadataAst;
import com.npdev.dsl.v1.ast.QueryParameterAst;
import com.npdev.dsl.v1.ast.QueryAst;
import com.npdev.dsl.v1.ast.ReferenceSemanticsAst;
import com.npdev.dsl.v1.ast.TruthLevel;
import com.npdev.dsl.v1.ast.SchemaAst;
import com.npdev.dsl.v1.ast.StateMachineStateAst;
import com.npdev.dsl.v1.ast.StateTransitionAst;
import com.npdev.dsl.v1.ast.StepAst;
import com.npdev.dsl.v1.compiled.SqlIdentifierSupport;
import com.npdev.dsl.v1.resolution.ModelResolutionException;
import com.npdev.dsl.v1.resolution.ModelResolver;
import com.npdev.dsl.v1.resolution.ResolvedModel;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.npdev.dsl.v1.validation.SemanticValidator.normalize;
import static com.npdev.dsl.v1.validation.SemanticValidator.hasText;
import static com.npdev.dsl.v1.validation.ExpressionValidation.FORBIDDEN_TECH_KEYWORDS;
import static com.npdev.dsl.v1.validation.PackValidation.validateCapabilityPolicy;
import static com.npdev.dsl.v1.validation.FieldValueValidation.validateObjectFieldSchema;
import static com.npdev.dsl.v1.validation.FieldValueValidation.validateArrayFieldSchema;
import static com.npdev.dsl.v1.validation.FieldValueValidation.validateDecimalFieldSchema;
import static com.npdev.dsl.v1.validation.FieldValueValidation.validateFieldValueBehavior;
import static com.npdev.dsl.v1.validation.FieldValueValidation.validateFieldValueBehaviorGraph;
import static com.npdev.dsl.v1.validation.FieldValueValidation.areCompatibleTypes;
import static com.npdev.dsl.v1.validation.ReferenceValidation.validateScalarReferenceLookupMetadata;
import static com.npdev.dsl.v1.validation.ReferenceValidation.validateReferenceSemantics;
import static com.npdev.dsl.v1.validation.ReferenceValidation.validateBondTruthEdge;
import static com.npdev.dsl.v1.validation.ReferenceValidation.validateReferenceFieldHint;
import static com.npdev.dsl.v1.validation.LifecycleValidation.validateLifecycle;

/**
 * Semantic validation for concept/field/entity structure: field type + domain-type compatibility,
 * inheritance, lifecycle state machines (delegated to {@link LifecycleValidation}), access rules,
 * invariants, reference/bond semantics (delegated to {@link ReferenceValidation}), and field
 * value-behavior expressions (delegated to {@link FieldValueValidation}).
 *
 * <p>Split out of {@code SemanticValidator} (T1.15); see that class for the orchestration entry
 * point. This class also owns the small shared infrastructure ({@link EffectiveEntity},
 * {@link #resolveEffective}, {@link #indexEntities}, {@link #KNOWN_TYPES},
 * {@link #BUILTIN_CAPABILITIES}, {@link #toFieldShape}) used by more than one section.
 */
final class ConceptValidation {

    private ConceptValidation() {
    }

    static final Set<String> KNOWN_TYPES = Set.of(
            "string",
            "uuid",
            "int",
            "integer",
            "long",
            "decimal",
            "boolean",
            "date",
            "datetime",
            "enum",
            "reference",
            "object",
            "array",
            "file"
    );

    static final Set<String> BUILTIN_CAPABILITIES =
            Set.of("eventbus", "persistence", "invariantengine",
                    "persistencecapability", "messagingcapability", "emailcapability",
                    "fiscalcapability", "signaturecapability");

    private static final Pattern FIELD_MATCHES_PATTERN =
            Pattern.compile("^\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\.matches\\s*\\(.*\\)\\s*$");
    private static final Pattern FIELD_COMPARISON_PATTERN =
            Pattern.compile("^\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*(==|!=|>=|<=|>|<)\\s*.+$");
    private static final Pattern FIELD_UNIQUE_BY_PATTERN =
            Pattern.compile("^\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\.uniqueBy\\s*\\(\\s*[A-Za-z_][A-Za-z0-9_]*\\s*\\)\\s*$");

    static void validateConceptsAndFields(
            ModelAst effectiveModel,
            Map<String, ConceptAst> entitiesByLower,
            Map<String, DomainTypeAst> domainTypesByLower,
            Map<String, EffectiveEntity> effectiveCache,
            List<String> errors,
            List<String> semanticWarnings
    ) {
        for (ConceptAst e : effectiveModel.getConcepts()) {
            EffectiveEntity effective = resolveEffective(
                    e,
                    entitiesByLower,
                    effectiveCache,
                    new HashSet<>(),
                    errors
            );
            Set<String> fieldNames = effective.fields().stream()
                    .map(FieldAst::getName)
                    .map(SemanticValidator::normalize)
                    .collect(Collectors.toSet());

            long idCount = effective.fields().stream().filter(FieldAst::isId).count();
            if (idCount != 1) {
                errors.add("Entity " + e.getName() + ": must have exactly 1 id field, found " + idCount);
            }

            Map<String, String> renamedFromSeen = new HashMap<>();
            for (FieldAst f : effective.fields()) {
                validateRenamedFrom(e, f, fieldNames, renamedFromSeen, errors, semanticWarnings);
                String normalizedType = normalize(f.getType());
                if (!KNOWN_TYPES.contains(normalizedType)) {
                    errors.add("Entity " + e.getName() + " field " + f.getName() + ": unknown type " + f.getType());
                    continue;
                }

                String normalizedDomainType = normalize(f.getDomainType());
                DomainTypeAst resolvedDomainType = null;
                if (!normalizedDomainType.isBlank()) {
                    resolvedDomainType = domainTypesByLower.get(normalizedDomainType);
                    if (resolvedDomainType == null) {
                        errors.add("Entity " + e.getName() + " field " + f.getName()
                                + ": domain type not found: " + f.getDomainType());
                    } else if (!areCompatibleTypes(normalizedType, normalize(resolvedDomainType.getBaseType()))) {
                        errors.add("Entity " + e.getName() + " field " + f.getName()
                                + ": domain type " + resolvedDomainType.getName()
                                + " base type " + resolvedDomainType.getBaseType()
                                + " is incompatible with field type " + f.getType());
                    }
                }

                if (f.getUi() != null && f.getUi().getOfflineWrite() != null) {
                    errors.add("Entity " + e.getName() + " field " + f.getName()
                            + ": ui.offlineWrite is a concept-level setting"
                            + " -- suggestedFix: move offlineWrite to the concept's own ui block and remove it from this field's ui");
                }
                if (f.getUi() != null && f.getUi().getSelectionTools() != null) {
                    errors.add("Entity " + e.getName() + " field " + f.getName()
                            + ": ui.selectionTools is a concept-level setting"
                            + " -- suggestedFix: move selectionTools to the concept's own ui block and remove it from this field's ui");
                }
                FieldValueValidation.validateSchemaRegexes(
                        "Entity " + e.getName() + " field " + f.getName(), f.getSchema(), errors);
                FieldValueValidation.validateSchemaChecksums(
                        "Entity " + e.getName() + " field " + f.getName(), f.getSchema(), normalizedType, errors);
                if ("object".equals(normalizedType)) {
                    validateObjectFieldSchema(e.getName(), f, errors);
                } else if ("array".equals(normalizedType)) {
                    validateArrayFieldSchema(e.getName(), f, errors);
                } else if ("decimal".equals(normalizedType)) {
                    validateDecimalFieldSchema(e.getName(), f, errors);
                }

                if ("enum".equals(normalizedType)) {
                    List<String> enumValues = f.getEnumValues();
                    if (enumValues == null || enumValues.isEmpty()) {
                        errors.add("Entity " + e.getName() + " field " + f.getName()
                                + ": enum field must declare enumValues (or values)");
                    } else {
                        Set<String> normalizedValues = new HashSet<>();
                        int defaultCount = 0;
                        for (String enumValue : enumValues) {
                            String normalizedValue = normalize(enumValue);
                            if (normalizedValue.isBlank()) {
                                errors.add("Entity " + e.getName() + " field " + f.getName()
                                        + ": enum values must be non-blank");
                                continue;
                            }
                            if (!normalizedValues.add(normalizedValue)) {
                                errors.add("Entity " + e.getName() + " field " + f.getName()
                                        + ": duplicate enum value " + enumValue);
                            }
                        }
                        for (EnumOptionAst enumOption : f.getEnumOptions()) {
                            if (enumOption == null) {
                                continue;
                            }
                            if (enumOption.isDefaultValue()) {
                                defaultCount++;
                            }
                            if (enumOption.isDefaultValue() && enumOption.isDeprecated()) {
                                errors.add("Entity " + e.getName() + " field " + f.getName()
                                        + ": enum value " + enumOption.getValue()
                                        + " cannot be both default and deprecated");
                            }
                            if (enumOption.getOrder() != null && enumOption.getOrder() < 0) {
                                errors.add("Entity " + e.getName() + " field " + f.getName()
                                        + ": enum value " + enumOption.getValue()
                                        + " order must be >= 0");
                            }
                        }
                        if (defaultCount > 1) {
                            errors.add("Entity " + e.getName() + " field " + f.getName()
                                    + ": enum field may declare at most one default value");
                        }
                    }
                } else if (!f.getEnumValues().isEmpty()) {
                    errors.add("Entity " + e.getName() + " field " + f.getName()
                            + ": enumValues are only allowed when type is enum");
                }

                String connectable = normalize(f.getConnectable());
                if (!connectable.isBlank()) {
                    if (!"anchor".equals(connectable)) {
                        errors.add("Entity " + e.getName() + " field " + f.getName()
                                + ": connectable must be \"anchor\"");
                    } else if (!f.isId() && !f.isUnique()) {
                        errors.add("Entity " + e.getName() + " field " + f.getName()
                                + ": connectable anchor field must be unique (or the id field)");
                    }
                }

                if ("reference".equals(normalizedType)) {
                    String target = normalize(f.getReferenceTarget());
                    if (target.isBlank()) {
                        errors.add("Entity " + e.getName() + " field " + f.getName()
                                + ": reference field must declare ref (or reference)");
                    } else if (!entitiesByLower.containsKey(target)) {
                        errors.add("Entity " + e.getName() + " field " + f.getName()
                                + ": reference target not found: " + f.getReferenceTarget());
                    } else {
                        EffectiveEntity effectiveTarget = resolveEffective(
                                entitiesByLower.get(target),
                                entitiesByLower,
                                effectiveCache,
                                new HashSet<>(),
                                errors
                        );
                        validateReferenceSemantics(e.getName(), f, effectiveTarget, errors);
                        validateBondTruthEdge(e, f, entitiesByLower.get(target), semanticWarnings);
                        validateReferenceFieldHint(
                                e.getName(), f, effectiveTarget,
                                f.getUi() == null ? null : f.getUi().getImageField(),
                                "imageField", errors
                        );
                    }
                } else if ((f.getReferenceTarget() != null && !f.getReferenceTarget().isBlank())
                        || f.getReferenceSemantics() != null) {
                    validateScalarReferenceLookupMetadata(
                            e.getName(),
                            f,
                            normalizedType,
                            entitiesByLower,
                            effectiveCache,
                            errors
                    );
                }

                validateFieldWidgetCompatibility(e, f, normalizedType, errors);
                validateFieldValueBehavior(e.getName(), f, fieldNames, errors);
                if (f.getSchema() != null) {
                    TypedExpressionValidation.validateFieldValueExpression(
                            e.getName(), f, "defaultExpression", f.getSchema().getDefaultExpression(), effective.fields(), errors);
                    TypedExpressionValidation.validateFieldValueExpression(
                            e.getName(), f, "derivedExpression", f.getSchema().getDerivedExpression(), effective.fields(), errors);
                }
                validateFieldAccessRules(e.getName(), f, fieldNames, errors);
            }
            validateFieldValueBehaviorGraph(e.getName(), effective.fields(), fieldNames, errors);
            Set<String> invariantNames = new HashSet<>();

            for (InvariantAst inv : effective.invariants()) {
                if (inv.getName() != null && !inv.getName().isBlank()) {
                    String invariantKey = normalize(inv.getName());
                    if (!invariantNames.add(invariantKey)) {
                        errors.add("Entity " + e.getName() + ": duplicate invariant name " + inv.getName());
                    }
                }

                // Fields referenced must exist. Dotted paths (cliente.tipo) check their
                // root segment only — nested-field existence isn't modeled here.
                for (String fn : referencedFields(inv)) {
                    String rootSegment = fn.contains(".") ? fn.substring(0, fn.indexOf('.')) : fn;
                    if (!fieldNames.contains(normalize(rootSegment))) {
                        errors.add("Entity " + e.getName() + " invariant " + inv.getType()
                                + ": references unknown field " + fn);
                    }
                }

                // LIFT-UNIQUE-P1: unique supports one or more fields (compound unique).
                if ("unique".equalsIgnoreCase(inv.getType())) {
                    if (inv.getFields() == null || inv.getFields().isEmpty()) {
                        errors.add("Entity " + e.getName() + " invariant unique: must declare fields");
                    } else {
                        Set<String> seen = new HashSet<>();
                        for (String fn : inv.getFields()) {
                            if (fn != null && !seen.add(normalize(fn))) {
                                errors.add("Entity " + e.getName()
                                        + " invariant unique: duplicate field '" + fn + "' in " + inv.getFields());
                            }
                        }
                    }
                } else if ("expression".equalsIgnoreCase(inv.getType())) {
                    String expression = inv.getExpression();
                    if (expression == null || expression.isBlank()) {
                        errors.add("Entity " + e.getName() + " invariant expression: expression must be non-blank");
                    } else if (!supportsExpressionFormat(expression)) {
                        errors.add("Entity " + e.getName()
                                + " invariant expression: unsupported expression format: " + expression);
                    } else {
                        validateInvariantExpressionShape(e.getName(), expression, errors);
                        // REG-269: a date ordered against a non-date is refused, not silently true.
                        InvariantTemporalComparisonValidation.validate(
                                e.getName(), expression, effective.fields(), errors);
                        // FORM P3-T2: the static type check of the same expression.
                        TypedExpressionValidation.validateInvariant(e.getName(), expression, effective.fields(), errors);
                    }
                }
            }

            validateAccessRules(e.getName(), e.getAccess(), fieldNames, errors);
            if (e.getAccess() != null) {
                // FORM P3-T4: the static type check of the row rules (the context table's access.read/write).
                TypedExpressionValidation.validateAccessRule(
                        e.getName(), "read", e.getAccess().getRead(), effective.fields(), errors);
                TypedExpressionValidation.validateAccessRule(
                        e.getName(), "write", e.getAccess().getWrite(), effective.fields(), errors);
                TypedExpressionValidation.validateAccessRule(
                        e.getName(), "delete", e.getAccess().getDelete(), effective.fields(), errors);
            }
            // SEC-16: parentField('ref', 'field') in access.write -- the reference and the target field must exist.
            ParentFieldValidation.validate(
                    e.getName(), e.getAccess(), effective.fields(),
                    targetKey -> {
                        ConceptAst targetConcept = entitiesByLower.get(targetKey);
                        return targetConcept == null ? null : resolveEffective(
                                targetConcept, entitiesByLower, effectiveCache, new HashSet<>(), errors).fields();
                    },
                    errors);
            validatePublicRead(e, effective.fields(), effectiveModel.getAggregates(), errors);
            validateRollups(e, effective.fields(), entitiesByLower, effectiveCache, errors);
            if (e.getCollaboration() != null && e.getCollaboration().attachments() && !e.getCollaboration().comments()) {
                errors.add("Entity " + e.getName() + " collaboration: attachments are added to the comment thread, so comments must be true"
                        + " -- suggestedFix: set collaboration.comments to true, or remove collaboration.attachments");
            }
            validateLifecycle(e, effective, effectiveModel.getAutoPanels(), effectiveModel.getAggregates(), errors);
        }
    }

    /**
     * REG-98 (MASTER_AI_PLATFORM_PROGRAMME_v2.md Wave 0.1, fix shape (a)): two differently-named
     * concepts can derive the SAME physical table, because {@link SqlIdentifierSupport#toSnake}
     * sanitizes by REPLACEMENT -- every non-alphanumeric character becomes {@code '_'}, then runs
     * of {@code '_'} collapse -- so {@code OrderLine}, {@code Order Line} and {@code Order-Line} all
     * derive {@code order_lines}. Concept NAMES are already checked for duplicates
     * ({@link #indexEntities}); the physical names they compile to were not, so two concepts could
     * silently share one table -- each seeing the other's rows as its own, with no error anywhere.
     *
     * <p>Deliberately mirrors {@link SqlIdentifierSupport#toSnakePlural} exactly -- the same call
     * {@code ModelCompiler} makes to derive a concept's real table name -- rather than reimplementing
     * the sanitization, so this check can never drift from what actually gets compiled (one grammar,
     * not two dialects).
     *
     * <p><b>S8 Wave 4 fix (found while building the physicallyIsolate collision cases, ADR-0011
     * D4): this check previously hashed {@code concept.getName()} DIRECTLY</b> -- for a
     * context-qualified name ({@code contextName::Concept}) that is a DIFFERENT string than what
     * {@code ModelCompiler#tableNameSource} actually compiles to (which strips a non-isolating
     * context's qualifier before pluralizing), so two DIFFERENT contexts declaring the SAME bare
     * concept name compiled to the SAME real table (D4 v1's whole scenario) went undetected -- the
     * exact "two concepts silently share one table" hazard this check's own javadoc, above, says it
     * exists to catch. Now runs every concept name through {@link
     * SqlIdentifierSupport#physicalTableNameSource} first, the SAME resolution {@code
     * ModelCompiler#physicalTableNameSource} performs, so this check and the real compiled name can
     * never drift apart again. This is also I3's own collision matrix (Wave 4, {@code
     * S8_DEFERRED_FIVE_PLAN.md}): two non-isolating contexts (or one isolating, one not) sharing a
     * concept name still collide here exactly as before; two BOTH-isolating contexts no longer do,
     * since their compiled table names now genuinely differ ({@code context_concepts}).
     *
     * <p>PK-2: two pack-derived concepts sharing a bare name now collide (or not) based on their
     * PHYSICAL qualifier ({@code realPackId_v<major>}), not the importing app's chosen alias --
     * matching exactly what {@code ModelCompiler} actually compiles.
     */
    static void validateTableNameCollisions(ModelAst effectiveModel, List<String> errors) {
        Map<String, Boolean> contextPhysicallyIsolateByName = new LinkedHashMap<>();
        for (com.npdev.dsl.v1.ast.ContextAst context : effectiveModel.getContexts()) {
            contextPhysicallyIsolateByName.put(context.name(), context.physicallyIsolate());
        }
        Map<String, String> physicalQualifierByConceptName = effectiveModel.getPhysicalQualifierByConceptName();
        Map<String, String> conceptNameByTableName = new LinkedHashMap<>();
        for (ConceptAst concept : effectiveModel.getConcepts()) {
            String tableNameSource = SqlIdentifierSupport.physicalTableNameSource(
                    concept.getName(), physicalQualifierByConceptName.get(concept.getName()),
                    contextPhysicallyIsolateByName);
            String tableName = SqlIdentifierSupport.toSnakePlural(tableNameSource);
            String firstConceptName = conceptNameByTableName.putIfAbsent(tableName, concept.getName());
            if (firstConceptName != null && !normalize(firstConceptName).equals(normalize(concept.getName()))) {
                errors.add("Concepts " + firstConceptName + " and " + concept.getName()
                        + ": both derive the same physical table name \"" + tableName
                        + "\" -- rename one of them, or declare physicallyIsolate on their context(s), "
                        + "so their data is not silently merged (REG-98)");
            }
        }
    }

    /**
     * LNCH-1 P2 §2.3: the same three {@code renamedFrom} hygiene rules as
     * {@link #validateRenamedFrom}, at the CONCEPT level instead of the field level (checked once
     * per model, across ALL concepts, since concept names -- unlike field names -- aren't scoped
     * to a single containing entity):
     * <ol>
     *   <li>{@code renamedFrom} equal to the concept's own current name is almost certainly a
     *       leftover/copy-paste marker, not a real rename declaration -- warning, not an error.</li>
     *   <li>{@code renamedFrom} naming a concept that still currently exists is ambiguous: is it
     *       declaring a rename, or accidentally referencing a real concept? -- error. Because
     *       {@code entitiesByLower} indexes every concept in the model (not just the entity being
     *       checked), this single check also covers "renamedFrom must not equal ANY OTHER
     *       concept's current name" -- verified, not a separate rule to duplicate.</li>
     *   <li>Two different concepts declaring the same {@code renamedFrom} value is ambiguous: which
     *       one is the actual rename target for the live database's old table? -- error.</li>
     * </ol>
     * An unmatched {@code renamedFrom} (no current concept carries that name, and no other concept
     * also claims it) is valid and unremarkable here -- it is a silent no-op at runtime (a fresh
     * install, or a rename that already ran).
     */
    static void validateConceptRenamedFrom(
            ModelAst effectiveModel,
            Map<String, ConceptAst> entitiesByLower,
            List<String> errors,
            List<String> semanticWarnings
    ) {
        Map<String, String> renamedFromSeen = new HashMap<>();
        for (ConceptAst concept : effectiveModel.getConcepts()) {
            String renamedFrom = concept.getRenamedFrom();
            if (renamedFrom == null || renamedFrom.isBlank()) {
                continue;
            }
            String normalizedRenamedFrom = normalize(renamedFrom);
            String normalizedOwnName = normalize(concept.getName());

            if (normalizedRenamedFrom.equals(normalizedOwnName)) {
                semanticWarnings.add("B1:rename_self_reference:Concept " + concept.getName()
                        + ": renamedFrom equals the concept's own name; this has no effect and is likely a leftover marker");
            } else if (entitiesByLower.containsKey(normalizedRenamedFrom)) {
                errors.add("B1:rename_source_missing:Concept " + concept.getName()
                        + ": renamedFrom " + renamedFrom + " names a concept that still exists "
                        + "(ambiguous: is this a rename or a reference to a real concept?)");
            }

            String firstConceptName = renamedFromSeen.putIfAbsent(normalizedRenamedFrom, concept.getName());
            if (firstConceptName != null && !normalize(firstConceptName).equals(normalizedOwnName)) {
                errors.add("B1:rename_ambiguous:Concepts " + firstConceptName + " and " + concept.getName()
                        + ": both declare renamedFrom " + renamedFrom
                        + " (ambiguous: which one is the actual rename target?)");
            }
        }
    }

    /**
     * PK-6 Step 1 (PACK-ROADMAP.md card PK-6, "satellite concepts"): a concept declaring
     * {@code satelliteOf} is asserting a real 1:1 bond to a base concept owned by another pack, not
     * just documenting intent. Three checks, all named errors (never a silent no-op, since the whole
     * point of the marker is that composition/UI tooling can trust it):
     * <ol>
     *   <li>{@code satelliteOf} must be a pack-qualified reference ({@code "packId::Concept"}) -- a
     *       satellite extends a concept owned by ANOTHER pack; a bare, unqualified name is almost
     *       certainly a same-pack {@code extends}/{@code specializes} typo (both already occupy that
     *       vocabulary for concept inheritance -- see the field's own doc for why {@code satelliteOf}
     *       is a distinct keyword, not a reuse of {@code extends}).</li>
     *   <li>The target must resolve to a real concept in this (fully pack-composed) model.</li>
     *   <li>This concept must carry exactly one {@code type: reference} field whose
     *       {@code reference.target} equals the same value, with {@code unique:true} AND
     *       {@code required:true} -- the 1:1 anchor bond a satellite requires (bonds' own cardinality
     *       rule: "unique port -> 1:1", {@code BONDS.md}). Zero such fields means the declared
     *       satellite relationship has no real bond backing it; more than one is ambiguous about
     *       which field IS the satellite's own anchor.</li>
     * </ol>
     * Deliberately does NOT re-validate that the reference field's target itself resolves or that
     * {@code onDelete} is well-formed -- {@link ReferenceValidation#validateReferenceSemantics}
     * already owns that, and duplicating it here would just be two checkers disagreeing eventually.
     */
    static void validateConceptSatelliteOf(
            ModelAst effectiveModel,
            Map<String, ConceptAst> entitiesByLower,
            List<String> errors,
            List<String> semanticWarnings
    ) {
        for (ConceptAst concept : effectiveModel.getConcepts()) {
            String satelliteOf = concept.getSatelliteOf();
            if (satelliteOf == null || satelliteOf.isBlank()) {
                continue;
            }
            String normalizedTarget = normalize(satelliteOf);
            String normalizedOwnName = normalize(concept.getName());

            if (normalizedTarget.equals(normalizedOwnName)) {
                errors.add("Concept " + concept.getName() + ": satelliteOf cannot target itself");
                continue;
            }
            if (!satelliteOf.contains("::")) {
                errors.add("Concept " + concept.getName()
                        + ": satelliteOf \"" + satelliteOf + "\" must be a pack-qualified concept "
                        + "reference (\"packId::ConceptName\") -- a satellite extends a concept owned "
                        + "by another pack");
                continue;
            }
            if (!entitiesByLower.containsKey(normalizedTarget)) {
                errors.add("Concept " + concept.getName()
                        + ": satelliteOf \"" + satelliteOf + "\" names a concept that does not exist "
                        + "in the resolved model"
                        + " -- suggestedFix: add the pack that owns \"" + satelliteOf + "\" to this "
                        + "model's packs[], or correct the packId::ConceptName spelling; a satellite "
                        + "cannot be resolved before the concept it extends is in the resolved model");
                continue;
            }

            long anchorFieldCount = concept.getFields().stream()
                    .filter(f -> "reference".equalsIgnoreCase(f.getType()))
                    .filter(f -> f.getReferenceTarget() != null
                            && normalize(f.getReferenceTarget()).equals(normalizedTarget))
                    .filter(f -> f.isUnique() && f.isRequired())
                    .count();
            if (anchorFieldCount == 0) {
                errors.add("Concept " + concept.getName()
                        + ": satelliteOf \"" + satelliteOf + "\" declares a 1:1 satellite relationship "
                        + "but no field on this concept has reference.target=\"" + satelliteOf
                        + "\" with unique:true and required:true (the 1:1 anchor bond a satellite "
                        + "requires)");
            } else if (anchorFieldCount > 1) {
                errors.add("Concept " + concept.getName()
                        + ": satelliteOf \"" + satelliteOf + "\" is ambiguous -- more than one "
                        + "unique+required reference field targets it");
            }
        }
    }

    /**
     * R5.8 (Roadmap Collection 2026-08-18, "Effective-dated values"): a concept declaring
     * {@code temporal: true} is asserting its rows are resolved by an as-of date, not just
     * documenting intent -- the generic concept-CRUD read path (business-concept-crud-controller
     * .mustache's {@code asOf} handling) unconditionally filters on fields literally named
     * {@code validFrom}/{@code validTo}, so a temporal concept missing either (or declaring either
     * with the wrong type) would silently 400 or silently return nothing at read time instead of
     * failing loudly here, at author time. Three checks, all named errors:
     * <ol>
     *   <li>The concept must declare a field named {@code validFrom} of {@code type: date}, with
     *       {@code required: true}.</li>
     *   <li>Same for {@code validTo}.</li>
     * </ol>
     * Deliberately does NOT require any particular identity/uniqueness scoping among a temporal
     * concept's rows (e.g. "at most one row per product covers a given date") -- R5.8's own decided
     * scope (see ledger RUN-22) leaves "the same logical entity" resolution to an ordinary
     * {@code where=} filter the caller supplies, not a new schema-level identity key, so there is
     * nothing further to validate here without inventing that surface speculatively.
     */
    /** Field names that mean "this concept stores a login password hash" (FORM P0 / REG-339). */
    private static final java.util.Set<String> PASSWORD_HASH_FIELD_NAMES =
            java.util.Set.of("passwordhash", "senhahash", "password", "senha");

    /**
     * FORM P0 (REG-339): when the identity pack is composed it owns the credential store (its
     * {@code system} concept Credential). An app concept that also carries a password-hash field would
     * duplicate the password store as ordinary, openly readable app data -- the exact leak this rule
     * closes -- so it is refused with the fix spelled out.
     */
    static void validateNoCredentialConcept(ModelAst effectiveModel, List<String> errors) {
        boolean identityPackPresent = effectiveModel.getConcepts().stream()
                .anyMatch(c -> c.getOrigin() != null && "identity".equals(c.getOrigin().packId()));
        if (!identityPackPresent) {
            return;
        }
        for (ConceptAst concept : effectiveModel.getConcepts()) {
            if (concept.isSystem()) {
                continue;
            }
            for (FieldAst field : concept.getFields()) {
                if (field.getName() != null
                        && PASSWORD_HASH_FIELD_NAMES.contains(field.getName().toLowerCase(java.util.Locale.ROOT))) {
                    errors.add("Concept " + concept.getName() + ": field \"" + field.getName()
                            + "\" looks like a password hash. The identity pack owns credentials (its system concept"
                            + " Credential); remove concept " + concept.getName() + " (it would duplicate the password store"
                            + " as ordinary, readable app data)");
                    break;
                }
            }
        }
    }

    static void validateConceptTemporal(
            ModelAst effectiveModel,
            List<String> errors
    ) {
        for (ConceptAst concept : effectiveModel.getConcepts()) {
            if (!concept.isTemporal()) {
                continue;
            }
            requireTemporalWindowField(concept, "validFrom", errors);
            requireTemporalWindowField(concept, "validTo", errors);
        }
    }

    private static void requireTemporalWindowField(ConceptAst concept, String fieldName, List<String> errors) {
        FieldAst field = concept.getFields().stream()
                .filter(f -> fieldName.equalsIgnoreCase(f.getName()))
                .findFirst()
                .orElse(null);
        if (field == null) {
            errors.add("Concept " + concept.getName() + ": temporal:true requires a \"" + fieldName
                    + "\" field (type: date, required: true), which this concept does not declare");
            return;
        }
        if (!"date".equalsIgnoreCase(field.getType())) {
            errors.add("Concept " + concept.getName() + ": temporal:true requires \"" + fieldName
                    + "\" to be type: date (found: " + field.getType() + ")");
        }
        if (!field.isRequired()) {
            errors.add("Concept " + concept.getName() + ": temporal:true requires \"" + fieldName
                    + "\" to be required:true (an effective-dated row with no validity window bound "
                    + "cannot be resolved by an as-of read)");
        }
    }

    /**
     * LNCH-1 §2.1 hygiene rules for the {@code renamedFrom} marker (checked once per field, for
     * every field regardless of type validity):
     * <ol>
     *   <li>{@code renamedFrom} equal to the field's own current name is almost certainly a
     *       leftover/copy-paste marker, not a real rename declaration -- warning, not an error.</li>
     *   <li>{@code renamedFrom} naming a field that still exists (as a CURRENT field name) in the
     *       same concept is ambiguous: is it declaring a rename, or accidentally referencing a real
     *       field? -- error.</li>
     *   <li>Two different fields in the same concept declaring the same {@code renamedFrom} value
     *       is ambiguous: which one is the actual rename target for the live database's old
     *       column? -- error.</li>
     * </ol>
     * An unmatched {@code renamedFrom} (no current field carries that name, and no other field
     * also claims it) is valid and unremarkable here -- it is a silent no-op at runtime (a fresh
     * install, or a rename that already ran).
     */
    private static void validateRenamedFrom(
            ConceptAst entity,
            FieldAst field,
            Set<String> currentFieldNames,
            Map<String, String> renamedFromSeen,
            List<String> errors,
            List<String> semanticWarnings
    ) {
        String renamedFrom = field.getRenamedFrom();
        if (renamedFrom == null || renamedFrom.isBlank()) {
            return;
        }
        String normalizedRenamedFrom = normalize(renamedFrom);
        String normalizedOwnName = normalize(field.getName());

        if (normalizedRenamedFrom.equals(normalizedOwnName)) {
            semanticWarnings.add("Entity " + entity.getName() + " field " + field.getName()
                    + ": renamedFrom equals the field's own name; this has no effect and is likely a leftover marker");
        } else if (currentFieldNames.contains(normalizedRenamedFrom)) {
            errors.add("Entity " + entity.getName() + " field " + field.getName()
                    + ": renamedFrom " + renamedFrom + " names a field that still exists in this concept "
                    + "(ambiguous: is this a rename or a reference to a real field?)");
        }

        String firstFieldName = renamedFromSeen.putIfAbsent(normalizedRenamedFrom, field.getName());
        if (firstFieldName != null && !normalize(firstFieldName).equals(normalizedOwnName)) {
            errors.add("Entity " + entity.getName() + " fields " + firstFieldName + " and " + field.getName()
                    + ": both declare renamedFrom " + renamedFrom
                    + " (ambiguous: which one is the actual rename target?)");
        }
    }

    private static void validateFieldWidgetCompatibility(
            ConceptAst entity,
            FieldAst field,
            String normalizedType,
            List<String> errors
    ) {
        PresentationMetadataAst ui = field.getUi();
        String widget = ui == null ? null : ui.getWidget();
        if (!hasText(widget)) {
            return;
        }
        FieldWidgetDefaults.Compatibility compatibility =
                FieldWidgetDefaults.classify(toFieldShape(field, normalizedType), widget);
        if (compatibility == FieldWidgetDefaults.Compatibility.UNKNOWN_WIDGET) {
            errors.add("Entity " + entity.getName() + " field " + field.getName()
                    + ": unknown ui.widget \"" + widget.trim() + "\" (supported: "
                    + String.join(", ", new TreeSet<>(FieldWidgetDefaults.SUPPORTED_WIDGETS)) + ")");
        } else if (compatibility == FieldWidgetDefaults.Compatibility.INCOMPATIBLE) {
            errors.add("Entity " + entity.getName() + " field " + field.getName()
                    + ": ui.widget \"" + widget.trim() + "\" is incompatible with type " + field.getType());
        }
    }

    static FieldWidgetDefaults.FieldShape toFieldShape(FieldAst field, String normalizedType) {
        boolean isReference = "reference".equals(normalizedType)
                || (field.getReferenceTarget() != null && !field.getReferenceTarget().isBlank())
                || field.getReferenceSemantics() != null;
        boolean isMultiReference = field.getReferenceSemantics() != null && field.getReferenceSemantics().isMultiple();
        boolean hasEnumValues = !field.getEnumValues().isEmpty();
        boolean isClosedEnumArray = "array".equals(normalizedType)
                && field.getSchema() != null
                && field.getSchema().getItems() != null
                && "enum".equals(normalize(field.getSchema().getItems().getType()))
                && field.getSchema().getItems().getEnumValues() != null
                && !field.getSchema().getItems().getEnumValues().isEmpty();
        boolean hasAnyEnumOptionIcon = field.getEnumOptions().stream()
                .anyMatch(option -> option != null && hasText(option.getIconHint()));
        PresentationMetadataAst ui = field.getUi();
        boolean hasImageFieldHint = ui != null && hasText(ui.getImageField());
        boolean hasCustomWidgetRef = ui != null && hasText(ui.getCustomWidgetRef());
        return new FieldWidgetDefaults.FieldShape(
                normalizedType,
                isReference,
                isMultiReference,
                hasEnumValues,
                isClosedEnumArray,
                hasAnyEnumOptionIcon,
                hasImageFieldHint,
                hasCustomWidgetRef
        );
    }

    static Map<String, ConceptAst> indexEntities(Collection<ConceptAst> entities, List<String> errors) {
        Map<String, ConceptAst> byLower = new LinkedHashMap<>();
        for (ConceptAst entity : entities) {
            String key = normalize(entity.getName());
            if (byLower.containsKey(key)) {
                errors.add("Duplicate concept name: " + entity.getName());
            } else {
                byLower.put(key, entity);
            }
        }
        return byLower;
    }

    static void validateEntityLocalFields(ModelAst modelAst, List<String> errors) {
        for (ConceptAst e : modelAst.getConcepts()) {
            Set<String> localFieldNames = new HashSet<>();
            for (FieldAst f : e.getFields()) {
                String fieldKey = normalize(f.getName());
                if (!localFieldNames.add(fieldKey)) {
                    errors.add("Entity " + e.getName() + ": duplicate local field name " + f.getName());
                }
            }
        }
    }


    // P3.1 (Path A realignment, duplicate-lanes.yml lane 3): this used to walk `extends` itself to
    // detect cycles/unknown bases and to merge parent+child fields into an "effective" concept. Both
    // are now dead code in practice: SemanticValidator.validateWithWarnings always runs
    // ModelResolver.resolve() first, which walks `specializes ?? extends` generically (existence,
    // cycle, add-only field merge) and throws before this class ever sees the model -- every concept
    // reaching here already has its inheritance fully flattened (extends/specializes nulled out by
    // ModelResolver's merge). ModelResolver is now the SOLE inheritance-walking lane; this method is
    // just a cache-backed repackaging of an already-resolved concept's own fields/invariants for the
    // callers below that expect an EffectiveEntity.
    static EffectiveEntity resolveEffective(
            ConceptAst entity,
            Map<String, ConceptAst> entitiesByLower,
            Map<String, EffectiveEntity> cache,
            Set<String> stack,
            List<String> errors
    ) {
        String key = normalize(entity.getName());
        EffectiveEntity cached = cache.get(key);
        if (cached != null) return cached;
        EffectiveEntity effective = new EffectiveEntity(
                new ArrayList<>(entity.getFields()), new ArrayList<>(entity.getInvariants()));
        cache.put(key, effective);
        return effective;
    }

    static void validateCapabilities(ModelAst modelAst, List<String> errors, List<String> warnings) {
        Set<String> names = new HashSet<>();
        for (CapabilityAst capability : modelAst.getCapabilities()) {
            if (!names.add(normalize(capability.getName()))) {
                errors.add("Duplicate capability name: " + capability.getName());
            }
            String type = normalize(capability.getType());
            if (!type.isBlank() && FORBIDDEN_TECH_KEYWORDS.stream().anyMatch(type::contains)) {
                warnings.add("Capability type should be technology-neutral: " + capability.getType());
            }

            Set<String> opNames = new HashSet<>();
            for (CapabilityOperationAst operation : capability.getOperations()) {
                String opName = normalize(operation.getName());
                if (opName.isBlank()) {
                    errors.add("Capability " + capability.getName() + ": operation name must be non-blank");
                } else if (!opNames.add(opName)) {
                    errors.add("Capability " + capability.getName()
                            + ": duplicate operation name " + operation.getName());
                }
                validateCapabilityPolicy(
                        "Capability " + capability.getName() + " operation " + operation.getName() + ": ",
                        operation.getExecutionPolicy(),
                        errors
                );
            }
        }
    }

    private static List<String> referencedFields(InvariantAst inv) {
        if ("expression".equalsIgnoreCase(inv.getType())) {
            List<String> fromInv = inv.getFields();
            if (fromInv != null && !fromInv.isEmpty()) {
                return fromInv;
            }
            String expression = inv.getExpression();
            if (expression == null || expression.isBlank()) return List.of();

            // LIFT-EXPR-P3: prefer the unified ComputedExpression grammar (covers parens/!/
            // arithmetic/dotted paths, so compound expressions get real field checking instead
            // of being silently skipped). Falls back to the legacy single-shape regexes for
            // CEL-specific syntax ComputedExpression doesn't parse (matches/uniqueBy/etc).
            try {
                return List.copyOf(ComputedExpression.referencedFields(expression));
            } catch (ComputedExpression.ExpressionException ignored) {
                // fall through to legacy extraction
            }

            Matcher matchesMatcher = FIELD_MATCHES_PATTERN.matcher(expression);
            if (matchesMatcher.matches()) return List.of(matchesMatcher.group(1));

            Matcher comparisonMatcher = FIELD_COMPARISON_PATTERN.matcher(expression);
            if (comparisonMatcher.matches()) return List.of(comparisonMatcher.group(1));

            Matcher uniqueByMatcher = FIELD_UNIQUE_BY_PATTERN.matcher(expression);
            if (uniqueByMatcher.matches()) return List.of(uniqueByMatcher.group(1));

            return List.of();
        }
        return inv.getFields();
    }

    /**
     * LIFT-EXPR-P3: static boolean-shape check for the ComputedExpression-parseable subset of
     * invariant expressions (comparisons/&&/||/!/parens/arithmetic). Expressions using
     * CEL-specific syntax (regex .matches(), .uniqueBy(), .all()/.exists() quantifiers,
     * conflicts()/scope.exists()) don't parse here and are left to runtime validation
     * (CelInvariantEngine), which remains their source of truth.
     */
    private static void validateInvariantExpressionShape(String entityName, String expression, List<String> errors) {
        try {
            if (!ComputedExpression.isBooleanShaped(expression)) {
                errors.add("Entity " + entityName
                        + " invariant expression: expression must evaluate to a boolean: " + expression);
            }
        } catch (ComputedExpression.ExpressionException ignored) {
            // CEL-specific syntax; no static shape check available for it yet.
        }
    }

    /**
     * LNCH-13: compile-time checks for a concept's declarative row-level access rules
     * (access: { read, write }) -- both must parse, both must be boolean-shaped, and every
     * referenced field must either be a real field on this concept or a {@code $user.*}
     * pseudo-variable (the current actor context, always considered valid here since its shape
     * is fixed by the platform, not the model).
     */
    private static void validateAccessRules(
            String entityName,
            ConceptAccessAst access,
            Set<String> fieldNames,
            List<String> errors
    ) {
        if (access == null) {
            return;
        }
        validateAccessExpression(entityName, "read", access.getRead(), fieldNames, errors);
        validateAccessExpression(entityName, "write", access.getWrite(), fieldNames, errors);
        validateAccessExpression(entityName, "delete", access.getDelete(), fieldNames, errors);
    }

    private static final Set<String> ROLLUP_FUNCTIONS = Set.of("count", "sum", "min", "max", "avg");
    private static final Set<String> NUMERIC_TYPES = Set.of("int", "integer", "long", "decimal");

    /**
     * P8 prelude: compile-time checks for {@code rollups[]}. The target {@code field} must be a
     * numeric, non-id field of this concept, maintained by at most one rollup; {@code from} must be
     * another concept whose {@code via} is a reference field pointing back at this one; {@code fn}
     * must be count/sum/min/max/avg, and every function but count needs a numeric {@code of} on
     * {@code from} (count takes none).
     */
    /** A field with a declared default (value or expression) is filled on a create without the client sending it. */
    private static boolean hasCreateDefault(FieldAst field) {
        return field.getSchema() != null && (field.getSchema().getDefaultValue() != null
                || (field.getSchema().getDefaultExpression() != null && !field.getSchema().getDefaultExpression().isBlank()));
    }

    private static void validateRollups(
            ConceptAst concept,
            List<FieldAst> fields,
            Map<String, ConceptAst> entitiesByLower,
            Map<String, EffectiveEntity> effectiveCache,
            List<String> errors
    ) {
        if (concept.getRollups().isEmpty()) {
            return;
        }
        Map<String, FieldAst> byName = new HashMap<>();
        for (FieldAst field : fields) {
            byName.put(SemanticValidator.normalize(field.getName()), field);
        }
        Set<String> maintained = new HashSet<>();
        for (int i = 0; i < concept.getRollups().size(); i++) {
            RollupAst rollup = concept.getRollups().get(i);
            String label = "Entity " + concept.getName() + " rollups[" + i + "]";
            if (rollup.field() == null || rollup.from() == null || rollup.via() == null) {
                errors.add(label + ": field, from and via are all required"
                        + " -- suggestedFix: declare all three, e.g. { \"field\": \"likeCount\", \"from\": \"Like\", \"via\": \"mosaicId\" }");
                continue;
            }
            FieldAst target = byName.get(SemanticValidator.normalize(rollup.field()));
            if (target == null) {
                errors.add(label + ".field: unknown field '" + rollup.field() + "'");
            } else if (target.isId() || !NUMERIC_TYPES.contains(SemanticValidator.normalize(target.getType()))) {
                errors.add(label + ".field: '" + rollup.field() + "' must be a non-id int/integer/long/decimal field");
            } else if (target.isRequired() && !hasCreateDefault(target)) {
                // the platform keeps a rollup target (it is never taken from the client's body), so a `required` one with no default has no
                // value on a create and every create answers 422 required(<field>) (REG-371 follow-up, proven by
                // GeneratedCrudRuntimeSupportRollupTargetInvariantPayloadTest)
                errors.add(label + ".field: '" + rollup.field() + "' is required but has no default, so every create of " + concept.getName()
                        + " would be refused as missing it -- suggestedFix: add \"default\": 0 to the field (the platform recomputes it on save),"
                        + " or drop \"required\"");
            }
            if (!maintained.add(SemanticValidator.normalize(rollup.field()))) {
                errors.add(label + ".field: '" + rollup.field() + "' is already maintained by another rollup"
                        + " -- suggestedFix: give this rollup its own numeric field, or remove the duplicate entry");
            }
            String fn = SemanticValidator.normalize(rollup.fn());
            if (!ROLLUP_FUNCTIONS.contains(fn)) {
                errors.add(label + ".fn: must be one of count, sum, min, max, avg; got '" + rollup.fn() + "'");
            }
            ConceptAst child = entitiesByLower.get(SemanticValidator.normalize(rollup.from()));
            if (child == null) {
                errors.add(label + ".from: unknown concept '" + rollup.from() + "'");
                continue;
            }
            List<FieldAst> childFields = resolveEffective(child, entitiesByLower, effectiveCache, new HashSet<>(), new ArrayList<>()).fields();
            FieldAst via = null;
            FieldAst of = null;
            for (FieldAst childField : childFields) {
                if (SemanticValidator.normalize(childField.getName()).equals(SemanticValidator.normalize(rollup.via()))) {
                    via = childField;
                }
                if (rollup.of() != null && SemanticValidator.normalize(childField.getName()).equals(SemanticValidator.normalize(rollup.of()))) {
                    of = childField;
                }
            }
            if (via == null) {
                errors.add(label + ".via: " + rollup.from() + " has no field '" + rollup.via() + "'");
            } else if (via.getReferenceTarget() == null
                    || !SemanticValidator.normalize(via.getReferenceTarget()).equals(SemanticValidator.normalize(concept.getName()))) {
                errors.add(label + ".via: " + rollup.from() + "." + rollup.via() + " must be a reference to " + concept.getName());
            }
            if ("count".equals(fn)) {
                if (rollup.of() != null) {
                    errors.add(label + ".of: count counts rows and takes no 'of' field"
                            + " -- suggestedFix: remove \"of\", or set \"fn\" to sum/min/max/avg");
                }
            } else if (ROLLUP_FUNCTIONS.contains(fn)) {
                if (rollup.of() == null) {
                    errors.add(label + ".of: fn '" + rollup.fn() + "' needs the numeric " + rollup.from() + " field it reads"
                            + " -- suggestedFix: add \"of\": \"<numeric field of " + rollup.from() + ">\"");
                } else if (of == null) {
                    errors.add(label + ".of: " + rollup.from() + " has no field '" + rollup.of() + "'");
                } else if (!NUMERIC_TYPES.contains(SemanticValidator.normalize(of.getType()))) {
                    errors.add(label + ".of: " + rollup.from() + "." + rollup.of() + " must be int/integer/long/decimal");
                }
            }
        }
    }

    /**
     * P6 (G4): compile-time checks for {@code access.public} -- the anonymous read grant. Every
     * listed field must exist and must not carry its own field-level {@code access.read} (a public
     * surface has no caller to evaluate it against, so the field would leak or silently vanish);
     * {@code where} must be inside the {@code queries[].where} grammar on the concept's own fields,
     * with no {@code $user}/{@code $prop} (no caller); {@code scope: aggregate} must name a concept
     * that really is a child collection of some aggregate, or it would be unreachable.
     */
    private static void validatePublicRead(
            ConceptAst concept,
            List<FieldAst> fields,
            List<AggregateAst> aggregates,
            List<String> errors
    ) {
        PublicReadAst publicRead = concept.getAccess() == null ? null : concept.getAccess().getPublicRead();
        if (publicRead == null) {
            return;
        }
        String label = "Entity " + concept.getName() + " access.public";
        Map<String, FieldAst> byName = new HashMap<>();
        for (FieldAst field : fields) {
            byName.put(SemanticValidator.normalize(field.getName()), field);
        }
        if (publicRead.fields().isEmpty()) {
            errors.add(label + ".fields: must list at least one field (nothing is public by default)"
                    + " -- suggestedFix: list the fields an anonymous visitor may see, e.g. \"fields\": [\"title\"],"
                    + " or remove access.public");
        }
        for (String name : publicRead.fields()) {
            FieldAst field = byName.get(SemanticValidator.normalize(name));
            if (field == null) {
                errors.add(label + ".fields: unknown field '" + name + "'");
            } else if (field.getAccess() != null && field.getAccess().getRead() != null) {
                errors.add(label + ".fields: field '" + name + "' declares its own access.read, which an"
                        + " anonymous caller cannot satisfy -- drop it from the public list or drop the rule");
            }
        }
        if (!PublicReadAst.SCOPE_CONCEPT.equals(publicRead.scope())
                && !PublicReadAst.SCOPE_AGGREGATE.equals(publicRead.scope())) {
            errors.add(label + ".scope: must be 'concept' or 'aggregate', got '" + publicRead.scope() + "'");
        }
        if (PublicReadAst.SCOPE_AGGREGATE.equals(publicRead.scope())
                && !isAggregateChild(concept.getName(), aggregates)) {
            errors.add(label + ".scope: 'aggregate' but " + concept.getName()
                    + " is not a child collection of any aggregate, so it could never be served"
                    + " -- suggestedFix: set \"scope\": \"concept\", or add " + concept.getName()
                    + " as a child collection of an aggregate");
        }
        String where = publicRead.where();
        if (where == null) {
            return;
        }
        if (hasDollarOutsideQuotes(where)) {
            errors.add(label + ".where: must not reference $user/$prop -- a public read has no caller: " + where);
            return;
        }
        List<List<com.npdev.dsl.v1.query.QueryPredicateGrammar.PredicateClause>> groups;
        try {
            groups = com.npdev.dsl.v1.query.QueryPredicateGrammar.parseGroups(where);
        } catch (com.npdev.dsl.v1.query.QueryPredicateGrammar.UnsupportedPredicateException unsupported) {
            errors.add(label + ".where: outside the queries[].where grammar: " + unsupported.getMessage()
                    + " -- suggestedFix: rewrite it as field comparisons joined by and/or,"
                    + " e.g. \"status = 'PUBLISHED'\"");
            return;
        }
        for (List<com.npdev.dsl.v1.query.QueryPredicateGrammar.PredicateClause> group : groups) {
            for (com.npdev.dsl.v1.query.QueryPredicateGrammar.PredicateClause clause : group) {
                if (clause.operator() == com.npdev.dsl.v1.query.QueryPredicateGrammar.PredicateOperator.DISTANCE_KM) {
                    errors.add(label + ".where: withinKm/distanceKm is not supported in a public filter: " + where);
                    continue;
                }
                if (!(clause.path() instanceof com.npdev.dsl.v1.query.GroupByJoinGrammar.Target.Direct direct)) {
                    errors.add(label + ".where: reference-path joins are not supported in a public filter: " + where);
                } else if (!byName.containsKey(SemanticValidator.normalize(direct.field()))) {
                    errors.add(label + ".where: unknown field '" + direct.field() + "'");
                }
            }
        }
    }

    private static boolean isAggregateChild(String conceptName, List<AggregateAst> aggregates) {
        for (AggregateAst aggregate : aggregates == null ? List.<AggregateAst>of() : aggregates) {
            if (collectionsName(conceptName, aggregate.collections())) {
                return true;
            }
        }
        return false;
    }

    private static boolean collectionsName(String conceptName, List<AggregateCollectionAst> collections) {
        for (AggregateCollectionAst collection : collections == null ? List.<AggregateCollectionAst>of() : collections) {
            if (conceptName.equalsIgnoreCase(collection.concept()) || collectionsName(conceptName, collection.collections())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasDollarOutsideQuotes(String text) {
        boolean inQuote = false;
        for (int index = 0; index < text.length(); index++) {
            char current = text.charAt(index);
            if (current == '\'') {
                inQuote = !inQuote;
            } else if (current == '$' && !inQuote) {
                return true;
            }
        }
        return false;
    }

    /**
     * R5.5: compile-time checks for a FIELD's own declarative access rule (field.access:
     * { read, write }) -- the same shape and grammar as {@link #validateAccessRules}, one rung
     * down the ladder (role ceiling -> row scope (concept.access) -> field scope (this)). Reuses
     * {@link #validateAccessExpression} verbatim so both rungs share one syntax/boolean-shape/
     * referenced-field/{@code $prop.*}-ban check, not two.
     */
    private static void validateFieldAccessRules(
            String entityName,
            FieldAst field,
            Set<String> fieldNames,
            List<String> errors
    ) {
        FieldAccessAst access = field.getAccess();
        if (access == null) {
            return;
        }
        String fieldEntityLabel = entityName + " field '" + field.getName() + "'";
        validateAccessExpression(fieldEntityLabel, "read", access.getRead(), fieldNames, errors);
        validateAccessExpression(fieldEntityLabel, "write", access.getWrite(), fieldNames, errors);
        ParentFieldValidation.refuseInFieldRule(fieldEntityLabel, access.getRead(), access.getWrite(), errors);
    }

    private static void validateAccessExpression(
            String entityName,
            String label,
            String expression,
            Set<String> fieldNames,
            List<String> errors
    ) {
        if (expression == null || expression.isBlank()) {
            return;
        }
        try {
            ComputedExpression.validate(expression);
        } catch (ComputedExpression.ExpressionException syntaxError) {
            errors.add("Entity " + entityName + " access." + label
                    + ": syntax error in expression: " + expression + " (" + syntaxError.getMessage() + ")");
            return;
        }
        if (!ComputedExpression.isBooleanShaped(expression)) {
            errors.add("Entity " + entityName + " access." + label
                    + ": expression must evaluate to a boolean: " + expression);
        }
        for (String referenced : ComputedExpression.referencedFields(expression)) {
            if (referenced.startsWith("$prop.")) {
                // RC-A4 hard rule (Move 14 Phase C item C1): a securityRelevant OR ordinary property
                // is runtime-mutable through the generated admin surface (RC-A5) -- an ordinary
                // property is even mutable by a non-admin user for their own scope (settableAt +
                // PropertyResolverController#authorizeWrite). If $prop.* could appear in access.read/
                // access.write, an authorization rule would become runtime-mutable by exactly the
                // actor it is supposed to be gating -- bypassing the authoring contract's rule A9
                // (every permission-shaped delta must reach the Owner through AuthoringDiffGate).
                // Refused unconditionally, not just for securityRelevant properties: even a
                // non-security-relevant property's cascade value is not something an access
                // expression may ever depend on.
                errors.add("Entity " + entityName + " access." + label
                        + ": '" + referenced + "' is forbidden here -- $prop.* may never appear inside "
                        + "access.read/access.write/access.delete (a runtime-mutable property must never affect an "
                        + "authorization decision, RC-A4's hard rule / authoring contract rule A9)");
                continue;
            }
            if (referenced.startsWith("$")) {
                // REG-285: an unbound $-name evaluates to null at runtime, so the rule would still
                // answer -- and `field == $user.idd` grants every row whose field is null.
                if (!UserReferences.BOUND.contains(referenced)) {
                    errors.add("Entity " + entityName + " access." + label
                            + ": '" + referenced + "' is not a value the acting user has (allowed: "
                            + UserReferences.BOUND_SORTED + ") -- suggestedFix: use one of those, or a field"
                            + " of this concept");
                }
                continue;
            }
            String rootSegment = referenced.contains(".") ? referenced.substring(0, referenced.indexOf('.')) : referenced;
            if (!fieldNames.contains(normalize(rootSegment))) {
                errors.add("Entity " + entityName + " access." + label
                        + ": references unknown field " + referenced);
            }
        }
    }

    private static boolean supportsExpressionFormat(String expression) {
        return expression != null && !expression.isBlank();
    }

    /** D-3 (owner 2026-11-21): a chain of {@code specializes} may be at most this many links long. */
    static final int MAX_SPECIALIZATION_DEPTH = 2;

    /**
     * D-3: warns (never refuses) when a concept's {@code specializes} chain is longer than
     * {@link #MAX_SPECIALIZATION_DEPTH}. Specialization answers "is this a new kind of thing" and takes one
     * parent only; "this adds fields and rules to the same thing" is a facet ({@code augments}), and several
     * facets combine on one concept. Runs over the RAW model because {@code ModelResolver} flattens the
     * chain and clears {@code specializes} on the effective concepts. The warning names the whole chain.
     */
    static void validateSpecializationDepth(ModelAst rawModel, List<String> semanticWarnings) {
        Map<String, ConceptAst> byKey = new HashMap<>();
        for (ConceptAst concept : rawModel.getConcepts()) {
            byKey.put(normalize(concept.getName()), concept);
        }
        for (ConceptAst concept : rawModel.getConcepts()) {
            List<String> chain = new ArrayList<>();
            chain.add(concept.getName());
            Set<String> seen = new HashSet<>();
            seen.add(normalize(concept.getName()));
            ConceptAst current = concept;
            while (true) {
                String baseRef = current.getSpecializesName();
                if (baseRef == null || baseRef.isBlank()) {
                    break;
                }
                ConceptAst base = byKey.get(normalize(baseRef));
                if (base == null || !seen.add(normalize(base.getName()))) {
                    break; // unknown base or cycle: ModelResolver already refuses those
                }
                chain.add(base.getName());
                current = base;
            }
            int links = chain.size() - 1;
            if (links > MAX_SPECIALIZATION_DEPTH) {
                semanticWarnings.add("Concept " + concept.getName() + " specializes " + links
                        + " levels deep (" + String.join(" -> ", chain) + "); keep specialization to at most "
                        + MAX_SPECIALIZATION_DEPTH + " levels and express the rest as facets (a pack's `augments`),"
                        + " which add fields and rules to the same concept and combine");
            }
        }
    }

    record EffectiveEntity(List<FieldAst> fields, List<InvariantAst> invariants) {
        EffectiveEntity {
            fields = fields == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(fields));
            invariants = invariants == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(invariants));
        }
    }

}
