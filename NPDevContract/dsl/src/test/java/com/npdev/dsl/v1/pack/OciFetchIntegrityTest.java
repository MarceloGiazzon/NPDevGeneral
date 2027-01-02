package com.npdev.dsl.v1.pack;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What an OCI registry sends is used, and cached, only when it matches the SHA-256 digest that named it. */
class OciFetchIntegrityTest {

    private static final String REPOSITORY = "org/my-pack";

    @TempDir
    Path work;

    private FakeOciRegistry registry;
    private PackCache cache;

    @BeforeEach
    void start() throws Exception {
        Path content = Files.createDirectories(work.resolve("registry-content"));
        registry = FakeOciRegistry.start(content);
        cache = new PackCache(work.resolve("cache"));
    }

    @AfterEach
    void stop() {
        registry.stop();
    }

    private static byte[] zipOfPack(String packJson) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("pack.json"));
            zip.write(packJson.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private static String digestOf(byte[] bytes) throws Exception {
        return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static String manifestNaming(String layerDigest) {
        return "{\"schemaVersion\":2,\"mediaType\":\"application/vnd.oci.image.manifest.v1+json\","
                + "\"layers\":[{\"digest\":\"" + layerDigest + "\"}]}";
    }

    private RemotePackFetcher.FetchResult fetch(String referenceSuffix) throws IOException {
        String coordinate = "oci://127.0.0.1:" + registry.port() + "/" + REPOSITORY + referenceSuffix;
        return RemotePackFetcher.fetch(PackCoordinate.parse(coordinate), NetworkPolicy.ALLOWED, cache);
    }

    private long cachedEntries() throws IOException {
        Path entries = cache.root().resolve("sha256");
        if (!Files.isDirectory(entries)) {
            return 0;
        }
        try (Stream<Path> listed = Files.list(entries)) {
            return listed.count();
        }
    }

    @Test
    void aBlobThatDoesNotMatchTheManifestDigestIsRefusedAndNeverCached() throws Exception {
        byte[] honest = zipOfPack("{\"pack\":\"honest\",\"version\":\"1.0.0\"}");
        byte[] other = zipOfPack("{\"pack\":\"other\",\"version\":\"1.0.0\"}");
        registry.addManifest(REPOSITORY, "1.0.0", manifestNaming(digestOf(honest)));
        registry.addBlob(REPOSITORY, digestOf(honest), other);

        IOException refused = assertThrows(IOException.class, () -> fetch(":1.0.0"));

        assertTrue(refused.getMessage().contains("does not match its digest"), refused.getMessage());
        assertEquals(0, cachedEntries(), "nothing unverified reaches the shared cache");
    }

    @Test
    void aManifestThatDoesNotMatchThePinnedDigestIsRefused() throws Exception {
        byte[] honest = zipOfPack("{\"pack\":\"honest\",\"version\":\"1.0.0\"}");
        byte[] other = zipOfPack("{\"pack\":\"other\",\"version\":\"1.0.0\"}");
        String pinned = digestOf(manifestNaming(digestOf(honest)).getBytes(StandardCharsets.UTF_8));
        registry.addManifest(REPOSITORY, pinned, manifestNaming(digestOf(other)));
        registry.addBlob(REPOSITORY, digestOf(other), other);

        IOException refused = assertThrows(IOException.class, () -> fetch("@" + pinned));

        assertTrue(refused.getMessage().contains("does not match its digest"), refused.getMessage());
        assertEquals(0, cachedEntries());
    }

    @Test
    void aPinnedManifestThatMatchesIsFetched() throws Exception {
        byte[] zip = zipOfPack("{\"pack\":\"honest\",\"version\":\"1.0.0\"}");
        String manifest = manifestNaming(digestOf(zip));
        String pinned = digestOf(manifest.getBytes(StandardCharsets.UTF_8));
        registry.addManifest(REPOSITORY, pinned, manifest);
        registry.addBlob(REPOSITORY, digestOf(zip), zip);

        assertEquals("{\"pack\":\"honest\",\"version\":\"1.0.0\"}", Files.readString(fetch("@" + pinned).packJson()));
        assertEquals(1, cachedEntries());
    }

    @Test
    void aLayerWithoutASha256DigestIsRefused() throws Exception {
        registry.addManifest(REPOSITORY, "1.0.0", manifestNaming("md5:abc"));

        IOException refused = assertThrows(IOException.class, () -> fetch(":1.0.0"));

        assertTrue(refused.getMessage().contains("sha256"), refused.getMessage());
    }

    @Test
    void plainHttpIsRefusedForARegistryThatIsNotThisMachine() {
        IOException refused = assertThrows(IOException.class, () -> new OciDistributionClient()
                .fetchManifest("http://registry.invalid", REPOSITORY, "1.0.0"));

        assertTrue(refused.getMessage().contains("HTTPS"), refused.getMessage());
    }

    @Test
    void aTokenEndpointOverPlainHttpIsRefused() throws Exception {
        HttpServer guarded = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        guarded.createContext("/v2/", exchange -> {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"http://auth.invalid/token\"");
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        guarded.start();
        try {
            IOException refused = assertThrows(IOException.class, () -> new OciDistributionClient()
                    .fetchManifest("http://127.0.0.1:" + guarded.getAddress().getPort(), REPOSITORY, "1.0.0"));

            assertTrue(refused.getMessage().contains("HTTPS"), refused.getMessage());
        } finally {
            guarded.stop(0);
        }
    }
}
