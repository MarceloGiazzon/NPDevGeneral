package com.npdev.generator.emitters;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * The generated app's CSV export opens correctly in Excel for the comma-decimal locales (pt-BR, es-AR, de, fr, it ...) and the
 * import accepts both ',' and ';' files. The behaviour is pinned by {@code src/test/js/csv-io-locale.test.cjs}, which this class
 * runs with plain node against the EMITTED csv-io.js (so the shipped asset is what is tested, not the template source).
 */
class BusinessUiEmitterCsvLocaleTest {

    private static final Path NODE_TEST = Path.of("src/test/js/csv-io-locale.test.cjs");
    private static final Path CAP_NODE_TEST = Path.of("src/test/js/csv-io-export-cap.test.cjs");

    private static Path emit() throws Exception {
        Path modelPath = Files.createTempFile("npdev-csv-locale-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "csvlocale.demo", "dslVersion": "3.0.0", "version": "1.0",
                  "concepts": [
                    { "name": "Item", "fields": [
                      { "name": "id", "type": "uuid", "id": true, "required": true },
                      { "name": "name", "type": "string" },
                      { "name": "price", "type": "decimal" } ] }
                  ]
                }
                """);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        Path out = Files.createTempDirectory("npdev-csv-locale-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        return out;
    }

    private static Path find(Path root, String fileName) throws Exception {
        try (var walk = Files.walk(root)) {
            return walk.filter(path -> path.getFileName().toString().equals(fileName)).findFirst().orElseThrow();
        }
    }

    @Test
    void theEmittedCsvIoWritesAndReadsTheCsvOfThePersonsLocale() throws Exception {
        runAgainstEmittedCsvIo(NODE_TEST);
    }

    /** A file cut at the row limit, or by a capped search, is announced as incomplete with its own reason. */
    @Test
    void theEmittedExportSaysWhenTheFileIsIncompleteAndWhy() throws Exception {
        runAgainstEmittedCsvIo(CAP_NODE_TEST);
    }

    private static void runAgainstEmittedCsvIo(Path nodeTest) throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        assertTrue(Files.exists(nodeTest), "the node test is part of the repo: " + nodeTest.toAbsolutePath());
        Path csvIo = find(emit(), "csv-io.js");
        ProcessBuilder builder = new ProcessBuilder("node", "--test", nodeTest.toAbsolutePath().toString()).redirectErrorStream(true);
        builder.environment().put("CSV_IO_JS", csvIo.toAbsolutePath().toString());
        Process run = builder.start();
        String output = new String(run.getInputStream().readAllBytes());
        assertTrue(run.waitFor(120, TimeUnit.SECONDS), "node --test timed out:\n" + output);
        assertEquals(0, run.exitValue(), output);
    }

    /** "Download selected" builds its CSV through the same buildCsv, so its columns must carry the field type and id flag. */
    @Test
    void theBulkDownloadPassesTheFieldTypeSoItsNumbersFollowTheLocaleToo() throws Exception {
        String bulk = Files.readString(find(emit(), "bulk-actions.js"));
        assertTrue(bulk.contains("type: field.type, id: field.id"), "bulk-actions.js selectedExport must pass type and id to buildCsv");
    }

    private static boolean nodeAvailable() {
        try {
            Process p = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
