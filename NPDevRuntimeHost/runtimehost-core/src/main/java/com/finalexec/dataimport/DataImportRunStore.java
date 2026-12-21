package com.finalexec.dataimport;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * DATA-IMPORT: where runs live on disk, under the app's {@code data} directory (one of the three a
 * regeneration spares), so the history of what each import did survives restarts and rebuilds:
 *
 * <pre>
 * data/imports/runs/&lt;runId&gt;.json           the run: who, which file (size + sha256), counts, status
 * data/imports/runs/&lt;runId&gt;.rejected.csv   every rejected row: line, reason, the source values
 * data/imports/uploads/&lt;runId&gt;.src         the uploaded/fetched file while the run works on it
 * data/imports/inbox/                        files an operator drops in for a server-side run
 * </pre>
 */
final class DataImportRunStore {

    private static final Pattern RUN_ID = Pattern.compile("^[a-z0-9-]{8,64}$");
    private static final Pattern INBOX_NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._ -]{0,200}$");
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final Path root;
    private final ObjectMapper json;

    DataImportRunStore(Path root, ObjectMapper json) {
        this.root = root;
        this.json = json;
    }

    Path root() {
        return root;
    }

    Path inbox() throws IOException {
        return Files.createDirectories(root.resolve("inbox"));
    }

    Path uploadPath(String runId) throws IOException {
        return Files.createDirectories(root.resolve("uploads")).resolve(requireRunId(runId) + ".src");
    }

    Path rejectedPath(String runId) {
        return root.resolve("runs").resolve(requireRunId(runId) + ".rejected.csv");
    }

    /** A file directly inside the inbox, by plain name; anything else (a path, "..") is refused. */
    Path inboxFile(String name) throws IOException {
        if (name == null || !INBOX_NAME.matcher(name).matches() || name.contains("..")) {
            throw new IllegalArgumentException("inbox file name must be a plain file name inside data/imports/inbox");
        }
        Path inbox = inbox().toRealPath();
        Path file = inbox.resolve(name).normalize();
        if (!file.getParent().equals(inbox) || !Files.isRegularFile(file)) {
            throw new IllegalArgumentException("no file named '" + name + "' in " + inbox);
        }
        return file;
    }

    List<String> inboxFiles() throws IOException {
        List<String> out = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(inbox())) {
            for (Path file : files) {
                if (Files.isRegularFile(file)) {
                    out.add(file.getFileName().toString());
                }
            }
        }
        out.sort(String::compareTo);
        return out;
    }

    synchronized void save(DataImportRun run) {
        save(run.id(), run.toMap());
    }

    synchronized void save(String runId, Map<String, Object> snapshot) {
        try {
            Path runs = Files.createDirectories(root.resolve("runs"));
            Path target = runs.resolve(requireRunId(runId) + ".json");
            Path temp = runs.resolve(runId + ".json.tmp");
            Files.writeString(temp, json.writerWithDefaultPrettyPrinter().writeValueAsString(snapshot), StandardCharsets.UTF_8);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException exception) {
            throw new UncheckedIOException("could not record import run " + runId, exception);
        }
    }

    Optional<Map<String, Object>> load(String runId) {
        if (runId == null || !RUN_ID.matcher(runId).matches()) {
            return Optional.empty();
        }
        Path file = root.resolve("runs").resolve(runId + ".json");
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(json.readValue(file.toFile(), MAP_TYPE));
        } catch (IOException exception) {
            throw new UncheckedIOException("could not read import run " + runId, exception);
        }
    }

    /** Every recorded run, newest first. */
    List<Map<String, Object>> list() {
        Path runs = root.resolve("runs");
        List<Map<String, Object>> out = new ArrayList<>();
        if (!Files.isDirectory(runs)) {
            return out;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(runs, "*.json")) {
            for (Path file : files) {
                try {
                    out.add(json.readValue(file.toFile(), MAP_TYPE));
                } catch (IOException ignored) {
                    // a half-written or foreign file is not a run; skip it rather than hide every other run
                }
            }
        } catch (IOException exception) {
            throw new UncheckedIOException("could not list import runs", exception);
        }
        out.sort(Comparator.comparing((Map<String, Object> run) -> String.valueOf(run.get("createdAt"))).reversed());
        return out;
    }

    /** A CSV of rejected rows, opened on the first rejection so a clean run leaves no file. */
    RejectedCsv rejectedCsv(String runId) {
        return new RejectedCsv(rejectedPath(runId), json);
    }

    static final class RejectedCsv implements DataImportEngine.RejectedSink, AutoCloseable {
        private final Path path;
        private final ObjectMapper json;
        private BufferedWriter writer;

        RejectedCsv(Path path, ObjectMapper json) {
            this.path = path;
            this.json = json;
        }

        @Override
        public synchronized void reject(long line, String reason, Map<String, Object> values) {
            try {
                if (writer == null) {
                    Files.createDirectories(path.getParent());
                    writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8);
                    writer.write("line,reason,values\n");
                }
                writer.write(line + "," + cell(reason) + "," + cell(json.writeValueAsString(values == null ? Map.of() : values)) + "\n");
            } catch (IOException exception) {
                throw new UncheckedIOException("could not write rejected rows to " + path, exception);
            }
        }

        boolean wroteAny() {
            return writer != null;
        }

        @Override
        public synchronized void close() throws IOException {
            if (writer != null) {
                writer.close();
            }
        }

        /** RFC 4180 quoting, and a leading =+-@ neutralized so a spreadsheet never runs it as a formula. */
        private static String cell(String value) {
            String text = value == null ? "" : value;
            if (!text.isEmpty() && "=+-@".indexOf(text.charAt(0)) >= 0) {
                text = "'" + text;
            }
            return "\"" + text.replace("\"", "\"\"") + "\"";
        }
    }

    private static String requireRunId(String runId) {
        if (runId == null || !RUN_ID.matcher(runId).matches()) {
            throw new IllegalArgumentException("not a run id: " + runId);
        }
        return runId;
    }
}
