package com.npdev.generator.emitters;

import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.generator.api.GeneratorFacade;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-363: a create (or update) by a role that may not write answered 409 {@code unique_integrity_failed}
 * (or a bond / invariant 422) BEFORE the row-level {@code access.write} rule answered 403, so a non-writer
 * learned that a unique value already exists. The generated service ran enforceBondTargetTenant,
 * enforceWithKernel and enforceUniqueFields first and only then the gateway's write-scope check.
 *
 * <p>This asserts the STRUCTURAL fix against real generator output: the validate-only write-scope check
 * ({@code authorizeFlowWrite}: row rule + field rules, no persist, no semantics) is emitted before every
 * check whose answer depends on data the caller may not see, on both the create and the update path. The
 * behavioural proof is the {@code write-scope-before-unique} probe in dsl-conformance-max.
 */
class ServiceBaseWriteScopeBeforeUniqueTest {

    private static final String MODEL_JSON = """
            {
              "namespace": "reg363",
              "dslVersion": "3.0.0",
              "version": "v1",
              "concepts": [
                {
                  "name": "Room",
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "ownerId", "type": "string", "required": true },
                    { "name": "code", "type": "string", "unique": true }
                  ],
                  "access": {
                    "write": "ownerId == $user.id"
                  }
                }
              ]
            }
            """;

    private static String generate() throws Exception {
        Path modelPath = Files.createTempFile("npdev-reg363-model-", ".json");
        Files.writeString(modelPath, MODEL_JSON, StandardCharsets.UTF_8);
        ModelAst ast = new JsonModelParser().parse(modelPath);
        CompiledModel compiled = new ModelCompiler().compile(ast);
        Path out = Files.createTempDirectory("npdev-reg363-out-");
        Path migrations = Files.createTempDirectory("npdev-reg363-mig-");
        new GeneratorFacade(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(out, new RegenerationPolicy()),
                new SettingResolver(SettingStore.builder().build()))
                .generate(compiled, out, migrations, modelPath);
        return Files.readString(out.resolve("src/main/java/com/npdev/generated/services/RoomServiceBase.java"));
    }

    private static String section(String generated, String startMarker, String endMarker) {
        int start = generated.indexOf(startMarker);
        assertTrue(start >= 0, "marker missing: " + startMarker);
        int end = generated.indexOf(endMarker, start);
        assertTrue(end > start, "marker missing: " + endMarker);
        return generated.substring(start, end);
    }

    private static void assertScopeFirst(String body, String where) {
        int scope = body.indexOf("authorizeWriteScope(");
        assertTrue(scope >= 0, where + ": the validate-only write-scope check must be emitted:\n" + body);
        for (String later : new String[] {"enforceBondTargetTenant(", "enforceWithKernel(", "enforceUniqueFields("}) {
            int at = body.indexOf(later);
            assertTrue(at > scope, where + ": the write-scope check must run BEFORE " + later
                    + " -- otherwise a non-writer is answered 409/422 (a unique value exists) instead of 403:\n" + body);
        }
    }

    @Test
    void createChecksWriteScopeBeforeBondInvariantAndUniqueAnswers() throws Exception {
        String generated = generate();
        assertScopeFirst(section(generated, "private Room createFromSource(", "saveWithIntegrityMapping(e, null, null)"),
                "create");
    }

    /** A create that names an existing row is a duplicate (409), never a write over it; the scope check answers first. */
    @Test
    void aCreateWithATakenIdIsRefusedAfterTheScopeCheckAndBeforeAnyWrite() throws Exception {
        String create = section(generate(), "private Room createFromSource(", "saveWithIntegrityMapping(e, null, null)");

        int taken = create.indexOf("refuseTakenId(");
        assertTrue(taken > create.indexOf("authorizeWriteScope("), "no taken-id refusal after the scope check:\n" + create);
        assertTrue(taken < create.indexOf("enforceWithConceptGateway("), "the refusal must precede the write:\n" + create);
    }

    @Test
    void updateChecksWriteScopeBeforeBondInvariantAndUniqueAnswers() throws Exception {
        String generated = generate();
        assertScopeFirst(section(generated, "private Optional<Room> updateFromSource(", "runtimeSupport.applyUpdateFields("),
                "update");
    }
}
