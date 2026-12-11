package com.npdev.adapters.signature.x509;

import com.npdev.kernel.ports.SignatureRequest;
import com.npdev.kernel.ports.SignatureVerdict;
import com.npdev.kernel.ports.SignedDocument;

import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-384 slice 2: revocation. A real HTTP responder on the loopback interface stands in for the CA; every "this is refused" is
 * paired with the same call coming back good, so a refusal cannot hide behind the wrong cause.
 */
class X509RevocationTest {

    private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Instant DECADE_AGO = NOW.minus(3650, ChronoUnit.DAYS);
    private static final Instant DECADE_AHEAD = NOW.plus(3650, ChronoUnit.DAYS);
    private static final Instant YEAR_AGO = NOW.minus(365, ChronoUnit.DAYS);
    private static final Instant YEAR_AHEAD = NOW.plus(365, ChronoUnit.DAYS);
    private static final String PASSWORD = "s3cret pass";

    private static FakeRevocationServer server;
    private static FakeRevocationServer.Authority rootAuthority;
    private static FakeRevocationServer.Authority icaAuthority;
    private static TestPki.Ca root;
    private static TestPki.Ca ica;
    private static KeyPair strangerKeys;

    @TempDir
    Path dir;

    @BeforeAll
    static void authorities() throws IOException {
        server = new FakeRevocationServer(NOW);
        root = TestPki.root("Revocation Test Root", DECADE_AGO, DECADE_AHEAD);
        rootAuthority = server.authority(root, "root");
        ica = TestPki.intermediate(root, "Revocation Test ICA", DECADE_AGO, DECADE_AHEAD,
                List.of(TestPki.ocspAddress(rootAuthority.ocspUrl()), TestPki.crlAddress(rootAuthority.crlUrl())));
        icaAuthority = server.authority(ica, "ica");
        strangerKeys = TestPki.rsa(2048);
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    @BeforeEach
    void healthy() {
        rootAuthority.reset();
        icaAuthority.reset();
    }

    // ---------------------------------------------------------------------------------------------- fixtures

    private static RevocationSettings soft() {
        return RevocationSettings.defaults().withTimeout(Duration.ofMillis(1500)).withMaxResponseBytes(1024 * 1024);
    }

    private static RevocationSettings hard() {
        return soft().withMode(RevocationSettings.Mode.HARD);
    }

    private static TestPki.Leaf leaf(List<Extension> addresses) {
        return TestPki.leaf(ica, "Revocation Leaf", TestPki.ec(), YEAR_AGO, YEAR_AHEAD, new KeyUsage(KeyUsage.digitalSignature),
                new KeyPurposeId[] {KeyPurposeId.id_kp_emailProtection}, addresses);
    }

    private static TestPki.Leaf ocspLeaf() {
        return leaf(List.of(TestPki.ocspAddress(icaAuthority.ocspUrl())));
    }

    private static TestPki.Leaf crlLeaf() {
        return leaf(List.of(TestPki.crlAddress(icaAuthority.crlUrl())));
    }

    private static TestPki.Leaf bothLeaf() {
        return leaf(List.of(TestPki.ocspAddress(icaAuthority.ocspUrl()), TestPki.crlAddress(icaAuthority.crlUrl())));
    }

    private X509SignatureCapabilityAdapter adapter(TestPki.Leaf leaf, RevocationSettings revocation, Clock clock) throws IOException {
        TestPki.writePfx(dir.resolve("certificate.pfx"), PASSWORD, leaf);
        Files.writeString(dir.resolve("certificate.pass"), PASSWORD);
        Files.createDirectories(dir.resolve("trust"));
        TestPki.writePem(dir.resolve("trust").resolve("anchor.crt"), root.cert());
        return new X509SignatureCapabilityAdapter(new X509Settings(
                dir.resolve("certificate.pfx"), dir.resolve("certificate.pass"), null, dir.resolve("trust"), revocation), clock);
    }

    private static SignedDocument sign(X509SignatureCapabilityAdapter adapter) {
        return adapter.sign(new SignatureRequest("pay 100", "alice", "alice", "t1"));
    }

    private static SignatureVerdict verify(X509SignatureCapabilityAdapter adapter, SignedDocument signed) {
        return adapter.verify("pay 100", signed, "t1");
    }

    private static int hits() {
        return rootAuthority.ocspHits.get() + rootAuthority.crlHits.get() + icaAuthority.ocspHits.get() + icaAuthority.crlHits.get();
    }

    // ---------------------------------------------------------------------------------------------- OCSP

    @Test
    void goodAnswersFromBothAuthoritiesGiveAValidVerdictThatSaysSo() throws Exception {
        X509SignatureCapabilityAdapter adapter = adapter(ocspLeaf(), soft(), CLOCK);
        SignatureVerdict verdict = verify(adapter, sign(adapter));
        assertEquals("OK", verdict.reason());
        assertTrue(verdict.valid());
        assertEquals("good", verdict.revocation());
        assertEquals("good", verdict.toMap().get("revocation"));
        assertEquals("ADVANCED", verdict.level(), "a good answer leaves the level in place (slice 4)");
        assertFalse(verdict.certSubject().isEmpty());
        assertTrue(icaAuthority.ocspHits.get() > 0, "the leaf was asked about");
        assertTrue(rootAuthority.ocspHits.get() > 0, "the intermediate was asked about too");
    }

    @Test
    void aRevokedLeafIsCertRevoked() throws Exception {
        TestPki.Leaf leaf = ocspLeaf();
        X509SignatureCapabilityAdapter adapter = adapter(leaf, soft(), CLOCK);
        SignedDocument signed = sign(adapter);
        assertEquals("OK", verify(adapter, signed).reason(), "control: not revoked yet");
        icaAuthority.revoke(leaf.cert());
        SignatureVerdict verdict = verify(adapter, signed);
        assertFalse(verdict.valid());
        assertEquals("CERT_REVOKED", verdict.reason());
        assertEquals("", verdict.level(), "a revoked certificate is given no level");
        assertEquals("", verdict.certSubject());
    }

    @Test
    void aRevokedIntermediateRevokesEverythingBelowIt() throws Exception {
        X509SignatureCapabilityAdapter adapter = adapter(ocspLeaf(), soft(), CLOCK);
        SignedDocument signed = sign(adapter);
        assertEquals("OK", verify(adapter, signed).reason(), "control");
        rootAuthority.revoke(ica.cert());
        assertEquals("CERT_REVOKED", verify(adapter, signed).reason());
    }

    @Test
    void withRevocationOffNothingIsAskedAndARevokedCertificateStillPasses() throws Exception {
        TestPki.Leaf leaf = ocspLeaf();
        icaAuthority.revoke(leaf.cert());
        X509SignatureCapabilityAdapter off = adapter(leaf, soft().withMode(RevocationSettings.Mode.OFF), CLOCK);
        SignatureVerdict verdict = verify(off, sign(off));
        assertEquals("OK", verdict.reason());
        assertEquals("", verdict.revocation());
        assertFalse(verdict.toMap().containsKey("revocation"));
        assertEquals(0, hits(), "off never touches the network");
        X509SignatureCapabilityAdapter on = adapter(leaf, soft(), CLOCK);
        assertEquals("CERT_REVOKED", verify(on, sign(on)).reason(), "control: the same certificate with revocation on");
    }

    @Test
    void whenTheResponderIsDownSoftWarnsAndHardRefuses() throws Exception {
        TestPki.Leaf leaf = ocspLeaf();
        icaAuthority.ocsp = FakeRevocationServer.Behaviour.DOWN;
        X509SignatureCapabilityAdapter softAdapter = adapter(leaf, soft(), CLOCK);
        SignatureVerdict softVerdict = verify(softAdapter, sign(softAdapter));
        assertTrue(softVerdict.valid());
        assertEquals("unknown", softVerdict.revocation());
        assertEquals("ADVANCED", softVerdict.level());

        X509SignatureCapabilityAdapter hardAdapter = adapter(leaf, hard(), CLOCK);
        SignatureVerdict hardVerdict = verify(hardAdapter, sign(hardAdapter));
        assertFalse(hardVerdict.valid());
        assertEquals("REVOCATION_UNKNOWN", hardVerdict.reason());
        assertEquals("", hardVerdict.level());

        icaAuthority.ocsp = FakeRevocationServer.Behaviour.NORMAL;
        SignatureVerdict recovered = verify(hardAdapter, sign(hardAdapter));
        assertEquals("OK", recovered.reason(), "control: hard accepts the same certificate once the responder answers");
        assertEquals("good", recovered.revocation());
    }

    @Test
    void aCertificateTheResponderDoesNotKnowIsNoAnswer() throws Exception {
        TestPki.Leaf leaf = ocspLeaf();
        icaAuthority.declareUnknown(leaf.cert());
        X509SignatureCapabilityAdapter softAdapter = adapter(leaf, soft(), CLOCK);
        assertEquals("unknown", verify(softAdapter, sign(softAdapter)).revocation());
        X509SignatureCapabilityAdapter hardAdapter = adapter(leaf, hard(), CLOCK);
        assertEquals("REVOCATION_UNKNOWN", verify(hardAdapter, sign(hardAdapter)).reason());
        icaAuthority.forgetRevocations();
        assertEquals("OK", verify(hardAdapter, sign(hardAdapter)).reason(), "control: once it knows the certificate");
    }

    @Test
    void anAnswerSignedByAStrangerCannotRevokeAndCannotClear() throws Exception {
        TestPki.Leaf leaf = ocspLeaf();
        icaAuthority.revoke(leaf.cert());
        icaAuthority.ocspSigner = strangerKeys;
        X509SignatureCapabilityAdapter adapter = adapter(leaf, soft(), CLOCK);
        SignatureVerdict forged = verify(adapter, sign(adapter));
        assertEquals("OK", forged.reason(), "a forged 'revoked' is not believed (soft): it is no answer");
        assertEquals("unknown", forged.revocation());
        icaAuthority.ocspSigner = null;
        assertEquals("CERT_REVOKED", verify(adapter, sign(adapter)).reason(), "control: the issuer's own answer is believed");
    }

    @Test
    void anAnswerAboutAnotherCertificateIsIgnored() throws Exception {
        TestPki.Leaf leaf = ocspLeaf();
        icaAuthority.revoke(leaf.cert());
        icaAuthority.answerForAnotherSerial = true;
        X509SignatureCapabilityAdapter adapter = adapter(leaf, soft(), CLOCK);
        assertEquals("unknown", verify(adapter, sign(adapter)).revocation());
        icaAuthority.answerForAnotherSerial = false;
        assertEquals("CERT_REVOKED", verify(adapter, sign(adapter)).reason(), "control");
    }

    @Test
    void aStaleAnswerIsNoAnswer() throws Exception {
        TestPki.Leaf leaf = ocspLeaf();
        icaAuthority.ocspStartsBefore = Duration.ofDays(3);
        icaAuthority.ocspValidFor = Duration.ofDays(1);       // nextUpdate two days ago
        X509SignatureCapabilityAdapter adapter = adapter(leaf, hard(), CLOCK);
        assertEquals("REVOCATION_UNKNOWN", verify(adapter, sign(adapter)).reason());
        icaAuthority.ocspStartsBefore = Duration.ofHours(1);
        assertEquals("OK", verify(adapter, sign(adapter)).reason(), "control: a fresh answer");
    }

    @Test
    void aResponderCertificateTheIssuerSignedForOcspIsAccepted() throws Exception {
        TestPki.Leaf leaf = ocspLeaf();
        icaAuthority.revoke(leaf.cert());
        KeyPair responderKeys = TestPki.rsa(2048);
        TestPki.Leaf responder = TestPki.leaf(ica, "ICA OCSP Responder", responderKeys, YEAR_AGO, YEAR_AHEAD,
                new KeyUsage(KeyUsage.digitalSignature), new KeyPurposeId[] {KeyPurposeId.id_kp_OCSPSigning});
        icaAuthority.ocspSigner = responderKeys;
        icaAuthority.ocspCertificates = List.of(responder.cert());
        X509SignatureCapabilityAdapter adapter = adapter(leaf, soft(), CLOCK);
        assertEquals("CERT_REVOKED", verify(adapter, sign(adapter)).reason(), "the delegated answer is believed");
    }

    @Test
    void aResponderCertificateThatMayNotSignOcspOrWasIssuedByAnotherCaIsRefused() throws Exception {
        TestPki.Leaf leaf = ocspLeaf();
        icaAuthority.revoke(leaf.cert());
        KeyPair responderKeys = TestPki.rsa(2048);
        TestPki.Leaf noOcspPurpose = TestPki.leaf(ica, "Responder Without The Purpose", responderKeys, YEAR_AGO, YEAR_AHEAD,
                new KeyUsage(KeyUsage.digitalSignature), new KeyPurposeId[] {KeyPurposeId.id_kp_emailProtection});
        TestPki.Leaf issuedByRoot = TestPki.leaf(root, "Responder From Another CA", responderKeys, YEAR_AGO, YEAR_AHEAD,
                new KeyUsage(KeyUsage.digitalSignature), new KeyPurposeId[] {KeyPurposeId.id_kp_OCSPSigning});
        X509SignatureCapabilityAdapter adapter = adapter(leaf, soft(), CLOCK);
        SignedDocument signed = sign(adapter);
        icaAuthority.ocspSigner = responderKeys;
        for (TestPki.Leaf responder : List.of(noOcspPurpose, issuedByRoot)) {
            icaAuthority.ocspCertificates = List.of(responder.cert());
            SignatureVerdict verdict = verify(adapter, signed);
            assertEquals("OK", verdict.reason(), responder.cert().getSubjectX500Principal().getName());
            assertEquals("unknown", verdict.revocation(), responder.cert().getSubjectX500Principal().getName());
        }
        icaAuthority.ocspSigner = null;
        icaAuthority.ocspCertificates = null;
        assertEquals("CERT_REVOKED", verify(adapter, signed).reason(), "control: the issuer itself");
    }

    // ---------------------------------------------------------------------------------------------- CRL

    @Test
    void aCrlAnswersWhenThereIsNoOcspAddress() throws Exception {
        TestPki.Leaf leaf = crlLeaf();
        X509SignatureCapabilityAdapter adapter = adapter(leaf, hard(), CLOCK);
        SignedDocument signed = sign(adapter);
        SignatureVerdict good = verify(adapter, signed);
        assertEquals("OK", good.reason());
        assertEquals("good", good.revocation());
        assertTrue(icaAuthority.crlHits.get() > 0);
        assertEquals(0, icaAuthority.ocspHits.get());
        icaAuthority.revoke(leaf.cert());
        assertEquals("CERT_REVOKED", verify(adapter, signed).reason());
    }

    @Test
    void aCrlSignedByAStrangerOrStaleOrOfTheWrongKindIsNoAnswer() throws Exception {
        TestPki.Leaf leaf = crlLeaf();
        icaAuthority.revoke(leaf.cert());
        X509SignatureCapabilityAdapter adapter = adapter(leaf, soft(), CLOCK);
        SignedDocument signed = sign(adapter);
        assertEquals("CERT_REVOKED", verify(adapter, signed).reason(), "control: the genuine CRL revokes it");

        icaAuthority.crlSigner = strangerKeys;
        assertEquals("unknown", verify(adapter, signed).revocation(), "a stranger's CRL");
        icaAuthority.crlSigner = null;

        icaAuthority.crlStartsBefore = Duration.ofDays(3);
        icaAuthority.crlValidFor = Duration.ofDays(1);
        assertEquals("unknown", verify(adapter, signed).revocation(), "a stale CRL");
        icaAuthority.crlStartsBefore = Duration.ofHours(1);

        icaAuthority.crlWithDeltaIndicator = true;
        assertEquals("unknown", verify(adapter, signed).revocation(), "a delta CRL is not a complete list");
        icaAuthority.crlWithDeltaIndicator = false;
        assertEquals("CERT_REVOKED", verify(adapter, signed).reason(), "control again");
    }

    @Test
    void whenOcspGivesNothingTheCrlIsAsked() throws Exception {
        TestPki.Leaf leaf = bothLeaf();
        icaAuthority.revoke(leaf.cert());
        X509SignatureCapabilityAdapter adapter = adapter(leaf, hard(), CLOCK);
        SignedDocument signed = sign(adapter);
        for (FakeRevocationServer.Behaviour broken : List.of(
                FakeRevocationServer.Behaviour.DOWN, FakeRevocationServer.Behaviour.GARBAGE)) {
            icaAuthority.ocsp = broken;
            assertEquals("CERT_REVOKED", verify(adapter, signed).reason(), "OCSP " + broken);
        }
        assertTrue(icaAuthority.crlHits.get() > 0);
    }

    // ---------------------------------------------------------------------------------------------- the cache

    private static void bothRespondersDown() {
        icaAuthority.ocsp = FakeRevocationServer.Behaviour.DOWN;
        rootAuthority.ocsp = FakeRevocationServer.Behaviour.DOWN;
    }

    private static Clock later(Duration by) {
        return Clock.fixed(NOW.plus(by), ZoneOffset.UTC);
    }

    @Test
    void aKeptAnswerSparesTheNetworkUntilItsOwnNextUpdate() throws Exception {
        TestPki.Leaf leaf = ocspLeaf();
        icaAuthority.ocspValidFor = Duration.ofHours(3);       // thisUpdate = NOW - 1 h, so nextUpdate = NOW + 2 h
        rootAuthority.ocspValidFor = Duration.ofHours(3);
        RevocationSettings withCache = soft().withCacheDir(dir.resolve("cache"));
        X509SignatureCapabilityAdapter adapter = adapter(leaf, withCache, CLOCK);
        SignedDocument signed = sign(adapter);
        assertEquals("good", verify(adapter, signed).revocation());
        int afterFirst = hits();
        assertTrue(afterFirst > 0);

        bothRespondersDown();
        assertEquals("good", verify(adapter, signed).revocation(), "served from the kept answer with the responders down");
        assertEquals(afterFirst, hits(), "no request was made");
        assertEquals("good", verify(adapter(leaf, withCache, later(Duration.ofHours(1))), signed).revocation(),
                "control: still inside nextUpdate an hour later");
        assertEquals("unknown", verify(adapter(leaf, withCache, later(Duration.ofHours(3))), signed).revocation(),
                "past the answer's own nextUpdate it is not used");
    }

    @Test
    void aKeptAnswerIsNotTrustedPastTheCacheAgeLimitWhateverItSays() throws Exception {
        TestPki.Leaf leaf = ocspLeaf();
        icaAuthority.ocspValidFor = Duration.ofDays(30);       // the answer itself would stay valid for a month
        rootAuthority.ocspValidFor = Duration.ofDays(30);
        RevocationSettings withCache = soft().withCacheDir(dir.resolve("cache"));
        X509SignatureCapabilityAdapter adapter = adapter(leaf, withCache, CLOCK);
        SignedDocument signed = sign(adapter);
        assertEquals("good", verify(adapter, signed).revocation());

        bothRespondersDown();
        assertEquals("good", verify(adapter(leaf, withCache, later(Duration.ofHours(23))), signed).revocation(), "control: 23 h old");
        assertEquals("unknown", verify(adapter(leaf, withCache, later(Duration.ofHours(25))), signed).revocation(), "25 h old: asked again");
    }

    @Test
    void aKeptRevocationStaysKnownWhenTheResponderGoesAway() throws Exception {
        TestPki.Leaf leaf = ocspLeaf();
        RevocationSettings withCache = soft().withCacheDir(dir.resolve("cache"));
        X509SignatureCapabilityAdapter adapter = adapter(leaf, withCache, CLOCK);
        SignedDocument signed = sign(adapter);
        icaAuthority.revoke(leaf.cert());
        assertEquals("CERT_REVOKED", verify(adapter, signed).reason());
        icaAuthority.ocsp = FakeRevocationServer.Behaviour.DOWN;
        assertEquals("CERT_REVOKED", verify(adapter, signed).reason(), "a revocation is not forgotten when the responder is unreachable");
    }

    @Test
    void aTamperedKeptAnswerIsNotBelieved() throws Exception {
        TestPki.Leaf leaf = ocspLeaf();
        RevocationSettings withCache = soft().withCacheDir(dir.resolve("cache"));
        X509SignatureCapabilityAdapter adapter = adapter(leaf, withCache, CLOCK);
        SignedDocument signed = sign(adapter);
        assertEquals("good", verify(adapter, signed).revocation(), "control: the answers are kept");
        icaAuthority.ocsp = FakeRevocationServer.Behaviour.DOWN;
        rootAuthority.ocsp = FakeRevocationServer.Behaviour.DOWN;
        assertEquals("good", verify(adapter, signed).revocation(), "control: and used");

        try (Stream<Path> files = Files.list(dir.resolve("cache"))) {
            for (Path file : files.toList()) {
                byte[] bytes = Files.readAllBytes(file);
                bytes[bytes.length - 3] ^= 0x55;       // inside the signed answer
                Files.write(file, bytes);
            }
        }
        assertEquals("unknown", verify(adapter, signed).revocation(), "edited bytes fail the signature check and count for nothing");
    }

    // ---------------------------------------------------------------------------------------------- hostile or broken servers

    @Test
    void aResponderThatHangsCostsOneTimeoutNotTheCall() throws Exception {
        TestPki.Leaf leaf = ocspLeaf();
        icaAuthority.ocsp = FakeRevocationServer.Behaviour.HANG;
        X509SignatureCapabilityAdapter adapter = adapter(leaf, soft().withTimeout(Duration.ofMillis(400)), CLOCK);
        SignedDocument signed = sign(adapter);
        long started = System.nanoTime();
        SignatureVerdict verdict = verify(adapter, signed);
        long millis = Duration.ofNanos(System.nanoTime() - started).toMillis();
        assertEquals("unknown", verdict.revocation());
        assertTrue(millis < 4000, "took " + millis + " ms");
    }

    @Test
    void anEnormousAnswerIsNotReadToTheEnd() throws Exception {
        TestPki.Leaf leaf = ocspLeaf();
        icaAuthority.ocsp = FakeRevocationServer.Behaviour.HUGE;
        X509SignatureCapabilityAdapter adapter = adapter(leaf, hard(), CLOCK);
        assertEquals("REVOCATION_UNKNOWN", verify(adapter, sign(adapter)).reason());
        icaAuthority.ocsp = FakeRevocationServer.Behaviour.NORMAL;
        assertEquals("OK", verify(adapter, sign(adapter)).reason(), "control");
    }

    @Test
    void aRedirectIsNotFollowed() throws Exception {
        TestPki.Leaf leaf = ocspLeaf();
        icaAuthority.ocsp = FakeRevocationServer.Behaviour.REDIRECT;
        X509SignatureCapabilityAdapter adapter = adapter(leaf, hard(), CLOCK);
        assertEquals("REVOCATION_UNKNOWN", verify(adapter, sign(adapter)).reason());
    }

    @Test
    void aCertificateAddressThatIsNotHttpIsNeverOpened() throws Exception {
        TestPki.Leaf strange = leaf(List.of(
                TestPki.ocspAddress("ldap://127.0.0.1/cn=ocsp"),
                TestPki.crlAddress("file:///etc/passwd")));
        X509SignatureCapabilityAdapter adapter = adapter(strange, hard(), CLOCK);
        assertEquals("REVOCATION_UNKNOWN", verify(adapter, sign(adapter)).reason());
        TestPki.Leaf normal = ocspLeaf();
        X509SignatureCapabilityAdapter control = adapter(normal, hard(), CLOCK);
        assertEquals("OK", verify(control, sign(control)).reason(), "control: an http address is used");
    }

    // ---------------------------------------------------------------------------------------------- scope and settings

    @Test
    void theTrustAnchorItselfIsNeverCheckedSoAnAppTrustingItsOwnCertificateStaysValidUnderHard() throws Exception {
        TestPki.Leaf mine = TestPki.selfSigned("My Own Dev Certificate", YEAR_AGO, YEAR_AHEAD);
        TestPki.writePfx(dir.resolve("certificate.pfx"), PASSWORD, mine);
        Files.writeString(dir.resolve("certificate.pass"), PASSWORD);
        X509SignatureCapabilityAdapter adapter = new X509SignatureCapabilityAdapter(new X509Settings(
                dir.resolve("certificate.pfx"), dir.resolve("certificate.pass"), null, dir.resolve("trust"), hard()), CLOCK);
        SignatureVerdict verdict = verify(adapter, sign(adapter));
        assertEquals("OK", verdict.reason());
        assertEquals("not-applicable", verdict.revocation());
        assertEquals(0, hits());
    }

    @Test
    void theModeIsParsedStrictlyWithSoftAsTheDefault() {
        assertEquals(RevocationSettings.Mode.SOFT, RevocationSettings.Mode.parse(null));
        assertEquals(RevocationSettings.Mode.SOFT, RevocationSettings.Mode.parse("  "));
        assertEquals(RevocationSettings.Mode.SOFT, RevocationSettings.Mode.parse("soft"));
        assertEquals(RevocationSettings.Mode.HARD, RevocationSettings.Mode.parse(" HARD "));
        assertEquals(RevocationSettings.Mode.OFF, RevocationSettings.Mode.parse("off"));
        assertThrows(IllegalArgumentException.class, () -> RevocationSettings.Mode.parse("strict"));
        assertThrows(IllegalArgumentException.class, () -> RevocationSettings.defaults().withTimeout(Duration.ZERO));
    }
}
