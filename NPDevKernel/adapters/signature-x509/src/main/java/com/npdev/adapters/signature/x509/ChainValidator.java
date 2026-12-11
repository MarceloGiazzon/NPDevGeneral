package com.npdev.adapters.signature.x509;

import java.security.GeneralSecurityException;
import java.security.cert.CertPathBuilder;
import java.security.cert.CertStore;
import java.security.cert.CollectionCertStoreParameters;
import java.security.cert.PKIXBuilderParameters;
import java.security.cert.PKIXCertPathBuilderResult;
import java.security.cert.TrustAnchor;
import java.security.cert.X509CertSelector;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Does the signer's certificate chain end at one of the configured trust anchors, at one instant (REG-384)? A path is
 * built from the signer's certificate through the intermediates the signature carries to an anchor and validated with the
 * JDK's PKIX rules (signatures, validity of every certificate, CA basic constraints, path length, key usage of the CAs).
 * Revocation is NOT checked yet (a later slice); the result says nothing about it.
 *
 * <p>A signer certificate that IS one of the anchors is trusted directly (a pinned certificate, or an app that trusts its
 * own self-signed certificate).</p>
 */
final class ChainValidator {

    enum Result { TRUSTED, UNTRUSTED, EXPIRED, NOT_YET_VALID }

    /**
     * What {@link #validate} found. For a trusted chain {@code path} starts with the signer's certificate and ends with the one
     * the anchor issued (the anchor itself is not in it) and {@code anchor} is the trust anchor; for a signer that IS an anchor
     * the path is empty. Both are empty/null for every other result.
     */
    record Outcome(Result result, List<X509Certificate> path, X509Certificate anchor) {
        static Outcome of(Result result) {
            return new Outcome(result, List.of(), null);
        }
    }

    private ChainValidator() {
    }

    static Outcome validate(X509Certificate signer, List<X509Certificate> carried, List<X509Certificate> anchors, Instant at) {
        if (anchors.isEmpty()) {
            return Outcome.of(Result.UNTRUSTED);
        }
        if (anchors.contains(signer)) {
            return new Outcome(Result.TRUSTED, List.of(), signer);
        }
        try {
            Set<TrustAnchor> trust = new HashSet<>();
            for (X509Certificate anchor : anchors) {
                trust.add(new TrustAnchor(anchor, null));
            }
            X509CertSelector target = new X509CertSelector();
            target.setCertificate(signer);
            PKIXBuilderParameters parameters = new PKIXBuilderParameters(trust, target);
            parameters.setRevocationEnabled(false);
            parameters.setDate(Date.from(at));
            parameters.addCertStore(CertStore.getInstance("Collection", new CollectionCertStoreParameters(new ArrayList<>(carried))));
            PKIXCertPathBuilderResult built = (PKIXCertPathBuilderResult) CertPathBuilder.getInstance("PKIX").build(parameters);
            // The JDK does not check the validity of the anchor itself; a lapsed root must not keep vouching.
            X509Certificate anchor = built.getTrustAnchor().getTrustedCert();
            return switch (CertificatePolicy.validity(anchor, at)) {
                case EXPIRED -> Outcome.of(Result.EXPIRED);
                case NOT_YET_VALID -> Outcome.of(Result.NOT_YET_VALID);
                default -> new Outcome(Result.TRUSTED, signerFirst(built.getCertPath().getCertificates(), signer), anchor);
            };
        } catch (GeneralSecurityException | RuntimeException e) {
            // no path to an anchor (an unknown issuer, an expired CA the builder dropped, a broken signature, an unusable
            // anchor set): the chain was not shown to be trusted
            return Outcome.of(Result.UNTRUSTED);
        }
    }

    /** The JDK lists a path from the signer towards the anchor; this makes sure of it before anyone relies on the order. */
    private static List<X509Certificate> signerFirst(List<? extends java.security.cert.Certificate> built, X509Certificate signer) {
        List<X509Certificate> path = new ArrayList<>();
        for (java.security.cert.Certificate certificate : built) {
            path.add((X509Certificate) certificate);
        }
        if (!path.isEmpty() && !path.get(0).equals(signer) && path.get(path.size() - 1).equals(signer)) {
            java.util.Collections.reverse(path);
        }
        return path;
    }
}
