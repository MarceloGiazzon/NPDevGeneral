package com.npdev.kernel.concepts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.ports.PermissionEvaluator;
import com.npdev.kernel.ports.TenantIsolationPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A person's own list request ({@link ConceptQuery#forCaller}): the search covers every row, never matches a value
 * the caller cannot read, and the page and total count only the rows they may read.
 */
class DefaultConceptGatewayCallerSearchTest {

    private static final String TENANT = "tenant-a";

    private static final String MODEL = "{"
            + "\"dslVersion\":\"3.0.0\",\"namespace\":\"callersearch.test\",\"version\":\"1.0\",\"concepts\":["
            + "{\"name\":\"Item\",\"fields\":["
            + "{\"name\":\"id\",\"type\":\"string\",\"id\":true,\"required\":true},"
            + "{\"name\":\"name\",\"type\":\"string\"},"
            + "{\"name\":\"note\",\"type\":\"string\"},"
            + "{\"name\":\"token\",\"type\":\"string\",\"sensitive\":true},"
            + "{\"name\":\"salary\",\"type\":\"string\","
            + "\"access\":{\"read\":\"owner == $user.id\"}},"
            + "{\"name\":\"owner\",\"type\":\"string\"}"
            + "]},"
            + "{\"name\":\"Diary\",\"access\":{\"read\":\"owner == $user.id\"},\"fields\":["
            + "{\"name\":\"id\",\"type\":\"string\",\"id\":true,\"required\":true},"
            + "{\"name\":\"title\",\"type\":\"string\"},"
            + "{\"name\":\"owner\",\"type\":\"string\"}"
            + "]}]}";

    private static final ExecutionContext ANA = ExecutionContext.of(TENANT, "ana");

    private InMemoryConceptStore store;
    private ConceptGatewaySemanticPolicy policy;
    private ConceptGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        CompiledModel model = new ModelCompiler().compile(
                new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        policy = ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(model);
        store = new InMemoryConceptStore();
        gateway = gatewayOver(store);
    }

    @Test
    void findsAMatchFarBeyondTheFirstThousandRows() {
        for (int i = 0; i < 2500; i++) {
            item("i" + pad(i), "widget " + i, "", "", "", "ana");
        }
        item("z-last", "Needle in the haystack", "", "", "", "ana");

        ConceptPage page = search("Item", "needle", List.of("name", "note"), 0, 20);

        assertEquals(1, page.total());
        assertEquals("z-last", page.items().get(0).id());
        assertFalse(page.truncated());
    }

    @Test
    void percentAndUnderscoreAreOrdinaryCharactersAndFiltersStillApply() {
        item("a", "50%_off", "", "", "", "ana");
        item("b", "500 off", "", "", "", "ana");
        item("c", "50%_off", "kept", "", "", "bia");

        assertEquals(2, search("Item", "0%_o", List.of("name"), 0, 20).total());

        ConceptQuery filtered = new ConceptQuery(List.of(ConceptQuery.Filter.eq("owner", "bia")), List.of(), 0, 20)
                .forCaller("0%_o", List.of("name"));
        assertEquals(List.of("c"), ids(run("Item", filtered)));
    }

    @Test
    void aSensitiveFieldIsNeverSearchedFilteredOrSortedOn() {
        item("a", "alpha", "", "zzz-secret", "", "ana");
        item("b", "beta", "", "aaa-other", "", "ana");

        assertEquals(0, search("Item", "secret", List.of("name", "token"), 0, 20).total());
        assertEquals(0, run("Item", new ConceptQuery(
                List.of(ConceptQuery.Filter.eq("token", "zzz-secret")), List.of(), 0, 20)
                .forCaller("", List.of())).total());
        assertEquals(0, run("Item", new ConceptQuery(
                List.of(new ConceptQuery.Filter("TOKEN", ConceptQuery.Operator.NEQ, "x")), List.of(), 0, 20)
                .forCaller("", List.of())).total());
        // sorting by it would order the rows by a value nobody may see: the sort is dropped, not applied
        ConceptPage sorted = run("Item", new ConceptQuery(
                List.of(), List.of(ConceptQuery.Sort.asc("token"), ConceptQuery.Sort.asc("name")), 0, 20)
                .forCaller("", List.of()));
        assertEquals(List.of("a", "b"), ids(sorted));
        assertFalse(sorted.items().get(0).data().containsKey("token"));
        // the application's own query (a procedure step) keeps filtering on it; a person's does not
        ConceptQuery own = new ConceptQuery(
                List.of(ConceptQuery.Filter.eq("token", "zzz-secret")), List.of(), 0, 20);
        assertEquals(1, AuthoredWrites.run(() -> run("Item", own)).total());
        assertEquals(0, run("Item", own).total());
    }

    @Test
    void aFieldWithItsOwnReadRuleMatchesOnlyOnTheRowsWhereTheCallerSeesIt() {
        item("mine", "alpha", "", "", "9000", "ana");
        item("theirs", "beta", "", "", "9000", "bia");
        item("by-name", "9000 reasons", "", "", "1", "bia");

        ConceptPage page = search("Item", "9000", List.of("name", "salary"), 0, 20);
        assertEquals(Set.of("mine", "by-name"), Set.copyOf(ids(page)));
        assertEquals(2, page.total());

        ConceptPage filtered = run("Item", new ConceptQuery(
                List.of(ConceptQuery.Filter.eq("salary", "9000")), List.of(), 0, 20).forCaller("", List.of()));
        assertEquals(List.of("mine"), ids(filtered));
    }

    @Test
    void aRowRuleCountsAndPagesOnlyTheRowsTheCallerMayRead() {
        // 2,400 rows, every third one Ana's: more than one store window, hers spread across all of them
        for (int i = 0; i < 2400; i++) {
            diary("d" + pad(i), "entry " + i, i % 3 == 0 ? "ana" : "bia");
        }
        diary("z-ana", "entry last of Ana", "ana");

        ConceptPage first = search("Diary", "entry", List.of("title"), 0, 10);
        assertEquals(801, first.total());
        assertEquals(10, first.items().size());
        assertTrue(first.items().stream().allMatch(r -> "ana".equals(r.data().get("owner"))));

        ConceptPage last = search("Diary", "entry", List.of("title"), 800, 10);
        assertEquals(List.of("z-ana"), ids(last));
        assertFalse(last.hasMore());

        // the same for the list with no search text at all
        assertEquals(801, search("Diary", "", List.of("title"), 0, 10).total());
        assertEquals(10, search("Diary", "", List.of("title"), 790, 10).items().size());
    }

    @Test
    void nothingSearchableMatchesNothingAndAnotherTenantIsNeverSeen() {
        item("a", "alpha", "", "", "", "ana");
        store.save(new ConceptRecord("Item", "other", "tenant-b", Map.of("id", "other", "name", "alpha")));

        assertEquals(0, search("Item", "alpha", List.of(), 0, 20).total());
        assertEquals(List.of("a"), ids(search("Item", "alpha", List.of("name"), 0, 20)));
    }

    @Test
    void aJoinThroughAReferenceOrAnOrPredicateIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> run("Item", new ConceptQuery(
                List.of(ConceptQuery.Filter.eq("owner.password", "x")), List.of(), 0, 20).forCaller("", List.of())));
        assertThrows(IllegalArgumentException.class, () -> run("Item", new ConceptQuery(
                List.of(ConceptQuery.Filter.orGroups(List.of(List.of(ConceptQuery.Filter.eq("name", "a"))))),
                List.of(), 0, 20).forCaller("", List.of())));
    }

    @Test
    void aStoreRefusesASearchThatDidNotGoThroughTheGateway() {
        assertThrows(IllegalStateException.class, () -> store.query(TENANT, "Item",
                ConceptQuery.firstPage().forCaller("x", List.of("name"))));
    }

    @Test
    void aScanThatReachesItsCeilingSaysSo() {
        List<ConceptRecord> window = new ArrayList<>();
        for (int i = 0; i < ConceptQuery.MAX_LIMIT; i++) {
            window.add(new ConceptRecord("Diary", "d" + i, TENANT, Map.of("title", "t", "owner", "ana")));
        }
        ConceptStore endless = new ConceptStore() {
            @Override
            public ConceptPage query(String tenantId, String conceptName, ConceptQuery query) {
                return new ConceptPage(window, Long.MAX_VALUE, true);
            }

            @Override
            public Optional<ConceptRecord> findById(String tenantId, String conceptName, String id) {
                return Optional.empty();
            }

            @Override
            public List<ConceptRecord> findAll(String tenantId, String conceptName) {
                return List.of();
            }

            @Override
            public ConceptRecord save(ConceptRecord record) {
                return record;
            }

            @Override
            public void deleteById(String tenantId, String conceptName, String id) {
            }
        };

        ConceptPage page = gatewayOver(endless).query(new ConceptQueryRequest(
                "Diary", TENANT, ConceptQuery.firstPage().forCaller("t", List.of("title"))), ANA);

        assertTrue(page.truncated());
        assertEquals(ConceptQuery.MAX_CALLER_SCAN_ROWS, page.total());
    }

    private ConceptGateway gatewayOver(ConceptStore target) {
        return new DefaultConceptGateway(target, PermissionEvaluator.allowAll(), TenantIsolationPolicy.STRICT_EQUALS,
                AuditLogStore.noop(), policy, new InMemoryConceptGatewayTraceSink());
    }

    private ConceptPage search(String concept, String text, List<String> fields, int offset, int limit) {
        return run(concept, new ConceptQuery(List.of(), List.of(ConceptQuery.Sort.asc("id")), offset, limit)
                .forCaller(text, fields));
    }

    private ConceptPage run(String concept, ConceptQuery query) {
        return gateway.query(new ConceptQueryRequest(concept, TENANT, query), ANA);
    }

    private void item(String id, String name, String note, String token, String salary, String owner) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("name", name);
        data.put("note", note);
        data.put("token", token);
        data.put("salary", salary);
        data.put("owner", owner);
        store.save(new ConceptRecord("Item", id, TENANT, data));
    }

    private void diary(String id, String title, String owner) {
        store.save(new ConceptRecord("Diary", id, TENANT, Map.of("id", id, "title", title, "owner", owner)));
    }

    private static String pad(int i) {
        return String.format("%05d", i);
    }

    private static List<String> ids(ConceptPage page) {
        return page.items().stream().map(ConceptRecord::id).toList();
    }
}
