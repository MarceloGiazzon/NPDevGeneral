package com.finalexec.npdev.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.db.JdbcBusinessConceptStore;
import com.finalexec.db.LiveConceptCrudSupport;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException;
import com.npdev.kernel.concepts.ConceptReadRequest;
import com.npdev.kernel.concepts.ConceptStoreUniqueViolationException;
import com.npdev.kernel.concepts.ConceptWriteRequest;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Routes that write a body with the field names its caller chose (an aggregate tree, a live concept's CRUD) onto a real
 * SQL store, which takes {@code SALARY} for the column of {@code salary}: the write rules and the deletion mark hold.
 */
class FieldSpellingWriteRulesTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"spelling.test","version":"1.0","concepts":[
              {"name":"Ord","softDelete":true,"access":{"write":"ownerId == $user.id"},"fields":[
                {"name":"id","type":"uuid","id":true,"required":true},
                {"name":"ownerId","type":"string"},
                {"name":"note","type":"string"},
                {"name":"salary","type":"int","access":{"write":"$user.id == 'manager'"}}],
               "composition":{"collections":[
                 {"name":"lines","concept":"OrdLine","childField":"ordId","ownership":"owned"}]}},
              {"name":"OrdLine","fields":[
                {"name":"id","type":"uuid","id":true,"required":true},
                {"name":"ordId","type":"uuid"},
                {"name":"price","type":"int","access":{"write":"$user.id == 'manager'"}}]}]}""";

    private static final String ID = "11111111-2222-3333-4444-555555555555";
    private static final ExecutionContext ALICE = ExecutionContext.of("tenant-a", "alice");
    private static final ExecutionContext BOB = ExecutionContext.of("tenant-a", "bob");

    private JdbcTemplate sql;
    private CompiledModel model;
    private ConceptGateway gateway;
    private AggregateRuntime aggregates;

    @BeforeEach
    void setUp() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:spelling" + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        sql = new JdbcTemplate(dataSource);
        sql.execute("CREATE TABLE ords (id UUID PRIMARY KEY, owner_id VARCHAR(64), note VARCHAR(64), salary INT, "
                + "tenant_id VARCHAR(64) NOT NULL, row_version BIGINT DEFAULT 0, deleted_at TIMESTAMP WITH TIME ZONE)");
        sql.execute("CREATE TABLE ord_lines (id UUID PRIMARY KEY, ord_id UUID, price INT, "
                + "tenant_id VARCHAR(64) NOT NULL, row_version BIGINT DEFAULT 0)");
        model = new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        gateway = DefaultConceptGateway.governedBy(new JdbcBusinessConceptStore(dataSource, model), model);
        aggregates = new AggregateRuntime(model, gateway, null);
        gateway.save(new ConceptWriteRequest("Ord", ID, null, data("id", ID, "ownerId", "alice", "note", "first")), ALICE);
    }

    private static Map<String, Object> data(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    private Object column(String column) {
        return sql.queryForMap("SELECT * FROM ords WHERE id = ?", UUID.fromString(ID)).get(column);
    }

    @Test
    void anAggregateCommitCannotWriteAProtectedFieldUnderAnotherSpelling() {
        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> aggregates.commit("Ord", data("id", ID, "ownerId", "alice", "SALARY", 9000), ALICE));
        assertNull(column("salary"));

        assertThrows(ConceptGatewayAccessDeniedException.class, () -> aggregates.commit("Ord",
                data("id", ID, "ownerId", "alice", "lines", List.of(data("PRICE", 1))), ALICE));
        assertEquals(0, sql.queryForObject("SELECT COUNT(*) FROM ord_lines", Integer.class));
    }

    @Test
    void anAggregateCommitCannotGiveTheRowAwayUnderAnotherSpelling() {
        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> aggregates.commit("Ord", data("id", ID, "owner_id", "bob"), ALICE));
        assertEquals("alice", column("owner_id"));
    }

    @Test
    void aLiveConceptsCrudJudgesTheChangeUnderAnotherSpelling() {
        LiveConceptCrudSupport.LiveConceptOps ops =
                LiveConceptCrudSupport.resolve(model, "ords", gateway, ALICE).orElseThrow();
        UUID id = UUID.fromString(ID);

        assertThrows(ConceptGatewayAccessDeniedException.class, () -> ops.update().apply(id, data("SALARY", 9000)));
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> ops.update().apply(id, data("owner_id", "bob")));
        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> ops.create().apply(data("ownerId", "alice", "SALARY", 9000)));
        ops.update().apply(id, data("NOTE", "second"));

        assertEquals("second", column("note"), "an honest change under another spelling still lands");
        assertEquals("alice", column("owner_id"));
        assertNull(column("salary"));
    }

    @Test
    void theDeletionMarkIsNotAFieldAWriteCanSet() {
        for (String spelling : List.of("deletedAt", "deleted_at", "DELETED_AT")) {
            aggregates.commit("Ord", data("id", ID, "ownerId", "alice", spelling, "2020-01-01T00:00:00Z"), ALICE);
            assertNull(column("deleted_at"), spelling);
        }
    }

    @Test
    void aSoftDeletedRowIsNeitherOverwrittenNorBroughtBack() {
        gateway.delete(new ConceptReadRequest("Ord", ID, null), ALICE);

        assertThrows(ConceptStoreUniqueViolationException.class, () -> aggregates.commit(
                "Ord", data("id", ID, "ownerId", "bob", "note", "taken", "deletedAt", null), BOB));

        assertNotNull(column("deleted_at"));
        assertEquals("first", column("note"));
        assertEquals("alice", column("owner_id"));
    }
}
