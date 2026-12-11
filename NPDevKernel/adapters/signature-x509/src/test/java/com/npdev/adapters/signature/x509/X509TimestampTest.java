package com.npdev.adapters.signature.x509;

import com.npdev.kernel.CapabilityErrorKind;
import com.npdev.kernel.ports.SignatureException;
import com.npdev.kernel.ports.SignatureRequest;
import com.npdev.kernel.ports.SignatureVerdict;
import com.npdev.kernel.ports.SignedDocument;

import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.ASN1Encoding;
import org.bouncycastle.asn1.DEROctetString;
import org.bouncycastle.asn1.DERSet;
import org.bouncycastle.asn1.cms.Attribute;
import org.bouncycastle.asn1.cms.AttributeTable;
import org.bouncycastle.asn1.cms.CMSObjectIdentifiers;
import org.bouncycastle.asn1.cms.ContentInfo;
import org.bouncycastle.asn1.x509.CRLReason;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cms.CMSSignedData;
import org.bouncycastle.cms.SignerInformation;
import org.bouncycastle.cms.SignerInformationStore;
import org.bouncycastle.tsp.TSPAlgorithms;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * REG-384 slice 3: RFC 3161 time stamps (CAdES-B-T). A fake authority on the loopback interface issues real tokens (Bouncy Castle),
 * and tests that need a token the authority would never issue build it directly and splice it into a signature the adapter made.
 * Every "this is refused" sits beside the same call accepted, so a refusal cannot hide behind the wrong cause.
 */
class X509TimestampTest {

    private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Instant DECADE_AGO = NOW.minus(3650, ChronoUnit.DAYS);
    private static final Instant DECADE_AHEAD = NOW.plus(3650, ChronoUnit.DAYS);
    private static final Instant YEAR_AGO = NOW.minus(365, ChronoUnit.DAYS);
    private static final Instant YEAR_AHEAD = NOW.plus(365, ChronoUnit.DAYS);
    private static final Instant SIGNER_EXPIRES = NOW.plus(30, ChronoUnit.DAYS);
    private static final Clock TWO_MONTHS_LATER = Clock.fixed(NOW.plus(60, ChronoUnit.DAYS), ZoneOffset.UTC);
    private static final String PASSWORD = "s3cret pass";
    private static final String TRUSTED_TIME = NOW.minusSeconds(60).toString();

    private static FakeRevocationServer revocationServer;
    private static FakeRevocationServer.Authority rootAuthority;
    private static FakeRevocationServer.Authority icaAuthority;
    private static TestPki.Ca ica;
    private static FakeTsaServer tsa;
    private static TestPki.Ca root;
    private static TestPki.Ca tsaRoot;
    private static TestPki.Leaf unit;
    private static TestPki.Leaf signer;

    @TempDir
    Path dir;
    private int homes;

    @BeforeAll
    static void authorities() throws IOException {
        revocationServer = new FakeRevocationServer(NOW);
        root = TestPki.root("Stamp Test Root", DECADE_AGO, DECADE_AHEAD);
        rootAuthority = revocationServer.authority(root, "root");
        // an intermediate nobody can be asked about (no OCSP or CRL address of its own), with a responder for what it issues
        ica = TestPki.intermediate(root, "Stamp Test ICA", DECADE_AGO, DECADE_AHEAD);
        icaAuthority = revocationServer.authority(ica, "ica");
        tsaRoot = TestPki.root("Stamp Test TSA Root", DECADE_AGO, DECADE_AHEAD);
        unit = TestPki.timeStampingUnit(tsaRoot, "Stamp Test TSA Unit", YEAR_AGO, YEAR_AHEAD);
        signer = signerWith(List.of(TestPki.ocspAddress(rootAuthority.ocspUrl())), YEAR_AGO, SIGNER_EXPIRES);
        tsa = new FakeTsaServer(NOW.minusSeconds(60), unit);
    }

    @AfterAll
    static void stop() {
        tsa.close();
        revocationServer.close();
    }

    @BeforeEach
    void healthy() {
        rootAuthority.reset();
        icaAuthority.reset();
        tsa.reset(NOW.minusSeconds(60), unit);
    }

    // ---------------------------------------------------------------------------------------------- fixtures

    private enum TsaAnchor { NONE, TSA_FOLDER, GENERAL_FOLDER, BOTH_FOLDERS, UNIT_PINNED }

    private static TestPki.Leaf signerWith(List<Extension> addresses, Instant from, Instant to) {
        return TestPki.leaf(root, "Stamp Test Signer", TestPki.ec(), from, to, new KeyUsage(KeyUsage.digitalSignature),
                new KeyPurposeId[] {KeyPurposeId.id_kp_emailProtection}, addresses);
    }

    private static RevocationSettings off() {
        return RevocationSettings.defaults().withMode(RevocationSettings.Mode.OFF);
    }

    private static RevocationSettings soft() {
        return RevocationSettings.defaults().withTimeout(Duration.ofMillis(1500)).withMaxResponseBytes(1024 * 1024);
    }

    private static RevocationSettings hard() {
        return soft().withMode(RevocationSettings.Mode.HARD);
    }

    private X509SignatureCapabilityAdapter adapter(TestPki.Leaf leaf, Clock clock, String authorityUrl, TsaAnchor anchor,
                                                   RevocationSettings revocation) throws IOException {
        Path home = Files.createDirectories(dir.resolve("home" + homes++));
        TestPki.writePfx(home.resolve("certificate.pfx"), PASSWORD, leaf);
        Files.writeString(home.resolve("certificate.pass"), PASSWORD);
        Path trust = Files.createDirectories(home.resolve("trust"));
        TestPki.writePem(trust.resolve("anchor.crt"), root.cert());
        if (anchor == TsaAnchor.TSA_FOLDER || anchor == TsaAnchor.BOTH_FOLDERS) {
            TestPki.writePem(Files.createDirectories(trust.resolve("tsa")).resolve("tsa-root.crt"), tsaRoot.cert());
        }
        if (anchor == TsaAnchor.GENERAL_FOLDER || anchor == TsaAnchor.BOTH_FOLDERS) {
            TestPki.writePem(trust.resolve("tsa-root.crt"), tsaRoot.cert());
        }
        if (anchor == TsaAnchor.UNIT_PINNED) {
            TestPki.writePem(Files.createDirectories(trust.resolve("tsa")).resolve("unit.crt"), unit.cert());
        }
        return new X509SignatureCapabilityAdapter(new X509Settings(
                home.resolve("certificate.pfx"), home.resolve("certificate.pass"), null, trust, revocation)
                .withTimestamp(TimestampSettings.of(authorityUrl, Duration.ofMillis(1500))).withPdf(PdfFormat.DETACHED), clock);
    }

    /** Signs with no authority configured, at NOW, trusting the root only: a B-B signature to put tokens into. */
    private X509SignatureCapabilityAdapter plain() throws IOException {
        return adapter(signer, CLOCK, null, TsaAnchor.NONE, off());
    }

    /** Verifies at NOW with the time stamp authority's root in {@code trust/tsa/}. */
    private X509SignatureCapabilityAdapter verifier() throws IOException {
        return adapter(signer, CLOCK, null, TsaAnchor.TSA_FOLDER, off());
    }

    private X509SignatureCapabilityAdapter stamper() throws IOException {
        return adapter(signer, CLOCK, tsa.url(), TsaAnchor.TSA_FOLDER, off());
    }

    private static SignedDocument sign(X509SignatureCapabilityAdapter adapter) {
        return adapter.sign(new SignatureRequest("pay 100", "alice", "alice", "t1"));
    }

    private static SignatureVerdict verify(X509SignatureCapabilityAdapter adapter, SignedDocument signed) {
        return adapter.verify("pay 100", signed, "t1");
    }

    private static byte[] signatureValue(SignedDocument signed) throws Exception {
        return new CMSSignedData(Base64.getDecoder().decode(signed.signature())).getSignerInfos().getSigners().iterator().next()
                .getSignature();
    }

    /** The same signature with exactly these tokens as its unsigned timestamp attributes. */
    private static SignedDocument withTokens(SignedDocument signed, byte[]... tokens) throws Exception {
        CMSSignedData data = new CMSSignedData(Base64.getDecoder().decode(signed.signature()));
        SignerInformation info = data.getSignerInfos().getSigners().iterator().next();
        ASN1EncodableVector attributes = new ASN1EncodableVector();
        for (byte[] token : tokens) {
            attributes.add(new Attribute(Timestamps.TOKEN_ATTRIBUTE, new DERSet(ContentInfo.getInstance(token))));
        }
        SignerInformation changed = SignerInformation.replaceUnsignedAttributes(info,
                tokens.length == 0 ? null : new AttributeTable(attributes));
        byte[] cms = CMSSignedData.replaceSigners(data, new SignerInformationStore(changed)).getEncoded(ASN1Encoding.DER);
        return new SignedDocument(signed.algorithm(), signed.keyId(), signed.kind(), signed.digest(), signed.signer(), signed.actor(),
                signed.tenant(), signed.signedAt(), Base64.getEncoder().encodeToString(cms));
    }

    private static byte[] tokenFor(SignedDocument signed, TestPki.Leaf by, Instant genTime) throws Exception {
        return FakeTsaServer.tokenFor(signatureValue(signed), by, genTime, TSPAlgorithms.SHA256, true);
    }

    private static byte[] rawTokenFor(SignedDocument signed, TestPki.Leaf by, Instant genTime) throws Exception {
        return FakeTsaServer.rawTokenFor(signatureValue(signed), by, genTime);
    }

    private static TestPki.Leaf unitWith(KeyPair keys, Instant from, Instant to, boolean critical, KeyPurposeId... purposes) {
        return TestPki.timeStampingUnit(tsaRoot, "Variant TSA Unit", keys, from, to, critical, purposes);
    }

    // ---------------------------------------------------------------------------------------------- settings

    @Test
    void aBlankAddressIsNoTimeStampAndAnHttpAddressIsOne() {
        assertFalse(TimestampSettings.of(null, Duration.ofSeconds(5)).enabled());
        assertFalse(TimestampSettings.of("   ", Duration.ofSeconds(5)).enabled());
        TimestampSettings on = TimestampSettings.of("https://tsa.example/tsr", Duration.ofSeconds(5));
        assertTrue(on.enabled());
        assertEquals("tsa.example", on.url().getHost());
    }

    @Test
    void anAddressThatIsNotHttpRefusesTheBootInsteadOfBeingGuessed() {
        for (String bad : List.of("file:///etc/passwd", "ftp://tsa.example/x", "ldap://tsa.example/x", "//tsa.example/x", "not an address")) {
            assertThrows(IllegalArgumentException.class, () -> TimestampSettings.of(bad, Duration.ofSeconds(5)), bad);
        }
        assertTrue(TimestampSettings.of("http://tsa.example/x", Duration.ofSeconds(5)).enabled(), "control: http is accepted");
    }

    @Test
    void theSettingsNeverPrintTheAddressCredentials() {
        X509Settings settings = X509Settings.inDirectory(dir, null)
                .withTimestamp(TimestampSettings.of("https://user:hunter2@tsa.example/tsr", Duration.ofSeconds(5)));
        assertFalse(settings.toString().contains("hunter2"), settings.toString());
        assertTrue(settings.toString().contains("tsa.example"));
    }

    // ---------------------------------------------------------------------------------------------- sign

    @Test
    void aSignatureMadeWithAnAuthorityIsBTAndOneMadeWithoutIsBB() throws Exception {
        SignedDocument stamped = sign(stamper());
        assertEquals("CAdES-B-T/ECDSA-SHA256", stamped.algorithm());
        assertEquals(1, tsa.hits.get(), "exactly one request to the authority");
        assertEquals("POST", tsa.lastMethod);
        assertEquals("application/timestamp-query", tsa.lastContentType);
        assertEquals("application/timestamp-reply", tsa.lastAccept);
        SignedDocument plain = sign(plain());
        assertEquals("CAdES-B-B/ECDSA-SHA256", plain.algorithm());
        assertEquals(1, tsa.hits.get(), "no authority configured: nobody was asked");
    }

    @Test
    void aStampedSignatureVerifiesAndTheVerdictCarriesTheTrustedTime() throws Exception {
        SignedDocument stamped = sign(stamper());
        SignatureVerdict verdict = verify(verifier(), stamped);
        assertEquals("OK", verdict.reason());
        assertTrue(verdict.valid());
        assertEquals(TRUSTED_TIME, verdict.timestamp(), "the authority's time, not the app clock's");
        assertEquals(TRUSTED_TIME, verdict.toMap().get("timestamp"));
        assertEquals(NOW.toString(), stamped.signedAt(), "the record's signedAt is covered by the signature: the app clock's");
        assertEquals(NOW.toString(), verdict.signedAt());
        assertEquals("OK", verify(stamper(), stamped).reason(), "the signing adapter verifies its own B-T signature too");
    }

    @Test
    void everyRequestCarriesAFreshNonce() throws Exception {
        X509SignatureCapabilityAdapter adapter = stamper();
        sign(adapter);
        sign(adapter);
        assertEquals(2, tsa.nonces.size());
        assertTrue(tsa.nonces.get(0) != null && tsa.nonces.get(0).signum() > 0 && tsa.nonces.get(1) != null);
        assertTrue(!tsa.nonces.get(0).equals(tsa.nonces.get(1)), "a repeated nonce lets an old reply be replayed");
    }

    @Test
    void aSignatureWithoutATokenHasNoTimestampMemberAtAll() throws Exception {
        SignatureVerdict verdict = verify(verifier(), sign(plain()));
        assertEquals("OK", verdict.reason());
        assertEquals("", verdict.timestamp());
        assertFalse(verdict.toMap().containsKey("timestamp"));
    }

    @Test
    void signRefusesWhenTheAuthorityMisbehavesAndSignsWhenItDoesNot() throws Exception {
        X509SignatureCapabilityAdapter adapter = stamper();
        Map<FakeTsaServer.Behaviour, String> causes = Map.of(
                FakeTsaServer.Behaviour.DOWN, "503",
                FakeTsaServer.Behaviour.GARBAGE, "not a valid reply",
                FakeTsaServer.Behaviour.HUGE, "larger than",
                FakeTsaServer.Behaviour.HANG, "timed out",
                FakeTsaServer.Behaviour.REDIRECT, "302",
                FakeTsaServer.Behaviour.REJECT, "refused the request",
                FakeTsaServer.Behaviour.WRONG_NONCE, "not a valid reply",
                FakeTsaServer.Behaviour.OTHER_IMPRINT, "not a valid reply");
        for (FakeTsaServer.Behaviour bad : List.of(FakeTsaServer.Behaviour.DOWN, FakeTsaServer.Behaviour.GARBAGE,
                FakeTsaServer.Behaviour.HUGE, FakeTsaServer.Behaviour.HANG, FakeTsaServer.Behaviour.REDIRECT,
                FakeTsaServer.Behaviour.REJECT, FakeTsaServer.Behaviour.WRONG_NONCE, FakeTsaServer.Behaviour.OTHER_IMPRINT)) {
            tsa.behaviour = bad;
            SignatureException refused = assertThrows(SignatureException.class, () -> sign(adapter), bad.name());
            assertEquals("SIGNATURE_TIMESTAMP_UNAVAILABLE", refused.code(), bad.name());
            assertEquals(CapabilityErrorKind.TRANSIENT, refused.kind(), bad.name());
            // the CAUSE, not just any failure: each behaviour is refused for its own reason
            assertTrue(refused.getMessage().contains(causes.get(bad)), bad + ": " + refused.getMessage());
        }
        tsa.behaviour = FakeTsaServer.Behaviour.NORMAL;
        assertEquals("CAdES-B-T/ECDSA-SHA256", sign(adapter).algorithm(), "control: the same adapter signs once the authority is healthy");
    }

    @Test
    void signRefusesAnAuthorityNobodyHereTrustsAndSaysWhereToPutItsCertificate() throws Exception {
        SignatureException refused = assertThrows(SignatureException.class,
                () -> sign(adapter(signer, CLOCK, tsa.url(), TsaAnchor.NONE, off())));
        assertEquals("SIGNATURE_TIMESTAMP_UNAVAILABLE", refused.code());
        assertTrue(refused.getMessage().contains("tsa/"), refused.getMessage());
        assertEquals("CAdES-B-T/ECDSA-SHA256", sign(adapter(signer, CLOCK, tsa.url(), TsaAnchor.TSA_FOLDER, off())).algorithm());
    }

    @Test
    void signRefusesATokenFromAUnitThatIsNotATimeStampUnit() throws Exception {
        tsa.unit = unitWith(TestPki.rsa(2048), YEAR_AGO, YEAR_AHEAD, true, KeyPurposeId.id_kp_emailProtection);
        tsa.raw = true;   // a hand-made token: Bouncy Castle's own generator would refuse to issue it
        SignatureException refused = assertThrows(SignatureException.class, () -> sign(stamper()));
        assertEquals("SIGNATURE_TIMESTAMP_UNAVAILABLE", refused.code());
        assertTrue(refused.getMessage().contains("valid time stamp unit"), refused.getMessage());
        tsa.unit = unit;
        assertEquals("CAdES-B-T/ECDSA-SHA256", sign(stamper()).algorithm(), "control: the real unit, same hand-made path");
    }

    @Test
    void anAuthorityRootInTheGeneralFolderVouchesForTokensToo() throws Exception {
        X509SignatureCapabilityAdapter adapter = adapter(signer, CLOCK, tsa.url(), TsaAnchor.GENERAL_FOLDER, off());
        SignedDocument stamped = sign(adapter);
        SignatureVerdict verdict = verify(adapter, stamped);
        assertEquals("OK", verdict.reason());
        assertEquals(TRUSTED_TIME, verdict.timestamp());
    }

    // ---------------------------------------------------------------------------------------------- verify: the token

    @Test
    void aTokenSplicedInFromTheTrustedAuthorityIsAccepted() throws Exception {
        SignedDocument bb = sign(plain());
        SignedDocument spliced = withTokens(bb, tokenFor(bb, unit, NOW.minusSeconds(60)));
        SignatureVerdict verdict = verify(verifier(), spliced);
        assertEquals("OK", verdict.reason());
        assertEquals(TRUSTED_TIME, verdict.timestamp());
    }

    @Test
    void aTokenForAnotherSignatureIsTimestampInvalid() throws Exception {
        SignedDocument bb = sign(plain());
        SignedDocument other = adapterSign("pay 200");
        SignedDocument spliced = withTokens(bb, tokenFor(other, unit, NOW));
        SignatureVerdict verdict = verify(verifier(), spliced);
        assertEquals("TIMESTAMP_INVALID", verdict.reason());
        assertFalse(verdict.valid());
        assertEquals("OK", verify(verifier(), withTokens(bb, tokenFor(bb, unit, NOW))).reason(), "control: the token for THIS signature");
    }

    private SignedDocument adapterSign(String text) throws IOException {
        return plain().sign(new SignatureRequest(text, "alice", "alice", "t1"));
    }

    @Test
    void aTokenWhoseImprintIsSha1IsTimestampInvalid() throws Exception {
        SignedDocument bb = sign(plain());
        byte[] weak = FakeTsaServer.tokenFor(signatureValue(bb), unit, NOW, TSPAlgorithms.SHA1, true);
        assertEquals("TIMESTAMP_INVALID", verify(verifier(), withTokens(bb, weak)).reason());
        assertEquals("OK", verify(verifier(), withTokens(bb, tokenFor(bb, unit, NOW))).reason(), "control: SHA-256");
    }

    @Test
    void aTokenDatedInTheFutureIsTimestampInvalidButClockDriftIsTolerated() throws Exception {
        SignedDocument bb = sign(plain());
        assertEquals("TIMESTAMP_INVALID", verify(verifier(), withTokens(bb, tokenFor(bb, unit, NOW.plus(1, ChronoUnit.HOURS)))).reason());
        assertEquals("OK", verify(verifier(), withTokens(bb, tokenFor(bb, unit, NOW.plus(4, ChronoUnit.MINUTES)))).reason(),
                "four minutes ahead is clock drift, not a forgery");
    }

    @Test
    void aUnitWithoutTheCriticalTimeStampingOnlyPurposeIsTimestampInvalid() throws Exception {
        SignedDocument bb = sign(plain());
        TestPki.Leaf notCritical = unitWith(TestPki.rsa(2048), YEAR_AGO, YEAR_AHEAD, false, KeyPurposeId.id_kp_timeStamping);
        TestPki.Leaf extraPurpose = unitWith(TestPki.rsa(2048), YEAR_AGO, YEAR_AHEAD, true,
                KeyPurposeId.id_kp_timeStamping, KeyPurposeId.id_kp_emailProtection);
        TestPki.Leaf wrongPurpose = unitWith(TestPki.rsa(2048), YEAR_AGO, YEAR_AHEAD, true, KeyPurposeId.id_kp_emailProtection);
        TestPki.Leaf noPurpose = TestPki.leaf(tsaRoot, "No purpose unit", TestPki.rsa(2048), YEAR_AGO, YEAR_AHEAD,
                new KeyUsage(KeyUsage.digitalSignature), null);
        for (TestPki.Leaf bad : List.of(notCritical, extraPurpose, wrongPurpose, noPurpose)) {
            assertEquals("TIMESTAMP_INVALID", verify(verifier(), withTokens(bb, rawTokenFor(bb, bad, NOW))).reason(),
                    bad.cert().getSubjectX500Principal().getName());
        }
        assertEquals("OK", verify(verifier(), withTokens(bb, rawTokenFor(bb, unit, NOW))).reason(),
                "control: a proper unit, through the same hand-made path");
    }

    @Test
    void aUnitIsJudgedAtTheTokensTimeNotAtTheAppClock() throws Exception {
        TestPki.Leaf lapsed = unitWith(TestPki.rsa(2048), YEAR_AGO, NOW.minus(1, ChronoUnit.DAYS), true, KeyPurposeId.id_kp_timeStamping);
        SignedDocument bb = sign(plain());
        SignatureVerdict whenItWasValid = verify(verifier(), withTokens(bb, tokenFor(bb, lapsed, NOW.minus(2, ChronoUnit.DAYS))));
        assertEquals("OK", whenItWasValid.reason(), "the unit's certificate has expired since, but the token predates that");
        assertEquals(NOW.minus(2, ChronoUnit.DAYS).toString(), whenItWasValid.timestamp());
        assertEquals("TIMESTAMP_INVALID", verify(verifier(), withTokens(bb, tokenFor(bb, lapsed, NOW))).reason(),
                "a token dated after the unit's certificate expired cannot be genuine");
    }

    @Test
    void aTamperedTokenIsTimestampInvalid() throws Exception {
        SignedDocument bb = sign(plain());
        byte[] token = tokenFor(bb, unit, NOW);
        byte[] tampered = token.clone();
        tampered[tampered.length - 1] ^= 0x01;   // the last byte of the unit's own signature
        assertEquals("TIMESTAMP_INVALID", verify(verifier(), withTokens(bb, tampered)).reason());
        assertEquals("OK", verify(verifier(), withTokens(bb, token)).reason(), "control: the untouched token");
    }

    @Test
    void twoTokensOrAGarbageTokenAreTimestampInvalid() throws Exception {
        SignedDocument bb = sign(plain());
        byte[] token = tokenFor(bb, unit, NOW);
        assertEquals("TIMESTAMP_INVALID", verify(verifier(), withTokens(bb, token, token)).reason());
        byte[] notAToken = new ContentInfo(CMSObjectIdentifiers.data, new DEROctetString(new byte[] {1, 2, 3})).getEncoded(ASN1Encoding.DER);
        assertEquals("TIMESTAMP_INVALID", verify(verifier(), withTokens(bb, notAToken)).reason());
        assertEquals("OK", verify(verifier(), withTokens(bb, token)).reason(), "control: exactly one real token");
    }

    // ---------------------------------------------------------------------------------------------- verify: trust in the authority

    @Test
    void aTokenFromAnAuthorityNobodyTrustsIsIgnoredAndReportedAndGivesNoTrustedTime() throws Exception {
        SignedDocument stamped = sign(stamper());
        SignatureVerdict ignorant = verify(adapter(signer, CLOCK, null, TsaAnchor.NONE, off()), stamped);
        assertEquals("OK", ignorant.reason(), "the certificate is still good at the app clock");
        assertEquals("untrusted", ignorant.timestamp());
        // ... and being ignored means it buys nothing: once the certificate has expired the same signature is refused
        assertEquals("CERT_EXPIRED", verify(adapter(signer, TWO_MONTHS_LATER, null, TsaAnchor.NONE, off()), stamped).reason());
        assertEquals("OK", verify(adapter(signer, TWO_MONTHS_LATER, null, TsaAnchor.TSA_FOLDER, off()), stamped).reason(),
                "control: the same signature with the authority trusted");
    }

    @Test
    void aTimeStampUnitOfAnUnknownRootCannotForgeATrustedTime() throws Exception {
        TestPki.Ca stranger = TestPki.root("Stranger TSA Root", DECADE_AGO, DECADE_AHEAD);
        TestPki.Leaf strangerUnit = TestPki.timeStampingUnit(stranger, "Stranger TSA Unit", YEAR_AGO, YEAR_AHEAD);
        SignedDocument bb = sign(plain());
        SignedDocument forged = withTokens(bb, tokenFor(bb, strangerUnit, NOW.minus(1, ChronoUnit.DAYS)));
        SignatureVerdict verdict = verify(verifier(), forged);
        assertEquals("untrusted", verdict.timestamp());
        assertEquals("CERT_EXPIRED", verify(adapter(signer, TWO_MONTHS_LATER, null, TsaAnchor.TSA_FOLDER, off()), forged).reason(),
                "a self-made authority does not make an expired certificate valid");
    }

    @Test
    void aWeakTimeStampUnitKeyIsNotTrusted() throws Exception {
        TestPki.Leaf weak = unitWith(TestPki.rsa(1024), YEAR_AGO, YEAR_AHEAD, true, KeyPurposeId.id_kp_timeStamping);
        SignedDocument bb = sign(plain());
        assertEquals("untrusted", verify(verifier(), withTokens(bb, tokenFor(bb, weak, NOW))).timestamp());
        assertEquals(NOW.toString(), verify(verifier(), withTokens(bb, tokenFor(bb, unit, NOW))).timestamp(), "control: a 2048-bit unit");
    }

    @Test
    void aUnitPinnedInTheTsaFolderIsTrustedEvenWhenTheTokenCarriesNoCertificate() throws Exception {
        SignedDocument bb = sign(plain());
        byte[] bare = FakeTsaServer.tokenFor(signatureValue(bb), unit, NOW, TSPAlgorithms.SHA256, false);
        X509SignatureCapabilityAdapter pinned = adapter(signer, CLOCK, null, TsaAnchor.UNIT_PINNED, off());
        assertEquals(NOW.toString(), verify(pinned, withTokens(bb, bare)).timestamp());
        assertEquals("untrusted", verify(verifier(), withTokens(bb, bare)).timestamp(),
                "control: only the root is anchored and the token brings no certificate, so nothing can vouch for it");
    }

    @Test
    void theTsaFolderVouchesForTokensButNeverForASignersChain() throws Exception {
        TestPki.Leaf misplaced = TestPki.signer(tsaRoot, "Misplaced Signer", YEAR_AGO, YEAR_AHEAD);
        X509SignatureCapabilityAdapter inTsaFolder = adapter(misplaced, CLOCK, null, TsaAnchor.TSA_FOLDER, off());
        assertEquals("CERT_UNTRUSTED", verify(inTsaFolder, sign(inTsaFolder)).reason(),
                "a root that may only vouch for time stamps is not a root for signatures");
        X509SignatureCapabilityAdapter inGeneralFolder = adapter(misplaced, CLOCK, null, TsaAnchor.GENERAL_FOLDER, off());
        assertEquals("OK", verify(inGeneralFolder, sign(inGeneralFolder)).reason(), "control: the same root as a signer anchor");
    }

    @Test
    void aCertificateInTheTsaFolderAndInTheGeneralFolderIsRefusedAsAmbiguous() throws Exception {
        SignedDocument bb = sign(plain());
        SignatureException refused = assertThrows(SignatureException.class,
                () -> verify(adapter(signer, CLOCK, null, TsaAnchor.BOTH_FOLDERS, off()), bb));
        assertEquals("SIGNATURE_KEY_UNAVAILABLE", refused.code());
        assertEquals("OK", verify(adapter(signer, CLOCK, null, TsaAnchor.TSA_FOLDER, off()), bb).reason(), "control: one folder");
    }

    // ---------------------------------------------------------------------------------------------- verify: what a trusted time changes

    @Test
    void aCertificateThatExpiredAfterSigningStillVerifiesWithATrustedTimeAndNotWithout() throws Exception {
        SignedDocument stamped = sign(stamper());
        SignatureVerdict later = verify(adapter(signer, TWO_MONTHS_LATER, null, TsaAnchor.TSA_FOLDER, off()), stamped);
        assertEquals("OK", later.reason(), "the certificate expired 30 days after signing, the token proves it was good then");
        assertEquals(TRUSTED_TIME, later.timestamp());
        SignedDocument bb = sign(plain());
        assertEquals("CERT_EXPIRED", verify(adapter(signer, TWO_MONTHS_LATER, null, TsaAnchor.NONE, off()), bb).reason(),
                "control: without a token the same certificate is expired");
    }

    @Test
    void aStrippedTokenFallsBackToTheAppClockAndNothingMoreIsTrusted() throws Exception {
        SignedDocument stamped = sign(stamper());
        SignedDocument stripped = withTokens(stamped);
        assertEquals("OK", verify(verifier(), stripped).reason());
        assertEquals("", verify(verifier(), stripped).timestamp());
        assertEquals("CERT_EXPIRED", verify(adapter(signer, TWO_MONTHS_LATER, null, TsaAnchor.TSA_FOLDER, off()), stripped).reason(),
                "removing the token can only make a verdict stricter, never kinder");
    }

    @Test
    void aTokenCannotMakeACertificateValidBeforeItExisted() throws Exception {
        TestPki.Leaf young = signerWith(List.of(), NOW.minus(10, ChronoUnit.DAYS), YEAR_AHEAD);
        X509SignatureCapabilityAdapter adapter = adapter(young, CLOCK, null, TsaAnchor.TSA_FOLDER, off());
        SignedDocument bb = sign(adapter);
        assertEquals("CERT_NOT_YET_VALID", verify(adapter, withTokens(bb, tokenFor(bb, unit, NOW.minus(20, ChronoUnit.DAYS)))).reason());
        assertEquals("OK", verify(adapter, withTokens(bb, tokenFor(bb, unit, NOW.minus(5, ChronoUnit.DAYS)))).reason(),
                "control: a token dated after the certificate began");
    }

    @Test
    void anExternalSignatureCarryingATrustedTokenGetsTheTrustedTimeToo() throws Exception {
        SignedDocument bb = sign(plain());
        SignedDocument withToken = withTokens(bb, tokenFor(bb, unit, NOW.minus(1, ChronoUnit.DAYS)));
        SignedDocument external = SignedDocument.external(withToken.signature());
        SignatureVerdict verdict = verify(verifier(), external);
        assertEquals("OK", verdict.reason());
        assertEquals(NOW.minus(1, ChronoUnit.DAYS).toString(), verdict.timestamp());
        SignedDocument badToken = withTokens(bb, tokenFor(sign(plain()), unit, NOW));
        assertEquals("TIMESTAMP_INVALID", verify(verifier(), SignedDocument.external(badToken.signature())).reason());
    }

    // ---------------------------------------------------------------------------------------------- revocation against a trusted time

    private X509SignatureCapabilityAdapter revocationRig(TestPki.Leaf leaf, boolean withTrustedTime) throws IOException {
        return adapter(leaf, CLOCK, withTrustedTime ? tsa.url() : null, TsaAnchor.TSA_FOLDER, soft());
    }

    private TestPki.Leaf ocspSigner() {
        return signerWith(List.of(TestPki.ocspAddress(rootAuthority.ocspUrl())), YEAR_AGO, YEAR_AHEAD);
    }

    @Test
    void aRevocationAfterTheTrustedTimeLeavesTheSignatureValidAndSaysSo() throws Exception {
        tsa.genTime = NOW.minus(2, ChronoUnit.HOURS);
        TestPki.Leaf leaf = ocspSigner();
        X509SignatureCapabilityAdapter adapter = revocationRig(leaf, true);
        SignedDocument stamped = sign(adapter);
        assertEquals("good", verify(adapter, stamped).revocation(), "control: not revoked yet");
        rootAuthority.revoke(leaf.cert(), NOW.minus(1, ChronoUnit.HOURS), CRLReason.cessationOfOperation);
        SignatureVerdict verdict = verify(adapter, stamped);
        assertEquals("OK", verdict.reason());
        assertEquals("revoked-after-signing", verdict.revocation());
        assertEquals(NOW.minus(2, ChronoUnit.HOURS).toString(), verdict.timestamp());
    }

    @Test
    void aRevocationAtOrBeforeTheTrustedTimeRefusesTheSignature() throws Exception {
        tsa.genTime = NOW.minus(2, ChronoUnit.HOURS);
        TestPki.Leaf leaf = ocspSigner();
        X509SignatureCapabilityAdapter adapter = revocationRig(leaf, true);
        SignedDocument stamped = sign(adapter);
        rootAuthority.revoke(leaf.cert(), NOW.minus(3, ChronoUnit.HOURS), CRLReason.cessationOfOperation);
        assertEquals("CERT_REVOKED", verify(adapter, stamped).reason());
        rootAuthority.revoke(leaf.cert(), NOW.minus(2, ChronoUnit.HOURS), CRLReason.cessationOfOperation);
        assertEquals("CERT_REVOKED", verify(adapter, stamped).reason(), "revoked at the very instant of the token is not 'after'");
        rootAuthority.revoke(leaf.cert(), NOW.minus(1, ChronoUnit.HOURS), CRLReason.cessationOfOperation);
        assertEquals("OK", verify(adapter, stamped).reason(), "control: one hour after the token it is");
    }

    @Test
    void aKeyCompromiseIsNeverExcusedByATrustedTime() throws Exception {
        tsa.genTime = NOW.minus(2, ChronoUnit.HOURS);
        TestPki.Leaf leaf = ocspSigner();
        X509SignatureCapabilityAdapter adapter = revocationRig(leaf, true);
        SignedDocument stamped = sign(adapter);
        rootAuthority.revoke(leaf.cert(), NOW.minus(1, ChronoUnit.HOURS), CRLReason.cessationOfOperation);
        assertEquals("OK", verify(adapter, stamped).reason(), "control: the same date with another reason");
        rootAuthority.revoke(leaf.cert(), NOW.minus(1, ChronoUnit.HOURS), CRLReason.keyCompromise);
        assertEquals("CERT_REVOKED", verify(adapter, stamped).reason());
        rootAuthority.revoke(leaf.cert(), NOW.minus(1, ChronoUnit.HOURS), CRLReason.cACompromise);
        assertEquals("CERT_REVOKED", verify(adapter, stamped).reason());
    }

    @Test
    void anAnswerThatCannotBeHadOutranksARevocationAfterSigning() throws Exception {
        tsa.genTime = NOW.minus(2, ChronoUnit.HOURS);
        TestPki.Leaf deep = TestPki.leaf(ica, "Stamp Test Deep Signer", TestPki.ec(), YEAR_AGO, YEAR_AHEAD,
                new KeyUsage(KeyUsage.digitalSignature), new KeyPurposeId[] {KeyPurposeId.id_kp_emailProtection},
                List.of(TestPki.ocspAddress(icaAuthority.ocspUrl())));
        X509SignatureCapabilityAdapter lenient = adapter(deep, CLOCK, tsa.url(), TsaAnchor.TSA_FOLDER, soft());
        SignedDocument stamped = sign(lenient);
        icaAuthority.revoke(deep.cert(), NOW.minus(1, ChronoUnit.HOURS), CRLReason.cessationOfOperation);
        SignatureVerdict verdict = verify(lenient, stamped);
        assertEquals("OK", verdict.reason());
        assertEquals("unknown", verdict.revocation(), "nobody can be asked about the intermediate: that outranks 'revoked after signing'");
        assertEquals("REVOCATION_UNKNOWN", verify(adapter(deep, CLOCK, tsa.url(), TsaAnchor.TSA_FOLDER, hard()), stamped).reason(),
                "and under a hard policy that is no verdict");
        icaAuthority.forgetRevocations();
        assertEquals("unknown", verify(lenient, stamped).revocation(), "control: the same without the revocation");
    }

    @Test
    void withoutATrustedTimeAnyRevocationRefusesTheSignature() throws Exception {
        TestPki.Leaf leaf = ocspSigner();
        X509SignatureCapabilityAdapter adapter = revocationRig(leaf, false);
        SignedDocument bb = sign(adapter);
        rootAuthority.revoke(leaf.cert(), NOW.minus(1, ChronoUnit.HOURS), CRLReason.cessationOfOperation);
        assertEquals("CERT_REVOKED", verify(adapter, bb).reason());
        rootAuthority.forgetRevocations();
        assertEquals("OK", verify(adapter, bb).reason(), "control: not revoked");
    }

    @Test
    void theRevocationDateAndReasonAlsoComeOutOfACrl() throws Exception {
        tsa.genTime = NOW.minus(2, ChronoUnit.HOURS);
        TestPki.Leaf leaf = signerWith(List.of(TestPki.crlAddress(rootAuthority.crlUrl())), YEAR_AGO, YEAR_AHEAD);
        X509SignatureCapabilityAdapter adapter = revocationRig(leaf, true);
        SignedDocument stamped = sign(adapter);
        rootAuthority.revoke(leaf.cert(), NOW.minus(1, ChronoUnit.HOURS), CRLReason.cessationOfOperation);
        assertEquals("revoked-after-signing", verify(adapter, stamped).revocation());
        rootAuthority.revoke(leaf.cert(), NOW.minus(3, ChronoUnit.HOURS), CRLReason.cessationOfOperation);
        assertEquals("CERT_REVOKED", verify(adapter, stamped).reason());
        rootAuthority.revoke(leaf.cert(), NOW.minus(1, ChronoUnit.HOURS), CRLReason.keyCompromise);
        assertEquals("CERT_REVOKED", verify(adapter, stamped).reason());
    }

    // ---------------------------------------------------------------------------------------------- a verifier that is not ours

    @Test
    void openSslStillAcceptsTheCmsOnceTheTokenIsAttachedAndRefusesAChangedFile() throws Exception {
        assumeTrue(opensslAvailable(), "openssl is not on the PATH");
        byte[] pdf = "%PDF-1.4\n1 0 obj << /Type /Catalog >> endobj\n%%EOF\n".getBytes(StandardCharsets.US_ASCII);
        Map<String, Object> document = Map.of("filename", "a.pdf", "contentType", "application/pdf",
                "contentBase64", Base64.getEncoder().encodeToString(pdf));
        SignedDocument stamped = stamper().sign(new SignatureRequest(document, "alice", "alice", "t1"));
        assertEquals("CAdES-B-T/ECDSA-SHA256", stamped.algorithm());
        Path work = Files.createDirectories(dir.resolve("openssl"));
        Files.write(work.resolve("doc.bin"), pdf);
        Files.write(work.resolve("doc.p7s"), Base64.getDecoder().decode(stamped.signature()));
        assertEquals(0, openssl(work, "cms", "-verify", "-binary", "-inform", "DER", "-in", "doc.p7s", "-content", "doc.bin",
                "-noverify", "-out", "out.bin"), "openssl must accept the B-T signature");
        byte[] changed = pdf.clone();
        changed[12] ^= 0x01;
        Files.write(work.resolve("changed.bin"), changed);
        assertTrue(openssl(work, "cms", "-verify", "-binary", "-inform", "DER", "-in", "doc.p7s", "-content", "changed.bin",
                "-noverify", "-out", "out2.bin") != 0, "openssl must refuse a changed file");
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
        java.util.List<String> command = new java.util.ArrayList<>();
        command.add("openssl");
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(work.toFile()).redirectErrorStream(true).start();
        byte[] output = process.getInputStream().readAllBytes();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "openssl hung");
        System.out.println("openssl " + String.join(" ", args) + " -> " + process.exitValue() + " " + new String(output, StandardCharsets.UTF_8).trim());
        return process.exitValue();
    }
}
