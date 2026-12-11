package com.npdev.adapters.signature.x509;

import java.net.URI;
import java.time.Duration;

/**
 * Whether and where {@code sign} asks a time stamp authority (RFC 3161) to vouch for WHEN a signature existed (REG-384 slice 3).
 * Off by default: a signature then has no trusted time and a certificate that expires after signing makes it
 * {@code CERT_EXPIRED}. With an address, every signature carries a time stamp token (CAdES-B-T) and keeps verifying after the
 * certificate expires. The address is the operator's own setting, never read from a model or a signature; it must be
 * {@code http} or {@code https}.
 *
 * @param url              the authority's address, or {@code null} for no time stamp
 * @param timeout          one call: connect, each read, and the whole answer
 * @param maxResponseBytes the largest answer that will be read (a token is a few kilobytes)
 */
public record TimestampSettings(URI url, Duration timeout, int maxResponseBytes) {

    public static final int DEFAULT_MAX_RESPONSE_BYTES = 1024 * 1024;

    public TimestampSettings {
        if (timeout == null || timeout.isNegative() || timeout.isZero() || maxResponseBytes <= 0) {
            throw new IllegalArgumentException("invalid timestamp settings");
        }
        if (url != null && !RevocationFetcher.callable(url)) {
            throw new IllegalArgumentException("npdev.signature.timestamp.url='" + url + "' is not an http or https address");
        }
    }

    /** No time stamp. */
    public static TimestampSettings none() {
        return new TimestampSettings(null, Duration.ofSeconds(10), DEFAULT_MAX_RESPONSE_BYTES);
    }

    /** A blank address is "no time stamp"; anything else must be an http(s) address (a typo refuses the boot, never goes unnoticed). */
    public static TimestampSettings of(String address, Duration timeout) {
        String text = address == null ? "" : address.trim();
        if (text.isEmpty()) {
            return none().withTimeout(timeout);
        }
        URI uri;
        try {
            uri = URI.create(text);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("npdev.signature.timestamp.url='" + address + "' is not an address", e);
        }
        return new TimestampSettings(uri, timeout, DEFAULT_MAX_RESPONSE_BYTES);
    }

    public boolean enabled() {
        return url != null;
    }

    public TimestampSettings withTimeout(Duration other) {
        return new TimestampSettings(url, other, maxResponseBytes);
    }

    public TimestampSettings withUrl(String address) {
        return of(address, timeout);
    }
}
