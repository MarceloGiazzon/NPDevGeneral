package com.npdev.generator.emitters;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.NpdevSettings;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingScope;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.dsl.v1.settings.SettingTarget;
import com.npdev.generator.api.GeneratorFacade;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-365: bringing a soft-deleted row back must be judged by the same gateway rule as the delete it undoes
 * ({@code access.delete}, else {@code access.write}). The generated service used to call the store directly, so only the
 * coarse DELETE permission stood between a caller and a row an admin had deleted. A kernel-controlled soft-delete concept
 * must restore through {@code conceptGateway}; a concept the kernel does not control keeps the direct call (it has no
 * authorization calls at all); a concept without soft delete has no restore endpoint.
 */
class ServiceBaseRestoreGateTest {

    private static final String MODEL_JSON = """
            {
              "namespace": "restoregate",
              "dslVersion": "3.0.0",
              "version": "v1",
              "concepts": [
                {
                  "name": "Slot",
                  "softDelete": true,
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "ownerId", "type": "string", "required": true },
                    { "name": "status", "type": "string" }
                  ],
                  "access": { "write": "ownerId == $user.id", "delete": "ownerId == $user.id && status != 'POSTED'" }
                },
                {
                  "name": "Archive",
                  "softDelete": true,
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "title", "type": "string", "required": true }
                  ]
                },
                {
                  "name": "Note",
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "body", "type": "string", "required": true }
                  ]
                }
              ]
            }
            """;

    @Test
    void aKernelControlledSoftDeleteConceptRestoresThroughTheGateway() throws Exception {
        Map<String, String> services = generate(Map.of());

        String slot = services.get("Slot");
        assertTrue(slot.contains("restoreWithConceptGateway(\"Slot\", id)"),
                "the restore must be judged by the concept gateway: " + slot);
        assertTrue(slot.contains("conceptGateway.restore("), "the gateway restore must be called");
        assertFalse(slot.contains("conceptStore.restore("),
                "a kernel-controlled concept must not restore straight through the store any more");
        assertTrue(services.get("Archive").contains("restoreWithConceptGateway(\"Archive\", id)"),
                "a soft-delete concept with no rule is gated too: the gateway falls back to the write rule or allows");
    }

    @Test
    void aConceptTheKernelDoesNotControlKeepsTheDirectRestore() throws Exception {
        Map<String, String> services = generate(Map.of("Archive", false));

        String archive = services.get("Archive");
        assertTrue(archive.contains("conceptStore.restore("), "no authorization calls at all, so the direct call stays");
        assertFalse(archive.contains("restoreWithConceptGateway"), "the opt-out concept must not route through the gateway");
        assertTrue(services.get("Slot").contains("restoreWithConceptGateway(\"Slot\", id)"),
                "the override is per concept: Slot is still gated");
    }

    @Test
    void aConceptWithoutSoftDeleteHasNoRestoreAtAll() throws Exception {
        String note = generate(Map.of()).get("Note");

        assertFalse(note.contains("public boolean restore("), "a hard-delete concept has no restore endpoint");
        assertFalse(note.contains("restoreWithConceptGateway"));
    }

    /** The Trash: list-deleted and restore exist only for a kernel-controlled soft-delete concept, end to end. */
    @Test
    void onlyAKernelControlledSoftDeleteConceptGetsATrash() throws Exception {
        Path out = generateInto(Map.of("Archive", false));
        String slot = Files.readString(out.resolve("src/main/java/com/npdev/generated/services/SlotServiceBase.java"));
        String controller = Files.readString(
                out.resolve("src/main/java/com/npdev/generated/controllers/GeneratedConceptCrudController.java"));

        assertTrue(slot.contains("listDeleted()"), slot);
        assertTrue(slot.contains("conceptGateway.listDeleted("), "the gateway applies the row rules and masking");
        assertTrue(slot.contains("runtimeSupport.checkCrudPermission(\"Slot\", \"DELETE\", crudCtx);"));
        assertTrue(slot.contains("conceptGateway.runAtomically("), "a refused restore must roll back");
        String restore = slot.substring(slot.indexOf("public boolean restore("), slot.indexOf("public", slot.indexOf("public boolean restore(") + 1));
        String recheck = restore.substring(restore.indexOf("restoreWithConceptGateway("), restore.indexOf("return true;"));
        assertTrue(recheck.contains("enforceWithKernel(\"Slot\","),
                "the rules only the CRUD path can evaluate run over the restored row: " + recheck);
        assertTrue(recheck.contains("runtimeSupport.buildUpdateInvariantPayload(\"Slot\", id, live, Map.of()));"), recheck);
        assertTrue(recheck.contains("conceptStore.findById(currentTenantId(), CONCEPT_NAME, String.valueOf(id))"), recheck);
        assertTrue(recheck.contains(".orElseThrow("), "a row that cannot be read back is not restored unchecked");
        assertFalse(recheck.contains("persistence.findById("),
                "that read applies the caller's read rule: who may delete but not read would skip the check");

        assertTrue(controller.contains("@GetMapping(\"/{conceptName}/deleted\")"));
        assertTrue(controller.contains("@PostMapping(\"/{conceptName}/{id}/restore\")"));
        assertTrue(controller.contains("slotService::listDeleted"), controller);
        assertTrue(controller.contains("slotService::restore"));
        assertFalse(controller.contains("archiveService::listDeleted"), "no authorization there, so no Trash");
        assertFalse(controller.contains("noteService::listDeleted"), "a hard delete has nothing to list");

        String manifest = Files.readString(
                out.resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json"));
        com.fasterxml.jackson.databind.JsonNode concepts =
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(manifest).get("concepts");
        java.util.List<String> trashed = new java.util.ArrayList<>();
        concepts.forEach(node -> {
            if (node.path("softDelete").asBoolean(false)) {
                trashed.add(node.get("conceptName").asText());
            }
        });
        assertTrue(trashed.equals(java.util.List.of("Slot")), "manifest softDelete only for Slot: " + trashed);
    }

    @Test
    void aSoftDeleteKeepsTheRowsFilesSoARestoreBringsThemBack() throws Exception {
        String model = MODEL_JSON.replace("{ \"name\": \"title\", \"type\": \"string\", \"required\": true }",
                "{ \"name\": \"title\", \"type\": \"string\", \"required\": true }, { \"name\": \"scan\", \"type\": \"file\" }")
                .replace("{ \"name\": \"body\", \"type\": \"string\", \"required\": true }",
                        "{ \"name\": \"body\", \"type\": \"string\", \"required\": true }, { \"name\": \"scan\", \"type\": \"file\" }");
        Path out = generateInto(model, Map.of());
        String archive = Files.readString(out.resolve("src/main/java/com/npdev/generated/services/ArchiveServiceBase.java"));
        String note = Files.readString(out.resolve("src/main/java/com/npdev/generated/services/NoteServiceBase.java"));

        assertFalse(archive.contains("deleteFileHandles("), "a soft delete must not destroy files");
        assertTrue(note.contains("deleteFileHandles("), "control: a hard delete still does");
    }

    private static Path generateInto(Map<String, Boolean> conceptKernelControlled) throws Exception {
        return generateInto(MODEL_JSON, conceptKernelControlled);
    }

    private static Path generateInto(String modelJson, Map<String, Boolean> conceptKernelControlled) throws Exception {
        Path modelPath = Files.createTempFile("npdev-restoregate-model-", ".json");
        Files.writeString(modelPath, modelJson, StandardCharsets.UTF_8);
        CompiledModel compiled = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));

        Path out = Files.createTempDirectory("npdev-restoregate-out-");
        Path migrations = Files.createTempDirectory("npdev-restoregate-mig-");

        SettingStore.Builder store = SettingStore.builder()
                .layer(SettingScope.APP, SettingTarget.APP_SELECTOR,
                        Map.of(NpdevSettings.CRUD_KERNEL_CONTROLLED.id(), true), "test");
        conceptKernelControlled.forEach((concept, value) -> store.layer(SettingScope.CONCEPT, "concept:" + concept,
                Map.of(NpdevSettings.CRUD_KERNEL_CONTROLLED.id(), value), "test"));

        new GeneratorFacade(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(out, new RegenerationPolicy()),
                new SettingResolver(store.build()))
                .generate(compiled, out, migrations, modelPath);
        return out;
    }

    private static Map<String, String> generate(Map<String, Boolean> conceptKernelControlled) throws Exception {
        Path services = generateInto(conceptKernelControlled).resolve("src/main/java/com/npdev/generated/services");
        return Map.of(
                "Slot", Files.readString(services.resolve("SlotServiceBase.java")),
                "Archive", Files.readString(services.resolve("ArchiveServiceBase.java")),
                "Note", Files.readString(services.resolve("NoteServiceBase.java")));
    }
}
