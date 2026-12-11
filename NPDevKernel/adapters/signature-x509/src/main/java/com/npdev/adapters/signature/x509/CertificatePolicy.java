package com.npdev.adapters.signature.x509;

import java.security.PublicKey;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * What a certificate must satisfy to sign a document, judged at one instant (REG-384). The same rules run when a
 * signature is MADE (a violation is a refusal, {@code SIGNATURE_CERT_UNUSABLE}) and when it is CHECKED (a violation is a
 * verdict reason). It looks at the leaf only; whether the chain is trusted is {@link ChainValidator}'s job.
 */
final class CertificatePolicy {

    enum Problem {
        NONE("the certificate is usable"),
        NOT_YET_VALID("the certificate is not valid yet"),
        EXPIRED("the certificate has expired"),
        KEY_USAGE("the certificate is not allowed to sign documents (key usage, extended key usage, or it is a CA certificate)"),
        ALGORITHM("the certificate's key or signature algorithm is too weak (RSA needs 2048 bits, EC 256, no MD5/SHA-1)");

        private final String text;

        Problem(String text) {
            this.text = text;
        }

        String text() {
            return text;
        }
    }

    private static final int MIN_RSA_BITS = 2048;
    private static final int MIN_EC_BITS = 256;

    /** anyExtendedKeyUsage, emailProtection, documentSigning (RFC 9336), Microsoft document signing, Adobe PDF signing. */
    private static final Set<String> SIGNING_PURPOSES = Set.of(
            "2.5.29.37.0",
            "1.3.6.1.5.5.7.3.4",
            "1.3.6.1.5.5.7.3.36",
            "1.3.6.1.4.1.311.10.3.12",
            "1.2.840.113583.1.1.5");

    private CertificatePolicy() {
    }

    static Problem check(X509Certificate certificate, Instant at) {
        Problem validity = validity(certificate, at);
        if (validity != Problem.NONE) {
            return validity;
        }
        if (!mayCertifySignatures(certificate)) {
            return Problem.KEY_USAGE;
        }
        if (!strongEnough(certificate)) {
            return Problem.ALGORITHM;
        }
        return Problem.NONE;
    }

    /** Only the validity period: used for the trust anchor and the rest of a chain as well. */
    static Problem validity(X509Certificate certificate, Instant at) {
        try {
            certificate.checkValidity(Date.from(at));
            return Problem.NONE;
        } catch (CertificateExpiredException e) {
            return Problem.EXPIRED;
        } catch (CertificateNotYetValidException e) {
            return Problem.NOT_YET_VALID;
        }
    }

    private static boolean mayCertifySignatures(X509Certificate certificate) {
        boolean[] usage = certificate.getKeyUsage();
        // digitalSignature (0) or nonRepudiation/contentCommitment (1); an absent extension puts no limit on it
        boolean usageOk = usage == null || usage[0] || (usage.length > 1 && usage[1]);
        // a CA certificate signs certificates, not documents
        boolean endEntity = certificate.getBasicConstraints() < 0;
        return usageOk && endEntity && purposeOk(certificate);
    }

    private static boolean purposeOk(X509Certificate certificate) {
        List<String> purposes;
        try {
            purposes = certificate.getExtendedKeyUsage();
        } catch (CertificateParsingException e) {
            // an extension that cannot be read is not evidence of permission: it grants none
            purposes = List.of();
        }
        // null = no extension = no limit
        return purposes == null || purposes.stream().anyMatch(SIGNING_PURPOSES::contains);
    }

    /** The key and signature algorithm are not weak (RSA 2048+, EC 256+, no MD2/MD5/SHA-1): also asked of a time stamp unit. */
    static boolean strongEnough(X509Certificate certificate) {
        String algorithm = certificate.getSigAlgName().toUpperCase(Locale.ROOT);
        if (algorithm.contains("MD2") || algorithm.contains("MD5") || algorithm.contains("SHA1")) {
            return false;
        }
        PublicKey key = certificate.getPublicKey();
        if (key instanceof RSAPublicKey rsa) {
            return rsa.getModulus().bitLength() >= MIN_RSA_BITS;
        }
        if (key instanceof ECPublicKey ec) {
            return ec.getParams().getOrder().bitLength() >= MIN_EC_BITS;
        }
        return false;
    }
}
