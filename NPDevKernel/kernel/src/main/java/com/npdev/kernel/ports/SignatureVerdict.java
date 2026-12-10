package com.npdev.kernel.ports;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REG-383: the answer of {@link SignatureCapability#verify}. {@code valid} is true only for reason
 * {@code OK}. Reasons: OK, DIGEST_MISMATCH (the document is not the one that was signed),
 * BAD_SIGNATURE (the signature or one of the signed fields was altered), UNKNOWN_KEY (no key with that
 * id is known here), ALGORITHM_UNSUPPORTED, TENANT_MISMATCH (signed under another tenant).
 */
public record SignatureVerdict(boolean valid, String reason, String signer, String signedAt, String keyId, String tenant) {

    public static final String OK = "OK";
    public static final String DIGEST_MISMATCH = "DIGEST_MISMATCH";
    public static final String BAD_SIGNATURE = "BAD_SIGNATURE";
    public static final String UNKNOWN_KEY = "UNKNOWN_KEY";
    public static final String ALGORITHM_UNSUPPORTED = "ALGORITHM_UNSUPPORTED";
    public static final String TENANT_MISMATCH = "TENANT_MISMATCH";

    public static SignatureVerdict of(String reason, SignedDocument signed) {
        return new SignatureVerdict(OK.equals(reason), reason, signed.signer(), signed.signedAt(), signed.keyId(), signed.tenant());
    }

    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("valid", valid);
        out.put("reason", reason);
        out.put("signer", signer);
        out.put("signedAt", signedAt);
        out.put("keyId", keyId);
        out.put("tenant", tenant);
        return out;
    }
}
