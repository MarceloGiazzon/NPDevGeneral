package com.finalexec.oauth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SURF-8: PKCE (RFC 7636, S256 only) and the token/hash helpers. */
class PkceTest {

    /** RFC 7636 appendix B. */
    private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    private static final String CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";

    @Test
    void rfc7636AppendixBVectorMatches() {
        assertEquals(CHALLENGE, Pkce.challengeOf(VERIFIER));
        assertTrue(Pkce.verify(VERIFIER, CHALLENGE));
    }

    @Test
    void aWrongVerifierIsRejected() {
        assertFalse(Pkce.verify(VERIFIER.substring(1) + "A", CHALLENGE));
        assertFalse(Pkce.verify("x".repeat(43), CHALLENGE));
    }

    @Test
    void aMalformedVerifierIsRejectedEvenWhenItsHashMatches() {
        // 42 chars (too short), 129 chars (too long), a forbidden character, null.
        assertFalse(Pkce.verify("a".repeat(42), Pkce.challengeOf("a".repeat(42))));
        assertFalse(Pkce.verify("a".repeat(129), Pkce.challengeOf("a".repeat(129))));
        String bad = "a".repeat(42) + "+";
        assertFalse(Pkce.verify(bad, Pkce.challengeOf(bad)));
        assertFalse(Pkce.verify(null, CHALLENGE));
        assertFalse(Pkce.verify(VERIFIER, null));
    }

    @Test
    void theChallengeMustBeExactlyAS256Digest() {
        assertTrue(Pkce.isValidChallenge(CHALLENGE));
        assertFalse(Pkce.isValidChallenge(null));
        assertFalse(Pkce.isValidChallenge(""));
        assertFalse(Pkce.isValidChallenge(CHALLENGE.substring(1)));
        assertFalse(Pkce.isValidChallenge(CHALLENGE + "A"));
        // Padding and the standard-base64 alphabet are not base64url.
        assertFalse(Pkce.isValidChallenge(CHALLENGE.substring(0, 42) + "="));
        assertFalse(Pkce.isValidChallenge(CHALLENGE.substring(0, 42) + "+"));
        // The plain method would send the verifier itself (43 chars of the verifier alphabet);
        // a verifier containing "." or "~" is therefore not a valid S256 challenge.
        assertFalse(Pkce.isValidChallenge("a".repeat(42) + "."));
    }

    @Test
    void randomTokensAreUrlSafeLongAndUnique() {
        String a = Pkce.randomToken();
        String b = Pkce.randomToken();
        assertNotEquals(a, b);
        assertEquals(43, a.length(), "32 bytes, base64url, no padding");
        assertTrue(a.matches("[A-Za-z0-9_-]{43}"));
    }

    @Test
    void sha256HexIsLowercase64CharsAndMatchesAKnownVector() {
        // SHA-256("abc") from FIPS 180-2.
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Pkce.sha256Hex("abc"));
        assertEquals(64, Pkce.sha256Hex(Pkce.randomToken()).length());
    }
}
