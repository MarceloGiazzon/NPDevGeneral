package com.finalexec.db;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.config.SpringTransactionRunner;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.concepts.ConceptGatewaySemanticException;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** P8 prelude: concept {@code rollups[]} stay equal to their aggregate across every child write. */
class RollupConceptStoreDecoratorTest {

    private static final String MODEL = """
        {
          "dslVersion": "3.0.0", "namespace": "demo.rollup", "version": "1.0",
          "concepts": [
            { "name": "Mosaic", "fields": [
              { "name": "id", "type": "uuid", "id": true, "required": true },
              { "name": "title", "type": "string" },
              { "name": "likeCount", "type": "integer" },
              { "name": "totalWeight", "type": "decimal" },
              { "name": "maxWeight", "type": "decimal" },
              { "name": "likeBanner", "type": "string", "derivedExpression": "concat('b', likeLabel)" },
              { "name": "likeScore", "type": "integer", "derivedExpression": "likeCount * 2" },
              { "name": "likeLabel", "type": "string", "derivedExpression": "concat('s', likeScore)" } ],
              "rollups": [
                { "field": "likeCount", "from": "Like", "via": "mosaicId" },
                { "field": "totalWeight", "from": "Like", "via": "mosaicId", "fn": "sum", "of": "weight" },
                { "field": "maxWeight", "from": "Like", "via": "mosaicId", "fn": "max", "of": "weight" } ] },
            { "name": "Like", "fields": [
              { "name": "id", "type": "uuid", "id": true, "required": true },
              { "name": "mosaicId", "type": "reference", "reference": { "target": "Mosaic" } },
              { "name": "weight", "type": "decimal" } ] },
            { "name": "Note", "fields": [
              { "name": "id", "type": "uuid", "id": true, "required": true },
              { "name": "text", "type": "string" } ] }
          ]
        }
        """;

    private RollupConceptStoreDecorator store;

    @BeforeEach
    void setUp() throws Exception {
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        store = new RollupConceptStoreDecorator(new InMemoryConceptStore(model), () -> model);
        save("Mosaic", "m1", Map.of("title", "Sunset"));
        save("Mosaic", "m2", Map.of("title", "Flag"));
    }

    private ConceptRecord save(String concept, String id, Map<String, Object> data) {
        Map<String, Object> withId = new LinkedHashMap<>(data);
        withId.put("id", id);
        return store.save(new ConceptRecord(concept, id, "default", withId));
    }

    private Object field(String id, String field) {
        return store.findById("default", "Mosaic", id).orElseThrow().data().get(field);
    }

    private long likes(String id) {
        return ((Number) field(id, "likeCount")).longValue();
    }

    @Test
    void backfillFillsParentsWrittenBeforeTheRollupExisted() throws Exception {
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        InMemoryConceptStore raw = new InMemoryConceptStore(model);
        // Written straight to the inner store -- as rows that predate the rollup declaration were.
        raw.save(new ConceptRecord("Mosaic", "old", "default", new LinkedHashMap<>(Map.of("id", "old", "title", "Before"))));
        raw.save(new ConceptRecord("Mosaic", "lonely", "default", new LinkedHashMap<>(Map.of("id", "lonely"))));
        for (String like : new String[] {"a", "b", "c"}) {
            raw.save(new ConceptRecord("Like", like, "default", new LinkedHashMap<>(Map.of("id", like, "mosaicId", "old", "weight", 4))));
        }
        RollupConceptStoreDecorator decorated = new RollupConceptStoreDecorator(raw, () -> model);
        assertNull(raw.findById("default", "Mosaic", "old").orElseThrow().data().get("likeCount"));

        assertTrue(decorated.backfill("default") > 0);

        Map<String, Object> old = raw.findById("default", "Mosaic", "old").orElseThrow().data();
        assertEquals(3L, ((Number) old.get("likeCount")).longValue());
        assertEquals(0, new java.math.BigDecimal(String.valueOf(old.get("totalWeight"))).compareTo(new java.math.BigDecimal(12)));
        assertEquals(0, new java.math.BigDecimal(String.valueOf(old.get("maxWeight"))).compareTo(new java.math.BigDecimal(4)));
        Map<String, Object> lonely = raw.findById("default", "Mosaic", "lonely").orElseThrow().data();
        assertEquals(0L, ((Number) lonely.get("likeCount")).longValue());
        assertNull(lonely.get("maxWeight"), "max of no likes stays null -- and backfill still terminates");

        decorated.backfill("default");
        assertEquals(3L, ((Number) raw.findById("default", "Mosaic", "old").orElseThrow().data().get("likeCount")).longValue());
    }

    @Test
    void aNewParentStartsAtZeroAndEmptyMinMaxStayNull() {
        assertEquals(0L, likes("m1"));
        assertEquals(0, new java.math.BigDecimal(String.valueOf(field("m1", "totalWeight"))).signum());
        assertNull(field("m1", "maxWeight"));
    }

    @Test
    void childCreateAndDeleteKeepCountSumAndMaxCurrent() {
        save("Like", "l1", Map.of("mosaicId", "m1", "weight", 2));
        save("Like", "l2", Map.of("mosaicId", "m1", "weight", 5));
        save("Like", "l3", Map.of("mosaicId", "m2", "weight", 1));
        assertEquals(2L, likes("m1"));
        assertEquals(1L, likes("m2"));
        assertEquals(0, new java.math.BigDecimal("7").compareTo(new java.math.BigDecimal(String.valueOf(field("m1", "totalWeight")))));
        assertEquals(0, new java.math.BigDecimal("5").compareTo(new java.math.BigDecimal(String.valueOf(field("m1", "maxWeight")))));

        store.deleteById("default", "Like", "l2");
        assertEquals(1L, likes("m1"));
        assertEquals(0, new java.math.BigDecimal("2").compareTo(new java.math.BigDecimal(String.valueOf(field("m1", "maxWeight")))));
        store.deleteById("default", "Like", "l1", null);
        assertEquals(0L, likes("m1"));
        assertNull(field("m1", "maxWeight"));
    }

    @Test
    void reg331ADerivedExpressionOverARollupFollowsTheChildWrites() {
        save("Like", "l1", Map.of("mosaicId", "m1", "weight", 2));
        save("Like", "l2", Map.of("mosaicId", "m1", "weight", 5));
        assertEquals(4L, ((Number) field("m1", "likeScore")).longValue(), "likeCount * 2 after two likes");
        assertEquals("s4", String.valueOf(field("m1", "likeLabel")), "a field derived from a derived field follows too");
        store.deleteById("default", "Like", "l2");
        assertEquals(2L, ((Number) field("m1", "likeScore")).longValue());
    }

    @Test
    void aDerivedFieldDeclaredBeforeTheOneItReadsFollowsTheChildWritesToo() {
        save("Like", "l1", Map.of("mosaicId", "m1", "weight", 2));
        assertEquals("bs2", String.valueOf(field("m1", "likeBanner")));
    }

    @Test
    void reg331SavingTheParentRederivesFromTheFreshRollupNotTheSubmittedOne() {
        save("Like", "l1", Map.of("mosaicId", "m1", "weight", 2));
        // The gateway derived likeScore from a stale likeCount of 0 before the decorator replaced it.
        save("Mosaic", "m1", Map.of("title", "Sunset", "likeCount", 0, "likeScore", 0));
        assertEquals(1L, likes("m1"));
        assertEquals(2L, ((Number) field("m1", "likeScore")).longValue());
    }

    @Test
    void movingAChildRecountsBothTheOldAndTheNewParent() {
        save("Like", "l1", Map.of("mosaicId", "m1", "weight", 1));
        save("Like", "l1", Map.of("mosaicId", "m2", "weight", 1));
        assertEquals(0L, likes("m1"));
        assertEquals(1L, likes("m2"));
    }

    @Test
    void aClientWriteOfTheRollupFieldIsOverwrittenWithTheRealValue() {
        save("Like", "l1", Map.of("mosaicId", "m1", "weight", 1));
        ConceptRecord saved = save("Mosaic", "m1", Map.of("title", "Renamed", "likeCount", 999));
        assertEquals(1L, ((Number) saved.data().get("likeCount")).longValue());
        assertEquals(1L, likes("m1"));
        assertEquals("Renamed", field("m1", "title"));
    }

    @Test
    void aChildPointingAtNoParentOrAMissingOneIsHarmless() {
        save("Like", "l1", Map.of("weight", 1));
        save("Like", "l2", Map.of("mosaicId", "ghost", "weight", 1));
        assertEquals(0L, likes("m1"));
        assertTrue(store.findById("default", "Mosaic", "ghost").isEmpty());
    }

    @Test
    void conceptsWithoutRollupsPassStraightThrough() {
        save("Note", "n1", Map.of("text", "hi"));
        assertEquals("hi", store.findById("default", "Note", "n1").orElseThrow().data().get("text"));
        store.deleteById("default", "Note", "n1");
        assertTrue(store.findById("default", "Note", "n1").isEmpty());
    }

    /**
     * A hard delete lets the database take rows ({@code ON DELETE CASCADE}) or empty a reference ({@code SET NULL}).
     * Those rows never pass through {@code deleteById}, so what they feed has to be found before the delete.
     */
    @Nested
    class AfterTheDatabaseCascades {

        private static final String SHOP = """
            { "dslVersion": "3.0.0", "namespace": "demo.cascade", "version": "1.0",
              "concepts": [
                { "name": "Product", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "bought", "type": "integer" },
                    { "name": "sold", "type": "integer" },
                    { "name": "packed", "type": "integer" },
                    { "name": "stock", "type": "integer", "derivedExpression": "bought - sold" } ],
                  "rollups": [
                    { "field": "bought", "from": "StockEntry", "via": "product", "fn": "sum", "of": "quantity" },
                    { "field": "sold", "from": "SaleLine", "via": "product", "fn": "sum", "of": "quantity" },
                    { "field": "packed", "from": "ParcelLine", "via": "product", "fn": "sum", "of": "quantity" } ],
                  "invariants": [ { "name": "EnoughStock", "expr": "stock >= 0" } ] },
                { "name": "Promo", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] },
                { "name": "Sale", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] },
                { "name": "StockEntry", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "product", "type": "reference", "reference": { "target": "Product" } },
                    { "name": "sale", "type": "reference", "reference": { "target": "Sale", "onDelete": "cascade" } },
                    { "name": "quantity", "type": "integer" } ] },
                { "name": "SaleLine", "softDelete": false, "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "sale", "type": "reference", "reference": { "target": "Sale", "onDelete": "cascade" } },
                    { "name": "product", "type": "reference", "reference": { "target": "Product" } },
                    { "name": "promo", "type": "reference", "reference": { "target": "Promo", "onDelete": "nullify" } },
                    { "name": "quantity", "type": "integer" } ] },
                { "name": "Shipment", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] },
                { "name": "Parcel", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "shipment", "type": "reference", "reference": { "target": "Shipment", "onDelete": "cascade" } } ] },
                { "name": "ParcelLine", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "parcel", "type": "reference", "reference": { "target": "Parcel", "onDelete": "cascade" } },
                    { "name": "product", "type": "reference", "reference": { "target": "Product" } },
                    { "name": "quantity", "type": "integer" } ] }
              ]
            }
            """;

        private final Map<String, String> tables = new LinkedHashMap<>();
        private RollupConceptStoreDecorator shop;
        private DataSource database;

        private CompiledModel model(boolean softLines) throws Exception {
            String json = SHOP.replace("\"softDelete\": false", "\"softDelete\": " + softLines);
            return new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(json)));
        }

        /** The app's store over H2, with the foreign keys a generated schema declares. */
        private void open(boolean softLines) throws Exception {
            CompiledModel model = model(softLines);
            database = new DriverManagerDataSource("jdbc:h2:mem:cascade-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "sa", "");
            JdbcTemplate sql = new JdbcTemplate(database);
            model.getConcepts().forEach(concept -> tables.put(concept.getName(), concept.getTableName()));
            List<String> keys = new ArrayList<>();
            for (CompiledConcept concept : model.getConcepts()) {
                StringBuilder table = new StringBuilder("CREATE TABLE " + concept.getTableName() + " (");
                for (CompiledField field : concept.getFields()) {
                    String target = field.getReferenceTarget();
                    boolean reference = target != null && !target.isBlank();
                    table.append(field.getName()).append(field.isId() || reference ? " UUID, " : " INTEGER, ");
                    if (reference) {
                        String onDelete = field.getReferenceSemantics().getOnDelete();
                        keys.add("ALTER TABLE " + concept.getTableName() + " ADD FOREIGN KEY (" + field.getName()
                                + ") REFERENCES " + tables.get(target) + " (id)"
                                + ("cascade".equals(onDelete) ? " ON DELETE CASCADE"
                                        : "nullify".equals(onDelete) ? " ON DELETE SET NULL" : ""));
                    }
                }
                if (concept.isSoftDelete()) {
                    table.append("deleted_at TIMESTAMP WITH TIME ZONE, ");
                }
                sql.execute(table + "tenant_id VARCHAR(120) NOT NULL, PRIMARY KEY (id))");
            }
            keys.forEach(sql::execute);
            shop = new RollupConceptStoreDecorator(new JdbcBusinessConceptStore(database, model), () -> model,
                    new SpringTransactionRunner(new DataSourceTransactionManager(database)));
        }

        private String add(String concept, Object... pairs) {
            String id = UUID.randomUUID().toString();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("id", id);
            for (int i = 0; i < pairs.length; i += 2) {
                data.put((String) pairs[i], pairs[i + 1]);
            }
            shop.save(new ConceptRecord(concept, id, "default", data));
            return id;
        }

        private int of(String product, String field) {
            return ((Number) shop.findById("default", "Product", product).orElseThrow().data().get(field)).intValue();
        }

        private boolean there(String concept, String id) {
            return shop.findById("default", concept, id).isPresent();
        }

        /** Buy 10, sell 6, lose 1, delete the sale: 9 are left. */
        private void aDeletedSaleGivesItsStockBack() {
            String product = add("Product");
            add("StockEntry", "product", product, "quantity", 10);
            String sale = add("Sale");
            String line = add("SaleLine", "sale", sale, "product", product, "quantity", 6);
            add("StockEntry", "product", product, "quantity", -1);
            assertEquals(3, of(product, "stock"));

            shop.deleteById("default", "Sale", sale);

            assertFalse(there("SaleLine", line));
            assertEquals(0, of(product, "sold"));
            assertEquals(9, of(product, "stock"));
        }

        @Test
        void aHardSaleWithHardLines() throws Exception {
            open(false);
            aDeletedSaleGivesItsStockBack();
        }

        @Test
        void aHardSaleWithSoftDeleteLines() throws Exception {
            open(true);
            aDeletedSaleGivesItsStockBack();
        }

        @Test
        void theInMemoryStoreCascadesTooAndIsFollowed() throws Exception {
            CompiledModel model = model(false);
            shop = new RollupConceptStoreDecorator(new InMemoryConceptStore(model), () -> model);
            aDeletedSaleGivesItsStockBack();
        }

        @Test
        void aGrandchildTakenByTheCascadeIsCountedOut() throws Exception {
            open(false);
            String product = add("Product");
            String shipment = add("Shipment");
            add("ParcelLine", "parcel", add("Parcel", "shipment", shipment), "product", product, "quantity", 4);
            add("ParcelLine", "parcel", add("Parcel", "shipment", add("Shipment")), "product", product, "quantity", 1);
            assertEquals(5, of(product, "packed"));

            shop.deleteById("default", "Shipment", shipment, null);

            assertEquals(1, of(product, "packed"));
        }

        @Test
        void aRowTheDatabaseOnlyEmptiesStillCounts() throws Exception {
            open(false);
            String product = add("Product");
            add("StockEntry", "product", product, "quantity", 10);
            String promo = add("Promo");
            String line = add("SaleLine", "product", product, "promo", promo, "quantity", 6);

            shop.deleteById("default", "Promo", promo);

            assertNull(shop.findById("default", "SaleLine", line).orElseThrow().data().get("promo"));
            assertEquals(4, of(product, "stock"));
        }

        @Test
        void aCascadeThatWouldBreakAProductRuleIsRefusedAndTakesNothing() throws Exception {
            open(false);
            String product = add("Product");
            String sale = add("Sale");
            String returned = add("StockEntry", "product", product, "sale", sale, "quantity", 10);
            add("SaleLine", "sale", add("Sale"), "product", product, "quantity", 8);

            assertThrows(ConceptGatewaySemanticException.class, () -> shop.deleteById("default", "Sale", sale));

            assertTrue(there("Sale", sale));
            assertTrue(there("StockEntry", returned));
            assertEquals(2, of(product, "stock"));
        }

        @Test
        void aRuleJudgesWhatIsLeftNotAHalfRecountedProduct() throws Exception {
            open(false);
            String product = add("Product");
            add("StockEntry", "product", product, "quantity", 5);
            String sale = add("Sale");
            add("StockEntry", "product", product, "sale", sale, "quantity", 5);
            add("SaleLine", "sale", sale, "product", product, "quantity", 8);
            assertEquals(2, of(product, "stock"));

            shop.deleteById("default", "Sale", sale);

            assertEquals(5, of(product, "stock"));
        }

        @Test
        void aFlowsOwnDeleteStatementIsFollowedToo() throws Exception {
            open(false);
            String product = add("Product");
            add("StockEntry", "product", product, "quantity", 10);
            String sale = add("Sale");
            add("SaleLine", "sale", sale, "product", product, "quantity", 6);

            shop.writeThrough("default", "Sale", sale, () -> new JdbcTemplate(database)
                    .update("DELETE FROM " + tables.get("Sale") + " WHERE id = ?", UUID.fromString(sale)));

            assertEquals(10, of(product, "stock"));
        }
    }
}
