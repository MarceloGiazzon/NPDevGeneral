package com.npdev.kernel.concepts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A value the caller is not shown (a {@code sensitive} field, or one its {@code access.read} denies) does not answer
 * through a query either: no total, group or count over it, a filter on it finds nothing, and a sort on it is ignored.
 * An administrator who may read it, and the platform, keep all of these.
 */
class DefaultConceptGatewayHiddenFieldQueryTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"hiddenquery.test","version":"1.0","concepts":[
              {"name":"Employee","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"name","type":"string"},
                {"name":"dept","type":"string"},
                {"name":"ownerId","type":"string"},
                {"name":"salary","type":"integer","access":{"read":"$user.roles.contains('ADMIN')"}},
                {"name":"bonus","type":"integer","access":{"read":"ownerId == $user.id"}},
                {"name":"pin","type":"string","sensitive":true}]}]}""";

    private static final String TENANT = "tenant-a";
    private static final ExecutionContext MIA = ExecutionContext.of(TENANT, "mia");
    private static final ExecutionContext ADMIN = new ExecutionContext(TENANT, "ada", Map.of(), Set.of("ADMIN"));

    private DefaultConceptGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        CompiledModel model = new ModelCompiler().compile(
                new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        InMemoryConceptStore store = new InMemoryConceptStore(model);
        gateway = DefaultConceptGateway.governedBy(store, model);
        seed(store, "e1", "Ana", "A", "mia", 300, 50, "1111");
        seed(store, "e2", "Bob", "A", "bob", 100, 50, "2222");
        seed(store, "e3", "Cid", "B", "bob", 200, 70, "3333");
    }

    private static void seed(InMemoryConceptStore store, String id, String name, String dept, String owner,
                             int salary, int bonus, String pin) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("name", name);
        data.put("dept", dept);
        data.put("ownerId", owner);
        data.put("salary", salary);
        data.put("bonus", bonus);
        data.put("pin", pin);
        store.save(new ConceptRecord("Employee", id, TENANT, data));
    }

    private ConceptAggregateResult aggregate(ExecutionContext context, List<ConceptQuery.Filter> filters,
                                             String groupBy, String sum) {
        return gateway.aggregate(new ConceptAggregateRequest("Employee", TENANT, new ConceptAggregateQuery(
                filters,
                List.of(new ConceptAggregateQuery.GroupByField(groupBy, null)),
                List.of(sum == null
                        ? new ConceptAggregateQuery.AggregateFunction("total", "count", null)
                        : new ConceptAggregateQuery.AggregateFunction("total", "sum", sum)),
                List.of(), List.of(), null)), context);
    }

    private List<String> ids(ExecutionContext context, List<ConceptQuery.Filter> filters,
                             List<ConceptQuery.Sort> sorts) {
        return gateway.query(new ConceptQueryRequest("Employee", TENANT, new ConceptQuery(filters, sorts, 0, 50)),
                context).items().stream().map(ConceptRecord::id).toList();
    }

    private static ConceptQuery.Filter eq(String field, Object value) {
        return new ConceptQuery.Filter(field, ConceptQuery.Operator.EQ, value);
    }

    @Test
    void aMemberCannotTotalGroupOrCountByAValueTheyAreNotShown() {
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> aggregate(MIA, List.of(), "dept", "salary"));
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> aggregate(MIA, List.of(), "salary", null));
        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> aggregate(MIA, List.of(eq("salary", 100)), "dept", null));
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> aggregate(MIA, List.of(), "dept", "bonus"));
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> aggregate(MIA, List.of(), "pin", null));
    }

    @Test
    void whatTheCallerIsShownCanStillBeTotalled() {
        assertEquals(2, aggregate(MIA, List.of(), "dept", null).rows().size());
        assertEquals(2, aggregate(ADMIN, List.of(), "dept", "salary").rows().size());
        assertEquals(2, aggregate(ExecutionContext.system(TENANT), List.of(), "dept", "salary").rows().size());
        ConceptAggregateResult total = aggregate(ADMIN, List.of(eq("dept", "A")), "dept", "salary");
        assertEquals(0, new BigDecimal("400").compareTo(new BigDecimal(String.valueOf(total.rows().get(0).get("total")))));
    }

    @Test
    void aFilterOnAValueTheCallerIsNotShownFindsNothing() {
        assertEquals(List.of(), ids(MIA, List.of(eq("salary", 100)), List.of()));
        assertEquals(List.of(), ids(MIA, List.of(eq("pin", "1111")), List.of()));
        assertEquals(List.of(), ids(ADMIN, List.of(eq("pin", "1111")), List.of()));
        assertEquals(List.of(), ids(MIA,
                List.of(new ConceptQuery.Filter("salary", ConceptQuery.Operator.GT, 150)), List.of()));
        assertEquals(List.of("e2"), ids(ADMIN, List.of(eq("salary", 100)), List.of()));
    }

    @Test
    void aRecordDependentValueMatchesOnlyOnTheRowsWhereTheCallerSeesIt() {
        ConceptPage page = gateway.query(new ConceptQueryRequest("Employee", TENANT,
                new ConceptQuery(List.of(eq("bonus", 50)), List.of(), 0, 50)), MIA);
        assertEquals(List.of("e1"), page.items().stream().map(ConceptRecord::id).toList());
        assertEquals(1, page.total());
    }

    @Test
    void aSearchDoesNotMatchAValueTheCallerIsNotShown() {
        ConceptQuery.Filter search = ConceptQuery.Filter.orGroups(List.of(
                List.of(new ConceptQuery.Filter("name", ConceptQuery.Operator.CONTAINS, "Bo")),
                List.of(eq("salary", 300))));
        assertEquals(List.of("e2"), ids(MIA, List.of(search), List.of()));
    }

    @Test
    void aSortOnAValueTheCallerIsNotShownDoesNotOrderTheRows() {
        List<String> unsorted = ids(MIA, List.of(), List.of());
        assertEquals(unsorted, ids(MIA, List.of(), List.of(new ConceptQuery.Sort("salary", true))));
        assertEquals(unsorted, ids(MIA, List.of(), List.of(new ConceptQuery.Sort("salary", false))));
        assertEquals(List.of("e2", "e3", "e1"), ids(ADMIN, List.of(), List.of(new ConceptQuery.Sort("salary", false))));
    }

    @Test
    void aPersonsOwnListRequestIsNotOrderedByARecordDependentValue() {
        ConceptQuery plain = new ConceptQuery(List.of(), List.of(), 0, 50).forCaller(null, List.of("name"));
        List<String> unsorted = gateway.query(new ConceptQueryRequest("Employee", TENANT, plain), MIA)
                .items().stream().map(ConceptRecord::id).toList();
        for (boolean descending : new boolean[] {true, false}) {
            ConceptQuery sorted = new ConceptQuery(
                    List.of(), List.of(new ConceptQuery.Sort("bonus", descending)), 0, 50)
                    .forCaller(null, List.of("name"));
            assertEquals(unsorted, gateway.query(new ConceptQueryRequest("Employee", TENANT, sorted), MIA)
                    .items().stream().map(ConceptRecord::id).toList());
        }
    }
}
