package com.npdev.adapters.signature.x509;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.time.Duration;
import java.util.Locale;

/**
 * The only code of the adapter that talks to the network (REG-384 slices 2 and 3): one OCSP request, one CRL download or one
 * RFC 3161 time stamp request.
 * Plain {@code http} and {@code https} only (an address from a certificate is never opened as a file, ldap or ftp URL), no
 * redirects, a timeout on connecting, on every read and on the whole call, and a ceiling on the size of what is read. The
 * addresses come out of certificates whose chain has ALREADY been validated to a trust anchor, so a signature cannot make the
 * adapter call an address of its author's choosing; a private CA can still point at an internal responder, on purpose. The time
 * stamp authority's address is the operator's own setting.
 */
final class RevocationFetcher {

    private final Duration timeout;
    private final int maxBytes;

    RevocationFetcher(Duration timeout, int maxBytes) {
        this.timeout = timeout;
        this.maxBytes = maxBytes;
    }

    /** True for an address this class is willing to call. */
    static boolean callable(URI uri) {
        String scheme = uri == null ? null : uri.getScheme();
        return scheme != null && uri.getHost() != null
                && (scheme.toLowerCase(Locale.ROOT).equals("http") || scheme.toLowerCase(Locale.ROOT).equals("https"));
    }

    byte[] get(URI uri) throws IOException {
        return call(uri, "GET", null, null, "application/pkix-crl, */*");
    }

    byte[] postOcsp(URI uri, byte[] request) throws IOException {
        return call(uri, "POST", request, "application/ocsp-request", "application/ocsp-response");
    }

    /** One RFC 3161 request ({@code application/timestamp-query}) and the authority's reply ({@code application/timestamp-reply}). */
    byte[] postTimestamp(URI uri, byte[] request) throws IOException {
        return call(uri, "POST", request, "application/timestamp-query", "application/timestamp-reply");
    }

    private byte[] call(URI uri, String method, byte[] body, String contentType, String accept) throws IOException {
        if (!callable(uri)) {
            throw new IOException("not an http(s) address");
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        int millis = (int) Math.min(Integer.MAX_VALUE, timeout.toMillis());
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        try {
            connection.setRequestMethod(method);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(millis);
            connection.setReadTimeout(millis);
            connection.setRequestProperty("Accept", accept);
            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", contentType);
                connection.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(body);
                }
            }
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("the server answered " + connection.getResponseCode());
            }
            try (InputStream in = connection.getInputStream()) {
                return readBounded(in, deadline);
            }
        } finally {
            connection.disconnect();
        }
    }

    private byte[] readBounded(InputStream in, long deadline) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] chunk = new byte[16 * 1024];
        int read;
        while ((read = in.read(chunk)) >= 0) {
            if (out.size() + read > maxBytes) {
                throw new IOException("the answer is larger than " + maxBytes + " bytes");
            }
            if (System.nanoTime() > deadline) {
                throw new IOException("the answer took longer than " + timeout);
            }
            out.write(chunk, 0, read);
        }
        return out.toByteArray();
    }
}
