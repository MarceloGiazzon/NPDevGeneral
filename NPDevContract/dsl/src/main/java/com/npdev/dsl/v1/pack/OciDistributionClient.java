package com.npdev.dsl.v1.pack;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * The part of the OCI Distribution API a pack fetch needs. A registry is asked over HTTPS (plain HTTP only when it is
 * this machine), and nothing is handed back that does not match the SHA-256 digest that named it: a blob by the digest
 * its manifest gives, a manifest by the digest the coordinate pins (and by the one the registry states, if any).
 */
final class OciDistributionClient {

    private static final String MANIFEST_ACCEPT = "application/vnd.oci.image.manifest.v1+json";
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Pattern SHA256_DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");
    private static final Pattern LOOPBACK_IPV4 = Pattern.compile("127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");

    /** The URL of a coordinate's registry ({@code host[:port]}). */
    static String baseUrlFor(String registry) {
        return (isThisMachine(registry.replaceFirst(":[0-9]+$", "")) ? "http://" : "https://") + registry;
    }

    private static boolean isThisMachine(String host) {
        return host != null && (host.equalsIgnoreCase("localhost") || LOOPBACK_IPV4.matcher(host).matches());
    }

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    OciDistributionClient() {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(TIMEOUT)
                .build();
        this.objectMapper = new ObjectMapper();
    }

    String fetchManifest(String registryBaseUrl, String repository, String reference) throws IOException {
        String url = registryBaseUrl + "/v2/" + repository + "/manifests/" + reference;
        HttpRequest request = buildGet(url).header("Accept", MANIFEST_ACCEPT).build();
        HttpResponse<byte[]> response = sendBytes(request);

        if (response.statusCode() == 401) {
            String wwwAuth = response.headers().firstValue("WWW-Authenticate").orElse("");
            if (wwwAuth.startsWith("Bearer ")) {
                String token = fetchToken(wwwAuth.substring("Bearer ".length()));
                HttpRequest retry = buildGet(url)
                        .header("Accept", MANIFEST_ACCEPT)
                        .header("Authorization", "Bearer " + token)
                        .build();
                response = sendBytes(retry);
            }
        }

        if (response.statusCode() == 404) {
            throw new IOException("manifest not found: " + repository + ":" + reference);
        }
        if (response.statusCode() != 200) {
            throw new IOException("manifest fetch failed with HTTP " + response.statusCode()
                    + " for " + repository + ":" + reference);
        }
        byte[] manifest = response.body();
        if (SHA256_DIGEST.matcher(reference).matches()) {
            requireDigest(manifest, reference, "the manifest of " + repository);
        }
        String stated = response.headers().firstValue("Docker-Content-Digest").orElse("");
        if (SHA256_DIGEST.matcher(stated).matches()) {
            requireDigest(manifest, stated, "the manifest of " + repository);
        }
        return new String(manifest, StandardCharsets.UTF_8);
    }

    private static void requireDigest(byte[] content, String digest, String what) throws IOException {
        String received;
        try {
            received = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IOException(impossible);
        }
        if (!received.equals(digest)) {
            throw new IOException("refused: " + what + " does not match its digest (expected " + digest
                    + ", received " + received + ")");
        }
    }

    byte[] fetchBlob(String registryBaseUrl, String repository, String digest) throws IOException {
        if (digest == null || !SHA256_DIGEST.matcher(digest).matches()) {
            throw new IOException("refused: a blob of " + repository + " is not named by a sha256 digest: " + digest);
        }
        String url = registryBaseUrl + "/v2/" + repository + "/blobs/" + digest;
        HttpRequest request = buildGet(url).build();
        HttpResponse<byte[]> response = sendBytes(request);

        if (response.statusCode() == 404) {
            throw new IOException("blob not found: " + digest);
        }
        if (response.statusCode() != 200) {
            throw new IOException("blob fetch failed with HTTP " + response.statusCode() + " for " + digest);
        }
        byte[] blob = response.body();
        requireDigest(blob, digest, "a blob of " + repository);
        return blob;
    }

    private String fetchToken(String challenge) throws IOException {
        String realm = extractParam(challenge, "realm");
        if (realm == null) {
            throw new IOException("Bearer challenge missing realm: " + challenge);
        }
        String service = extractParam(challenge, "service");
        String scope = extractParam(challenge, "scope");

        StringBuilder tokenUrl = new StringBuilder(realm);
        char sep = realm.contains("?") ? '&' : '?';
        if (service != null) {
            tokenUrl.append(sep).append("service=").append(URLEncoder.encode(service, StandardCharsets.UTF_8));
            sep = '&';
        }
        if (scope != null) {
            tokenUrl.append(sep).append("scope=").append(URLEncoder.encode(scope, StandardCharsets.UTF_8));
        }

        HttpRequest request = buildGet(tokenUrl.toString()).build();
        HttpResponse<String> response = send(request);
        if (response.statusCode() != 200) {
            throw new IOException("token endpoint returned HTTP " + response.statusCode());
        }
        JsonNode json = objectMapper.readTree(response.body());
        JsonNode token = json.get("token");
        if (token == null) {
            token = json.get("access_token");
        }
        if (token == null) {
            throw new IOException("token response contained no 'token' or 'access_token' field");
        }
        return token.asText();
    }

    private static String extractParam(String challenge, String name) {
        for (String part : challenge.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith(name + "=")) {
                String value = trimmed.substring(name.length() + 1);
                if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                    return value.substring(1, value.length() - 1);
                }
                return value;
            }
        }
        return null;
    }

    /** Every request of a fetch is built here, the token endpoint a registry names included. */
    private HttpRequest.Builder buildGet(String url) throws IOException {
        URI uri = URI.create(url);
        boolean local = "http".equalsIgnoreCase(uri.getScheme()) && isThisMachine(uri.getHost());
        if (!"https".equalsIgnoreCase(uri.getScheme()) && !local) {
            throw new IOException("refused: a pack is fetched over HTTPS (plain HTTP only from this machine): " + url);
        }
        return HttpRequest.newBuilder(uri).timeout(TIMEOUT).GET();
    }

    private HttpResponse<String> send(HttpRequest request) throws IOException {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("HTTP request interrupted", e);
        }
    }

    private HttpResponse<byte[]> sendBytes(HttpRequest request) throws IOException {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("HTTP request interrupted", e);
        }
    }
}
