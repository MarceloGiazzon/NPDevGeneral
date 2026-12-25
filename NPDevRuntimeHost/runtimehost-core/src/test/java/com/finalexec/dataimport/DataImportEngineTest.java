package com.finalexec.dataimport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptGateways;
import com.npdev.kernel.concepts.ConceptListRequest;
import com.npdev.kernel.concepts.ConceptPage;
import com.npdev.kernel.concepts.ConceptQueryRequest;
import com.npdev.kernel.concepts.ConceptReadRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptWriteRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DATA-IMPORT: the import engine end to end over a real compiled model and the in-memory gateway --
 * every source format, the where filter, type conversion, natural-key upsert across steps, update
 * mode, reference lookups, the run stamp, gateway refusals, the dry run, and (through the service)
 * a background run, its persisted record, its rejected-rows file and its undo.
 */
class DataImportEngineTest {

    private static final ExecutionContext CONTEXT = new ExecutionContext("t1", "ana", Map.of(), Set.of("ADMIN"));

    private static final String MODEL = """
            {
              "namespace": "dataimport.engine.test", "dslVersion": "3.0.0", "version": "1.0",
              "concepts": [
                { "name": "Word", "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true },
                  { "name": "language", "type": "string", "required": true },
                  { "name": "text", "type": "string", "required": true },
                  { "name": "normalized", "type": "string" },
                  { "name": "anagramKey", "type": "string" },
                  { "name": "rawCount", "type": "long" },
                  { "name": "tier", "type": "enum", "enumValues": ["COMMON", "RARE"] },
                  { "name": "seenOn", "type": "date" },
                  { "name": "slang", "type": "boolean" },
                  { "name": "importRun", "type": "string" }
                ] },
                { "name": "Product", "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true },
                  { "name": "sku", "type": "string" },
                  { "name": "name", "type": "string" }
                ] },
                { "name": "Price", "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true },
                  { "name": "productId", "type": "reference", "reference": { "target": "Product" } },
                  { "name": "code", "type": "string" },
                  { "name": "amount", "type": "decimal" }
                ] }
              ],
              "dataImports": [
                { "name": "Frequency", "concept": "Word",
                  "source": { "format": "csv", "delimiter": " ", "header": false, "columns": ["word", "count"] },
                  "fields": { "language": "'pt-BR'", "text": "lower(trim(word))", "normalized": "unaccent(lower(trim(word)))",
                              "anagramKey": "sortChars(unaccent(lower(trim(word))))", "rawCount": "count" },
                  "where": "length(trim(word)) >= 2",
                  "key": ["language", "text"], "updateFields": ["rawCount"], "runField": "importRun", "batchSize": 3 },
                { "name": "Bulk", "concept": "Word",
                  "source": { "format": "csv", "delimiter": " ", "header": false, "columns": ["word", "count"] },
                  "fields": { "language": "'pt-BR'", "text": "word", "rawCount": "count" },
                  "key": ["language", "text"], "updateFields": ["rawCount"] },
                { "name": "Tiers", "concept": "Word",
                  "source": { "format": "csv", "encoding": "windows-1252" },
                  "fields": { "language": "'pt-BR'", "text": "Palavra", "tier": "Faixa", "seenOn": "Visto_em", "slang": "Giria" },
                  "key": ["language", "text"], "mode": "update", "updateFields": ["tier", "seenOn", "slang"] },
                { "name": "Prices", "concept": "Price", "source": { "format": "jsonl" },
                  "fields": { "productId": "product.sku", "code": "product.code", "amount": "price" },
                  "references": { "productId": { "by": "sku" } } }
              ]
            }
            """;

    @TempDir
    Path temp;

    private final CompiledModel model = compile();
    private final RecordingGateway gateway = new RecordingGateway(ConceptGateways.inMemory());

    @Test
    void spaceDelimitedFrequencyListUpsertsAcrossStepsAndIsIdempotent() throws Exception {
        String file = "de 900\nque 800\na 700\nação 50\nCoração 40\nnão 30\nque 5\n";
        DataImportRun first = run("Frequency", file);
        assertEquals(7, first.read());
        assertEquals(1, first.filtered(), "'a' is shorter than two letters");
        assertEquals(5, first.created(), "de, que, ação, coração, não");
        assertEquals(1, first.updated(), "the second 'que' (a later step: batchSize 3) updates the first");
        assertEquals(0, first.rejected());
        assertTrue(gateway.createdAsAuthored, "an import may name any declared lifecycle state");

        ConceptRecord acao = word("ação").orElseThrow();
        assertEquals("acao", acao.data().get("normalized"));
        assertEquals("aaco", acao.data().get("anagramKey"), "sortChars(unaccent(...)) is the anagram key");
        assertEquals(50L, ((Number) acao.data().get("rawCount")).longValue());
        assertEquals(first.id(), acao.data().get("importRun"), "the run that created the row is stamped on it");
        assertEquals(5L, ((Number) word("que").orElseThrow().data().get("rawCount")).longValue());

        DataImportRun again = run("Frequency", "de 900\nque 5\n");
        assertEquals(0, again.created());
        assertEquals(2, again.unchanged(), "a re-run of the same values writes nothing");
        assertEquals(first.id(), word("de").orElseThrow().data().get("importRun"),
                "an update never re-stamps the row: undo of the second run must not delete it");

        DataImportRun changed = run("Frequency", "de 901\n");
        assertEquals(1, changed.updated());
        assertEquals(901L, ((Number) word("de").orElseThrow().data().get("rawCount")).longValue());
    }

    @Test
    void conversionProblemsRejectTheRowWithTheLineAndTheImportGoesOn() throws Exception {
        List<String> reasons = new ArrayList<>();
        List<Long> lines = new ArrayList<>();
        DataImportRun run = run("Frequency", "casa 10\nbola muitas\ncarro 3\n", (line, reason, values) -> {
            lines.add(line);
            reasons.add(reason);
        });
        assertEquals(2, run.created());
        assertEquals(1, run.rejected());
        assertEquals(List.of(2L), lines);
        assertTrue(reasons.get(0).contains("rawCount") && reasons.get(0).contains("not a number"), reasons.toString());
    }

    @Test
    void gatewayRefusalIsARejectionNotAFailure() throws Exception {
        gateway.refuseText = "proibido";
        DataImportRun run = run("Frequency", "casa 1\nproibido 2\nbola 3\n");
        assertEquals(2, run.created());
        assertEquals(1, run.rejected());
    }

    @Test
    void updateModeEnrichesExistingRowsAndSkipsUnknownOnesFromAWindows1252FileWithAHeader() throws Exception {
        run("Frequency", "casa 10\ngíria 3\n");
        String csv = "Palavra,Faixa,Visto em,Gíria\r\ncasa,common,2026-12-01,não\r\n\"gíria\",RARE,2026-12-02,sim\r\nnada,RARE,,\r\n";
        DataImportRun run = run("Tiers", csv, Charset.forName("windows-1252"), false);
        assertEquals(2, run.updated());
        assertEquals(1, run.notFound(), "mode update never creates 'nada'");
        assertEquals(0, run.created());
        ConceptRecord casa = word("casa").orElseThrow();
        assertEquals("COMMON", casa.data().get("tier"), "an enum value is matched case-insensitively and stored canonically");
        assertEquals("2026-12-01", casa.data().get("seenOn"));
        assertEquals(false, casa.data().get("slang"));
        assertEquals(10L, ((Number) casa.data().get("rawCount")).longValue(), "a field outside updateFields keeps its value");
        assertEquals(true, word("gíria").orElseThrow().data().get("slang"));
        assertFalse(word("nada").isPresent());
    }

    @Test
    void gzipQuotedMultilineCsvWithBomIsReadAsOneRow() throws Exception {
        String csv = "\uFEFFPalavra,Faixa,Visto em,Gíria\n\"casa\",\"RARE\",\"2026-01-02\",\"sim\"\n";
        run("Frequency", "casa 1\n");
        DataImportRun run = run("Tiers", csv, StandardCharsets.UTF_8, true);
        assertEquals(1, run.updated(), "the BOM must not end up in the first column name");
        assertTrue(word("casa").isPresent());

        DataImportDefinition.Source utf8 = new DataImportDefinition.Source(DataImportDefinition.Format.CSV, ',', true,
                List.of(), "UTF-8", 0, null);
        try (ImportSourceReader reader = ImportSourceReader.open(new ByteArrayInputStream(
                "a,b\n\"one\ntwo\",\"say \"\"hi\"\"\"\nx,y\n".getBytes(StandardCharsets.UTF_8)), utf8)) {
            ImportSourceReader.SourceRow row = reader.next();
            assertEquals("one\ntwo", row.values().get("a"));
            assertEquals("say \"hi\"", row.values().get("b"));
            assertEquals(2, row.line());
            assertEquals(4, reader.next().line(), "line numbers count the physical lines a quoted value spans");
        }
    }

    @Test
    void skipLinesDropsAPreambleBeforeTheHeaderAndLineNumbersStillCountIt() throws Exception {
        int skipLines = 2;
        DataImportDefinition.Source source = new DataImportDefinition.Source(DataImportDefinition.Format.CSV, ',', true,
                List.of(), "UTF-8", skipLines, null);
        assertEquals(2, source.skipLines());
        try (ImportSourceReader reader = ImportSourceReader.open(new ByteArrayInputStream(
                "Exported 2026-12-21\nby the old system\nword,count\ncasa,3\n".getBytes(StandardCharsets.UTF_8)), source)) {
            assertEquals(List.of("word", "count"), reader.columns(), "the header is read after the skipped lines");
            ImportSourceReader.SourceRow row = reader.next();
            assertEquals("casa", row.values().get("word"));
            assertEquals(4, row.line(), "a rejected row names the line of the original file");
            assertFalse(reader.hasNext(), "nothing after the last data line");
        }
    }

    @Test
    void jsonLinesReachNestedValuesAndReferencesAreLookedUpByNaturalValue() throws Exception {
        gateway.save(new ConceptWriteRequest("Product", "p1", null, Map.of("id", "p1", "sku", "SKU-1", "name", "One")), CONTEXT);
        gateway.save(new ConceptWriteRequest("Product", "p2", null, Map.of("id", "p2", "sku", "SKU-2", "name", "Two")), CONTEXT);
        gateway.save(new ConceptWriteRequest("Product", "p3", null, Map.of("id", "p3", "sku", "SKU-2", "name", "Twin")), CONTEXT);
        List<String> reasons = new ArrayList<>();
        DataImportRun run = run("Prices", """
                {"product": {"sku": "SKU-1", "code": "A"}, "price": 10.5}

                {"product": {"sku": "SKU-9", "code": "B"}, "price": 1}
                {"product": {"sku": "SKU-2", "code": "C"}, "price": 2}
                not json
                """, (line, reason, values) -> reasons.add(line + ":" + reason));
        assertEquals(1, run.created());
        assertEquals(3, run.rejected());
        String all = String.join(" | ", reasons);
        assertTrue(all.contains("3:productId: no Product has sku = 'SKU-9'"), all);
        assertTrue(all.contains("4:productId: more than one Product has sku = 'SKU-2'"), all);
        assertTrue(all.contains("5:line is not valid JSON"), all);
        ConceptRecord price = gateway.query(new ConceptQueryRequest("Price", "t1", null), CONTEXT).items().get(0);
        assertEquals("p1", price.data().get("productId"));
        assertEquals("A", price.data().get("code"));
        assertEquals(0, new java.math.BigDecimal("10.5").compareTo(new java.math.BigDecimal(price.data().get("amount").toString())));
    }

    @Test
    void manyExistingRowsSharingTheConstantKeyPartAreStillMatchedPerStep() throws Exception {
        StringBuilder file = new StringBuilder();
        for (int i = 0; i < 2600; i++) {
            file.append("w").append(i).append(' ').append(i).append('\n');
        }
        long started = System.nanoTime();
        DataImportRun first = run("Bulk", file.toString());
        assertEquals(2600, first.created());
        DataImportRun again = run("Bulk", file.toString());
        System.out.println("DATA-IMPORT bulk: 2 x 2600 rows in " + (System.nanoTime() - started) / 1_000_000 + " ms");
        assertEquals(0, again.created(), "every row exists: language is one equality filter, text the IN list");
        assertEquals(2600, again.unchanged());
    }

    @Test
    void dryRunSaysWhatEachRowWouldDoAndWritesNothing() throws Exception {
        run("Frequency", "casa 10\n");
        DataImportService service = service();
        Map<String, Object> preview = service.preview("Frequency",
                stream("casa 10\ncasa 11\nbola 2\nx 1\nbola 3\nruim abc\n"), 50, CONTEXT);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) preview.get("rows");
        assertEquals(List.of("unchanged", "update", "create", "filtered", "update", "reject"),
                rows.stream().map(r -> String.valueOf(r.get("action"))).collect(Collectors.toList()));
        assertEquals(10L, ((Number) word("casa").orElseThrow().data().get("rawCount")).longValue(), "a dry run writes nothing");
        assertFalse(word("bola").isPresent());
    }

    @Test
    void backgroundRunIsRecordedWithItsRejectedRowsAndCanBeUndone() throws Exception {
        DataImportService service = service();
        Map<String, Object> started = service.startFromUpload("Frequency", stream("casa 1\nbola dois\ncarro 3\n"), "words.txt", CONTEXT);
        String id = String.valueOf(started.get("id"));
        Map<String, Object> done = await(service, id);
        assertEquals("SUCCEEDED", done.get("status"), String.valueOf(done));
        @SuppressWarnings("unchecked")
        Map<String, Object> counts = (Map<String, Object>) done.get("counts");
        assertEquals(2, ((Number) counts.get("created")).intValue());
        assertEquals(1, ((Number) counts.get("rejected")).intValue());
        assertEquals(64, String.valueOf(done.get("sourceSha256")).length());
        assertEquals("words.txt", done.get("source"));
        String rejected = Files.readString(service.rejectedFile(id));
        assertTrue(rejected.startsWith("line,reason,values\n2,"), rejected);
        assertTrue(Files.isRegularFile(temp.resolve("runs").resolve(id + ".json")), "the run is recorded on disk");
        assertFalse(Files.exists(temp.resolve("uploads").resolve(id + ".src")), "the upload is removed after the run");
        assertEquals(1, service.runs("t1", 10).size());
        assertEquals(0, service.runs("other-tenant", 10).size());

        run("Frequency", "casa 9\n"); // an update by another run: undo of the first must still delete casa (it created it)
        Map<String, Object> undone = service.undo(id, CONTEXT);
        assertEquals("UNDONE", undone.get("status"));
        assertEquals(2L, ((Number) undone.get("undoneRows")).longValue());
        assertFalse(word("casa").isPresent());
        assertFalse(word("carro").isPresent());
    }

    @Test
    void aRunCutOffByAStopIsRecordedAsFailedOnTheNextStartAndCanStillBeUndone() throws Exception {
        DataImportService before = service();
        String id = String.valueOf(before.startFromUpload("Frequency", stream("casa 1\ncarro 3\n"), "words.txt", CONTEXT).get("id"));
        await(before, id);
        Path upload = temp.resolve("uploads").resolve(id + ".src");
        for (int i = 0; i < 500 && Files.exists(upload); i++) {
            Thread.sleep(10); // the worker's last step: final record written, then the upload removed
        }
        // what a crash mid-run leaves behind: the record still says RUNNING and the upload is still there
        Path record = temp.resolve("runs").resolve(id + ".json");
        Files.writeString(record, Files.readString(record).replace("\"SUCCEEDED\"", "\"RUNNING\""));
        Files.writeString(upload, "casa 1\ncarro 3\n");

        DataImportService after = service();
        Map<String, Object> recovered = after.run(id).orElseThrow();
        assertEquals("FAILED", recovered.get("status"));
        assertTrue(String.valueOf(recovered.get("message")).contains("server stopped"), String.valueOf(recovered));
        assertEquals(Boolean.TRUE, recovered.get("undoable"));
        assertFalse(Files.exists(upload), "the cut-off upload is removed");
        assertEquals(2L, ((Number) after.undo(id, CONTEXT).get("undoneRows")).longValue());
        assertFalse(word("casa").isPresent());
    }

    @Test
    void inboxFilesArePlainNamesInsideTheInboxOnly() throws Exception {
        DataImportService service = service();
        Files.createDirectories(temp.resolve("inbox"));
        Files.writeString(temp.resolve("inbox").resolve("lista.txt"), "casa 1\n");
        assertEquals(List.of("lista.txt"), service.inboxFiles());
        String id = String.valueOf(service.startFromInbox("Frequency", "lista.txt", CONTEXT).get("id"));
        assertEquals("SUCCEEDED", await(service, id).get("status"));
        assertTrue(Files.exists(temp.resolve("inbox").resolve("lista.txt")), "an inbox file stays where the operator put it");
        for (String evil : List.of("../runs/x.json", "/etc/passwd", "..", "a/b.txt")) {
            try {
                service.startFromInbox("Frequency", evil, CONTEXT);
                throw new AssertionError("accepted " + evil);
            } catch (IllegalArgumentException expected) {
                // refused
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private DataImportRun run(String name, String content) throws IOException {
        return run(name, content, (line, reason, values) -> { });
    }

    private DataImportRun run(String name, String content, DataImportEngine.RejectedSink sink) throws IOException {
        return run(name, content.getBytes(StandardCharsets.UTF_8), sink);
    }

    private DataImportRun run(String name, String content, Charset charset, boolean gzip) throws IOException {
        byte[] bytes = content.getBytes(charset);
        if (gzip) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (GZIPOutputStream zip = new GZIPOutputStream(out)) {
                zip.write(bytes);
            }
            bytes = out.toByteArray();
        }
        return run(name, bytes, (line, reason, values) -> { });
    }

    private DataImportRun run(String name, byte[] bytes, DataImportEngine.RejectedSink sink) throws IOException {
        DataImportDefinition definition = definition(name);
        DataImportRun run = new DataImportRun(java.util.UUID.randomUUID().toString(), name, definition.concept(), "t1", "ana",
                "test", definition.provenance(), definition.runField() != null);
        try (ImportSourceReader reader = ImportSourceReader.open(new ByteArrayInputStream(bytes), definition.source())) {
            new DataImportEngine(definition, model, gateway, CONTEXT).run(reader, run, sink, () -> { });
        }
        return run;
    }

    private DataImportDefinition definition(String name) {
        return model.getDataImports().stream().filter(n -> n.path("name").asText().equals(name))
                .map(DataImportDefinition::from).findFirst().orElseThrow();
    }

    private DataImportService service() {
        return new DataImportService(new ModelHolder(model), gateway, new ObjectMapper(), temp.toString(), 1_000_000);
    }

    private Optional<ConceptRecord> word(String text) {
        return gateway.list(new ConceptListRequest("Word", "t1"), CONTEXT).stream()
                .filter(r -> text.equals(r.data().get("text"))).findFirst();
    }

    private static ByteArrayInputStream stream(String content) {
        return new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, Object> await(DataImportService service, String id) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (Instant.now().isBefore(deadline)) {
            Map<String, Object> run = service.run(id).orElseThrow();
            String status = String.valueOf(run.get("status"));
            if (!status.equals("QUEUED") && !status.equals("RUNNING")) {
                return run;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("run " + id + " did not finish");
    }

    static CompiledModel compile() {
        try {
            return new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /** The in-memory gateway, able to refuse one text value the way a write rule would. */
    static final class RecordingGateway implements ConceptGateway {
        private final ConceptGateway delegate;
        String refuseText;
        /** True once a record was created by a write the application authors. */
        boolean createdAsAuthored;

        RecordingGateway(ConceptGateway delegate) {
            this.delegate = delegate;
        }

        @Override
        public Optional<ConceptRecord> read(ConceptReadRequest request, ExecutionContext context) {
            return delegate.read(request, context);
        }

        @Override
        public List<ConceptRecord> list(ConceptListRequest request, ExecutionContext context) {
            return delegate.list(request, context);
        }

        @Override
        public ConceptPage query(ConceptQueryRequest request, ExecutionContext context) {
            return delegate.query(request, context);
        }

        @Override
        public ConceptRecord save(ConceptWriteRequest request, ExecutionContext context) {
            if (refuseText != null && refuseText.equals(request.data().get("text"))) {
                throw new IllegalStateException("Row is not writable for this user");
            }
            createdAsAuthored |= com.npdev.kernel.concepts.AuthoredWrites.active();
            return delegate.save(request, context);
        }

        @Override
        public void delete(ConceptReadRequest request, ExecutionContext context) {
            delegate.delete(request, context);
        }
    }
}
