package com.finalexec.oauth;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SURF-8: which redirect URIs may be registered and when a request's redirect_uri matches. */
class RedirectUriRulesTest {

    private static final String CLAUDE = "https://claude.ai/api/mcp/auth_callback";

    @Test
    void theClaudeCallbackIsRegistrableExactlyAsPublished() {
        assertTrue(RedirectUriRules.registrable(CLAUDE, List.of()));
        assertTrue(RedirectUriRules.registrable(CLAUDE, null));
    }

    @Test
    void lookalikesOfTheClaudeCallbackAreRefused() {
        for (String uri : List.of(
                "http://claude.ai/api/mcp/auth_callback",
                "https://claude.ai.evil.com/api/mcp/auth_callback",
                "https://evil.com/claude.ai/api/mcp/auth_callback",
                "https://claude.ai/api/mcp/auth_callback/",
                "https://claude.ai/api/mcp/auth_callback?x=1",
                "https://claude.ai/api/mcp/auth_callback#frag",
                "https://CLAUDE.ai/api/mcp/auth_callback",
                "https://claude.ai@evil.com/api/mcp/auth_callback",
                "https://claude.ai:444/api/mcp/auth_callback")) {
            assertFalse(RedirectUriRules.registrable(uri, List.of()), uri);
        }
    }

    @Test
    void loopbackCallbacksAreRegistrableOnAnyPortForBothHosts() {
        for (String uri : List.of(
                "http://localhost/callback",
                "http://localhost:1/callback",
                "http://localhost:54321/callback",
                "http://127.0.0.1/callback",
                "http://127.0.0.1:65535/callback")) {
            assertTrue(RedirectUriRules.registrable(uri, List.of()), uri);
        }
    }

    @Test
    void loopbackIsOnlyTheCallbackPathWithNothingElse() {
        for (String uri : List.of(
                "http://localhost:1/callback/x",
                "http://localhost:1/callbacks",
                "http://localhost:1/",
                "http://localhost:1",
                "http://localhost:1/callback?code=1",
                "http://localhost:1/callback#frag",
                "http://user@localhost:1/callback",
                "https://localhost:1/callback",
                "http://localhost.evil.com:1/callback",
                "http://127.0.0.2:1/callback",
                "http://[::1]:1/callback",
                "http://0.0.0.0:1/callback",
                "ftp://localhost/callback")) {
            assertFalse(RedirectUriRules.registrable(uri, List.of()), uri);
            assertFalse(RedirectUriRules.isLoopback(uri), uri);
        }
    }

    @Test
    void extraRedirectUrisMustBeHttpsAndAnExactEntryOfTheModel() {
        List<String> extras = List.of("https://app.example.com/cb", "http://insecure.example.com/cb");
        assertTrue(RedirectUriRules.registrable("https://app.example.com/cb", extras));
        assertFalse(RedirectUriRules.registrable("https://app.example.com/cb/", extras));
        assertFalse(RedirectUriRules.registrable("https://app.example.com/other", extras));
        assertFalse(RedirectUriRules.registrable("https://app.example.com/cb", List.of()));
        // An http entry in the list is still not enough: extras are https only.
        assertFalse(RedirectUriRules.registrable("http://insecure.example.com/cb", extras));
    }

    @Test
    void nullsAreNeverRegistrableNorMatching() {
        assertFalse(RedirectUriRules.registrable(null, List.of(CLAUDE)));
        assertFalse(RedirectUriRules.matches(null, CLAUDE));
        assertFalse(RedirectUriRules.matches(CLAUDE, null));
    }

    @Test
    void aRequestMatchesTheRegisteredUriExactly() {
        assertTrue(RedirectUriRules.matches(CLAUDE, CLAUDE));
        assertFalse(RedirectUriRules.matches(CLAUDE, CLAUDE + "/"));
        assertFalse(RedirectUriRules.matches(CLAUDE, "https://claude.ai/api/mcp/auth_callback?x=1"));
        assertFalse(RedirectUriRules.matches(CLAUDE, "http://claude.ai/api/mcp/auth_callback"));
        assertFalse(RedirectUriRules.matches(CLAUDE, "https://claude.ai.evil.com/api/mcp/auth_callback"));
    }

    @Test
    void aLoopbackRequestMayChangeThePortButNotTheHostOrPath() {
        assertTrue(RedirectUriRules.matches("http://localhost:1111/callback", "http://localhost:2222/callback"));
        assertTrue(RedirectUriRules.matches("http://127.0.0.1:1111/callback", "http://127.0.0.1:2222/callback"));
        assertTrue(RedirectUriRules.matches("http://127.0.0.1/callback", "http://127.0.0.1:9/callback"));
        assertTrue(RedirectUriRules.matches("http://LOCALHOST:1/callback", "http://localhost:2/callback"));
        // localhost and 127.0.0.1 are different registered hosts.
        assertFalse(RedirectUriRules.matches("http://localhost:1111/callback", "http://127.0.0.1:1111/callback"));
        assertFalse(RedirectUriRules.matches("http://localhost:1111/callback", "http://localhost:2222/callback/x"));
        assertFalse(RedirectUriRules.matches("http://localhost:1111/callback", "http://localhost:2222/other"));
        assertFalse(RedirectUriRules.matches("http://localhost:1111/callback", "https://localhost:2222/callback"));
        assertFalse(RedirectUriRules.matches("http://localhost:1111/callback", "http://localhost.evil.com:2222/callback"));
        assertFalse(RedirectUriRules.matches("http://localhost:1111/callback", "http://localhost:2222/callback#f"));
    }

    @Test
    void aNonLoopbackRegisteredUriNeverIgnoresThePort() {
        assertFalse(RedirectUriRules.matches("https://app.example.com/cb", "https://app.example.com:8443/cb"));
    }

    @Test
    void hostOfIsWhatTheConsentPageShowsInBold() {
        assertEquals("claude.ai", RedirectUriRules.hostOf(CLAUDE));
        assertEquals("localhost", RedirectUriRules.hostOf("http://localhost:5555/callback"));
        assertEquals("?", RedirectUriRules.hostOf("not a uri"));
        assertEquals("?", RedirectUriRules.hostOf(null));
    }
}
