package com.finalexec.config;

import org.apache.catalina.Valve;
import org.apache.catalina.core.StandardContext;
import org.apache.catalina.core.StandardHost;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.embedded.tomcat.TomcatContextCustomizer;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServer;

import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F5e: an error Tomcat answers by itself (e.g. {@code /%00}) shows the app's own static error page. The live proof is a
 * real request against a booted app; this pins the two seams: the customizer installs the valve on the host (instance in
 * the pipeline AND named as the host's errorReportValveClass, so the stock one is never added beside it), and the valve
 * picks the app's page for the status. Runs inside an assembled app, whose classpath carries static/error/*.html
 * (ErrorPagesEmitter writes them into every app).
 */
class BrandedErrorPageConfigTest {

    @Test
    void theCustomizerInstallsTheBrandedValveOnTheHost() {
        TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory();
        new BrandedErrorPageConfig().brandedTomcatErrorReport().customize(factory);
        assertEquals(1, factory.getTomcatContextCustomizers().size(), "one context customizer is registered");

        StandardHost host = new StandardHost();
        host.setName("localhost");
        StandardContext context = new StandardContext();
        context.setName("");
        context.setPath("");
        host.addChild(context);
        for (TomcatContextCustomizer customizer : factory.getTomcatContextCustomizers()) {
            customizer.customize(context);
        }
        assertEquals(BrandedErrorReportValve.class.getName(), host.getErrorReportValveClass(),
                "named as the host's error valve, so StandardHost does not add the stock one at start");
        Valve[] valves = host.getPipeline().getValves();
        assertTrue(Arrays.stream(valves).anyMatch(v -> v instanceof BrandedErrorReportValve), "the instance is in the pipeline");
    }

    @Test
    void theValveHidesTheServerAndTheReport() {
        BrandedErrorReportValve valve = new BrandedErrorReportValve();
        assertFalse(valve.isShowServerInfo(), "never names the server");
        assertFalse(valve.isShowReport(), "never shows an exception report");
    }

    @Test
    void theValvePicksTheAppsOwnPageForTheStatus() {
        byte[] badRequest = BrandedErrorReportValve.pageFor(400);
        byte[] notFound = BrandedErrorReportValve.pageFor(404);
        byte[] serverError = BrandedErrorReportValve.pageFor(503);
        assertNotNull(badRequest, "static/error/4xx.html is on an app's classpath");
        assertNotNull(notFound, "static/error/404.html (or 4xx.html)");
        assertNotNull(serverError, "static/error/5xx.html");
        for (byte[] page : new byte[][] {badRequest, notFound, serverError}) {
            String html = new String(page, StandardCharsets.UTF_8);
            assertTrue(html.toLowerCase().startsWith("<!doctype html"), "a whole HTML page");
            assertFalse(html.contains("Apache Tomcat"), "the app's page, not Tomcat's");
        }
    }

    @Test
    void aRequestTomcatRefusesItselfGetsTheAppsPageOnARealServer() throws Exception {
        // The production path end to end: Spring Boot's Tomcat factory, this config's customizer, a real socket.
        TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory(0);
        new BrandedErrorPageConfig().brandedTomcatErrorReport().customize(factory);
        WebServer server = factory.getWebServer();
        server.start();
        try (Socket socket = new Socket("127.0.0.1", server.getPort())) {
            // a raw request line: an HTTP client would refuse to send %00 itself
            socket.getOutputStream().write("GET /%00 HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            InputStream in = socket.getInputStream();
            String response = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(response.startsWith("HTTP/1.1 400"), response.lines().findFirst().orElse(""));
            assertTrue(response.toLowerCase().contains("<!doctype html"), "a whole HTML page is the body");
            assertFalse(response.contains("Apache Tomcat") || response.contains("HTTP Status 400"),
                    "the app's page, not Tomcat's report:\n" + response);
        } finally {
            server.stop();
        }
    }
}
