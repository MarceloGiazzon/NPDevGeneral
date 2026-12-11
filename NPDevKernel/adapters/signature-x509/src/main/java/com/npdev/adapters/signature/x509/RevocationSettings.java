package com.npdev.adapters.signature.x509;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;

/**
 * How the {@code signature-x509} adapter asks whether a certificate was revoked (REG-384 slice 2).
 *
 * @param mode             {@code OFF}: never ask (development only); {@code SOFT}: ask, a revoked certificate is refused, an answer
 *                         that cannot be had (network down, no OCSP/CRL address, a bad or stale response) is a warning
 *                         ({@code revocation:"unknown"} on a still valid verdict); {@code HARD}: no answer is no verdict --
 *                         {@code REVOCATION_UNKNOWN}, invalid
 * @param cacheDir         where validated OCSP responses and CRLs are kept between calls (the app's {@code data/} folder, which
 *                         regeneration never deletes); {@code null} keeps nothing
 * @param timeout          one network call: connect, each read, and the whole download
 * @param maxResponseBytes the largest OCSP response or CRL that will be read
 * @param maxCacheAge      the longest a kept answer is trusted, even when its own validity runs longer
 */
public record RevocationSettings(Mode mode, Path cacheDir, Duration timeout, int maxResponseBytes, Duration maxCacheAge) {

    public enum Mode {
        OFF, SOFT, HARD;

        /** A blank value is the default (SOFT); anything else that is not off|soft|hard is an error, never a guess. */
        public static Mode parse(String text) {
            String value = text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
            return switch (value) {
                case "", "soft" -> SOFT;
                case "off" -> OFF;
                case "hard" -> HARD;
                default -> throw new IllegalArgumentException("npdev.signature.revocation='" + text + "' is not one of off|soft|hard");
            };
        }
    }

    public static final int DEFAULT_MAX_RESPONSE_BYTES = 16 * 1024 * 1024;

    public RevocationSettings {
        if (mode == null || timeout == null || timeout.isNegative() || timeout.isZero() || maxResponseBytes <= 0
                || maxCacheAge == null || maxCacheAge.isNegative()) {
            throw new IllegalArgumentException("invalid revocation settings");
        }
    }

    /** SOFT, nothing kept on disk, 5 s per call, 16 MiB at most, a kept answer trusted for at most 24 h. */
    public static RevocationSettings defaults() {
        return new RevocationSettings(Mode.SOFT, null, Duration.ofSeconds(5), DEFAULT_MAX_RESPONSE_BYTES, Duration.ofHours(24));
    }

    public RevocationSettings withMode(Mode other) {
        return new RevocationSettings(other, cacheDir, timeout, maxResponseBytes, maxCacheAge);
    }

    public RevocationSettings withCacheDir(Path directory) {
        return new RevocationSettings(mode, directory, timeout, maxResponseBytes, maxCacheAge);
    }

    public RevocationSettings withTimeout(Duration other) {
        return new RevocationSettings(mode, cacheDir, other, maxResponseBytes, maxCacheAge);
    }

    public RevocationSettings withMaxResponseBytes(int other) {
        return new RevocationSettings(mode, cacheDir, timeout, other, maxCacheAge);
    }
}
