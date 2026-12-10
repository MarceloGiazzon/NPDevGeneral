package com.finalexec.config;

import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ErrorReportValve;
import org.apache.coyote.ActionCode;

import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * F5e (frontend close-out 2026-12-09, A11Y leftover): a request Tomcat refuses before Spring ever sees it -- a URI with
 * {@code %00}, an undecodable path -- was answered with Tomcat's own unbranded "HTTP Status 400 -- Bad Request" page (its
 * {@link ErrorReportValve}, which also names the server). Spring's error pages ({@code static/error/4xx.html},
 * {@code 5xx.html}, {@code 404.html}, written into every app by ErrorPagesEmitter) never get the chance. This valve takes
 * the host's place and answers those errors with the same static page the app already shows, carrying no exception
 * detail and no server name. A response Spring already wrote is left alone (the content-written check), and when the
 * page is missing from the classpath the stock report still applies, with the server name and the stack hidden.
 */
public class BrandedErrorReportValve extends ErrorReportValve {

    public BrandedErrorReportValve() {
        setShowReport(false);
        setShowServerInfo(false);
    }

    @Override
    protected void report(Request request, Response response, Throwable throwable) {
        int status = response.getStatus();
        if (status < 400 || response.getContentWritten() > 0) {
            return;
        }
        byte[] page = pageFor(status);
        if (page == null) {
            super.report(request, response, throwable);
            return;
        }
        if (!response.setErrorReported()) {
            return;
        }
        AtomicBoolean ioAllowed = new AtomicBoolean(true);
        response.getCoyoteResponse().action(ActionCode.IS_IO_ALLOWED, ioAllowed);
        if (!ioAllowed.get()) {
            return;
        }
        try {
            response.setContentType("text/html");
            response.setCharacterEncoding("utf-8");
            Writer writer = response.getReporter();
            if (writer != null) {
                writer.write(new String(page, StandardCharsets.UTF_8));
                response.finishResponse();
            }
        } catch (IOException | IllegalStateException ignored) {
            // the client went away or the response is already closed: nothing left to tell anyone
        }
    }

    /** The app's own static error page for this status: 404.html, else 4xx.html / 5xx.html; null when absent. */
    static byte[] pageFor(int status) {
        ClassLoader loader = BrandedErrorReportValve.class.getClassLoader();
        String[] candidates = status == 404
                ? new String[] {"static/error/404.html", "static/error/4xx.html"}
                : new String[] {status >= 500 ? "static/error/5xx.html" : "static/error/4xx.html"};
        for (String candidate : candidates) {
            try (InputStream in = loader.getResourceAsStream(candidate)) {
                if (in != null) {
                    return in.readAllBytes();
                }
            } catch (IOException ignored) {
                // try the next candidate
            }
        }
        return null;
    }
}
