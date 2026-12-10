package com.npdev.kernel.ports;

import com.npdev.kernel.CapabilityErrorKind;

import java.util.Map;

/**
 * REG-383: a refusal from the {@link SignatureCapability} port -- a stable machine {@code code}
 * (SIGNATURE_*), a developer-facing message that never carries key material, and the kernel's
 * {@link CapabilityErrorKind} (CONTRACT for a caller mistake, PERMANENT for an environment fault such
 * as an unreadable key). A tampered document is NOT an exception: {@link SignatureVerdict} reports it.
 */
public final class SignatureException extends RuntimeException {

    private final String code;
    private final CapabilityErrorKind kind;
    private final Map<String, Object> details;

    public SignatureException(String code, String message, CapabilityErrorKind kind) {
        this(code, message, kind, Map.of());
    }

    public SignatureException(String code, String message, CapabilityErrorKind kind, Map<String, Object> details) {
        super(message);
        this.code = code;
        this.kind = kind;
        this.details = details == null ? Map.of() : Map.copyOf(details);
    }

    public static SignatureException args(String message) {
        return new SignatureException("SIGNATURE_ARGS_INVALID", message, CapabilityErrorKind.CONTRACT);
    }

    public String code() {
        return code;
    }

    public CapabilityErrorKind kind() {
        return kind;
    }

    public Map<String, Object> details() {
        return details;
    }
}
