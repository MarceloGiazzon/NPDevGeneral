package com.npdev.generator.emitters;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Hosting proof 2026-12-14: the same model generated CRLF files on a Windows checkout (templates checked out
 * CRLF by {@code core.autocrlf}) and LF files on a Linux one, and the folder signature hashes raw bytes. The
 * generated tree must be LF everywhere, and a binary file must never be touched.
 */
class GeneratedLineEndingNormalizerTest {

    @Test
    void rewritesCrlfAsLfInTextFilesAndLeavesEverythingElseAlone(@TempDir Path root) throws Exception {
        Path java = root.resolve("src/main/java/A.java");
        Path json = root.resolve("model/b.json");
        Path alreadyLf = root.resolve("c.properties");
        Path loneCr = root.resolve("d.txt");
        Path binary = root.resolve("e.png");
        Files.createDirectories(java.getParent());
        Files.createDirectories(json.getParent());
        Files.writeString(java, "class A {\r\n}\r\n");
        Files.writeString(json, "{\r\n  \"a\": 1\n}\r\n"); // mixed, like the generated .json/.html files
        Files.writeString(alreadyLf, "a=1\nb=2\n");
        Files.writeString(loneCr, "keep\rthis\r");
        byte[] pngLike = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
        Files.write(binary, pngLike);

        int changed = new GeneratedLineEndingNormalizer().normalize(root);

        assertEquals(2, changed, "only the two files that had a CRLF are rewritten");
        assertEquals("class A {\n}\n", Files.readString(java));
        assertEquals("{\n  \"a\": 1\n}\n", Files.readString(json));
        assertEquals("a=1\nb=2\n", Files.readString(alreadyLf));
        assertEquals("keep\rthis\r", Files.readString(loneCr), "a lone CR is not a line ending CRLF");
        assertArrayEquals(pngLike, Files.readAllBytes(binary), "a binary file is never rewritten");
    }

    @Test
    void isIdempotentAndTakesAMissingFolder(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("x.html"), "<p>\r\n</p>\r\n", StandardCharsets.UTF_8);
        GeneratedLineEndingNormalizer normalizer = new GeneratedLineEndingNormalizer();

        assertEquals(1, normalizer.normalize(root));
        assertEquals(0, normalizer.normalize(root), "a second pass finds nothing to change");
        assertEquals(0, normalizer.normalize(root.resolve("does-not-exist")));
        assertEquals(0, normalizer.normalize(null));
    }
}
