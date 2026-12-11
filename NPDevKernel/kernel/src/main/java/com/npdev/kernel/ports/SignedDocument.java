package com.npdev.kernel.ports;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REG-383: a detached signature over a document -- the document itself is NOT embedded (the app keeps
 * its own copy). {@code digest} is the SHA-256 (hex) of the canonical document bytes, {@code kind} how
 * they were canonicalised (text|bytes|json), {@code signature} the Base64 signature over
 * {@link SignatureDocuments#signingMessage}, so the signer label, actor, tenant, time and key id are
 * all covered. {@code actor} and {@code tenant} are empty strings when the call had none.
 *
 * <p>REG-384 slice 4: a signature made OUTSIDE the app (a {@code .p7s} next to a PDF, signed by a person with their own
 * certificate) has no NPDev envelope and no record fields of its own. It is passed with {@code algorithm} =
 * {@link #EXTERNAL_CMS} and only {@code signature} (the Base64 or PEM of the detached CMS); every other member is optional
 * and, when given, is the caller's CLAIM -- the signature does not cover it. A certificate-based adapter verifies it
 * against the real bytes; {@code signature-inproc} answers {@code ALGORITHM_UNSUPPORTED}.</p>
 *
 * <p>REG-384 slice 5 (PAdES): a signature that lives INSIDE a PDF has no separate file, so {@code sign} of a PDF returns the
 * signed PDF in the optional {@code artifact} member ({@code contentBase64}, {@code contentType}); everything else keeps its
 * meaning ({@code signature} is the Base64 of the CMS that sits in the PDF, {@code digest} the SHA-256 of the signed bytes of
 * that PDF). It is absent from {@link #toMap()} for every other signature, and {@link #fromMap} ignores it: the signed PDF is
 * what the caller passes to {@code verify} as the document. A PDF someone else signed is verified with the record
 * {@code {algorithm:"PAdES-EMBEDDED"}} ({@link #EXTERNAL_PADES}), whose signature is read out of the PDF itself.</p>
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
        String signature,
        Map<String, Object> artifact
) {

    public static final String ED25519 = "Ed25519";

    /** A detached CMS/CAdES signature that somebody else made (REG-384 slice 4); see the class comment. */
    public static final String EXTERNAL_CMS = "CMS-DETACHED";

    /** A signature embedded in the PDF itself that somebody else made (REG-384 slice 5); see the class comment. */
    public static final String EXTERNAL_PADES = "PAdES-EMBEDDED";

    public SignedDocument {
        artifact = artifact == null ? null : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(artifact));
    }

    /** A record without an artifact (every signature but a PDF's). */
    public SignedDocument(String algorithm, String keyId, String kind, String digest, String signer, String actor, String tenant,
                          String signedAt, String signature) {
        this(algorithm, keyId, kind, digest, signer, actor, tenant, signedAt, signature, null);
    }

    /** True for the record of a signature made outside the app: only {@code signature} (or the PDF itself) is meaningful in it. */
    public boolean external() {
        return EXTERNAL_CMS.equals(algorithm) || EXTERNAL_PADES.equals(algorithm);
    }

    /** The record of an external signature: only the signature is known, every claim is blank. */
    public static SignedDocument external(String signature) {
        return new SignedDocument(EXTERNAL_CMS, "", "", "", "", "", "", "", signature);
    }

    /** The record of a signature embedded in the PDF that is passed as the document: nothing else is known. */
    public static SignedDocument externalPades() {
        return new SignedDocument(EXTERNAL_PADES, "", "", "", "", "", "", "", "");
    }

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
        if (artifact != null && !artifact.isEmpty()) {
            out.put("artifact", artifact);
        }
        return out;
    }

    /** Reads what {@link #toMap()} wrote; a missing or non-text member is SIGNATURE_ARGS_INVALID. */
    public static SignedDocument fromMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            throw SignatureException.args("the signature must be the map that sign returned");
        }
        if (EXTERNAL_PADES.equals(optional(map, "algorithm"))) {
            // the signature is inside the PDF that is passed as the document: nothing else is required, every member is a claim
            return new SignedDocument(
                    EXTERNAL_PADES,
                    optional(map, "keyId"),
                    optional(map, "kind"),
                    optional(map, "digest"),
                    optional(map, "signer"),
                    optional(map, "actor"),
                    optional(map, "tenant"),
                    optional(map, "signedAt"),
                    optional(map, "signature"));
        }
        if (EXTERNAL_CMS.equals(optional(map, "algorithm"))) {
            return new SignedDocument(
                    EXTERNAL_CMS,
                    optional(map, "keyId"),
                    optional(map, "kind"),
                    optional(map, "digest"),
                    optional(map, "signer"),
                    optional(map, "actor"),
                    optional(map, "tenant"),
                    optional(map, "signedAt"),
                    required(map, "signature"));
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
