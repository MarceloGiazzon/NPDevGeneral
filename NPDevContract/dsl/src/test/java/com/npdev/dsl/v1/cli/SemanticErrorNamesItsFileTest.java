package com.npdev.dsl.v1.cli;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-408 for the errors found after the schema step (an unknown reference, say): the error about an element of a pack, a
 * module or a fragment ends with that file, and no file is named whenever another one could be meant.
 */
class SemanticErrorNamesItsFileTest {

    @TempDir
    Path temp;

    @Test
    void anUnknownReferenceInAFragmentNamesTheFileAndTheElement() throws Exception {
        write("concepts/order.json", concept("Order", reference("other", "Nowhere")));
        Path model = model("\"concepts\": [" + concept("Own", "") + ", {\"$ref\": \"concepts/order.json\"}]");

        assertAllEndWith(errors(model, "Nowhere"), " (in file concepts/order.json, element Order)");
    }

    @Test
    void anUnknownReferenceInAPackAndInAModuleNamesTheFile() throws Exception {
        write("packs/sales/pack.json", pack("sales", concept("Order", reference("other", "Nowhere"))));
        Path model = model("\"packs\": [{\"$ref\": \"packs/sales/pack.json\"}]");
        assertAllEndWith(errors(model, "Nowhere"), " (in file packs/sales/pack.json, element Order)");

        write("modules/inventory.json", pack("inventory", concept("Widget", reference("other", "Nowhere"))));
        Path modular = model("\"modules\": [{\"name\": \"inventory\", \"$ref\": \"modules/inventory.json\"}], "
                + "\"concepts\": []");
        assertAllEndWith(errors(modular, "Nowhere"), " (in file modules/inventory.json, element Widget)");
    }

    @Test
    void anotherKindOfElementIsNamedToo() throws Exception {
        write("queries/lost.json", "{\"name\": \"Lost\", \"concept\": \"Nowhere\"}");
        Path model = model("\"concepts\": [" + concept("Own", "") + "], \"queries\": [{\"$ref\": \"queries/lost.json\"}]");

        assertAllEndWith(errors(model, "Nowhere"), " (in file queries/lost.json, element Lost)");
    }

    @Test
    void anErrorOfModelJsonItselfReadsAsBefore() throws Exception {
        write("concepts/other.json", concept("Other", ""));
        Path model = model("\"concepts\": [" + concept("Own", reference("other", "Nowhere"))
                + ", {\"$ref\": \"concepts/other.json\"}]");

        assertNoFile(errors(model, "Nowhere"));
    }

    @Test
    void aNameThatTwoFilesWroteNamesNeither() throws Exception {
        write("concepts/order.json", concept("Order", reference("other", "Nowhere")));
        Path model = model("\"concepts\": [" + concept("Order", "") + ", {\"$ref\": \"concepts/order.json\"}]");

        assertNoFile(errors(model, ""));
    }

    @Test
    void whatASpecializationInheritsIsNotBlamedOnItsFile() throws Exception {
        write("concepts/child.json", "{\"name\": \"Child\", \"specializes\": \"Base\", \"fields\": ["
                + "{\"name\": \"extra\", \"type\": \"string\"}]}");
        Path model = model("\"concepts\": [" + concept("Base", reference("other", "Nowhere"))
                + ", {\"$ref\": \"concepts/child.json\"}]");
        assertNoFile(errors(model, "Nowhere"));

        write("concepts/child.json", "{\"name\": \"Child\", \"specializes\": \"Base\", \"fields\": ["
                + "{\"name\": \"own\", \"type\": \"reference\", \"reference\": {\"target\": \"Elsewhere\"}}]}");
        List<String> own = errors(model, "Elsewhere");
        assertAllEndWith(own, " (in file concepts/child.json, element Child)");
        assertNoFile(errors(model, "Nowhere"));
    }

    private static String reference(String field, String target) {
        return ", {\"name\": \"" + field + "\", \"type\": \"reference\", \"reference\": {\"target\": \"" + target + "\"}}";
    }

    private static String concept(String name, String moreFields) {
        return "{\"name\": \"" + name + "\", \"fields\": [{\"name\": \"id\", \"type\": \"uuid\", \"id\": true, "
                + "\"required\": true}" + moreFields + "]}";
    }

    private static String pack(String id, String concepts) {
        return "{\"dslVersion\": \"3.0.0\", \"pack\": \"" + id + "\", \"version\": \"1.0.0\", \"concepts\": ["
                + concepts + "]}";
    }

    private Path model(String members) throws IOException {
        return write("model.json", "{\"namespace\": \"reg408\", \"dslVersion\": \"3.0.0\", \"version\": \"1.0\", "
                + members + "}");
    }

    private Path write(String relative, String content) throws IOException {
        Path path = temp.resolve(relative);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, content);
    }

    /** The messages of the errors that mention {@code about}; at least one, so a case cannot pass by saying nothing. */
    private static List<String> errors(Path model, String about) {
        JsonNode report = ModelValidatorMain.validate(model);
        assertEquals("failed", report.get("status").asText(), report.toString());
        List<String> messages = new ArrayList<>();
        for (JsonNode diagnostic : report.get("diagnostics")) {
            String message = diagnostic.get("message").asText();
            if ("error".equals(diagnostic.get("severity").asText()) && message.contains(about)) {
                messages.add(message);
            }
        }
        assertNotEquals(0, messages.size(), report.toString());
        return messages;
    }

    private static void assertAllEndWith(List<String> messages, String end) {
        for (String message : messages) {
            assertTrue(message.endsWith(end), message);
            assertEquals(message.indexOf("(in "), message.lastIndexOf("(in "), message);
        }
    }

    private static void assertNoFile(List<String> messages) {
        for (String message : messages) {
            assertFalse(message.contains("(in "), message);
        }
    }
}
