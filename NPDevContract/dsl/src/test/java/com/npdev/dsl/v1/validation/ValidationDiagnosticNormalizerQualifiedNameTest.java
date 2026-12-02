package com.npdev.dsl.v1.validation;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-367 follow-up: a pack-qualified name ({@code payments::Charge}) is ONE name in a semantic message. The name
 * group of the normalizer used to stop at the first colon, so the pack id became the {@code concept}, the {@code path}
 * pointed at {@code concepts[payments]} (nothing is called that) and the {@code code} fell to the generic concept
 * one -- on every error about a concept, flow, capability or event a pack contributed, which is every pack-composed
 * app. The unqualified shapes are pinned alongside, so the fix cannot change what was already right.
 */
class ValidationDiagnosticNormalizerQualifiedNameTest {

    private static ValidationDiagnostic diag(String message) {
        return ValidationDiagnosticNormalizer.semanticDiagnostic(message, ValidationSeverity.ERROR);
    }

    // ---- concept ----

    @Test
    void aQualifiedConceptKeepsItsWholeNameInConceptAndPath() {
        ValidationDiagnostic d = diag("Concept payments::Charge: duplicate index name idx_a");
        assertEquals("payments::Charge", d.getConcept());
        assertEquals("concepts[payments::Charge]", d.getPath());
        assertEquals("concept_error", d.getCode());
    }

    @Test
    void anUnqualifiedConceptIsReadAsBefore() {
        ValidationDiagnostic d = diag("Concept Charge: duplicate index name idx_a");
        assertEquals("Charge", d.getConcept());
        assertEquals("concepts[Charge]", d.getPath());
        assertEquals("concept_error", d.getCode());
    }

    @Test
    void aColonLaterInTheDetailIsNotPartOfTheName() {
        ValidationDiagnostic d = diag("Concept Ride: expected a::b but found c");
        assertEquals("Ride", d.getConcept());
        assertEquals("concepts[Ride]", d.getPath());
    }

    // ---- concept field / invariant ----

    @Test
    void aFieldErrorOnAQualifiedConceptNamesTheConceptTheFieldAndTheSpecificCode() {
        ValidationDiagnostic d = diag("Concept payments::Charge field payer: reference target not found: Nobody");
        assertEquals("payments::Charge", d.getConcept());
        assertEquals("payer", d.getField());
        assertEquals("concepts[payments::Charge].fields[payer]", d.getPath());
        assertEquals("unknown_reference_target", d.getCode(), "it used to fall to the generic concept code");
    }

    @Test
    void aFieldErrorOnAnUnqualifiedConceptIsReadAsBefore() {
        ValidationDiagnostic d = diag("Concept Charge field payer: reference target not found: Nobody");
        assertEquals("Charge", d.getConcept());
        assertEquals("payer", d.getField());
        assertEquals("concepts[Charge].fields[payer]", d.getPath());
        assertEquals("unknown_reference_target", d.getCode());
    }

    @Test
    void anInvariantErrorOnAQualifiedConceptNamesTheConceptAndTheRule() {
        ValidationDiagnostic d = diag("Concept payments::Charge invariant positive: duplicate invariant name positive");
        assertEquals("payments::Charge", d.getConcept());
        assertEquals("concepts[payments::Charge].invariants[positive]", d.getPath());
        assertEquals("positive", d.getRuleName());
        assertEquals("duplicate_invariant_name", d.getCode());
    }

    // ---- flow, capability, event ----

    @Test
    void aQualifiedFlowCapabilityAndEventKeepTheirWholeNames() {
        assertEquals("flows[billing::Run]", diag("Flow billing::Run: step x is unknown").getPath());
        assertEquals("events[billing::Paid]", diag("Event billing::Paid: payload is invalid").getPath());
        ValidationDiagnostic capability = diag("Capability pix::Send operation go: duplicate operation name go");
        assertEquals("capabilities[pix::Send].operations[go]", capability.getPath());
        assertEquals("go", capability.getField());
        assertEquals("capabilities[pix::Send]", diag("Capability pix::Send: has no operations").getPath());
    }

    @Test
    void anUnqualifiedFlowCapabilityAndEventAreReadAsBefore() {
        assertEquals("flows[Run]", diag("Flow Run: step x is unknown").getPath());
        assertEquals("events[Paid]", diag("Event Paid: payload is invalid").getPath());
        assertEquals("capabilities[Send].operations[go]", diag("Capability Send operation go: duplicate operation name go").getPath());
    }

    // ---- default deny ----

    private static final String DENY_TAIL = " has no read/write rule and roles exist: add an access rule or a role grant, or write "
            + "\"access\": {\"read\": \"true\", \"write\": \"true\"} to open it on purpose -- suggestedFix: add \"%s\" to a role's concepts "
            + "(for example \"concepts\": {\"%s\": [\"read\"]}) or give the concept an access block";

    private static String denyMessage(String name) {
        return "Concept " + name + DENY_TAIL.formatted(name, name);
    }

    @Test
    void aDefaultDenyErrorOnAQualifiedConceptCarriesTheConceptThePathAndASpecificCode() {
        ValidationDiagnostic d = diag(denyMessage("notification::OutgoingMessage"));
        assertEquals("missing_access_rule", d.getCode());
        assertEquals("notification::OutgoingMessage", d.getConcept());
        assertEquals("concepts[notification::OutgoingMessage]", d.getPath());
        assertEquals("concepts", d.getSection());
        assertTrue(d.getSuggestedFix().startsWith("Add \"notification::OutgoingMessage\" to a role's concepts"), d.getSuggestedFix());
        assertEquals(denyMessage("notification::OutgoingMessage"), d.getMessage(), "the message itself is untouched");
    }

    @Test
    void aDefaultDenyErrorOnAnUnqualifiedConceptIsNoLongerBare() {
        ValidationDiagnostic d = diag(denyMessage("Ride"));
        assertEquals("missing_access_rule", d.getCode(), "it used to be the generic semantic_validation_error");
        assertEquals("Ride", d.getConcept());
        assertEquals("concepts[Ride]", d.getPath());
        assertNull(d.getField());
    }

    @Test
    void theNoRolesWarningAboutDefaultDenyIsAnotherMessageAndStaysGeneric() {
        ValidationDiagnostic d = ValidationDiagnosticNormalizer.semanticDiagnostic(
                "Model declares no roles, so every signed-in user can read and write these concepts: Note"
                        + " -- add roles[] with concept grants, or an access rule per concept, to restrict them",
                ValidationSeverity.WARNING);
        assertEquals("semantic_validation_warning", d.getCode());
        assertNull(d.getConcept());
    }
}
