package com.npdev.adapters.signature.x509;

import java.util.Locale;

/**
 * What {@code sign} does with a document that is a PDF -- a map with {@code contentBase64} whose {@code contentType} is
 * {@code application/pdf}, the shape {@code documentRender} returns (REG-384 slice 5). Anything else (text, JSON, other files) is
 * always signed as a detached CAdES signature, whatever this says.
 *
 * <ul>
 *   <li>{@link #PADES} (the default): the signature is written INTO the PDF (PAdES, an incremental update that leaves every byte
 *       of the original in place); the signed PDF comes back in the record's {@code artifact}. A document that says it is a PDF
 *       and is not a readable, unencrypted, unsigned PDF is refused ({@code SIGNATURE_ARGS_INVALID}).</li>
 *   <li>{@link #DETACHED}: the signature is a CMS over the PDF's own bytes, to be kept beside the file as a {@code .p7s}.</li>
 * </ul>
 */
public enum PdfFormat {
    PADES, DETACHED;

    /** A blank value is the default (PADES); anything else that is not pades|detached is an error, never a guess. */
    public static PdfFormat parse(String text) {
        String value = text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "", "pades" -> PADES;
            case "detached" -> DETACHED;
            default -> throw new IllegalArgumentException("npdev.signature.pdf='" + text + "' is not one of pades|detached");
        };
    }
}
