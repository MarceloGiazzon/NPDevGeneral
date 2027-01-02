package com.npdev.kernel.concepts;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledConceptAccess;
import com.npdev.dsl.v1.compiled.CompiledDomainType;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledFieldAccess;
import com.npdev.dsl.v1.compiled.CompiledIndex;
import com.npdev.dsl.v1.compiled.CompiledInvariant;
import com.npdev.dsl.v1.compiled.CompiledLifecycle;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledRollup;
import com.npdev.dsl.v1.compiled.CompiledSchema;
import com.npdev.dsl.v1.compiled.CompiledSequence;
import com.npdev.dsl.v1.compiled.CompiledSettings;
import com.npdev.dsl.v1.compiled.CompiledStateMachineState;
import com.npdev.dsl.v1.compiled.CompiledStateTransition;
import com.npdev.dsl.v1.compiled.ReferenceLabelSpec;
import com.npdev.dsl.v1.expr.ComputedExpression;
import com.npdev.dsl.v1.expr.SequenceNumberFormat;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.i18n.RuleRefusalText;
import com.npdev.kernel.ports.SequenceAllocator;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ConfiguredConceptGatewaySemanticPolicy implements ConceptGatewaySemanticPolicy {
    private final Map<String, ConceptDefinition> conceptsByName;
    /** Filled only by {@link #fromCompiledModel}: the declared value rules need the compiled fields. */
    private final Map<String, CompiledConcept> compiledConceptsByName;
    private final List<CompiledDomainType> domainTypes;
    private final Map<String, CompiledSequence> sequencesByName;
    private final SequenceAllocator sequenceAllocator;
    /** Filled only by {@link #fromCompiledModel}: the app's language and reworded platform texts. */
    private CompiledSettings settings;
    /** Child concept -> the owned composition collections its records belong to a parent through. */
    private Map<String, List<OwnerLink>> ownersByConcept = Map.of();

    private record OwnerLink(String parent, String childField) {
    }

    public ConfiguredConceptGatewaySemanticPolicy(List<ConceptDefinition> concepts) {
        this(concepts, List.of(), SequenceAllocator.inMemory());
    }

    /**
     * R5.3: adds the declared {@code sequences[]} (document-numbering counters, see {@code
     * SequenceAst}) and the allocator that resolves a field's {@code nextNumber('name')}
     * defaultExpression -- see {@link #evaluateFieldDefault}. The single-argument constructor above
     * keeps every existing caller compiling unchanged, defaulting to an in-memory allocator (correct
     * for tests and the {@code *-inproc} adapters; a real app wires a JDBC-backed one -- see {@link
     * SequenceAllocator}'s own javadoc).
     */
    public ConfiguredConceptGatewaySemanticPolicy(
            List<ConceptDefinition> concepts, List<CompiledSequence> sequences, SequenceAllocator sequenceAllocator) {
        this(concepts, sequences, sequenceAllocator, List.of(), List.of());
    }

    private ConfiguredConceptGatewaySemanticPolicy(
            List<ConceptDefinition> concepts, List<CompiledSequence> sequences, SequenceAllocator sequenceAllocator,
            Collection<CompiledConcept> compiledConcepts, List<CompiledDomainType> domainTypes) {
        Map<String, CompiledConcept> compiledByName = new LinkedHashMap<>();
        for (CompiledConcept concept : compiledConcepts) {
            compiledByName.put(normalizeKey(concept.getName()), concept);
        }
        this.compiledConceptsByName = Map.copyOf(compiledByName);
        this.domainTypes = List.copyOf(domainTypes);
        Map<String, ConceptDefinition> byName = new LinkedHashMap<>();
        for (ConceptDefinition concept : concepts == null ? List.<ConceptDefinition>of() : concepts) {
            byName.put(normalizeKey(concept.name()), concept);
        }
        this.conceptsByName = Map.copyOf(byName);
        Map<String, CompiledSequence> sequencesByNameBuilder = new LinkedHashMap<>();
        for (CompiledSequence sequence : sequences == null ? List.<CompiledSequence>of() : sequences) {
            sequencesByNameBuilder.put(normalizeKey(sequence.name()), sequence);
        }
        this.sequencesByName = Map.copyOf(sequencesByNameBuilder);
        this.sequenceAllocator = Objects.requireNonNull(sequenceAllocator, "sequenceAllocator");
    }

    public static ConfiguredConceptGatewaySemanticPolicy empty() {
        return new ConfiguredConceptGatewaySemanticPolicy(List.of());
    }

    /**
     * Move 6 §7.5 (docs/MOVE6_TYPED_SURFACE_PLAN.md): builds the SAME governed policy every
     * generated app actually runs, directly from a {@link CompiledModel} -- moved here (kernel
     * already owns both this class and {@code CompiledModel}) from what had been RuntimeHost-only
     * wiring ({@code RuntimeConceptGatewaySemanticPolicies.fromCompiledModel}, which now delegates
     * to this), so it's reachable from a plain kernel-module unit test too, with no RuntimeHost
     * dependency. REG-83 shipped broken for nine commits because every existing unit test used a
     * gateway with no field-required/enum/lifecycle enforcement at all (a noop policy), so a real
     * bug in the write path had nothing to trip over -- prefer this over {@link #empty()} whenever
     * a test exercises save/patch/delete against a real compiled model.
     */
    public static ConfiguredConceptGatewaySemanticPolicy fromCompiledModel(CompiledModel compiledModel) {
        return fromCompiledModel(compiledModel, SequenceAllocator.inMemory());
    }

    /** R5.3: {@link #fromCompiledModel(CompiledModel)} with an explicit {@link SequenceAllocator}
     *  -- the production wiring path (see {@code NpdevCapabilityBindingConfig.conceptGateway},
     *  RuntimeHost) supplies a JDBC-backed one when a real DataSource is available. */
    public static ConfiguredConceptGatewaySemanticPolicy fromCompiledModel(
            CompiledModel compiledModel, SequenceAllocator sequenceAllocator) {
        if (compiledModel == null) {
            return empty();
        }
        List<ConceptDefinition> definitions = new ArrayList<>();
        for (CompiledConcept concept : compiledModel.getConcepts()) {
            definitions.add(toConceptDefinition(concept));
        }
        ConfiguredConceptGatewaySemanticPolicy policy = new ConfiguredConceptGatewaySemanticPolicy(
                definitions, compiledModel.getSequences(), sequenceAllocator,
                compiledModel.getConcepts(), compiledModel.getDomainTypes());
        policy.settings = compiledModel.getSettings();
        Map<String, List<OwnerLink>> owners = new LinkedHashMap<>();
        compiledModel.getAggregates().forEach(aggregate -> collectOwners(aggregate.root(), aggregate.collections(), owners));
        policy.ownersByConcept = owners;
        return policy;
    }

    private static void collectOwners(
            String parent, List<com.npdev.dsl.v1.compiled.CompiledAggregateCollection> collections,
            Map<String, List<OwnerLink>> owners) {
        for (com.npdev.dsl.v1.compiled.CompiledAggregateCollection collection : collections) {
            if (!"referenced".equalsIgnoreCase(collection.ownership()) && hasText(collection.childField())) {
                owners.computeIfAbsent(normalizeKey(collection.concept()), child -> new ArrayList<>())
                        .add(new OwnerLink(parent, collection.childField()));
            }
            collectOwners(collection.concept(), collection.collections(), owners);
        }
    }

    private static String ruleOf(ConceptDefinition concept, boolean read) {
        if (concept == null || concept.access() == null) {
            return null;
        }
        return read ? concept.access().read() : concept.access().write();
    }

    /** Whether some rule guards this concept's records: its own, or one of a parent that owns them. */
    private boolean isGuarded(String conceptName, boolean read, Set<String> seen) {
        String key = normalizeKey(conceptName);
        if (!seen.add(key)) {
            return false;
        }
        return hasText(ruleOf(conceptsByName.get(key), read)) || ownersByConcept.getOrDefault(key, List.of()).stream()
                .anyMatch(link -> isGuarded(link.parent(), read, seen));
    }

    /**
     * A composition child with no rule of its own follows its parent: every parent record it is in must admit the
     * caller. A record that is in no parent is not guarded by one.
     */
    private boolean parentsAdmit(
            String conceptName, Map<String, Object> row, ConceptGatewayRequestContext request,
            ParentRecordLookup lookup, boolean read, int depth) {
        for (OwnerLink link : ownersByConcept.getOrDefault(normalizeKey(conceptName), List.of())) {
            Object parentId = row.entrySet().stream()
                    .filter(entry -> entry.getKey().equalsIgnoreCase(link.childField()) && entry.getValue() != null)
                    .map(Map.Entry::getValue)
                    .findFirst()
                    .orElse(null);
            ConceptDefinition parent = conceptsByName.get(normalizeKey(link.parent()));
            if (parent == null || parentId == null || String.valueOf(parentId).isBlank()
                    || !isGuarded(link.parent(), read, new java.util.HashSet<>())) {
                continue;
            }
            if (depth > 64) {
                return false; // records that own each other
            }
            Map<String, Object> parentRow = lookup.find(request.tenantId(), parent.name(), String.valueOf(parentId))
                    .map(ConceptRecord::data)
                    .orElse(Map.of());
            String rule = ruleOf(parent, read);
            boolean admits = hasText(rule)
                    ? UserScopedExpressions.evaluate(rule, parentRow, request.executionContext(),
                            parentFieldsOf(parent, request.tenantId(), lookup))
                    : parentsAdmit(parent.name(), parentRow, request, lookup, read, depth + 1);
            if (!admits) {
                return false;
            }
        }
        return true;
    }

    private static ConceptDefinition toConceptDefinition(CompiledConcept concept) {
        Map<String, FieldDefinition> fields = new LinkedHashMap<>();
        for (CompiledField field : concept.getFields()) {
            fields.put(field.getName(), toFieldDefinition(field));
        }
        return new ConceptDefinition(
                concept.getName(),
                fields,
                invariantsOf(concept),
                lifecycleOf(concept.getLifecycle()),
                hiddenFieldsOf(fields),
                accessRulesOf(concept.getAccess())
        );
    }

    private static AccessRules accessRulesOf(CompiledConceptAccess access) {
        if (access == null) {
            return null;
        }
        return new AccessRules(access.getRead(), access.getWrite(), access.getDelete());
    }

    private static FieldDefinition toFieldDefinition(CompiledField field) {
        CompiledSchema schema = field.getSchema();
        List<String> enumValues = new ArrayList<>(field.getEnumValues());
        if (schema != null) {
            for (String enumValue : schema.getEnumValues()) {
                if (!enumValues.contains(enumValue)) {
                    enumValues.add(enumValue);
                }
            }
        }
        return new FieldDefinition(
                field.getName(),
                field.isRequired(),
                enumValues,
                schema == null ? null : schema.getDefaultValue(),
                schema == null ? null : schema.getDefaultExpression(),
                schema == null ? null : schema.getDerivedExpression(),
                // FORM P0-T5 (REG-339): `sensitive: true` is a runtime guarantee. A sensitive field with no read
                // rule of its own is omitted from every gateway read/list/query response; declaring
                // `access.read` on the field is the explicit grant that brings it back for whoever passes the rule.
                field.isSensitive() && (field.getAccess() == null || !hasText(field.getAccess().getRead())),
                field.getReferenceTarget(),
                fieldAccessRulesOf(field.getAccess()),
                field.getReferenceSemantics() != null && field.getReferenceSemantics().isLinkWithoutRead(),
                field.getReferenceSemantics() == null ? null : field.getReferenceSemantics().getVia()
        );
    }

    /** R5.5: a field's own declared {read, write} rule -- reuses {@link AccessRules}, the SAME
     *  two-property shape {@code concept.access} already uses, one rung down the ladder. */
    private static AccessRules fieldAccessRulesOf(CompiledFieldAccess access) {
        if (access == null) {
            return null;
        }
        return new AccessRules(access.getRead(), access.getWrite());
    }

    /**
     * One definition per rule, named by what the model says: the declared {@code name}, or -- for a rule without one --
     * the expression text itself. A refusal never carries a position ({@code expressionInvariant1}), which nobody can
     * find in a model. The concept's {@code expressionInvariants} repeat what {@code invariants} holds; each is matched
     * to its compiled rule (keeping that order) so a rule is judged once.
     */
    private static List<InvariantDefinition> invariantsOf(CompiledConcept concept) {
        Map<String, Deque<String>> namesByExpression = new LinkedHashMap<>();
        for (CompiledInvariant invariant : concept.getInvariants()) {
            if (hasText(invariant.getExpression())) {
                String expression = invariant.getExpression().trim();
                namesByExpression.computeIfAbsent(expression, key -> new ArrayDeque<>())
                        .add(hasText(invariant.getRef()) ? invariant.getRef() : expression);
            }
        }
        List<InvariantDefinition> invariants = new ArrayList<>();
        for (String expression : concept.getExpressionInvariants()) {
            if (hasText(expression)) {
                Deque<String> names = namesByExpression.get(expression.trim());
                String name = names == null || names.isEmpty() ? expression.trim() : names.poll();
                invariants.add(new InvariantDefinition(name, expression));
            }
        }
        namesByExpression.forEach((expression, names) ->
                names.forEach(name -> invariants.add(new InvariantDefinition(name, expression))));
        return List.copyOf(invariants);
    }

    private static LifecycleDefinition lifecycleOf(CompiledLifecycle lifecycle) {
        if (lifecycle == null || !hasText(lifecycle.getStatusField())) {
            return null;
        }
        List<String> states = new ArrayList<>();
        String initial = null;
        for (CompiledStateMachineState state : lifecycle.getStates()) {
            if (!hasText(state.getValue())) {
                continue;
            }
            states.add(state.getValue());
            if (state.isInitial()) {
                initial = state.getValue();
            }
        }
        if (initial == null && !states.isEmpty()) {
            initial = states.get(0);
        }
        Set<String> terminal = lifecycle.getStates().stream()
                .filter(state -> state.isTerminal() && hasText(state.getValue()))
                .map(CompiledStateMachineState::getValue)
                .collect(java.util.stream.Collectors.toSet());
        List<StateTransition> transitions = new ArrayList<>();
        Map<StateTransition, String> guards = new LinkedHashMap<>();
        Map<StateTransition, List<String>> requiredPayload = new LinkedHashMap<>();
        for (CompiledStateTransition transition : lifecycle.getTransitions()) {
            if (hasText(transition.getFrom()) && hasText(transition.getTo())) {
                StateTransition key = new StateTransition(transition.getFrom(), transition.getTo());
                transitions.add(key);
                if (hasText(transition.getGuard())) {
                    guards.put(key, transition.getGuard().trim());
                }
                List<String> needed = transition.getRequiredPayload().stream()
                        .filter(ConfiguredConceptGatewaySemanticPolicy::hasText)
                        .toList();
                if (!needed.isEmpty()) {
                    requiredPayload.put(key, needed);
                }
            }
        }
        return LifecycleDefinition.of(
                lifecycle.getStatusField(), initial, states, transitions, guards, requiredPayload).closedAt(terminal);
    }

    private static LinkedHashSet<String> hiddenFieldsOf(Map<String, FieldDefinition> fields) {
        LinkedHashSet<String> hiddenFields = new LinkedHashSet<>();
        for (FieldDefinition field : fields.values()) {
            if (field.hidden()) {
                hiddenFields.add(field.name());
            }
        }
        return hiddenFields;
    }

    @Override
    public ConceptSemanticDecision normalizeAndValidate(ConceptGatewayRequestContext request) {
        ConceptDefinition concept = concept(request);
        if (concept == null) {
            return ConceptSemanticDecision.allow(request.data());
        }

        // REG-274, on this path too: the domain type's normalization runs before any check, and what
        // passes is what gets stored.
        Map<String, Object> data = normalized(request);
        for (FieldDefinition field : concept.fields().values()) {
            Object value = data.get(field.name());
            if (field.required() && isBlankValue(value) && !canApplyDefault(concept, field)) {
                return ConceptSemanticDecision.deny(
                        "CONCEPT_FIELD_REQUIRED",
                        "Required concept field is missing: " + request.conceptName() + "." + field.name(),
                        Map.of("concept", request.conceptName(), "field", field.name())
                );
            }
            if (!field.enumValues().isEmpty() && !isBlankValue(value)
                    && field.enumValues().stream().noneMatch(item -> item.equals(String.valueOf(value)))) {
                return ConceptSemanticDecision.deny(
                        "CONCEPT_ENUM_INVALID",
                        "Concept field value is outside the declared enum: " + request.conceptName() + "." + field.name(),
                        Map.of("concept", request.conceptName(), "field", field.name(), "value", String.valueOf(value))
                );
            }
        }
        return ConceptSemanticDecision.allow(data);
    }

    /** The declared value rules (pattern, lengths, range, precision, check digits, type format). */
    @Override
    public ConceptSemanticDecision validateFieldRules(ConceptGatewayRequestContext request) {
        CompiledConcept compiled = compiledConceptsByName.get(normalizeKey(request.conceptName()));
        if (compiled == null) {
            return ConceptSemanticDecision.allow(request.data());
        }
        // Again, for the text a default or a derived expression added after normalizeAndValidate.
        Map<String, Object> data = normalized(request);
        List<String> violations = new ArrayList<>(ConceptFieldRules.writeViolations(compiled, data, request.id()));
        violations.addAll(blankedRequiredFields(concept(request), compiled, data));
        if (!violations.isEmpty()) {
            return ConceptSemanticDecision.deny(
                    "CONCEPT_FIELD_CONSTRAINT",
                    String.join("; ", violations),
                    Map.of("concept", request.conceptName(), "violations", List.copyOf(violations))
            );
        }
        return ConceptSemanticDecision.allow(data);
    }

    /** A flow write reaches no other check, so a required field it carries must not be blank. */
    private static List<String> blankedRequiredFields(
            ConceptDefinition concept, CompiledConcept compiled, Map<String, Object> data) {
        List<String> violations = new ArrayList<>();
        for (CompiledField declared : compiled.getFields()) {
            FieldDefinition field = concept == null ? null : concept.fields().get(declared.getName());
            if (field == null || !field.required() || declared.isId() || hasText(field.derivedExpression())
                    || !data.containsKey(field.name()) || !isBlankValue(data.get(field.name()))
                    || canApplyDefault(concept, field)) {
                continue;
            }
            violations.add("Entity " + compiled.getName() + ": required field '" + field.name() + "' is missing");
        }
        return violations;
    }

    private Map<String, Object> normalized(ConceptGatewayRequestContext request) {
        return ConceptFieldRules.normalizeDomainValues(
                compiledConceptsByName.get(normalizeKey(request.conceptName())), domainTypes, request.data());
    }

    @Override
    public ConceptSemanticDecision applyDefaultsAndDerivedValues(ConceptGatewayRequestContext request) {
        return applyDefaultsAndDerivedValues(request, ParentRecordLookup.NONE);
    }

    @Override
    public ConceptSemanticDecision applyDefaultsAndDerivedValues(
            ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        ConceptDefinition concept = concept(request);
        if (concept == null) {
            return ConceptSemanticDecision.allow(request.data());
        }

        Map<String, Object> data = new LinkedHashMap<>(request.data());
        List<String> defaults = new ArrayList<>();
        List<String> derived = new ArrayList<>();
        Map<String, Object> previousData = request.previousRecord().map(ConceptRecord::data).orElse(Map.of());
        // B33: a parentField default reads a record the row already names, so it is filled before anything derives
        // from it.
        fillParentDefaults(concept, data, previousData, request, parents, defaults);
        boolean update = request.previousRecord().isPresent();
        for (FieldDefinition field : concept.fields().values()) {
            // REG-279: a default fills a field when its row is CREATED. On an update a stored value is kept: for a
            // defaultExpression when the write leaves the field blank or out (so a nextNumber() identifier does not
            // change, or burn a counter value, on every save); for a literal default when the write leaves
            // it out. Sent blank over a value, a literal default is still what the write asks for. A blank that the
            // write leaves as it is (staysBlank) is not filled either.
            boolean stays = update && staysBlank(previousData, data, field.name());
            boolean defaulted = field.defaultValue() != null || hasText(field.defaultExpression());
            boolean keepStored = isBlankValue(data.get(field.name()))
                    && (stays && defaulted && !data.containsKey(field.name())
                            || !isBlankValue(previousData.get(field.name()))
                                    && (hasText(field.defaultExpression())
                                            || field.defaultValue() != null && !data.containsKey(field.name())));
            if (keepStored) {
                data.put(field.name(), previousData.get(field.name()));
            } else if (isBlankValue(data.get(field.name())) && !stays) {
                Object defaultValue = field.defaultValue();
                if (defaultValue == null && hasText(field.defaultExpression())
                        && !UserScopedExpressions.namesParentField(field.defaultExpression())) {
                    defaultValue = UserScopedExpressions.referencesUser(field.defaultExpression())
                            ? ValueExpressionEvaluator.evaluate(field.defaultExpression(), data, request.executionContext())
                            : evaluateFieldDefault(field.defaultExpression(), data, request.tenantId());
                }
                if (defaultValue != null) {
                    data.put(field.name(), defaultValue);
                    defaults.add(field.name());
                }
            }
            if (hasText(field.derivedExpression())) {
                Object derivedValue = evaluateValueExpression(field.derivedExpression(), overlaid(previousData, data));
                if (derivedValue != null) {
                    data.put(field.name(), derivedValue);
                    derived.add(field.name());
                }
            }
        }
        // A reference the loop itself filled (from $user, say) is read now.
        fillParentDefaults(concept, data, previousData, request, parents, defaults);
        // Derived over the row as it will be stored: an update sends only some of its fields, and a rollup keeps its
        // stored value.
        Map<String, Object> row = overlaid(previousData, data);
        platformKeptFields(concept.name()).forEach(kept -> {
            if (previousData.containsKey(kept)) {
                row.put(kept, previousData.get(kept));
            }
        });
        deriveUntilStable(concept, row, field -> evaluateValueExpression(field.derivedExpression(), row))
                .forEach((name, value) -> {
                    data.put(name, value);
                    if (!derived.contains(name)) {
                        derived.add(name);
                    }
                });
        // A required field passed the earlier check because it has a default; a parentField default that found no
        // record left it empty, so a create is refused here instead of storing it blank.
        if (request.previousRecord().isEmpty()) {
            for (FieldDefinition field : concept.fields().values()) {
                if (field.required() && field.defaultValue() == null && isBlankValue(data.get(field.name()))
                        && UserScopedExpressions.namesParentField(field.defaultExpression())) {
                    return ConceptSemanticDecision.deny(
                            "CONCEPT_FIELD_REQUIRED",
                            "Required concept field is missing: " + request.conceptName() + "." + field.name(),
                            Map.of("concept", request.conceptName(), "field", field.name()));
                }
            }
        }
        return new ConceptSemanticDecision(
                true,
                "allowed",
                "allowed",
                data,
                List.of(),
                defaults,
                derived,
                null,
                Map.of()
        );
    }

    private static Map<String, Object> overlaid(Map<String, Object> stored, Map<String, Object> written) {
        Map<String, Object> row = new LinkedHashMap<>(stored);
        row.putAll(written);
        return row;
    }

    /**
     * The row the {@code access.write} rules of a create are asked about. It fills in the order of
     * {@link #applyDefaultsAndDerivedValues(ConceptGatewayRequestContext, ParentRecordLookup)}, then the lifecycle's
     * initial state; as there, an empty text is no value. One difference: a {@code nextNumber()} default is left blank,
     * because asking must not use a number.
     */
    @Override
    public Map<String, Object> rowForCreateRules(ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        ConceptDefinition concept = concept(request);
        if (concept == null || request.previousRecord().isPresent() || !hasWriteRules(concept)
                || ExecutionContext.isSeeding(request.executionContext())) {
            return request.data();
        }
        Map<String, Object> row = new LinkedHashMap<>(normalized(request));
        fillParentRuleDefaults(concept, row, request, parents);
        for (FieldDefinition field : concept.fields().values()) {
            if (isBlankValue(row.get(field.name()))) {
                Object value = ruleDefault(field, row, request);
                if (value != null) {
                    row.put(field.name(), value);
                }
            }
            deriveForRules(field, row);
        }
        // A reference filled just above (from $user, say) is read now, and what derives is computed as far as the
        // stored row's is.
        fillParentRuleDefaults(concept, row, request, parents);
        deriveUntilStable(concept, row, field -> valueForRules(field, row));
        LifecycleDefinition lifecycle = concept.lifecycle();
        if (lifecycle != null && hasText(lifecycle.statusField()) && hasText(lifecycle.initialState())
                && isBlankValue(row.get(lifecycle.statusField()))) {
            row.put(lifecycle.statusField(), lifecycle.initialState());
        }
        return normalized(request.withData(row));
    }

    private static boolean hasWriteRules(ConceptDefinition concept) {
        return concept.access() != null && hasText(concept.access().write())
                || concept.fields().values().stream()
                        .anyMatch(field -> field.access() != null && hasText(field.access().write()));
    }

    /** The declared default of a create, or null; one that cannot be computed leaves the field blank, so rules refuse. */
    private Object ruleDefault(
            FieldDefinition field, Map<String, Object> row, ConceptGatewayRequestContext request) {
        String expression = field.defaultExpression();
        if (field.defaultValue() != null) {
            return field.defaultValue();
        }
        if (!hasText(expression) || UserScopedExpressions.namesParentField(expression)
                || NEXT_NUMBER_PATTERN.matcher(expression.trim()).matches()) {
            return null;
        }
        try {
            return UserScopedExpressions.referencesUser(expression)
                    ? ValueExpressionEvaluator.evaluate(expression, row, request.executionContext())
                    : evaluateFieldDefault(expression, row, request.tenantId());
        } catch (RuntimeException noValue) {
            return null;
        }
    }

    private static void deriveForRules(FieldDefinition field, Map<String, Object> row) {
        if (hasText(field.derivedExpression())) {
            Object derived = valueForRules(field, row);
            if (derived != null) {
                row.put(field.name(), derived);
            }
        }
    }

    private static Object valueForRules(FieldDefinition field, Map<String, Object> row) {
        try {
            return evaluateValueExpression(field.derivedExpression(), row);
        } catch (RuntimeException noValue) {
            // The write itself reports an expression that cannot be computed.
            return null;
        }
    }

    /**
     * Puts the derived values into {@code row} until nothing moves: one may read another, and the fields are in no
     * order. The row a rule is asked about and the row that is stored are both computed here, so they cannot differ in
     * how far a chain of derived values got. Answers the fields {@code valueOf} gave a value.
     */
    private static Map<String, Object> deriveUntilStable(
            ConceptDefinition concept, Map<String, Object> row, Function<FieldDefinition, Object> valueOf) {
        Map<String, Object> derived = new LinkedHashMap<>();
        boolean moved = true;
        for (int pass = 0; moved && pass < concept.fields().size(); pass++) {
            moved = false;
            for (FieldDefinition field : concept.fields().values()) {
                Object value = hasText(field.derivedExpression()) ? valueOf.apply(field) : null;
                if (value != null) {
                    derived.put(field.name(), value);
                    moved |= !Objects.equals(row.put(field.name(), value), value);
                }
            }
        }
        return derived;
    }

    private boolean fillParentRuleDefaults(
            ConceptDefinition concept,
            Map<String, Object> row,
            ConceptGatewayRequestContext request,
            ParentRecordLookup parents) {
        boolean filled = false;
        for (FieldDefinition field : concept.fields().values()) {
            if (field.defaultValue() != null || !UserScopedExpressions.namesParentField(field.defaultExpression())
                    || !isBlankValue(row.get(field.name()))) {
                continue;
            }
            Object value = evaluateParentDefault(concept.name(), field.defaultExpression(), row, request.tenantId(),
                    request.executionContext(), parents);
            if (value != null) {
                row.put(field.name(), value);
                filled = true;
            }
        }
        return filled;
    }

    /** True when at least one {@code parentField} default found a value. Same create/keep rules as the other defaults. */
    private boolean fillParentDefaults(
            ConceptDefinition concept,
            Map<String, Object> data,
            Map<String, Object> previousData,
            ConceptGatewayRequestContext request,
            ParentRecordLookup parents,
            List<String> defaults) {
        boolean filled = false;
        for (FieldDefinition field : concept.fields().values()) {
            if (field.defaultValue() != null || !UserScopedExpressions.namesParentField(field.defaultExpression())
                    || !isBlankValue(data.get(field.name())) || !isBlankValue(previousData.get(field.name()))) {
                continue;
            }
            // A null sent back is still filled here: this write can be the one that names the parent.
            boolean nullSentBack = data.containsKey(field.name()) && data.get(field.name()) == null
                    && !EmptiedStaysEmpty.active();
            if (request.previousRecord().isPresent() && !nullSentBack
                    && staysBlank(previousData, data, field.name())) {
                continue;
            }
            Object value = evaluateParentDefault(concept.name(), field.defaultExpression(), data, request.tenantId(),
                    request.executionContext(), parents);
            if (value != null) {
                data.put(field.name(), value);
                defaults.add(field.name());
                filled = true;
            }
        }
        return filled;
    }

    @Override
    public Object evaluateParentDefault(
            String conceptName,
            String expression,
            Map<String, Object> data,
            String tenantId,
            ExecutionContext context,
            ParentRecordLookup parents) {
        ConceptDefinition concept = conceptsByName.get(normalizeKey(conceptName));
        if (concept == null || parents == null) {
            return null;
        }
        // A default copies a value into a row the caller gets to see, so it is read as they would read it: their roles
        // must permit the concept (the platform's own principal keeps its authority), its access.read the record, and
        // a field they may not see is not there.
        ExecutionContext reader = parents.copyReader(context);
        ParentRecordLookup readable = (tenant, target, id) -> {
            if (!ExecutionContext.isSystem(reader) && !parents.rolePermitsRead(target, reader)) {
                return Optional.empty();
            }
            ConceptGatewayRequestContext read = new ConceptGatewayRequestContext(
                    ConceptGatewayOperation.READ, target, id, tenant, Map.of(), reader, Optional.empty());
            return parents.find(tenant, target, id)
                    .filter(parent -> isRowReadable(parent, read, parents))
                    .map(parent -> filterVisibleFields(parent, read));
        };
        try {
            return ValueExpressionEvaluator.evaluateWithParents(
                    expression, data, context, parentFieldsOf(concept, tenantId, readable));
        } catch (ComputedExpression.ExpressionException noValue) {
            return null;
        }
    }

    @Override
    public ConceptSemanticDecision validateLifecycleTransition(ConceptGatewayRequestContext request) {
        ConceptDefinition concept = concept(request);
        if (concept == null || concept.lifecycle() == null || !hasText(concept.lifecycle().statusField())) {
            return ConceptSemanticDecision.allow(request.data());
        }

        LifecycleDefinition lifecycle = concept.lifecycle();
        Map<String, Object> data = new LinkedHashMap<>(request.data());
        String statusField = lifecycle.statusField();
        String previous = request.previousRecord()
                .map(record -> stringValue(record.data().get(statusField)))
                .filter(ConfiguredConceptGatewaySemanticPolicy::hasText)
                .orElse(null);
        String next = stringValue(data.get(statusField));

        List<String> defaults = new ArrayList<>();
        if (!hasText(next) && previous == null && hasText(lifecycle.initialState())) {
            next = lifecycle.initialState();
            data.put(statusField, next);
            defaults.add(statusField);
        }

        // Emptying a set status would leave the next save with no "from": no transition and no guard would be asked.
        if (previous != null && data.containsKey(statusField) && !hasText(next)) {
            return ConceptSemanticDecision.deny(
                    "CONCEPT_LIFECYCLE_STATE_INVALID",
                    "Concept lifecycle status cannot be emptied: " + statusField,
                    Map.of("concept", request.conceptName(), "statusField", statusField, "state", "")
            );
        }

        if (!hasText(next) || Objects.equals(previous, next)) {
            return new ConceptSemanticDecision(
                    true,
                    "allowed",
                    "allowed",
                    data,
                    List.of(),
                    defaults,
                    List.of(),
                    previous == null && hasText(next) ? "null->" + next : null,
                    Map.of()
            );
        }

        if (!lifecycle.states().isEmpty() && !lifecycle.states().contains(next)) {
            return ConceptSemanticDecision.deny(
                    "CONCEPT_LIFECYCLE_STATE_INVALID",
                    "Concept lifecycle target state is not declared: " + next,
                    Map.of("concept", request.conceptName(), "statusField", statusField, "state", next)
            );
        }

        if (previous != null && !lifecycle.transitions().contains(new StateTransition(previous, next))) {
            return ConceptSemanticDecision.deny(
                    "CONCEPT_LIFECYCLE_TRANSITION_INVALID",
                    "Concept lifecycle transition is not allowed: " + previous + " -> " + next,
                    Map.of("concept", request.conceptName(), "statusField", statusField, "from", previous, "to", next)
            );
        }

        // REG-397: the transition's requiredPayload and guard, as the REST update holds them, on every write path that
        // reaches here (panels, procedures, flows, import). Judged on the row as it will be stored.
        ConceptSemanticDecision refused = previous == null ? null
                : transitionRefusal(request, lifecycle, new StateTransition(previous, next), data);
        if (refused != null) {
            return refused;
        }

        return new ConceptSemanticDecision(
                true,
                "allowed",
                "allowed",
                data,
                List.of(),
                defaults,
                List.of(),
                (previous == null ? "null" : previous) + "->" + next,
                Map.of()
        );
    }

    @Override
    public ConceptSemanticDecision validateCreateState(ConceptGatewayRequestContext request) {
        ConceptDefinition concept = concept(request);
        if (concept == null || concept.lifecycle() == null || !hasText(concept.lifecycle().statusField())) {
            return ConceptSemanticDecision.allow(request.data());
        }
        String statusField = concept.lifecycle().statusField();
        String initial = concept.lifecycle().initialState();
        String asked = stringValue(request.data().get(statusField));
        // A state the lifecycle does not declare is left to validateLifecycleTransition, which refuses it for everyone.
        if (!hasText(asked) || !hasText(initial) || initial.equals(asked)
                || !concept.lifecycle().states().isEmpty() && !concept.lifecycle().states().contains(asked)) {
            return ConceptSemanticDecision.allow(request.data());
        }
        CompiledConcept compiled = compiledConceptsByName.get(normalizeKey(request.conceptName()));
        return ConceptSemanticDecision.deny(
                "CONCEPT_LIFECYCLE_CREATE_STATE_INVALID",
                RuleRefusalText.createRefused(
                        settings, compiled, statusField, initial, asked, request.executionContext().locale()),
                Map.of("concept", request.conceptName(), "statusField", statusField, "state", asked, "initial", initial)
        );
    }

    /**
     * Why this status change may not happen, or null. A guard that names the acting user is not asked of the seeder
     * (it writes rows that are other people's); everything else is a fact about the row and holds for every writer.
     */
    private ConceptSemanticDecision transitionRefusal(
            ConceptGatewayRequestContext request,
            LifecycleDefinition lifecycle,
            StateTransition step,
            Map<String, Object> written
    ) {
        String guard = lifecycle.guards().get(step);
        List<String> needed = lifecycle.requiredPayload().getOrDefault(step, List.of());
        if (guard == null && needed.isEmpty()) {
            return null;
        }
        Map<String, Object> write = new LinkedHashMap<>(written);
        platformKeptFields(request.conceptName()).forEach(write::remove); // a rollup a writer sends is not the value
        Map<String, Object> row = new LinkedHashMap<>(
                request.previousRecord().map(ConceptRecord::data).orElse(Map.of()));
        row.putAll(write);
        String statusField = lifecycle.statusField();
        CompiledConcept compiled = compiledConceptsByName.get(normalizeKey(request.conceptName()));
        String locale = request.executionContext().locale();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("concept", request.conceptName());
        details.put("statusField", statusField);
        details.put("from", step.from());
        details.put("to", step.to());

        List<String> missing = needed.stream()
                .filter(field -> row.get(field) == null || row.get(field) instanceof String text && text.isBlank())
                .toList();
        if (!missing.isEmpty()) {
            details.put("field", String.join(", ", missing));
            return ConceptSemanticDecision.deny(
                    "CONCEPT_LIFECYCLE_PAYLOAD_REQUIRED",
                    RuleRefusalText.needs(settings, compiled, statusField, step.to(), missing, locale),
                    details);
        }
        boolean namesUser = UserScopedExpressions.referencesUser(guard);
        if (guard == null || namesUser && ExecutionContext.isSeeding(request.executionContext())) {
            return null;
        }
        // Who may is also read from the record as it was: the save that asks for the change cannot name its own judge.
        Map<String, Object> asItWas = new LinkedHashMap<>(row);
        Map<String, Object> stored = request.previousRecord().map(ConceptRecord::data).orElse(Map.of());
        UserScopedExpressions.fieldsComparedWithUser(guard).forEach(field -> asItWas.put(field, stored.get(field)));
        if (UserScopedExpressions.evaluate(guard, row, request.executionContext())
                && UserScopedExpressions.evaluate(guard, asItWas, request.executionContext())) {
            return null;
        }
        details.put("guard", guard);
        return ConceptSemanticDecision.deny(
                "CONCEPT_LIFECYCLE_GUARD_FAILED",
                namesUser
                        ? RuleRefusalText.notAllowed(settings, compiled, statusField, step.from(), step.to(), locale)
                        : RuleRefusalText.changeRefused(settings, compiled, statusField, step.from(), step.to(),
                                RuleRefusalText.fieldsNamedBy(compiled, guard), locale),
                details);
    }

    @Override
    public ConceptSemanticDecision evaluateRuleProfiles(
            ConceptGatewayRequestContext request,
            List<ConceptRuleProfile> ruleProfiles
    ) {
        return evaluateRuleProfiles(request, ruleProfiles, ParentRecordLookup.NONE);
    }

    @Override
    public ConceptSemanticDecision evaluateRuleProfiles(
            ConceptGatewayRequestContext request,
            List<ConceptRuleProfile> ruleProfiles,
            ParentRecordLookup parents
    ) {
        ConceptDefinition concept = concept(request);
        if (concept == null || concept.invariants().isEmpty()) {
            return allowWithSemanticDetails(request, ruleProfiles, List.of(), "noRulesConfigured");
        }
        if (request.operation() == ConceptGatewayOperation.READ || request.operation() == ConceptGatewayOperation.LIST) {
            List<Map<String, Object>> rules = new ArrayList<>();
            for (InvariantDefinition invariant : concept.invariants()) {
                rules.add(ruleDetail(invariant, "notAppliedToQueryOperation", true));
            }
            return allowWithSemanticDetails(request, ruleProfiles, rules, "queryRestrictionsExplicit");
        }

        Map<String, Object> facts = new LinkedHashMap<>(request.data());
        facts.put("operation", request.operation().name().toLowerCase(Locale.ROOT));
        facts.put("concept", request.conceptName());
        facts.put("tenantId", request.tenantId());
        List<Map<String, Object>> rulesEvaluated = new ArrayList<>();
        for (InvariantDefinition invariant : concept.invariants()) {
            String expression = invariant.expression();
            // B33: a delete writes nothing, and a referenced record that changed since must not pin the row.
            if (request.operation() == ConceptGatewayOperation.DELETE
                    && UserScopedExpressions.namesParentField(expression)) {
                rulesEvaluated.add(ruleDetail(invariant, "notAppliedToDelete", true));
                continue;
            }
            // ENG-7: the same ComputedExpression grammar the CRUD path's kernel CEL engine uses. Only
            // a store-dependent function (conflicts/overlapsProvider, scope.exists, ...) or a
            // non-boolean/unparseable expression yields no verdict; those stay enforced by the kernel
            // CEL engine (see GeneratedCrudRuntimeSupport.enforceWithKernel), so we skip rather than
            // deny instead of double-rejecting on something this gateway cannot evaluate.
            boolean readsReferenced = UserScopedExpressions.namesParentField(expression);
            // B33: a write may carry only what it changes, so the reference is looked for in the row as it will be.
            Map<String, Object> subject = facts;
            if (readsReferenced && request.previousRecord().isPresent()) {
                subject = new LinkedHashMap<>(request.previousRecord().get().data());
                subject.putAll(facts);
            }
            Boolean verdict = evaluateInvariant(expression, subject,
                    readsReferenced ? parentFieldsOf(concept, request.tenantId(), parents) : null);
            if (verdict == null) {
                rulesEvaluated.add(ruleDetail(invariant, "skippedUnsupportedExpression", true));
                continue;
            }
            boolean passed = verdict;
            rulesEvaluated.add(ruleDetail(invariant, passed ? "passed" : "failed", passed));
            if (!passed) {
                CompiledConcept compiled = compiledConceptsByName.get(normalizeKey(request.conceptName()));
                return ConceptSemanticDecision.deny(
                        "CONCEPT_INVARIANT_REJECTED",
                        RuleRefusalText.refused(settings, compiled, RuleRefusalText.fieldsNamedBy(compiled, expression),
                                request.executionContext().locale()),
                        Map.of(
                                "concept", request.conceptName(),
                                "invariant", invariant.name(),
                                "expression", expression,
                                "operation", request.operation().name(),
                                "rulesEvaluated", rulesEvaluated
                        )
                ).withRuleProfiles(ruleProfiles);
            }
        }
        return allowWithSemanticDetails(request, ruleProfiles, rulesEvaluated, "allowed");
    }

    @Override
    public ConceptSemanticDecision refuseUnreadableReferences(
            ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        ConceptDefinition concept = concept(request);
        if (concept == null || ExecutionContext.isSeeding(request.executionContext())
                || ExecutionContext.isSystem(request.executionContext())) {
            return ConceptSemanticDecision.allow(request.data());
        }
        Map<String, Object> stored = request.previousRecord().map(ConceptRecord::data).orElse(Map.of());
        for (InvariantDefinition invariant : concept.invariants()) {
            for (String referenceField : UserScopedExpressions.parentReferences(invariant.expression())) {
                FieldDefinition field = concept.fields().get(referenceField);
                Object id = request.data().get(referenceField);
                // linkWithoutRead: the model lets the writer point at a row it cannot read, here as on REST.
                if (field == null || field.referenceTarget() == null || field.linkWithoutRead() || isBlankValue(id)
                        || String.valueOf(id).equals(String.valueOf(stored.get(referenceField)))) {
                    continue;
                }
                Optional<ConceptRecord> target =
                        parents.find(request.tenantId(), field.referenceTarget(), String.valueOf(id));
                if (target.isPresent() && !isRowReadable(target.get(), new ConceptGatewayRequestContext(
                        ConceptGatewayOperation.READ, field.referenceTarget(), target.get().id(), request.tenantId(),
                        Map.of(), request.executionContext(), Optional.empty()), parents)) {
                    CompiledConcept compiled = compiledConceptsByName.get(normalizeKey(request.conceptName()));
                    return ConceptSemanticDecision.deny(
                            "CONCEPT_INVARIANT_REJECTED",
                            RuleRefusalText.refused(settings, compiled,
                                    RuleRefusalText.fieldsNamedBy(compiled, invariant.expression()),
                                    request.executionContext().locale()),
                            Map.of("concept", request.conceptName(), "invariant", invariant.name(),
                                    "operation", request.operation().name()));
                }
            }
        }
        return refuseUnreadableTargets(concept, request, stored, parents);
    }

    /** REG-400: the second half of {@link #refuseUnreadableReferences}, for a reference no invariant reads through. */
    private ConceptSemanticDecision refuseUnreadableTargets(
            ConceptDefinition concept, ConceptGatewayRequestContext request, Map<String, Object> stored,
            ParentRecordLookup parents) {
        for (FieldDefinition field : concept.fields().values()) {
            String target = field.referenceTarget();
            // A built-in pack target (identity::User) is never labelled, so pointing at one discloses nothing.
            if (target == null || field.linkWithoutRead() || !hasRowReadScope(target)
                    || ReferenceLabelSpec.isBuiltinPackConcept(target)) {
                continue;
            }
            Object value = request.data().get(field.name());
            if (isBlankValue(value) || String.valueOf(value).equals(String.valueOf(stored.get(field.name())))) {
                continue;
            }
            List<ConceptRecord> named = field.via() == null || field.via().isBlank() || "id".equalsIgnoreCase(field.via())
                    ? parents.find(request.tenantId(), target, String.valueOf(value)).stream().toList()
                    : parents.findByValue(request.tenantId(), target, field.via(), String.valueOf(value));
            // No row by that value is the store's to refuse, or not: nothing hidden would be named.
            if (named.isEmpty() || (parents.rolePermitsRead(target, request.executionContext())
                    && named.stream().anyMatch(row -> isRowReadable(row, new ConceptGatewayRequestContext(
                            ConceptGatewayOperation.READ, target, row.id(), request.tenantId(), Map.of(),
                            request.executionContext(), Optional.empty()), parents)))) {
                continue;
            }
            CompiledConcept compiled = compiledConceptsByName.get(normalizeKey(request.conceptName()));
            return ConceptSemanticDecision.deny(
                    "CONCEPT_INVARIANT_REJECTED",
                    RuleRefusalText.refused(settings, compiled, List.of(field.name()), request.executionContext().locale()),
                    Map.of("concept", request.conceptName(), "invariant", "bond_target_not_found",
                            "operation", request.operation().name()));
        }
        return ConceptSemanticDecision.allow(request.data());
    }

    @Override
    public ConceptRecord filterVisibleFields(ConceptRecord record, ConceptGatewayRequestContext request) {
        ConceptDefinition concept = concept(request);
        if (concept == null || (concept.hiddenFields().isEmpty() && !hasFieldReadAccessRules(concept))) {
            return record;
        }
        Map<String, Object> visible = new LinkedHashMap<>(record.data());
        for (String hiddenField : concept.hiddenFields()) {
            visible.remove(hiddenField);
        }
        // R5.5: field-level read authorization -- evaluated against the RECORD'S OWN RAW data
        // (record.data(), not the partially-filtered `visible` map), same reasoning LNCH-13's
        // row-level check already documents above: a hidden field the rule references, or a field
        // whose own access.read rule references ANOTHER field this loop hasn't reached yet, must
        // still be visible to the expression itself. A denied field is OMITTED from the response
        // entirely (removed from `visible`), never returned masked/null -- returning it as null
        // would still confirm to the caller that a value is present, just not what it is; the
        // caller cannot tell a denied field apart from a field that was never set.
        for (FieldDefinition field : concept.fields().values()) {
            if (field.access() == null || !hasText(field.access().read())) {
                continue;
            }
            if (!visible.containsKey(field.name())) {
                continue;
            }
            if (!evaluateAccessRule(field.access().read(), record.data(), request.executionContext())) {
                visible.remove(field.name());
            }
        }
        // The row version stays: without it, a write by someone who is not shown every field was never compared with
        // what is stored, and took back a change made meanwhile.
        return new ConceptRecord(record.conceptName(), record.id(), record.tenantId(), visible, record.rowVersion());
    }

    /** R5.5: does ANY field on this concept declare a {@code field.access.read} rule? Guards the
     *  fast path in {@link #filterVisibleFields} the same way {@link #hasRowReadScope} guards
     *  {@code query}'s extra count -- a concept with no field-level read rule at all pays nothing
     *  extra. */
    private static boolean hasFieldReadAccessRules(ConceptDefinition concept) {
        for (FieldDefinition field : concept.fields().values()) {
            if (field.access() != null && hasText(field.access().read())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean isRowReadable(ConceptRecord record, ConceptGatewayRequestContext request) {
        return isRowReadable(record, request, ParentRecordLookup.NONE);
    }

    @Override
    public boolean isRowReadable(
            ConceptRecord record, ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        ConceptDefinition concept = concept(request);
        // Symmetric with isRowWritable: the seeder writes rows owned by real users, so its
        // insert-if-empty probe (ModelSeedRunner) must see them too -- under an owner-scoped read
        // rule every seeded row was invisible to "system:seed", the concept looked empty on every
        // boot, and the seeds were inserted again (7 copies of Pigmentampas' demo mosaic).
        if (ExecutionContext.isSeeding(request.executionContext())) {
            return true;
        }
        if (concept == null) {
            return true;
        }
        if (concept.access() == null || !hasText(concept.access().read())) {
            return parentsAdmit(concept.name(), record.data(), request, parents, true, 0);
        }
        String rule = concept.access().read();
        if (!UserScopedExpressions.namesParentField(rule)) {
            return evaluateAccessRule(rule, record.data(), request.executionContext());
        }
        return UserScopedExpressions.evaluate(rule, record.data(), request.executionContext(),
                parentFieldsOf(concept, request.tenantId(), parents));
    }

    @Override
    public boolean hasRowReadScope(String conceptName) {
        return conceptsByName.containsKey(normalizeKey(conceptName))
                && isGuarded(conceptName, true, new java.util.HashSet<>());
    }

    @Override
    public Map<String, String> rowRuleReferences(String conceptName) {
        ConceptDefinition concept = conceptsByName.get(normalizeKey(conceptName));
        if (concept == null) {
            return Map.of();
        }
        Map<String, String> references = new LinkedHashMap<>();
        ownersByConcept.getOrDefault(normalizeKey(conceptName), List.of())
                .forEach(link -> references.put(link.childField(), link.parent()));
        for (String rule : concept.access() == null ? List.<String>of() : java.util.Arrays.asList(
                concept.access().read(), concept.access().write(), concept.access().delete())) {
            for (String referenceField : UserScopedExpressions.parentReferences(rule)) {
                resolveReferenceTarget(concept.name(), referenceField)
                        .ifPresent(target -> references.put(referenceField, target));
            }
        }
        return references;
    }

    @Override
    public Map<String, List<String>> fileFields() {
        Map<String, List<String>> fields = new LinkedHashMap<>();
        compiledConceptsByName.values().forEach(concept -> {
            List<String> names = concept.getFields().stream()
                    .filter(field -> "file".equalsIgnoreCase(field.getDslType()))
                    .map(CompiledField::getName)
                    .toList();
            if (!names.isEmpty()) {
                fields.put(concept.getName(), names);
            }
        });
        return fields;
    }

    @Override
    public String fileRefusal(String conceptName, String field, String locale) {
        return RuleRefusalText.fileRefused(
                settings, compiledConceptsByName.get(normalizeKey(conceptName)), field, locale);
    }

    @Override
    public java.util.Set<String> neverReadableFields(String conceptName) {
        ConceptDefinition concept = conceptsByName.get(normalizeKey(conceptName));
        if (concept == null) {
            return java.util.Set.of();
        }
        return concept.hiddenFields().stream()
                .map(name -> name.toLowerCase(java.util.Locale.ROOT))
                .collect(java.util.stream.Collectors.toSet());
    }

    @Override
    public java.util.Set<String> fieldsNotShownOnEveryRecord(String conceptName, ExecutionContext context) {
        ConceptDefinition concept = conceptsByName.get(normalizeKey(conceptName));
        if (concept == null) {
            return java.util.Set.of();
        }
        java.util.Set<String> roles = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        roles.addAll(context.roles());
        java.util.Set<String> notShown = new java.util.LinkedHashSet<>(neverReadableFields(conceptName));
        for (FieldDefinition field : concept.fields().values()) {
            String rule = field.access() == null ? null : field.access().read();
            // Only role checks and literals admit a caller whatever the record holds; anything else reads the record.
            if (hasText(rule) && !com.npdev.dsl.v1.query.AccessReadPredicate
                    .translate(rule, "", context.actorId(), context.tenantId(), roles::contains)
                    .map(shown -> shown.kind() == com.npdev.dsl.v1.query.AccessReadPredicate.Kind.ALL)
                    .orElse(false)) {
                notShown.add(field.name().toLowerCase(Locale.ROOT));
            }
        }
        return notShown;
    }

    @Override
    public String hiddenFieldRefusal(String conceptName, String field, String locale) {
        return RuleRefusalText.fieldNotShown(
                settings, compiledConceptsByName.get(normalizeKey(conceptName)), field, locale);
    }

    @Override
    public java.util.Set<String> recordDependentReadFields(String conceptName) {
        ConceptDefinition concept = conceptsByName.get(normalizeKey(conceptName));
        if (concept == null) {
            return java.util.Set.of();
        }
        return concept.fields().values().stream()
                .filter(field -> field.access() != null && hasText(field.access().read()))
                .map(field -> field.name().toLowerCase(java.util.Locale.ROOT))
                .collect(java.util.stream.Collectors.toSet());
    }

    @Override
    public Optional<String> rowReadRule(String conceptName) {
        ConceptDefinition concept = conceptsByName.get(normalizeKey(conceptName));
        if (concept == null || !hasRowReadScope(conceptName)) {
            return Optional.empty();
        }
        if (concept.access() != null && hasText(concept.access().read())) {
            return Optional.of(concept.access().read());
        }
        // An inherited rule reads the parent record, and says so in those terms: nothing pushes it into SQL, so a
        // total judges record by record and a live notice asks who may read.
        String childField = ownersByConcept.get(normalizeKey(conceptName)).get(0).childField();
        return Optional.of("parentField('" + childField + "', 'id') != null");
    }

    @Override
    public Optional<String> resolveReferenceTarget(String conceptName, String fieldName) {
        ConceptDefinition concept = conceptsByName.get(normalizeKey(conceptName));
        if (concept == null) {
            return Optional.empty();
        }
        FieldDefinition field = concept.fields().get(fieldName);
        if (field == null || field.referenceTarget() == null || field.referenceTarget().isBlank()) {
            return Optional.empty();
        }
        return Optional.of(field.referenceTarget());
    }

    @Override
    public boolean isRowWritable(ConceptGatewayRequestContext request) {
        return isRowWritable(request, ParentRecordLookup.NONE);
    }

    @Override
    public boolean isRowWritable(ConceptGatewayRequestContext request, ParentRecordLookup lookup) {
        return writeRuleAdmits(request, lookup) && closedState(request, false) == null;
    }

    /** What {@code access.write} alone says of {@code request}. */
    private boolean writeRuleAdmits(ConceptGatewayRequestContext request, ParentRecordLookup lookup) {
        ConceptDefinition concept = concept(request);
        if (ExecutionContext.isSeeding(request.executionContext())) {
            return true;
        }
        if (concept == null) {
            return true;
        }
        if (concept.access() == null || !hasText(concept.access().write())) {
            // No rule of its own: the parent it is in, and the parent it is being put in, must both admit the caller.
            Map<String, Object> incoming = normalized(request);
            if (request.previousRecord().isEmpty()) {
                return parentsAdmit(concept.name(), incoming, request, lookup, false, 0);
            }
            Map<String, Object> before = request.previousRecord().get().data();
            Map<String, Object> after = new LinkedHashMap<>(before);
            after.putAll(incoming);
            return parentsAdmit(concept.name(), before, request, lookup, false, 0)
                    && (after.equals(before) || parentsAdmit(concept.name(), after, request, lookup, false, 0));
        }
        // Create: the incoming data. Update/delete: the stored row AND the row as it will be written
        // (stored row overlaid with the incoming data) -- see the interface javadoc for why: a
        // caller must not modify/delete a row outside their own scope, NOR create one claiming
        // ownership outside it, NOR rewrite a row they own so it falls outside it (SEC-16).
        UserScopedExpressions.ParentFields parents = parentFieldsOf(concept, request.tenantId(), lookup);
        Optional<ConceptRecord> previous = request.previousRecord();
        // A domain type's normalization runs before the store, so the rule reads what will be stored ("hq " is "HQ").
        Map<String, Object> sent = normalized(request);
        if (previous.isEmpty()) {
            return UserScopedExpressions.evaluate(
                    concept.access().write(), sent, request.executionContext(), parents);
        }
        Map<String, Object> stored = previous.get().data();
        if (!UserScopedExpressions.evaluate(concept.access().write(), stored, request.executionContext(), parents)) {
            return false;
        }
        Map<String, Object> written = new LinkedHashMap<>(stored);
        written.putAll(sent);
        return written.equals(stored)
                || UserScopedExpressions.evaluate(concept.access().write(), written, request.executionContext(), parents);
    }

    /**
     * REG-364: a declared {@code access.delete} is evaluated on the STORED row alone (a delete writes nothing, so
     * there is no written row to check). Absent, the decision is the write rule's, unchanged. Seeding bypasses.
     * With no stored row the rule sees the request data (empty on a delete), the same shape {@link #isRowWritable}
     * gives a missing row, so a missing id is answered exactly as it is today.
     */
    @Override
    public boolean isRowDeletable(ConceptGatewayRequestContext request, ParentRecordLookup lookup) {
        return deleteRuleAdmits(request, lookup) && closedState(request, true) == null;
    }

    /** What the delete rule alone says: {@code access.delete}, else {@code access.write}. */
    private boolean deleteRuleAdmits(ConceptGatewayRequestContext request, ParentRecordLookup lookup) {
        ConceptDefinition concept = concept(request);
        if (concept == null || concept.access() == null || !hasText(concept.access().delete())) {
            return writeRuleAdmits(request, lookup);
        }
        if (ExecutionContext.isSeeding(request.executionContext())) {
            return true;
        }
        Map<String, Object> subject = request.previousRecord().map(ConceptRecord::data).orElse(request.data());
        return UserScopedExpressions.evaluate(
                concept.access().delete(), subject, request.executionContext(), parentFieldsOf(concept, request.tenantId(), lookup));
    }

    @Override
    public Optional<String> closedRecordRefusal(ConceptGatewayRequestContext request, ParentRecordLookup lookup) {
        boolean delete = request.operation() == ConceptGatewayOperation.DELETE;
        String state = closedState(request, delete);
        if (state == null || !(delete ? deleteRuleAdmits(request, lookup) : writeRuleAdmits(request, lookup))) {
            return Optional.empty(); // whom the access rule refuses is told only that
        }
        return Optional.of(RuleRefusalText.recordClosed(
                settings, compiledConceptsByName.get(normalizeKey(request.conceptName())),
                concept(request).lifecycle().statusField(), state, request.executionContext().locale()));
    }

    /**
     * A record in a {@code terminal} state is closed: only an administrator and the platform change or delete it. The
     * state that closes it against {@code request}, or null. A write that changes nothing is let through; one that
     * carries no values asks whether the record may be changed at all.
     */
    private String closedState(ConceptGatewayRequestContext request, boolean delete) {
        ConceptDefinition concept = concept(request);
        if (concept == null || concept.lifecycle() == null || concept.lifecycle().terminalStates().isEmpty()
                || request.previousRecord().isEmpty() || mayChangeClosed(request.executionContext())) {
            return null;
        }
        Map<String, Object> stored = request.previousRecord().get().data();
        // Inside one operation, the state the record had when this operation first wrote it (see ClosingWrites).
        Object status = ClosingWrites.stateToJudge(concept.name(), request.tenantId(), request.id(),
                stored.get(concept.lifecycle().statusField()));
        if (status == null || concept.lifecycle().terminalStates().stream()
                .noneMatch(state -> state.equalsIgnoreCase(String.valueOf(status)))) {
            return null;
        }
        if (!delete && !request.data().isEmpty()) {
            Set<String> kept = platformKeptFields(concept.name());
            boolean changes = normalized(request).entrySet().stream().anyMatch(entry -> !kept.contains(entry.getKey())
                    && !Objects.equals(
                            normalizeComparable(entry.getValue()), normalizeComparable(stored.get(entry.getKey()))));
            if (!changes) {
                return null;
            }
        }
        return String.valueOf(status);
    }

    private static boolean mayChangeClosed(ExecutionContext context) {
        return context != null && (ExecutionContext.isSystem(context) || context.roles().stream()
                .anyMatch(role -> "ADMIN".equalsIgnoreCase(role) || "SUPERUSER".equalsIgnoreCase(role)));
    }

    /**
     * Restore brings a row back as it was, so it is refused when a unique value it holds is taken by another live row,
     * a row it references is gone, or a concept invariant is no longer true. Field format rules are not re-judged: they
     * passed when the row was written, and re-running them would strand rows a later rule tightening would reject.
     * Store-dependent invariants (overlaps, scope functions) are not evaluated here -- the generated service runs the
     * kernel engine over the restored row inside the same transaction.
     */
    @Override
    public ConceptSemanticDecision validateRestore(ConceptGatewayRequestContext request, RestoreLookup lookup) {
        CompiledConcept concept = compiledConceptsByName.get(normalizeKey(request.conceptName()));
        if (concept != null) {
            ConceptSemanticDecision refused = missingReference(concept, request, lookup);
            if (refused == null) {
                refused = takenUniqueValue(concept, request, lookup);
            }
            if (refused != null) {
                return refused;
            }
        }
        ConceptSemanticDecision invariants = evaluateRuleProfiles(
                request, List.of(), (tenant, conceptName, id) -> lookup.liveRow(conceptName, id));
        if (invariants.allowed()) {
            return ConceptSemanticDecision.allow(request.data());
        }
        // An unnamed rule is known by its expression, which a person is never shown: name the fields it reads instead.
        String rule = String.valueOf(invariants.details().get("invariant"));
        String expression = String.valueOf(invariants.details().get("expression"));
        String said = "a rule of this concept";
        if (invariants.details().get("invariant") != null && !rule.trim().equals(expression.trim())) {
            said = "the rule " + rule;
        } else {
            List<String> fields = RuleRefusalText.fieldsNamedBy(concept, expression);
            if (!fields.isEmpty()) {
                said += " (" + String.join(", ", fields) + ")";
            }
        }
        return ConceptSemanticDecision.deny(
                "CONCEPT_RESTORE_INVARIANT_REJECTED",
                "Cannot restore: the record no longer satisfies " + said,
                invariants.details());
    }

    private ConceptSemanticDecision missingReference(
            CompiledConcept concept, ConceptGatewayRequestContext request, RestoreLookup lookup) {
        for (CompiledField field : concept.getFields()) {
            var semantics = field.getReferenceSemantics();
            String target = semantics != null && hasText(semantics.getTarget()) ? semantics.getTarget() : field.getReferenceTarget();
            if (field.isId() || !hasText(target) || (semantics != null && semantics.isMultiple())) {
                continue;
            }
            CompiledConcept referenced = compiledConceptsByName.get(normalizeKey(target));
            if (referenced == null || referenced.isSystem() || !hasText(referenced.getTableName())
                    || ReferenceLabelSpec.isBuiltinPackConcept(referenced.getName())) {
                continue;
            }
            Object value = valueOf(request.data(), field.getName());
            if (isBlankValue(value)) {
                continue;
            }
            String idName = referenced.getFields().stream().filter(CompiledField::isId).map(CompiledField::getName)
                    .findFirst().orElse(null);
            if (idName == null) {
                continue;
            }
            String anchor = ReferenceLabelSpec.anchorField(field, referenced);
            boolean live = anchor.equals(idName)
                    ? lookup.liveRowExists(referenced.getName(), String.valueOf(value))
                    : lookup.liveValuesExist(referenced.getName(), List.of(anchor), List.of(value), null);
            if (!live) {
                return ConceptSemanticDecision.deny(
                        "CONCEPT_RESTORE_REFERENCE_MISSING",
                        "Cannot restore: the record referenced by " + field.getName() + " no longer exists",
                        Map.of("field", field.getName()));
            }
        }
        return null;
    }

    private ConceptSemanticDecision takenUniqueValue(
            CompiledConcept concept, ConceptGatewayRequestContext request, RestoreLookup lookup) {
        List<String> taken = firstTakenUniqueSet(concept, request, lookup::liveValuesExist);
        if (taken.isEmpty()) {
            return null;
        }
        String names = String.join(", ", taken);
        return ConceptSemanticDecision.deny(
                "CONCEPT_RESTORE_UNIQUE_CONFLICT",
                "Cannot restore: another record already uses this value for " + names,
                Map.of("field", names));
    }

    @Override
    public List<String> takenUniqueFields(ConceptGatewayRequestContext request, UniqueLookup lookup) {
        CompiledConcept concept = compiledConceptsByName.get(normalizeKey(request.conceptName()));
        return concept == null ? List.of() : firstTakenUniqueSet(concept, request, lookup);
    }

    @Override
    public List<String> invariantRefs(String conceptName) {
        CompiledConcept concept = compiledConceptsByName.get(normalizeKey(conceptName));
        return concept == null ? List.of() : ConceptRowRules.invariantRefs(concept);
    }

    @Override
    public boolean keepsRecordVersion(String conceptName) {
        CompiledConcept concept = compiledConceptsByName.get(normalizeKey(conceptName));
        return concept != null && concept.getFields().stream()
                .noneMatch(field -> "version".equalsIgnoreCase(field.getName()));
    }

    @Override
    public boolean writesAreSerial(String conceptName) {
        CompiledConcept concept = compiledConceptsByName.get(normalizeKey(conceptName));
        return concept != null && concept.getInvariants().stream()
                .anyMatch(invariant -> invariant != null && readsOtherRowsForOverlap(invariant.getExpression()));
    }

    @Override
    public boolean holdWritesUntilCommit(String conceptName, String tenantId) {
        return sequenceAllocator.holdUntilCommit(
                "npdev-rule-lock|" + tenantId + "|" + normalizeKey(conceptName));
    }

    private static boolean readsOtherRowsForOverlap(String expression) {
        if (expression == null || (!expression.contains("conflicts") && !expression.contains("overlapsProvider"))) {
            return false;
        }
        try {
            Set<String> calls = ComputedExpression.functionCalls(expression);
            return calls.contains("conflicts") || calls.contains("overlapsProvider");
        } catch (ComputedExpression.ExpressionException unreadable) {
            return false;
        }
    }

    @Override
    public Set<String> platformKeptFields(String conceptName) {
        CompiledConcept concept = compiledConceptsByName.get(normalizeKey(conceptName));
        if (concept == null) {
            return Set.of();
        }
        Set<String> kept = new LinkedHashSet<>();
        for (CompiledRollup rollup : concept.getRollups()) {
            if (rollup != null && rollup.field() != null) {
                kept.add(rollup.field());
            }
        }
        return kept;
    }

    @Override
    public Map<String, Object> completeStoredRow(
            String conceptName, Map<String, Object> stored, Map<String, Object> written) {
        Map<String, Object> data = new LinkedHashMap<>(stored);
        data.putAll(written);
        ConceptDefinition concept = conceptsByName.get(normalizeKey(conceptName));
        if (concept == null) {
            return data;
        }
        LifecycleDefinition lifecycle = concept.lifecycle();
        if (lifecycle != null && hasText(lifecycle.statusField()) && hasText(lifecycle.initialState())
                && isBlankValue(data.get(lifecycle.statusField()))) {
            data.put(lifecycle.statusField(), lifecycle.initialState());
        }
        // A derived value may read another one, and the fields have no order here: repeat until nothing moves.
        boolean changed = true;
        for (int pass = 0; changed && pass <= concept.fields().size(); pass++) {
            changed = false;
            for (FieldDefinition field : concept.fields().values()) {
                Object current = data.get(field.name());
                Object next = isBlankValue(current) && field.defaultValue() != null
                        && !staysBlank(stored, written, field.name()) ? field.defaultValue() : current;
                if (hasText(field.derivedExpression())) {
                    Object derived = evaluateValueExpression(field.derivedExpression(), data);
                    next = derived != null ? derived : next;
                }
                if (next != null && !Objects.equals(current, next)) {
                    data.put(field.name(), next);
                    changed = true;
                }
            }
        }
        return data;
    }

    private List<String> firstTakenUniqueSet(
            CompiledConcept concept, ConceptGatewayRequestContext request, UniqueLookup lookup) {
        List<List<String>> uniqueSets = new ArrayList<>();
        Map<String, String> declared = new LinkedHashMap<>();
        for (CompiledField field : concept.getFields()) {
            declared.put(normalizeKey(field.getName()), field.getName());
            if (field.isUnique() && !field.isId()) {
                uniqueSets.add(List.of(field.getName()));
            }
        }
        for (CompiledIndex index : concept.getIndexes()) {
            if (!index.isUnique()) {
                continue;
            }
            // An index may name a platform column (tenantId) that is not a declared field: the lookup is tenant-scoped.
            List<String> fields = index.getFields().stream()
                    .map(name -> declared.get(normalizeKey(name)))
                    .filter(Objects::nonNull)
                    .toList();
            if (!fields.isEmpty()) {
                uniqueSets.add(fields);
            }
        }
        for (List<String> fields : uniqueSets) {
            List<Object> values = new ArrayList<>(fields.size());
            for (String name : fields) {
                values.add(valueOf(request.data(), name));
            }
            if (values.stream().anyMatch(Objects::isNull)) {
                continue;
            }
            if (lookup.liveValuesExist(concept.getName(), fields, values, request.id())) {
                return fields;
            }
        }
        return List.of();
    }

    private static Object valueOf(Map<String, Object> data, String fieldName) {
        if (data.containsKey(fieldName)) {
            return data.get(fieldName);
        }
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(fieldName)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * SEC-16: {@code parentField(referenceField, targetField)} -- the field of the row {@code referenceField}
     * points at. Every way of not finding that row (the field is not a reference, is unset on this row, or
     * names a row that does not exist in this tenant) throws, which the evaluator turns into a denial.
     */
    private UserScopedExpressions.ParentFields parentFieldsOf(
            ConceptDefinition concept, String tenantId, ConceptGatewaySemanticPolicy.ParentRecordLookup lookup) {
        return UserScopedExpressions.referencedFields(
                concept.name(),
                referenceField -> resolveReferenceTarget(concept.name(), referenceField),
                (target, id) -> lookup.find(tenantId, target, id).map(ConceptRecord::data));
    }

    @Override
    public Map<String, Object> withDeclaredFieldNames(
            String conceptName, Map<String, Object> data, Map<String, Object> stored) {
        ConceptDefinition concept = conceptsByName.get(normalizeKey(conceptName));
        if (concept == null || data == null || concept.fields().keySet().containsAll(data.keySet())) {
            return data;
        }
        Map<String, String> declaredByFold = new LinkedHashMap<>();
        concept.fields().keySet().forEach(name -> declaredByFold.put(foldedName(name), name));
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, String> keyTaken = new LinkedHashMap<>();
        data.forEach((key, value) -> {
            String name = declaredName(concept, declaredByFold, key);
            String taken = keyTaken.get(name);
            if (taken != null) {
                if (Objects.equals(normalizeComparable(out.get(name)), normalizeComparable(value))) {
                    return;
                }
                boolean takenRepeats = repeatsStored(stored, taken, out.get(name));
                boolean thisRepeats = repeatsStored(stored, key, value);
                if (!takenRepeats && !thisRepeats) {
                    throw new ConceptGatewayAccessDeniedException("FIELD_NAMED_TWICE",
                            "The write names field " + name + " of " + concept.name() + " twice with different values");
                }
                if (thisRepeats && !(takenRepeats && key.equals(name))) {
                    return;
                }
            }
            keyTaken.put(name, key);
            out.put(name, value);
        });
        return out;
    }

    private static boolean repeatsStored(Map<String, Object> stored, String key, Object value) {
        return stored != null && stored.containsKey(key)
                && Objects.equals(normalizeComparable(stored.get(key)), normalizeComparable(value));
    }

    /**
     * The field {@code key} names. The store looks a key up in lower case and then turns what is not an ASCII letter or
     * digit into a word break, so a key is tried with and without its non-ASCII letters lower-cased first.
     */
    private static String declaredName(ConceptDefinition concept, Map<String, String> declaredByFold, String key) {
        if (key == null || concept.fields().containsKey(key)) {
            return key;
        }
        String name = declaredByFold.get(foldedName(key));
        return name != null ? name : declaredByFold.getOrDefault(foldedName(key.toLowerCase(Locale.ROOT)), key);
    }

    /** {@code ownerId}, {@code owner_id} and {@code OWNER_ID} are one column for the record store. */
    private static String foldedName(String name) {
        return name.replaceAll("[^A-Za-z0-9]", "").toLowerCase(Locale.ROOT);
    }

    /**
     * R5.5: field-level write authorization -- see the interface javadoc for the full contract.
     * Mirrors {@link #isRowWritable}'s subject choice (previous record if present, else incoming
     * data) so a field rule can reference sibling fields the same way {@code concept.access.write}
     * already can. Only a field the caller actually attempted to CHANGE is ever evaluated: a field
     * absent from the incoming data, or present with the SAME value the record already had, is
     * skipped -- this is what lets a client resend the whole record (a plain HTML form's readonly
     * input still round-trips its current value) without tripping a denial on fields it never
     * touched.
     */
    @Override
    public List<String> deniedWriteFields(ConceptGatewayRequestContext request) {
        return deniedWriteFields(request, request.data());
    }

    @Override
    public List<String> deniedWriteFields(ConceptGatewayRequestContext request, Map<String, Object> createRow) {
        ConceptDefinition concept = concept(request);
        if (concept == null || ExecutionContext.isSeeding(request.executionContext())) {
            return List.of();
        }
        Map<String, Object> incoming = request.data();
        Map<String, Object> previousData = request.previousRecord().map(ConceptRecord::data).orElse(Map.of());
        Map<String, Object> subject = request.previousRecord().map(ConceptRecord::data).orElse(createRow);
        List<String> denied = new ArrayList<>();
        for (FieldDefinition field : concept.fields().values()) {
            if (field.access() == null || !hasText(field.access().write())) {
                continue;
            }
            if (!incoming.containsKey(field.name())) {
                continue;
            }
            Object incomingValue = incoming.get(field.name());
            Object previousValue = previousData.get(field.name());
            if (Objects.equals(normalizeComparable(incomingValue), normalizeComparable(previousValue))) {
                continue;
            }
            if (!evaluateAccessRule(field.access().write(), subject, request.executionContext())) {
                denied.add(field.name());
            }
        }
        return List.copyOf(denied);
    }

    /** Row/field access rules share {@link UserScopedExpressions} with lifecycle guards. */
    private static boolean evaluateAccessRule(String expression, Map<String, Object> recordData, ExecutionContext context) {
        return UserScopedExpressions.evaluate(expression, recordData, context);
    }

    private static boolean canApplyDefault(ConceptDefinition concept, FieldDefinition field) {
        if (field.defaultValue() != null || hasText(field.defaultExpression())) {
            return true;
        }
        return concept.lifecycle() != null
                && field.name().equals(concept.lifecycle().statusField())
                && hasText(concept.lifecycle().initialState());
    }

    private ConceptDefinition concept(ConceptGatewayRequestContext request) {
        return conceptsByName.get(normalizeKey(request.conceptName()));
    }

    /** Move 9 B1 (docs/ACCEPTED_BOUNDARIES.md B2): delegates to the shared {@link ValueExpressionEvaluator}
     * so a new row's default and an existing row's expression-default backfill preview compute
     * identically -- pure extraction, no behavior change. */
    private static Object evaluateValueExpression(String expression, Map<String, Object> data) {
        return ValueExpressionEvaluator.evaluate(expression, data);
    }

    /**
     * R5.3: a field's {@code defaultExpression} evaluator, widened to recognize {@code
     * nextNumber('name')} BEFORE falling through to the generic pure {@link
     * ValueExpressionEvaluator} -- allocation is a real side effect ({@link #sequenceAllocator}
     * may be JDBC-backed), which {@link ValueExpressionEvaluator} deliberately never is (it stays
     * pure so a backfill preview can call it too without allocating anything). Only reachable from
     * {@code defaultExpression} -- {@code derivedExpression} never routes through this method (see
     * {@link #applyDefaultsAndDerivedValues}), because a derived value is recomputed on every save
     * and would otherwise burn a fresh number on every unrelated update; {@code
     * SequenceValidation} (DSL) refuses {@code nextNumber()} there at author time.
     *
     * <p>An unrecognized sequence name (should already be impossible -- {@code SequenceValidation}
     * requires every {@code nextNumber('name')} to reference a declared sequence) falls through to
     * the generic evaluator rather than throwing, so a hand-edited compiled model degrades the same
     * way any other unrecognized function call does (evaluates to null) instead of failing the
     * write outright.
     */
    @Override
    public Object evaluateFieldDefault(String expression, Map<String, Object> data, String tenantId) {
        Matcher matcher = NEXT_NUMBER_PATTERN.matcher(expression == null ? "" : expression.trim());
        if (matcher.matches()) {
            CompiledSequence sequence = sequencesByName.get(normalizeKey(matcher.group(1)));
            if (sequence != null) {
                return allocateSequenceNumber(sequence, tenantId);
            }
        }
        return evaluateValueExpression(expression, data);
    }

    /** R5.3: composes the allocator's scope key (sequence name + tenant segment, if {@code scope:
     *  "tenant"} + any date-bucket {@link SequenceNumberFormat#scopeKeySuffix} derives from the
     *  format's own date tokens) and renders the allocated counter value through the sequence's
     *  {@code format} template. */
    private Object allocateSequenceNumber(CompiledSequence sequence, String tenantId) {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        String scopeKey = sequence.name()
                + ("tenant".equals(sequence.scope()) ? "|" + (tenantId == null ? "" : tenantId) : "")
                + SequenceNumberFormat.scopeKeySuffix(sequence.format(), today);
        long next = sequenceAllocator.allocateNext(scopeKey);
        return SequenceNumberFormat.render(sequence.format(), next, today);
    }

    private static final Pattern NEXT_NUMBER_PATTERN =
            Pattern.compile("^nextNumber\\(\\s*['\"]([^'\"]*)['\"]\\s*\\)$");

    /** ENG-7: pure subset of the CRUD path's CEL function registry (no store access). */
    private static final ComputedExpression.FunctionRegistry INVARIANT_FUNCTIONS =
            GatewayInvariantFunctions.registry();

    /** TRUE/FALSE verdict, or null when the expression has no verdict here (unknown/store-dependent
     *  function, unparseable, or a non-boolean result). A blank expression passes. */
    private static Boolean evaluateInvariant(
            String expression, Map<String, Object> facts, UserScopedExpressions.ParentFields parents) {
        String text = expression == null ? "" : expression.trim();
        if (text.isEmpty()) {
            return Boolean.TRUE;
        }
        // A referenced record that cannot be read is a verdict (no), not an unsupported expression.
        java.util.concurrent.atomic.AtomicBoolean unreadable = new java.util.concurrent.atomic.AtomicBoolean();
        ComputedExpression.FunctionRegistry functions = INVARIANT_FUNCTIONS;
        if (parents != null) {
            ComputedExpression.ExprFunction parentField = UserScopedExpressions.parentFieldFunction(
                    (row, referenceField, targetField) -> {
                        try {
                            return parents.read(row, referenceField, targetField);
                        } catch (ComputedExpression.ExpressionException missing) {
                            unreadable.set(true);
                            throw missing;
                        }
                    });
            functions = name -> "parentField".equals(name) ? parentField : INVARIANT_FUNCTIONS.lookup(name);
        }
        Boolean verdict = null;
        try {
            Object result = ComputedExpression.evaluate(text, facts, functions);
            verdict = result instanceof Boolean evaluated ? evaluated : null;
        } catch (ComputedExpression.ExpressionException unsupported) {
            // Not a security verdict: "no verdict here". The caller records the rule as
            // skippedUnsupportedExpression (visible in rulesEvaluated) and the kernel CEL engine still
            // enforces it, so `verdict` stays null rather than becoming an allow or a deny.
            verdict = unreadable.get() ? Boolean.FALSE : null;
        }
        return verdict;
    }

    private static ConceptSemanticDecision allowWithSemanticDetails(
            ConceptGatewayRequestContext request,
            List<ConceptRuleProfile> ruleProfiles,
            List<Map<String, Object>> rulesEvaluated,
            String decisionOutcome
    ) {
        return new ConceptSemanticDecision(
                true,
                "allowed",
                "allowed",
                request.data(),
                List.of(),
                List.of(),
                List.of(),
                null,
                Map.of(
                        "operation", request.operation().name(),
                        "concept", request.conceptName(),
                        "decisionOutcome", decisionOutcome,
                        "rulesEvaluated", rulesEvaluated
                )
        ).withRuleProfiles(ruleProfiles);
    }

    private static Map<String, Object> ruleDetail(InvariantDefinition invariant, String outcome, boolean allowed) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("rule", invariant.name());
        detail.put("expression", invariant.expression());
        detail.put("outcome", outcome);
        detail.put("allowed", allowed);
        return Map.copyOf(detail);
    }

    /**
     * What "the same value" means for a field-level write rule ({@link #deniedWriteFields}): numbers compare by VALUE.
     * A stored decimal is a {@code BigDecimal} with the column's scale (160.00) while the same number arriving in a
     * request body can be a {@code Double} (160.0), an {@code Integer} (160) or a {@code BigDecimal} of another scale
     * (160.0); {@code Objects.equals} on those is false, so a client that resent the whole record -- the case the
     * contract promises is fine -- was refused on every protected decimal field (REG-361, a payments pack, 2026-11-27:
     * "field(s): amount" on a PAID to REFUNDED move that never touched the amount). A number-looking string still
     * compares as a number (it did before); anything else compares as text.
     */
    private static Object normalizeComparable(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value);
        try {
            BigDecimal number = new BigDecimal(text.trim());
            return number.signum() == 0 ? BigDecimal.ZERO : number.stripTrailingZeros();
        } catch (NumberFormatException ignored) {
            return text;
        }
    }

    /**
     * True when an update leaves this field's blank as it is, so no default goes over it: a stored empty text that the
     * write leaves out, a stored blank that it sends back, or a field that the person emptied in a REST update
     * ({@link EmptiedStaysEmpty}).
     */
    private static boolean staysBlank(Map<String, Object> stored, Map<String, Object> written, String field) {
        Object was = stored.get(field);
        if (!written.containsKey(field)) {
            return was instanceof CharSequence && isBlankValue(was);
        }
        Object sent = written.get(field);
        return isBlankValue(sent) && (EmptiedStaysEmpty.active() || Objects.equals(was, sent));
    }

    private static boolean isBlankValue(Object value) {
        return value == null || (value instanceof CharSequence text && text.toString().trim().isEmpty());
    }

    private static String stringValue(Object value) {
        return value == null ? null : String.valueOf(value).trim();
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private static String normalizeKey(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    public record ConceptDefinition(
            String name,
            Map<String, FieldDefinition> fields,
            List<InvariantDefinition> invariants,
            LifecycleDefinition lifecycle,
            Set<String> hiddenFields,
            AccessRules access
    ) {
        public ConceptDefinition {
            name = Objects.requireNonNull(name, "name");
            fields = fields == null ? Map.of() : Map.copyOf(fields);
            invariants = invariants == null ? List.of() : List.copyOf(invariants);
            hiddenFields = hiddenFields == null ? Set.of() : Set.copyOf(hiddenFields);
        }

        public ConceptDefinition(
                String name,
                Map<String, FieldDefinition> fields,
                List<InvariantDefinition> invariants,
                LifecycleDefinition lifecycle,
                Set<String> hiddenFields
        ) {
            this(name, fields, invariants, lifecycle, hiddenFields, null);
        }

        public static ConceptDefinition of(
                String name,
                List<FieldDefinition> fields,
                List<InvariantDefinition> invariants,
                LifecycleDefinition lifecycle
        ) {
            Map<String, FieldDefinition> byName = new LinkedHashMap<>();
            for (FieldDefinition field : fields == null ? List.<FieldDefinition>of() : fields) {
                byName.put(field.name(), field);
            }
            Set<String> hiddenFields = new LinkedHashSet<>();
            for (FieldDefinition field : fields == null ? List.<FieldDefinition>of() : fields) {
                if (field.hidden()) {
                    hiddenFields.add(field.name());
                }
            }
            return new ConceptDefinition(name, byName, invariants, lifecycle, hiddenFields);
        }
    }

    public record FieldDefinition(
            String name,
            boolean required,
            List<String> enumValues,
            Object defaultValue,
            String defaultExpression,
            String derivedExpression,
            boolean hidden,
            /** S4: this field's declared {@code reference.target} concept name, or null if this
             *  field isn't a reference at all. */
            String referenceTarget,
            /** R5.5: this field's own declared {read, write} authorization rule, or null if this
             *  field declares no field-level rule. Reuses {@link AccessRules}, the same shape
             *  {@code concept.access} uses -- field scope is one rung down the SAME ladder. */
            AccessRules access,
            /** REG-372: {@code reference.linkWithoutRead} -- the writer may point at a row it cannot read. */
            boolean linkWithoutRead,
            /** The target field a reference by business key holds, or null when it holds the target's id. */
            String via
    ) {
        public FieldDefinition(
                String name,
                boolean required,
                List<String> enumValues,
                Object defaultValue,
                String defaultExpression,
                String derivedExpression,
                boolean hidden,
                String referenceTarget,
                AccessRules access
        ) {
            this(name, required, enumValues, defaultValue, defaultExpression, derivedExpression, hidden,
                    referenceTarget, access, false, null);
        }

        public FieldDefinition(
                String name,
                boolean required,
                List<String> enumValues,
                Object defaultValue,
                String defaultExpression,
                String derivedExpression
        ) {
            this(name, required, enumValues, defaultValue, defaultExpression, derivedExpression, false, null, null);
        }

        /** S4: pre-existing 7-arg shape (name..hidden, no referenceTarget), preserved so callers
         *  that predate the reference-target widening keep compiling unchanged. */
        public FieldDefinition(
                String name,
                boolean required,
                List<String> enumValues,
                Object defaultValue,
                String defaultExpression,
                String derivedExpression,
                boolean hidden
        ) {
            this(name, required, enumValues, defaultValue, defaultExpression, derivedExpression, hidden, null, null);
        }

        /** S4/R5.5 boundary: pre-existing 8-arg shape (name..referenceTarget, no access), preserved
         *  so callers that predate field-level access keep compiling unchanged. */
        public FieldDefinition(
                String name,
                boolean required,
                List<String> enumValues,
                Object defaultValue,
                String defaultExpression,
                String derivedExpression,
                boolean hidden,
                String referenceTarget
        ) {
            this(name, required, enumValues, defaultValue, defaultExpression, derivedExpression, hidden, referenceTarget, null);
        }

        public FieldDefinition {
            name = Objects.requireNonNull(name, "name");
            enumValues = enumValues == null ? List.of() : List.copyOf(enumValues);
        }
    }

    public record InvariantDefinition(String name, String expression) {
        public InvariantDefinition {
            name = hasText(name) ? name.trim() : "anonymousInvariant";
            expression = expression == null ? "" : expression.trim();
        }
    }

    public record LifecycleDefinition(
            String statusField,
            String initialState,
            Set<String> states,
            Set<StateTransition> transitions,
            Map<StateTransition, String> guards,
            Map<StateTransition, List<String>> requiredPayload,
            Set<String> terminalStates
    ) {
        public LifecycleDefinition {
            terminalStates = terminalStates == null ? Set.of() : Set.copyOf(terminalStates);
            states = states == null ? Set.of() : Set.copyOf(states);
            transitions = transitions == null ? Set.of() : Set.copyOf(transitions);
            guards = guards == null ? Map.of() : Map.copyOf(guards);
            requiredPayload = requiredPayload == null ? Map.of() : Map.copyOf(requiredPayload);
        }

        public static LifecycleDefinition of(
                String statusField,
                String initialState,
                List<String> states,
                List<StateTransition> transitions
        ) {
            return of(statusField, initialState, states, transitions, Map.of(), Map.of());
        }

        public static LifecycleDefinition of(
                String statusField,
                String initialState,
                List<String> states,
                List<StateTransition> transitions,
                Map<StateTransition, String> guards,
                Map<StateTransition, List<String>> requiredPayload
        ) {
            return new LifecycleDefinition(
                    statusField,
                    initialState,
                    states == null ? Set.of() : new LinkedHashSet<>(states),
                    transitions == null ? Set.of() : new LinkedHashSet<>(transitions),
                    guards,
                    requiredPayload,
                    Set.of()
            );
        }

        /** This lifecycle with the states that close a record. */
        public LifecycleDefinition closedAt(Set<String> terminal) {
            return new LifecycleDefinition(
                    statusField, initialState, states, transitions, guards, requiredPayload, terminal);
        }
    }

    public record StateTransition(String from, String to) {
        public StateTransition {
            from = from == null ? "" : from.trim();
            to = to == null ? "" : to.trim();
        }
    }

    /**
     * LNCH-13: a concept's declarative row-level authorization rule (access: {read, write, delete}).
     * REG-364: {@code delete} is optional; null means {@code write} governs deletes.
     */
    public record AccessRules(String read, String write, String delete) {
        public AccessRules {
            read = (read == null || read.isBlank()) ? null : read.trim();
            write = (write == null || write.isBlank()) ? null : write.trim();
            delete = (delete == null || delete.isBlank()) ? null : delete.trim();
        }

        public AccessRules(String read, String write) {
            this(read, write, null);
        }
    }
}
