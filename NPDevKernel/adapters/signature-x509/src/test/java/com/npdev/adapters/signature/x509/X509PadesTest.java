package com.npdev.adapters.signature.x509;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ports.SignatureException;
import com.npdev.kernel.ports.SignatureRequest;
import com.npdev.kernel.ports.SignatureVerdict;
import com.npdev.kernel.ports.SignedDocument;

import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSString;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.ExternalSigningSupport;
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.PDSignature;
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.SignatureOptions;
import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.DERSet;
import org.bouncycastle.asn1.cms.Attribute;
import org.bouncycastle.asn1.cms.AttributeTable;
import org.bouncycastle.asn1.cms.CMSAttributes;
import org.bouncycastle.asn1.cms.Time;
import org.bouncycastle.asn1.ess.ESSCertIDv2;
import org.bouncycastle.asn1.ess.SigningCertificateV2;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.CertificatePolicies;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.PolicyInformation;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.cert.jcajce.JcaCertStore;
import org.bouncycastle.cms.CMSProcessableByteArray;
import org.bouncycastle.cms.CMSSignedData;
import org.bouncycastle.cms.CMSSignedDataGenerator;
import org.bouncycastle.cms.DefaultSignedAttributeTableGenerator;
import org.bouncycastle.cms.SignerInformation;
import org.bouncycastle.cms.jcajce.JcaSignerInfoGeneratorBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * REG-384 slice 5: PAdES -- the signature written INTO a PDF. The PDF is read back with PDFBox itself, the signature of a PDF
 * "somebody else" signed is built with PDFBox and plain Bouncy Castle (no {@link Cades}), and {@code openssl} checks the CMS that
 * sits in the file. Every "this is refused" sits beside the same call accepted, so a refusal cannot hide behind the wrong cause.
 */
class X509PadesTest {

    private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Clock TWO_MONTHS_LATER = Clock.fixed(NOW.plus(60, ChronoUnit.DAYS), ZoneOffset.UTC);
    private static final Instant DECADE_AGO = NOW.minus(3650, ChronoUnit.DAYS);
    private static final Instant DECADE_AHEAD = NOW.plus(3650, ChronoUnit.DAYS);
    private static final Instant YEAR_AGO = NOW.minus(365, ChronoUnit.DAYS);
    private static final Instant YEAR_AHEAD = NOW.plus(365, ChronoUnit.DAYS);
    private static final Instant SHORT_LIVED_ENDS = NOW.plus(30, ChronoUnit.DAYS);
    private static final String PASSWORD = "s3cret pass";
    private static final String ICP_POLICY = "2.16.76.1.2.3.1";

    private static TestPki.Ca root;
    private static TestPki.Ca intermediate;
    private static TestPki.Ca tsaRoot;
    private static TestPki.Ca icpRoot;
    private static TestPki.Leaf alice;
    private static TestPki.Leaf shortLived;
    private static TestPki.Leaf bob;
    private static TestPki.Leaf maria;
    private static FakeTsaServer tsa;

    @TempDir
    Path dir;
    private int homes;

    @BeforeAll
    static void pki() throws IOException {
        root = TestPki.root("Pades Test Root", DECADE_AGO, DECADE_AHEAD);
        intermediate = TestPki.intermediate(root, "Pades Test Intermediate", DECADE_AGO, DECADE_AHEAD);
        tsaRoot = TestPki.root("Pades Test TSA Root", DECADE_AGO, DECADE_AHEAD);
        icpRoot = TestPki.root("Pades Test AC Raiz ICP", DECADE_AGO, DECADE_AHEAD);
        alice = TestPki.signer(intermediate, "Alice Signer", YEAR_AGO, YEAR_AHEAD);
        shortLived = TestPki.signer(intermediate, "Short Lived Signer", YEAR_AGO, SHORT_LIVED_ENDS);
        bob = TestPki.signer(intermediate, "Bob Signer", YEAR_AGO, YEAR_AHEAD);
        maria = TestPki.leaf(icpRoot, "MARIA DA SILVA:12345678909", TestPki.rsa(2048), YEAR_AGO, YEAR_AHEAD,
                new KeyUsage(KeyUsage.digitalSignature | KeyUsage.nonRepudiation),
                new KeyPurposeId[] {KeyPurposeId.id_kp_emailProtection}, List.of(policyExtension(ICP_POLICY)));
        TestPki.Leaf unit = TestPki.timeStampingUnit(tsaRoot, "Pades Test TSA Unit", YEAR_AGO, YEAR_AHEAD);
        tsa = new FakeTsaServer(NOW.minusSeconds(60), unit);
    }

    @AfterAll
    static void stop() {
        tsa.close();
    }

    @BeforeEach
    void healthy() {
        tsa.reset(NOW.minusSeconds(60), tsa.unit);
    }

    private static Extension policyExtension(String oid) {
        try {
            return new Extension(Extension.certificatePolicies, false, new CertificatePolicies(
                    new PolicyInformation(new ASN1ObjectIdentifier(oid))).toASN1Primitive().getEncoded("DER"));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------------------------------------- fixtures

    /** A real one-page PDF (written by PDFBox), the document the model would get from documentRender. */
    private static byte[] pdfBytes() {
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(PDType1Font.HELVETICA, 12);
                content.newLineAtOffset(72, 700);
                content.showText("Receita no. 42");
                content.endText();
            }
            document.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Object> document(byte[] bytes) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("filename", "receita.pdf");
        map.put("contentType", "application/pdf");
        map.put("contentBase64", Base64.getEncoder().encodeToString(bytes));
        return map;
    }

    private static Map<String, Object> artifactOf(byte[] bytes) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("contentBase64", Base64.getEncoder().encodeToString(bytes));
        map.put("contentType", "application/pdf");
        return map;
    }

    private static byte[] signedPdf(SignedDocument signed) {
        assertNotNull(signed.artifact(), "a PDF's record carries the signed PDF");
        return Base64.getDecoder().decode((String) signed.artifact().get("contentBase64"));
    }

    private X509SignatureCapabilityAdapter adapter(TestPki.Leaf leaf) throws IOException {
        return adapter(leaf, CLOCK, false, true, PdfFormat.PADES);
    }

    private X509SignatureCapabilityAdapter adapter(TestPki.Leaf leaf, Clock clock, boolean stamped, boolean trustTsa, PdfFormat format)
            throws IOException {
        Path home = Files.createDirectories(dir.resolve("home" + homes++));
        TestPki.writePfx(home.resolve("certificate.pfx"), PASSWORD, leaf);
        Files.writeString(home.resolve("certificate.pass"), PASSWORD);
        Path trust = Files.createDirectories(home.resolve("trust"));
        TestPki.writePem(trust.resolve("anchor.crt"), root.cert());
        if (trustTsa) {
            TestPki.writePem(Files.createDirectories(trust.resolve("tsa")).resolve("tsa-root.crt"), tsaRoot.cert());
        }
        X509Settings settings = new X509Settings(home.resolve("certificate.pfx"), home.resolve("certificate.pass"), null, trust,
                RevocationSettings.defaults().withMode(RevocationSettings.Mode.OFF)).withPdf(format);
        if (stamped) {
            settings = settings.withTimestamp(TimestampSettings.of(tsa.url(), Duration.ofMillis(1500)));
        }
        return new X509SignatureCapabilityAdapter(settings, clock);
    }

    /** An adapter with NO certificate of its own (it only verifies), trusting the given roots in the given folder of {@code trust/}. */
    private X509SignatureCapabilityAdapter verifier(String folder, TestPki.Ca... anchors) throws IOException {
        Path home = Files.createDirectories(dir.resolve("home" + homes++));
        Path trust = Files.createDirectories(home.resolve("trust").resolve(folder));
        for (int i = 0; i < anchors.length; i++) {
            TestPki.writePem(trust.resolve("anchor-" + i + ".crt"), anchors[i].cert());
        }
        return new X509SignatureCapabilityAdapter(new X509Settings(home.resolve("none.pfx"), home.resolve("none.pass"), null,
                home.resolve("trust"), RevocationSettings.defaults().withMode(RevocationSettings.Mode.OFF)), CLOCK);
    }

    private static SignedDocument sign(X509SignatureCapabilityAdapter adapter, Object document) {
        return adapter.sign(new SignatureRequest(document, "alice", "alice", "t1"));
    }

    private static SignatureVerdict verify(X509SignatureCapabilityAdapter adapter, byte[] pdf, SignedDocument signed) {
        return adapter.verify(artifactOf(pdf), signed, "t1");
    }

    private static SignedDocument with(SignedDocument signed, String member, String value) {
        Map<String, Object> map = new LinkedHashMap<>(signed.toMap());
        map.put(member, value);
        return SignedDocument.fromMap(map);
    }

    /** What PDFBox itself reads out of a signed PDF: the signature dictionary and the bytes it covers. */
    private record Parts(int[] byteRange, byte[] contents, String subFilter, String name, Instant signDate, byte[] signedContent) {
        byte[] cms() {
            return derPrefix(contents);
        }
    }

    private static Parts parts(byte[] pdf) throws IOException {
        try (PDDocument document = PDDocument.load(pdf)) {
            List<PDSignature> found = document.getSignatureDictionaries();
            assertEquals(1, found.size(), "exactly one signature");
            PDSignature signature = found.get(0);
            return new Parts(signature.getByteRange(), signature.getContents(), signature.getSubFilter(), signature.getName(),
                    signature.getSignDate().toInstant(), signature.getSignedContent(pdf));
        }
    }

    /** The DER object at the start of a zero-padded buffer, read the plain way (tag, length, content). */
    private static byte[] derPrefix(byte[] padded) {
        int length = padded[1] & 0xff;
        int header = 2;
        if (length >= 0x80) {
            int count = length & 0x7f;
            length = 0;
            for (int i = 0; i < count; i++) {
                length = length << 8 | padded[2 + i] & 0xff;
            }
            header = 2 + count;
        }
        return Arrays.copyOf(padded, header + length);
    }

    private static byte[] octetString(int length) {
        byte[] out = new byte[4 + length];
        out[0] = 0x04;
        out[1] = (byte) 0x82;
        out[2] = (byte) (length >> 8);
        out[3] = (byte) length;
        return out;
    }

    // ---------------------------------------------------------------------------------------------- signing a PDF

    @Test
    void aPdfIsSignedIntoItselfAndTheRecordCarriesTheSignedPdf() throws Exception {
        byte[] original = pdfBytes();
        SignedDocument signed = sign(adapter(alice), document(original));
        assertEquals("PAdES-B-B/RSA-SHA256", signed.algorithm());
        assertEquals("bytes", signed.kind());
        assertEquals("application/pdf", signed.artifact().get("contentType"));
        byte[] pdf = signedPdf(signed);
        assertTrue(pdf.length > original.length);
        assertArrayEquals(original, Arrays.copyOf(pdf, original.length), "an incremental update: every original byte stays where it was");
        assertTrue(signed.toMap().containsKey("artifact"), "the artifact travels with the record's map");
        assertFalse(SignedDocument.fromMap(signed.toMap()).toMap().containsKey("artifact"), "fromMap ignores it: the PDF is the document");
        // the digest is the SHA-256 of the bytes the signature covers (what the envelope binds), not of the original file
        assertEquals(sha256Hex(parts(pdf).signedContent()), signed.digest());
        assertNotEquals(sha256Hex(original), signed.digest());
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Test
    void theSignedPdfIsAPadesFileThatPdfboxReadsBack() throws Exception {
        SignedDocument signed = sign(adapter(alice), document(pdfBytes()));
        byte[] pdf = signedPdf(signed);
        Parts parts = parts(pdf);
        assertEquals("ETSI.CAdES.detached", parts.subFilter());
        assertEquals("Alice Signer", parts.name(), "the viewer's signer name is the certificate's common name");
        assertEquals(NOW, parts.signDate(), "/M is the app clock's time");
        int[] range = parts.byteRange();
        assertEquals(4, range.length);
        assertEquals(0, range[0]);
        assertEquals(pdf.length, range[2] + range[3], "the signed ranges reach the end of the file");
        assertEquals(pdf[range[1]], (byte) '<');
        assertEquals(pdf[range[2] - 1], (byte) '>');
        assertEquals(range[1] + range[3], parts.signedContent().length);
        // the CMS in the file is the one in the record, and it is PAdES-shaped: signing-certificate-v2, NO CMS signing time
        assertArrayEquals(Base64.getDecoder().decode(signed.signature()), parts.cms());
        SignerInformation info = new CMSSignedData(new CMSProcessableByteArray(parts.signedContent()), parts.cms())
                .getSignerInfos().getSigners().iterator().next();
        assertNotNull(info.getSignedAttributes().get(PKCSObjectIdentifiers.id_aa_signingCertificateV2));
        assertNull(info.getSignedAttributes().get(CMSAttributes.signingTime), "PAdES carries the time in /M, not in the CMS");
        assertNotNull(info.getSignedAttributes().get(Cades.ENVELOPE_OID), "the NPDev envelope is covered, as in the detached form");
    }

    @Test
    void theSignedPdfVerifiesAndTheVerdictNamesTheSigner() throws Exception {
        X509SignatureCapabilityAdapter adapter = adapter(alice);
        SignedDocument signed = sign(adapter, document(pdfBytes()));
        SignatureVerdict verdict = verify(adapter, signedPdf(signed), signed);
        assertEquals("OK", verdict.reason());
        assertTrue(verdict.valid());
        assertEquals("ADVANCED", verdict.level());
        assertTrue(verdict.certSubject().contains("Alice Signer"), verdict.certSubject());
        assertEquals("alice", verdict.signer());
        assertEquals(NOW.toString(), verdict.signedAt());
        assertEquals("t1", verdict.tenant());
    }

    @Test
    void theFlowShapeSignsTheDocumentRenderOutputAndVerifiesItsArtifact() throws Exception {
        X509SignatureCapabilityAdapter adapter = adapter(alice);
        List<Object> signArgs = new ArrayList<>(List.of(document(pdfBytes()), "Clinica Alfa"));
        CapabilityResult result = adapter.invoke(new CapabilityCall("signature", "SignatureCapability", "signature-x509", "sign",
                signArgs), Map.of("actorId", "dr.souza", "tenantId", "t1"));
        assertTrue(result.ok(), () -> String.valueOf(result));
        @SuppressWarnings("unchecked")
        Map<String, Object> record = (Map<String, Object>) result.value();
        assertEquals("PAdES-B-B/RSA-SHA256", record.get("algorithm"));
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("document", record.get("artifact"));
        args.put("signature", record);
        CapabilityResult verified = adapter.invoke(new CapabilityCall("signature", "SignatureCapability", "signature-x509", "verify",
                new ArrayList<>(List.of(args))), Map.of("tenantId", "t1"));
        assertTrue(verified.ok(), () -> String.valueOf(verified));
        @SuppressWarnings("unchecked")
        Map<String, Object> verdict = (Map<String, Object>) verified.value();
        assertEquals("OK", verdict.get("reason"));
        assertEquals("Clinica Alfa", verdict.get("signer"));
    }

    @Test
    void openSslAcceptsTheCmsThatSitsInThePdfAndRefusesAChangedFile() throws Exception {
        assumeTrue(opensslAvailable(), "openssl is not on the PATH");
        byte[] pdf = signedPdf(sign(adapter(alice), document(pdfBytes())));
        Parts parts = parts(pdf);
        Path work = Files.createDirectories(dir.resolve("openssl"));
        Files.write(work.resolve("signed.bin"), parts.signedContent());
        Files.write(work.resolve("sig.der"), parts.cms());
        assertEquals(0, openssl(work, "cms", "-verify", "-binary", "-inform", "DER", "-in", "sig.der", "-content", "signed.bin",
                "-noverify", "-out", "out.bin"), "openssl must accept the CMS inside the PDF");
        byte[] changed = parts.signedContent().clone();
        changed[changed.length - 20] ^= 0x01;
        Files.write(work.resolve("changed.bin"), changed);
        assertNotEquals(0, openssl(work, "cms", "-verify", "-binary", "-inform", "DER", "-in", "sig.der", "-content", "changed.bin",
                "-noverify", "-out", "out2.bin"), "openssl must refuse a changed file");
    }

    // ---------------------------------------------------------------------------------------------- what is refused when verifying our own record

    @Test
    void aChangedByteInsideTheSignedPdfIsADigestMismatch() throws Exception {
        X509SignatureCapabilityAdapter adapter = adapter(alice);
        SignedDocument signed = sign(adapter, document(pdfBytes()));
        byte[] pdf = signedPdf(signed);
        assertEquals("OK", verify(adapter, pdf, signed).reason(), "control: the file as signed");
        byte[] changed = pdf.clone();
        int inBinaryComment = indexOf(changed, (byte) '\n') + 2;
        changed[inBinaryComment] ^= 0x01;
        assertEquals("DIGEST_MISMATCH", verify(adapter, changed, signed).reason());
    }

    @Test
    void anUpdateAppendedAfterTheSignatureIsADigestMismatchEvenWhenTheSignedPartIsIntact() throws Exception {
        X509SignatureCapabilityAdapter adapter = adapter(alice);
        SignedDocument signed = sign(adapter, document(pdfBytes()));
        byte[] pdf = signedPdf(signed);
        assertEquals("OK", verify(adapter, pdf, signed).reason(), "control");
        byte[] updated;
        try (PDDocument document = PDDocument.load(pdf); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            document.getDocumentInformation().setTitle("changed after signing");
            document.getDocumentInformation().getCOSObject().setNeedToBeUpdated(true);
            document.saveIncremental(out);
            updated = out.toByteArray();
        }
        assertTrue(updated.length > pdf.length, "PDFBox appended an incremental update");
        assertArrayEquals(pdf, Arrays.copyOf(updated, pdf.length), "the signed part is untouched");
        assertEquals("DIGEST_MISMATCH", verify(adapter, updated, signed).reason(), "what a viewer now shows was never signed");
        byte[] plainAppend = Arrays.copyOf(pdf, pdf.length + 8);
        System.arraycopy("\n%%EOF\n\n".getBytes(StandardCharsets.US_ASCII), 0, plainAppend, pdf.length, 8);
        assertEquals("DIGEST_MISMATCH", verify(adapter, plainAppend, signed).reason());
    }

    @Test
    void theOriginalUnsignedPdfIsNotTheSignedOne() throws Exception {
        X509SignatureCapabilityAdapter adapter = adapter(alice);
        byte[] original = pdfBytes();
        SignedDocument signed = sign(adapter, document(original));
        assertEquals("OK", verify(adapter, signedPdf(signed), signed).reason(), "control");
        assertEquals("DIGEST_MISMATCH", verify(adapter, original, signed).reason());
        assertEquals("DIGEST_MISMATCH", adapter.verify("some text", signed, "t1").reason(), "a text is not a PDF either");
    }

    @Test
    void aRecordThatNamesAnotherSignaturesCmsOrAlteredFieldsIsRefused() throws Exception {
        X509SignatureCapabilityAdapter adapter = adapter(alice);
        SignedDocument signed = sign(adapter, document(pdfBytes()));
        byte[] pdf = signedPdf(signed);
        SignedDocument bobs = sign(adapter(bob), document(pdfBytes()));
        assertEquals("OK", verify(adapter, pdf, signed).reason(), "control");
        assertEquals("BAD_SIGNATURE", verify(adapter, pdf, with(signed, "signature", bobs.signature())).reason(),
                "the PDF holds one signature and the record names another");
        assertEquals("BAD_SIGNATURE", verify(adapter, pdf, with(signed, "signer", "mallory")).reason(), "the envelope covers the label");
        assertEquals("BAD_SIGNATURE", verify(adapter, pdf, with(signed, "signedAt", "2026-01-01T00:00:00Z")).reason());
        assertEquals("TENANT_MISMATCH", adapter.verify(artifactOf(pdf), signed, "t2").reason());
        assertEquals("DIGEST_MISMATCH", verify(adapter, pdf, with(signed, "digest", "0".repeat(64))).reason());
        assertEquals("DIGEST_MISMATCH", verify(adapter, pdf, with(signed, "kind", "text")).reason(), "a PDF is signed as bytes");
        // a CMS that VERIFIES over the same bytes but is not the one in the file (a token added to the record's copy)
        String other = withUnsignedAttribute(signed.signature());
        assertNotEquals(signed.signature(), other);
        assertTrue(verifiesAlone(other, parts(pdf).signedContent(), alice), "control: the altered copy is a valid signature by itself");
        assertEquals("BAD_SIGNATURE", verify(adapter, pdf, with(signed, "signature", other)).reason());
    }

    private static String withUnsignedAttribute(String cmsBase64) throws Exception {
        CMSSignedData data = new CMSSignedData(Base64.getDecoder().decode(cmsBase64));
        SignerInformation info = data.getSignerInfos().getSigners().iterator().next();
        ASN1EncodableVector extra = new ASN1EncodableVector();
        extra.add(new Attribute(new ASN1ObjectIdentifier("2.25.1"), new DERSet(new org.bouncycastle.asn1.DEROctetString(new byte[] {1}))));
        SignerInformation changed = SignerInformation.replaceUnsignedAttributes(info, new AttributeTable(extra));
        byte[] encoded = CMSSignedData.replaceSigners(data, new org.bouncycastle.cms.SignerInformationStore(changed)).getEncoded("DER");
        return Base64.getEncoder().encodeToString(encoded);
    }

    private static boolean verifiesAlone(String cmsBase64, byte[] content, TestPki.Leaf signer) throws Exception {
        CMSSignedData data = new CMSSignedData(new CMSProcessableByteArray(content), Base64.getDecoder().decode(cmsBase64));
        return data.getSignerInfos().getSigners().iterator().next()
                .verify(new org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder().build(signer.cert()));
    }

    @Test
    void aSignatureThatDoesNotReachTheEndOfTheFileOrPointsAtTheWrongBytesIsRefused() throws Exception {
        X509SignatureCapabilityAdapter adapter = adapter(alice);
        SignedDocument signed = sign(adapter, document(pdfBytes()));
        byte[] pdf = signedPdf(signed);
        int[] range = parts(pdf).byteRange();
        assertEquals("OK", verify(adapter, withByteRange(pdf, range[0], range[1], range[2], range[3]), signed).reason(),
                "control: the same numbers written back");
        assertEquals("DIGEST_MISMATCH", verify(adapter, withByteRange(pdf, 0, range[1], range[2], range[3] - 1), signed).reason(),
                "the last byte is not covered");
        assertEquals("DIGEST_MISMATCH", verify(adapter, withByteRange(pdf, 0, range[1] - 1, range[2], range[3] + 1), signed).reason(),
                "the left-out bytes would not be the signature string");
        assertEquals("DIGEST_MISMATCH", verify(adapter, withByteRange(pdf, 1, range[1], range[2], range[3]), signed).reason(),
                "a range that does not start at the first byte");
    }

    @Test
    void dataAfterTheCmsInsideTheSignatureStringIsRefused() throws Exception {
        X509SignatureCapabilityAdapter adapter = adapter(alice);
        SignedDocument signed = sign(adapter, document(pdfBytes()));
        byte[] pdf = signedPdf(signed);
        assertEquals("OK", verify(adapter, pdf, signed).reason(), "control");
        int[] range = parts(pdf).byteRange();
        byte[] smuggled = pdf.clone();
        smuggled[range[2] - 2] = '1';   // the last hex digit of the zero padding: 00 -> 01, outside every signed byte
        assertEquals("DIGEST_MISMATCH", verify(adapter, smuggled, signed).reason(),
                "bytes the signature does not cover must be padding and nothing else");
        byte[] notHex = pdf.clone();
        notHex[range[2] - 3] = 'Z';
        notHex[range[2] - 2] = 'Z';
        assertEquals("DIGEST_MISMATCH", verify(adapter, notHex, signed).reason(), "the left-out bytes must be hexadecimal digits");
        byte[] spaced = pdf.clone();
        spaced[range[2] - 3] = ' ';
        spaced[range[2] - 2] = ' ';
        assertEquals("OK", verify(adapter, spaced, signed).reason(), "control: a padding byte written as white space is ignored");
        byte[] odd = pdf.clone();
        odd[range[2] - 3] = ' ';
        assertEquals("DIGEST_MISMATCH", verify(adapter, odd, signed).reason(), "an odd number of digits is not a byte string");
    }

    @Test
    void anotherPdfCarryingTheSameRecordIsNotTheSignedDocument() throws Exception {
        X509SignatureCapabilityAdapter adapter = adapter(alice);
        SignedDocument signed = sign(adapter, document(pdfBytes()));
        SignedDocument other = sign(adapter, document(pdfBytesWith("Receita no. 43")));
        assertEquals("OK", verify(adapter, signedPdf(other), other).reason(), "control: the other PDF with its own record");
        assertEquals("DIGEST_MISMATCH", verify(adapter, signedPdf(other), signed).reason());
    }

    /** The same PDF encrypted with an EMPTY user password, so it opens without one but says it is encrypted. */
    private static byte[] encrypted(byte[] plain) throws IOException {
        try (PDDocument document = PDDocument.load(plain); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            StandardProtectionPolicy policy = new StandardProtectionPolicy("owner-secret", "", new AccessPermission());
            policy.setEncryptionKeyLength(128);
            document.protect(policy);
            document.save(out);
            return out.toByteArray();
        }
    }

    private static byte[] pdfBytesWith(String text) {
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(PDType1Font.HELVETICA, 12);
                content.newLineAtOffset(72, 700);
                content.showText(text);
                content.endText();
            }
            document.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------------------------------------- the reader on its own (no CMS involved)

    @Test
    void theReaderRefusesWhatItCannotJudgeBeforeAnyCmsIsLookedAt() throws Exception {
        byte[] pdf = signedPdf(sign(adapter(alice), document(pdfBytes())));
        int[] range = parts(pdf).byteRange();
        Pades.Embedded good = Pades.extract(withByteRange(pdf, range[0], range[1], range[2], range[3]));
        assertEquals(range[1] + range[3], good.signedContent().length, "control: the same numbers written back are read");
        assertRejected("BAD_SIGNATURE", withByteRange(pdf, 1, range[1], range[2], range[3]));
        assertRejected("BAD_SIGNATURE", withByteRange(pdf, 0, range[1], range[2], range[3] + 5), "ranges that run past the file");
        assertRejected("BAD_SIGNATURE", withByteRange(pdf, 0, range[2], range[1], range[3]), "the second range before the first");
        assertRejected("DIGEST_MISMATCH", withByteRange(pdf, 0, range[1], range[2], range[3] - 1), "ranges that stop before the end");
        assertRejected("BAD_SIGNATURE", withByteRange(pdf, 0, range[1] - 1, range[2], range[3] + 1), "a gap that is not the string");
        assertRejected("BAD_SIGNATURE", new byte[] {1, 2, 3}, "not a PDF");
        assertRejected("BAD_SIGNATURE", pdfBytes(), "no signature");
    }

    @Test
    void theReaderRefusesAGapThatIsAValidStringButNotTheOneThePdfNamesAsItsSignature() throws Exception {
        // a decoy: a hex string that holds a well-formed DER object, in the document; the real signature string is elsewhere
        byte[] decoy = octetString(40);
        byte[] withDecoy;
        try (PDDocument document = PDDocument.load(pdfBytes()); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            document.getDocumentInformation().getCOSObject().setItem(COSName.getPDFName("Decoy"), new COSString(decoy));
            document.save(out);
            withDecoy = out.toByteArray();
        }
        byte[] sealed = Pades.seal(withDecoy, "Alice", NOW, 4096, content -> octetString(100)).pdf();
        assertEquals(104, Pades.extract(sealed).cms().length, "control: the signature the file names is read");
        String marker = "<" + java.util.HexFormat.of().formatHex(decoy) + ">";
        String text = new String(sealed, StandardCharsets.ISO_8859_1);
        int start = text.toLowerCase(java.util.Locale.ROOT).indexOf(marker);
        assertTrue(start > 0, "the decoy string is in the file");
        int end = start + marker.length();
        byte[] pointed = withByteRange(sealed, 0, start, end, sealed.length - end);
        assertRejected("BAD_SIGNATURE", pointed, "the ranges now leave out the decoy: the bytes are a fine DER object, but not the /Contents");
    }

    private static void assertRejected(String reason, byte[] pdf) {
        assertRejected(reason, pdf, reason);
    }

    private static void assertRejected(String reason, byte[] pdf, String why) {
        Cades.Rejection rejection = assertThrows(Cades.Rejection.class, () -> Pades.extract(pdf), why);
        assertEquals(reason, rejection.reason(), why);
    }

    // ---------------------------------------------------------------------------------------------- what sign refuses and what it leaves alone

    @Test
    void aDocumentThatSaysItIsAPdfAndIsNotIsRefused() throws Exception {
        X509SignatureCapabilityAdapter adapter = adapter(alice);
        assertEquals("PAdES-B-B/RSA-SHA256", sign(adapter, document(pdfBytes())).algorithm(), "control: a real PDF");
        SignatureException fake = assertThrows(SignatureException.class,
                () -> sign(adapter, document("%PDF-1.4\n1 0 obj << /Type /Catalog >> endobj\n%%EOF\n".getBytes(StandardCharsets.US_ASCII))));
        assertEquals("SIGNATURE_ARGS_INVALID", fake.code());
        SignatureException garbage = assertThrows(SignatureException.class,
                () -> sign(adapter, document("not a pdf at all".getBytes(StandardCharsets.US_ASCII))));
        assertEquals("SIGNATURE_ARGS_INVALID", garbage.code());
    }

    @Test
    void anEncryptedPdfAndAnAlreadySignedPdfAreRefused() throws Exception {
        X509SignatureCapabilityAdapter adapter = adapter(alice);
        byte[] plain = pdfBytes();
        assertEquals("PAdES-B-B/RSA-SHA256", sign(adapter, document(plain)).algorithm(), "control");
        byte[] encrypted = encrypted(plain);
        SignatureException refused = assertThrows(SignatureException.class, () -> sign(adapter, document(encrypted)));
        assertEquals("SIGNATURE_ARGS_INVALID", refused.code());
        assertTrue(refused.getMessage().contains("encrypted"), refused.getMessage());
        byte[] signedOnce = signedPdf(sign(adapter, document(plain)));
        SignatureException twice = assertThrows(SignatureException.class, () -> sign(adapter, document(signedOnce)));
        assertTrue(twice.getMessage().contains("already carries a signature"), twice.getMessage());
    }

    @Test
    void theDetachedSettingKeepsTheOldBehaviourForAPdfAndTextIsNeverPades() throws Exception {
        byte[] original = pdfBytes();
        X509SignatureCapabilityAdapter detached = adapter(alice, CLOCK, false, true, PdfFormat.DETACHED);
        SignedDocument cms = sign(detached, document(original));
        assertEquals("CAdES-B-B/RSA-SHA256", cms.algorithm());
        assertNull(cms.artifact());
        assertFalse(cms.toMap().containsKey("artifact"));
        assertEquals("OK", detached.verify(document(original), cms, "t1").reason(), "the CMS covers the real file");
        X509SignatureCapabilityAdapter pades = adapter(alice);
        assertEquals("CAdES-B-B/RSA-SHA256", sign(pades, "pay 100").algorithm(), "text: never PAdES");
        assertEquals("CAdES-B-B/RSA-SHA256", sign(pades, Map.of("amount", 100)).algorithm(), "json: never PAdES");
        Map<String, Object> noLabel = Map.of("contentBase64", Base64.getEncoder().encodeToString(original));
        assertEquals("CAdES-B-B/RSA-SHA256", sign(pades, noLabel).algorithm(), "bytes that do not say they are a PDF: detached");
        assertEquals("PAdES-B-B/RSA-SHA256", sign(pades, document(original)).algorithm(), "control: the same bytes labelled as a PDF");
        assertThrows(IllegalArgumentException.class, () -> PdfFormat.parse("pdf"));
        assertEquals(PdfFormat.PADES, PdfFormat.parse(" "));
        assertEquals(PdfFormat.DETACHED, PdfFormat.parse("Detached"));
    }

    @Test
    void aSettingsObjectThatSaysNothingAboutThePdfFormatSignsPades() {
        Path p = Path.of("x");
        // a null in the canonical constructor (a caller that does not know the setting) and every shorter constructor: PAdES
        assertEquals(PdfFormat.PADES, new X509Settings(p, p, null, p, null, null, null).pdf());
        assertEquals(PdfFormat.PADES, new X509Settings(p, p, null, p, RevocationSettings.defaults(), TimestampSettings.none()).pdf());
        assertEquals(PdfFormat.PADES, new X509Settings(p, p, null, p, RevocationSettings.defaults()).pdf());
        assertEquals(PdfFormat.PADES, new X509Settings(p, p, null, p).pdf());
        assertEquals(PdfFormat.PADES, X509Settings.inDirectory(p, null).pdf());
        // the one way to ask for the detached CMS keeps everything else as it was
        X509Settings detached = X509Settings.inDirectory(p, "secret").withPdf(PdfFormat.DETACHED);
        assertEquals(PdfFormat.DETACHED, detached.pdf());
        assertEquals("secret", detached.environmentPassword());
        assertEquals(PdfFormat.PADES, detached.withPdf(PdfFormat.PADES).pdf());
    }

    @Test
    void onlyAMapWithAPdfContentTypeIsTreatedAsAPdf() {
        assertTrue(Pades.isPdf(Map.of("contentBase64", "AAAA", "contentType", "application/pdf")));
        assertTrue(Pades.isPdf(Map.of("contentBase64", "AAAA", "contentType", "Application/PDF; charset=binary")));
        assertFalse(Pades.isPdf(Map.of("contentBase64", "AAAA", "contentType", "application/octet-stream")));
        assertFalse(Pades.isPdf(Map.of("contentBase64", "AAAA")));
        assertFalse(Pades.isPdf(Map.of("contentType", "application/pdf")));
        assertFalse(Pades.isPdf("application/pdf"));
        assertFalse(Pades.isPdf(null));
    }

    // ---------------------------------------------------------------------------------------------- room for the signature

    @Test
    void aSignatureLargerThanTheRoomReservedIsRetriedOnceWithRoomForIt() throws Exception {
        byte[] pdf = pdfBytes();
        AtomicInteger calls = new AtomicInteger();
        Pades.Sealed sealed = Pades.seal(pdf, "Alice", NOW, 100, content -> {
            calls.incrementAndGet();
            return octetString(300);
        });
        assertEquals(2, calls.get(), "once too small, once with the room it needs");
        assertEquals(304, sealed.cms().length);
        assertArrayEquals(sealed.cms(), parts(sealed.pdf()).cms());
        AtomicInteger growing = new AtomicInteger();
        IOException tooBig = assertThrows(IOException.class, () -> Pades.seal(pdf, "Alice", NOW, 100,
                content -> octetString(growing.incrementAndGet() == 1 ? 300 : 9000)));
        assertTrue(tooBig.getMessage().contains("does not fit"), tooBig.getMessage());
    }

    @Test
    void theReserveCoversTheChainAndALongerOneWhenATokenIsExpected() throws Exception {
        int plain = Pades.reserveFor(alice.chain(), false);
        int stamped = Pades.reserveFor(alice.chain(), true);
        int chainBytes = alice.chain().stream().mapToInt(c -> {
            try {
                return c.getEncoded().length;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).sum();
        // against an empty chain, so the fixed base room does not hide a chain that is not counted (a test chain is smaller than it)
        assertEquals(chainBytes, plain - Pades.reserveFor(List.of(), false));
        assertTrue(plain > chainBytes);
        assertTrue(stamped >= plain + 16 * 1024);
    }

    // ---------------------------------------------------------------------------------------------- B-T

    @Test
    void aTimeStampedPdfIsBTAndKeepsVerifyingAfterTheCertificateExpires() throws Exception {
        X509SignatureCapabilityAdapter stamper = adapter(shortLived, CLOCK, true, true, PdfFormat.PADES);
        SignedDocument signed = sign(stamper, document(pdfBytes()));
        assertEquals("PAdES-B-T/RSA-SHA256", signed.algorithm());
        assertEquals(1, tsa.hits.get(), "one request to the authority");
        byte[] pdf = signedPdf(signed);
        SignatureVerdict now = verify(stamper, pdf, signed);
        assertEquals("OK", now.reason());
        assertEquals(NOW.minusSeconds(60).toString(), now.timestamp(), "the authority's time, not the app clock's");
        X509SignatureCapabilityAdapter later = adapter(shortLived, TWO_MONTHS_LATER, false, true, PdfFormat.PADES);
        assertEquals("OK", verify(later, pdf, signed).reason(), "the certificate expired after the trusted time");
        X509SignatureCapabilityAdapter laterWithoutTsaTrust = adapter(shortLived, TWO_MONTHS_LATER, false, false, PdfFormat.PADES);
        assertEquals("CERT_EXPIRED", verify(laterWithoutTsaTrust, pdf, signed).reason(), "without a trusted authority only the clock decides");
        X509SignatureCapabilityAdapter plainLater = adapter(shortLived, TWO_MONTHS_LATER, false, true, PdfFormat.PADES);
        SignedDocument bb = sign(adapter(shortLived), document(pdfBytes()));
        assertEquals("PAdES-B-B/RSA-SHA256", bb.algorithm());
        assertEquals("CERT_EXPIRED", verify(plainLater, signedPdf(bb), bb).reason(), "a B-B signature does not outlive its certificate");
    }

    @Test
    void whenTheAuthorityIsDownNoPdfIsSignedAndTheErrorSaysWhy() throws Exception {
        X509SignatureCapabilityAdapter stamper = adapter(alice, CLOCK, true, true, PdfFormat.PADES);
        assertEquals("PAdES-B-T/RSA-SHA256", sign(stamper, document(pdfBytes())).algorithm(), "control: the authority answers");
        tsa.behaviour = FakeTsaServer.Behaviour.DOWN;
        SignatureException down = assertThrows(SignatureException.class, () -> sign(stamper, document(pdfBytes())));
        assertEquals("SIGNATURE_TIMESTAMP_UNAVAILABLE", down.code());
    }

    // ---------------------------------------------------------------------------------------------- a PDF somebody else signed

    @Test
    void aPdfSignedByThePersonWithTheirOwnCertificateIsValidAndHasALevel() throws Exception {
        byte[] pdf = externallySigned(pdfBytes(), maria, "ETSI.CAdES.detached", true);
        X509SignatureCapabilityAdapter verifier = verifier("icp-brasil", icpRoot);
        SignatureVerdict verdict = verifier.verify(artifactOf(pdf), SignedDocument.externalPades(), "t1");
        assertEquals("OK", verdict.reason());
        assertEquals("ICP_BRASIL_CHAIN", verdict.level());
        assertTrue(verdict.certSubject().contains("MARIA DA SILVA"), verdict.certSubject());
        assertEquals(Pkcs12Credential.keyIdOf(maria.cert()), verdict.keyId());
        assertEquals(NOW.toString(), verdict.signedAt(), "the signing time the signer wrote");
        byte[] pkcs7 = externallySigned(pdfBytes(), maria, "adbe.pkcs7.detached", true);
        assertEquals("OK", verifier.verify(artifactOf(pkcs7), SignedDocument.externalPades(), "t1").reason(), "Adobe's own filing is read too");
    }

    @Test
    void anExternalPdfSignatureIsRefusedWhenItsPartsDoNotAddUp() throws Exception {
        X509SignatureCapabilityAdapter verifier = verifier("icp-brasil", icpRoot);
        byte[] good = externallySigned(pdfBytes(), maria, "ETSI.CAdES.detached", true);
        assertEquals("OK", verifier.verify(artifactOf(good), SignedDocument.externalPades(), "t1").reason(), "control");
        byte[] changed = good.clone();
        changed[indexOf(changed, (byte) '\n') + 2] ^= 0x01;
        assertEquals("DIGEST_MISMATCH", verifier.verify(artifactOf(changed), SignedDocument.externalPades(), "t1").reason());
        byte[] noReference = externallySigned(pdfBytes(), maria, "ETSI.CAdES.detached", false);
        assertEquals("BAD_SIGNATURE", verifier.verify(artifactOf(noReference), SignedDocument.externalPades(), "t1").reason(),
                "a signature that does not name its certificate");
        byte[] legacy = externallySigned(pdfBytes(), maria, "adbe.pkcs7.sha1", true);
        assertEquals("ALGORITHM_UNSUPPORTED", verifier.verify(artifactOf(legacy), SignedDocument.externalPades(), "t1").reason());
        assertEquals("BAD_SIGNATURE", verifier.verify(artifactOf(pdfBytes()), SignedDocument.externalPades(), "t1").reason(),
                "a PDF with no signature");
        assertEquals("ALGORITHM_UNSUPPORTED", verifier.verify(artifactOf(encrypted(pdfBytes())), SignedDocument.externalPades(), "t1")
                .reason(), "an encrypted PDF is not judged");
        assertEquals("BAD_SIGNATURE", verifier.verify(artifactOf("not a pdf".getBytes(StandardCharsets.US_ASCII)),
                SignedDocument.externalPades(), "t1").reason());
        assertEquals("CERT_UNTRUSTED", verifier("icp-brasil", root).verify(artifactOf(good), SignedDocument.externalPades(), "t1").reason(),
                "the same file, an operator who does not trust that root");
    }

    @Test
    void aPdfWithTwoSignaturesIsNotJudgedAndOneSignatureIs() throws Exception {
        X509SignatureCapabilityAdapter verifier = verifier("icp-brasil", icpRoot);
        byte[] once = externallySigned(pdfBytes(), maria, "ETSI.CAdES.detached", true);
        byte[] twice = externallySigned(once, maria, "ETSI.CAdES.detached", true);
        assertEquals("OK", verifier.verify(artifactOf(once), SignedDocument.externalPades(), "t1").reason(), "control");
        assertEquals("ALGORITHM_UNSUPPORTED", verifier.verify(artifactOf(twice), SignedDocument.externalPades(), "t1").reason());
    }

    @Test
    void anExternalRecordsClaimsMustAgreeWithThePdf() throws Exception {
        X509SignatureCapabilityAdapter verifier = verifier("icp-brasil", icpRoot);
        byte[] pdf = externallySigned(pdfBytes(), maria, "ETSI.CAdES.detached", true);
        Map<String, Object> claim = new LinkedHashMap<>();
        claim.put("algorithm", "PAdES-EMBEDDED");
        SignedDocument bare = SignedDocument.fromMap(claim);
        assertEquals("OK", verifier.verify(artifactOf(pdf), bare, "t1").reason(), "control: nothing but the algorithm is needed");
        claim.put("digest", sha256Hex(pdf));
        assertEquals("OK", verifier.verify(artifactOf(pdf), SignedDocument.fromMap(claim), "t1").reason(), "control: a true digest claim");
        claim.put("digest", "0".repeat(64));
        assertEquals("DIGEST_MISMATCH", verifier.verify(artifactOf(pdf), SignedDocument.fromMap(claim), "t1").reason());
        Map<String, Object> wrongSignature = new LinkedHashMap<>();
        wrongSignature.put("algorithm", "PAdES-EMBEDDED");
        wrongSignature.put("signature", Base64.getEncoder().encodeToString(octetString(40)));
        assertEquals("BAD_SIGNATURE", verifier.verify(artifactOf(pdf), SignedDocument.fromMap(wrongSignature), "t1").reason());
        Map<String, Object> rightSignature = new LinkedHashMap<>();
        rightSignature.put("algorithm", "PAdES-EMBEDDED");
        rightSignature.put("signature", Base64.getEncoder().encodeToString(parts(pdf).cms()));
        assertEquals("OK", verifier.verify(artifactOf(pdf), SignedDocument.fromMap(rightSignature), "t1").reason());
    }

    @Test
    void ourOwnSignedPdfAlsoVerifiesThroughTheExternalPath() throws Exception {
        X509SignatureCapabilityAdapter adapter = adapter(alice);
        SignedDocument signed = sign(adapter, document(pdfBytes()));
        SignatureVerdict verdict = adapter.verify(artifactOf(signedPdf(signed)), SignedDocument.externalPades(), "t1");
        assertEquals("OK", verdict.reason());
        assertEquals(NOW.toString(), verdict.signedAt(), "no CMS signing time: /M of the signature dictionary says when");
        assertEquals(Pkcs12Credential.keyIdOf(alice.cert()), verdict.keyId());
    }

    // ---------------------------------------------------------------------------------------------- helpers that build files this code did not

    /** A PDF signed the way another program would: PDFBox's external signing and a plain Bouncy Castle CMS, no {@link Cades}. */
    private byte[] externallySigned(byte[] pdf, TestPki.Leaf signer, String subFilter, boolean withSigningCertificate) throws Exception {
        try (PDDocument document = PDDocument.load(pdf); SignatureOptions options = new SignatureOptions();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDSignature signature = new PDSignature();
            signature.setFilter(PDSignature.FILTER_ADOBE_PPKLITE);
            signature.setSubFilter(COSName.getPDFName(subFilter));
            signature.setName("someone else");
            signature.setSignDate(GregorianCalendar.from(NOW.atZone(ZoneOffset.UTC)));
            options.setPreferredSignatureSize(24000);
            document.addSignature(signature, options);
            ExternalSigningSupport external = document.saveIncrementalForExternalSigning(out);
            byte[] content = external.getContent().readAllBytes();
            external.setSignature(plainCms(signer, content, withSigningCertificate));
            return out.toByteArray();
        }
    }

    private static byte[] plainCms(TestPki.Leaf signer, byte[] content, boolean withSigningCertificate) throws Exception {
        ASN1EncodableVector attributes = new ASN1EncodableVector();
        attributes.add(new Attribute(CMSAttributes.signingTime, new DERSet(new Time(Date.from(NOW)))));
        if (withSigningCertificate) {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(signer.cert().getEncoded());
            attributes.add(new Attribute(PKCSObjectIdentifiers.id_aa_signingCertificateV2, new DERSet(
                    new SigningCertificateV2(new ESSCertIDv2(new AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256), hash)))));
        }
        JcaSignerInfoGeneratorBuilder builder = new JcaSignerInfoGeneratorBuilder(new JcaDigestCalculatorProviderBuilder().build());
        builder.setSignedAttributeGenerator(new DefaultSignedAttributeTableGenerator(new AttributeTable(attributes)));
        CMSSignedDataGenerator generator = new CMSSignedDataGenerator();
        generator.addSignerInfoGenerator(builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(signer.keys().getPrivate()),
                signer.cert()));
        generator.addCertificates(new JcaCertStore(signer.chain()));
        return generator.generate(new CMSProcessableByteArray(content), false).getEncoded("DER");
    }

    /** The same PDF with its /ByteRange numbers replaced (and the array padded to the old width, so no other byte moves). */
    private static byte[] withByteRange(byte[] pdf, int first, int second, int third, int fourth) {
        String text = new String(pdf, StandardCharsets.ISO_8859_1);
        Matcher matcher = Pattern.compile("/ByteRange\\s*\\[[^\\]]*\\]").matcher(text);
        assertTrue(matcher.find(), "the signature has a /ByteRange");
        String old = matcher.group();
        String numbers = "/ByteRange [" + first + " " + second + " " + third + " " + fourth;
        assertTrue(numbers.length() < old.length(), "the new numbers fit in the old width");
        String replacement = numbers + " ".repeat(old.length() - numbers.length() - 1) + "]";
        assertEquals(old.length(), replacement.length());
        return (text.substring(0, matcher.start()) + replacement + text.substring(matcher.end())).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static int indexOf(byte[] bytes, byte value) {
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == value) {
                return i;
            }
        }
        throw new IllegalStateException("no such byte");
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
        System.out.println("openssl " + String.join(" ", args) + " -> " + process.exitValue() + " "
                + new String(output, StandardCharsets.UTF_8).trim());
        return process.exitValue();
    }
}
