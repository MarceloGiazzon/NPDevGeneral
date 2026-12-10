package com.npdev.generator.emitters;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F2 (frontend close-out 2026-12-09): the reference widgets (select, multiselect, image-select and the multiselect read
 * view) asked for {@code size=200} while the CRUD controller caps a page at 100, so every list past 100 rows was cut in
 * silence. They now all go through {@code fetchReferenceOptionRows}, which walks pages of the controller's own size up
 * to a cap and reports {@code truncated}; each widget shows the catalogue sentence when it is.
 */
class BusinessUiReferenceOptionPagingTest {

    private static String resource(String path) throws IOException {
        try (InputStream in = BusinessUiReferenceOptionPagingTest.class.getResourceAsStream(path)) {
            assertNotNull(in, path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }

    @Test
    void noReferenceWidgetAsksForMoreThanTheControllerServes() throws IOException {
        String app = resource("/npdev-templates/business-ui-app.mustache");
        String inputs = resource("/npdev-templates/static-assets/business-ui/views/form-inputs.js");
        String controller = resource("/npdev-templates/business-concept-crud-controller.mustache");

        assertTrue(controller.contains("private static final int MAX_PAGE_SIZE = 100;"), "controller page cap moved");
        assertTrue(app.contains("const REFERENCE_OPTION_PAGE = 100;"), "the helper must page at the controller's cap");
        assertFalse(app.contains("params.set(\"size\", \"200\")"), "app asks for a page the controller never serves");
        assertFalse(inputs.contains("params.set(\"size\", \"200\")"), "form-inputs asks for a page the controller never serves");
    }

    @Test
    void helperWalksPagesAndReportsTruncation() throws IOException {
        String app = resource("/npdev-templates/business-ui-app.mustache");
        int start = app.indexOf("async function fetchReferenceOptionRows(");
        assertTrue(start > 0, "fetchReferenceOptionRows missing");
        String body = app.substring(start, app.indexOf("\n  }\n", start));
        assertTrue(body.contains("params.set(\"page\", String(page))"), "must request successive pages");
        assertTrue(body.contains("payload.totalElements"), "must stop on the server's total");
        assertTrue(body.contains("truncated: total > rows.length"), "must report a cut list");
    }

    @Test
    void everyReferenceWidgetUsesTheHelperAndSaysWhenCut() throws IOException {
        String inputs = resource("/npdev-templates/static-assets/business-ui/views/form-inputs.js");
        String app = resource("/npdev-templates/business-ui-app.mustache");
        assertEquals(3, count(inputs, "await fetchReferenceOptionRows(reference, true)"),
                "select, multiselect and image-select must all page through the helper");
        assertTrue(app.contains("await fetchReferenceOptionRows(reference, false)"), "multiselect read view");
        assertTrue(inputs.contains("if (result.truncated) {"), "select must add the disabled 'first N of T' option");
        assertEquals(2, count(inputs, "showReferenceOptionsTruncated(wrapper, "),
                "multiselect and image-select must show the note under the list");

        String en = resource("/npdev-i18n/app.en.json");
        String pt = resource("/npdev-i18n/app.pt.json");
        assertTrue(en.contains("\"app.reference.optionsTruncated\""), "en catalogue");
        assertTrue(pt.contains("\"app.reference.optionsTruncated\": \"Mostrando os primeiros"), "pt catalogue");
    }

    @Test
    void theHelperReallyWalksThePagesInNode() throws Exception {
        // Behaviour, not shape: the helper's own text from the template, run against a fake controller that caps a
        // page at 100 like the real one. 250 rows come back whole over 3 requests; 1,500 stop at the 1,000 cap, flagged.
        String app = resource("/npdev-templates/business-ui-app.mustache");
        int start = app.indexOf("  const REFERENCE_OPTION_PAGE = 100;");
        int end = app.indexOf("  // The sentence a reference widget shows when fetchReferenceOptionRows stopped at its cap.");
        assertTrue(start > 0 && end > start, "helper block not found");
        String helper = app.substring(start, end);
        Path script = Files.createTempFile("ref-paging-", ".js");
        Files.writeString(script, """
                const assert = require("node:assert/strict");
                let rowsOnServer = 0; const calls = [];
                async function fetchJson(url) {
                  calls.push(url);
                  const q = new URL(url, "http://x").searchParams;
                  const page = Number(q.get("page")), size = Math.min(100, Number(q.get("size")));
                  const content = [];
                  for (let i = page * size; i < Math.min(rowsOnServer, page * size + size); i++) content.push({ id: "r" + i });
                  return { content, totalElements: rowsOnServer };
                }
                function headers() { return {}; }
                """ + helper + """
                (async () => {
                  const ref = { endpointBase: "/api/concepts/things", targetIdField: "id", displayField: "name" };
                  rowsOnServer = 250;
                  let r = await fetchReferenceOptionRows(ref, true);
                  assert.deepStrictEqual([r.rows.length, r.total, r.truncated, calls.length], [250, 250, false, 3]);
                  assert.ok(calls[0].includes("sort=name") && calls[0].includes("size=100"));
                  rowsOnServer = 1500; calls.length = 0;
                  r = await fetchReferenceOptionRows(ref, false);
                  assert.deepStrictEqual([r.rows.length, r.total, r.truncated, calls.length], [1000, 1500, true, 10]);
                  assert.ok(!calls[0].includes("sort="), "unsorted when asked");
                  rowsOnServer = 0; calls.length = 0;
                  r = await fetchReferenceOptionRows(ref, true);
                  assert.deepStrictEqual([r.rows.length, r.truncated, calls.length], [0, false, 1]);
                  console.log("ok");
                })().catch((e) => { console.error(e); process.exit(1); });
                """, StandardCharsets.UTF_8);
        Process p = new ProcessBuilder("node", script.toString()).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), output);
        assertTrue(output.contains("ok"), output);
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) {
            n++;
        }
        return n;
    }
}
