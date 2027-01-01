package com.finalexec.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Enumeration;

/**
 * REG-407: a tunnel on this computer ({@code npdev host share}: cloudflared, ngrok) ends https and passes the request
 * to the app over plain http from a loopback address, saying {@code X-Forwarded-Proto: https}. An app that does not
 * read that takes the visitor's own page ({@code Origin: https://...}) for another site and answers 403 "Invalid CORS
 * request" to every save and password sign-in.
 *
 * <p>This believes that ONE header, only from a loopback peer, and changes only the scheme: {@code getScheme()},
 * {@code isSecure()}, {@code getServerPort()} and {@code getRequestURL()}. The host name stays the request's
 * {@code Host}, the remote address stays the socket peer, and {@code X-Forwarded-Host/For/Prefix} and
 * {@code Forwarded} are not read -- so, unlike {@code server.forward-headers-strategy=framework}, a caller cannot
 * choose the app's host name, path or his own address. A caller who lies about the scheme changes only what happens to
 * his own request (a Secure cookie), and a page of another site stays refused: its {@code Origin} names another host,
 * and no browser adds this header across origins without a preflight.</p>
 */
public class LocalTunnelSchemeFilter extends OncePerRequestFilter {

    static final String FORWARDED_PROTO_HEADER = "X-Forwarded-Proto";

    /**
     * The container forwards a 400/401/500 to {@code /error} with its own request, not with the wrapper of the first
     * pass. Skipped there (the default), CORS reads http again and answers 403 "Invalid CORS request" instead.
     */
    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        chain.doFilter(httpsEndedInFront(request) ? new HttpsRequest(request) : request, response);
    }

    static boolean httpsEndedInFront(HttpServletRequest request) {
        return !request.isSecure()
                && "https".equalsIgnoreCase(lastEntry(request.getHeaders(FORWARDED_PROTO_HEADER)))
                && isLoopbackPeer(request.getRemoteAddr());
    }

    /** The right-most entry over every header line: the one the nearest proxy wrote. */
    private static String lastEntry(Enumeration<String> lines) {
        String last = null;
        while (lines != null && lines.hasMoreElements()) {
            for (String entry : lines.nextElement().split(",")) {
                if (!entry.isBlank()) {
                    last = entry.trim();
                }
            }
        }
        return last;
    }

    /** {@code address} is the socket peer as the container writes it (digits): nothing is looked up. */
    private static boolean isLoopbackPeer(String address) {
        if (address == null || address.isBlank()) {
            return false;
        }
        try {
            return InetAddress.getByName(address).isLoopbackAddress();
        } catch (UnknownHostException unreadable) {
            return false;
        }
    }

    private static final class HttpsRequest extends HttpServletRequestWrapper {

        HttpsRequest(HttpServletRequest request) {
            super(request);
        }

        @Override
        public String getScheme() {
            return "https";
        }

        @Override
        public boolean isSecure() {
            return true;
        }

        /** The port the {@code Host} header names, else the https one (the container answered 80 for http). */
        @Override
        public int getServerPort() {
            String host = getHeader("Host");
            int colon = host == null ? -1 : host.lastIndexOf(':');
            if (colon < 0 || colon < host.lastIndexOf(']')) {
                return 443;
            }
            try {
                return Integer.parseInt(host.substring(colon + 1).trim());
            } catch (NumberFormatException noPort) {
                return 443;
            }
        }

        @Override
        public StringBuffer getRequestURL() {
            StringBuffer url = super.getRequestURL();
            if (url.indexOf("http:") == 0) {
                url.replace(0, "http".length(), "https");
            }
            return url;
        }
    }
}
