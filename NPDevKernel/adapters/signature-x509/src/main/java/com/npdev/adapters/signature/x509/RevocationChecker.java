package com.npdev.adapters.signature.x509;

import org.bouncycastle.asn1.ASN1IA5String;
import org.bouncycastle.asn1.x509.AccessDescription;
import org.bouncycastle.asn1.x509.AuthorityInformationAccess;
import org.bouncycastle.asn1.x509.CRLDistPoint;
import org.bouncycastle.asn1.x509.DistributionPoint;
import org.bouncycastle.asn1.x509.DistributionPointName;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.IssuingDistributionPoint;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.X509ObjectIdentifiers;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.ocsp.BasicOCSPResp;
import org.bouncycastle.cert.ocsp.CertificateID;
import org.bouncycastle.cert.ocsp.OCSPException;
import org.bouncycastle.cert.ocsp.OCSPReqBuilder;
import org.bouncycastle.cert.ocsp.OCSPResp;
import org.bouncycastle.cert.ocsp.RevokedStatus;
import org.bouncycastle.cert.ocsp.SingleResp;
import org.bouncycastle.operator.DigestCalculator;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder;
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509CRL;
import java.security.cert.X509CRLEntry;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Was a certificate of the signer's chain revoked (REG-384 slice 2)? For every certificate of the validated path -- the signer's
 * and each intermediate, never the trust anchor, which is the operator's own decision -- it asks the issuer's OCSP responder
 * (the address in the certificate's Authority Information Access) and, when that gives no usable answer, the CRL named in the
 * certificate's CRL Distribution Points. The first usable answer wins.
 *
 * <p>A response only counts when it is SIGNED by the certificate's issuer (or by a responder certificate the issuer signed for
 * OCSP signing), names exactly this certificate, and is inside its own validity window at the adapter's clock. Anything else --
 * a down server, a timeout, an oversized or malformed body, a stranger's signature, a stale answer, a CRL that does not cover
 * this certificate (delta, indirect, partitioned) -- is "no answer", never "good" and never "revoked": an unauthenticated
 * response cannot revoke a certificate either. The policy ({@link RevocationSettings.Mode}) then decides what "no answer" means.</p>
 *
 * <p>The question is asked at VERIFY time with the app's clock. Without a trusted signing time any revocation refuses the
 * signature. With one (an RFC 3161 token, slice 3) a certificate revoked AFTER that time is {@code REVOKED_LATER}: the signature
 * was made while the certificate was good. A revocation for key compromise (or CA/AA compromise) is never excused this way: the
 * time the key fell into other hands is not known, so a signature made before the revocation proves nothing.</p>
 */
final class RevocationChecker {

    enum Status { GOOD, REVOKED, REVOKED_LATER, UNKNOWN, NOT_APPLICABLE }

    /** What one OCSP response or CRL said: nothing usable, good, or revoked (when, and whether the key was compromised). */
    private record Answer(Kind kind, Instant revokedAt, boolean compromise) {
        enum Kind { GOOD, REVOKED, NONE }

        static final Answer GOOD = new Answer(Kind.GOOD, null, false);
        static final Answer NONE = new Answer(Kind.NONE, null, false);

        static Answer revoked(Date when, boolean compromise) {
            return new Answer(Kind.REVOKED, when == null ? null : when.toInstant(), compromise);
        }
    }

    private static final Logger LOG = Logger.getLogger(RevocationChecker.class.getName());
    private static final Duration SKEW = Duration.ofMinutes(5);
    private static final int MAX_ADDRESSES = 3;
    private static final Set<String> UNDERSTOOD_CRL_CRITICAL = Set.of("2.5.29.20", "2.5.29.28");   // CRL number, issuing distribution point

    private final RevocationSettings settings;
    private final RevocationFetcher fetcher;
    private final RevocationCache cache;

    RevocationChecker(RevocationSettings settings) {
        this.settings = settings;
        this.fetcher = new RevocationFetcher(settings.timeout(), settings.maxResponseBytes());
        this.cache = new RevocationCache(settings.cacheDir());
    }

    /** Without a trusted signing time: any revocation is a revocation. */
    Status checkPath(List<X509Certificate> path, X509Certificate anchor, Instant now) {
        return checkPath(path, anchor, now, null);
    }

    /**
     * {@code path} starts with the signer's certificate; each one is checked against the next, the last against {@code anchor}.
     * {@code signedAt} is a TRUSTED signing time or null. REVOKED wins over UNKNOWN, which wins over REVOKED_LATER (a certificate
     * revoked after signing), which wins over GOOD.
     */
    Status checkPath(List<X509Certificate> path, X509Certificate anchor, Instant now, Instant signedAt) {
        if (path.isEmpty()) {
            return Status.NOT_APPLICABLE;
        }
        boolean unknown = false;
        boolean revokedLater = false;
        for (int i = 0; i < path.size(); i++) {
            X509Certificate issuer = i + 1 < path.size() ? path.get(i + 1) : anchor;
            Status status = check(path.get(i), issuer, now, signedAt);
            if (status == Status.REVOKED) {
                return Status.REVOKED;
            }
            unknown |= status == Status.UNKNOWN;
            revokedLater |= status == Status.REVOKED_LATER;
        }
        return unknown ? Status.UNKNOWN : revokedLater ? Status.REVOKED_LATER : Status.GOOD;
    }

    private Status check(X509Certificate certificate, X509Certificate issuer, Instant now, Instant signedAt) {
        if (issuer == null) {
            return Status.UNKNOWN;
        }
        for (URI address : ocspAddresses(certificate)) {
            Answer answer = viaOcsp(address, certificate, issuer, now);
            if (answer.kind() != Answer.Kind.NONE) {
                return status(answer, signedAt);
            }
        }
        for (URI address : crlAddresses(certificate)) {
            Answer answer = viaCrl(address, certificate, issuer, now);
            if (answer.kind() != Answer.Kind.NONE) {
                return status(answer, signedAt);
            }
        }
        return Status.UNKNOWN;
    }

    private static Status status(Answer answer, Instant signedAt) {
        if (answer.kind() != Answer.Kind.REVOKED) {
            return Status.GOOD;
        }
        boolean afterSigning = signedAt != null && !answer.compromise() && answer.revokedAt() != null
                && answer.revokedAt().isAfter(signedAt);
        return afterSigning ? Status.REVOKED_LATER : Status.REVOKED;
    }

    // ------------------------------------------------------------------------------------------------------ OCSP

    private Answer viaOcsp(URI address, X509Certificate certificate, X509Certificate issuer, Instant now) {
        CertificateID id;
        byte[] request;
        try {
            // SHA-1 only names the certificate in the request (RFC 6960 makes it the interoperable choice); it protects nothing.
            DigestCalculator sha1 = new JcaDigestCalculatorProviderBuilder().build().get(CertificateID.HASH_SHA1);
            id = new CertificateID(sha1, new JcaX509CertificateHolder(issuer), certificate.getSerialNumber());
            request = new OCSPReqBuilder().addRequest(id).build().getEncoded();
        } catch (OperatorCreationException | OCSPException | CertificateEncodingException | IOException e) {
            return Answer.NONE;
        }
        String key = RevocationCache.keyOf(address.toString(), request);
        final CertificateID wanted = id;
        Answer cached = fromCache(key, now, bytes -> evaluateOcsp(bytes, wanted, issuer, now));
        if (cached.kind() != Answer.Kind.NONE) {
            return cached;
        }
        byte[] fresh;
        try {
            fresh = fetcher.postOcsp(address, request);
        } catch (IOException e) {
            LOG.fine("signature-x509: OCSP responder gave nothing (" + e.getMessage() + ")");
            return Answer.NONE;
        }
        Answer answer = evaluateOcsp(fresh, wanted, issuer, now);
        if (answer.kind() != Answer.Kind.NONE) {
            cache.write(key, now, fresh);
        }
        return answer;
    }

    private Answer evaluateOcsp(byte[] bytes, CertificateID id, X509Certificate issuer, Instant now) {
        try {
            OCSPResp response = new OCSPResp(bytes);
            if (response.getStatus() != OCSPResp.SUCCESSFUL || !(response.getResponseObject() instanceof BasicOCSPResp basic)) {
                return Answer.NONE;
            }
            if (!answeredByTheIssuer(basic, issuer, now)) {
                return Answer.NONE;
            }
            for (SingleResp single : basic.getResponses()) {
                if (!single.getCertID().equals(id)) {
                    continue;
                }
                if (!fresh(single.getThisUpdate(), single.getNextUpdate(), now)) {
                    return Answer.NONE;
                }
                Object certificateStatus = single.getCertStatus();
                if (certificateStatus == null) {
                    return Answer.GOOD;
                }
                if (certificateStatus instanceof RevokedStatus revoked) {
                    return Answer.revoked(revoked.getRevocationTime(),
                            revoked.hasRevocationReason() && compromise(revoked.getRevocationReason()));
                }
                return Answer.NONE;   // "unknown to the responder" is no answer
            }
            return Answer.NONE;
        } catch (OCSPException | IOException | CertificateException | RuntimeException e) {
            return Answer.NONE;
        }
    }

    /** keyCompromise (1), cACompromise (2), aACompromise (10): the moment the key left its owner's hands is not the revocation date. */
    private static boolean compromise(int reasonCode) {
        return reasonCode == 1 || reasonCode == 2 || reasonCode == 10;
    }

    /** The response is signed by the issuer itself, or by a responder certificate the issuer signed for OCSP signing. */
    private static boolean answeredByTheIssuer(BasicOCSPResp basic, X509Certificate issuer, Instant now) throws CertificateException {
        if (signedWith(basic, issuer.getPublicKey())) {
            return true;
        }
        JcaX509CertificateConverter converter = new JcaX509CertificateConverter();
        for (X509CertificateHolder holder : basic.getCerts()) {
            X509Certificate responder = converter.getCertificate(holder);
            if (delegatedBy(issuer, responder, now) && signedWith(basic, responder.getPublicKey())) {
                return true;
            }
        }
        return false;
    }

    private static boolean signedWith(BasicOCSPResp basic, PublicKey key) {
        boolean valid;
        try {
            valid = basic.isSignatureValid(new JcaContentVerifierProviderBuilder().build(key));
        } catch (OCSPException | OperatorCreationException e) {
            valid = false;
        }
        return valid;
    }

    private static boolean delegatedBy(X509Certificate issuer, X509Certificate responder, Instant now) {
        boolean issuedByIssuer;
        try {
            responder.verify(issuer.getPublicKey());
            issuedByIssuer = true;
        } catch (GeneralSecurityException e) {
            issuedByIssuer = false;
        }
        boolean mayAnswer;
        try {
            List<String> purposes = responder.getExtendedKeyUsage();
            mayAnswer = purposes != null && purposes.contains(KeyPurposeId.id_kp_OCSPSigning.getId());
        } catch (CertificateException e) {
            mayAnswer = false;
        }
        return issuedByIssuer && mayAnswer && CertificatePolicy.validity(responder, now) == CertificatePolicy.Problem.NONE;
    }

    // ------------------------------------------------------------------------------------------------------ CRL

    private Answer viaCrl(URI address, X509Certificate certificate, X509Certificate issuer, Instant now) {
        String key = RevocationCache.keyOf(address.toString(), new byte[0]);
        Answer cached = fromCache(key, now, bytes -> evaluateCrl(bytes, certificate, issuer, now));
        if (cached.kind() != Answer.Kind.NONE) {
            return cached;
        }
        byte[] fresh;
        try {
            fresh = fetcher.get(address);
        } catch (IOException e) {
            LOG.fine("signature-x509: CRL download gave nothing (" + e.getMessage() + ")");
            return Answer.NONE;
        }
        Answer answer = evaluateCrl(fresh, certificate, issuer, now);
        if (answer.kind() != Answer.Kind.NONE) {
            cache.write(key, now, fresh);
        }
        return answer;
    }

    private Answer evaluateCrl(byte[] bytes, X509Certificate certificate, X509Certificate issuer, Instant now) {
        try {
            X509CRL crl = (X509CRL) CertificateFactory.getInstance("X.509").generateCRL(new ByteArrayInputStream(bytes));
            crl.verify(issuer.getPublicKey());
            if (!crl.getIssuerX500Principal().equals(issuer.getSubjectX500Principal())
                    || crl.getNextUpdate() == null
                    || !fresh(crl.getThisUpdate(), crl.getNextUpdate(), now)
                    || !covers(crl, certificate)) {
                return Answer.NONE;
            }
            X509CRLEntry entry = crl.getRevokedCertificate(certificate);
            if (entry == null) {
                return Answer.GOOD;
            }
            java.security.cert.CRLReason reason = entry.getRevocationReason();
            return Answer.revoked(entry.getRevocationDate(), reason == java.security.cert.CRLReason.KEY_COMPROMISE
                    || reason == java.security.cert.CRLReason.CA_COMPROMISE || reason == java.security.cert.CRLReason.AA_COMPROMISE);
        } catch (GeneralSecurityException | RuntimeException e) {
            return Answer.NONE;
        }
    }

    /** A complete, direct CRL for this issuer: no unknown critical extension, not a delta, indirect or partitioned list. */
    private static boolean covers(X509CRL crl, X509Certificate certificate) {
        Set<String> critical = crl.getCriticalExtensionOIDs();
        if (critical != null && !UNDERSTOOD_CRL_CRITICAL.containsAll(critical)) {
            return false;
        }
        byte[] extension = crl.getExtensionValue(Extension.issuingDistributionPoint.getId());
        if (extension == null) {
            return true;
        }
        boolean complete;
        try {
            IssuingDistributionPoint scope = IssuingDistributionPoint.getInstance(JcaX509ExtensionUtils.parseExtensionValue(extension));
            boolean authority = certificate.getBasicConstraints() >= 0;
            complete = !scope.isIndirectCRL()
                    && !scope.onlyContainsAttributeCerts()
                    && scope.getOnlySomeReasons() == null
                    && !(scope.onlyContainsCACerts() && !authority)
                    && !(scope.onlyContainsUserCerts() && authority);
        } catch (IOException | RuntimeException e) {
            complete = false;   // a scope that cannot be read is not a scope that covers this certificate
        }
        return complete;
    }

    // ------------------------------------------------------------------------------------------------------ shared

    private Answer fromCache(String key, Instant now, Function<byte[], Answer> evaluate) {
        RevocationCache.Entry entry = cache.read(key);
        if (!entry.present()) {
            return Answer.NONE;
        }
        Duration age = Duration.between(entry.fetchedAt(), now);
        if (age.compareTo(settings.maxCacheAge()) > 0 || age.compareTo(SKEW.negated()) < 0) {
            return Answer.NONE;
        }
        return evaluate.apply(entry.body());
    }

    private boolean fresh(Date thisUpdate, Date nextUpdate, Instant now) {
        if (thisUpdate == null) {
            return false;
        }
        Instant start = thisUpdate.toInstant();
        if (start.isAfter(now.plus(SKEW))) {
            return false;
        }
        Instant end = nextUpdate != null ? nextUpdate.toInstant() : start.plus(settings.maxCacheAge());
        return !now.isAfter(end);
    }

    private static List<URI> ocspAddresses(X509Certificate certificate) {
        List<URI> out = new ArrayList<>();
        byte[] extension = certificate.getExtensionValue(Extension.authorityInfoAccess.getId());
        if (extension == null) {
            return out;
        }
        try {
            AuthorityInformationAccess access = AuthorityInformationAccess.getInstance(JcaX509ExtensionUtils.parseExtensionValue(extension));
            for (AccessDescription description : access.getAccessDescriptions()) {
                if (X509ObjectIdentifiers.id_ad_ocsp.equals(description.getAccessMethod())) {
                    addAddress(out, description.getAccessLocation());
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.fine("signature-x509: a certificate's Authority Information Access cannot be read");
        }
        return out;
    }

    private static List<URI> crlAddresses(X509Certificate certificate) {
        List<URI> out = new ArrayList<>();
        byte[] extension = certificate.getExtensionValue(Extension.cRLDistributionPoints.getId());
        if (extension == null) {
            return out;
        }
        try {
            CRLDistPoint points = CRLDistPoint.getInstance(JcaX509ExtensionUtils.parseExtensionValue(extension));
            for (DistributionPoint point : points.getDistributionPoints()) {
                DistributionPointName name = point.getDistributionPoint();
                if (point.getCRLIssuer() != null || name == null || name.getType() != DistributionPointName.FULL_NAME) {
                    continue;   // an indirect CRL (another issuer signs it) is not supported
                }
                for (GeneralName general : GeneralNames.getInstance(name.getName()).getNames()) {
                    addAddress(out, general);
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.fine("signature-x509: a certificate's CRL Distribution Points cannot be read");
        }
        return out;
    }

    private static void addAddress(List<URI> out, GeneralName name) {
        if (out.size() >= MAX_ADDRESSES || name.getTagNo() != GeneralName.uniformResourceIdentifier) {
            return;
        }
        try {
            URI uri = URI.create(ASN1IA5String.getInstance(name.getName()).getString());
            if (RevocationFetcher.callable(uri)) {
                out.add(uri);
            }
        } catch (IllegalArgumentException e) {
            LOG.fine("signature-x509: a revocation address in a certificate is not a URI");
        }
    }
}
