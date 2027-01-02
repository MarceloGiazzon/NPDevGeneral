package com.finalexec.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.filter.ForwardedHeaderFilter;

import java.util.Collections;
import java.util.Enumeration;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The per-client throttles key on {@link ClientAddress#of}: the right-most {@code X-Forwarded-For} entry (the one the
 * nearest proxy appended), never the first, which any caller can write. See the class comment for the
 * {@code ForwardedHeaderFilter} case ({@code prod} profile).
 */
class ClientAddressTest {

    private static MockHttpServletRequest request(String remoteAddr, String... forwardedForLines) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/login");
        request.setRemoteAddr(remoteAddr);
        for (String line : forwardedForLines) {
            request.addHeader("X-Forwarded-For", line);
        }
        return request;
    }

    private static String behindOneProxy(HttpServletRequest request) {
        return ClientAddress.of(request, 1);
    }

    @Test
    void aNullRequestHasNoAddress() {
        assertNull(ClientAddress.of(null));
    }

    @Test
    void withoutTheHeaderTheSocketPeerIsTheClient() {
        assertEquals("10.0.0.9", ClientAddress.of(request("10.0.0.9")));
    }

    @Test
    void unsetMeansNoProxyExceptForAPeerOnThisMachine() {
        assertEquals(0, ClientAddress.trustedHops(null, "203.0.113.9"));
        assertEquals(0, ClientAddress.trustedHops(null, "10.0.0.9"));
        assertEquals(0, ClientAddress.trustedHops(null, null));
        assertEquals(1, ClientAddress.trustedHops(null, "127.0.0.1"));
        assertEquals(1, ClientAddress.trustedHops(null, "0:0:0:0:0:0:0:1"));
        assertEquals(0, ClientAddress.trustedHops(0, "127.0.0.1"), "a setting always wins");
        assertEquals(2, ClientAddress.trustedHops(2, "203.0.113.9"));
        // a tunnel or a proxy beside the app: its own entry is the client
        assertEquals("203.0.113.5", ClientAddress.of(request("127.0.0.1", "6.6.6.6, 203.0.113.5")));
    }

    /** SEC-APPS-6: with no proxy in front, the header is the caller's own text and must not pick the bucket. */
    @Test
    void aClientThatConnectsDirectlyCannotChooseItsOwnAddress() {
        assertEquals("203.0.113.9", ClientAddress.of(request("203.0.113.9", "6.6.6.6")));
        assertEquals("10.0.0.9", ClientAddress.of(request("10.0.0.9", "1.1.1.1, 2.2.2.2")));
    }

    @Test
    void aSingleEntryIsTheClient() {
        assertEquals("203.0.113.5", behindOneProxy(request("10.0.0.9", "203.0.113.5")));
    }

    @Test
    void theRightMostEntryWinsSoSpoofedLeadingEntriesDoNotChangeTheBucket() {
        String viaProxy = "203.0.113.5";
        assertEquals(viaProxy, behindOneProxy(request("10.0.0.9", "1.1.1.1, " + viaProxy)));
        assertEquals(viaProxy, behindOneProxy(request("10.0.0.9", "9.9.9.9, 8.8.8.8, 7.7.7.7, " + viaProxy)));
        assertEquals(viaProxy, behindOneProxy(request("10.0.0.9", "attacker-picked-" + System.nanoTime() + ", " + viaProxy)));
    }

    @Test
    void blankEntriesAreSkippedFromTheRight() {
        assertEquals("203.0.113.5", behindOneProxy(request("10.0.0.9", "1.1.1.1, 203.0.113.5, ,  ,")));
        assertEquals("203.0.113.5", behindOneProxy(request("10.0.0.9", "  203.0.113.5  ")));
    }

    @Test
    void aHeaderWithNothingUsableFallsBackToTheSocketPeer() {
        assertEquals("10.0.0.9", behindOneProxy(request("10.0.0.9", "")));
        assertEquals("10.0.0.9", behindOneProxy(request("10.0.0.9", "   ")));
        assertEquals("10.0.0.9", behindOneProxy(request("10.0.0.9", ", ,")));
    }

    @Test
    void whenAProxyAddsASecondHeaderLineTheNewestLineIsTheOneItWrote() {
        assertEquals("203.0.113.5", behindOneProxy(request("10.0.0.9", "6.6.6.6", "203.0.113.5")));
        // an empty last line does not erase what an earlier line carried
        assertEquals("6.6.6.6", behindOneProxy(request("10.0.0.9", "6.6.6.6", " ")));
    }

    @Test
    void anOversizedEntryIsClippedSoItCannotBloatABucketKey() {
        String junk = "x".repeat(500);
        assertEquals(ClientAddress.MAX_LENGTH, behindOneProxy(request("10.0.0.9", "1.1.1.1, " + junk)).length());
    }

    @Test
    void rightMostEntryHandlesTheEdgeShapes() {
        String chain = "6.6.6.6, 203.0.113.5, 10.1.1.1";
        assertEquals("203.0.113.5", ClientAddress.of(request("10.0.0.9", chain), 2), "two proxies: skip the inner one");
        assertEquals("203.0.113.5", ClientAddress.of(request("10.0.0.9", "6.6.6.6, 203.0.113.5", "10.1.1.1"), 2));
        assertEquals("6.6.6.6", ClientAddress.of(request("10.0.0.9", chain), 9), "a chain shorter than configured");
        assertEquals("10.0.0.9", ClientAddress.of(request("10.0.0.9", chain), 0), "no proxy: the header is ignored");
        assertNull(ClientAddress.configuredHops(null));
        assertNull(ClientAddress.configuredHops("many"));
        assertEquals(0, ClientAddress.configuredHops("-1"));
        assertEquals(3, ClientAddress.configuredHops(" 3 "));

        assertNull(ClientAddress.rightMostEntry(null));
        assertNull(ClientAddress.rightMostEntry(""));
        assertNull(ClientAddress.rightMostEntry(","));
        assertEquals("a", ClientAddress.rightMostEntry("a"));
        assertEquals("b", ClientAddress.rightMostEntry("a,b"));
        assertEquals("a", ClientAddress.rightMostEntry("a,,"));
        assertEquals("[2001:db8::1]:443", ClientAddress.rightMostEntry("x, [2001:db8::1]:443"));
    }

    /** A wrapper that hides the header and answers a different peer, like Spring's ForwardedHeaderFilter does. */
    private static final class HidingWrapper extends HttpServletRequestWrapper {
        private final String spoofedRemoteAddr;

        HidingWrapper(HttpServletRequest request, String spoofedRemoteAddr) {
            super(request);
            this.spoofedRemoteAddr = spoofedRemoteAddr;
        }

        @Override
        public String getHeader(String name) {
            return "X-Forwarded-For".equalsIgnoreCase(name) ? null : super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            return "X-Forwarded-For".equalsIgnoreCase(name) ? Collections.emptyEnumeration() : super.getHeaders(name);
        }

        @Override
        public String getRemoteAddr() {
            return spoofedRemoteAddr;
        }
    }

    @Test
    void aWrapperThatHidesTheHeaderAndRewritesThePeerDoesNotHideTheProxyEntry() {
        MockHttpServletRequest container = request("10.0.0.9", "1.1.1.1, 203.0.113.5");
        assertEquals("203.0.113.5", behindOneProxy(new HidingWrapper(container, "1.1.1.1")));
    }

    @Test
    void aWrapperOverNoHeaderStillFallsBackToTheContainersSocketPeerNotTheWrappersAnswer() {
        MockHttpServletRequest container = request("10.0.0.9");
        assertEquals("10.0.0.9", ClientAddress.of(new HidingWrapper(container, "6.6.6.6")));
    }

    /**
     * The real thing, in the {@code prod} profile's shape: {@code ForwardedHeaderFilter} makes {@code getRemoteAddr()}
     * the FIRST {@code X-Forwarded-For} token and hides the header, so a throttle that read either of them keyed on a
     * value the caller chose.
     */
    @Test
    void underSpringsForwardedHeaderFilterTheKeyIsStillTheProxyAppendedEntry() throws Exception {
        MockHttpServletRequest container = request("10.0.0.9", "1.1.1.1, 203.0.113.5");
        AtomicReference<HttpServletRequest> seenByTheApp = new AtomicReference<>();

        new ForwardedHeaderFilter().doFilter(container, new org.springframework.mock.web.MockHttpServletResponse(),
                (req, res) -> seenByTheApp.set((HttpServletRequest) req));

        HttpServletRequest wrapped = seenByTheApp.get();
        assertEquals("1.1.1.1", wrapped.getRemoteAddr(), "premise: Spring's filter answers the spoofable first entry");
        assertNull(wrapped.getHeader("X-Forwarded-For"), "premise: Spring's filter hides the header");
        assertEquals("203.0.113.5", behindOneProxy(wrapped));
    }
}
