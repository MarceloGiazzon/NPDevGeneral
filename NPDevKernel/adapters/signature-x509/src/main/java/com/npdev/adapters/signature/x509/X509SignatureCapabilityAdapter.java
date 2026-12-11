package com.npdev.adapters.signature.x509;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityErrorKind;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ports.CapabilityAdapter;
import com.npdev.kernel.ports.SignatureCapability;
import com.npdev.kernel.ports.SignatureDocuments;
import com.npdev.kernel.ports.SignatureException;
import com.npdev.kernel.ports.SignaturePayload;
import com.npdev.kernel.ports.SignatureRequest;
import com.npdev.kernel.ports.SignatureVerdict;
import com.npdev.kernel.ports.SignedDocument;

import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The certificate-based {@code signature} adapter (REG-384): signs a document with the private key of an X.509
 * certificate kept in a PKCS#12 file and verifies a signature against a directory of trust anchors. It implements the SAME
 * port as {@code signature-inproc}, so an app changes {@code "adapter":"signature-inproc"} to {@code "adapter":"signature-x509"}
 * and nothing else.
 *
 * <ul>
 *   <li>{@code sign} returns the detached signature map ({@link SignedDocument#toMap()}); {@code signature} is the Base64
 *       of a DER CAdES-B-B CMS (see {@link Cades}), {@code algorithm} is {@code CAdES-B-B/RSA-SHA256} or
 *       {@code CAdES-B-B/ECDSA-SHA256}, {@code keyId} the first 16 hex characters of the certificate's SHA-256 fingerprint.
 *       For {@code kind=bytes} the CMS covers the real bytes (a rendered PDF), so another verifier can check the file.</li>
 *   <li>{@code verify} returns the verdict map: a changed document, an altered record, an untrusted, expired or unfit
 *       certificate is {@code valid:false} with a reason, never an error. Reasons are checked in this order: algorithm,
 *       digest, the CMS and its envelope, tenant, the certificate's validity and key usage, then trust. A VALID verdict also
 *       names the signer certificate's subject ({@code certSubject}) and a {@code level} (see {@link SignatureLevels}).</li>
 *   <li>{@code verify} also takes a signature somebody else made (slice 4): the record {@code {algorithm:"CMS-DETACHED",
 *       signature:<Base64 or PEM of the .p7s>}} checked against the real bytes of the document, with no NPDev envelope.</li>
 *   <li>A PDF (slice 5: a document map whose {@code contentType} is {@code application/pdf}, with {@code npdev.signature.pdf} at
 *       its default {@code pades}) is signed INTO the file, see {@link Pades}: {@code algorithm} is {@code PAdES-B-B/...} or, with a
 *       time stamp authority, {@code PAdES-B-T/...}, the signed PDF comes back as the record's {@code artifact}, and
 *       {@code digest} is the SHA-256 of the bytes the signature covers. {@code verify} takes that signed PDF as its document.
 *       {@code npdev.signature.pdf=detached} gives the slice 1-4 form back (a detached CMS over the PDF's bytes). A PDF somebody
 *       else signed is verified with {@code {algorithm:"PAdES-EMBEDDED"}} ({@link SignedDocument#EXTERNAL_PADES}). One signature
 *       per PDF: an already signed, encrypted or later-modified file is refused, not guessed at.</li>
 * </ul>
 *
 * Failures of the environment are exceptions, as in the Ed25519 adapter: {@code SIGNATURE_KEY_UNAVAILABLE} (no
 * file, no password, a wrong password, a corrupt file), {@code SIGNATURE_CERT_UNUSABLE} (the certificate may not sign
 * now: expired, not yet valid, not a signing key, too weak).
 *
 * <p><b>What this proves, and what it does not.</b> The holder of the certificate's private key signed exactly this content
 * for this signer label; the certificate chains to an anchor you chose. The signing time is the app clock's, NOT a trusted
 * time: a certificate that expires after signing makes the verdict {@code CERT_EXPIRED}. Revocation is asked at verify time
 * ({@link RevocationChecker}: OCSP, then CRL, signed answers only; policy {@code off|soft|hard} in {@link RevocationSettings}),
 * and without a trusted signing time any revocation, even one after the signature was made, refuses it. This code makes no claim about the legal
 * standing of a signature: it checks integrity, the chain to the anchors you supplied, validity, revocation and, when configured, an RFC 3161 time stamp.</p>
 *
 * <p><b>A trusted time (slice 3).</b> With {@code npdev.signature.timestamp.url} set, {@code sign} asks a time stamp authority
 * (RFC 3161) for a token over the signature value and writes {@code CAdES-B-T/...}; {@code sign} fails
 * ({@code SIGNATURE_TIMESTAMP_UNAVAILABLE}) rather than hand out a signature without the time the operator asked for. {@code verify}
 * reads any token a signature carries, whoever made it: when its authority is trusted ({@link TrustStore#timestampAnchors()}) the
 * certificate chain and validity are judged at the token's {@code genTime}, so a certificate that expired later still verifies,
 * and a certificate revoked after that moment is {@code revocation:"revoked-after-signing"}; the verdict's {@code timestamp}
 * member is that time. The record's {@code signedAt} stays the app clock's (it is covered by the signature, which the token is
 * issued over). A token that does not belong to the signature is {@code TIMESTAMP_INVALID}; one from an authority nobody here
 * trusts is ignored ({@code timestamp:"untrusted"}).</p>
 *
 * <p>Trust: the anchors are the certificates in the trust directory. With an EMPTY trust directory only the app's own
 * certificate (the one in its .pfx) is trusted, exactly that certificate -- a development default that never trusts anyone
 * else's signature.</p>
 */
public final class X509SignatureCapabilityAdapter implements CapabilityAdapter, SignatureCapability {

    private static final String DEFAULT_TENANT = "default";

    /** A detached CMS with its certificates and revocation values stays far below this; more is not a signature. */
    private static final int MAX_EXTERNAL_SIGNATURE_CHARS = 12 * 1024 * 1024;

    private final Pkcs12Credential credential;
    private final TrustStore trust;
    private final RevocationChecker revocation;
    private final RevocationSettings.Mode revocationMode;
    private final Timestamps.Client stamps;   // null: no time stamp authority configured
    private final PdfFormat pdfFormat;
    private final Clock clock;

    public X509SignatureCapabilityAdapter(X509Settings settings) {
        this(settings, Clock.systemUTC());
    }

    public X509SignatureCapabilityAdapter(X509Settings settings, Clock clock) {
        this.credential = new Pkcs12Credential(settings);
        this.trust = new TrustStore(settings.trustDir());
        this.revocation = new RevocationChecker(settings.revocation());
        this.revocationMode = settings.revocation().mode();
        this.stamps = settings.timestamp().enabled() ? new Timestamps.Client(settings.timestamp(), trust::timestampAnchors, clock) : null;
        this.pdfFormat = settings.pdf();
        this.clock = clock;
    }

    @Override
    public String adapterId() {
        return "signature-x509";
    }

    @Override
    public String capability() {
        return "signature";
    }

    @Override
    public String capabilityType() {
        return "SignatureCapability";
    }

    @Override
    public CapabilityResult invoke(CapabilityCall call, Map<String, Object> contextState) {
        try {
            switch (String.valueOf(call.operation())) {
                case "sign": {
                    SignaturePayload.SignArgs args = SignaturePayload.parseSign(call.args());
                    SignedDocument signed = sign(new SignatureRequest(
                            args.document(), args.signer(), actorOf(contextState), tenantOf(contextState)));
                    return CapabilityResult.success(signed.toMap());
                }
                case "verify": {
                    SignaturePayload.VerifyArgs args = SignaturePayload.parseVerify(call.args());
                    return CapabilityResult.success(verify(args.document(), args.signature(), tenantOf(contextState)).toMap());
                }
                default:
                    return CapabilityResult.failure(
                            "SIGNATURE_OPERATION_UNSUPPORTED",
                            "Unsupported signature operation: " + call.operation(),
                            CapabilityErrorKind.CONTRACT,
                            Map.of("operation", String.valueOf(call.operation())));
            }
        } catch (SignatureException e) {
            return CapabilityResult.failure(e.code(), e.getMessage(), e.kind(), e.details());
        }
    }

    @Override
    public SignedDocument sign(SignatureRequest request) {
        SignatureDocuments.Canonical document = SignatureDocuments.canonicalize(request.document());
        String actor = request.actor() == null ? "" : request.actor();
        boolean namedSigner = request.signer() != null && !request.signer().isBlank()
                && !SignatureDocuments.isUnresolvedReference(request.signer());
        String signer = SignatureDocuments.checkSigner(namedSigner ? request.signer() : actor);
        String tenant = request.tenantId() == null || request.tenantId().isBlank() ? DEFAULT_TENANT : request.tenantId();

        Pkcs12Credential.Loaded loaded = credential.load();
        Instant now = clock.instant();
        CertificatePolicy.Problem problem = CertificatePolicy.check(loaded.certificate(), now);
        if (problem != CertificatePolicy.Problem.NONE) {
            throw new SignatureException("SIGNATURE_CERT_UNUSABLE", problem.text(), CapabilityErrorKind.PERMANENT,
                    Map.of("problem", problem.name()));
        }
        String signedAt = now.toString();
        if (pdfFormat == PdfFormat.PADES && Pades.isPdf(request.document())) {
            return signPdf(document, signer, actor, tenant, signedAt, loaded, now);
        }
        String digest = document.digestHex();
        byte[] envelope = SignatureDocuments.signingMessage(document.kind(), digest, signer, actor, tenant, signedAt, loaded.keyId());
        try {
            byte[] cms = stamps == null
                    ? Cades.sign(loaded.privateKey(), loaded.certificate(), loaded.chain(), document.bytes(), envelope, now)
                    : Cades.signStamped(loaded.privateKey(), loaded.certificate(), loaded.chain(), document.bytes(), envelope, now, stamps);
            return new SignedDocument(
                    Cades.algorithmLabel(loaded.certificate(), stamps != null),
                    loaded.keyId(),
                    document.kind(),
                    digest,
                    signer,
                    actor,
                    tenant,
                    signedAt,
                    Base64.getEncoder().encodeToString(cms));
        } catch (Timestamps.Unavailable e) {
            // the operator asked for a trusted time; a signature without it would promise what it cannot keep. A retry may work.
            throw new SignatureException("SIGNATURE_TIMESTAMP_UNAVAILABLE", e.getMessage(), CapabilityErrorKind.TRANSIENT);
        } catch (Exception e) {
            throw Pkcs12Credential.unavailable("the signing operation failed", e);
        }
    }

    /**
     * A PDF becomes a PAdES signature (REG-384 slice 5): the signature is written into the PDF as an incremental update and the
     * signed PDF comes back as the record's {@code artifact}. The CMS covers the PDF's signed byte ranges, so the record's
     * {@code digest} is the SHA-256 of THOSE bytes (what the envelope binds), and {@code verify} takes the signed PDF as its document.
     */
    private SignedDocument signPdf(SignatureDocuments.Canonical document, String signer, String actor, String tenant, String signedAt,
                                   Pkcs12Credential.Loaded loaded, Instant now) {
        try {
            Pades.Sealed sealed = Pades.seal(
                    document.bytes(), Pades.nameOf(loaded.certificate()), now, Pades.reserveFor(loaded.chain(), stamps != null),
                    content -> Cades.signForPdf(loaded.privateKey(), loaded.certificate(), loaded.chain(), content,
                            SignatureDocuments.signingMessage(SignatureDocuments.KIND_BYTES, SignatureDocuments.sha256Hex(content),
                                    signer, actor, tenant, signedAt, loaded.keyId()),
                            stamps));
            Map<String, Object> artifact = new LinkedHashMap<>();
            artifact.put("contentBase64", Base64.getEncoder().encodeToString(sealed.pdf()));
            artifact.put("contentType", "application/pdf");
            return new SignedDocument(
                    Pades.algorithmLabel(loaded.certificate(), stamps != null),
                    loaded.keyId(),
                    SignatureDocuments.KIND_BYTES,
                    SignatureDocuments.sha256Hex(sealed.signedContent()),
                    signer,
                    actor,
                    tenant,
                    signedAt,
                    Base64.getEncoder().encodeToString(sealed.cms()),
                    artifact);
        } catch (SignatureException e) {
            throw e;
        } catch (Timestamps.Unavailable e) {
            throw new SignatureException("SIGNATURE_TIMESTAMP_UNAVAILABLE", e.getMessage(), CapabilityErrorKind.TRANSIENT);
        } catch (Exception e) {
            throw Pkcs12Credential.unavailable("the signing operation failed", e);
        }
    }

    @Override
    public SignatureVerdict verify(Object document, SignedDocument signed, String tenantId) {
        SignatureDocuments.Canonical canonical = SignatureDocuments.canonicalize(document);
        if (signed.external()) {
            return verifyExternal(canonical, signed, tenantId);
        }
        boolean pades = Pades.ours(signed.algorithm());
        if (!pades && !Cades.ours(signed.algorithm())) {
            return SignatureVerdict.of(SignatureVerdict.ALGORITHM_UNSUPPORTED, signed);
        }
        // what the CMS covers: the document's own bytes, or for a PDF the two byte ranges of its signature
        byte[] signedBytes = canonical.bytes();
        byte[] embeddedCms = null;
        if (pades) {
            if (!SignatureDocuments.KIND_BYTES.equals(canonical.kind()) || !canonical.kind().equals(signed.kind())) {
                return SignatureVerdict.of(SignatureVerdict.DIGEST_MISMATCH, signed);
            }
            Pades.Embedded embedded;
            try {
                embedded = Pades.extract(canonical.bytes());
            } catch (Cades.Rejection rejection) {
                // a file with no readable signature is not the PDF that was signed; the other findings stand as they are
                return SignatureVerdict.of(SignatureVerdict.BAD_SIGNATURE.equals(rejection.reason())
                        ? SignatureVerdict.DIGEST_MISMATCH : rejection.reason(), signed);
            }
            signedBytes = embedded.signedContent();
            embeddedCms = embedded.cms();
            if (!SignatureDocuments.sha256Hex(signedBytes).equals(signed.digest())) {
                return SignatureVerdict.of(SignatureVerdict.DIGEST_MISMATCH, signed);
            }
        } else if (!canonical.kind().equals(signed.kind()) || !canonical.digestHex().equals(signed.digest())) {
            return SignatureVerdict.of(SignatureVerdict.DIGEST_MISMATCH, signed);
        }
        byte[] cms;
        try {
            cms = Base64.getDecoder().decode(signed.signature());
        } catch (IllegalArgumentException e) {
            return SignatureVerdict.of(SignatureVerdict.BAD_SIGNATURE, signed);
        }
        if (embeddedCms != null && !Arrays.equals(embeddedCms, cms)) {
            // the record names one signature and the PDF holds another
            return SignatureVerdict.of(SignatureVerdict.BAD_SIGNATURE, signed);
        }
        byte[] envelope = SignatureDocuments.signingMessage(
                signed.kind(), signed.digest(), signed.signer(), signed.actor(), signed.tenant(), signed.signedAt(), signed.keyId());
        Cades.Checked checked;
        try {
            checked = Cades.check(cms, signedBytes, envelope, signed.keyId());
        } catch (Cades.Rejection rejection) {
            return SignatureVerdict.of(rejection.reason(), signed);
        }
        String tenant = tenantId == null || tenantId.isBlank() ? DEFAULT_TENANT : tenantId;
        if (!tenant.equals(signed.tenant())) {
            return SignatureVerdict.of(SignatureVerdict.TENANT_MISMATCH, signed);
        }
        Timestamps.Result stamp = Timestamps.validate(checked.info(), trust.timestampAnchors(), clock.instant());
        if (stamp.kind() == Timestamps.Kind.INVALID) {
            return SignatureVerdict.of(SignatureVerdict.TIMESTAMP_INVALID, signed);
        }
        return conclude(signed, checked.signer(), assess(checked.signer(), checked.carried(), stamp), stamp);
    }

    /**
     * A signature somebody else made over these bytes (a {@code .p7s} beside a PDF, REG-384 slice 4). Same trust, validity and
     * revocation rules as the app's own signatures; what differs is what the RECORD can say. It has no NPDev envelope, so its
     * signer, actor and signing time are not covered by anything: a digest or kind the caller states must agree with the
     * document (else {@code DIGEST_MISMATCH}), a tenant must agree with the calling tenant, and the verdict's key id and
     * signing time come from the certificate and the CMS, not from the caller. The signing time is the signer's own word.
     */
    private SignatureVerdict verifyExternal(SignatureDocuments.Canonical canonical, SignedDocument signed, String tenantId) {
        if (!signed.kind().isBlank() && !signed.kind().equals(canonical.kind())
                || !signed.digest().isBlank() && !signed.digest().equals(canonical.digestHex())) {
            return SignatureVerdict.of(SignatureVerdict.DIGEST_MISMATCH, signed);
        }
        byte[] cms = decodeExternal(signed.signature());
        byte[] signedBytes = canonical.bytes();
        String pdfSigningTime = "";
        if (SignedDocument.EXTERNAL_PADES.equals(signed.algorithm())) {
            // the signature is inside the PDF; a signature the caller also names must be that one
            Pades.Embedded embedded;
            try {
                embedded = Pades.extract(canonical.bytes());
            } catch (Cades.Rejection rejection) {
                return SignatureVerdict.of(rejection.reason(), signed);
            }
            if (!signed.signature().isBlank() && (cms == null || !Arrays.equals(cms, embedded.cms()))) {
                return SignatureVerdict.of(SignatureVerdict.BAD_SIGNATURE, signed);
            }
            cms = embedded.cms();
            signedBytes = embedded.signedContent();
            pdfSigningTime = embedded.claimedSigningTime();
        } else if (cms == null) {
            return SignatureVerdict.of(SignatureVerdict.BAD_SIGNATURE, signed);
        }
        Cades.External checked;
        try {
            checked = Cades.checkExternal(cms, signedBytes);
        } catch (Cades.Rejection rejection) {
            return SignatureVerdict.of(rejection.reason(), signed);
        }
        String tenant = tenantId == null || tenantId.isBlank() ? DEFAULT_TENANT : tenantId;
        if (!signed.tenant().isBlank() && !tenant.equals(signed.tenant())) {
            return SignatureVerdict.of(SignatureVerdict.TENANT_MISMATCH, signed);
        }
        SignedDocument seen = new SignedDocument(signed.algorithm(), Pkcs12Credential.keyIdOf(checked.signer()), canonical.kind(),
                canonical.digestHex(), signed.signer(), signed.actor(), tenant,
                checked.claimedSigningTime().isEmpty() ? pdfSigningTime : checked.claimedSigningTime(), signed.signature());
        Timestamps.Result stamp = Timestamps.validate(checked.info(), trust.timestampAnchors(), clock.instant());
        if (stamp.kind() == Timestamps.Kind.INVALID) {
            return SignatureVerdict.of(SignatureVerdict.TIMESTAMP_INVALID, seen);
        }
        return conclude(seen, checked.signer(), assess(checked.signer(), checked.carried(), stamp), stamp);
    }

    /** The CMS of an external signature: Base64 (wrapped or not) or PEM armor around it; null when it is neither or too large. */
    private static byte[] decodeExternal(String text) {
        if (text == null || text.length() > MAX_EXTERNAL_SIGNATURE_CHARS) {
            return null;
        }
        StringBuilder body = new StringBuilder(text.length());
        for (String line : text.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("-----")) {
                body.append(trimmed);
            }
        }
        try {
            return Base64.getDecoder().decode(body.toString());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * The verdict for an assessment: the revocation finding and the time stamp finding on any, and who signed and what level on a
     * valid one.
     */
    private SignatureVerdict conclude(SignedDocument signed, X509Certificate signer, Assessment assessment, Timestamps.Result stamp) {
        SignatureVerdict verdict = SignatureVerdict.of(assessment.reason(), signed);
        if (!assessment.revocation().isEmpty()) {
            verdict = verdict.withRevocation(assessment.revocation());
        }
        if (stamp.trusted()) {
            verdict = verdict.withTimestamp(stamp.genTime().toString());
        } else if (stamp.kind() == Timestamps.Kind.UNTRUSTED) {
            verdict = verdict.withTimestamp(SignatureVerdict.TIMESTAMP_UNTRUSTED);
        }
        if (SignatureVerdict.OK.equals(assessment.reason()) && assessment.anchor() != null) {
            verdict = verdict.withCertificate(
                    SignatureLevels.classify(signer, trust.jurisdictionOf(assessment.anchor())),
                    signer.getSubjectX500Principal().getName());
        }
        return verdict;
    }

    /** The id of the certificate {@code sign} uses now (reads the .pfx, so it fails like {@code sign} would). */
    public String currentKeyId() {
        return credential.load().keyId();
    }

    /**
     * The reason of the verdict, what the revocation check found (empty when it was not looked at), and the trust anchor
     * the chain ended at (null unless the chain is trusted; it is what the level is read from).
     */
    private record Assessment(String reason, String revocation, X509Certificate anchor) {
        static Assessment of(String reason) {
            return new Assessment(reason, "", null);
        }
    }

    /**
     * Certificate, chain and revocation. The certificate and its chain are judged at the TRUSTED signing time when the signature
     * has one (a token from a trusted authority) and at the app clock's "now" when not; revocation is always asked of "now"'s
     * fresh answers, and a trusted time only lets a revocation LATER than it pass.
     */
    private Assessment assess(X509Certificate signer, List<X509Certificate> carried, Timestamps.Result stamp) {
        Instant now = clock.instant();
        Instant signedAt = stamp.trusted() ? stamp.genTime() : null;
        Instant at = signedAt != null ? signedAt : now;
        switch (CertificatePolicy.check(signer, at)) {
            case NOT_YET_VALID:
                return Assessment.of(SignatureVerdict.CERT_NOT_YET_VALID);
            case EXPIRED:
                return Assessment.of(SignatureVerdict.CERT_EXPIRED);
            case KEY_USAGE:
                return Assessment.of(SignatureVerdict.KEY_USAGE_INVALID);
            case ALGORITHM:
                return Assessment.of(SignatureVerdict.ALGORITHM_UNSUPPORTED);
            default:
                break;
        }
        ChainValidator.Outcome chain = ChainValidator.validate(signer, carried, anchors(), at);
        switch (chain.result()) {
            case TRUSTED:
                return revocationOf(chain, now, signedAt);
            case EXPIRED:
                return Assessment.of(SignatureVerdict.CERT_EXPIRED);
            case NOT_YET_VALID:
                return Assessment.of(SignatureVerdict.CERT_NOT_YET_VALID);
            default:
                return Assessment.of(SignatureVerdict.CERT_UNTRUSTED);
        }
    }

    /** Trust is established; now ask whether any certificate of the path was revoked, and apply the policy to "no answer". */
    private Assessment revocationOf(ChainValidator.Outcome chain, Instant now, Instant signedAt) {
        if (revocationMode == RevocationSettings.Mode.OFF) {
            return new Assessment(SignatureVerdict.OK, "", chain.anchor());
        }
        switch (revocation.checkPath(chain.path(), chain.anchor(), now, signedAt)) {
            case REVOKED:
                return Assessment.of(SignatureVerdict.CERT_REVOKED);
            case REVOKED_LATER:
                return new Assessment(SignatureVerdict.OK, "revoked-after-signing", chain.anchor());
            case GOOD:
                return new Assessment(SignatureVerdict.OK, "good", chain.anchor());
            case NOT_APPLICABLE:
                return new Assessment(SignatureVerdict.OK, "not-applicable", chain.anchor());
            default:
                return revocationMode == RevocationSettings.Mode.HARD
                        ? new Assessment(SignatureVerdict.REVOCATION_UNKNOWN, "unknown", null)
                        : new Assessment(SignatureVerdict.OK, "unknown", chain.anchor());
        }
    }

    /** The trust directory's certificates; with none, only this app's own certificate (a development default). */
    private List<X509Certificate> anchors() {
        List<X509Certificate> configured = trust.anchors();
        if (!configured.isEmpty()) {
            return configured;
        }
        return credential.configured() ? List.of(credential.load().certificate()) : List.of();
    }

    private static String actorOf(Map<String, Object> contextState) {
        Object actor = contextState == null ? null : contextState.get("actorId");
        return actor == null ? null : String.valueOf(actor).trim();
    }

    private static String tenantOf(Map<String, Object> contextState) {
        Object tenant = contextState == null ? null : contextState.get("tenantId");
        String text = tenant == null ? "" : String.valueOf(tenant).trim();
        return text.isBlank() ? DEFAULT_TENANT : text;
    }
}
