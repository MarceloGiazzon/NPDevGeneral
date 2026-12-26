package com.finalexec.notify.webpush;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The endpoint is what a browser sends and what the server then POSTs to: the allow-list is the SSRF guard. */
class PushEndpointPolicyTest {

    private final PushEndpointPolicy policy = new PushEndpointPolicy(List.of(), null);

    @Test
    void thePushServicesOfTheMajorBrowsersAreAccepted() {
        for (String endpoint : new String[] {
                "https://fcm.googleapis.com/fcm/send/abc:def",
                "https://updates.push.services.mozilla.com/wpush/v2/gAAAA",
                "https://web.push.apple.com/QGZ",
                "https://wns2-bl2p.notify.windows.com/w/?token=BQY",
                "https://fcm.googleapis.com:443/fcm/send/abc"}) {
            assertTrue(policy.accept(endpoint).isPresent(), endpoint);
        }
    }

    @Test
    void everythingElseIsRefused() {
        for (String endpoint : new String[] {
                "http://fcm.googleapis.com/fcm/send/abc",
                "https://fcm.googleapis.com:8443/x",
                "https://user@fcm.googleapis.com/x",
                "https://fcm.googleapis.com/x#fragment",
                "https://fcm.googleapis.com.example.net/x",
                "https://notfcm.googleapis.com/x",
                "https://push.apple.com/x",
                "https://evilpush.apple.com/x",
                "https://example.net/x",
                "https://127.0.0.1/x",
                "http://127.0.0.1:8080/x",
                "https://localhost/x",
                "https://[::1]/x",
                "https://169.254.169.254/latest/meta-data",
                "https://10.0.0.5/x",
                "ftp://fcm.googleapis.com/x",
                "file:///etc/passwd",
                "https://fcm.googleapis.com/a b",
                "https://fcm.googleapis.com/" + "a".repeat(PushEndpointPolicy.MAX_LENGTH),
                "",
                null}) {
            assertFalse(policy.accept(endpoint).isPresent(), String.valueOf(endpoint));
        }
    }

    @Test
    void anAllowedNameThatPointsInsideIsNotPostedTo() {
        URI endpoint = URI.create("https://fcm.googleapis.com/x");
        for (String inside : new String[] {"127.0.0.1", "10.0.0.1", "192.168.1.10", "172.16.0.1", "169.254.1.1",
                "100.64.0.1", "0.0.0.0", "224.0.0.1", "::1", "fd00::1", "fe80::1"}) {
            assertFalse(new PushEndpointPolicy(List.of(), host -> new InetAddress[] {InetAddress.getByName(inside)})
                    .resolvesOutside(endpoint), inside);
        }
        assertTrue(new PushEndpointPolicy(List.of(), host -> new InetAddress[] {InetAddress.getByName("93.184.216.34")})
                .resolvesOutside(endpoint));
        assertFalse(new PushEndpointPolicy(List.of(), host -> {
            throw new UnknownHostException(host);
        }).resolvesOutside(endpoint));
    }

    @Test
    void anOperatorCanAddAHostAndOnlyAnExplicitLoopbackMayBePlainHttp() {
        PushEndpointPolicy extended = new PushEndpointPolicy(List.of("push.example.org", " 127.0.0.1 "), null);

        assertTrue(extended.accept("https://push.example.org/x").isPresent());
        assertFalse(extended.accept("http://push.example.org/x").isPresent());
        assertTrue(extended.accept("http://127.0.0.1:5050/push/1").isPresent());
        assertFalse(extended.accept("http://localhost:5050/push/1").isPresent());
    }
}
