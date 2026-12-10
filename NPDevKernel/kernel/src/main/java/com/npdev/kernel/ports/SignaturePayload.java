package com.npdev.kernel.ports;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * REG-383: reads the positional arguments a flow/procedure capability-call step passes to the
 * {@code signature} capability, shared by every adapter (the way {@link MailPayload} is for mail).
 *
 * <ul>
 *   <li>{@code sign(document, signer?)}</li>
 *   <li>{@code verify(document, signature)}</li>
 * </ul>
 *
 * A flow step written with object-form args reaches an adapter as ONE map. That map is read as the named
 * form only when every key is one of the operation's argument names AND it has {@code document};
 * otherwise a lone map given to {@code sign} IS the document (a concept row is the common case).
 */
public final class SignaturePayload {

    private static final Set<String> SIGN_NAMES = Set.of("document", "signer");
    private static final Set<String> VERIFY_NAMES = Set.of("document", "signature");

    private SignaturePayload() {
    }

    /** The parsed {@code sign} arguments: the document and the optional signer label (null when absent). */
    public record SignArgs(Object document, String signer) {
    }

    /** The parsed {@code verify} arguments. */
    public record VerifyArgs(Object document, SignedDocument signature) {
    }

    public static SignArgs parseSign(List<Object> args) {
        if (args == null || args.isEmpty()) {
            throw new SignatureException(
                    "SIGNATURE_DOCUMENT_REQUIRED", "signature.sign needs a document", com.npdev.kernel.CapabilityErrorKind.CONTRACT);
        }
        if (args.size() == 1 && args.get(0) instanceof Map<?, ?> single && isNamed(single, SIGN_NAMES)) {
            return new SignArgs(single.get("document"), text(single.get("signer")));
        }
        return new SignArgs(args.get(0), args.size() > 1 ? text(args.get(1)) : null);
    }

    public static VerifyArgs parseVerify(List<Object> args) {
        if (args != null && args.size() == 1 && args.get(0) instanceof Map<?, ?> single
                && single.containsKey("document") && single.containsKey("signature") && isNamed(single, VERIFY_NAMES)) {
            return new VerifyArgs(single.get("document"), SignedDocument.fromMap(single.get("signature")));
        }
        if (args == null || args.size() < 2) {
            throw SignatureException.args("signature.verify needs the document and the signature that sign returned");
        }
        return new VerifyArgs(args.get(0), SignedDocument.fromMap(args.get(1)));
    }

    private static boolean isNamed(Map<?, ?> map, Set<String> names) {
        if (!map.containsKey("document")) {
            return false;
        }
        for (Object key : map.keySet()) {
            if (!names.contains(String.valueOf(key))) {
                return false;
            }
        }
        return true;
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
