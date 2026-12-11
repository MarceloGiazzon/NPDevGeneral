package com.npdev.adapters.signature.x509;

import com.npdev.kernel.ports.SignatureDocuments;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.logging.Logger;

/**
 * Keeps OCSP responses and CRLs between calls (REG-384 slice 2), under the app's {@code data/} folder. The cache is only a way
 * to skip a download: it holds the raw signed bytes plus the moment they were fetched (the adapter's clock), and
 * {@link RevocationChecker} validates what it reads back exactly as it validates a fresh download -- signature, the issuer, its own
 * freshness window -- so a file edited by hand can only make the answer "no answer", never "good". A cache that cannot be read or
 * written is a missing cache, never an error.
 */
final class RevocationCache {

    /** What {@link #read} found: nothing, or the bytes and when they were fetched. */
    record Entry(boolean present, Instant fetchedAt, byte[] body) {
        static final Entry NONE = new Entry(false, Instant.EPOCH, new byte[0]);
    }

    private static final Logger LOG = Logger.getLogger(RevocationCache.class.getName());
    private static final int HEADER = Long.BYTES;

    private final Path directory;

    RevocationCache(Path directory) {
        this.directory = directory;
    }

    static String keyOf(String url, byte[] request) {
        byte[] seed = (url + "\n").getBytes(StandardCharsets.UTF_8);
        byte[] all = new byte[seed.length + request.length];
        System.arraycopy(seed, 0, all, 0, seed.length);
        System.arraycopy(request, 0, all, seed.length, request.length);
        return SignatureDocuments.sha256Hex(all);
    }

    Entry read(String key) {
        if (directory == null) {
            return Entry.NONE;
        }
        byte[] bytes;
        try {
            Path file = directory.resolve(key + ".bin");
            bytes = Files.isRegularFile(file) ? Files.readAllBytes(file) : new byte[0];
        } catch (IOException e) {
            LOG.fine("signature-x509: revocation cache entry unreadable (" + e.getClass().getSimpleName() + ")");
            bytes = new byte[0];
        }
        if (bytes.length <= HEADER) {
            return Entry.NONE;
        }
        long millis = ByteBuffer.wrap(bytes, 0, HEADER).getLong();
        byte[] body = new byte[bytes.length - HEADER];
        System.arraycopy(bytes, HEADER, body, 0, body.length);
        return new Entry(true, Instant.ofEpochMilli(millis), body);
    }

    void write(String key, Instant fetchedAt, byte[] body) {
        if (directory == null) {
            return;
        }
        Path temporary = null;
        try {
            Files.createDirectories(directory);
            ByteBuffer buffer = ByteBuffer.allocate(HEADER + body.length);
            buffer.putLong(fetchedAt.toEpochMilli()).put(body);
            temporary = Files.createTempFile(directory, key, ".tmp");
            Files.write(temporary, buffer.array());
            Files.move(temporary, directory.resolve(key + ".bin"), StandardCopyOption.REPLACE_EXISTING);
            temporary = null;
        } catch (IOException e) {
            LOG.fine("signature-x509: revocation cache not written (" + e.getClass().getSimpleName() + ")");
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    // a stray .tmp file in a cache folder costs nothing
                }
            }
        }
    }
}
