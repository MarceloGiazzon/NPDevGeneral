package com.npdev.dsl.v1.ast;

/**
 * LNCH-13: an author-declared row-level (data-scoped) authorization rule on a concept
 * ({@code access: { read, write, delete }}). Each expression is evaluated per-record through the
 * platform's unified expression language ({@code ComputedExpression}), with {@code $user.*}
 * pseudo-fields available alongside the record's own fields. REG-364: {@code delete} is optional;
 * when declared it alone decides which stored rows a delete may remove, otherwise {@code write}
 * governs deletes as before. P6: {@code access.public} is the
 * separate anonymous read grant -- see {@link PublicReadAst}.
 */
public final class ConceptAccessAst {
    private final String read;
    private final String write;
    private final String delete;
    private final PublicReadAst publicRead;

    public ConceptAccessAst(String read, String write) {
        this(read, write, null, null);
    }

    public ConceptAccessAst(String read, String write, PublicReadAst publicRead) {
        this(read, write, null, publicRead);
    }

    public ConceptAccessAst(String read, String write, String delete, PublicReadAst publicRead) {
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

    /** REG-364: the optional delete rule, judged on the stored row; null = {@code write} governs deletes. */
    public String getDelete() {
        return delete;
    }

    public PublicReadAst getPublicRead() {
        return publicRead;
    }
}
