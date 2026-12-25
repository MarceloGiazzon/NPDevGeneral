package com.finalexec.privacy;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** The kept results of data imports: {@code runs/<id>.json} and its rejected rows, this tenant's only. */
final class ImportRunScrubber {

    private final Path runs;
    private final Scrubber scrubber;

    ImportRunScrubber(Path importsRoot, Scrubber scrubber) {
        this.runs = importsRoot.resolve("runs");
        this.scrubber = scrubber;
    }

    void clean(String tenantId) {
        if (!Files.isDirectory(runs)) {
            return;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(runs, "*.json")) {
            for (Path file : files) {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                JsonNode run = scrubber.parse(content);
                if (run == null || !tenantId.equals(run.path("tenantId").asText(null))) {
                    continue;
                }
                write(file, content, scrubber.text(content));
                String name = file.getFileName().toString();
                Path rejected = runs.resolve(name.substring(0, name.length() - ".json".length()) + ".rejected.csv");
                if (Files.isRegularFile(rejected)) {
                    String csv = Files.readString(rejected, StandardCharsets.UTF_8);
                    write(rejected, csv, csv(csv));
                }
            }
        } catch (IOException exception) {
            throw new UncheckedIOException("could not clear the import results in " + runs, exception);
        }
    }

    private static void write(Path file, String before, String after) throws IOException {
        if (after.equals(before)) {
            return;
        }
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temp, after, StandardCharsets.UTF_8);
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
    }

    /** Quoted cells are scrubbed one by one, so a value is found however the file quoted it. */
    private String csv(String content) {
        StringBuilder out = new StringBuilder();
        int at = 0;
        while (at < content.length()) {
            char c = content.charAt(at);
            if (c != '"') {
                out.append(c);
                at++;
                continue;
            }
            StringBuilder cell = new StringBuilder();
            at++;
            while (at < content.length()) {
                if (content.charAt(at) == '"') {
                    if (at + 1 < content.length() && content.charAt(at + 1) == '"') {
                        cell.append('"');
                        at += 2;
                        continue;
                    }
                    at++;
                    break;
                }
                cell.append(content.charAt(at++));
            }
            out.append('"').append(scrubber.text(cell.toString()).replace("\"", "\"\"")).append('"');
        }
        return out.toString();
    }
}
