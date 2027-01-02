package com.npdev.dsl.v1.pack;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OciDistributionClientTest {

    @TempDir
    Path work;

    @Test
    void fetchesManifestFromFakeRegistry() throws Exception {
        Path contentRoot = work.resolve("registry-content");
        Files.createDirectories(contentRoot);
        FakeOciRegistry registry = FakeOciRegistry.start(contentRoot);
        try {
            String manifestJson = "{\"schemaVersion\":2,\"layers\":[]}";
            registry.addManifest("my-repo", "1.0.0", manifestJson);

            OciDistributionClient client = new OciDistributionClient();
            String result = client.fetchManifest("http://127.0.0.1:" + registry.port(), "my-repo", "1.0.0");

            assertEquals(manifestJson, result);
        } finally {
            registry.stop();
        }
    }

    @Test
    void fetchesBlobFromFakeRegistry() throws Exception {
        Path contentRoot = work.resolve("registry-content");
        Files.createDirectories(contentRoot);
        FakeOciRegistry registry = FakeOciRegistry.start(contentRoot);
        try {
            byte[] blobContent = "hello blob".getBytes(StandardCharsets.UTF_8);
            // The real SHA-256 of "hello blob": the client refuses a blob that does not match the digest that named it.
            String digest = "sha256:e997afd18e5f6be004fc193aed2c90291e68ab2c7599a62538c935b7fca6ab0f";
            registry.addBlob("my-repo", digest, blobContent);

            OciDistributionClient client = new OciDistributionClient();
            byte[] result = client.fetchBlob("http://127.0.0.1:" + registry.port(), "my-repo", digest);

            assertArrayEquals(blobContent, result);
        } finally {
            registry.stop();
        }
    }

    @Test
    void onlyThisMachineIsAskedOverPlainHttp() {
        assertEquals("https://ghcr.io", OciDistributionClient.baseUrlFor("ghcr.io"));
        assertEquals("http://127.0.0.1:5000", OciDistributionClient.baseUrlFor("127.0.0.1:5000"));
        assertEquals("http://localhost:5000", OciDistributionClient.baseUrlFor("localhost:5000"));
        assertEquals("https://127.0.0.1.example.com", OciDistributionClient.baseUrlFor("127.0.0.1.example.com"));
        assertEquals("https://localhost.example.com:5000",
                OciDistributionClient.baseUrlFor("localhost.example.com:5000"));
    }

    @Test
    void missingManifestThrowsIOException() throws Exception {
        Path contentRoot = work.resolve("registry-content");
        Files.createDirectories(contentRoot);
        FakeOciRegistry registry = FakeOciRegistry.start(contentRoot);
        try {
            OciDistributionClient client = new OciDistributionClient();
            IOException failure = assertThrows(IOException.class,
                    () -> client.fetchManifest("http://127.0.0.1:" + registry.port(), "my-repo", "nonexistent"));
            assertTrue(failure.getMessage().contains("not found"), failure.getMessage());
        } finally {
            registry.stop();
        }
    }
}
