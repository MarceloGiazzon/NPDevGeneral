package com.npdev.generator.emitters;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PACK-14: the generated {@code GeneratedPackCatalogController.exportConceptToPack} must delegate to
 * the shared {@code PackExportReferenceClassifier} instead of copying a concept verbatim -- a pack
 * exported with a dangling reference fails loudly at composition with no context. Asserted against the
 * emitted controller, not the template, since that is what ships into every generated app.
 */
public class BusinessUiEmitterPackCatalogExportTest {

    private static String emitControllerJava() throws Exception {
        Path modelPath = Files.createTempFile("npdev-pack-export-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "packexport.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    {
                      "name": "Customer",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true }
                      ]
                    }
                  ]
                }
                """);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        Path out = Files.createTempDirectory("npdev-pack-export-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        Path controller = out.resolve("src/main/java/com/npdev/generated/controllers/GeneratedPackCatalogController.java");
        return Files.readString(controller);
    }

    @Test
    void exportConceptToPackDelegatesToTheSharedReferenceClassifier() throws Exception {
        String java = emitControllerJava();

        assertTrue(java.contains("import com.npdev.dsl.v1.pack.PackExportReferenceClassifier;"),
                "the controller must import the shared classifier");
        assertTrue(java.contains("PackExportReferenceClassifier.classify("),
                "the controller must delegate to the shared classifier, not copy the concept verbatim");
        assertTrue(java.contains("allowUnresolvedRefs"),
                "the controller must support the opt-in for recording unresolved references");
        assertTrue(java.contains("unresolvedReferences"),
                "unresolved references must be recorded, never dropped silently");
    }

    /**
     * REG-376: the install-intents endpoint answered 500 on every page load of an in-memory app. The emitted
     * controller chose the durable table by {@code DataSource != null}, but the step0/trial sandbox has a DataSource
     * over an empty H2 and no intent table. Both the read and the record route must decide by the host's storage mode
     * through the one runtime-support predicate (behaviour proven in PackInstallIntentStorageTest), never by
     * DataSource presence.
     */
    @Test
    void installIntentStorageIsDecidedByTheStorageModeNotByDataSourcePresence() throws Exception {
        String java = emitControllerJava();

        assertTrue(java.contains("@org.springframework.beans.factory.annotation.Value(\"${npdev.storage.mode:in-memory}\")"),
                "the controller must read the same npdev.storage.mode (default in-memory) the CRUD support is given");
        int decisions = java.split("PackInstallIntentStorage\\.usesDatabase\\(", -1).length - 1;
        assertTrue(decisions >= 2, "the read AND the record route must ask the shared predicate, found " + decisions);
        assertFalse(java.contains("if (dataSource != null)"),
                "DataSource presence must not decide where intents live (an in-memory app has a DataSource over an empty H2)");
    }
}
