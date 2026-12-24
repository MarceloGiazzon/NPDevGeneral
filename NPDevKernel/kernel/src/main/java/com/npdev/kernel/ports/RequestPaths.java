package com.npdev.kernel.ports;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * The path a request is ROUTED by, for every filter that decides who must sign in or what limit applies.
 *
 * <p>{@code HttpServletRequest.getRequestURI()} is the raw text the client sent, while the web framework matches
 * its mappings against the decoded segments. A filter that reads the raw text therefore disagrees with the router:
 * {@code /%61pi/concepts} and {@code /api;x=1/concepts} reach the {@code /api/concepts} controller although
 * neither starts with {@code /api/}. Every such filter asks here instead.</p>
 *
 * <p>The answer: the context path removed, {@code ;parameters} dropped, each segment percent-decoded and empty
 * segments collapsed. Dot segments are left as they are, because the router does not resolve them either. Pure
 * string work (no servlet types), so the generated filters can use it too.</p>
 */
public final class RequestPaths {

    private RequestPaths() {
    }

    /**
     * @param requestUri  {@code request.getRequestURI()}
     * @param contextPath {@code request.getContextPath()}, may be null or empty
     * @return the routed path, starting with {@code /}; null when {@code requestUri} is null
     */
    public static String routed(String requestUri, String contextPath) {
        if (requestUri == null) {
            return null;
        }
        String raw = requestUri;
        if (contextPath != null && !contextPath.isEmpty() && raw.startsWith(contextPath)) {
            raw = raw.substring(contextPath.length());
        }
        StringBuilder path = new StringBuilder(raw.length() + 1);
        for (String segment : raw.split("/")) {
            int parameters = segment.indexOf(';');
            String name = parameters < 0 ? segment : segment.substring(0, parameters);
            if (!name.isEmpty()) {
                path.append('/').append(decode(name));
            }
        }
        if (path.length() == 0) {
            return "/";
        }
        if (raw.endsWith("/")) {
            path.append('/');
        }
        return path.toString();
    }

    /** Percent-decoding as UTF-8. A {@code %} that does not start a valid escape stays as written. */
    private static String decode(String segment) {
        if (segment.indexOf('%') < 0) {
            return segment;
        }
        byte[] in = segment.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length);
        for (int i = 0; i < in.length; i++) {
            if (in[i] == '%' && i + 2 < in.length) {
                int high = Character.digit(in[i + 1], 16);
                int low = Character.digit(in[i + 2], 16);
                if (high >= 0 && low >= 0) {
                    out.write(high * 16 + low);
                    i += 2;
                    continue;
                }
            }
            out.write(in[i]);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
