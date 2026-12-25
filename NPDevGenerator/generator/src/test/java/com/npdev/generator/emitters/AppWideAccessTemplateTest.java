package com.npdev.generator.emitters;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Generated routes that reach past one tenant, or past one person's grants, must ask before answering. */
class AppWideAccessTemplateTest {

    private static String template(String name) throws IOException {
        try (InputStream in = AppWideAccessTemplateTest.class.getResourceAsStream("/npdev-templates/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }

    /** The body of the handler that follows {@code mapping}, up to the next mapping. */
    private static String handler(String source, String mapping) {
        int at = source.indexOf(mapping);
        assertTrue(at >= 0, "missing route " + mapping);
        Matcher next = Pattern.compile("@[\\w.]*(Get|Post|Put|Delete|Patch)Mapping\\(")
                .matcher(source);
        int end = next.find(at + mapping.length()) ? next.start() : source.length();
        return source.substring(at, end);
    }

    @Test
    void everyPackWriteAndTheIntentListAskForTheAppOwner() throws IOException {
        String java = template("business-ui-pack-catalog-controller.mustache");
        String[] routes = {
                "GetMapping(\"/api/admin/packs/install-intents\")",
                "PostMapping(\"/api/admin/packs/{alias}/install-intent\")",
                "PostMapping(\"/api/admin/packs/export\")",
                "PostMapping(\"/api/admin/packs/{alias}/concepts/{concept}/fields\")",
                "PutMapping(\"/api/admin/packs/{alias}/concepts/{concept}/fields/{fieldName}\")",
                "DeleteMapping(\"/api/admin/packs/{alias}/concepts/{concept}/fields/{fieldName}\")"};
        for (String route : routes) {
            assertTrue(handler(java, route).contains("requireAppOwner("), route);
        }
        assertEquals(1, java.split("AppOwnerRule\\.allows\\(", -1).length - 1);
    }

    @Test
    void flowDefinitionsAskForThePermission() throws IOException {
        String controller = template("npdev-runtime-flow-controller.mustache");
        assertTrue(handler(controller, "GetMapping({\"/v1/flows\", \"/flows/definitions\"})")
                .contains("canReadFlowDefinitions("));
        assertTrue(template("npdev-ui-app.mustache").contains("\"/api/v1/flows/names\""),
                "the operator console falls back to the flow names when definitions are refused");
    }
}
