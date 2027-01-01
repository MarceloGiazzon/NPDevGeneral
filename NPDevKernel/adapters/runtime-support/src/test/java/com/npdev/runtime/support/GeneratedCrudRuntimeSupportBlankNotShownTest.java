package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.InvariantEngine;
import com.npdev.kernel.ports.RuntimeInvariantEngineFactory;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The answer of an update is saved over the stored row, hidden fields included, and then loses what this caller may
 * not read. A request that names a hidden rollup or derived field does not get its real value back: the save keeps the
 * stored rollup and computes the derived value again, so what was sent is not what the answer would carry.
 */
class GeneratedCrudRuntimeSupportBlankNotShownTest {

    @Test
    void aHiddenFieldIsBlankedInTheAnswerWhateverTheRequestSent() throws Exception {
        GeneratedCrudRuntimeSupport support = support();
        ConceptRecord stored = new ConceptRecord("Department", "d1", "t1",
                Map.of("name", "Sales", "salaryTotal", new BigDecimal("91000"), "margin", new BigDecimal("0.31")));
        // What this caller reads after the save: the hidden total and margin are left out.
        ConceptRecord shown = new ConceptRecord("Department", "d1", "t1", Map.of("name", "Sales"));
        Department answer = new Department();
        answer.setName("Sales");
        answer.setSalaryTotal(new BigDecimal("91000"));
        answer.setMargin(new BigDecimal("0.31"));
        answer.setNote("first note");

        support.blankFieldsNotShown("Department", shown, stored, answer);

        assertNull(answer.getSalaryTotal(), "a hidden rollup never comes back, though the request named it");
        assertNull(answer.getMargin(), "a hidden derived value never comes back");
        assertEquals("Sales", answer.getName(), "a field the caller reads stays");
        assertEquals("first note", answer.getNote(), "a field the stored row did not hold is left as saved");
    }

    public static class Department {
        private String name;
        private BigDecimal salaryTotal;
        private BigDecimal margin;
        private String note;

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public BigDecimal getSalaryTotal() {
            return salaryTotal;
        }

        public void setSalaryTotal(BigDecimal salaryTotal) {
            this.salaryTotal = salaryTotal;
        }

        public BigDecimal getMargin() {
            return margin;
        }

        public void setMargin(BigDecimal margin) {
            this.margin = margin;
        }

        public String getNote() {
            return note;
        }

        public void setNote(String note) {
            this.note = note;
        }
    }

    private static final String MODEL = """
            {
              "namespace": "blank.notshown.demo", "dslVersion": "3.0.0", "version": "1.0",
              "concepts": [
                { "name": "Department", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "name", "type": "string", "required": true },
                    { "name": "salaryTotal", "type": "decimal" },
                    { "name": "margin", "type": "decimal" },
                    { "name": "note", "type": "string" } ] }
              ]
            }
            """;

    private static GeneratedCrudRuntimeSupport support() throws Exception {
        java.nio.file.Path modelPath = java.nio.file.Files.createTempFile("npdev-blank-not-shown-", ".json");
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
