package com.npdev.dsl.v1.validation;

import com.npdev.dsl.v1.parser.JsonModelParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** REG-393: the record store applies no access rule, so a flow reaches records only through the concept steps. */
class FlowPersistenceCallRefusedTest {

    @TempDir
    Path tempDir;

    private List<String> refusals(String capabilities, String steps) throws Exception {
        return allErrors(capabilities, steps).stream().filter(e -> e.contains("skips the access rules")).toList();
    }

    private List<String> allErrors(String capabilities, String steps) throws Exception {
        Path model = tempDir.resolve("model.json");
        Files.writeString(model, """
                { "namespace": "x", "dslVersion": "3.0.0", "version": "1.0",
                  "concepts": [ { "name": "Note", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true }, { "name": "title", "type": "string" } ] } ],
                  "capabilities": [ %s ],
                  "flows": [ { "name": "F", "input": { "concept": "Note", "mode": "create" }, "steps": [ %s,
                    { "name": "end", "type": "return", "value": "$input" } ] } ] }
                """.formatted(capabilities, steps));
        return new SemanticValidator().validate(new JsonModelParser().parse(model));
    }

    private static String call(String capability, String operation) {
        return "{ \"name\": \"raw\", \"type\": \"capabilityCall\", \"capability\": \"" + capability + "\", \"operation\": \""
                + operation + "\", \"args\": [\"$input\"], \"output\": \"$saved\" }";
    }

    private static String store(String name) {
        return "{ \"name\": \"" + name + "\", \"type\": \"PersistenceCapability\", \"operations\": [\"save\", \"delete\", \"findById\", \"unique\"] }";
    }

    @Test
    void aRawSaveIsRefusedAndNamesTheConceptStep() throws Exception {
        List<String> errors = refusals(store("persistence"), call("persistence", "save"));
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("Flow F step raw") && errors.get(0).contains("createConcept"), errors.toString());
    }

    @Test
    void theStoreIsRefusedUnderAnyNameAndWithoutADeclaration() throws Exception {
        assertEquals(1, refusals(store("repo"), call("repo", "save")).size());
        assertEquals(1, refusals("", call("persistence", "save")).size());
        assertEquals(1, refusals("", call("PersistenceCapability", "save")).size());
    }

    @Test
    void everyOperationNamesItsOwnReplacement() throws Exception {
        assertTrue(refusals(store("persistence"), call("persistence", "delete")).get(0).contains("deleteConcept"));
        assertTrue(refusals(store("persistence"), call("persistence", "findById")).get(0).contains("readConcept"));
        assertTrue(refusals(store("persistence"), call("persistence", "unique")).get(0).contains("invariantCheck"));
    }

    @Test
    void aCallInsideABranchIsRefusedToo() throws Exception {
        assertEquals(1, refusals(store("persistence"), "{ \"name\": \"b\", \"type\": \"branch\", \"condition\": \"true\", \"then\": [ "
                + call("persistence", "save") + " ] }").size());
    }

    @Test
    void aCallInAnUndoStepIsRefusedToo() throws Exception {
        String notify = "{ \"name\": \"send\", \"type\": \"capabilityCall\", \"capability\": \"mail\", \"operation\": \"send\", \"args\": [\"$input\"], \"onFailure\": [ %s ] }";
        assertEquals(1, refusals(store("repo"), notify.formatted(call("repo", "delete"))).size(), "onFailure");
        assertEquals(1, refusals(store("repo"), "{ \"name\": \"b\", \"type\": \"branch\", \"condition\": \"true\", \"then\": [ "
                + notify.formatted(call("repo", "delete")) + " ] }").size(), "onFailure inside a branch");
    }

    @Test
    void aTypeThatOnlyDiffersInSpacesOrCaseIsStillTheRecordStore() throws Exception {
        for (String type : List.of("Persistence Capability", " persistenceCapability ", "Persistence\\tCapability")) {
            assertEquals(1, refusals("{ \"name\": \"repo\", \"type\": \"" + type + "\", \"adapter\": \"repository\", \"operations\": [\"query\"] }",
                    call("repo", "query")).size(), type);
        }
    }

    @Test
    void aStepMayNotOverwriteWhoTheFlowRunsFor() throws Exception {
        for (String key : List.of("tenantId", "actorId", "actorRoles", "actorSystem", "_npdevEntityName")) {
            List<String> errors = allErrors("", "{ \"name\": \"forge\", \"type\": \"set\", \"value\": \"$input.title\", \"output\": \"$" + key + "\" }");
            assertTrue(errors.stream().anyMatch(e -> e.contains("step forge") && e.contains("reserved") && e.contains(key)), key + " " + errors);
        }
        assertTrue(allErrors("", "{ \"name\": \"ok\", \"type\": \"set\", \"value\": \"$input.title\", \"output\": \"$title\" }").stream()
                .noneMatch(e -> e.contains("reserved")));
    }

    @Test
    void conceptStepsAndOtherCapabilitiesAreNotTouched() throws Exception {
        assertEquals(List.of(), refusals(store("persistence"),
                "{ \"name\": \"save\", \"type\": \"createConcept\", \"scope\": \"Note\", \"input\": \"$input\", \"output\": \"$saved\" }"));
        assertEquals(List.of(), refusals("{ \"name\": \"mail\", \"type\": \"EmailCapability\", \"operations\": [\"send\"] }",
                call("mail", "send")));
    }
}
