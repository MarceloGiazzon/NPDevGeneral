package com.npdev.kernel.concepts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.PermissionEvaluator;
import com.npdev.kernel.ports.SequenceAllocator;
import com.npdev.kernel.ports.TenantIsolationPolicy;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A concept with {@code conflicts()} and a {@code nextNumber()} field takes two database locks: the rule's and the
 * number counter's. Every write path takes the rule's first; a path that took the counter first deadlocked with them.
 */
class DefaultConceptGatewayLockOrderTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"lockorder.test","version":"1.0",
             "sequences":[{"name":"shiftNumber","format":"S-{seq:4}","scope":"tenant"}],
             "concepts":[{"name":"Shift","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"code","type":"string","defaultExpression":"nextNumber('shiftNumber')"},
                {"name":"nurse","type":"string"},
                {"name":"startsAt","type":"datetime"},
                {"name":"minutes","type":"integer"}],
               "invariants":[{"name":"NoClash","expr":"!conflicts(nurse, startsAt, minutes, id)"}]}]}""";

    @Test
    void theRuleIsLockedBeforeANumberIsTaken() throws Exception {
        List<String> asked = new ArrayList<>();
        SequenceAllocator recording = new SequenceAllocator() {
            @Override
            public long allocateNext(String scopeKey) {
                asked.add("number");
                return 1;
            }

            @Override
            public boolean holdUntilCommit(String scopeKey) {
                asked.add("rule");
                return true;
            }
        };
        var model = new ModelCompiler().compile(
                new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        var gateway = new DefaultConceptGateway(
                new InMemoryConceptStore(model),
                PermissionEvaluator.allowAll(),
                TenantIsolationPolicy.STRICT_EQUALS,
                AuditLogStore.noop(),
                ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(model, recording),
                ConceptGatewayTraceSink.noop());

        ConceptRecord saved = gateway.save(
                new ConceptWriteRequest("Shift", "s1", null, Map.of("id", "s1", "nurse", "nina")),
                ExecutionContext.of("tenant-a", "alice"));

        assertEquals("S-0001", saved.data().get("code"));
        assertEquals(List.of("rule", "number"), asked);
    }
}
