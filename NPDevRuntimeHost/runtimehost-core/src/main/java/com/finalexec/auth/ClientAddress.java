package com.finalexec.auth;

import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * The ONE place that decides which address a per-client throttle (login, password reset, signup, OAuth server, public
 * read) and a session row attribute a request to.
 *
 * <p><b>Why the right-most {@code X-Forwarded-For} entry.</b> A reverse proxy (Render's edge, Caddy, a PaaS load
 * balancer) APPENDS the address of the peer it accepted the connection from; everything to the left of that entry was
 * written by the caller and can say anything. Reading the first entry (what every throttle did until 2026-12-22) lets a
 * client pick a fresh per-IP bucket on each attempt just by sending {@code X-Forwarded-For: <anything>}. The right-most
 * non-blank entry is the one the nearest proxy vouches for. With no proxy in front the header is entirely the caller's
 * own, so it is not read at all and the socket peer is the client.
 *
 * <p><b>How many proxies.</b> {@code NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS} (or the system property
 * {@code npdev.client-address.trusted-hops}) says how many proxies stand in front: {@code 1} reads the right-most
 * entry, {@code 2} the one before it (with two appending proxies the right-most one is a proxy's own address, which
 * every client would share), and {@code 0} ignores the header. Unset, the answer is {@code 0} -- the header is the
 * caller's own text until somebody says a proxy writes it; the deployment files that put a proxy in front say so.
 * One case needs no setting: a connection from this same machine (loopback) is a proxy or a tunnel running beside
 * the app ({@code npdev host share}), which attaches to an app that is already running and cannot set its
 * environment, so unset means {@code 1} there.
 *
 * <p><b>Why the container request.</b> With {@code server.forward-headers-strategy=framework} (the {@code prod} profile)
 * Spring's {@code ForwardedHeaderFilter} wraps the request, hides {@code X-Forwarded-For}/{@code Forwarded} from
 * {@code getHeader} and makes {@code getRemoteAddr()} answer the FIRST {@code X-Forwarded-For} (or {@code Forwarded:
 * for=}) token -- the spoofable one. This helper therefore reads the header and the socket peer from the innermost
 * request, below every wrapper, so the answer is the same in every profile.
 *
 * <p>Never throws. A {@code null} request answers {@code null}, which disables the per-IP arm for that call.
 */
public final class ClientAddress {

    /** The request header a reverse proxy appends the accepted peer to. */
    public static final String FORWARDED_FOR_HEADER = "X-Forwarded-For";

    /** Longest address kept as a bucket key (an IPv6 literal with a zone is under 50); a longer value is junk. */
    static final int MAX_LENGTH = 64;

    /** How many reverse proxies stand in front of the app, each appending one entry. */
    public static final String TRUSTED_HOPS_ENV = "NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS";

    /** The configured number, or null when nobody configured one. */
    private static final Integer CONFIGURED_HOPS = configuredHops(
            System.getProperty("npdev.client-address.trusted-hops", System.getenv(TRUSTED_HOPS_ENV)));

    private ClientAddress() {
    }

    /**
     * The client address to key a throttle on: the {@code X-Forwarded-For} entry written by the outermost trusted
     * proxy (with one proxy, the right-most non-blank entry), else the socket peer.
     */
    public static String of(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        return of(request, trustedHops(CONFIGURED_HOPS, containerRequest(request).getRemoteAddr()));
    }

    static String of(HttpServletRequest request, int trustedHops) {
        if (request == null) {
            return null;
        }
        HttpServletRequest container = containerRequest(request);
        String proxied = trustedHops > 0 ? forwardedFor(container, trustedHops) : null;
        return proxied != null ? proxied : container.getRemoteAddr();
    }

    /** A missing, blank or unreadable setting is no setting (null); a negative one is none. */
    static Integer configuredHops(String configured) {
        if (configured == null || configured.isBlank()) {
            return null;
        }
        try {
            return Math.max(0, Integer.parseInt(configured.trim()));
        } catch (NumberFormatException unreadable) {
            return null;
        }
    }

    /** The setting when there is one; else one proxy for a peer on this machine and none for any other. */
    static int trustedHops(Integer configured, String peer) {
        if (configured != null) {
            return configured;
        }
        return isLoopback(peer) ? 1 : 0;
    }

    /** {@code peer} is the socket peer as the container writes it (digits): nothing is looked up. */
    private static boolean isLoopback(String peer) {
        if (peer == null || peer.isBlank()) {
            return false;
        }
        try {
            return InetAddress.getByName(peer).isLoopbackAddress();
        } catch (UnknownHostException unreadable) {
            return false;
        }
    }

    /**
     * The right-most non-blank entry of one {@code X-Forwarded-For} header value, or {@code null} when it has none
     * ({@code null}, blank, only commas).
     */
    static String rightMostEntry(String headerValue) {
        if (headerValue == null) {
            return null;
        }
        int end = headerValue.length();
        while (end > 0) {
            int comma = headerValue.lastIndexOf(',', end - 1);
            String entry = headerValue.substring(comma + 1, end).trim();
            if (!entry.isEmpty()) {
                return entry.length() <= MAX_LENGTH ? entry : entry.substring(0, MAX_LENGTH);
            }
            end = comma;
        }
        return null;
    }

    /**
     * The entry {@code trustedHops} from the right, counting every header line in order (a proxy may add its own line
     * instead of extending the existing one). A chain shorter than configured answers its left-most entry.
     */
    private static String forwardedFor(HttpServletRequest container, int trustedHops) {
        Enumeration<String> lines = container.getHeaders(FORWARDED_FOR_HEADER);
        if (lines == null) {
            return null;
        }
        List<String> entries = new ArrayList<>();
        while (lines.hasMoreElements()) {
            String line = lines.nextElement();
            if (line == null) {
                continue;
            }
            for (String entry : line.split(",")) {
                if (!entry.isBlank()) {
                    entries.add(entry);
                }
            }
        }
        if (entries.isEmpty()) {
            return null;
        }
        return rightMostEntry(entries.get(Math.max(0, entries.size() - trustedHops)));
    }

    /** The innermost request: below Spring's {@code ForwardedHeaderFilter} and any other wrapper. */
    private static HttpServletRequest containerRequest(HttpServletRequest request) {
        HttpServletRequest current = request;
        for (int depth = 0; depth < 32 && current instanceof ServletRequestWrapper wrapper; depth++) {
            ServletRequest inner = wrapper.getRequest();
            if (!(inner instanceof HttpServletRequest innerHttp) || inner == current) {
                break;
            }
            current = innerHttp;
        }
        return current;
    }
}
