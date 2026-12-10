package com.npdev.adapters.signature.inproc;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityErrorKind;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ports.SignatureException;
import com.npdev.kernel.ports.SignatureRequest;
import com.npdev.kernel.ports.SignatureVerdict;
import com.npdev.kernel.ports.SignedDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InProcSignatureCapabilityAdapterTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path keyDir;

    private InProcSignatureCapabilityAdapter adapter() {
        return new InProcSignatureCapabilityAdapter(keyDir, CLOCK);
    }

    private static CapabilityResult call(InProcSignatureCapabilityAdapter a, String op, Map<String, Object> state, Object... args) {
        return a.invoke(new CapabilityCall("signature", "SignatureCapability", "signature-inproc", op, new ArrayList<>(List.of(args))), state);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> ok(CapabilityResult r) {
        assertTrue(r.ok(), () -> "expected success but got " + r);
        return (Map<String, Object>) r.value();
    }

    private static final Map<String, Object> ALICE = Map.of("actorId", "alice", "tenantId", "t1");

    @Test
    void identifiesItself() {
        InProcSignatureCapabilityAdapter a = adapter();
        assertEquals("signature-inproc", a.adapterId());
        assertEquals("signature", a.capability());
        assertEquals("SignatureCapability", a.capabilityType());
    }

    @Test
    void signThenVerifyRoundTripsForTextJsonAndBytes() {
        InProcSignatureCapabilityAdapter a = adapter();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", "o-1");
        row.put("total", 5);
        Object[] documents = {
                "Contract no. 42, signed in good faith",
                row,
                Map.of("filename", "c.pdf", "contentType", "application/pdf",
                        "contentBase64", Base64.getEncoder().encodeToString(new byte[] {1, 2, 3, 4}))
        };
        for (Object document : documents) {
            Map<String, Object> signature = ok(call(a, "sign", ALICE, document));
            assertEquals("Ed25519", signature.get("algorithm"));
            assertEquals("alice", signature.get("signer"));
            assertEquals("t1", signature.get("tenant"));
            assertEquals("2026-12-09T12:00:00Z", signature.get("signedAt"));
            Map<String, Object> verdict = ok(call(a, "verify", ALICE, document, signature));
            assertEquals(true, verdict.get("valid"), String.valueOf(verdict));
            assertEquals("OK", verdict.get("reason"));
            assertEquals("alice", verdict.get("signer"));
        }
    }

    @Test
    void signingIsDeterministicAndFieldOrderAndNumberFormDoNotMatter() {
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("a", 1);
        first.put("b", new java.math.BigDecimal("5.0"));
        Map<String, Object> second = new LinkedHashMap<>();
        second.put("b", 5);
        second.put("a", 1L);
        Map<String, Object> s1 = ok(call(adapter(), "sign", ALICE, first));
        Map<String, Object> s2 = ok(call(adapter(), "sign", ALICE, second));
        assertEquals(s1, s2, "same key, clock and content must give the same signature");
    }

    @Test
    void aChangedDocumentIsDigestMismatchNotAnError() {
        InProcSignatureCapabilityAdapter a = adapter();
        Map<String, Object> signature = ok(call(a, "sign", ALICE, "pay 100"));
        Map<String, Object> verdict = ok(call(a, "verify", ALICE, "pay 900", signature));
        assertEquals(false, verdict.get("valid"));
        assertEquals("DIGEST_MISMATCH", verdict.get("reason"));
    }

    @Test
    void textAndJsonOfTheSameCharactersAreDifferentKinds() {
        InProcSignatureCapabilityAdapter a = adapter();
        Map<String, Object> signature = ok(call(a, "sign", ALICE, "{\"a\":1}"));
        Map<String, Object> verdict = ok(call(a, "verify", ALICE, Map.of("a", 1), signature));
        assertEquals("DIGEST_MISMATCH", verdict.get("reason"));
    }

    @Test
    void everySignedFieldIsProtected() {
        InProcSignatureCapabilityAdapter a = adapter();
        Map<String, Object> signature = ok(call(a, "sign", ALICE, "doc"));
        for (String field : List.of("signer", "actor", "signedAt", "keyId")) {
            Map<String, Object> forged = new LinkedHashMap<>(signature);
            forged.put(field, "keyId".equals(field) ? "0000000000000000" : "mallory");
            Map<String, Object> verdict = ok(call(a, "verify", ALICE, "doc", forged));
            assertEquals(false, verdict.get("valid"), field);
            assertEquals("keyId".equals(field) ? "UNKNOWN_KEY" : "BAD_SIGNATURE", verdict.get("reason"), field);
        }
        Map<String, Object> forged = new LinkedHashMap<>(signature);
        forged.put("signature", Base64.getEncoder().encodeToString(new byte[64]));
        assertEquals("BAD_SIGNATURE", ok(call(a, "verify", ALICE, "doc", forged)).get("reason"));
        forged.put("signature", "%%% not base64 %%%");
        assertEquals("BAD_SIGNATURE", ok(call(a, "verify", ALICE, "doc", forged)).get("reason"));
    }

    @Test
    void aSignatureMadeInOneTenantDoesNotVerifyInAnother() {
        InProcSignatureCapabilityAdapter a = adapter();
        Map<String, Object> signature = ok(call(a, "sign", ALICE, "doc"));
        Map<String, Object> verdict = ok(call(a, "verify", Map.of("actorId", "bob", "tenantId", "t2"), "doc", signature));
        assertEquals(false, verdict.get("valid"));
        assertEquals("TENANT_MISMATCH", verdict.get("reason"));
    }

    @Test
    void unknownAlgorithmIsReportedAsAVerdict() {
        InProcSignatureCapabilityAdapter a = adapter();
        Map<String, Object> forged = new LinkedHashMap<>(ok(call(a, "sign", ALICE, "doc")));
        forged.put("algorithm", "RSA");
        assertEquals("ALGORITHM_UNSUPPORTED", ok(call(a, "verify", ALICE, "doc", forged)).get("reason"));
    }

    @Test
    void signerDefaultsToTheActorAndAnExplicitSignerIsRecordedButTheActorStays() {
        InProcSignatureCapabilityAdapter a = adapter();
        assertEquals("alice", ok(call(a, "sign", ALICE, "doc")).get("signer"));
        Map<String, Object> explicit = ok(call(a, "sign", ALICE, "doc", "Legal Department"));
        assertEquals("Legal Department", explicit.get("signer"));
        assertEquals("alice", explicit.get("actor"));
    }

    @Test
    void theNamedFormReadsOneMapOnlyWhenEveryKeyIsAnArgumentName() {
        InProcSignatureCapabilityAdapter a = adapter();
        Map<String, Object> named = ok(call(a, "sign", ALICE, Map.of("document", "doc", "signer", "Ops")));
        assertEquals("Ops", named.get("signer"));
        assertEquals("text", named.get("kind"));
        // A row that merely has a field called "document" is itself the document.
        Map<String, Object> row = Map.of("document", "doc", "title", "T");
        assertEquals("json", ok(call(a, "sign", ALICE, row)).get("kind"));
        Map<String, Object> verdict = ok(call(a, "verify", ALICE,
                Map.of("document", "doc", "signature", named)));
        assertEquals("OK", verdict.get("reason"));
    }

    @Test
    void refusalsAreContractFailuresWithStableCodes() {
        InProcSignatureCapabilityAdapter a = adapter();
        assertRefused(call(a, "sign", ALICE), "SIGNATURE_DOCUMENT_REQUIRED");
        assertRefused(call(a, "sign", ALICE, "   "), "SIGNATURE_DOCUMENT_REQUIRED");
        assertRefused(call(a, "sign", Map.of("tenantId", "t1"), "doc"), "SIGNATURE_SIGNER_REQUIRED");
        assertRefused(call(a, "sign", ALICE, "x".repeat(9 * 1024 * 1024)), "SIGNATURE_DOCUMENT_TOO_LARGE");
        assertRefused(call(a, "sign", ALICE, "doc", "s".repeat(201)), "SIGNATURE_ARGS_INVALID");
        assertRefused(call(a, "sign", ALICE, Map.of("contentBase64", "%%%")), "SIGNATURE_ARGS_INVALID");
        assertRefused(call(a, "verify", ALICE, "doc"), "SIGNATURE_ARGS_INVALID");
        assertRefused(call(a, "verify", ALICE, "doc", "not a map"), "SIGNATURE_ARGS_INVALID");
        assertRefused(call(a, "verify", ALICE, "doc", Map.of("algorithm", "Ed25519")), "SIGNATURE_ARGS_INVALID");
        assertRefused(call(a, "countersign", ALICE, "doc"), "SIGNATURE_OPERATION_UNSUPPORTED");
    }

    private static void assertRefused(CapabilityResult result, String code) {
        assertFalse(result.ok(), "expected a refusal with " + code);
        assertEquals(code, result.error().code());
        assertEquals(CapabilityErrorKind.CONTRACT, result.error().kind());
    }

    @Test
    void anUnresolvedReferenceIsNotADocumentOrASigner() {
        InProcSignatureCapabilityAdapter a = adapter();
        // a flow step whose $ref names something absent hands the adapter the reference text itself
        assertRefused(call(a, "sign", ALICE, "$input.document"), "SIGNATURE_DOCUMENT_REQUIRED");
        assertRefused(call(a, "verify", ALICE, "$input.document", ok(call(a, "sign", ALICE, "doc"))), "SIGNATURE_DOCUMENT_REQUIRED");
        assertEquals("alice", ok(call(a, "sign", ALICE, "doc", "$input.signer")).get("signer"));
        assertRefused(call(a, "sign", Map.of("tenantId", "t1"), "doc", "$input.signer"), "SIGNATURE_SIGNER_REQUIRED");
        // ordinary text that merely contains a dollar sign is a document
        assertEquals("text", ok(call(a, "sign", ALICE, "pay $5 now")).get("kind"));
    }

    @Test
    void nothingIsCreatedUntilTheFirstSign() throws IOException {
        InProcSignatureCapabilityAdapter a = adapter();
        Path unused = keyDir.resolve("fresh");
        InProcSignatureCapabilityAdapter lazy = new InProcSignatureCapabilityAdapter(unused, CLOCK);
        Map<String, Object> signed = ok(call(a, "sign", ALICE, "doc"));
        // verify against an adapter whose directory has no key says UNKNOWN_KEY and must not create one
        assertEquals("UNKNOWN_KEY", ok(call(lazy, "verify", ALICE, "doc", signed)).get("reason"));
        assertFalse(Files.exists(unused));
    }

    @Test
    void theKeyIsCreatedOnceAndSurvivesANewAdapterInstance() {
        String first = adapter().currentKeyId();
        assertTrue(Files.exists(keyDir.resolve("signing-key.pem")));
        assertTrue(Files.exists(keyDir.resolve("signing-key.pub.pem")));
        assertEquals(first, adapter().currentKeyId());
        Map<String, Object> signature = ok(call(adapter(), "sign", ALICE, "doc"));
        assertEquals("OK", ok(call(adapter(), "verify", ALICE, "doc", signature)).get("reason"));
    }

    @Test
    void aHalfDeletedKeyPairIsNeverSilentlyReplaced() throws IOException {
        adapter().currentKeyId();
        Files.delete(keyDir.resolve("signing-key.pub.pem"));
        SignatureException e = assertThrows(SignatureException.class, () -> adapter().sign(
                new SignatureRequest("doc", "alice", "alice", "t1")));
        assertEquals("SIGNATURE_KEY_UNAVAILABLE", e.code());
        CapabilityResult r = call(adapter(), "sign", ALICE, "doc");
        assertFalse(r.ok());
        assertEquals("SIGNATURE_KEY_UNAVAILABLE", r.error().code());
        assertEquals(CapabilityErrorKind.PERMANENT, r.error().kind());
        assertFalse(Files.exists(keyDir.resolve("signing-key.pub.pem")), "no replacement half is minted");
    }

    @Test
    void aCorruptKeyFileIsUnavailableNotACrash() throws IOException {
        Files.writeString(keyDir.resolve("signing-key.pem"), "garbage");
        Files.writeString(keyDir.resolve("signing-key.pub.pem"), "garbage");
        CapabilityResult r = call(adapter(), "sign", ALICE, "doc");
        assertEquals("SIGNATURE_KEY_UNAVAILABLE", r.error().code());
        assertFalse(r.error().message().contains("garbage"));
    }

    @Test
    void aRetiredPublicKeyStillVerifiesAfterRotation() throws IOException {
        InProcSignatureCapabilityAdapter oldKey = adapter();
        Map<String, Object> signature = ok(call(oldKey, "sign", ALICE, "doc"));
        String oldId = oldKey.currentKeyId();
        Path retired = Files.createDirectories(keyDir.resolve("retired"));
        Files.move(keyDir.resolve("signing-key.pub.pem"), retired.resolve(oldId + ".pub.pem"));
        Files.delete(keyDir.resolve("signing-key.pem"));
        InProcSignatureCapabilityAdapter rotated = adapter();
        assertNotEquals(oldId, rotated.currentKeyId());
        assertEquals("OK", ok(call(rotated, "verify", ALICE, "doc", signature)).get("reason"));
        // and a keyId that tries to leave the retired directory is simply unknown
        Map<String, Object> forged = new LinkedHashMap<>(signature);
        forged.put("keyId", "../signing-key");
        assertEquals("UNKNOWN_KEY", ok(call(rotated, "verify", ALICE, "doc", forged)).get("reason"));
    }

    @Test
    void theTypedPortGivesTheSameVerdicts() {
        InProcSignatureCapabilityAdapter a = adapter();
        SignedDocument signed = a.sign(new SignatureRequest("doc", null, "alice", "t1"));
        assertEquals("alice", signed.signer());
        assertTrue(a.verify("doc", signed, "t1").valid());
        SignatureVerdict tampered = a.verify("doc!", signed, "t1");
        assertFalse(tampered.valid());
        assertEquals(SignatureVerdict.DIGEST_MISMATCH, tampered.reason());
        assertEquals(signed, SignedDocument.fromMap(signed.toMap()));
    }
}
