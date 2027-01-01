package com.npdev.generator.emitters;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.generator.api.GeneratorFacade;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The generated update read the row as the caller may see it (sensitive fields and a field {@code access.read}
 * denies are left out) and then saved THAT row, so a REST update erased what the caller could not see. The final
 * save must go over the stored row, re-read after the gateway write and the update flow, and the fields the caller
 * is not shown must leave the answer only after the save (and after the file clean-up, which compares what was
 * stored with what is stored now).
 */
class ServiceBaseUpdateKeepsUnseenFieldsTest {

    private static final String MODEL_JSON = """
            {
              "namespace": "keepunseen",
              "dslVersion": "3.0.0",
              "version": "v1",
              "concepts": [
                {
                  "name": "Person",
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "name", "type": "string", "required": true },
                    { "name": "salary", "type": "decimal", "access": { "read": "$user.roles.contains('ADMIN')" } },
                    { "name": "contract", "type": "file", "access": { "read": "$user.roles.contains('ADMIN')" } }
                  ]
                }
              ],
              "capabilities": [
                { "name": "persistence", "type": "PersistenceCapability",
                  "operations": ["save", "unique", "findById"] }
              ],
              "flows": [
                {
                  "name": "UpdatePerson",
                  "input": { "concept": "Person", "mode": "update" },
                  "steps": [
                    { "name": "save-person", "type": "capabilityCall", "capability": "persistence",
                      "operation": "save", "args": ["$input"], "output": "$saved" },
                    { "name": "return-person", "type": "return", "value": "$saved" }
                  ]
                }
              ]
            }
            """;

    private static String update;

    @BeforeAll
    static void generate() throws Exception {
        Path modelPath = Files.createTempFile("npdev-keepunseen-model-", ".json");
        Files.writeString(modelPath, MODEL_JSON, StandardCharsets.UTF_8);
        CompiledModel compiled = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        Path out = Files.createTempDirectory("npdev-keepunseen-out-");
        Path migrations = Files.createTempDirectory("npdev-keepunseen-mig-");
        new GeneratorFacade(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(out, new RegenerationPolicy()),
                new SettingResolver(SettingStore.builder().build()))
                .generate(compiled, out, migrations, modelPath);
        String service = Files.readString(out.resolve("src/main/java/com/npdev/generated/services/PersonServiceBase.java"));
        int start = service.indexOf("private Optional<Person> updateFromSource(");
        int end = service.indexOf("public boolean delete(UUID id)", start);
        assertTrue(start >= 0 && end > start, "updateFromSource not found:\n" + service);
        update = service.substring(start, end);
    }

    private static int at(String marker) {
        int index = update.indexOf(marker);
        assertTrue(index >= 0, "missing in updateFromSource: " + marker + "\n" + update);
        return index;
    }

    @Test
    void theFinalSaveGoesOverTheStoredRowReadAfterTheUpdateFlow() {
        int flow = at("enforceWithUpdateFlow(crudCtx, id, updatePayload);");
        int stored = at("conceptStore.findById(currentTenantId(), CONCEPT_NAME, String.valueOf(id))");
        int apply = at("runtimeSupport.applyUpdateFields(\"Person\", source, target);");
        int save = at("saveWithIntegrityMapping(target, expectedRowVersion, source)");
        assertTrue(flow < stored && stored < apply && apply < save, update);
    }

    @Test
    void theFileCleanUpComparesStoredWithStoredAndTheAnswerIsBlankedAfterIt() {
        // The gateway write already stores the new value, so the replaced file is only findable in a read before it.
        int beforeWrites = at("Person beforeWrites = entityFromRecord(");
        int gatewayWrite = at("enforceWithConceptGateway(");
        int previous = at("previousContract = beforeWrites.getContract();");
        int save = at("saveWithIntegrityMapping(target, expectedRowVersion, source)");
        int cleanUp = at("cascadeReplacedFileField(");
        int blank = at("readRecordFromConceptStore(id).orElse(loaded.get()), stored, updated);");
        int audit = at("runtimeSupport.auditCrudMutation(");
        assertTrue(beforeWrites < gatewayWrite && previous < cleanUp, update);
        assertTrue(save < cleanUp && cleanUp < blank && blank < audit, update);
    }
}
