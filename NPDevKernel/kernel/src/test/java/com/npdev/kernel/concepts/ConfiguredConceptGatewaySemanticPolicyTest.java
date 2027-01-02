package com.npdev.kernel.concepts;

import com.npdev.kernel.ExecutionContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfiguredConceptGatewaySemanticPolicyTest {

    @Test
    void appliesLifecycleDefaultAndEvaluatesWriteInvariants() {
        ConceptGateway gateway = ConceptGateways.inMemory(expensePolicy());
        ExecutionContext context = ExecutionContext.of("tenant-a", "operator-a");

        ConceptRecord saved = gateway.save(
                new ConceptWriteRequest("Expense", "expense-1", null, Map.of("amount", 25)),
                context
        );

        assertEquals("draft", saved.data().get("status"));
        assertEquals("null->draft", gateway.explain().get(0).lifecycleTransition());
    }

    /** ENG-8: defaultExpression "now()" stamps the real time (it used to store 1970-01-01T00:00:00Z). */
    @Test
    void nowDefaultExpressionStampsTheRealTime() {
        ConceptGateway gateway = ConceptGateways.inMemory(new ConfiguredConceptGatewaySemanticPolicy(List.of(
                ConfiguredConceptGatewaySemanticPolicy.ConceptDefinition.of(
                        "Note",
                        List.of(new ConfiguredConceptGatewaySemanticPolicy.FieldDefinition(
                                "createdAt", false, List.of(), null, "now()", null)),
                        List.of(),
                        null))));
        java.time.Instant start = java.time.Instant.now().minusSeconds(1);

        ConceptRecord saved = gateway.save(new ConceptWriteRequest("Note", "n-1", null, Map.of()),
                ExecutionContext.of("tenant-a", "tito"));

        String createdAt = (String) saved.data().get("createdAt");
        assertFalse("1970-01-01T00:00:00Z".equals(createdAt));
        assertFalse(java.time.Instant.parse(createdAt).isBefore(start));
    }

    /** Pigmentampas P9: defaultExpression "$user.id" owns a new record by its creator; an explicit value wins. */
    @Test
    void userDefaultExpressionOwnsTheRecordByTheActingUser() {
        ConceptGateway gateway = ConceptGateways.inMemory(new ConfiguredConceptGatewaySemanticPolicy(List.of(
                ConfiguredConceptGatewaySemanticPolicy.ConceptDefinition.of(
                        "Mosaic",
                        List.of(new ConfiguredConceptGatewaySemanticPolicy.FieldDefinition(
                                "ownerUsername", false, List.of(), null, "$user.id", null)),
                        List.of(),
                        null))));

        ConceptRecord owned = gateway.save(new ConceptWriteRequest("Mosaic", "m-1", null, Map.of()),
                ExecutionContext.of("tenant-a", "tito"));
        assertEquals("tito", owned.data().get("ownerUsername"));

        ConceptRecord explicit = gateway.save(new ConceptWriteRequest("Mosaic", "m-2", null,
                Map.of("ownerUsername", "tavo")), ExecutionContext.of("tenant-a", "tito"));
        assertEquals("tavo", explicit.data().get("ownerUsername"));
    }

    /** REG-279: a defaultExpression fills the field on create only; saving the row again keeps the stored value. */
    @Test
    void defaultExpressionIsKeptOnUpdateNotRecomputed() {
        ConceptGateway gateway = ConceptGateways.inMemory(new ConfiguredConceptGatewaySemanticPolicy(List.of(
                ConfiguredConceptGatewaySemanticPolicy.ConceptDefinition.of(
                        "Mosaic",
                        List.of(new ConfiguredConceptGatewaySemanticPolicy.FieldDefinition(
                                "ownerUsername", false, List.of(), null, "$user.id", null)),
                        List.of(),
                        null))));

        gateway.save(new ConceptWriteRequest("Mosaic", "m-1", null, Map.of()), ExecutionContext.of("tenant-a", "tito"));
        ConceptRecord resaved = gateway.save(new ConceptWriteRequest("Mosaic", "m-1", null, Map.of()),
                ExecutionContext.of("tenant-a", "tavo"));

        assertEquals("tito", resaved.data().get("ownerUsername"));
    }

    /** Pigmentampas 2026-10-07: "only a Curator approves a cap" -- a lifecycle guard naming $user. */
    @Test
    void lifecycleGuardNamingTheUserGatesTheTransitionByRole() {
        ConceptGateway gateway = ConceptGateways.inMemory(expensePolicy("$user.roles.contains('Approver')"));
        ExecutionContext clerk = new ExecutionContext("tenant-a", "clerk-1", Map.of(), java.util.Set.of("USER"));
        ExecutionContext approver = new ExecutionContext("tenant-a", "boss-1", Map.of(), java.util.Set.of("approver"));
        gateway.save(new ConceptWriteRequest("Expense", "expense-1", null, Map.of("amount", 25)), clerk);

        ConceptGatewaySemanticException denied = assertThrows(
                ConceptGatewaySemanticException.class,
                () -> gateway.save(new ConceptWriteRequest("Expense", "expense-1", null,
                        Map.of("amount", 25, "status", "submitted")), clerk)
        );
        assertEquals("CONCEPT_LIFECYCLE_GUARD_FAILED", denied.code());

        ConceptRecord submitted = gateway.save(new ConceptWriteRequest("Expense", "expense-1", null,
                Map.of("amount", 25, "status", "submitted")), approver);
        assertEquals("submitted", submitted.data().get("status"));
    }

    /** 2027-01-02: "only the named person" is read from the record as it was, or the same save names its own judge. */
    @Test
    void lifecycleGuardDoesNotLetTheSameSaveNameTheActingUser() {
        ConceptGateway gateway = ConceptGateways.inMemory(expensePolicy("internalNote == $user.id"));
        ExecutionContext bob = ExecutionContext.of("tenant-a", "bob");
        ExecutionContext alice = ExecutionContext.of("tenant-a", "alice");
        gateway.save(new ConceptWriteRequest("Expense", "expense-1", null,
                Map.of("amount", 25, "internalNote", "bob")), alice);

        ConceptGatewaySemanticException denied = assertThrows(
                ConceptGatewaySemanticException.class,
                () -> gateway.save(new ConceptWriteRequest("Expense", "expense-1", null,
                        Map.of("amount", 25, "internalNote", "alice", "status", "submitted")), alice));
        assertEquals("CONCEPT_LIFECYCLE_GUARD_FAILED", denied.code());

        ConceptRecord submitted = gateway.save(new ConceptWriteRequest("Expense", "expense-1", null,
                Map.of("amount", 25, "internalNote", "bob", "status", "submitted")), bob);
        assertEquals("submitted", submitted.data().get("status"));
    }

    /** The same trick against "nobody approves their own": the save rewrites who filed it. */
    @Test
    void lifecycleGuardAgainstOneselfIsNotEscapedByRewritingTheField() {
        ConceptGateway gateway = ConceptGateways.inMemory(expensePolicy("internalNote != $user.id"));
        ExecutionContext carol = ExecutionContext.of("tenant-a", "carol");
        gateway.save(new ConceptWriteRequest("Expense", "expense-1", null,
                Map.of("amount", 25, "internalNote", "carol")), carol);

        ConceptGatewaySemanticException denied = assertThrows(
                ConceptGatewaySemanticException.class,
                () -> gateway.save(new ConceptWriteRequest("Expense", "expense-1", null,
                        Map.of("amount", 25, "internalNote", "dan", "status", "submitted")), carol));
        assertEquals("CONCEPT_LIFECYCLE_GUARD_FAILED", denied.code());
    }

    /** What the record must SAY is still judged as it will be: a reason filled by the same save counts. */
    @Test
    void lifecycleGuardKeepsAcceptingDataFilledByTheSameSave() {
        ConceptGateway gateway = ConceptGateways.inMemory(expensePolicy(
                "$user.roles.contains('Approver') && internalNote != null"));
        ExecutionContext approver = new ExecutionContext("tenant-a", "boss-1", Map.of(), java.util.Set.of("approver"));
        gateway.save(new ConceptWriteRequest("Expense", "expense-1", null, Map.of("amount", 25)), approver);

        ConceptRecord submitted = gateway.save(new ConceptWriteRequest("Expense", "expense-1", null,
                Map.of("amount", 25, "internalNote", "checked", "status", "submitted")), approver);
        assertEquals("submitted", submitted.data().get("status"));
    }

    /** An emptied status leaves the next save with no "from": no transition and no guard would be asked. */
    @Test
    void lifecycleStatusCannotBeEmptiedAndThenSetToAnything() {
        ConceptGateway gateway = ConceptGateways.inMemory(expensePolicy());
        ExecutionContext clerk = ExecutionContext.of("tenant-a", "clerk");
        gateway.save(new ConceptWriteRequest("Expense", "expense-1", null, Map.of("amount", 25)), clerk);

        for (String empty : java.util.Arrays.asList("", "   ", null)) {
            Map<String, Object> emptied = new java.util.LinkedHashMap<>();
            emptied.put("amount", 25);
            emptied.put("status", empty);
            ConceptGatewaySemanticException denied = assertThrows(
                    ConceptGatewaySemanticException.class,
                    () -> gateway.save(new ConceptWriteRequest("Expense", "expense-1", null, emptied), clerk));
            assertEquals("CONCEPT_LIFECYCLE_STATE_INVALID", denied.code());
        }

        // Control: a save that does not name the status leaves the stored one as it is. The save answers only with
        // what it wrote, so the row is read back.
        gateway.save(new ConceptWriteRequest("Expense", "expense-1", null, Map.of("amount", 30)), clerk);
        ConceptRecord kept = gateway.read(new ConceptReadRequest("Expense", "expense-1", null), clerk).orElseThrow();
        assertEquals("draft", kept.data().get("status"));
    }

    @Test
    void rejectsMissingRequiredFieldsBeforePersistence() {
        ConceptGateway gateway = ConceptGateways.inMemory(expensePolicy());

        ConceptGatewaySemanticException exception = assertThrows(
                ConceptGatewaySemanticException.class,
                () -> gateway.save(
                        new ConceptWriteRequest("Expense", "expense-1", null, Map.of("status", "draft")),
                        ExecutionContext.of("tenant-a", "operator-a")
                )
        );

        assertEquals("CONCEPT_FIELD_REQUIRED", exception.code());
    }

    @Test
    void rejectsInvalidLifecycleTransitions() {
        ConceptGateway gateway = ConceptGateways.inMemory(expensePolicy());
        ExecutionContext context = ExecutionContext.of("tenant-a", "operator-a");
        gateway.save(new ConceptWriteRequest("Expense", "expense-1", null, Map.of("amount", 25)), context);

        ConceptGatewaySemanticException exception = assertThrows(
                ConceptGatewaySemanticException.class,
                () -> gateway.save(
                        new ConceptWriteRequest("Expense", "expense-1", null, Map.of("amount", 25, "status", "paid")),
                        context
                )
        );

        assertEquals("CONCEPT_LIFECYCLE_TRANSITION_INVALID", exception.code());
    }

    @Test
    void filtersHiddenFieldsOnReadAndList() {
        ConceptGateway gateway = ConceptGateways.inMemory(expensePolicy());
        ExecutionContext context = ExecutionContext.of("tenant-a", "operator-a");
        gateway.save(new ConceptWriteRequest(
                "Expense",
                "expense-1",
                null,
                Map.of("amount", 25, "internalNote", "hidden")
        ), context);

        ConceptRecord read = gateway.read(new ConceptReadRequest("Expense", "expense-1", null), context).orElseThrow();
        ConceptRecord listed = gateway.list(new ConceptListRequest("Expense", null), context).get(0);

        assertFalse(read.data().containsKey("internalNote"));
        assertFalse(listed.data().containsKey("internalNote"));
    }

    @Test
    void allowsUniqueByInvariantWhenSubfieldValuesAreDistinct() {
        ConceptGateway gateway = ConceptGateways.inMemory(patientPolicy());
        ExecutionContext context = ExecutionContext.of("tenant-a", "operator-a");

        ConceptRecord saved = gateway.save(
                new ConceptWriteRequest("Patient", "patient-1", null, Map.of(
                        "allergies", List.of(
                                Map.of("code", "PEANUT"),
                                Map.of("code", "LATEX")
                        )
                )),
                context
        );

        assertEquals("patient-1", saved.id());
    }

    @Test
    void rejectsUniqueByInvariantWhenSubfieldValuesRepeat() {
        ConceptGateway gateway = ConceptGateways.inMemory(patientPolicy());
        ExecutionContext context = ExecutionContext.of("tenant-a", "operator-a");

        ConceptGatewaySemanticException exception = assertThrows(
                ConceptGatewaySemanticException.class,
                () -> gateway.save(
                        new ConceptWriteRequest("Patient", "patient-1", null, Map.of(
                                "allergies", List.of(
                                        Map.of("code", "PEANUT"),
                                        Map.of("code", "PEANUT")
                                )
                        )),
                        context
                )
        );

        assertEquals("CONCEPT_INVARIANT_REJECTED", exception.code());
    }

    // ENG-7: the gateway evaluates invariants with ComputedExpression (the CRUD path's grammar).

    private static void saveAccepted(String expression, Map<String, Object> data) {
        ConceptGateway gateway = ConceptGateways.inMemory(invariantPolicy(expression));
        gateway.save(new ConceptWriteRequest("Thing", "thing-1", null, data),
                ExecutionContext.of("tenant-a", "operator-a"));
    }

    private static void assertRejected(String expression, Map<String, Object> data) {
        ConceptGateway gateway = ConceptGateways.inMemory(invariantPolicy(expression));
        ConceptGatewaySemanticException exception = assertThrows(
                ConceptGatewaySemanticException.class,
                () -> gateway.save(new ConceptWriteRequest("Thing", "thing-1", null, data),
                        ExecutionContext.of("tenant-a", "operator-a")));
        assertEquals("CONCEPT_INVARIANT_REJECTED", exception.code());
    }

    @Test
    void negatedParenthesizedInvariantIsEnforced() {
        String rule = "!(amount > 100 && approver == null)";
        assertRejected(rule, Map.of("amount", 150));
        saveAccepted(rule, Map.of("amount", 150, "approver", "x"));
    }

    @Test
    void arithmeticInvariantIsComparedNumerically() {
        String rule = "total >= subtotal * 0.9";
        saveAccepted(rule, Map.of("subtotal", 100, "total", 95));
        assertRejected(rule, Map.of("subtotal", 100, "total", 80));
    }

    @Test
    void matchesFunctionInvariantIsEnforced() {
        String rule = "email.matches('.+@.+')";
        saveAccepted(rule, Map.of("email", "a@b.com"));
        assertRejected(rule, Map.of("email", "nope"));
    }

    @Test
    void allQuantifierInvariantIsEnforced() {
        String rule = "lines.all(l => l.qty > 0)";
        saveAccepted(rule, Map.of("lines", List.of(Map.of("qty", 2), Map.of("qty", 1))));
        assertRejected(rule, Map.of("lines", List.of(Map.of("qty", 2), Map.of("qty", 0))));
    }

    @Test
    void storeDependentFunctionIsStillSkippedNotDenied() {
        ConceptGatewayRequestContext request = new ConceptGatewayRequestContext(
                ConceptGatewayOperation.SAVE, "Thing", "thing-1", "tenant-a",
                Map.of("resource", "r1", "startsAt", "2026-01-01T10:00:00Z", "duration", 60),
                ExecutionContext.of("tenant-a", "operator-a"), java.util.Optional.empty());

        ConceptSemanticDecision decision = invariantPolicy("!conflicts(resource, startsAt, duration)")
                .evaluateRuleProfiles(request, List.of());

        assertTrue(decision.allowed());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rules = (List<Map<String, Object>>) decision.details().get("rulesEvaluated");
        assertEquals("skippedUnsupportedExpression", rules.get(0).get("outcome"));
    }

    private static ConfiguredConceptGatewaySemanticPolicy invariantPolicy(String expression) {
        return new ConfiguredConceptGatewaySemanticPolicy(List.of(
                ConfiguredConceptGatewaySemanticPolicy.ConceptDefinition.of(
                        "Thing",
                        List.of(),
                        List.of(new ConfiguredConceptGatewaySemanticPolicy.InvariantDefinition("rule", expression)),
                        null
                )
        ));
    }

    /**
     * R5.5: field-level write authorization -- a non-manager actor changing the "salary" field
     * (whose {@code access.write} requires {@code $user.actorId == 'manager-1'}) is rejected with
     * FIELD_SCOPE_DENIED, the field-scope analogue of ROW_SCOPE_DENIED. The done-when this proves:
     * "a non-manager write on a manager-write field is rejected."
     */
    @Test
    void deniesWriteToFieldWhenFieldAccessWriteRuleFails() {
        ConceptGateway gateway = ConceptGateways.inMemory(payrollPolicy());
        ExecutionContext manager = new ExecutionContext("tenant-a", "manager-1", Map.of(), java.util.Set.of("MANAGER"));
        ExecutionContext nonManager = new ExecutionContext("tenant-a", "operator-a", Map.of(), java.util.Set.of("USER"));

        gateway.save(
                new ConceptWriteRequest("Payroll", "emp-1", null, Map.of("employeeName", "Ana", "salary", 1000)),
                manager
        );

        ConceptGatewayAccessDeniedException exception = assertThrows(
                ConceptGatewayAccessDeniedException.class,
                () -> gateway.save(
                        new ConceptWriteRequest(
                                "Payroll", "emp-1", null,
                                Map.of("employeeName", "Ana", "salary", 5000)
                        ),
                        nonManager
                )
        );

        assertEquals("FIELD_SCOPE_DENIED", exception.code());
        // The whole write is rejected, not silently applied minus the denied field: the stored
        // salary must still be the manager's original value.
        ConceptRecord persisted = gateway.read(new ConceptReadRequest("Payroll", "emp-1", null), manager).orElseThrow();
        assertEquals(1000, persisted.data().get("salary"));
    }

    /**
     * R5.5: a client that resends the WHOLE record (a plain PUT round-tripping a readonly input's
     * current value, the realistic browser shape) must not be rejected for a field it never
     * actually attempted to change -- only a genuinely changed value is evaluated against the
     * field's write rule.
     */
    @Test
    void allowsResubmittingUnchangedFieldValueEvenWhenCallerLacksWriteAccess() {
        ConceptGateway gateway = ConceptGateways.inMemory(payrollPolicy());
        ExecutionContext manager = new ExecutionContext("tenant-a", "manager-1", Map.of(), java.util.Set.of("MANAGER"));
        ExecutionContext nonManager = new ExecutionContext("tenant-a", "operator-a", Map.of(), java.util.Set.of("USER"));

        gateway.save(
                new ConceptWriteRequest("Payroll", "emp-1", null, Map.of("employeeName", "Ana", "salary", 1000)),
                manager
        );

        ConceptRecord saved = gateway.save(
                new ConceptWriteRequest(
                        "Payroll", "emp-1", null,
                        Map.of("employeeName", "Ana Maria", "salary", 1000)
                ),
                nonManager
        );

        assertEquals("Ana Maria", saved.data().get("employeeName"));
        assertEquals(1000, saved.data().get("salary"));
    }

    /**
     * R5.5: field-level read authorization -- a field whose {@code access.read} rule fails for the
     * caller is OMITTED from the response entirely (never returned masked/null), so a denial can
     * never be told apart from "this field was never set."
     */
    @Test
    void omitsFieldFromReadWhenFieldAccessReadRuleFails() {
        ConceptGateway gateway = ConceptGateways.inMemory(payrollPolicy());
        ExecutionContext manager = new ExecutionContext("tenant-a", "manager-1", Map.of(), java.util.Set.of("MANAGER"));
        ExecutionContext nonManager = new ExecutionContext("tenant-a", "operator-a", Map.of(), java.util.Set.of("USER"));

        gateway.save(
                new ConceptWriteRequest("Payroll", "emp-1", null, Map.of("employeeName", "Ana", "salary", 1000)),
                manager
        );

        ConceptRecord managerView = gateway.read(new ConceptReadRequest("Payroll", "emp-1", null), manager).orElseThrow();
        ConceptRecord nonManagerView = gateway.read(new ConceptReadRequest("Payroll", "emp-1", null), nonManager).orElseThrow();

        assertEquals(1000, managerView.data().get("salary"));
        assertFalse(nonManagerView.data().containsKey("salary"));
        // Unrelated fields stay visible -- this isn't a row-level (whole record) denial.
        assertEquals("Ana", nonManagerView.data().get("employeeName"));
    }

    /**
     * REG-195: a row-level {@code access.write} rule using {@code $user.roles.contains(...)} --
     * the only idiom this platform's docs/corpus use for a role-membership check -- must grant
     * access to an actor whose roles satisfy it and deny one whose roles don't, i.e. the two
     * cases must produce DIFFERENT outcomes. Before the fix both returned denied: the function
     * call unconditionally threw "unknown function: contains" against an empty registry, and the
     * fail-closed catch silently turned that into false regardless of the actor's roles.
     */
    @Test
    void grantsRowWriteAccessWhenActorRoleSatisfiesContainsAccessRule() {
        ConceptGateway gateway = ConceptGateways.inMemory(curatedLabelPolicy());
        ExecutionContext curator = new ExecutionContext("tenant-a", "curator-1", Map.of(), java.util.Set.of("CURATOR"));

        ConceptRecord saved = gateway.save(
                new ConceptWriteRequest("Label", "label-1", null, Map.of("text", "hello")),
                curator
        );

        assertEquals("label-1", saved.id());
    }

    /**
     * Role names are case-insensitive everywhere else on the platform -- ExecutionContext
     * upper-cases every role it carries -- so a model author's natural {@code
     * $user.roles.contains('Staff')} must match a STAFF actor. Found live on Pigmentampas: that
     * exact rule never matched, so staff silently lost their "see every order" clause.
     */
    @Test
    void containsAccessRuleMatchesRoleNamesCaseInsensitively() {
        ConceptGateway gateway = ConceptGateways.inMemory(curatedLabelPolicy("$user.roles.contains('Curator')"));
        ExecutionContext curator = new ExecutionContext("tenant-a", "curator-2", Map.of(), java.util.Set.of("curator"));

        ConceptRecord saved = gateway.save(
                new ConceptWriteRequest("Label", "label-2", null, Map.of("text", "hello")),
                curator
        );

        assertEquals("label-2", saved.id());
        // The receiver is still only the role set: case-folding never leaks into contains() on
        // record data, and a non-string needle is a plain "no", never a ClassCastException.
        ConceptGateway numeric = ConceptGateways.inMemory(curatedLabelPolicy("$user.roles.contains(1)"));
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> numeric.save(
                new ConceptWriteRequest("Label", "label-3", null, Map.of("text", "hello")), curator));
    }

    /** Pigmentampas 2026-10-07: model seeds load past caller-scoped row-write rules; the mark is identity, not a tag. */
    @Test
    void seedingContextBypassesRowWriteRulesButACopyDoesNot() {
        ConceptGateway gateway = ConceptGateways.inMemory(curatedLabelPolicy("$user.roles.contains('Curator')"));
        ExecutionContext seeding = ExecutionContext.seeding("tenant-a");

        assertEquals("label-s1", gateway.save(
                new ConceptWriteRequest("Label", "label-s1", null, Map.of("text", "seeded")), seeding).id());
        ExecutionContext forged = seeding.withTag("trigger", "seed");
        assertFalse(ExecutionContext.isSeeding(forged));
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> gateway.save(
                new ConceptWriteRequest("Label", "label-s2", null, Map.of("text", "forged")), forged));
    }

    /**
     * Pigmentampas friction #37: a cron flow writes a row whose rule otherwise names people, via
     * {@code || $user.isSystem}. A human whose actor id is literally {@code system:scheduler} (a
     * username, IdP or JWT subject can be) and a tagged copy of the scheduler context are denied.
     */
    @Test
    void isSystemAdmitsTheSchedulerButNotAnActorMerelyNamedLikeIt() {
        ConceptGateway gateway = ConceptGateways.inMemory(curatedLabelPolicy("$user.roles.contains('Curator') || $user.isSystem"));
        ExecutionContext scheduler = ExecutionContext.system("tenant-a");

        assertEquals("label-c1", gateway.save(
                new ConceptWriteRequest("Label", "label-c1", null, Map.of("text", "closed")), scheduler).id());

        ExecutionContext impostor = new ExecutionContext("tenant-a", "system:scheduler", Map.of("trigger", "schedule"), java.util.Set.of("ADMIN"));
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> gateway.save(
                new ConceptWriteRequest("Label", "label-c2", null, Map.of("text", "spoofed")), impostor));
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> gateway.save(
                new ConceptWriteRequest("Label", "label-c3", null, Map.of("text", "copied")),
                scheduler.withTag("correlationId", "x")));
    }

    /**
     * Pigmentampas 2026-10-08: ModelSeedRunner's insert-if-empty probe lists as the seeder, so an
     * owner-scoped access.read hid every seeded row from it and the seeds re-ran on each boot.
     */
    @Test
    void seedingContextBypassesRowReadRulesButACopyDoesNot() {
        ConceptGateway gateway = ConceptGateways.inMemory(labelPolicy("text == $user.id", null));
        ExecutionContext owner = new ExecutionContext("tenant-a", "tito", Map.of(), java.util.Set.of("USER"));
        gateway.save(new ConceptWriteRequest("Label", "label-r1", null, Map.of("text", "tito")), owner);

        ExecutionContext seeding = ExecutionContext.seeding("tenant-a");
        assertEquals(1, gateway.listCapped(new ConceptListRequest("Label", "tenant-a"), seeding, 1).records().size());
        ExecutionContext forged = seeding.withTag("trigger", "seed");
        assertEquals(0, gateway.listCapped(new ConceptListRequest("Label", "tenant-a"), forged, 1).records().size());
    }

    /** contains() on RECORD data keeps exact, case-sensitive semantics -- only $user.roles folds case. */
    @Test
    void containsAccessRuleOnRecordDataStaysCaseSensitive() {
        ExecutionContext anyone = new ExecutionContext("tenant-a", "writer-1", Map.of(), java.util.Set.of("USER"));

        ConceptGateway listRule = ConceptGateways.inMemory(curatedLabelPolicy("text.contains('b')"));
        assertEquals("label-4", listRule.save(
                new ConceptWriteRequest("Label", "label-4", null, Map.of("text", List.of("a", "b"))), anyone).id());
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> listRule.save(
                new ConceptWriteRequest("Label", "label-5", null, Map.of("text", List.of("A", "B"))), anyone));

        ConceptGateway stringRule = ConceptGateways.inMemory(curatedLabelPolicy("text.contains('ell')"));
        assertEquals("label-6", stringRule.save(
                new ConceptWriteRequest("Label", "label-6", null, Map.of("text", "hello")), anyone).id());
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> stringRule.save(
                new ConceptWriteRequest("Label", "label-7", null, Map.of("text", "HELLO")), anyone));
    }

    @Test
    void deniesRowWriteAccessWhenActorRoleFailsContainsAccessRule() {
        ConceptGateway gateway = ConceptGateways.inMemory(curatedLabelPolicy());
        ExecutionContext nonCurator = new ExecutionContext("tenant-a", "operator-a", Map.of(), java.util.Set.of("USER"));

        assertThrows(
                ConceptGatewayAccessDeniedException.class,
                () -> gateway.save(
                        new ConceptWriteRequest("Label", "label-1", null, Map.of("text", "hello")),
                        nonCurator
                )
        );
    }

    /**
     * SEC-16 (OWN-2 5.2 simulation): with {@code access.write = "text == $user.id"} (text standing in
     * for an owner field) the rule was evaluated against the STORED row on an update, so its owner
     * could rewrite the owner field to anyone else and hand the row away. The row AS WRITTEN must
     * satisfy the rule too, and a refused reassignment must leave the stored row untouched.
     */
    @Test
    void ownerCannotReassignARowOutOfTheirOwnWriteScope() {
        ConceptGateway gateway = ConceptGateways.inMemory(labelPolicy(null, "text == $user.id"));
        ExecutionContext alice = new ExecutionContext("tenant-a", "alice", Map.of(), java.util.Set.of("USER"));
        gateway.save(new ConceptWriteRequest("Label", "label-o1", null, Map.of("text", "alice")), alice);

        ConceptGatewayAccessDeniedException denied = assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> gateway.save(new ConceptWriteRequest("Label", "label-o1", null, Map.of("text", "bob")), alice));
        assertEquals("ROW_SCOPE_DENIED", denied.code());
        assertEquals("alice", gateway.read(new ConceptReadRequest("Label", "label-o1", "tenant-a"), alice).orElseThrow().data().get("text"),
                "a refused reassignment must not change the stored row");
    }

    /** SEC-16: the second check only adds the NEW row -- an edit that stays inside the caller's scope still succeeds. */
    @Test
    void ownerCanStillEditARowAndKeepItInScope() {
        ConceptGateway gateway = ConceptGateways.inMemory(labelPolicy(null, "text == $user.id"));
        ExecutionContext alice = new ExecutionContext("tenant-a", "alice", Map.of(), java.util.Set.of("USER"));
        gateway.save(new ConceptWriteRequest("Label", "label-o2", null, Map.of("text", "alice", "note", "a")), alice);

        ConceptRecord saved = gateway.save(
                new ConceptWriteRequest("Label", "label-o2", null, Map.of("text", "alice", "note", "b")), alice);

        assertEquals("b", saved.data().get("note"));
    }

    /** SEC-16: a partial update that omits the owner field keeps the stored owner, so it is judged on that. */
    @Test
    void partialUpdateIsJudgedOnTheRowItProduces() {
        ConceptGatewaySemanticPolicy policy = labelPolicy(null, "text == $user.id");
        ExecutionContext alice = new ExecutionContext("tenant-a", "alice", Map.of(), java.util.Set.of("USER"));
        ConceptRecord stored = new ConceptRecord("Label", "label-o3", "tenant-a", Map.of("text", "alice", "note", "a"));
        ConceptGatewayRequestContext request = new ConceptGatewayRequestContext(
                ConceptGatewayOperation.SAVE, "Label", "label-o3", "tenant-a", Map.of("note", "b"), alice, Optional.of(stored));

        assertTrue(policy.isRowWritable(request));
        assertFalse(policy.isRowWritable(request.withData(Map.of("text", "bob"))));
    }

    // ---- SEC-16 parent-scope half: parentField('<referenceField>', '<targetField>') in access.write ----------

    private static final String PARENT_RULE = "parentField('participantId', 'coordinator') == $user.id";

    private static ConfiguredConceptGatewaySemanticPolicy participantVisitPolicy(String visitWriteRule) {
        return new ConfiguredConceptGatewaySemanticPolicy(List.of(
                new ConfiguredConceptGatewaySemanticPolicy.ConceptDefinition(
                        "Participant",
                        Map.of("coordinator", plainField("coordinator", null)),
                        List.of(), null, java.util.Set.of(), null),
                new ConfiguredConceptGatewaySemanticPolicy.ConceptDefinition(
                        "Visit",
                        Map.of("participantId", plainField("participantId", "Participant"),
                                "coordinator", plainField("coordinator", null),
                                "note", plainField("note", null)),
                        List.of(), null, java.util.Set.of(),
                        new ConfiguredConceptGatewaySemanticPolicy.AccessRules(null, visitWriteRule))));
    }

    private static ConfiguredConceptGatewaySemanticPolicy.FieldDefinition plainField(String name, String referenceTarget) {
        return new ConfiguredConceptGatewaySemanticPolicy.FieldDefinition(
                name, false, List.of(), null, null, null, false, referenceTarget, null);
    }

    private static ConceptGateway participantGateway() {
        return participantGateway(PARENT_RULE);
    }

    private static ConceptGateway participantGateway(String visitWriteRule) {
        ConceptGateway gateway = ConceptGateways.inMemory(participantVisitPolicy(visitWriteRule));
        ExecutionContext admin = new ExecutionContext("tenant-a", "admin", Map.of(), java.util.Set.of("ADMIN"));
        gateway.save(new ConceptWriteRequest("Participant", "p-alice", null, Map.of("coordinator", "alice")), admin);
        gateway.save(new ConceptWriteRequest("Participant", "p-bob", null, Map.of("coordinator", "bob")), admin);
        return gateway;
    }

    /** The hole SEC-16 left: alice's own coordinator field says alice, but the parent is bob's. */
    @Test
    void childCannotBeCreatedUnderAnotherCoordinatorsParent() {
        ConceptGateway gateway = participantGateway();
        ExecutionContext alice = new ExecutionContext("tenant-a", "alice", Map.of(), java.util.Set.of("USER"));

        ConceptGatewayAccessDeniedException denied = assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> gateway.save(new ConceptWriteRequest("Visit", "v1", null,
                        Map.of("participantId", "p-bob", "coordinator", "alice")), alice));
        assertEquals("ROW_SCOPE_DENIED", denied.code());
        assertTrue(gateway.read(new ConceptReadRequest("Visit", "v1", "tenant-a"), alice).isEmpty(),
                "a refused create must not store anything");
    }

    @Test
    void childCanBeCreatedAndEditedUnderTheCallersOwnParent() {
        ConceptGateway gateway = participantGateway();
        ExecutionContext alice = new ExecutionContext("tenant-a", "alice", Map.of(), java.util.Set.of("USER"));

        gateway.save(new ConceptWriteRequest("Visit", "v2", null, Map.of("participantId", "p-alice", "note", "a")), alice);
        ConceptRecord edited = gateway.save(
                new ConceptWriteRequest("Visit", "v2", null, Map.of("participantId", "p-alice", "note", "b")), alice);

        assertEquals("b", edited.data().get("note"));
    }

    /** Re-parenting is judged on the NEW parent too, exactly as SEC-16's reassign half judges the new owner. */
    @Test
    void childCannotBeMovedUnderAnotherCoordinatorsParent() {
        ConceptGateway gateway = participantGateway();
        ExecutionContext alice = new ExecutionContext("tenant-a", "alice", Map.of(), java.util.Set.of("USER"));
        gateway.save(new ConceptWriteRequest("Visit", "v3", null, Map.of("participantId", "p-alice")), alice);

        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> gateway.save(new ConceptWriteRequest("Visit", "v3", null, Map.of("participantId", "p-bob")), alice));
        assertEquals("p-alice", gateway.read(new ConceptReadRequest("Visit", "v3", "tenant-a"), alice)
                .orElseThrow().data().get("participantId"), "a refused move must leave the stored row alone");
    }

    /** Fail closed: no parent to consult means no write, whoever the caller is. */
    @Test
    void missingOrUnsetParentDeniesTheWrite() {
        ConceptGateway gateway = participantGateway();
        ExecutionContext alice = new ExecutionContext("tenant-a", "alice", Map.of(), java.util.Set.of("USER"));

        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> gateway.save(new ConceptWriteRequest("Visit", "v4", null, Map.of("participantId", "p-nobody")), alice));
        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> gateway.save(new ConceptWriteRequest("Visit", "v5", null, Map.of("note", "no parent at all")), alice));
    }

    /**
     * The validator refuses these shapes at model time, but a live-reloaded model can still carry one, and a
     * malformed {@code parentField} must deny the write rather than be skipped or guessed at.
     */
    @Test
    void malformedParentFieldCallsDenyTheWriteInsteadOfBeingSkipped() {
        ExecutionContext alice = new ExecutionContext("tenant-a", "alice", Map.of(), java.util.Set.of("USER"));
        Map<String, Object> ownParent = Map.of("participantId", "p-alice", "coordinator", "alice");

        ConceptGateway oneArgument = participantGateway("parentField('participantId') == $user.id");
        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> oneArgument.save(new ConceptWriteRequest("Visit", "v7", null, ownParent), alice),
                "parentField takes (referenceField, targetField): one argument is not a rule that holds");

        ConceptGateway numericArgument = participantGateway("parentField(1, 'coordinator') == $user.id");
        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> numericArgument.save(new ConceptWriteRequest("Visit", "v8", null, ownParent), alice),
                "parentField arguments are field-name strings: a number is not a rule that holds");
    }

    /** A parent in another tenant is not a parent: the lookup is tenant-scoped. */
    @Test
    void parentInAnotherTenantDoesNotCount() {
        ConceptGateway gateway = participantGateway();
        ExecutionContext otherTenantAdmin = new ExecutionContext("tenant-b", "admin", Map.of(), java.util.Set.of("ADMIN"));
        gateway.save(new ConceptWriteRequest("Participant", "p-other", null, Map.of("coordinator", "alice")), otherTenantAdmin);
        ExecutionContext alice = new ExecutionContext("tenant-a", "alice", Map.of(), java.util.Set.of("USER"));

        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> gateway.save(new ConceptWriteRequest("Visit", "v6", null, Map.of("participantId", "p-other")), alice));
    }

    private static ConfiguredConceptGatewaySemanticPolicy curatedLabelPolicy() {
        return curatedLabelPolicy("$user.roles.contains('CURATOR')");
    }

    private static ConfiguredConceptGatewaySemanticPolicy curatedLabelPolicy(String writeRule) {
        return labelPolicy(null, writeRule);
    }

    private static ConfiguredConceptGatewaySemanticPolicy labelPolicy(String readRule, String writeRule) {
        return new ConfiguredConceptGatewaySemanticPolicy(List.of(
                new ConfiguredConceptGatewaySemanticPolicy.ConceptDefinition(
                        "Label",
                        Map.of(
                                "text",
                                new ConfiguredConceptGatewaySemanticPolicy.FieldDefinition(
                                        "text",
                                        false,
                                        List.of(),
                                        null,
                                        null,
                                        null
                                )
                        ),
                        List.of(),
                        null,
                        java.util.Set.of(),
                        new ConfiguredConceptGatewaySemanticPolicy.AccessRules(
                                readRule,
                                writeRule
                        )
                )
        ));
    }

    private static ConfiguredConceptGatewaySemanticPolicy payrollPolicy() {
        return new ConfiguredConceptGatewaySemanticPolicy(List.of(
                ConfiguredConceptGatewaySemanticPolicy.ConceptDefinition.of(
                        "Payroll",
                        List.of(
                                new ConfiguredConceptGatewaySemanticPolicy.FieldDefinition(
                                        "employeeName",
                                        false,
                                        List.of(),
                                        null,
                                        null,
                                        null
                                ),
                                new ConfiguredConceptGatewaySemanticPolicy.FieldDefinition(
                                        "salary",
                                        false,
                                        List.of(),
                                        null,
                                        null,
                                        null,
                                        false,
                                        null,
                                        new ConfiguredConceptGatewaySemanticPolicy.AccessRules(
                                                "$user.actorId == 'manager-1'",
                                                "$user.actorId == 'manager-1'"
                                        )
                                )
                        ),
                        List.of(),
                        null
                )
        ));
    }

    private static ConfiguredConceptGatewaySemanticPolicy patientPolicy() {
        return new ConfiguredConceptGatewaySemanticPolicy(List.of(
                ConfiguredConceptGatewaySemanticPolicy.ConceptDefinition.of(
                        "Patient",
                        List.of(
                                new ConfiguredConceptGatewaySemanticPolicy.FieldDefinition(
                                        "allergies",
                                        false,
                                        List.of(),
                                        null,
                                        null,
                                        null
                                )
                        ),
                        List.of(new ConfiguredConceptGatewaySemanticPolicy.InvariantDefinition(
                                "allergyCodesUnique",
                                "allergies.uniqueBy(code)"
                        )),
                        null
                )
        ));
    }

    private static ConfiguredConceptGatewaySemanticPolicy expensePolicy() {
        return expensePolicy(null);
    }

    private static ConfiguredConceptGatewaySemanticPolicy expensePolicy(String submitUserGuard) {
        return new ConfiguredConceptGatewaySemanticPolicy(List.of(
                ConfiguredConceptGatewaySemanticPolicy.ConceptDefinition.of(
                        "Expense",
                        List.of(
                                new ConfiguredConceptGatewaySemanticPolicy.FieldDefinition(
                                        "amount",
                                        true,
                                        List.of(),
                                        null,
                                        null,
                                        null
                                ),
                                new ConfiguredConceptGatewaySemanticPolicy.FieldDefinition(
                                        "status",
                                        true,
                                        List.of("draft", "submitted", "paid"),
                                        null,
                                        null,
                                        null
                                ),
                                new ConfiguredConceptGatewaySemanticPolicy.FieldDefinition(
                                        "internalNote",
                                        false,
                                        List.of(),
                                        null,
                                        null,
                                        null,
                                        true
                                )
                        ),
                        List.of(new ConfiguredConceptGatewaySemanticPolicy.InvariantDefinition(
                                "positiveAmount",
                                "amount > 0"
                        )),
                        ConfiguredConceptGatewaySemanticPolicy.LifecycleDefinition.of(
                                "status",
                                "draft",
                                List.of("draft", "submitted", "paid"),
                                List.of(new ConfiguredConceptGatewaySemanticPolicy.StateTransition("draft", "submitted")),
                                submitUserGuard == null ? Map.of() : Map.of(
                                        new ConfiguredConceptGatewaySemanticPolicy.StateTransition("draft", "submitted"),
                                        submitUserGuard),
                                Map.of()
                        )
                )
        ));
    }
}
