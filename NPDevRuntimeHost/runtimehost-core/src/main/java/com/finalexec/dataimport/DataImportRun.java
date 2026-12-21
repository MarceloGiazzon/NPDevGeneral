package com.finalexec.dataimport;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * DATA-IMPORT: one execution of a recipe -- who started it, on which file, what happened to every
 * row (counted, never only "ok"), and what can still be done with it (cancel while it runs, undo its
 * created rows afterwards). Persisted as JSON by {@link DataImportRunStore} after every step, so a
 * restart never loses the record of what an import did.
 */
public final class DataImportRun {

    public enum Status { QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED, UNDONE }

    /** How many rejected rows are kept on the run itself for the dialog; the full list is the CSV file. */
    static final int REJECTED_SAMPLE_SIZE = 20;

    private final String id;
    private final String importName;
    private final String concept;
    private final String tenantId;
    private final String startedBy;
    private final String sourceName;
    private final Map<String, String> provenance;
    private final boolean undoable;
    private final Instant createdAt = Instant.now();
    private volatile Status status = Status.QUEUED;
    private volatile Instant startedAt;
    private volatile Instant finishedAt;
    private volatile String message;
    private volatile long sourceBytes;
    private volatile String sourceSha256;
    private volatile long undoneRows;
    final AtomicLong read = new AtomicLong();
    final AtomicLong filtered = new AtomicLong();
    final AtomicLong created = new AtomicLong();
    final AtomicLong updated = new AtomicLong();
    final AtomicLong unchanged = new AtomicLong();
    final AtomicLong notFound = new AtomicLong();
    final AtomicLong rejected = new AtomicLong();
    final AtomicBoolean cancelRequested = new AtomicBoolean();
    private final List<Map<String, Object>> rejectedSample = new ArrayList<>();

    DataImportRun(String id, String importName, String concept, String tenantId, String startedBy, String sourceName,
                  Map<String, String> provenance, boolean undoable) {
        this.id = id;
        this.importName = importName;
        this.concept = concept;
        this.tenantId = tenantId;
        this.startedBy = startedBy;
        this.sourceName = sourceName;
        this.provenance = provenance == null ? Map.of() : Map.copyOf(provenance);
        this.undoable = undoable;
    }

    public String id() { return id; }
    public String importName() { return importName; }
    public String concept() { return concept; }
    public String tenantId() { return tenantId; }
    public Status status() { return status; }
    public boolean undoable() { return undoable; }
    public long created() { return created.get(); }
    public long updated() { return updated.get(); }
    public long unchanged() { return unchanged.get(); }
    public long rejected() { return rejected.get(); }
    public long filtered() { return filtered.get(); }
    public long notFound() { return notFound.get(); }
    public long read() { return read.get(); }
    public String message() { return message; }

    void started() {
        status = Status.RUNNING;
        startedAt = Instant.now();
    }

    void finished(Status finalStatus, String finalMessage) {
        status = finalStatus;
        message = finalMessage;
        finishedAt = Instant.now();
    }

    void undone(long rows) {
        undoneRows = rows;
        status = Status.UNDONE;
    }

    void source(long bytes, String sha256) {
        sourceBytes = bytes;
        sourceSha256 = sha256;
    }

    synchronized void sampleRejected(long line, String reason, Map<String, Object> values) {
        if (rejectedSample.size() < REJECTED_SAMPLE_SIZE) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("line", line);
            entry.put("reason", reason);
            entry.put("values", values == null ? Map.of() : values);
            rejectedSample.add(entry);
        }
    }

    boolean terminal() {
        return status != Status.QUEUED && status != Status.RUNNING;
    }

    /** The JSON shape the API returns and the run store writes. */
    public synchronized Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("importName", importName);
        out.put("concept", concept);
        out.put("tenantId", tenantId);
        out.put("startedBy", startedBy);
        out.put("source", sourceName);
        out.put("sourceBytes", sourceBytes);
        out.put("sourceSha256", sourceSha256);
        out.put("status", status.name());
        out.put("message", message);
        out.put("createdAt", createdAt.toString());
        out.put("startedAt", startedAt == null ? null : startedAt.toString());
        out.put("finishedAt", finishedAt == null ? null : finishedAt.toString());
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("read", read.get());
        counts.put("filtered", filtered.get());
        counts.put("created", created.get());
        counts.put("updated", updated.get());
        counts.put("unchanged", unchanged.get());
        counts.put("notFound", notFound.get());
        counts.put("rejected", rejected.get());
        out.put("counts", counts);
        out.put("rejectedSample", List.copyOf(rejectedSample));
        out.put("undoable", undoable && status != Status.UNDONE && created.get() > 0 && terminal());
        out.put("undoneRows", undoneRows);
        out.put("provenance", provenance);
        return out;
    }
}
