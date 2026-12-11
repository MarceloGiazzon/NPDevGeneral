package com.npdev.kernel.ports;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REG-383: the answer of {@link SignatureCapability#verify}. {@code valid} is true only for reason
 * {@code OK}. Reasons: OK, DIGEST_MISMATCH (the document is not the one that was signed),
 * BAD_SIGNATURE (the signature or one of the signed fields was altered), UNKNOWN_KEY (no key with that
 * id is known here), ALGORITHM_UNSUPPORTED, TENANT_MISMATCH (signed under another tenant).
 *
 * <p>REG-384 adds the reasons a certificate-based adapter ({@code signature-x509}) gives: CERT_UNTRUSTED (the signer's chain
 * does not end at a configured trust anchor), CERT_EXPIRED / CERT_NOT_YET_VALID (the certificate is outside its validity
 * period at the time of the check), KEY_USAGE_INVALID (the certificate may not sign documents). {@code signature-inproc}
 * never returns them.</p>
 *
 * <p>REG-384 slice 2 adds CERT_REVOKED (a certificate of the chain is revoked) and REVOCATION_UNKNOWN (the adapter was
 * told to require a revocation answer and could not get one), and an optional {@code revocation} member: {@code good}
 * (every certificate checked and good), {@code unknown} (no answer could be had, and the policy allowed going on: the
 * verdict is still valid, the member is the warning) or {@code not-applicable}. It is empty, and absent from
 * {@link #toMap()}, when revocation was not looked at.</p>
 *
 * <p>REG-384 slice 4 adds two optional members, both set only on a VALID verdict of a certificate-based adapter and absent
 * from {@link #toMap()} otherwise: {@code certSubject} (the signer certificate's subject, RFC 2253) and {@code level}, a
 * classification of the CERTIFICATE AND CHAIN that vouch for the signature, never a legal opinion: {@code ICP_BRASIL_CHAIN}
 * (the chain ends at an anchor the operator put in the ICP-Brasil folder and the certificate carries an ICP-Brasil policy),
 * {@code EU_QUALIFIED_CHAIN} (an anchor in the EU folder and a qualified-certificate statement for a secure device),
 * {@code ADVANCED} (any other trusted chain, including the app's own pinned certificate), {@code SIMPLE} (no certificate:
 * no adapter reports it yet). Whether the parties or a regulator accept a level is theirs to decide; the ICP-Brasil policy OID is NOT confirmed against
 * a real certificate, and {@code valid:true} is technical (integrity, chain, validity, revocation and time stamp as configured), never a
 * legal conclusion.</p>
 *
 * <p>REG-384 slice 3 adds the reason TIMESTAMP_INVALID (the signature carries an RFC 3161 timestamp token that does not belong
 * to it or cannot be checked: another signature's token, a damaged one, a time stamp unit whose certificate is not one) and an
 * optional {@code timestamp} member: the TRUSTED signing time (ISO-8601, the {@code genTime} of a token a time stamp authority
 * the operator trusts issued over this very signature) or {@code untrusted} (a well-formed token whose authority is not trusted
 * here: it is ignored and the app clock decides). It is absent when the signature carries no token. With a trusted time the
 * certificate is judged at THAT instant, so a certificate that expired later still verifies; the {@code revocation} member then
 * also reads {@code revoked-after-signing} for a certificate revoked later than the token says (a key compromise is never
 * excused this way).</p>
 */
public record SignatureVerdict(boolean valid, String reason, String signer, String signedAt, String keyId, String tenant,
                               String revocation, String level, String certSubject, String timestamp) {

    public static final String OK = "OK";
    public static final String DIGEST_MISMATCH = "DIGEST_MISMATCH";
    public static final String BAD_SIGNATURE = "BAD_SIGNATURE";
    public static final String UNKNOWN_KEY = "UNKNOWN_KEY";
    public static final String ALGORITHM_UNSUPPORTED = "ALGORITHM_UNSUPPORTED";
    public static final String TENANT_MISMATCH = "TENANT_MISMATCH";
    public static final String CERT_UNTRUSTED = "CERT_UNTRUSTED";
    public static final String CERT_EXPIRED = "CERT_EXPIRED";
    public static final String CERT_NOT_YET_VALID = "CERT_NOT_YET_VALID";
    public static final String KEY_USAGE_INVALID = "KEY_USAGE_INVALID";
    public static final String CERT_REVOKED = "CERT_REVOKED";
    public static final String REVOCATION_UNKNOWN = "REVOCATION_UNKNOWN";
    public static final String TIMESTAMP_INVALID = "TIMESTAMP_INVALID";

    /** The {@code timestamp} member of a signature whose token's authority is not trusted here. */
    public static final String TIMESTAMP_UNTRUSTED = "untrusted";

    /** What kind of signature a valid verdict is (REG-384 slice 4); see the class comment. */
    public static final String LEVEL_SIMPLE = "SIMPLE";
    public static final String LEVEL_ADVANCED = "ADVANCED";
    public static final String LEVEL_ICP_BRASIL_CHAIN = "ICP_BRASIL_CHAIN";
    public static final String LEVEL_EU_QUALIFIED_CHAIN = "EU_QUALIFIED_CHAIN";

    public SignatureVerdict(boolean valid, String reason, String signer, String signedAt, String keyId, String tenant) {
        this(valid, reason, signer, signedAt, keyId, tenant, "", "", "", "");
    }

    public SignatureVerdict(boolean valid, String reason, String signer, String signedAt, String keyId, String tenant,
                            String revocation, String level, String certSubject) {
        this(valid, reason, signer, signedAt, keyId, tenant, revocation, level, certSubject, "");
    }

    public SignatureVerdict(boolean valid, String reason, String signer, String signedAt, String keyId, String tenant,
                            String revocation) {
        this(valid, reason, signer, signedAt, keyId, tenant, revocation, "", "", "");
    }

    public static SignatureVerdict of(String reason, SignedDocument signed) {
        return new SignatureVerdict(OK.equals(reason), reason, signed.signer(), signed.signedAt(), signed.keyId(), signed.tenant());
    }

    /** The same verdict with what the revocation check found ({@code good}, {@code unknown}, {@code not-applicable}). */
    public SignatureVerdict withRevocation(String found) {
        return new SignatureVerdict(valid, reason, signer, signedAt, keyId, tenant, found == null ? "" : found, level, certSubject,
                timestamp);
    }

    /** The same verdict with the trusted signing time of its timestamp token, or {@code untrusted} (see the class comment). */
    public SignatureVerdict withTimestamp(String found) {
        return new SignatureVerdict(valid, reason, signer, signedAt, keyId, tenant, revocation, level, certSubject,
                found == null ? "" : found);
    }

    /** The same verdict naming the signature's level and the certificate's subject (only ever set on a valid verdict). */
    public SignatureVerdict withCertificate(String signatureLevel, String subject) {
        return new SignatureVerdict(valid, reason, signer, signedAt, keyId, tenant, revocation,
                signatureLevel == null ? "" : signatureLevel, subject == null ? "" : subject, timestamp);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("valid", valid);
        out.put("reason", reason);
        out.put("signer", signer);
        out.put("signedAt", signedAt);
        out.put("keyId", keyId);
        out.put("tenant", tenant);
        if (revocation != null && !revocation.isEmpty()) {
            out.put("revocation", revocation);
        }
        if (level != null && !level.isEmpty()) {
            out.put("level", level);
        }
        if (certSubject != null && !certSubject.isEmpty()) {
            out.put("certSubject", certSubject);
        }
        if (timestamp != null && !timestamp.isEmpty()) {
            out.put("timestamp", timestamp);
        }
        return out;
    }
}
