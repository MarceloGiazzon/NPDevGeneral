package com.npdev.runtime.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConfiguredConceptGatewaySemanticPolicy;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.PermissionEvaluator;
import com.npdev.kernel.security.PermissionDecision;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * B33: a generated REST create copies a {@code parentField} default only from a concept the caller's role may read --
 * the answer {@code GET} would give. Without that, a create hands over a value its caller is refused on.
 */
class GeneratedCrudRuntimeSupportReferencedDefaultRoleTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"referenced.roles","version":"1.0","concepts":[
              {"name":"Employee","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"salary","type":"integer"}]},
              {"name":"Note","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"employeeId","type":"reference","reference":{"target":"Employee"}},
                {"name":"salaryCopy","type":"integer","defaultExpression":"parentField('employeeId','salary')"}]}]}""";

    private static CompiledModel model() {
        try {
            return new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static Object salaryCopy(PermissionEvaluator roles) {
        CompiledModel model = model();
        KernelRunner runner = new KernelRunner((EventBus) event -> { }, (entityName, payload) -> java.util.List.of());
        GeneratedCrudRuntimeSupport support = new GeneratedCrudRuntimeSupport(
                () -> model, runner, null, null, null, null, null, null, null, roles, null)
                .withFieldDefaults(ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(model))
                .withReferencedRows((tenant, concept, id) -> "Employee".equals(concept) && "e1".equals(id)
                        ? Optional.of(new ConceptRecord(tenant, concept, id, Map.of("id", id, "salary", 900)))
                        : Optional.empty());
        return support.buildCreateInvariantPayload("Note", Map.of("employeeId", "e1")).get("salaryCopy");
    }

    @Test
    void aRoleThatMayNotReadTheReferencedConceptGetsNoCopy() {
        assertNull(salaryCopy((subject, requirement) -> requirement.permission().equals("read:employee")
                ? PermissionDecision.deny("forbidden", "forbidden")
                : PermissionDecision.allow("permitted")));
    }

    @Test
    void aRoleThatMayReadItGetsTheCopy() {
        assertEquals("900", String.valueOf(salaryCopy(PermissionEvaluator.allowAll())));
    }
}
