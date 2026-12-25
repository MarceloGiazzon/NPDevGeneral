package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.InvariantEngine;
import com.npdev.kernel.ports.RuntimeInvariantEngineFactory;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A create whose lifecycle status is blank names no state: it starts in the initial one, not in "". */
class GeneratedCrudRuntimeSupportBlankStatusTest {

    private static final String MODEL = """
            {
              "namespace": "blank.status.demo", "dslVersion": "3.0.0", "version": "1.0",
              "concepts": [
                { "name": "Thing", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "status", "type": "enum", "enumValues": ["Draft", "Done"] } ],
                  "lifecycle": { "statusField": "status",
                    "states": [ { "value": "Draft", "initial": true }, { "value": "Done", "terminal": true } ],
                    "transitions": [ { "from": "Draft", "to": "Done" } ] } }
              ]
            }
            """;

    @Test
    void aBlankStatusStartsInTheInitialState() throws Exception {
        GeneratedCrudRuntimeSupport support = support();

        assertEquals("Draft", support.buildCreateInvariantPayload("Thing", Map.of("status", "")).get("status"));
        assertEquals("Done", support.buildCreateInvariantPayload("Thing", Map.of("status", "Done")).get("status"),
                "a named state is handed on unchanged: who may name it is the gateway's question");
    }

    private static GeneratedCrudRuntimeSupport support() throws Exception {
        java.nio.file.Path modelPath = java.nio.file.Files.createTempFile("npdev-blank-status-", ".json");
        try {
            java.nio.file.Files.writeString(modelPath, MODEL);
            CompiledModel model = new com.npdev.dsl.v1.compiler.ModelCompiler()
                    .compile(new com.npdev.dsl.v1.parser.JsonModelParser().parse(modelPath));
            InvariantEngine engine = CelInvariantEngine.fromCompiledModel(model);
            return new GeneratedCrudRuntimeSupport(
                    () -> model,
                    new KernelRunner((EventBus) event -> { }, engine),
                    null, null, null, null,
                    new SystemRuntimeClock(),
                    new RuntimeInvariantEngineFactory() {
                        @Override
                        public InvariantEngine create(UniqueValueLookup uniqueValueLookup, ConflictLookup conflictLookup) {
                            return engine;
                        }
                    });
        } finally {
            java.nio.file.Files.deleteIfExists(modelPath);
        }
    }
}
