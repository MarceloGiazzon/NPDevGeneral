package com.finalexec.notify.webpush;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * Which addresses the server will POST to. The endpoint comes from the browser, so it is untrusted input to an
 * outbound request: only https, the default port, a host that belongs to a known push service, and (at send time) an
 * address that is not private, loopback or link-local. Redirects are never followed (the sender's HTTP client).
 *
 * <p>The one exception exists for tests: a loopback host listed EXPLICITLY ({@code 127.0.0.1} or {@code localhost} in
 * {@code npdev.notify.web-push.allowed-hosts}) may also be plain http on any port.</p>
 */
final class PushEndpointPolicy {

    static final int MAX_LENGTH = 2048;
    /** Chrome and Edge/Android (FCM), Firefox, Safari (Apple), Edge on Windows (WNS). */
    static final List<String> DEFAULT_HOSTS = List.of(
            "fcm.googleapis.com", "*.push.services.mozilla.com", "*.push.apple.com", "*.notify.windows.com");

    private static final Logger LOG = Logger.getLogger(PushEndpointPolicy.class.getName());

    interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final List<String> hosts = new ArrayList<>(DEFAULT_HOSTS);
    private final Resolver resolver;

    PushEndpointPolicy(Collection<String> extraHosts, Resolver resolver) {
        this.resolver = resolver == null ? InetAddress::getAllByName : resolver;
        for (String extra : extraHosts == null ? List.<String>of() : extraHosts) {
            String host = extra.trim().toLowerCase(Locale.ROOT);
            if (host.isEmpty()) {
                continue;
            }
            hosts.add(host);
            if (isLoopbackName(host)) {
                LOG.warning("web push: '" + host + "' is in allowed-hosts, so the server will POST to itself for "
                        + "such a subscription. That is for tests only.");
            }
        }
    }

    /** The parsed endpoint when it may be stored and posted to, else empty. No name lookup here. */
    Optional<URI> accept(String endpoint) {
        if (endpoint == null || endpoint.length() > MAX_LENGTH || endpoint.chars().anyMatch(c -> c <= 0x20 || c > 0x7e)) {
            return Optional.empty();
        }
        URI uri;
        try {
            uri = new URI(endpoint);
        } catch (URISyntaxException notAnAddress) {
            return Optional.empty();
        }
        String host = uri.getHost();
        if (host == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
            return Optional.empty();
        }
        host = host.toLowerCase(Locale.ROOT);
        boolean testHost = isLoopbackName(host) && hosts.contains(host);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!(scheme.equals("https") || (testHost && scheme.equals("http")))) {
            return Optional.empty();
        }
        if (!testHost && uri.getPort() != -1 && uri.getPort() != 443) {
            return Optional.empty();
        }
        return listed(host) ? Optional.of(uri) : Optional.empty();
    }

    /** Looked up just before sending: a listed name that resolves to an inside address is not posted to. */
    boolean resolvesOutside(URI uri) {
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (isLoopbackName(host) && hosts.contains(host)) {
            return true;
        }
        try {
            InetAddress[] addresses = resolver.resolve(host);
            if (addresses.length == 0) {
                return false;
            }
            for (InetAddress address : addresses) {
                if (!isPublic(address)) {
                    return false;
                }
            }
            return true;
        } catch (UnknownHostException unknown) {
            return false;
        }
    }

    static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] b = address.getAddress();
        int first = b[0] & 0xff;
        int second = b[1] & 0xff;
        if (address instanceof Inet4Address) {
            return !(first == 0 || first >= 240
                    || (first == 100 && second >= 64 && second <= 127)     // carrier-grade NAT
                    || (first == 192 && second == 0 && (b[2] & 0xff) == 0)  // protocol assignments
                    || (first == 198 && (second == 18 || second == 19)));  // benchmarking
        }
        return (first & 0xfe) != 0xfc; // IPv6 unique local
    }

    private boolean listed(String host) {
        for (String entry : hosts) {
            if (entry.startsWith("*.") ? host.endsWith(entry.substring(1)) && host.length() > entry.length() - 1
                    : host.equals(entry)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isLoopbackName(String host) {
        return host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]");
    }
}
