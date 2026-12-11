package com.npdev.adapters.signature.x509;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ports.SignatureException;
import com.npdev.kernel.ports.SignatureVerdict;
import com.npdev.kernel.ports.SignedDocument;

import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.DERSet;
import org.bouncycastle.asn1.cms.Attribute;
import org.bouncycastle.asn1.cms.AttributeTable;
import org.bouncycastle.asn1.cms.CMSAttributes;
import org.bouncycastle.asn1.cms.Time;
import org.bouncycastle.asn1.ess.ESSCertID;
import org.bouncycastle.asn1.ess.SigningCertificate;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.CertificatePolicies;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.PolicyInformation;
import org.bouncycastle.asn1.x509.qualified.ETSIQCObjectIdentifiers;
import org.bouncycastle.asn1.ASN1Encodable;
import org.bouncycastle.cert.jcajce.JcaCertStore;
import org.bouncycastle.cms.CMSProcessableByteArray;
import org.bouncycastle.cms.CMSSignedDataGenerator;
import org.bouncycastle.cms.DefaultSignedAttributeTableGenerator;
import org.bouncycastle.cms.SignerInfoGenerator;
import org.bouncycastle.cms.jcajce.JcaSignerInfoGeneratorBuilder;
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
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * REG-384 slice 4: verifying a signature somebody ELSE made (a detached {@code .p7s} beside a PDF, from a person's
 * certificate), and the level a valid verdict names. The signatures here are built WITHOUT {@link Cades} -- plain Bouncy Castle
 * and, when it is on the PATH, {@code openssl cms -sign} -- so the adapter is judged against signatures it did not make.
 * Every refusal sits next to the same call succeeding.
 */
class X509ExternalSignatureTest {

    private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Instant DECADE_AGO = NOW.minus(3650, ChronoUnit.DAYS);
    private static final Instant DECADE_AHEAD = NOW.plus(3650, ChronoUnit.DAYS);
    private static final Instant YEAR_AGO = NOW.minus(365, ChronoUnit.DAYS);
    private static final Instant YEAR_AHEAD = NOW.plus(365, ChronoUnit.DAYS);
    private static final String ICP_POLICY = "2.16.76.1.2.3.1";

    private static TestPki.Ca icpRoot;
    private static TestPki.Ca icpIntermediate;
    private static TestPki.Ca euRoot;
    private static TestPki.Ca privateRoot;
    private static TestPki.Ca strangerRoot;
    /** Maria: a person certificate under the "ICP-Brasil" test root, carrying an ICP-Brasil policy. */
    private static TestPki.Leaf maria;
    /** Chain-wise identical to Maria but with NO ICP policy: the root is in the ICP folder, the certificate does not say ICP. */
    private static TestPki.Leaf mariaWithoutPolicy;
    /** A person certificate carrying an ICP policy OID under a private CA nobody put in the ICP folder. */
    private static TestPki.Leaf mallory;
    private static TestPki.Leaf hans;

    @TempDir
    Path dir;

    @BeforeAll
    static void pki() {
        icpRoot = TestPki.root("Test AC Raiz ICP", DECADE_AGO, DECADE_AHEAD);
        icpIntermediate = TestPki.intermediate(icpRoot, "Test AC Intermediaria", DECADE_AGO, DECADE_AHEAD);
        euRoot = TestPki.root("Test QTSP Root", DECADE_AGO, DECADE_AHEAD);
        privateRoot = TestPki.root("Private CA", DECADE_AGO, DECADE_AHEAD);
        strangerRoot = TestPki.root("Stranger Root", DECADE_AGO, DECADE_AHEAD);
        maria = person(icpIntermediate, "MARIA DA SILVA:12345678909", List.of(policyExtension(ICP_POLICY)));
        mariaWithoutPolicy = person(icpIntermediate, "JOAO SEM POLITICA", List.of());
        mallory = person(privateRoot, "MALLORY", List.of(policyExtension(ICP_POLICY)));
        hans = person(euRoot, "HANS MUSTER", List.of(qualifiedStatements(true, true, true)));
    }

    private static TestPki.Leaf person(TestPki.Ca issuer, String name, List<Extension> extra) {
        return TestPki.leaf(issuer, name, TestPki.rsa(2048), YEAR_AGO, YEAR_AHEAD,
                new KeyUsage(KeyUsage.digitalSignature | KeyUsage.nonRepudiation),
                new KeyPurposeId[] {KeyPurposeId.id_kp_emailProtection}, extra);
    }

    private static Extension policyExtension(String oid) {
        try {
            return new Extension(Extension.certificatePolicies, false, new CertificatePolicies(
                    new PolicyInformation(new ASN1ObjectIdentifier(oid))).toASN1Primitive().getEncoded("DER"));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** QCStatements: QcCompliance, QcSSCD and a QcType of esign, each optional so a test can leave one out. */
    private static Extension qualifiedStatements(boolean compliance, boolean sscd, boolean esignType) {
        try {
            ASN1EncodableVector statements = new ASN1EncodableVector();
            if (compliance) {
                statements.add(new DERSequence(ETSIQCObjectIdentifiers.id_etsi_qcs_QcCompliance));
            }
            if (sscd) {
                statements.add(new DERSequence(ETSIQCObjectIdentifiers.id_etsi_qcs_QcSSCD));
            }
            if (esignType) {
                statements.add(new DERSequence(new ASN1Encodable[] {
                        ETSIQCObjectIdentifiers.id_etsi_qcs_QcType, new DERSequence(ETSIQCObjectIdentifiers.id_etsi_qct_esign)}));
            }
            return new Extension(Extension.qCStatements, false, new DERSequence(statements).getEncoded("DER"));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------------------------------------- fixtures

    private Path trust() {
        return dir.resolve("trust");
    }

    /** An adapter with NO certificate of its own (it only verifies) and the given anchors in the given folders. */
    private X509SignatureCapabilityAdapter verifier(Path folder, TestPki.Ca... anchors) throws IOException {
        Files.createDirectories(folder);
        for (int i = 0; i < anchors.length; i++) {
            TestPki.writePem(folder.resolve("anchor-" + folder.getFileName() + "-" + i + ".crt"), anchors[i].cert());
        }
        return verifierAt(CLOCK);
    }

    private X509SignatureCapabilityAdapter verifierAt(Clock clock) {
        X509Settings settings = new X509Settings(dir.resolve("none.pfx"), dir.resolve("none.pass"), null, trust(),
                RevocationSettings.defaults().withMode(RevocationSettings.Mode.OFF));
        return new X509SignatureCapabilityAdapter(settings, clock);
    }

    private static byte[] pdfBytes() {
        return "%PDF-1.4\n1 0 obj << /Type /Catalog >> endobj\n%%EOF\n".getBytes(StandardCharsets.US_ASCII);
    }

    private static Map<String, Object> document(byte[] bytes) {
        return Map.of("filename", "receita.pdf", "contentType", "application/pdf",
                "contentBase64", Base64.getEncoder().encodeToString(bytes));
    }

    private static Map<String, Object> pdf() {
        return document(pdfBytes());
    }

    /** A detached CAdES-BES CMS by plain Bouncy Castle: signing-certificate-v2, signing time, message digest. NOT Cades.sign. */
    private static byte[] p7s(TestPki.Leaf signer, byte[] content, boolean signingCertificateV2, boolean attached) throws Exception {
        return build(signer, signer.chain(), content, signingCertificateV2 ? Reference.V2 : Reference.NONE, true, attached);
    }

    private enum Reference { V2, V1, NONE }

    private static byte[] build(TestPki.Leaf signer, List<X509Certificate> carried, byte[] content, Reference reference,
                                boolean withSigningTime, boolean attached) throws Exception {
        return build(signer, carried, content, reference, withSigningTime, attached, "SHA256withRSA");
    }

    private static byte[] build(TestPki.Leaf signer, List<X509Certificate> carried, byte[] content, Reference reference,
                                boolean withSigningTime, boolean attached, String algorithm) throws Exception {
        ContentSigner contentSigner = new JcaContentSignerBuilder(algorithm).build(signer.keys().getPrivate());
        ASN1EncodableVector attributes = new ASN1EncodableVector();
        if (withSigningTime) {
            attributes.add(new Attribute(CMSAttributes.signingTime, new DERSet(new Time(Date.from(NOW)))));
        }
        if (reference == Reference.V2) {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(signer.cert().getEncoded());
            attributes.add(new Attribute(PKCSObjectIdentifiers.id_aa_signingCertificateV2, new DERSet(
                    new org.bouncycastle.asn1.ess.SigningCertificateV2(new org.bouncycastle.asn1.ess.ESSCertIDv2(
                            new AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256), hash)))));
        } else if (reference == Reference.V1) {
            byte[] hash = MessageDigest.getInstance("SHA-1").digest(signer.cert().getEncoded());
            attributes.add(new Attribute(PKCSObjectIdentifiers.id_aa_signingCertificate,
                    new DERSet(new SigningCertificate(new ESSCertID(hash)))));
        }
        JcaSignerInfoGeneratorBuilder builder = new JcaSignerInfoGeneratorBuilder(new JcaDigestCalculatorProviderBuilder().build());
        builder.setSignedAttributeGenerator(new DefaultSignedAttributeTableGenerator(new AttributeTable(attributes)));
        SignerInfoGenerator generator = builder.build(contentSigner, signer.cert());
        CMSSignedDataGenerator gen = new CMSSignedDataGenerator();
        gen.addSignerInfoGenerator(generator);
        gen.addCertificates(new JcaCertStore(carried));
        return gen.generate(new CMSProcessableByteArray(content), attached).getEncoded("DER");
    }

    private static SignedDocument record(byte[] cms) {
        return SignedDocument.external(Base64.getEncoder().encodeToString(cms));
    }

    private static SignatureVerdict verify(X509SignatureCapabilityAdapter adapter, Object document, SignedDocument signed) {
        return adapter.verify(document, signed, "t1");
    }

    // ---------------------------------------------------------------------------------------------- accepted

    @Test
    void aSignatureMadeOutsideIsValidAgainstTheRealBytesAndNamesTheSigner() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        SignatureVerdict verdict = verify(adapter, pdf(), record(p7s(maria, pdfBytes(), true, false)));
        assertEquals("OK", verdict.reason());
        assertTrue(verdict.valid());
        assertEquals(SignatureVerdict.LEVEL_ICP_BRASIL_CHAIN, verdict.level());
        assertTrue(verdict.certSubject().contains("MARIA DA SILVA:12345678909"), verdict.certSubject());
        assertEquals(Pkcs12Credential.keyIdOf(maria.cert()), verdict.keyId(), "the key id is the certificate's, not the caller's claim");
        assertEquals(NOW.toString(), verdict.signedAt(), "the signing time is the one the signer wrote in the CMS");
        assertEquals("t1", verdict.tenant());
    }

    @Test
    void theVerdictMapCarriesLevelAndSubjectOnlyWhenValid() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        Map<String, Object> good = verify(adapter, pdf(), record(p7s(maria, pdfBytes(), true, false))).toMap();
        assertEquals("ICP_BRASIL_CHAIN", good.get("level"));
        assertTrue(String.valueOf(good.get("certSubject")).contains("MARIA"));
        byte[] changed = "%PDF-1.4\nsomething else\n%%EOF\n".getBytes(StandardCharsets.US_ASCII);
        Map<String, Object> bad = verify(adapter, document(changed), record(p7s(maria, pdfBytes(), true, false))).toMap();
        assertEquals(false, bad.get("valid"));
        assertFalse(bad.containsKey("level"), "an invalid verdict names no level");
        assertFalse(bad.containsKey("certSubject"), "an invalid verdict names no signer");
    }

    @Test
    void theOlderSigningCertificateReferenceNamesTheCertificateToo() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        byte[] v1 = build(maria, maria.chain(), pdfBytes(), Reference.V1, true, false);
        assertEquals("OK", verify(adapter, pdf(), record(v1)).reason());
    }

    @Test
    void thePemArmorAndWrappedBase64OfADotP7sAreRead() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        byte[] cms = p7s(maria, pdfBytes(), true, false);
        String pem = "-----BEGIN PKCS7-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(cms)
                + "\n-----END PKCS7-----\n";
        assertEquals("OK", verify(adapter, pdf(), SignedDocument.external(pem)).reason());
        assertEquals("BAD_SIGNATURE", verify(adapter, pdf(), SignedDocument.external("not a signature at all")).reason());
    }

    @Test
    void theFlowFormIsAMapWithOnlyTheSignature() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        String signature = Base64.getEncoder().encodeToString(p7s(maria, pdfBytes(), true, false));
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("document", pdf());
        args.put("signature", Map.of("algorithm", "CMS-DETACHED", "signature", signature));
        CapabilityResult result = adapter.invoke(new CapabilityCall("signature", "SignatureCapability", "signature-x509", "verify",
                new ArrayList<>(List.of(args))), Map.of("tenantId", "t1"));
        assertTrue(result.ok(), () -> String.valueOf(result));
        @SuppressWarnings("unchecked")
        Map<String, Object> verdict = (Map<String, Object>) result.value();
        assertEquals("OK", verdict.get("reason"));
        assertEquals("ICP_BRASIL_CHAIN", verdict.get("level"));
        // the same shape for any other algorithm still needs every member
        Map<String, Object> incomplete = new LinkedHashMap<>();
        incomplete.put("document", pdf());
        incomplete.put("signature", Map.of("algorithm", "Ed25519", "signature", signature));
        CapabilityResult refused = adapter.invoke(new CapabilityCall("signature", "SignatureCapability", "signature-x509", "verify",
                new ArrayList<>(List.of(incomplete))), Map.of("tenantId", "t1"));
        assertFalse(refused.ok());
        assertThrows(SignatureException.class, () -> SignedDocument.fromMap(Map.of("algorithm", "CMS-DETACHED")));
    }

    // ---------------------------------------------------------------------------------------------- refused (each beside the accepted call)

    @Test
    void aChangedDocumentIsADigestMismatchNotACrash() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        byte[] cms = p7s(maria, pdfBytes(), true, false);
        assertEquals("OK", verify(adapter, pdf(), record(cms)).reason());
        byte[] changed = pdfBytes();
        changed[10] ^= 0x01;
        assertEquals("DIGEST_MISMATCH", verify(adapter, document(changed), record(cms)).reason());
    }

    @Test
    void aTamperedSignatureIsBad() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        byte[] cms = p7s(maria, pdfBytes(), true, false);
        assertEquals("OK", verify(adapter, pdf(), record(cms)).reason());
        byte[] tampered = cms.clone();
        tampered[tampered.length - 5] ^= 0x01; // inside the signature value
        assertEquals("BAD_SIGNATURE", verify(adapter, pdf(), record(tampered)).reason());
    }

    @Test
    void aClaimedDigestOrKindThatDisagreesWithTheDocumentIsRefused() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        byte[] cms = p7s(maria, pdfBytes(), true, false);
        String real = com.npdev.kernel.ports.SignatureDocuments.sha256Hex(pdfBytes());
        Map<String, Object> right = new LinkedHashMap<>(record(cms).toMap());
        right.put("digest", real);
        right.put("kind", "bytes");
        assertEquals("OK", verify(adapter, pdf(), SignedDocument.fromMap(right)).reason());
        Map<String, Object> wrongDigest = new LinkedHashMap<>(right);
        wrongDigest.put("digest", "00".repeat(32));
        assertEquals("DIGEST_MISMATCH", verify(adapter, pdf(), SignedDocument.fromMap(wrongDigest)).reason());
        Map<String, Object> wrongKind = new LinkedHashMap<>(right);
        wrongKind.put("kind", "text");
        assertEquals("DIGEST_MISMATCH", verify(adapter, pdf(), SignedDocument.fromMap(wrongKind)).reason());
    }

    @Test
    void aTenantTheCallerClaimsMustBeTheCallingTenantButNoClaimIsFine() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        byte[] cms = p7s(maria, pdfBytes(), true, false);
        Map<String, Object> mine = new LinkedHashMap<>(record(cms).toMap());
        mine.put("tenant", "t1");
        assertEquals("OK", verify(adapter, pdf(), SignedDocument.fromMap(mine)).reason());
        mine.put("tenant", "t2");
        assertEquals("TENANT_MISMATCH", verify(adapter, pdf(), SignedDocument.fromMap(mine)).reason());
    }

    @Test
    void aSignatureThatCarriesItsOwnContentIsRefused() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        assertEquals("OK", verify(adapter, pdf(), record(p7s(maria, pdfBytes(), true, false))).reason());
        assertEquals("BAD_SIGNATURE", verify(adapter, pdf(), record(p7s(maria, pdfBytes(), true, true))).reason(),
                "an attached .p7m is not a detached signature over the file");
    }

    @Test
    void aSignatureWithoutAnySignedReferenceToItsCertificateIsRefused() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        assertEquals("OK", verify(adapter, pdf(), record(p7s(maria, pdfBytes(), true, false))).reason());
        assertEquals("BAD_SIGNATURE", verify(adapter, pdf(), record(p7s(maria, pdfBytes(), false, false))).reason());
    }

    @Test
    void aSignedReferenceNamingAnotherCertificateIsRefused() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        // signed by Maria's key, but the signed reference (v2) names Joao's certificate
        ContentSigner contentSigner = new JcaContentSignerBuilder("SHA256withRSA").build(maria.keys().getPrivate());
        ASN1EncodableVector attributes = new ASN1EncodableVector();
        byte[] other = MessageDigest.getInstance("SHA-256").digest(mariaWithoutPolicy.cert().getEncoded());
        attributes.add(new Attribute(PKCSObjectIdentifiers.id_aa_signingCertificateV2, new DERSet(
                new org.bouncycastle.asn1.ess.SigningCertificateV2(new org.bouncycastle.asn1.ess.ESSCertIDv2(
                        new AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256), other)))));
        JcaSignerInfoGeneratorBuilder builder = new JcaSignerInfoGeneratorBuilder(new JcaDigestCalculatorProviderBuilder().build());
        builder.setSignedAttributeGenerator(new DefaultSignedAttributeTableGenerator(new AttributeTable(attributes)));
        CMSSignedDataGenerator gen = new CMSSignedDataGenerator();
        gen.addSignerInfoGenerator(builder.build(contentSigner, maria.cert()));
        gen.addCertificates(new JcaCertStore(maria.chain()));
        byte[] wrong = gen.generate(new CMSProcessableByteArray(pdfBytes()), false).getEncoded("DER");
        assertEquals("BAD_SIGNATURE", verify(adapter, pdf(), record(wrong)).reason());
    }

    @Test
    void aSignatureWhoseDigestIsSha1IsUnsupported() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        assertEquals("OK", verify(adapter, pdf(), record(build(maria, maria.chain(), pdfBytes(), Reference.V2, true, false,
                "SHA256withRSA"))).reason());
        assertEquals("ALGORITHM_UNSUPPORTED", verify(adapter, pdf(), record(build(maria, maria.chain(), pdfBytes(), Reference.V2,
                true, false, "SHA1withRSA"))).reason());
    }

    /** A signer-info generator with a CORRECT signed reference to its own certificate (so only the signer count can refuse). */
    private static SignerInfoGenerator generatorFor(TestPki.Leaf leaf) throws Exception {
        ContentSigner contentSigner = new JcaContentSignerBuilder("SHA256withRSA").build(leaf.keys().getPrivate());
        ASN1EncodableVector attributes = new ASN1EncodableVector();
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(leaf.cert().getEncoded());
        attributes.add(new Attribute(PKCSObjectIdentifiers.id_aa_signingCertificateV2, new DERSet(
                new org.bouncycastle.asn1.ess.SigningCertificateV2(new org.bouncycastle.asn1.ess.ESSCertIDv2(
                        new AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256), hash)))));
        JcaSignerInfoGeneratorBuilder builder = new JcaSignerInfoGeneratorBuilder(new JcaDigestCalculatorProviderBuilder().build());
        builder.setSignedAttributeGenerator(new DefaultSignedAttributeTableGenerator(new AttributeTable(attributes)));
        return builder.build(contentSigner, leaf.cert());
    }

    private static byte[] signedBy(byte[] content, TestPki.Leaf... leaves) throws Exception {
        CMSSignedDataGenerator gen = new CMSSignedDataGenerator();
        List<X509Certificate> carried = new ArrayList<>();
        for (TestPki.Leaf leaf : leaves) {
            gen.addSignerInfoGenerator(generatorFor(leaf));
            carried.addAll(leaf.chain());
        }
        gen.addCertificates(new JcaCertStore(carried));
        return gen.generate(new CMSProcessableByteArray(content), false).getEncoded("DER");
    }

    @Test
    void aSignatureWithTwoSignersIsRefusedBecauseOnlyOneIsJudged() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        assertEquals("OK", verify(adapter, pdf(), record(signedBy(pdfBytes(), maria))).reason(), "control: the same shape with one signer");
        assertEquals("BAD_SIGNATURE", verify(adapter, pdf(), record(signedBy(pdfBytes(), maria, mariaWithoutPolicy))).reason(),
                "two signers, each correct on its own");
    }

    @Test
    void aV1ReferenceNamingAnotherCertificateIsRefused() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        assertEquals("OK", verify(adapter, pdf(), record(build(maria, maria.chain(), pdfBytes(), Reference.V1, true, false))).reason());
        ContentSigner contentSigner = new JcaContentSignerBuilder("SHA256withRSA").build(maria.keys().getPrivate());
        byte[] other = MessageDigest.getInstance("SHA-1").digest(mariaWithoutPolicy.cert().getEncoded());
        ASN1EncodableVector attributes = new ASN1EncodableVector();
        attributes.add(new Attribute(PKCSObjectIdentifiers.id_aa_signingCertificate, new DERSet(new SigningCertificate(new ESSCertID(other)))));
        JcaSignerInfoGeneratorBuilder builder = new JcaSignerInfoGeneratorBuilder(new JcaDigestCalculatorProviderBuilder().build());
        builder.setSignedAttributeGenerator(new DefaultSignedAttributeTableGenerator(new AttributeTable(attributes)));
        CMSSignedDataGenerator gen = new CMSSignedDataGenerator();
        gen.addSignerInfoGenerator(builder.build(contentSigner, maria.cert()));
        gen.addCertificates(new JcaCertStore(maria.chain()));
        byte[] wrong = gen.generate(new CMSProcessableByteArray(pdfBytes()), false).getEncoded("DER");
        assertEquals("BAD_SIGNATURE", verify(adapter, pdf(), record(wrong)).reason());
    }

    @Test
    void aSignatureWhoseCertificateIsNotCarriedIsAnUnknownKey() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        byte[] withoutCertificates = build(maria, List.of(), pdfBytes(), Reference.V2, true, false);
        assertEquals("UNKNOWN_KEY", verify(adapter, pdf(), record(withoutCertificates)).reason());
    }

    // ---------------------------------------------------------------------------------------------- trust still applies

    @Test
    void aStrangersSignatureIsUntrustedAndNamesNobody() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        byte[] byMaria = p7s(maria, pdfBytes(), true, false);
        assertEquals("OK", verify(adapter, pdf(), record(byMaria)).reason());
        SignatureVerdict stranger = verify(adapter, pdf(), record(p7s(mallory, pdfBytes(), true, false)));
        assertEquals("CERT_UNTRUSTED", stranger.reason());
        assertEquals("", stranger.certSubject());
        assertEquals("", stranger.level());
    }

    @Test
    void anEmptyTrustDirectoryTrustsNobodyElse() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust());
        assertEquals("CERT_UNTRUSTED", verify(adapter, pdf(), record(p7s(maria, pdfBytes(), true, false))).reason());
    }

    @Test
    void anExpiredPersonCertificateIsExpiredWhenVerifiedLater() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        byte[] cms = p7s(maria, pdfBytes(), true, false);
        assertEquals("OK", verify(adapter, pdf(), record(cms)).reason());
        X509SignatureCapabilityAdapter later = verifierAt(Clock.fixed(YEAR_AHEAD.plus(2, ChronoUnit.DAYS), ZoneOffset.UTC));
        assertEquals("CERT_EXPIRED", verify(later, pdf(), record(cms)).reason());
    }

    @Test
    void aCertificateThatMaySignOnlyAsACaIsRefusedAsAPersonSignature() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        TestPki.Leaf ca = TestPki.asLeaf(icpIntermediate);
        assertEquals("KEY_USAGE_INVALID", verify(adapter, pdf(), record(p7s(ca, pdfBytes(), true, false))).reason());
    }

    // ---------------------------------------------------------------------------------------------- levels

    @Test
    void theFolderDecidesWhetherAChainMayBeCalledQualified() throws Exception {
        byte[] cms = p7s(maria, pdfBytes(), true, false);
        // the same certificate, the same chain, three different folders for the root: only the operator's word lifts it
        assertEquals("ICP_BRASIL_CHAIN", verify(verifier(trust().resolve("icp-brasil"), icpRoot), pdf(), record(cms)).level());
        Path other = Files.createDirectories(dir.resolve("other"));
        X509Settings inEu = new X509Settings(dir.resolve("none.pfx"), dir.resolve("none.pass"), null, other,
                RevocationSettings.defaults().withMode(RevocationSettings.Mode.OFF));
        Files.createDirectories(other.resolve("eu"));
        TestPki.writePem(other.resolve("eu").resolve("root.crt"), icpRoot.cert());
        SignatureVerdict eu = new X509SignatureCapabilityAdapter(inEu, CLOCK).verify(pdf(), record(cms), "t1");
        assertEquals("OK", eu.reason());
        assertEquals("ADVANCED", eu.level(), "an ICP policy under a root the operator filed as EU is not ICP-Brasil");
    }

    @Test
    void aRootDirectlyInTheTrustFolderIsOnlyAdvanced() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust(), icpRoot);
        SignatureVerdict verdict = verify(adapter, pdf(), record(p7s(maria, pdfBytes(), true, false)));
        assertEquals("OK", verdict.reason());
        assertEquals(SignatureVerdict.LEVEL_ADVANCED, verdict.level(), "the operator did not say this root is ICP-Brasil");
    }

    @Test
    void anIcpRootButACertificateWithoutAnIcpPolicyIsOnlyAdvanced() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        SignatureVerdict qualified = verify(adapter, pdf(), record(p7s(maria, pdfBytes(), true, false)));
        SignatureVerdict plain = verify(adapter, pdf(), record(p7s(mariaWithoutPolicy, pdfBytes(), true, false)));
        assertEquals("ICP_BRASIL_CHAIN", qualified.level());
        assertEquals("OK", plain.reason());
        assertEquals("ADVANCED", plain.level());
    }

    @Test
    void anIcpPolicyUnderAPrivateCaIsOnlyAdvanced() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust(), privateRoot);
        SignatureVerdict verdict = verify(adapter, pdf(), record(p7s(mallory, pdfBytes(), true, false)));
        assertEquals("OK", verdict.reason());
        assertEquals("ADVANCED", verdict.level(), "an OID in the certificate is a claim; the folder of the root is the operator's word");
    }

    @Test
    void anEuQualifiedCertificateUnderAnEuRootIsQualifiedEu() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("eu"), euRoot);
        SignatureVerdict verdict = verify(adapter, pdf(), record(p7s(hans, pdfBytes(), true, false)));
        assertEquals("OK", verdict.reason());
        assertEquals(SignatureVerdict.LEVEL_EU_QUALIFIED_CHAIN, verdict.level());
        assertTrue(verdict.certSubject().contains("HANS MUSTER"));
    }

    @Test
    void aQualifiedStatementUnderARootNotFiledAsEuIsOnlyAdvanced() throws Exception {
        byte[] cms = p7s(hans, pdfBytes(), true, false);
        assertEquals("EU_QUALIFIED_CHAIN", verify(verifier(trust().resolve("eu"), euRoot), pdf(), record(cms)).level(), "control: filed as EU");
        Path other = Files.createDirectories(dir.resolve("other-trust"));
        TestPki.writePem(Files.createDirectories(other).resolve("root.crt"), euRoot.cert());
        X509Settings general = new X509Settings(dir.resolve("none.pfx"), dir.resolve("none.pass"), null, other,
                RevocationSettings.defaults().withMode(RevocationSettings.Mode.OFF));
        SignatureVerdict verdict = new X509SignatureCapabilityAdapter(general, CLOCK).verify(pdf(), record(cms), "t1");
        assertEquals("OK", verdict.reason());
        assertEquals("ADVANCED", verdict.level(), "QcStatements are a claim of the certificate; the operator's folder is the word that counts");
    }

    @Test
    void anEuCertificateMissingAnyQualifiedStatementIsOnlyAdvanced() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("eu"), euRoot);
        for (boolean[] statements : new boolean[][] {{false, true, true}, {true, false, true}}) {
            TestPki.Leaf lacking = person(euRoot, "LACKING", List.of(qualifiedStatements(statements[0], statements[1], statements[2])));
            SignatureVerdict verdict = verify(adapter, pdf(), record(p7s(lacking, pdfBytes(), true, false)));
            assertEquals("OK", verdict.reason());
            assertEquals("ADVANCED", verdict.level(), "compliance=" + statements[0] + " sscd=" + statements[1]);
        }
        // a QcType that is not "esign" (an eseal or web certificate) is no personal signature either
        TestPki.Leaf eseal = person(euRoot, "SEAL", List.of(sealStatements()));
        assertEquals("ADVANCED", verify(adapter, pdf(), record(p7s(eseal, pdfBytes(), true, false))).level());
    }

    @Test
    void aQualifiedStatementsExtensionThatCannotBeReadNeverRaisesTheLevel() throws Exception {
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("eu"), euRoot);
        Extension garbage = new Extension(Extension.qCStatements, false, new org.bouncycastle.asn1.ASN1Integer(7).getEncoded("DER"));
        TestPki.Leaf unreadable = person(euRoot, "GARBLED", List.of(garbage));
        SignatureVerdict verdict = verify(adapter, pdf(), record(p7s(unreadable, pdfBytes(), true, false)));
        assertEquals("OK", verdict.reason(), "the signature itself is fine");
        assertEquals("ADVANCED", verdict.level(), "a doubt is never read as a qualified statement");
        assertEquals("EU_QUALIFIED_CHAIN", verify(adapter, pdf(), record(p7s(hans, pdfBytes(), true, false))).level(), "control");
    }

    private static Extension sealStatements() {
        try {
            ASN1EncodableVector statements = new ASN1EncodableVector();
            statements.add(new DERSequence(ETSIQCObjectIdentifiers.id_etsi_qcs_QcCompliance));
            statements.add(new DERSequence(ETSIQCObjectIdentifiers.id_etsi_qcs_QcSSCD));
            statements.add(new DERSequence(new ASN1Encodable[] {
                    ETSIQCObjectIdentifiers.id_etsi_qcs_QcType, new DERSequence(ETSIQCObjectIdentifiers.id_etsi_qct_eseal)}));
            return new Extension(Extension.qCStatements, false, new DERSequence(statements).getEncoded("DER"));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aCertificateInTwoJurisdictionFoldersIsAConfigurationError() throws Exception {
        verifier(trust().resolve("icp-brasil"), icpRoot);
        Files.createDirectories(trust().resolve("eu"));
        TestPki.writePem(trust().resolve("eu").resolve("same.crt"), icpRoot.cert());
        X509SignatureCapabilityAdapter adapter = verifierAt(CLOCK);
        SignatureException refusal = assertThrows(SignatureException.class,
                () -> verify(adapter, pdf(), record(p7s(maria, pdfBytes(), true, false))));
        assertEquals("SIGNATURE_KEY_UNAVAILABLE", refusal.code());
    }

    @Test
    void theLevelIsNamedUnderEveryRevocationPolicyThatLetsTheSignatureStandAndNeverWhenItDoesNot() throws Exception {
        // no certificate here has an OCSP or CRL address: nothing can be asked, so the answer is "unknown"
        Files.createDirectories(trust().resolve("icp-brasil"));
        TestPki.writePem(trust().resolve("icp-brasil").resolve("root.crt"), icpRoot.cert());
        byte[] cms = p7s(maria, pdfBytes(), true, false);
        X509Settings soft = new X509Settings(dir.resolve("none.pfx"), dir.resolve("none.pass"), null, trust(), RevocationSettings.defaults());
        SignatureVerdict warned = new X509SignatureCapabilityAdapter(soft, CLOCK).verify(pdf(), record(cms), "t1");
        assertEquals("OK", warned.reason());
        assertEquals("unknown", warned.revocation());
        assertEquals("ICP_BRASIL_CHAIN", warned.level());
        assertTrue(warned.certSubject().contains("MARIA"));
        X509Settings hard = soft.withRevocation(RevocationSettings.defaults().withMode(RevocationSettings.Mode.HARD));
        SignatureVerdict refused = new X509SignatureCapabilityAdapter(hard, CLOCK).verify(pdf(), record(cms), "t1");
        assertEquals("REVOCATION_UNKNOWN", refused.reason());
        assertEquals("", refused.level(), "a refused signature is not given a level");
        assertEquals("", refused.certSubject());
    }

    @Test
    void anAnchorThatSignedItselfIsNotApplicableToRevocationButStillHasALevel() throws Exception {
        TestPki.Leaf self = TestPki.selfSigned("Org Seal", YEAR_AGO, YEAR_AHEAD);
        TestPki.writePfx(dir.resolve("certificate.pfx"), "pw", self);
        Files.writeString(dir.resolve("certificate.pass"), "pw\n");
        X509Settings settings = new X509Settings(dir.resolve("certificate.pfx"), dir.resolve("certificate.pass"), null, trust(),
                RevocationSettings.defaults()).withPdf(PdfFormat.DETACHED);
        X509SignatureCapabilityAdapter adapter = new X509SignatureCapabilityAdapter(settings, CLOCK);
        SignatureVerdict verdict = adapter.verify(pdf(), adapter.sign(new com.npdev.kernel.ports.SignatureRequest(pdf(), "o", "o", "t1")), "t1");
        assertEquals("OK", verdict.reason());
        assertEquals("not-applicable", verdict.revocation());
        assertEquals("ADVANCED", verdict.level());
    }

    @Test
    void theAppsOwnSignatureReportsALevelAndSubjectToo() throws Exception {
        TestPki.writePfx(dir.resolve("certificate.pfx"), "pw", maria);
        Files.writeString(dir.resolve("certificate.pass"), "pw\n");
        Files.createDirectories(trust().resolve("icp-brasil"));
        TestPki.writePem(trust().resolve("icp-brasil").resolve("root.crt"), icpRoot.cert());
        X509Settings settings = new X509Settings(dir.resolve("certificate.pfx"), dir.resolve("certificate.pass"), null, trust(),
                RevocationSettings.defaults().withMode(RevocationSettings.Mode.OFF)).withPdf(PdfFormat.DETACHED);
        X509SignatureCapabilityAdapter adapter = new X509SignatureCapabilityAdapter(settings, CLOCK);
        SignedDocument signed = adapter.sign(new com.npdev.kernel.ports.SignatureRequest(pdf(), "maria", "maria", "t1"));
        SignatureVerdict verdict = adapter.verify(pdf(), signed, "t1");
        assertEquals("OK", verdict.reason());
        assertEquals("ICP_BRASIL_CHAIN", verdict.level(), "the app's own certificate chains to the ICP folder's root");
        assertTrue(verdict.certSubject().contains("MARIA"));
        assertNotEquals("", verdict.certSubject());
    }

    @Test
    void anAppWithNoTrustFolderTrustingItsOwnCertificateIsAdvanced() throws Exception {
        TestPki.Leaf self = TestPki.selfSigned("Org Seal", YEAR_AGO, YEAR_AHEAD);
        TestPki.writePfx(dir.resolve("certificate.pfx"), "pw", self);
        Files.writeString(dir.resolve("certificate.pass"), "pw\n");
        X509Settings settings = new X509Settings(dir.resolve("certificate.pfx"), dir.resolve("certificate.pass"), null, trust(),
                RevocationSettings.defaults().withMode(RevocationSettings.Mode.OFF)).withPdf(PdfFormat.DETACHED);
        X509SignatureCapabilityAdapter adapter = new X509SignatureCapabilityAdapter(settings, CLOCK);
        SignedDocument signed = adapter.sign(new com.npdev.kernel.ports.SignatureRequest(pdf(), "org", "org", "t1"));
        SignatureVerdict verdict = adapter.verify(pdf(), signed, "t1");
        assertEquals("OK", verdict.reason());
        assertEquals("ADVANCED", verdict.level());
    }

    // ---------------------------------------------------------------------------------------------- the independent verifier's signature

    @Test
    void aSignatureMadeByOpensslIsAcceptedAndTheSameFileChangedIsNot() throws Exception {
        assumeTrue(opensslAvailable(), "openssl is not on the PATH");
        Path work = Files.createDirectories(dir.resolve("openssl"));
        Files.write(work.resolve("doc.bin"), pdfBytes());
        writeKeyAndChain(work, maria);
        assertEquals(0, openssl(work, "cms", "-sign", "-binary", "-in", "doc.bin", "-signer", "signer.pem", "-inkey", "signer.key",
                "-certfile", "chain.pem", "-md", "sha256", "-cades", "-outform", "DER", "-out", "doc.p7s"), "openssl must sign");
        byte[] cms = Files.readAllBytes(work.resolve("doc.p7s"));
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        SignatureVerdict verdict = verify(adapter, pdf(), record(cms));
        assertEquals("OK", verdict.reason(), "a signature this code did not make must verify");
        assertEquals("ICP_BRASIL_CHAIN", verdict.level());
        byte[] changed = pdfBytes();
        changed[12] ^= 0x01;
        assertEquals("DIGEST_MISMATCH", verify(adapter, document(changed), record(cms)).reason());
    }

    @Test
    void aSignatureMadeByOpensslWithoutAnyReferenceToItsCertificateIsRefused() throws Exception {
        assumeTrue(opensslAvailable(), "openssl is not on the PATH");
        Path work = Files.createDirectories(dir.resolve("openssl-plain"));
        Files.write(work.resolve("doc.bin"), pdfBytes());
        writeKeyAndChain(work, maria);
        assertEquals(0, openssl(work, "cms", "-sign", "-binary", "-in", "doc.bin", "-signer", "signer.pem", "-inkey", "signer.key",
                "-certfile", "chain.pem", "-md", "sha256", "-outform", "DER", "-out", "plain.p7s"));
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        assertEquals("BAD_SIGNATURE", verify(adapter, pdf(), record(Files.readAllBytes(work.resolve("plain.p7s")))).reason(),
                "plain openssl adds no signing-certificate attribute: refused, not guessed");
    }

    @Test
    void aSignatureMadeByOpensslWithNoSignedAttributesAtAllIsRefused() throws Exception {
        assumeTrue(opensslAvailable(), "openssl is not on the PATH");
        Path work = Files.createDirectories(dir.resolve("openssl-noattr"));
        Files.write(work.resolve("doc.bin"), pdfBytes());
        writeKeyAndChain(work, maria);
        assertEquals(0, openssl(work, "cms", "-sign", "-binary", "-in", "doc.bin", "-signer", "signer.pem", "-inkey", "signer.key",
                "-certfile", "chain.pem", "-md", "sha256", "-noattr", "-outform", "DER", "-out", "bare.p7s"));
        assertEquals(0, openssl(work, "cms", "-sign", "-binary", "-in", "doc.bin", "-signer", "signer.pem", "-inkey", "signer.key",
                "-certfile", "chain.pem", "-md", "sha256", "-cades", "-outform", "DER", "-out", "with.p7s"), "control: with attributes");
        X509SignatureCapabilityAdapter adapter = verifier(trust().resolve("icp-brasil"), icpRoot);
        assertEquals("OK", verify(adapter, pdf(), record(Files.readAllBytes(work.resolve("with.p7s")))).reason());
        assertEquals("BAD_SIGNATURE", verify(adapter, pdf(), record(Files.readAllBytes(work.resolve("bare.p7s")))).reason());
    }

    private static void writeKeyAndChain(Path work, TestPki.Leaf leaf) throws Exception {
        TestPki.writePem(work.resolve("signer.pem"), leaf.cert());
        StringBuilder chain = new StringBuilder();
        for (X509Certificate certificate : leaf.chain().subList(1, leaf.chain().size())) {
            chain.append("-----BEGIN CERTIFICATE-----\n")
                    .append(Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(certificate.getEncoded()))
                    .append("\n-----END CERTIFICATE-----\n");
        }
        Files.writeString(work.resolve("chain.pem"), chain.toString(), StandardCharsets.US_ASCII);
        Files.writeString(work.resolve("signer.key"),
                "-----BEGIN PRIVATE KEY-----\n"
                        + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(leaf.keys().getPrivate().getEncoded())
                        + "\n-----END PRIVATE KEY-----\n", StandardCharsets.US_ASCII);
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

    private int openssl(Path work, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add("openssl");
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(work.toFile()).redirectErrorStream(true).start();
        byte[] output = process.getInputStream().readAllBytes();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "openssl hung");
        System.out.println("openssl " + String.join(" ", args) + " -> " + process.exitValue() + " " + new String(output, StandardCharsets.UTF_8).trim());
        return process.exitValue();
    }
}
