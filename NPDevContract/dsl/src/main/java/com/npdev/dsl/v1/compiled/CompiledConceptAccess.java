package com.npdev.dsl.v1.compiled;

/**
 * LNCH-13: a compiled row-level (data-scoped) authorization rule on a concept (from
 * {@code access: { read, write, delete }}). {@code read} scopes which rows a query/list may return;
 * {@code write} scopes which rows a save may affect (and a delete too, unless {@code delete} is
 * declared). REG-364: {@code delete} is optional and judged on the STORED row only. Any may be absent.
 * P6: {@code publicRead} is the separate anonymous grant ({@code access.public}), null when undeclared.
 */
public final class CompiledConceptAccess {
    private final String read;
    private final String write;
    private final String delete;
    private final CompiledPublicRead publicRead;

    public CompiledConceptAccess(String read, String write) {
        this(read, write, null, null);
    }

    public CompiledConceptAccess(String read, String write, CompiledPublicRead publicRead) {
        this(read, write, null, publicRead);
    }

    public CompiledConceptAccess(String read, String write, String delete, CompiledPublicRead publicRead) {
        this.read = (read == null || read.isBlank()) ? null : read.trim();
        this.write = (write == null || write.isBlank()) ? null : write.trim();
        this.delete = (delete == null || delete.isBlank()) ? null : delete.trim();
        this.publicRead = publicRead;
    }

    public String getRead() {
        return read;
    }

    public String getWrite() {
        return write;
    }

    /** REG-364: the optional delete rule; null means {@code write} governs deletes. */
    public String getDelete() {
        return delete;
    }

    public CompiledPublicRead getPublicRead() {
        return publicRead;
    }
}
