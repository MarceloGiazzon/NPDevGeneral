package com.npdev.generator.emitters;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/**
 * Makes the generated tree's TEXT files end every line with LF, whatever the machine that generated them.
 *
 * <p>Why: a template reaches the output byte for byte, and the templates under
 * {@code npdev-templates/} have the line endings of the CHECKOUT they were built from -- with
 * {@code core.autocrlf=true} (Git for Windows' default) and {@code * text=auto} in {@code .gitattributes}
 * a Windows checkout holds some of them as CRLF, a Linux one as LF. The same model therefore generated
 * different bytes on different machines (hosting proof 2026-12-14: 80 of the app's files were CRLF, the rest
 * LF). That matters because {@link GeneratedFolderSignatureEmitter} hashes the raw bytes and
 * {@code StrictExecutionValidator} re-hashes them at boot: a copy of the tree that went through Git with
 * {@code autocrlf} then fails with "signature mismatch". LF everywhere makes the bytes -- and the signature --
 * the same on every machine, and survives a Git round trip.
 *
 * <p>Runs just before the folder signature (see {@code GeneratorFacade}), so the signature covers the
 * normalised bytes. Only the extensions below are touched; a binary file (a PNG with a 0x0D 0x0A inside) is
 * never rewritten, and a lone CR is left alone.
 */
public final class GeneratedLineEndingNormalizer {

    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            "java", "json", "html", "htm", "js", "mjs", "css", "properties", "sql", "xml", "yml", "yaml",
            "txt", "md", "mustache", "gradle", "csv", "svg");

    /** Rewrites every CRLF as LF in the text files under {@code root}; returns how many files changed. */
    public int normalize(Path root) throws IOException {
        if (root == null || !Files.isDirectory(root)) {
            return 0;
        }
        int changed = 0;
        try (var stream = Files.walk(root)) {
            for (Path path : (Iterable<Path>) stream.filter(Files::isRegularFile)::iterator) {
                if (!isText(path)) {
                    continue;
                }
                byte[] bytes = Files.readAllBytes(path);
                byte[] normalised = withLf(bytes);
                if (normalised.length != bytes.length) {
                    Files.write(path, normalised);
                    changed++;
                }
            }
        }
        return changed;
    }

    static byte[] withLf(byte[] bytes) {
        int crlf = 0;
        for (int i = 0; i + 1 < bytes.length; i++) {
            if (bytes[i] == '\r' && bytes[i + 1] == '\n') {
                crlf++;
            }
        }
        if (crlf == 0) {
            return bytes;
        }
        byte[] out = new byte[bytes.length - crlf];
        int to = 0;
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == '\r' && i + 1 < bytes.length && bytes[i + 1] == '\n') {
                continue;
            }
            out[to++] = bytes[i];
        }
        return out;
    }

    private static boolean isText(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        return dot >= 0 && TEXT_EXTENSIONS.contains(name.substring(dot + 1));
    }
}
