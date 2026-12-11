package com.npdev.adapters.signature.x509;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ports.SignatureDocuments;
import com.npdev.kernel.ports.SignatureException;
import com.npdev.kernel.ports.SignatureRequest;
import com.npdev.kernel.ports.SignatureVerdict;
import com.npdev.kernel.ports.SignedDocument;

import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cms.CMSProcessableByteArray;
import org.bouncycastle.cms.CMSSignedData;
import org.bouncycastle.cms.CMSSignedDataGenerator;
import org.bouncycastle.cms.SignerInformation;
import org.bouncycastle.cms.jcajce.JcaSignerInfoGeneratorBuilder;
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * REG-384 slice 1. Every refusal is paired with the same call succeeding (a verdict that is "invalid" for the wrong reason
 * would otherwise pass), and the certificates are a throw-away PKI built in memory: nothing here is a real certificate.
 */
class X509SignatureCapabilityAdapterTest {

    private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Instant DECADE_AGO = NOW.minus(3650, ChronoUnit.DAYS);
    private static final Instant DECADE_AHEAD = NOW.plus(3650, ChronoUnit.DAYS);
    private static final Instant YEAR_AGO = NOW.minus(365, ChronoUnit.DAYS);
    private static final Instant YEAR_AHEAD = NOW.plus(365, ChronoUnit.DAYS);
    private static final String PASSWORD = "s3cret pass";
    private static final Map<String, Object> ALICE = Map.of("actorId", "alice", "tenantId", "t1");

    private static TestPki.Ca root;
    private static TestPki.Ca intermediate;
    private static TestPki.Ca strangerRoot;
    private static TestPki.Leaf alice;

    @TempDir
    Path dir;

    @BeforeAll
    static void pki() {
        root = TestPki.root("NPDev Test Root", DECADE_AGO, DECADE_AHEAD);
        intermediate = TestPki.intermediate(root, "NPDev Test Intermediate", DECADE_AGO, DECADE_AHEAD);
        strangerRoot = TestPki.root("Stranger Root", DECADE_AGO, DECADE_AHEAD);
        alice = TestPki.signer(intermediate, "Alice Signer", YEAR_AGO, YEAR_AHEAD);
    }

    // ---------------------------------------------------------------------------------------------- fixtures

    private Path pfx() {
        return dir.resolve("certificate.pfx");
    }

    private Path pass() {
        return dir.resolve("certificate.pass");
    }

    private Path trust() {
        return dir.resolve("trust");
    }

    /** The app's secrets folder: a certificate, its password file, and the given roots as trust anchors. */
    private void install(TestPki.Leaf leaf, TestPki.Ca... anchors) throws IOException {
        TestPki.writePfx(pfx(), PASSWORD, leaf);
        Files.writeString(pass(), PASSWORD + "\n");
        Files.createDirectories(trust());
        for (int i = 0; i < anchors.length; i++) {
            TestPki.writePem(trust().resolve("anchor-" + i + ".crt"), anchors[i].cert());
        }
    }

    private X509SignatureCapabilityAdapter adapter() {
        return adapterAt(CLOCK);
    }

    private X509SignatureCapabilityAdapter adapterAt(Clock clock) {
        // the slice-1 tests are about the detached CMS, also for the PDF-labelled fixture (a fake PDF body that PAdES would refuse)
        return new X509SignatureCapabilityAdapter(new X509Settings(pfx(), pass(), null, trust()).withPdf(PdfFormat.DETACHED), clock);
    }

    private static Clock at(Instant instant) {
        return Clock.fixed(instant, ZoneOffset.UTC);
    }

    private static SignedDocument signByAlice(X509SignatureCapabilityAdapter adapter, Object document) {
        return adapter.sign(new SignatureRequest(document, "alice", "alice", "t1"));
    }

    private static SignedDocument with(SignedDocument signed, String member, String value) {
        Map<String, Object> map = new LinkedHashMap<>(signed.toMap());
        map.put(member, value);
        return SignedDocument.fromMap(map);
    }

    private static String reason(SignatureVerdict verdict) {
        return verdict.reason();
    }

    private static Map<String, Object> pdf() {
        byte[] bytes = "%PDF-1.4\n1 0 obj << /Type /Catalog >> endobj\n%%EOF\n".getBytes(StandardCharsets.US_ASCII);
        return Map.of("filename", "contract.pdf", "contentType", "application/pdf",
                "contentBase64", Base64.getEncoder().encodeToString(bytes));
    }

    /** A signature from a certificate that did not pass {@code sign}'s own checks, built the way {@code sign} builds one. */
    private static SignedDocument forge(TestPki.Leaf leaf, String text) throws Exception {
        SignatureDocuments.Canonical canonical = SignatureDocuments.canonicalize(text);
        String keyId = Pkcs12Credential.keyIdOf(leaf.cert());
        String signedAt = NOW.toString();
        byte[] envelope = SignatureDocuments.signingMessage(
                canonical.kind(), canonical.digestHex(), "alice", "alice", "t1", signedAt, keyId);
        byte[] cms = Cades.sign(leaf.keys().getPrivate(), leaf.cert(), leaf.chain(), canonical.bytes(), envelope, NOW, false);
        return new SignedDocument(Cades.algorithmLabel(leaf.cert()), keyId, canonical.kind(), canonical.digestHex(),
                "alice", "alice", "t1", signedAt, Base64.getEncoder().encodeToString(cms));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> ok(CapabilityResult result) {
        assertTrue(result.ok(), () -> "expected success but got " + result);
        return (Map<String, Object>) result.value();
    }

    private static CapabilityResult call(X509SignatureCapabilityAdapter adapter, String operation, Map<String, Object> state,
                                         Object... args) {
        return adapter.invoke(
                new CapabilityCall("signature", "SignatureCapability", "signature-x509", operation, new ArrayList<>(List.of(args))), state);
    }

    // ---------------------------------------------------------------------------------------------- the happy path

    @Test
    void identifiesItselfAsTheSignatureCapability() throws Exception {
        install(alice, root);
        X509SignatureCapabilityAdapter adapter = adapter();
        assertEquals("signature-x509", adapter.adapterId());
        assertEquals("signature", adapter.capability());
        assertEquals("SignatureCapability", adapter.capabilityType());
    }

    @Test
    void signThenVerifyRoundTripsForTextJsonAndBytesAndSaysWhoSignedWhen() throws Exception {
        install(alice, root);
        X509SignatureCapabilityAdapter adapter = adapter();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", "o-1");
        row.put("total", 5);
        for (Object document : new Object[] {"Contract no. 42, signed in good faith", row, pdf()}) {
            Map<String, Object> signature = ok(call(adapter, "sign", ALICE, document));
            assertEquals("CAdES-B-B/RSA-SHA256", signature.get("algorithm"));
            assertEquals("alice", signature.get("signer"));
            assertEquals("t1", signature.get("tenant"));
            assertEquals(NOW.toString(), signature.get("signedAt"));
            assertTrue(String.valueOf(signature.get("keyId")).matches("[0-9a-f]{16}"));
            Map<String, Object> verdict = ok(call(adapter, "verify", ALICE, document, signature));
            assertEquals(true, verdict.get("valid"), String.valueOf(verdict));
            assertEquals("OK", verdict.get("reason"));
        }
    }

    @Test
    void theKeyIdIsTheCertificateFingerprintAndTheSignerDefaultsToTheActor() throws Exception {
        install(alice, root);
        X509SignatureCapabilityAdapter adapter = adapter();
        SignedDocument signed = adapter.sign(new SignatureRequest("a document", null, "bob", "t1"));
        assertEquals("bob", signed.signer());
        assertEquals(Pkcs12Credential.keyIdOf(alice.cert()), signed.keyId());
        assertEquals(adapter.currentKeyId(), signed.keyId());
    }

    @Test
    void anEllipticCurveCertificateSignsToo() throws Exception {
        TestPki.Leaf ec = TestPki.leaf(intermediate, "Eve EC", TestPki.ec(), YEAR_AGO, YEAR_AHEAD,
                new KeyUsage(KeyUsage.digitalSignature), new KeyPurposeId[] {KeyPurposeId.id_kp_emailProtection});
        install(ec, root);
        X509SignatureCapabilityAdapter adapter = adapter();
        SignedDocument signed = signByAlice(adapter, "ecdsa document");
        assertEquals("CAdES-B-B/ECDSA-SHA256", signed.algorithm());
        assertEquals("OK", reason(adapter.verify("ecdsa document", signed, "t1")));
    }

    // ---------------------------------------------------------------------------------------------- interoperability

    @Test
    void theSignatureIsAStandardDetachedCmsOverTheRealBytesThatAPlainVerifierAccepts() throws Exception {
        install(alice, root);
        Map<String, Object> document = pdf();
        SignedDocument signed = signByAlice(adapter(), document);
        byte[] realBytes = Base64.getDecoder().decode((String) document.get("contentBase64"));
        byte[] cms = Base64.getDecoder().decode(signed.signature());

        CMSSignedData data = new CMSSignedData(new CMSProcessableByteArray(realBytes), cms);
        SignerInformation signer = data.getSignerInfos().getSigners().iterator().next();
        X509CertificateHolder holder = (X509CertificateHolder) data.getCertificates().getMatches(signer.getSID()).iterator().next();
        assertTrue(signer.verify(new JcaSimpleSignerInfoVerifierBuilder().build(holder)), "plain Bouncy Castle must verify it");

        byte[] otherBytes = realBytes.clone();
        otherBytes[0] ^= 1;
        CMSSignedData other = new CMSSignedData(new CMSProcessableByteArray(otherBytes), cms);
        SignerInformation otherSigner = other.getSignerInfos().getSigners().iterator().next();
        assertThrows(org.bouncycastle.cms.CMSException.class,
                () -> otherSigner.verify(new JcaSimpleSignerInfoVerifierBuilder().build(holder)),
                "control: the same CMS must NOT verify against a changed file");
    }

    @Test
    void opensslAcceptsTheSignatureAgainstTheFileAndRefusesAChangedFile() throws Exception {
        assumeTrue(opensslAvailable(), "openssl is not on the PATH");
        install(alice, root);
        Map<String, Object> document = pdf();
        SignedDocument signed = signByAlice(adapter(), document);
        byte[] realBytes = Base64.getDecoder().decode((String) document.get("contentBase64"));
        Files.write(dir.resolve("sig.der"), Base64.getDecoder().decode(signed.signature()));
        Files.write(dir.resolve("doc.bin"), realBytes);
        TestPki.writePem(dir.resolve("root.pem"), root.cert());

        assertEquals(0, openssl("cms", "-verify", "-inform", "DER", "-in", "sig.der", "-content", "doc.bin", "-binary",
                "-CAfile", "root.pem", "-purpose", "any", "-no_check_time", "-out", "out.bin"), "openssl must accept the real file");
        assertArrayEquals(realBytes, Files.readAllBytes(dir.resolve("out.bin")));

        byte[] changed = realBytes.clone();
        changed[3] ^= 1;
        Files.write(dir.resolve("doc.bin"), changed);
        assertNotEquals(0, openssl("cms", "-verify", "-inform", "DER", "-in", "sig.der", "-content", "doc.bin", "-binary",
                "-CAfile", "root.pem", "-purpose", "any", "-no_check_time", "-out", "out2.bin"), "openssl must refuse a changed file");
    }

    private static boolean opensslAvailable() {
        try {
            Process process = new ProcessBuilder("openssl", "version").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    private int openssl(String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add("openssl");
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        byte[] output = process.getInputStream().readAllBytes();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "openssl hung");
        System.out.println("openssl " + String.join(" ", args) + " -> " + process.exitValue() + " " + new String(output, StandardCharsets.UTF_8).trim());
        return process.exitValue();
    }

    // ---------------------------------------------------------------------------------------------- the document and the record

    @Test
    void aChangedDocumentIsDigestMismatch() throws Exception {
        install(alice, root);
        X509SignatureCapabilityAdapter adapter = adapter();
        SignedDocument signed = signByAlice(adapter, "pay 100");
        assertEquals("OK", reason(adapter.verify("pay 100", signed, "t1")));
        SignatureVerdict verdict = adapter.verify("pay 900", signed, "t1");
        assertFalse(verdict.valid());
        assertEquals("DIGEST_MISMATCH", verdict.reason());
    }

    @Test
    void aChangedSignerActorTenantOrTimeInTheRecordIsBadSignature() throws Exception {
        install(alice, root);
        X509SignatureCapabilityAdapter adapter = adapter();
        SignedDocument signed = signByAlice(adapter, "pay 100");
        assertEquals("OK", reason(adapter.verify("pay 100", signed, "t1")));
        assertEquals("BAD_SIGNATURE", reason(adapter.verify("pay 100", with(signed, "signer", "mallory"), "t1")));
        assertEquals("BAD_SIGNATURE", reason(adapter.verify("pay 100", with(signed, "actor", "mallory"), "t1")));
        assertEquals("BAD_SIGNATURE", reason(adapter.verify("pay 100", with(signed, "signedAt", "2020-01-01T00:00:00Z"), "t1")));
        assertEquals("BAD_SIGNATURE", reason(adapter.verify("pay 100", with(signed, "tenant", "t2"), "t2")));
        assertEquals("BAD_SIGNATURE", reason(adapter.verify("pay 100", with(signed, "keyId", "0123456789abcdef"), "t1")));
    }

    @Test
    void aSignatureFromAnotherTenantIsTenantMismatch() throws Exception {
        install(alice, root);
        X509SignatureCapabilityAdapter adapter = adapter();
        SignedDocument signed = signByAlice(adapter, "pay 100");
        assertEquals("OK", reason(adapter.verify("pay 100", signed, "t1")));
        assertEquals("TENANT_MISMATCH", reason(adapter.verify("pay 100", signed, "t2")));
    }

    @Test
    void anAlteredOrMalformedCmsIsBadSignature() throws Exception {
        install(alice, root);
        X509SignatureCapabilityAdapter adapter = adapter();
        SignedDocument signed = signByAlice(adapter, "pay 100");
        assertEquals("OK", reason(adapter.verify("pay 100", signed, "t1")));

        byte[] cms = Base64.getDecoder().decode(signed.signature());
        byte[] flipped = cms.clone();
        flipped[flipped.length - 1] ^= 1;   // the last bytes are the signature value
        assertEquals("BAD_SIGNATURE", reason(adapter.verify("pay 100", with(signed, "signature",
                Base64.getEncoder().encodeToString(flipped)), "t1")));
        assertEquals("BAD_SIGNATURE", reason(adapter.verify("pay 100", with(signed, "signature",
                Base64.getEncoder().encodeToString(java.util.Arrays.copyOf(cms, cms.length / 2))), "t1")));
        assertEquals("BAD_SIGNATURE", reason(adapter.verify("pay 100", with(signed, "signature",
                Base64.getEncoder().encodeToString("not a cms at all".getBytes(StandardCharsets.UTF_8))), "t1")));
        assertEquals("BAD_SIGNATURE", reason(adapter.verify("pay 100", with(signed, "signature", "***not base64***"), "t1")));
    }

    @Test
    void aValidSignatureOfAnotherDocumentLiftedOntoThisOneIsRefused() throws Exception {
        install(alice, root);
        X509SignatureCapabilityAdapter adapter = adapter();
        SignedDocument forThis = signByAlice(adapter, "pay 100");
        SignedDocument forThat = signByAlice(adapter, "pay 900");
        assertEquals("OK", reason(adapter.verify("pay 100", forThis, "t1")));
        // this record, that CMS: the digest in the record is right, the signature covers other bytes
        assertEquals("BAD_SIGNATURE", reason(adapter.verify("pay 100", with(forThis, "signature", forThat.signature()), "t1")));
    }

    @Test
    void aCmsThatCarriesItsOwnContentIsRefusedEvenWhenEverythingElseIsRight() throws Exception {
        install(alice, root);
        SignedDocument detached = forge(alice, "pay 100");
        assertEquals("OK", reason(adapter().verify("pay 100", detached, "t1")));

        SignatureDocuments.Canonical canonical = SignatureDocuments.canonicalize("pay 100");
        byte[] envelope = SignatureDocuments.signingMessage(canonical.kind(), canonical.digestHex(), "alice", "alice", "t1",
                detached.signedAt(), detached.keyId());
        byte[] attached = Cades.sign(alice.keys().getPrivate(), alice.cert(), alice.chain(), canonical.bytes(), envelope, NOW, true);
        assertEquals("BAD_SIGNATURE", reason(adapter().verify("pay 100", with(detached, "signature",
                Base64.getEncoder().encodeToString(attached)), "t1")));
    }

    @Test
    void aSignatureThatDoesNotCarryItsSignersCertificateIsUnknownKey() throws Exception {
        install(alice, root);
        byte[] content = "pay 100".getBytes(StandardCharsets.UTF_8);
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(alice.keys().getPrivate());
        CMSSignedDataGenerator generator = new CMSSignedDataGenerator();
        generator.addSignerInfoGenerator(new JcaSignerInfoGeneratorBuilder(new JcaDigestCalculatorProviderBuilder().build())
                .build(signer, alice.cert()));
        byte[] withoutCertificate = generator.generate(new CMSProcessableByteArray(content), false).getEncoded();
        SignedDocument good = forge(alice, "pay 100");
        assertEquals("OK", reason(adapter().verify("pay 100", good, "t1")));
        assertEquals("UNKNOWN_KEY", reason(adapter().verify("pay 100", with(good, "signature",
                Base64.getEncoder().encodeToString(withoutCertificate)), "t1")));
    }

    @Test
    void aSignatureWhoseSignedCertificateReferenceNamesAnotherCertificateIsRefused() throws Exception {
        install(alice, root);
        // built here, not by Cades.sign: an independent producer's valid signature is accepted ...
        SignedDocument independent = independentlyBuilt(alice, alice.cert(), "pay 100");
        assertEquals("OK", reason(adapter().verify("pay 100", independent, "t1")), "control: the independent construction verifies");
        // ... and the same signature naming somebody else's certificate in its signed reference is not
        SignedDocument misnamed = independentlyBuilt(alice, intermediate.cert(), "pay 100");
        assertEquals("BAD_SIGNATURE", reason(adapter().verify("pay 100", misnamed, "t1")));
    }

    /** A CAdES-style CMS assembled straight from Bouncy Castle, naming {@code named} in signing-certificate-v2. */
    private static SignedDocument independentlyBuilt(TestPki.Leaf leaf, java.security.cert.X509Certificate named, String text)
            throws Exception {
        SignatureDocuments.Canonical canonical = SignatureDocuments.canonicalize(text);
        String keyId = Pkcs12Credential.keyIdOf(leaf.cert());
        String signedAt = NOW.toString();
        byte[] envelope = SignatureDocuments.signingMessage(
                canonical.kind(), canonical.digestHex(), "alice", "alice", "t1", signedAt, keyId);
        org.bouncycastle.asn1.ASN1EncodableVector attributes = new org.bouncycastle.asn1.ASN1EncodableVector();
        byte[] namedHash = java.security.MessageDigest.getInstance("SHA-256").digest(named.getEncoded());
        attributes.add(new org.bouncycastle.asn1.cms.Attribute(
                org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers.id_aa_signingCertificateV2,
                new org.bouncycastle.asn1.DERSet(new org.bouncycastle.asn1.ess.SigningCertificateV2(
                        new org.bouncycastle.asn1.ess.ESSCertIDv2(new org.bouncycastle.asn1.x509.AlgorithmIdentifier(
                                org.bouncycastle.asn1.nist.NISTObjectIdentifiers.id_sha256), namedHash)))));
        attributes.add(new org.bouncycastle.asn1.cms.Attribute(
                Cades.ENVELOPE_OID, new org.bouncycastle.asn1.DERSet(new org.bouncycastle.asn1.DEROctetString(envelope))));
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(leaf.keys().getPrivate());
        JcaSignerInfoGeneratorBuilder builder = new JcaSignerInfoGeneratorBuilder(new JcaDigestCalculatorProviderBuilder().build());
        builder.setSignedAttributeGenerator(new org.bouncycastle.cms.DefaultSignedAttributeTableGenerator(
                new org.bouncycastle.asn1.cms.AttributeTable(attributes)));
        CMSSignedDataGenerator generator = new CMSSignedDataGenerator();
        generator.addSignerInfoGenerator(builder.build(signer, leaf.cert()));
        generator.addCertificates(new org.bouncycastle.cert.jcajce.JcaCertStore(leaf.chain()));
        byte[] cms = generator.generate(new CMSProcessableByteArray(canonical.bytes()), false).getEncoded();
        return new SignedDocument(Cades.algorithmLabel(leaf.cert()), keyId, canonical.kind(), canonical.digestHex(),
                "alice", "alice", "t1", signedAt, Base64.getEncoder().encodeToString(cms));
    }

    @Test
    void theEd25519AdaptersSignaturesAreAnAlgorithmThisAdapterDoesNotSpeak() throws Exception {
        install(alice, root);
        X509SignatureCapabilityAdapter adapter = adapter();
        SignedDocument signed = signByAlice(adapter, "pay 100");
        assertEquals("OK", reason(adapter.verify("pay 100", signed, "t1")));
        assertEquals("ALGORITHM_UNSUPPORTED", reason(adapter.verify("pay 100", with(signed, "algorithm", "Ed25519"), "t1")));
    }

    // ---------------------------------------------------------------------------------------------- trust

    @Test
    void aSignatureWhoseChainDoesNotEndAtAConfiguredAnchorIsCertUntrusted() throws Exception {
        TestPki.Leaf foreign = TestPki.signer(TestPki.intermediate(strangerRoot, "Stranger CA", DECADE_AGO, DECADE_AHEAD),
                "Mallory", YEAR_AGO, YEAR_AHEAD);
        install(alice, root);
        SignedDocument fromAlice = signByAlice(adapter(), "pay 100");
        assertEquals("OK", reason(adapter().verify("pay 100", fromAlice, "t1")));
        assertEquals("CERT_UNTRUSTED", reason(adapter().verify("pay 100", forge(foreign, "pay 100"), "t1")));
    }

    @Test
    void theTrustDirectoryIsReReadWhenItChanges() throws Exception {
        install(alice, strangerRoot);                   // the signer's root is NOT trusted yet
        X509SignatureCapabilityAdapter adapter = adapter();
        SignedDocument signed = signByAlice(adapter, "pay 100");
        assertEquals("CERT_UNTRUSTED", reason(adapter.verify("pay 100", signed, "t1")));
        TestPki.writePem(trust().resolve("added-later.crt"), root.cert());
        assertEquals("OK", reason(adapter.verify("pay 100", signed, "t1")));
    }

    @Test
    void aPinnedCertificateInTheTrustDirectoryIsTrustedWithoutItsRoot() throws Exception {
        install(alice, strangerRoot);
        SignedDocument signed = signByAlice(adapter(), "pay 100");
        assertEquals("CERT_UNTRUSTED", reason(adapter().verify("pay 100", signed, "t1")));
        TestPki.writePem(trust().resolve("pinned-alice.crt"), alice.cert());
        assertEquals("OK", reason(adapter().verify("pay 100", signed, "t1")));
    }

    @Test
    void aTrustFileThatIsNotACertificateIsKeyUnavailableNotSilentlySkipped() throws Exception {
        install(alice, root);
        TestPki.Leaf bob = TestPki.signer(intermediate, "Bob Signer", YEAR_AGO, YEAR_AHEAD);
        SignedDocument fromBob = forge(bob, "pay 100");
        Files.writeString(trust().resolve("README.txt"), "not a certificate, and not named like one");
        assertEquals("OK", reason(adapter().verify("pay 100", fromBob, "t1")), "control: other file names are not looked at");

        Files.writeString(trust().resolve("broken.crt"), "this is not a certificate");
        SignatureException refusal = assertThrows(SignatureException.class, () -> adapter().verify("pay 100", fromBob, "t1"));
        assertEquals("SIGNATURE_KEY_UNAVAILABLE", refusal.code());
        assertTrue(refusal.getMessage().contains("broken.crt"), refusal.getMessage());

        Files.delete(trust().resolve("broken.crt"));
        assertEquals("OK", reason(adapter().verify("pay 100", fromBob, "t1")), "control: the same call succeeds without the bad file");
    }

    @Test
    void withNoTrustDirectoryOnlyTheAppsOwnCertificateIsTrusted() throws Exception {
        TestPki.Leaf mine = TestPki.selfSigned("My Own Dev Certificate", YEAR_AGO, YEAR_AHEAD);
        install(mine);                                  // no anchors written: trust/ is empty
        X509SignatureCapabilityAdapter adapter = adapter();
        SignedDocument own = signByAlice(adapter, "pay 100");
        assertEquals("OK", reason(adapter.verify("pay 100", own, "t1")), "control: its own signature is accepted");

        TestPki.Leaf someoneElse = TestPki.selfSigned("Someone Else", YEAR_AGO, YEAR_AHEAD);
        assertEquals("CERT_UNTRUSTED", reason(adapter.verify("pay 100", forge(someoneElse, "pay 100"), "t1")),
                "another self-signed certificate must not be trusted just because the trust directory is empty");
    }

    @Test
    void withNoTrustDirectoryAndNoCertificateNothingIsTrusted() throws Exception {
        install(alice, root);
        SignedDocument signed = signByAlice(adapter(), "pay 100");
        assertEquals("OK", reason(adapter().verify("pay 100", signed, "t1")));
        Files.delete(trust().resolve("anchor-0.crt"));
        Files.delete(pfx());
        assertEquals("CERT_UNTRUSTED", reason(adapter().verify("pay 100", signed, "t1")));
    }

    // ---------------------------------------------------------------------------------------------- time

    @Test
    void aCertificateThatHasExpiredSinceSigningIsCertExpiredAndOneNotYetValidIsCertNotYetValid() throws Exception {
        install(alice, root);
        SignedDocument signed = signByAlice(adapter(), "pay 100");
        assertEquals("OK", reason(adapterAt(CLOCK).verify("pay 100", signed, "t1")));
        assertEquals("CERT_EXPIRED", reason(adapterAt(at(YEAR_AHEAD.plus(1, ChronoUnit.DAYS))).verify("pay 100", signed, "t1")));
        assertEquals("CERT_NOT_YET_VALID", reason(adapterAt(at(YEAR_AGO.minus(1, ChronoUnit.DAYS))).verify("pay 100", signed, "t1")));
    }

    @Test
    void anExpiredIntermediateMakesTheChainUntrusted() throws Exception {
        TestPki.Ca shortLived = TestPki.intermediate(root, "Short Lived CA", DECADE_AGO, NOW.plus(100, ChronoUnit.DAYS));
        TestPki.Leaf signer = TestPki.signer(shortLived, "Carol", YEAR_AGO, YEAR_AHEAD);
        install(signer, root);
        SignedDocument signed = signByAlice(adapter(), "pay 100");
        assertEquals("OK", reason(adapterAt(CLOCK).verify("pay 100", signed, "t1")));
        // the leaf is still valid at +200 days; its issuer is not. The JDK path builder drops an expired CA before it can say
        // why, so the honest verdict is "this chain cannot be trusted now", not CERT_EXPIRED (which is the leaf or the anchor).
        assertEquals("CERT_UNTRUSTED", reason(adapterAt(at(NOW.plus(200, ChronoUnit.DAYS))).verify("pay 100", signed, "t1")));
    }

    @Test
    void anExpiredTrustAnchorNoLongerVouches() throws Exception {
        TestPki.Ca lapsing = TestPki.root("Lapsing Root", DECADE_AGO, NOW.plus(100, ChronoUnit.DAYS));
        TestPki.Leaf signer = TestPki.signer(lapsing, "Dave", YEAR_AGO, YEAR_AHEAD);
        install(signer, lapsing);
        SignedDocument signed = signByAlice(adapter(), "pay 100");
        assertEquals("OK", reason(adapterAt(CLOCK).verify("pay 100", signed, "t1")));
        assertEquals("CERT_EXPIRED", reason(adapterAt(at(NOW.plus(200, ChronoUnit.DAYS))).verify("pay 100", signed, "t1")));
    }

    // ---------------------------------------------------------------------------------------------- what a certificate may sign

    @Test
    void signRefusesACertificateThatIsExpiredNotYetValidOrNotForSigning() throws Exception {
        install(alice, root);
        assertEquals("OK", reason(adapter().verify("x", signByAlice(adapter(), "x"), "t1")));

        TestPki.Leaf expired = TestPki.signer(intermediate, "Old", NOW.minus(800, ChronoUnit.DAYS), NOW.minus(10, ChronoUnit.DAYS));
        TestPki.Leaf future = TestPki.signer(intermediate, "Young", NOW.plus(10, ChronoUnit.DAYS), YEAR_AHEAD);
        TestPki.Leaf encipherOnly = TestPki.leaf(intermediate, "Cipher", TestPki.rsa(2048), YEAR_AGO, YEAR_AHEAD,
                new KeyUsage(KeyUsage.keyEncipherment), null);
        TestPki.Leaf serverOnly = TestPki.leaf(intermediate, "Server", TestPki.rsa(2048), YEAR_AGO, YEAR_AHEAD,
                new KeyUsage(KeyUsage.digitalSignature), new KeyPurposeId[] {KeyPurposeId.id_kp_serverAuth});
        TestPki.Leaf weak = TestPki.leaf(intermediate, "Weak", TestPki.rsa(1024), YEAR_AGO, YEAR_AHEAD,
                new KeyUsage(KeyUsage.digitalSignature), null);
        TestPki.Leaf authority = TestPki.asLeaf(intermediate);
        for (TestPki.Leaf bad : List.of(expired, future, encipherOnly, serverOnly, weak, authority)) {
            install(bad, root);
            SignatureException refusal = assertThrows(SignatureException.class, () -> signByAlice(adapter(), "pay 100"),
                    bad.cert().getSubjectX500Principal().getName());
            assertEquals("SIGNATURE_CERT_UNUSABLE", refusal.code(), bad.cert().getSubjectX500Principal().getName());
        }
    }

    @Test
    void verifyNamesTheCertificateProblemOfASignatureMadeElsewhere() throws Exception {
        install(alice, root);
        assertEquals("OK", reason(adapter().verify("pay 100", forge(alice, "pay 100"), "t1")), "control: a fit certificate");

        TestPki.Leaf encipherOnly = TestPki.leaf(intermediate, "Cipher", TestPki.rsa(2048), YEAR_AGO, YEAR_AHEAD,
                new KeyUsage(KeyUsage.keyEncipherment), null);
        TestPki.Leaf serverOnly = TestPki.leaf(intermediate, "Server", TestPki.rsa(2048), YEAR_AGO, YEAR_AHEAD,
                new KeyUsage(KeyUsage.digitalSignature), new KeyPurposeId[] {KeyPurposeId.id_kp_serverAuth});
        TestPki.Leaf weak = TestPki.leaf(intermediate, "Weak", TestPki.rsa(1024), YEAR_AGO, YEAR_AHEAD,
                new KeyUsage(KeyUsage.digitalSignature), null);
        assertEquals("KEY_USAGE_INVALID", reason(adapter().verify("pay 100", forge(encipherOnly, "pay 100"), "t1")));
        assertEquals("KEY_USAGE_INVALID", reason(adapter().verify("pay 100", forge(serverOnly, "pay 100"), "t1")));
        assertEquals("KEY_USAGE_INVALID", reason(adapter().verify("pay 100", forge(TestPki.asLeaf(intermediate), "pay 100"), "t1")));
        assertEquals("ALGORITHM_UNSUPPORTED", reason(adapter().verify("pay 100", forge(weak, "pay 100"), "t1")));
    }

    // ---------------------------------------------------------------------------------------------- the credential

    @Test
    void aMissingCorruptOrWronglyKeyedCertificateFileIsKeyUnavailableNeverAGuess() throws Exception {
        install(alice, root);
        assertEquals("OK", reason(adapter().verify("x", signByAlice(adapter(), "x"), "t1")), "control: the right setup works");

        Files.delete(pfx());
        assertEquals("SIGNATURE_KEY_UNAVAILABLE", assertThrows(SignatureException.class, () -> signByAlice(adapter(), "x")).code());

        Files.write(pfx(), "this is not a pkcs12 file".getBytes(StandardCharsets.UTF_8));
        SignatureException corrupt = assertThrows(SignatureException.class, () -> signByAlice(adapter(), "x"));
        assertEquals("SIGNATURE_KEY_UNAVAILABLE", corrupt.code());

        install(alice, root);
        Files.writeString(pass(), "the wrong password\n");
        SignatureException wrong = assertThrows(SignatureException.class, () -> signByAlice(adapter(), "x"));
        assertEquals("SIGNATURE_KEY_UNAVAILABLE", wrong.code());
        assertTrue(wrong.getMessage().contains("password is wrong"), wrong.getMessage());
        assertFalse(wrong.getMessage().contains(PASSWORD));

        TestPki.writeTwoKeyPfx(pfx(), PASSWORD, alice, TestPki.signer(intermediate, "Second", YEAR_AGO, YEAR_AHEAD));
        Files.writeString(pass(), PASSWORD);
        SignatureException two = assertThrows(SignatureException.class, () -> signByAlice(adapter(), "x"));
        assertEquals("SIGNATURE_KEY_UNAVAILABLE", two.code());
        assertTrue(two.getMessage().contains("more than one private key"), two.getMessage());
    }

    @Test
    void aCertificateWithNoPasswordAnywhereIsHalfAConfigurationAndRefused() throws Exception {
        install(alice, root);
        assertEquals("OK", reason(adapter().verify("x", signByAlice(adapter(), "x"), "t1")), "control: with the password file");
        Files.delete(pass());
        SignatureException none = assertThrows(SignatureException.class, () -> signByAlice(adapter(), "x"));
        assertEquals("SIGNATURE_KEY_UNAVAILABLE", none.code());
        assertTrue(none.getMessage().contains(X509Settings.PASSWORD_ENVIRONMENT_VARIABLE), none.getMessage());
        Files.writeString(pass(), "  \n");
        assertEquals("SIGNATURE_KEY_UNAVAILABLE", assertThrows(SignatureException.class, () -> signByAlice(adapter(), "x")).code(),
                "a blank password file is no password");
    }

    @Test
    void theEnvironmentPasswordWinsOverThePasswordFileAndNothingPrintsIt() throws Exception {
        install(alice, root);
        Files.writeString(pass(), "stale password in the file");
        X509Settings settings = new X509Settings(pfx(), pass(), PASSWORD, trust());
        X509SignatureCapabilityAdapter adapter = new X509SignatureCapabilityAdapter(settings, CLOCK);
        assertEquals("OK", reason(adapter.verify("x", signByAlice(adapter, "x"), "t1")));
        assertFalse(settings.toString().contains(PASSWORD), settings.toString());
        assertTrue(settings.toString().contains("environmentPassword=set"));
        // control: without the environment value the stale file is what is used, and it fails
        X509SignatureCapabilityAdapter fromFile = new X509SignatureCapabilityAdapter(new X509Settings(pfx(), pass(), " ", trust()), CLOCK);
        assertEquals("SIGNATURE_KEY_UNAVAILABLE", assertThrows(SignatureException.class, () -> signByAlice(fromFile, "x")).code());
    }

    @Test
    void renewingTheCertificateIsPickedUpWithoutARestartAndOldSignaturesStillVerify() throws Exception {
        install(alice, root);
        X509SignatureCapabilityAdapter adapter = adapter();
        SignedDocument before = signByAlice(adapter, "pay 100");
        assertEquals("OK", reason(adapter.verify("pay 100", before, "t1")));

        TestPki.Leaf renewed = TestPki.signer(intermediate, "Alice Signer 2027", YEAR_AGO, YEAR_AHEAD);
        TestPki.writePfx(pfx(), PASSWORD, renewed);
        Files.setLastModifiedTime(pfx(), FileTime.fromMillis(System.currentTimeMillis() + 60_000));
        SignedDocument after = signByAlice(adapter, "pay 100");
        assertNotEquals(before.keyId(), after.keyId());
        assertEquals(Pkcs12Credential.keyIdOf(renewed.cert()), after.keyId());
        assertEquals("OK", reason(adapter.verify("pay 100", after, "t1")));
        assertEquals("OK", reason(adapter.verify("pay 100", before, "t1")), "the old certificate's signature is still good");
    }

    // ---------------------------------------------------------------------------------------------- the capability contract

    @Test
    void actorAndTenantComeFromTheFlowStateNeverFromTheArguments() throws Exception {
        install(alice, root);
        X509SignatureCapabilityAdapter adapter = adapter();
        Map<String, Object> signature = ok(call(adapter, "sign", Map.of("actorId", "carol", "tenantId", "t9"), "pay 100"));
        assertEquals("carol", signature.get("signer"));
        assertEquals("carol", signature.get("actor"));
        assertEquals("t9", signature.get("tenant"));
        Map<String, Object> verdict = ok(call(adapter, "verify", Map.of("tenantId", "t9"), "pay 100", signature));
        assertEquals(true, verdict.get("valid"));
        Map<String, Object> wrongTenant = ok(call(adapter, "verify", Map.of("tenantId", "t1"), "pay 100", signature));
        assertEquals("TENANT_MISMATCH", wrongTenant.get("reason"));
    }

    @Test
    void contractMistakesAreStableFailuresNotVerdicts() throws Exception {
        install(alice, root);
        X509SignatureCapabilityAdapter adapter = adapter();
        assertEquals("SIGNATURE_OPERATION_UNSUPPORTED", call(adapter, "countersign", ALICE, "x").error().code());
        assertEquals("SIGNATURE_DOCUMENT_REQUIRED", call(adapter, "sign", ALICE, "   ").error().code());
        assertTrue(call(adapter, "sign", ALICE, "x").ok(), "control: a real document signs");
    }
}
