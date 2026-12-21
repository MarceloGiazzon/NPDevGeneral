package com.finalexec.dataimport;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.zip.GZIPInputStream;

/**
 * DATA-IMPORT: streams the rows of one input file -- CSV (RFC 4180 quoting, any one-character
 * delimiter, a quoted value may span lines), TSV (tab-separated, no quoting) or JSON Lines -- as
 * column-name -> value maps, without ever holding the file in memory. gzip is detected from the
 * first two bytes, so a {@code .csv.gz} needs no declaration; a UTF-8 byte-order mark is skipped and
 * makes the file read as UTF-8 whatever encoding the recipe declares.
 *
 * <p>CSV/TSV values are text; a JSON Lines row keeps its JSON types (numbers, booleans, nested
 * objects -- which the recipe's expressions reach with dotted paths like {@code product.code}).
 * A header name that is not an identifier ({@code "Word Count"}, {@code "Gíria"}) is also offered under
 * its identifier form ({@code Word_Count}, {@code Giria}: accents dropped, anything else becomes
 * {@code _}) so an expression can name it.
 */
public final class ImportSourceReader implements Iterator<ImportSourceReader.SourceRow>, Closeable {

    /** One row: the 1-based line it starts on, its values, and a parse problem (then values is empty). */
    public record SourceRow(long line, Map<String, Object> values, String problem) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final DataImportDefinition.Source source;
    private final BufferedReader reader;
    private List<String> columns;
    private long line;
    private SourceRow next;
    private boolean done;

    private ImportSourceReader(DataImportDefinition.Source source, BufferedReader reader) {
        this.source = source;
        this.reader = reader;
    }

    public static ImportSourceReader open(InputStream raw, DataImportDefinition.Source source) throws IOException {
        BufferedInputStream buffered = new BufferedInputStream(raw, 1 << 16);
        buffered.mark(2);
        int first = buffered.read();
        int second = buffered.read();
        buffered.reset();
        InputStream decoded = first == 0x1f && second == 0x8b
                ? new BufferedInputStream(new GZIPInputStream(buffered, 1 << 16), 1 << 16) : buffered;
        // A UTF-8 byte-order mark says what the file is, whatever the recipe declared: skip it and read UTF-8.
        decoded.mark(3);
        boolean bom = decoded.read() == 0xEF && decoded.read() == 0xBB && decoded.read() == 0xBF;
        if (!bom) {
            decoded.reset();
        }
        Charset charset = bom ? java.nio.charset.StandardCharsets.UTF_8 : Charset.forName(source.encoding());
        BufferedReader reader = new BufferedReader(new InputStreamReader(decoded, charset), 1 << 16);
        ImportSourceReader out = new ImportSourceReader(source, reader);
        out.start();
        return out;
    }

    /** The column names in effect (from {@code columns}, else from the header); empty for JSON Lines. */
    public List<String> columns() {
        return columns == null ? List.of() : columns;
    }

    private void start() throws IOException {
        for (int i = 0; i < source.skipLines(); i++) {
            if (reader.readLine() == null) {
                done = true;
                return;
            }
            line++;
        }
        if (source.format() == DataImportDefinition.Format.JSONL) {
            return;
        }
        List<String> header = null;
        if (source.header()) {
            header = readRecord();
            if (header == null) {
                done = true;
                return;
            }
            if (source.columns().isEmpty()) {
                List<String> trimmed = new ArrayList<>();
                header.forEach(name -> trimmed.add(name.trim()));
                header = trimmed;
            }
        }
        columns = !source.columns().isEmpty() ? source.columns() : (header == null ? List.of() : header);
    }

    @Override
    public boolean hasNext() {
        if (next != null) {
            return true;
        }
        if (done) {
            return false;
        }
        try {
            next = readRow();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        if (next == null) {
            done = true;
        }
        return next != null;
    }

    @Override
    public SourceRow next() {
        if (!hasNext()) {
            throw new NoSuchElementException();
        }
        SourceRow row = next;
        next = null;
        return row;
    }

    private SourceRow readRow() throws IOException {
        if (source.format() == DataImportDefinition.Format.JSONL) {
            String text;
            do {
                text = reader.readLine();
                if (text == null) {
                    return null;
                }
                line++;
            } while (text.isBlank());
            try {
                Object parsed = JSON.readValue(text, Object.class);
                if (!(parsed instanceof Map<?, ?>)) {
                    return new SourceRow(line, Map.of(), "line is JSON but not an object");
                }
                return new SourceRow(line, JSON.convertValue(parsed, MAP_TYPE), null);
            } catch (IOException exception) {
                return new SourceRow(line, Map.of(), "line is not valid JSON: " + firstLine(exception.getMessage()));
            }
        }
        List<String> record;
        long startLine;
        do {
            startLine = line + 1;
            record = readRecord();
            if (record == null) {
                return null;
            }
        } while (record.size() == 1 && record.get(0).isEmpty()); // blank line
        Map<String, Object> values = new LinkedHashMap<>();
        for (int i = 0; i < columns.size(); i++) {
            String name = columns.get(i);
            String value = i < record.size() ? record.get(i) : null;
            values.put(name, value);
            String identifier = identifierForm(name);
            if (!identifier.equals(name) && !identifier.isEmpty()) {
                values.putIfAbsent(identifier, value);
            }
        }
        return new SourceRow(startLine, values, null);
    }

    /** One delimited record, or null at end of input. TSV never quotes; CSV follows RFC 4180. */
    private List<String> readRecord() throws IOException {
        if (source.format() == DataImportDefinition.Format.TSV) {
            String text = reader.readLine();
            if (text == null) {
                return null;
            }
            line++;
            return List.of(text.split("\t", -1));
        }
        char delimiter = source.delimiter();
        List<String> fields = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        boolean any = false;
        int c;
        while ((c = reader.read()) != -1) {
            any = true;
            char ch = (char) c;
            if (quoted) {
                if (ch == '"') {
                    reader.mark(1);
                    int peek = reader.read();
                    if (peek == '"') {
                        current.append('"');
                    } else {
                        quoted = false;
                        if (peek != -1) {
                            reader.reset();
                        }
                    }
                } else {
                    if (ch == '\n') {
                        line++;
                    }
                    current.append(ch);
                }
            } else if (ch == '"' && current.length() == 0) {
                quoted = true;
            } else if (ch == delimiter) {
                fields.add(current.toString());
                current.setLength(0);
            } else if (ch == '\r') {
                // swallowed; \n ends the record
            } else if (ch == '\n') {
                line++;
                fields.add(current.toString());
                return fields;
            } else {
                current.append(ch);
            }
        }
        if (!any) {
            return null;
        }
        line++;
        fields.add(current.toString());
        return fields;
    }

    static String identifierForm(String name) {
        String plain = java.text.Normalizer.normalize(name.trim(), java.text.Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        String replaced = plain.replaceAll("[^A-Za-z0-9_]", "_");
        if (!replaced.isEmpty() && Character.isDigit(replaced.charAt(0))) {
            replaced = "_" + replaced;
        }
        return replaced;
    }

    private static String firstLine(String message) {
        if (message == null) {
            return "";
        }
        int newline = message.indexOf('\n');
        return newline < 0 ? message : message.substring(0, newline);
    }

    @Override
    public void close() throws IOException {
        reader.close();
    }
}
