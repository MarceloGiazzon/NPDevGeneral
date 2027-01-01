package com.npdev.dsl.v1.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.npdev.dsl.v1.pack.NetworkPolicy;
import com.npdev.dsl.v1.pack.PackLockFile;
import com.npdev.dsl.v1.parser.ModelSourceResolver;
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
 * REG-408: a schema error in a pack, a fragment or a module was reported with a path such as
 * {@code $.concepts[0].fields[0]} and no file name, so it read like an error of model.json. Every case here first shows
 * that the same files pass, then adds one unknown field property and reads the validator's report. The schema library writes
 * its sentence in the machine's language, so only the path, the property name and the file note are compared.
 */
class SchemaErrorNamesItsFileTest {

    @TempDir
    Path temp;

    @Test
    void anErrorOfModelJsonItselfReadsAsBefore() throws Exception {
        write("packs/sales/pack.json", pack("sales", concept("Order", ""), ""));
        passes(model("\"concepts\": [" + concept("Own", "") + "], \"packs\": [{\"$ref\": \"packs/sales/pack.json\"}]"));

        Path model = model("\"concepts\": [" + concept("Own", ", \"colour\": 1") + "], "
                + "\"packs\": [{\"$ref\": \"packs/sales/pack.json\"}]");

        assertEquals("$.concepts[0].fields[0]", unknownProperty(model).get("path").asText());
        for (String message : messages(model)) {
            assertFalse(message.contains("(in "), message);
        }
    }

    @Test
    void anImportedPackIsNamedAndThePathStaysItsOwn() throws Exception {
        write("packs/sales/pack.json", pack("sales", concept("Order", ""), ""));
        Path model = model("\"packs\": [{\"$ref\": \"packs/sales/pack.json\"}]");
        passes(model);
        write("packs/sales/pack.json", pack("sales", concept("Order", ", \"colour\": 1"), ""));

        assertNames(model, "$.concepts[0].fields[0]", "in file packs/sales/pack.json");
        for (String message : messages(model)) {
            assertTrue(message.endsWith(" (in file packs/sales/pack.json)"), message);
        }
    }

    @Test
    void aPackNeededByAPackIsNamed() throws Exception {
        write("packs/sales/pack.json", pack("sales", concept("Order", ""),
                ", \"packs\": [{\"pack\": \"base\", \"version\": \"^1.0\"}]"));
        write("packs/base/pack.json", pack("base", concept("Party", ""), ""));
        Path model = model("\"packs\": [{\"$ref\": \"packs/sales/pack.json\"}]");
        PackLockFile.of(new ModelSourceResolver().resolvePackGraphForCli(model, NetworkPolicy.DENIED).lockEntries())
                .write(temp);
        passes(model);
        write("packs/base/pack.json", pack("base", concept("Party", ", \"colour\": 1"), ""));

        assertNames(model, "$.concepts[0].fields[0]", "in file packs/base/pack.json");
    }

    @Test
    void aFragmentOfTheModelIsNamedWithTheElement() throws Exception {
        write("concepts/order.json", concept("Order", ""));
        Path model = model("\"concepts\": [" + concept("Own", "") + ", {\"$ref\": \"concepts/order.json\"}]");
        passes(model);
        write("concepts/order.json", concept("Order", ", \"colour\": 1"));

        assertNames(model, "$.concepts[1].fields[0]", "in file concepts/order.json, element Order");
    }

    @Test
    void aFragmentReachedThroughAFragmentIsNamedNotTheOneThatPointsToIt() throws Exception {
        write("concepts/all.json", "{\"concepts\": [" + concept("Own", "") + ", {\"$ref\": \"one/order.json\"}]}");
        write("concepts/one/order.json", concept("Order", ""));
        Path model = model("\"concepts\": [{\"$ref\": \"concepts/all.json\"}]");
        passes(model);
        write("concepts/one/order.json", concept("Order", ", \"colour\": 1"));

        assertNames(model, "$.concepts[1].fields[0]", "in file concepts/one/order.json, element Order");
    }

    @Test
    void aFragmentThatIsABareListIsNamed() throws Exception {
        write("concepts/list.json", "{\"concepts\": [" + concept("Order", "") + "]}");
        Path model = model("\"concepts\": [{\"$ref\": \"concepts/list.json\"}]");
        passes(model);
        write("concepts/list.json", "[" + concept("Order", "") + "]");

        assertTrue(messages(model).stream().anyMatch(message -> message.startsWith("$.concepts[0]: array ")
                && message.endsWith(" (in file concepts/list.json)")), messages(model).toString());
    }

    @Test
    void aFragmentOfAPackIsNamedBothWaysItCanBeReferenced() throws Exception {
        write("packs/sales/pack.json", pack("sales", "{\"$ref\": \"parts/order.json\"}",
                ", \"fragments\": [{\"$ref\": \"parts/more.json\"}]"));
        write("packs/sales/parts/order.json", concept("Order", ""));
        write("packs/sales/parts/more.json", "{\"concepts\": [" + concept("Line", "") + "]}");
        Path model = model("\"concepts\": [" + concept("Own", "") + "], "
                + "\"packs\": [{\"$ref\": \"packs/sales/pack.json\"}]");
        passes(model);

        write("packs/sales/parts/order.json", concept("Order", ", \"colour\": 1"));
        assertNames(model, "$.concepts[1].fields[0]", "in file packs/sales/parts/order.json, element Order");

        write("packs/sales/parts/order.json", concept("Order", ""));
        write("packs/sales/parts/more.json", "{\"concepts\": [" + concept("Line", ", \"colour\": 1") + "]}");
        assertNames(model, "$.concepts[2].fields[0]", "in file packs/sales/parts/more.json, element Line");
    }

    @Test
    void aModuleAndAFragmentOfAModuleAreNamed() throws Exception {
        write("modules/inventory.json", pack("inventory", concept("Widget", "") + ", {\"$ref\": \"bin.json\"}", ""));
        write("modules/bin.json", concept("Bin", ""));
        Path model = model("\"modules\": [{\"name\": \"inventory\", \"$ref\": \"modules/inventory.json\"}], "
                + "\"concepts\": []");
        passes(model);

        write("modules/bin.json", concept("Bin", ", \"colour\": 1"));
        assertNames(model, "$.concepts[1].fields[0]", "in file modules/bin.json, element Bin");

        write("modules/bin.json", concept("Bin", ""));
        write("modules/inventory.json", pack("inventory", concept("Widget", ", \"colour\": 1"), ""));
        assertNames(model, "$.concepts[0].fields[0]", "in file modules/inventory.json");
    }

    @Test
    void theMarkThatCarriesTheFileNeverReachesTheResolvedModel() throws Exception {
        write("packs/sales/pack.json", pack("sales", concept("Order", ""), ""));
        write("concepts/own.json", concept("Own", ""));
        Path model = model("\"concepts\": [{\"$ref\": \"concepts/own.json\"}], "
                + "\"packs\": [{\"$ref\": \"packs/sales/pack.json\"}]");

        String resolved = new ModelSourceResolver().resolve(model).resolvedModelJson();

        assertNotEquals(-1, resolved.indexOf("sales::Order"), resolved);
        assertEquals(-1, resolved.indexOf("source"), resolved);
    }

    private static String concept(String name, String extraFieldMember) {
        return "{\"name\": \"" + name + "\", \"fields\": [{\"name\": \"id\", \"type\": \"uuid\", \"id\": true, "
                + "\"required\": true" + extraFieldMember + "}]}";
    }

    private static String pack(String id, String concepts, String more) {
        return "{\"dslVersion\": \"3.0.0\", \"pack\": \"" + id + "\", \"version\": \"1.0.0\", \"concepts\": ["
                + concepts + "]" + more + "}";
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

    private static void passes(Path model) {
        JsonNode report = ModelValidatorMain.validate(model);
        assertNotEquals("failed", report.get("status").asText(), report.toString());
    }

    private static List<String> messages(Path model) {
        List<String> messages = new ArrayList<>();
        JsonNode report = ModelValidatorMain.validate(model);
        assertEquals("failed", report.get("status").asText(), report.toString());
        for (JsonNode diagnostic : report.get("diagnostics")) {
            if ("structural".equals(diagnostic.get("layer").asText())) {
                messages.add(diagnostic.get("message").asText());
            }
        }
        return messages;
    }

    /** The diagnostic about 'colour' keeps its path and its sentence, and the file is named once, at the end. */
    private static void assertNames(Path model, String path, String note) {
        JsonNode error = unknownProperty(model);
        String message = error.get("message").asText();
        assertEquals(path, error.get("path").asText(), message);
        assertTrue(message.startsWith(path + ": "), message);
        assertTrue(message.endsWith(" (" + note + ")"), message);
        assertEquals(message.indexOf("(in "), message.lastIndexOf("(in "), message);
    }

    private static JsonNode unknownProperty(Path model) {
        JsonNode report = ModelValidatorMain.validate(model);
        for (JsonNode diagnostic : report.get("diagnostics")) {
            if (diagnostic.get("message").asText().contains("'colour'")) {
                return diagnostic;
            }
        }
        throw new AssertionError("no diagnostic about 'colour' in " + report);
    }
}
