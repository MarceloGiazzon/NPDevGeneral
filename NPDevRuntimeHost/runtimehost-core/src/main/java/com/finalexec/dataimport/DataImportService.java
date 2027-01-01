package com.finalexec.dataimport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.AuthoredWrites;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptPage;
import com.npdev.kernel.concepts.ConceptQuery;
import com.npdev.kernel.concepts.ConceptQueryRequest;
import com.npdev.kernel.concepts.ConceptReadRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * DATA-IMPORT: the runtime side of {@code dataImports[]}. Lists the app's recipes, previews a file
 * against one (a dry run of its first rows), and runs imports as background jobs -- one at a time, in
 * the order they were started, so two big imports never fight over the same rows -- from an uploaded
 * file (streamed to disk, never held in memory), a file an operator dropped in
 * {@code data/imports/inbox}, or the https address the recipe itself declares. A run can be cancelled
 * between steps and, when the recipe declares a {@code runField}, undone afterwards (the rows it
 * created are deleted; rows it updated keep their new values -- an update has no stored "before").
 *
 * <p>Authorization is not decided here: the controller gates who may start an import, and every row
 * is written under the starter's own {@link ExecutionContext}, so the concept's permissions and
 * row-level write rules apply to an import exactly as to a form.
 */
@Service
public class DataImportService {

    private static final Logger LOG = LoggerFactory.getLogger(DataImportService.class);

    private final ModelHolder modelHolder;
    private final ConceptGateway gateway;
    private final DataImportRunStore store;
    private final long maxBytes;
    private final Map<String, DataImportRun> live = new ConcurrentHashMap<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "npdev-data-import");
        thread.setDaemon(true);
        return thread;
    });

    public DataImportService(
            ModelHolder modelHolder,
            ConceptGateway gateway,
            ObjectMapper objectMapper,
            @Value("${npdev.imports.dir:${user.dir}/data/imports}") String directory,
            @Value("${npdev.imports.max-bytes:2147483648}") long maxBytes
    ) {
        this.modelHolder = modelHolder;
        this.gateway = gateway;
        this.store = new DataImportRunStore(Path.of(directory), objectMapper);
        this.maxBytes = maxBytes;
        recoverInterruptedRuns();
    }

    /**
     * A run recorded as QUEUED or RUNNING when the service starts was cut off by a stop or crash (nothing
     * is live yet at construction): record it as FAILED so it no longer looks in progress, keep its counts,
     * leave it undoable when it created rows, and drop the upload it was reading.
     */
    void recoverInterruptedRuns() {
        for (Map<String, Object> recorded : store.list()) {
            Object status = recorded.get("status");
            if (!"QUEUED".equals(status) && !"RUNNING".equals(status)) {
                continue;
            }
            String id = String.valueOf(recorded.get("id"));
            Map<String, Object> updated = new LinkedHashMap<>(recorded);
            updated.put("status", DataImportRun.Status.FAILED.name());
            updated.put("message", "the server stopped while this run was " + String.valueOf(status).toLowerCase(java.util.Locale.ROOT)
                    + "; the rows written before that are kept");
            updated.put("finishedAt", java.time.Instant.now().toString());
            Object counts = recorded.get("counts");
            long created = counts instanceof Map<?, ?> map && map.get("created") instanceof Number number ? number.longValue() : 0;
            boolean hasRunField = definition(String.valueOf(recorded.get("importName")))
                    .map(d -> d.runField() != null).orElse(false);
            updated.put("undoable", hasRunField && created > 0);
            try {
                store.save(id, updated);
                java.nio.file.Files.deleteIfExists(store.uploadPath(id));
                LOG.warn("DATA-IMPORT: run {} was {} when the server stopped; recorded as FAILED", id, status);
            } catch (IOException | RuntimeException exception) {
                LOG.warn("DATA-IMPORT: could not record interrupted run {}: {}", id, exception.getMessage());
            }
        }
    }

    @PreDestroy
    void stop() {
        live.values().forEach(run -> run.cancelRequested.set(true));
        worker.shutdownNow();
    }

    // ---------------------------------------------------------------- catalog

    public List<DataImportDefinition> definitions() {
        List<DataImportDefinition> out = new ArrayList<>();
        CompiledModel model = modelHolder.get();
        if (model != null) {
            for (JsonNode node : model.getDataImports()) {
                out.add(DataImportDefinition.from(node));
            }
        }
        return out;
    }

    public Optional<DataImportDefinition> definition(String name) {
        return definitions().stream().filter(d -> d.name().equals(name)).findFirst();
    }

    /** What the Imports dialog shows for a recipe (never the expressions' runtime state). */
    public static Map<String, Object> describe(DataImportDefinition d) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", d.name());
        out.put("label", d.label());
        out.put("description", d.description());
        out.put("concept", d.concept());
        out.put("format", d.source().format().name().toLowerCase(java.util.Locale.ROOT));
        out.put("delimiter", String.valueOf(d.source().delimiter()));
        out.put("header", d.source().header());
        out.put("columns", d.source().columns());
        out.put("encoding", d.source().encoding());
        out.put("url", d.source().url());
        out.put("fields", d.fields());
        out.put("where", d.where());
        out.put("key", d.key());
        out.put("mode", d.mode().name().toLowerCase(java.util.Locale.ROOT));
        out.put("updateFields", d.effectiveUpdateFields());
        out.put("references", d.referenceLookups());
        out.put("runField", d.runField());
        out.put("undoable", d.runField() != null);
        out.put("batchSize", d.batchSize());
        out.put("provenance", d.provenance());
        return out;
    }

    public List<String> inboxFiles() {
        try {
            return store.inboxFiles();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    // ---------------------------------------------------------------- dry run

    /** Reads the first {@code maxRows} rows of {@code body} and says what each would do; writes nothing. */
    public Map<String, Object> preview(String name, InputStream body, int maxRows, ExecutionContext context) throws IOException {
        DataImportDefinition definition = require(name);
        DataImportRun run = new DataImportRun("preview-" + UUID.randomUUID(), name, definition.concept(),
                context.tenantId(), context.actorId(), "preview", definition.provenance(), false);
        try (ImportSourceReader reader = ImportSourceReader.open(body, definition.source())) {
            List<DataImportEngine.PreviewRow> rows = new DataImportEngine(definition, modelHolder.get(), gateway, context)
                    .preview(reader, run, Math.max(1, Math.min(maxRows, 200)));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("importName", name);
            out.put("columns", reader.columns());
            List<Map<String, Object>> rendered = new ArrayList<>();
            for (DataImportEngine.PreviewRow row : rows) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("line", row.line());
                entry.put("action", row.action());
                entry.put("data", row.data());
                entry.put("notes", row.problems());
                rendered.add(entry);
            }
            out.put("rows", rendered);
            out.put("counts", run.toMap().get("counts"));
            return out;
        }
    }

    // ---------------------------------------------------------------- starting runs

    /** Streams {@code body} to disk (size-capped, hashed) and queues the run. */
    public Map<String, Object> startFromUpload(String name, InputStream body, String fileName, ExecutionContext context)
            throws IOException {
        DataImportDefinition definition = require(name);
        DataImportRun run = newRun(definition, context, fileName == null || fileName.isBlank() ? "upload" : fileName);
        Path file = store.uploadPath(run.id());
        copyCapped(body, file, run);
        return queue(definition, run, file, true, context);
    }

    /** Queues a run over a file already in {@code data/imports/inbox} (left in place afterwards). */
    public Map<String, Object> startFromInbox(String name, String fileName, ExecutionContext context) throws IOException {
        DataImportDefinition definition = require(name);
        Path file = store.inboxFile(fileName);
        DataImportRun run = newRun(definition, context, "inbox/" + file.getFileName());
        try (InputStream in = Files.newInputStream(file)) {
            run.source(Files.size(file), sha256(in));
        }
        return queue(definition, run, file, false, context);
    }

    /** Downloads the recipe's own declared https url, then queues the run. Never an address the caller supplies. */
    public Map<String, Object> startFromUrl(String name, ExecutionContext context) throws IOException {
        DataImportDefinition definition = require(name);
        String url = definition.source().url();
        if (url == null || !url.startsWith("https://")) {
            throw new IllegalArgumentException("import " + name + " declares no https source.url to fetch");
        }
        DataImportRun run = newRun(definition, context, url);
        Path file = store.uploadPath(run.id());
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(30))
                .header("User-Agent", "npdev-data-import").GET().build();
        HttpResponse<InputStream> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("download of " + url + " was interrupted", exception);
        }
        if (response.statusCode() / 100 != 2) {
            response.body().close();
            throw new IOException("download of " + url + " answered HTTP " + response.statusCode());
        }
        if (!response.uri().getScheme().equals("https")) {
            response.body().close();
            throw new IOException("download of " + url + " was redirected away from https");
        }
        try (InputStream in = response.body()) {
            copyCapped(in, file, run);
        }
        return queue(definition, run, file, true, context);
    }

    private DataImportRun newRun(DataImportDefinition definition, ExecutionContext context, String sourceName) {
        return new DataImportRun(UUID.randomUUID().toString(), definition.name(), definition.concept(), context.tenantId(),
                context.actorId(), sourceName, definition.provenance(), definition.runField() != null);
    }

    private Map<String, Object> queue(DataImportDefinition definition, DataImportRun run, Path file, boolean deleteAfter,
                                      ExecutionContext context) {
        live.put(run.id(), run);
        store.save(run);
        worker.submit(() -> execute(definition, run, file, deleteAfter, context));
        return run.toMap();
    }

    private void execute(DataImportDefinition definition, DataImportRun run, Path file, boolean deleteAfter,
                         ExecutionContext context) {
        run.started();
        store.save(run);
        DataImportRunStore.RejectedCsv rejected = store.rejectedCsv(run.id());
        // The terminal status is published LAST: a client that sees SUCCEEDED/FAILED/CANCELLED may read the
        // rejected-rows file and expects it complete (the writer is buffered until close) and the upload gone.
        DataImportRun.Status outcome = DataImportRun.Status.FAILED;
        String message = "the import stopped before it finished";
        try (InputStream in = Files.newInputStream(file);
             ImportSourceReader reader = ImportSourceReader.open(in, definition.source())) {
            new DataImportEngine(definition, modelHolder.get(), gateway, context)
                    .run(reader, run, rejected, () -> store.save(run));
            if (run.cancelRequested.get()) {
                outcome = DataImportRun.Status.CANCELLED;
                message = "cancelled after " + run.read() + " row(s)";
            } else {
                outcome = DataImportRun.Status.SUCCEEDED;
                message = null;
            }
        } catch (RuntimeException | IOException exception) {
            LOG.warn("data import {} ({}) failed", run.id(), definition.name(), exception);
            outcome = DataImportRun.Status.FAILED;
            message = exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
        } finally {
            try {
                rejected.close();
            } catch (IOException ignored) {
                // the run record below still says how many rows were rejected
            }
            if (deleteAfter) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException ignored) {
                    // a leftover upload costs disk, not correctness
                }
            }
            run.finished(outcome, message);
            store.save(run);
            live.remove(run.id());
        }
    }

    // ---------------------------------------------------------------- runs

    public Optional<Map<String, Object>> run(String id) {
        DataImportRun running = live.get(id);
        return running != null ? Optional.of(running.toMap()) : store.load(id);
    }

    /** Recorded runs, newest first; a caller without a tenant override sees only their own tenant's. */
    public List<Map<String, Object>> runs(String tenantFilter, int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> run : store.list()) {
            DataImportRun running = live.get(String.valueOf(run.get("id")));
            Map<String, Object> current = running != null ? running.toMap() : run;
            if (tenantFilter == null || tenantFilter.equals(current.get("tenantId"))) {
                out.add(current);
            }
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
    }

    public Path rejectedFile(String id) {
        Path file = store.rejectedPath(id);
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("run " + id + " has no rejected rows");
        }
        return file;
    }

    public boolean cancel(String id) {
        DataImportRun running = live.get(id);
        if (running == null) {
            return false;
        }
        running.cancelRequested.set(true);
        return true;
    }

    /** Deletes the rows a finished run created (needs the recipe's runField); returns the updated run. */
    public Map<String, Object> undo(String id, ExecutionContext context) {
        if (live.containsKey(id)) {
            throw new IllegalStateException("run " + id + " is still working; cancel it first");
        }
        Map<String, Object> recorded = store.load(id).orElseThrow(() -> new IllegalArgumentException("no run " + id));
        if ("UNDONE".equals(recorded.get("status"))) {
            throw new IllegalStateException("run " + id + " was already undone");
        }
        DataImportDefinition definition = require(String.valueOf(recorded.get("importName")));
        if (definition.runField() == null) {
            throw new IllegalStateException("import " + definition.name() + " declares no runField, so its rows cannot be "
                    + "told apart from rows created any other way");
        }
        long deleted = 0;
        List<String> failures = new ArrayList<>();
        int offset = 0;
        while (true) {
            ConceptQuery query = new ConceptQuery(List.of(ConceptQuery.Filter.eq(definition.runField(), id)),
                    List.of(ConceptQuery.Sort.asc("id")), offset, ConceptQuery.MAX_LIMIT);
            // The import's own run mark, which may be a field nobody is shown.
            ConceptPage page = AuthoredWrites.run(() ->
                    gateway.query(new ConceptQueryRequest(definition.concept(), context.tenantId(), query), context));
            if (page.items().isEmpty()) {
                break;
            }
            for (ConceptRecord record : page.items()) {
                try {
                    gateway.delete(new ConceptReadRequest(definition.concept(), record.id(), context.tenantId()), context);
                    deleted++;
                } catch (RuntimeException exception) {
                    // a row another row still points at (onDelete restrict), or one this caller may not delete:
                    // it stays, it is reported, and the next page skips past it
                    offset++;
                    if (failures.size() < DataImportRun.REJECTED_SAMPLE_SIZE) {
                        failures.add(record.id() + ": " + exception.getMessage());
                    }
                }
            }
        }
        Map<String, Object> updated = new LinkedHashMap<>(recorded);
        updated.put("status", offset == 0 ? "UNDONE" : String.valueOf(recorded.get("status")));
        updated.put("undoneRows", deleted);
        updated.put("undoFailures", offset);
        updated.put("undoFailureSample", failures);
        updated.put("undoable", offset > 0);
        updated.put("undoneBy", context.actorId());
        store.save(id, updated);
        return updated;
    }

    // ---------------------------------------------------------------- helpers

    private DataImportDefinition require(String name) {
        return definition(name).orElseThrow(() -> new IllegalArgumentException("no import named " + name));
    }

    private void copyCapped(InputStream body, Path file, DataImportRun run) throws IOException {
        MessageDigest digest = sha256Digest();
        long total = 0;
        try (InputStream in = new DigestInputStream(body, digest); OutputStream out = Files.newOutputStream(file)) {
            byte[] buffer = new byte[1 << 16];
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    out.close();
                    Files.deleteIfExists(file);
                    throw new IllegalArgumentException("the file is larger than npdev.imports.max-bytes (" + maxBytes + " bytes)");
                }
                out.write(buffer, 0, read);
            }
        }
        run.source(total, HexFormat.of().formatHex(digest.digest()));
    }

    private static String sha256(InputStream in) throws IOException {
        MessageDigest digest = sha256Digest();
        try (DigestInputStream digesting = new DigestInputStream(in, digest)) {
            digesting.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
