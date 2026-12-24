package com.npdev.kernel.ports;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The path the auth and limit filters decide on must be the path the router matches, not the text that was sent. */
class RequestPathsTest {

    @Test
    void anEncodedOrParameterisedApiPathIsStillAnApiPath() {
        assertEquals("/api/concepts/Order", RequestPaths.routed("/%61pi/concepts/Order", ""));
        assertEquals("/api/concepts/Order", RequestPaths.routed("/api;a=1/concepts/Order", ""));
        assertEquals("/api/concepts/Order", RequestPaths.routed("/a%70i/%63oncepts;x/Order", ""));
        assertEquals("/api/concepts/Order", RequestPaths.routed("//api//concepts/Order", ""));
        assertEquals("/api/concepts/Order", RequestPaths.routed("/app/api/concepts/Order", "/app"));
    }

    @Test
    void aPlainPathComesBackAsItWas() {
        assertEquals("/api/auth/login", RequestPaths.routed("/api/auth/login", ""));
        assertEquals("/api/auth/login/", RequestPaths.routed("/api/auth/login/", null));
        assertEquals("/", RequestPaths.routed("/", ""));
        assertEquals("/", RequestPaths.routed("", ""));
        assertNull(RequestPaths.routed(null, ""));
    }

    @Test
    void dotSegmentsStayBecauseTheRouterDoesNotResolveThem() {
        assertEquals("/api/concepts/..", RequestPaths.routed("/api/concepts/..", ""));
        assertEquals("/api/hooks/../concepts", RequestPaths.routed("/api/hooks/%2e%2e/concepts", ""));
    }

    @Test
    void decodingIsUtf8AndABrokenEscapeStaysAsWritten() {
        assertEquals("/api/q/João+Silva", RequestPaths.routed("/api/q/Jo%C3%A3o+Silva", ""));
        assertEquals("/api/q/50%", RequestPaths.routed("/%61pi/q/50%", ""));
        assertEquals("/api/q/%zz", RequestPaths.routed("/api/q/%zz", ""));
    }
}
