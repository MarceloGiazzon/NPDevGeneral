package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The edit form offered every state of a lifecycle to everybody, so an employee picked "Approved" and was refused by
 * the server. The manifest now carries the declared moves and, where a guard asks only for a role, the roles.
 */
class BusinessUiStatusChoicesTest {

    @Test
    @DisplayName("a guard is turned into a role list only when it asks for nothing else")
    void onlyPureRoleGuardsAreReadByTheScreen() {
        assertEquals(Optional.of(List.of("ADMIN", "HR_ADMIN")), LifecycleRoleGuard.anyRole(
                "$user.roles.contains('ADMIN') || $user.roles.contains(\"HR_ADMIN\")"));
        assertEquals(Optional.of(List.of("A", "B", "C")), LifecycleRoleGuard.anyRole(
                "($user.roles.contains('A') || $user.roles.contains('B')) || $user.roles.contains( 'C' )"));
        for (String other : new String[] {
                null, "", "days < 5",
                "$user.roles.contains('A') && days < 5",
                "$user.roles.contains('A') || ownerId == $user.id",
                "!$user.roles.contains('A')",
                "($user.roles.contains('A')) && ($user.roles.contains('B'))",
                "$user.roles.contains(role)",
                "$user.roles.contains('A') || (days < 5",
        }) {
            assertEquals(Optional.empty(), LifecycleRoleGuard.anyRole(other), String.valueOf(other));
        }
    }

    @Test
    @DisplayName("the status field and the board carry each move, with the roles only where they decide it")
    void theManifestCarriesTheMoves() throws Exception {
        Path modelPath = Files.createTempFile("npdev-status-choices-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "status.choices.demo", "dslVersion": "3.0.0", "version": "1.0",
                  "concepts": [
                    { "name": "Leave", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "days", "type": "integer" },
                        { "name": "status", "type": "enum", "required": true, "enumValues": ["NEW", "APPROVED", "CANCELLED"] } ],
                      "lifecycle": { "statusField": "status",
                        "states": [ { "value": "NEW", "initial": true }, { "value": "APPROVED" }, { "value": "CANCELLED", "terminal": true } ],
                        "transitions": [
                          { "from": "NEW", "to": "APPROVED", "guard": "$user.roles.contains('BOSS')" },
                          { "from": "NEW", "to": "CANCELLED" },
                          { "from": "APPROVED", "to": "CANCELLED", "guard": "days < 5" } ] } }
                  ]
                }
                """, StandardCharsets.UTF_8);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        Path out = Files.createTempDirectory("npdev-status-choices-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        JsonNode concept = new ObjectMapper().readTree(Files.readString(
                out.resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json"))).get("concepts").get(0);

        List<String> expected = List.of("APPROVED>CANCELLED", "NEW>APPROVED[\"BOSS\"]", "NEW>CANCELLED");
        JsonNode status = null;
        for (JsonNode field : concept.get("fields")) {
            if ("status".equals(field.get("name").asText())) {
                status = field;
            }
        }
        assertEquals(expected, describe(status.get("lifecycleMoves")));
        assertEquals(expected, describe(concept.get("board").get("transitions")));
    }

    private static List<String> describe(JsonNode moves) {
        List<String> out = new ArrayList<>();
        moves.forEach(move -> out.add(move.get("from").asText() + ">" + move.get("to").asText()
                + (move.has("anyRole") ? move.get("anyRole").toString() : "")));
        out.sort(null);
        return out;
    }
}
