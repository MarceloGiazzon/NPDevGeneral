package com.npdev.kernel.ports;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REG-383: a detached signature over a document -- the document itself is NOT embedded (the app keeps
 * its own copy). {@code digest} is the SHA-256 (hex) of the canonical document bytes, {@code kind} how
 * they were canonicalised (text|bytes|json), {@code signature} the Base64 signature over
 * {@link SignatureDocuments#signingMessage}, so the signer label, actor, tenant, time and key id are
 * all covered. {@code actor} and {@code tenant} are empty strings when the call had none.
 */
public record SignedDocument(
        String algorithm,
        String keyId,
        String kind,
        String digest,
        String signer,
        String actor,
        String tenant,
        String signedAt,
        String signature
) {

    public static final String ED25519 = "Ed25519";

    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("algorithm", algorithm);
        out.put("keyId", keyId);
        out.put("kind", kind);
        out.put("digest", digest);
        out.put("signer", signer);
        out.put("actor", actor);
        out.put("tenant", tenant);
        out.put("signedAt", signedAt);
        out.put("signature", signature);
        return out;
    }

    /** Reads what {@link #toMap()} wrote; a missing or non-text member is SIGNATURE_ARGS_INVALID. */
    public static SignedDocument fromMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            throw SignatureException.args("the signature must be the map that sign returned");
        }
        return new SignedDocument(
                required(map, "algorithm"),
                required(map, "keyId"),
                required(map, "kind"),
                required(map, "digest"),
                required(map, "signer"),
                optional(map, "actor"),
                optional(map, "tenant"),
                required(map, "signedAt"),
                required(map, "signature"));
    }

    private static String required(Map<?, ?> map, String key) {
        String text = optional(map, key);
        if (text.isBlank()) {
            throw SignatureException.args("the signature has no '" + key + "'");
        }
        return text;
    }

    private static String optional(Map<?, ?> map, String key) {
        Object v = map.get(key);
        if (v == null) {
            return "";
        }
        if (!(v instanceof CharSequence)) {
            throw SignatureException.args("the signature member '" + key + "' must be text");
        }
        return v.toString();
    }
}
