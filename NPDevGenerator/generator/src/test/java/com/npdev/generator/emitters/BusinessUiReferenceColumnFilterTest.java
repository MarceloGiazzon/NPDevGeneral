package com.npdev.generator.emitters;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F3 (frontend close-out 2026-12-09, N1 I3): a single reference column is filtered with the form's own combobox and
 * = / ≠ on the picked id, never with a "contains" box over an id fragment; the active-filter summary shows the
 * resolved label. The behaviour is proven in a real browser; this pins the shape.
 */
class BusinessUiReferenceColumnFilterTest {

    private static String resource(String path) throws IOException {
        try (InputStream in = BusinessUiReferenceColumnFilterTest.class.getResourceAsStream(path)) {
            assertNotNull(in, path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }

    private static String between(String text, String from, String to) {
        int start = text.indexOf(from);
        assertTrue(start >= 0, "missing: " + from);
        int end = text.indexOf(to, start + from.length());
        assertTrue(end > start, "missing: " + to);
        return text.substring(start, end);
    }

    @Test
    void aSingleReferenceColumnUsesTheComboboxAndIdEquality() throws IOException {
        String app = resource("/npdev-templates/business-ui-app.mustache");
        String rule = between(app, "function isFilterableReference(field) {", "function filterOperatorsFor(field) {");
        assertTrue(rule.contains("!field.reference.multiple"), "a many-to-many field has no column value to filter");

        String columns = between(app, "function columnFilterable(field) {", "function columnFilterState(");
        assertTrue(columns.contains("return Boolean(field.filterable) || isFilterableReference(field);"),
                "a reference column gets a filter without the manifest flag (which also feeds free-text search)");
        assertTrue(columns.contains(".filter(columnFilterable)"), "the where builder and summary use it");
        assertFalse(java.util.regex.Pattern.compile("if \\(field\\.filterable\\)|return field\\.filterable;").matcher(app).find(),
                "no column-filter site may test the raw flag: the filter row, the Filters toggle and drill-downs use columnFilterable");

        String operators = between(app, "function filterOperatorsFor(field) {", "function filterableVisibleFields(");
        assertTrue(operators.indexOf("if (isFilterableReference(field)) {\n      return [\"eq\", \"ne\"];")
                        < operators.indexOf("return [\"contains\", \"eq\", \"ne\"];"),
                "a reference gets = / ≠ before the generic text operators");

        String control = between(app, "function buildColumnFilterValueControl(field, entry, apply) {",
                "const input = document.createElement(\"input\");\n    input.className = \"column-filter-value\";");
        assertTrue(control.contains("createReferenceCombobox("), "the form's combobox, not a text box");
        assertTrue(control.contains("{ browse: false }"), "no Browse dialog inside a header cell");
        assertTrue(control.contains("visible.classList.add(\"column-filter-value\")"),
                "the Filters toggle focuses the first .column-filter-value");
        assertTrue(control.contains("entry.value = picked.value;"), "the filter value is the picked id");

        String label = between(app, "function filterValueLabel(field, raw) {", "function activeFilterParts(");
        assertTrue(label.contains("state.referenceLabels[referenceCacheKey(field.reference, raw)]"),
                "the summary chip reads the resolved label");
        assertTrue(app.contains("const { createInput, createReferenceCombobox, sanitizeRichText"), "app imports the combobox");

        String inputs = resource("/npdev-templates/static-assets/business-ui/views/form-inputs.js");
        assertTrue(inputs.contains("createInput, createReferenceCombobox, sanitizeRichText"), "formInputs exports it");
    }
}
