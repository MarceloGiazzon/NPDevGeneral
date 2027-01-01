package com.npdev.kernel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptWriteRequest;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.BulkheadStore;
import com.npdev.kernel.ports.CircuitBreakerStateStore;
import com.npdev.kernel.ports.CorrelationOwnershipStore;
import com.npdev.kernel.ports.FlowInstanceStore;
import com.npdev.kernel.ports.JsonCodec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code access.write} is asked about the row as it will be stored: with derived values computed again, a domain type's
 * normalization applied and the fixed defaults in, on a screen's save and on a flow's write step. A rollup the caller
 * sends does not answer it either.
 */
final class WriteRuleJudgesStoredRowTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"storedrow.test","version":"1.0",
             "domainTypes":[{"name":"SiteCode","baseType":"string","normalization":["trim","uppercase"]}],
             "concepts":[
              {"name":"Order","access":{"write":"total <= 1000 || $user.roles.contains('MANAGER')"},"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"qty","type":"integer"},
                {"name":"price","type":"integer"},
                {"name":"total","type":"integer","derivedExpression":"qty * price"}]},
              {"name":"Parcel","access":{"write":"holder == $user.id"},"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"ownerId","type":"string","defaultExpression":"$user.id"},
                {"name":"holder","type":"string","derivedExpression":"ownerId"}]},
              {"name":"Site","access":{"write":"region != 'HQ' || $user.roles.contains('ADMIN')"},"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"title","type":"string"},
                {"name":"region","type":"string","domainType":"SiteCode"}]},
              {"name":"Post","access":{"write":"published != true || $user.roles.contains('ADMIN')"},"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"title","type":"string"},
                {"name":"published","type":"boolean","default":true}]},
              {"name":"Basket","access":{"write":"lineCount <= maxLines || $user.roles.contains('ADMIN')"},
               "rollups":[{"field":"lineCount","from":"Line","via":"basketId","fn":"count"}],
               "fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"maxLines","type":"integer"},
                {"name":"lineCount","type":"integer"}]},
              {"name":"Line","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"basketId","type":"reference","reference":{"target":"Basket"}}]},
              {"name":"Chain","access":{"write":"a != 'HQ' || x != 'HQ' || $user.roles.contains('ADMIN')"},"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                CHAINS
                {"name":"region","type":"string"}]}]}""";

    /**
     * Two chains of twelve derived values that run opposite ways by name (a = b ... l = region, and x = w ... m =
     * region): fields come in no order, and whichever it is, one of the two takes many passes to settle.
     */
    private static String chains() {
        StringBuilder fields = new StringBuilder();
        for (char name = 'a'; name <= 'x'; name++) {
            String read = name == 'l' || name == 'm'
                    ? "region" : String.valueOf((char) (name < 'l' ? name + 1 : name - 1));
            fields.append("{\"name\":\"" + name + "\",\"type\":\"string\",\"derivedExpression\":\"" + read + "\"},");
        }
        return fields.toString();
    }

    private static final String TENANT = "default";
    private static final ExecutionContext ALICE = ExecutionContext.of(TENANT, "alice");
    private static final ExecutionContext MANAGER =
            new ExecutionContext(TENANT, "mona", Map.of(), Set.of("MANAGER", "ADMIN"));

    private CompiledModel model;
    private InMemoryConceptStore store;
    private DefaultConceptGateway gateway;
    private final AtomicInteger persisted = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        model = new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL.replace("CHAINS", chains()))));
        store = new InMemoryConceptStore(model);
        gateway = DefaultConceptGateway.governedBy(store, model);
    }

    private static Map<String, Object> data(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    private void save(String concept, String id, Map<String, Object> data, ExecutionContext context) {
        data.put("id", id);
        gateway.save(new ConceptWriteRequest(concept, id, TENANT, data), context);
    }

    private void seed(String concept, String id, Map<String, Object> data) {
        data.put("id", id);
        store.save(new ConceptRecord(concept, id, TENANT, data));
    }

    private Object stored(String concept, String id, String field) {
        return store.findById(TENANT, concept, id).orElseThrow().data().get(field);
    }

    private static void refused(Runnable write) {
        assertEquals("ROW_SCOPE_DENIED",
                assertThrows(ConceptGatewayAccessDeniedException.class, write::run).code());
    }

    /** A flow of one write step on {@code concept}; the persistence capability only counts the calls. */
    private ExecutionResult flow(String concept, String mode, Map<String, Object> input, ExecutionContext context) {
        FlowStepDefinition write = FlowStepDefinition
                .capabilityCall("save", "persistence", "save", "$input", "$saved")
                .withConceptWrite(new FlowStepDefinition.ConceptWrite(mode, List.of()));
        InMemoryFlowDefinitionProvider flows = new InMemoryFlowDefinitionProvider().register(new FlowDefinition(
                "Write", concept, List.of(write, FlowStepDefinition.returnValue("return", "$saved")), null, null));
        return new KernelRunner(
                event -> { },
                (entityName, payload) -> List.of(),
                flows,
                (call, state) -> {
                    persisted.incrementAndGet();
                    return CapabilityResult.success(Map.of("id", "x"));
                },
                com.npdev.kernel.ports.ExecutionTracer.NOOP,
                null,
                FlowInstanceStore.noop(),
                CorrelationOwnershipStore.noop(),
                CircuitBreakerStateStore.noop(),
                BulkheadStore.noop(),
                com.npdev.kernel.ports.IdempotencyStore.noop(),
                JsonCodec.noop(),
                (schema, payload) -> List.of()
        ).withConceptGateway(gateway).execute("Write", input, context);
    }

    private void flowRefused(String concept, String mode, Map<String, Object> input) {
        ExecutionResult result = flow(concept, mode, input, ALICE);
        assertEquals(ExecutionStatus.CAPABILITY_FAILED, result.getStatus());
        assertEquals("CAPABILITY_WRITE_SCOPE_DENIED", result.getCapabilityError().code());
        assertEquals(0, persisted.get(), "a refused write reaches no store");
    }

    /** The rule can only read the right value if the save computes it from the whole row, not from what was sent. */
    @Test
    void aScreenSaveThatSendsSomeFieldsStoresTheDerivedValueOfTheWholeRow() {
        save("Order", "o1", data("qty", 2, "price", 100), ALICE);

        save("Order", "o1", data("qty", 3), ALICE);
        assertEquals("300", String.valueOf(stored("Order", "o1", "total")));
    }

    @Test
    void aScreenSaveIsJudgedOnTheDerivedValueItStores() {
        save("Order", "o1", data("qty", 1, "price", 100), ALICE);
        refused(() -> save("Order", "o2", data("qty", 50, "price", 100), ALICE)); // control: a create was judged

        refused(() -> save("Order", "o1", data("qty", 50), ALICE));
        assertEquals("1", String.valueOf(stored("Order", "o1", "qty")));

        save("Order", "o1", data("qty", 2), ALICE);
        assertEquals("200", String.valueOf(stored("Order", "o1", "total")));
        save("Order", "o1", data("qty", 50), MANAGER);
    }

    @Test
    void aDerivedValueTheCallerSendsDoesNotAnswerTheRuleOnAnUpdate() {
        save("Order", "o1", data("qty", 1, "price", 100), ALICE);

        refused(() -> save("Order", "o1", data("qty", 50, "total", 100), ALICE));
        assertEquals("1", String.valueOf(stored("Order", "o1", "qty")));
    }

    /** The rule of a create is asked about derived values computed as far as the stored row computes them. */
    @Test
    void aCreateIsJudgedOnALongChainOfDerivedValues() {
        refused(() -> save("Chain", "c1", data("region", "HQ"), ALICE));
        flowRefused("Chain", FlowStepDefinition.ConceptWrite.CREATE, data("region", "HQ"));

        save("Chain", "c2", data("region", "HQ"), MANAGER); // control: both chains do arrive
        assertEquals("HQ", stored("Chain", "c2", "a"));
        assertEquals("HQ", stored("Chain", "c2", "x"));
    }

    @Test
    void aRowCannotBeHandedAwayThroughADerivedOwner() {
        save("Parcel", "p1", data(), ALICE);

        refused(() -> save("Parcel", "p1", data("ownerId", "bob"), ALICE));
        assertEquals("alice", stored("Parcel", "p1", "ownerId"));
    }

    @Test
    void aFlowUpdateIsJudgedOnTheDerivedValueItStores() {
        seed("Order", "o1", data("qty", 1, "price", 100, "total", 100));

        flowRefused("Order", FlowStepDefinition.ConceptWrite.UPDATE, data("id", "o1", "qty", 50));

        assertEquals(ExecutionStatus.OK,
                flow("Order", FlowStepDefinition.ConceptWrite.UPDATE, data("id", "o1", "qty", 2), ALICE).getStatus());
    }

    @Test
    void aFlowUpdateIsJudgedOnTheDefaultItFillsIntoABlankField() {
        seed("Post", "n1", data("title", "draft", "published", null));

        flowRefused("Post", FlowStepDefinition.ConceptWrite.UPDATE, data("id", "n1", "title", "t"));

        assertEquals(ExecutionStatus.OK, flow("Post", FlowStepDefinition.ConceptWrite.UPDATE,
                data("id", "n1", "title", "t"), MANAGER).getStatus());
    }

    @Test
    void aScreenSaveIsJudgedOnTheNormalizedValueItStores() {
        refused(() -> save("Site", "s1", data("region", "HQ"), ALICE)); // control
        refused(() -> save("Site", "s2", data("region", " hq "), ALICE));

        save("Site", "s3", data("region", "north"), ALICE);
        assertEquals("NORTH", stored("Site", "s3", "region"));
        refused(() -> save("Site", "s3", data("region", "hq"), ALICE));
        assertEquals("NORTH", stored("Site", "s3", "region"));
    }

    @Test
    void aFlowCreateIsJudgedOnTheNormalizedValueItStores() {
        flowRefused("Site", FlowStepDefinition.ConceptWrite.CREATE, data("region", "hq"));
    }

    @Test
    void aFlowUpdateIsJudgedOnTheNormalizedValueItStores() {
        seed("Site", "s1", data("region", "NORTH"));

        flowRefused("Site", FlowStepDefinition.ConceptWrite.UPDATE, data("id", "s1", "region", "hq"));
    }

    @Test
    void aRollupTheCallerSendsDoesNotAnswerTheRule() {
        seed("Basket", "b1", data("maxLines", 10, "lineCount", 5));

        refused(() -> save("Basket", "b1", data("maxLines", 1, "lineCount", 0), ALICE));

        assertDoesNotThrow(() -> save("Basket", "b1", data("maxLines", 5), ALICE));
    }
}
