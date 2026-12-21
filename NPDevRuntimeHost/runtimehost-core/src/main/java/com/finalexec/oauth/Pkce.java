package com.finalexec.oauth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * SURF-8: PKCE (RFC 7636, S256 only) and the random/hash helpers the OAuth server needs.
 * Complete -- copy as is. Test vector (RFC 7636 appendix B):
 * verifier {@code dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk} gives challenge
 * {@code E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM}.
 */
public final class Pkce {

    /** RFC 7636 §4.1: 43..128 chars of [A-Z a-z 0-9 - . _ ~]. */
    private static final Pattern VERIFIER = Pattern.compile("^[A-Za-z0-9\\-._~]{43,128}$");
    /** A S256 challenge is base64url(32 bytes) without padding = 43 chars. */
    private static final Pattern CHALLENGE = Pattern.compile("^[A-Za-z0-9\\-_]{43}$");
    private static final SecureRandom RANDOM = new SecureRandom();

    private Pkce() {
    }

    public static boolean isValidChallenge(String challenge) {
        return challenge != null && CHALLENGE.matcher(challenge).matches();
    }

    public static String challengeOf(String verifier) {
        return base64Url(sha256(verifier.getBytes(StandardCharsets.US_ASCII)));
    }

    /** Constant-time comparison; false for a malformed verifier. */
    public static boolean verify(String verifier, String challenge) {
        if (verifier == null || challenge == null || !VERIFIER.matcher(verifier).matches()) {
            return false;
        }
        return MessageDigest.isEqual(
                challengeOf(verifier).getBytes(StandardCharsets.US_ASCII),
                challenge.getBytes(StandardCharsets.US_ASCII));
    }

    /** 32 random bytes, base64url, no padding: codes, consent ids, refresh tokens. */
    public static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return base64Url(bytes);
    }

    /** What the database stores instead of a refresh token. 64 lowercase hex chars. */
    public static String sha256Hex(String value) {
        return HexFormat.of().formatHex(sha256(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] sha256(byte[] in) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(in);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
