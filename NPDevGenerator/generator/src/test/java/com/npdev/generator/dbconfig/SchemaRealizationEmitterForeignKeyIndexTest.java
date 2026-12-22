package com.npdev.generator.dbconfig;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledIndex;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledQuery;
import com.npdev.dsl.v1.compiled.CompiledReferenceSemantics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every scalar (N:1 / 1:1) bond gets a FOREIGN KEY, and PostgreSQL / SQL Server do not index the
 * referencing column on their own -- so an {@code ON DELETE} check, a parent-to-children lookup or a
 * rollup over the reference scanned the whole child table. The emitter now adds an {@code ixfk_} index
 * on those two engines, and the manifest's {@code businessTableIndexes} describes exactly that index
 * (same columns, same order) so {@code ConstraintSurplusClassifier} finds nothing foreign.
 *
 * <p>No live database is used here: these tests read the emitted SQL and manifest. The guarded
 * statements' idempotence on a live engine is the dialects' own contract
 * ({@code GuardedDdlConformanceTest}); this class pins that the emitter routes through it.
 */
final class SchemaRealizationEmitterForeignKeyIndexTest {

    private static final String V1 = "src/main/resources/db/schema-realization/V1__npdev_schema_realization.sql";
    private static final String R = "src/main/resources/db/schema-realization/R__npdev_schema_additive_columns.sql";
    private static final Pattern CREATE_INDEX =
            Pattern.compile("CREATE INDEX (?:IF NOT EXISTS )?(\\w+) ON (\\w+) \\(([^)]*)\\);");

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------------------------------
    // 1. A plain reference field gets the index on the two engines that need it.
    // ------------------------------------------------------------------------------------------

    @Test
    void postgresIndexesAPlainReferenceFieldForItsForeignKey() throws Exception {
        Path out = emit(shelfModel(), DatabaseEngine.POSTGRES, "pg");

        String expected = "CREATE INDEX IF NOT EXISTS ixfk_shelves_main_widget ON shelves (main_widget);";
        String v1 = read(out, V1);
        String additive = read(out, R);
        assertTrue(v1.contains(expected), v1);
        // The repeatable migration carries it too, so an already-migrated database gets the index.
        assertTrue(additive.contains(expected), additive);
        // Created before the FK constraint that depends on it, in both migrations.
        int constraintAt = v1.indexOf("ADD CONSTRAINT fk_shelves_main_widget");
        assertTrue(constraintAt > 0, v1);
        assertTrue(v1.indexOf("ixfk_shelves_main_widget") < constraintAt, v1);
        assertEquals(1, count(v1, "ixfk_shelves_main_widget"), "one statement, not a duplicate: " + v1);
    }

    @Test
    void sqlServerIndexesAPlainReferenceFieldThroughItsCatalogGuard() throws Exception {
        Path out = emit(shelfModel(), DatabaseEngine.SQL_SERVER, "mssql");

        for (String sql : List.of(read(out, V1), read(out, R))) {
            assertTrue(sql.contains("IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'ixfk_shelves_main_widget'"), sql);
            assertTrue(sql.contains("CREATE INDEX ixfk_shelves_main_widget ON shelves (main_widget);"), sql);
            assertEquals(1, count(sql, "CREATE INDEX ixfk_shelves_main_widget ON"), sql);
        }
    }

    @Test
    void h2AndMySqlLeaveTheForeignKeyIndexToTheEngineButTheManifestStillDeclaresIt() throws Exception {
        for (DatabaseEngine engine : List.of(DatabaseEngine.H2_LOCAL, DatabaseEngine.H2_SERVER, DatabaseEngine.MYSQL)) {
            Path out = emit(shelfModel(), engine, "implicit-" + engine.name());

            assertFalse(read(out, V1).contains("ixfk_"), engine + " builds the FK index itself: " + read(out, V1));
            assertFalse(read(out, R).contains("ixfk_"), engine + " builds the FK index itself: " + read(out, R));
            // The live schema holds that engine-made index over the same column, so the declaration stands.
            assertTrue(manifestIndexColumns(out, "shelves", false).contains(List.of("main_widget")),
                    engine + ": " + manifest(out).path("businessTableIndexes"));
        }
    }

    // ------------------------------------------------------------------------------------------
    // 2. No duplicate when an index already serves the FK; a tenant-composite one does NOT serve an
    //    id-anchored FK (tenant_id leads, and an FK check carries no tenant predicate).
    // ------------------------------------------------------------------------------------------

    @Test
    void aNaturalKeyForeignKeyIsNotIndexedAgainWhenASecondaryIndexAlreadyLeadsWithItsColumn() throws Exception {
        // Order.productRef is a composite FK (tenant_id, product_ref). The query below already creates
        // idx_orders_product_ref over exactly (tenant_id, product_ref).
        Path withQuery = emit(orderModel(true), DatabaseEngine.POSTGRES, "nk-covered");
        String v1 = read(withQuery, V1);
        assertTrue(v1.contains("CREATE INDEX IF NOT EXISTS idx_orders_product_ref ON orders (tenant_id, product_ref);"), v1);
        assertFalse(v1.contains("ixfk_orders_product_ref"), "no duplicate of the secondary index: " + v1);
        assertEquals(1, manifestIndexColumns(withQuery, "orders", false)
                .stream().filter(c -> c.equals(List.of("tenant_id", "product_ref"))).count());

        // Positive control: the same bond with no query is indexed, over the FK's own column order.
        Path withoutQuery = emit(orderModel(false), DatabaseEngine.POSTGRES, "nk-plain");
        String plain = read(withoutQuery, V1);
        assertTrue(plain.contains("CREATE INDEX IF NOT EXISTS ixfk_orders_product_ref ON orders (tenant_id, product_ref);"), plain);
        assertTrue(plain.contains("FOREIGN KEY (tenant_id, product_ref)"), plain);
        assertEquals(List.of("tenant_id", "product_ref"), manifestIndexColumns(withoutQuery, "orders", false).get(0));
    }

    @Test
    void aTenantCompositeSecondaryIndexDoesNotStandInForAnIdAnchoredForeignKeyIndex() throws Exception {
        Path out = emit(linkModel(), DatabaseEngine.POSTGRES, "id-anchor-secondary");
        String v1 = read(out, V1);
        assertTrue(v1.contains("idx_links_queried_widget_ref ON links (tenant_id, queried_widget_ref);"), v1);
        assertTrue(v1.contains("ixfk_links_queried_widget_ref ON links (queried_widget_ref);"),
                "FK on (queried_widget_ref) still needs a leading-column index: " + v1);
    }

    @Test
    void aUniqueFieldCoversANaturalKeyForeignKeyButNotAnIdAnchoredOne() throws Exception {
        Path out = emit(linkModel(), DatabaseEngine.POSTGRES, "unique");
        String v1 = read(out, V1);
        // ux_ is (tenant_id, unique_product_ref): exactly the natural-key FK's columns -> covered.
        assertTrue(v1.contains("CREATE UNIQUE INDEX IF NOT EXISTS ux_links_unique_product_ref ON links (tenant_id, unique_product_ref)"), v1);
        assertFalse(v1.contains("ixfk_links_unique_product_ref"), v1);
        // ux_ is (tenant_id, unique_widget_ref) but the FK is (unique_widget_ref): not covered.
        assertTrue(v1.contains("CREATE UNIQUE INDEX IF NOT EXISTS ux_links_unique_widget_ref ON links (tenant_id, unique_widget_ref)"), v1);
        assertTrue(v1.contains("ixfk_links_unique_widget_ref ON links (unique_widget_ref);"), v1);
    }

    @Test
    void aSoftDeleteUniqueIndexIsPartialSoItDoesNotCoverTheForeignKey() throws Exception {
        CompiledConcept ticket = new CompiledConcept(
                "Ticket", "Ticket", "tickets",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        naturalKeyReference("productRef", true)),
                List.of(), List.of(), null, null, null, null, List.of(), null, null, null, null, true);
        Path out = emit(model(productConcept(), ticket), DatabaseEngine.POSTGRES, "softdelete");
        String v1 = read(out, V1);
        assertTrue(v1.contains("ux_tickets_product_ref ON tickets (tenant_id, product_ref) WHERE deleted_at IS NULL"), v1);
        assertTrue(v1.contains("CREATE INDEX IF NOT EXISTS ixfk_tickets_product_ref ON tickets (tenant_id, product_ref);"), v1);
    }

    @Test
    void anAuthorDeclaredPlainIndexLeadingWithTheColumnCoversANaturalKeyForeignKey() throws Exception {
        CompiledConcept memo = new CompiledConcept(
                "Memo", "Memo", "memos",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        naturalKeyReference("productRef", false),
                        new CompiledField("kind", "string", "String", false, false, false)),
                List.of(), List.of(), null, null, null, null,
                List.of(new CompiledIndex(null, List.of("productRef", "kind"), false)));
        Path out = emit(model(productConcept(), memo), DatabaseEngine.POSTGRES, "explicit");
        String v1 = read(out, V1);
        assertTrue(v1.contains("idxx_memos_product_ref_kind ON memos (tenant_id, product_ref, kind);"), v1);
        assertFalse(v1.contains("ixfk_memos_product_ref"), v1);
    }

    // ------------------------------------------------------------------------------------------
    // 3. The manifest declares exactly the indexes the DDL creates (same columns, same order).
    // ------------------------------------------------------------------------------------------

    @Test
    void theManifestAndTheDdlAgreeOnEveryNonUniqueIndexOnPostgresAndSqlServer() throws Exception {
        for (DatabaseEngine engine : List.of(DatabaseEngine.POSTGRES, DatabaseEngine.SQL_SERVER)) {
            Path out = emit(linkModel(), engine, "agree-" + engine.name());

            Map<String, Set<List<String>>> ddl = ddlIndexes(read(out, V1), Set.of("links", "widgets", "catalog_products"));
            Set<List<String>> declared = new LinkedHashSet<>(manifestIndexColumns(out, "links", false));

            assertEquals(declared, ddl.getOrDefault("links", Set.of()),
                    engine + ": manifest " + declared + " vs DDL " + ddl);
            assertEquals(Set.of(
                            List.of("widget_ref"),
                            List.of("tenant_id", "queried_widget_ref"),
                            List.of("queried_widget_ref"),
                            List.of("unique_widget_ref"),
                            List.of("tenant_id", "product_ref"),
                            List.of("tenant_id", "queried_product_ref")),
                    declared, engine + ": " + declared);
            // The repeatable migration realizes the same set.
            assertEquals(declared, ddlIndexes(read(out, R), Set.of("links")).getOrDefault("links", Set.of()), engine.name());
            // And no entry is declared twice.
            List<List<String>> all = manifestIndexColumns(out, "links", false);
            assertEquals(all.size(), new LinkedHashSet<>(all).size(), engine + ": duplicate entry in " + all);
        }
    }

    @Test
    void generationIsDeterministic() throws Exception {
        String first = read(emit(linkModel(), DatabaseEngine.POSTGRES, "det-1"), V1);
        String second = read(emit(linkModel(), DatabaseEngine.POSTGRES, "det-2"), V1);
        assertEquals(first, second);
    }

    // ------------------------------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------------------------------

    private static CompiledModel shelfModel() {
        CompiledConcept widget = new CompiledConcept(
                "Widget", "Widget", "widgets",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("name", "string", "String", false, true, false)));
        CompiledConcept shelf = new CompiledConcept(
                "Shelf", "Shelf", "shelves",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        idReference("mainWidget", false)));
        return model(widget, shelf);
    }

    /** One catalog product (natural-key anchor skuId) and an order bonded to it, optionally queried by that bond. */
    private static CompiledModel orderModel(boolean queriedByProduct) {
        CompiledConcept order = new CompiledConcept(
                "Order", "Order", "orders",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        naturalKeyReference("productRef", false)));
        CompiledModel base = model(productConcept(), order);
        if (!queriedByProduct) {
            return base;
        }
        return withQueries(base, new CompiledQuery(
                "byProduct", "Order", "productRef == 'x'", List.of(),
                null, List.of(), List.of(), Map.of(), List.of(), List.of(), null));
    }

    /** Every case in one concept: plain / queried / unique, each id-anchored and natural-key-anchored. */
    private static CompiledModel linkModel() {
        CompiledConcept widget = new CompiledConcept(
                "Widget", "Widget", "widgets",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("name", "string", "String", false, true, false)));
        CompiledConcept link = new CompiledConcept(
                "Link", "Link", "links",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        idReference("widgetRef", false),
                        idReference("queriedWidgetRef", false),
                        idReference("uniqueWidgetRef", true),
                        naturalKeyReference("productRef", false),
                        naturalKeyReference("queriedProductRef", false),
                        naturalKeyReference("uniqueProductRef", true)));
        CompiledModel base = model(widget, productConcept(), link);
        return withQueries(base, new CompiledQuery(
                "queried", "Link", "queriedWidgetRef == 'x'", List.of("queriedProductRef"),
                null, List.of(), List.of(), Map.of(), List.of(), List.of(), null));
    }

    private static CompiledConcept productConcept() {
        CompiledField skuAnchor = new CompiledField(
                "skuId", "string", "String", false, false, true,
                List.of(), null, null, null, null, List.of(), null, "anchor");
        return new CompiledConcept(
                "catalog::Product", "CatalogProduct", null,
                List.of(new CompiledField("id", "uuid", "java.util.UUID", true, true, false), skuAnchor));
    }

    /** A reference to {@code Widget}'s id (an id anchor: the FK is the single column). */
    private static CompiledField idReference(String name, boolean unique) {
        CompiledReferenceSemantics single = new CompiledReferenceSemantics(
                "Widget", false, null, List.of(), List.of(), null, null, List.of(), null, null);
        return new CompiledField(name, "reference", "java.util.UUID", false, false, unique,
                List.of(), "Widget", single, null, null, List.of(), null, null);
    }

    /** A reference via the product's natural-key anchor (the FK is the composite (tenant_id, column)). */
    private static CompiledField naturalKeyReference(String name, boolean unique) {
        CompiledReferenceSemantics viaSku = new CompiledReferenceSemantics(
                "catalog::Product", false, null, List.of(), List.of(), null, null, List.of(), null, null,
                "skuId", "restrict");
        return new CompiledField(name, "reference", "java.util.UUID", false, false, unique,
                List.of(), "catalog::Product", viaSku, null, null, List.of(), null, null);
    }

    private static CompiledModel model(CompiledConcept... concepts) {
        Map<String, CompiledConcept> byName = new LinkedHashMap<>();
        for (CompiledConcept concept : concepts) {
            byName.put(concept.getName(), concept);
        }
        return new CompiledModel("test", "1.0.0", "1.0.0", byName);
    }

    private static CompiledModel withQueries(CompiledModel base, CompiledQuery... queries) {
        Map<String, CompiledConcept> byName = new LinkedHashMap<>();
        for (CompiledConcept concept : base.getConcepts()) {
            byName.put(concept.getName(), concept);
        }
        return new CompiledModel(
                "test", "1.0.0", "1.0.0", byName,
                List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(queries), List.of(), List.of(), List.of(), List.of());
    }

    // ------------------------------------------------------------------------------------------
    // Reading the emitted artefacts
    // ------------------------------------------------------------------------------------------

    private Path emit(CompiledModel model, DatabaseEngine engine, String name) throws Exception {
        Path outRoot = tempDir.resolve(name);
        new SchemaRealizationEmitter().emit(model, outRoot, plan(engine, name), tempDir.resolve("model.json"));
        return outRoot;
    }

    private static String read(Path outRoot, String relative) throws Exception {
        return Files.readString(outRoot.resolve(relative));
    }

    private static JsonNode manifest(Path outRoot) throws Exception {
        return new ObjectMapper().readTree(Files.readString(
                outRoot.resolve("src/main/resources/npdev/db/schema-realization-manifest.json")));
    }

    private static List<List<String>> manifestIndexColumns(Path outRoot, String table, boolean unique) throws Exception {
        List<List<String>> result = new ArrayList<>();
        for (JsonNode index : manifest(outRoot).path("businessTableIndexes").path(table)) {
            if (index.path("unique").asBoolean() != unique) {
                continue;
            }
            List<String> columns = new ArrayList<>();
            index.path("columns").forEach(column -> columns.add(column.asText()));
            result.add(columns);
        }
        return result;
    }

    /** table -> the column lists of every plain {@code CREATE INDEX} the script runs against it. */
    private static Map<String, Set<List<String>>> ddlIndexes(String sql, Set<String> tables) {
        Map<String, Set<List<String>>> result = new LinkedHashMap<>();
        Matcher matcher = CREATE_INDEX.matcher(sql);
        while (matcher.find()) {
            String table = matcher.group(2);
            if (!tables.contains(table)) {
                continue;
            }
            List<String> columns = Arrays.stream(matcher.group(3).split(",")).map(String::trim).toList();
            result.computeIfAbsent(table, key -> new LinkedHashSet<>()).add(columns);
        }
        return result;
    }

    private static int count(String text, String needle) {
        int count = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) {
            count++;
        }
        return count;
    }

    private GeneratedDatabasePlan plan(DatabaseEngine engine, String name) {
        return new GeneratedDatabasePlan(
                "fk-index-" + name,
                engine,
                engine.storageMode(),
                true,
                false, // externallyProvisioned (STOR-14) -- NPDev provisioned this test's database
                "fk-index-" + name,
                "fk-index-" + name,
                "test",
                tempDir.resolve("data-" + name).toString(),
                "db-instance",
                "",
                "",
                0,
                0,
                "jdbc:h2:mem:fk-index-" + name,
                "org.h2.Driver",
                "sa",
                "",
                "",
                0,
                "",
                "",
                false,
                true,
                new SchemaLifecyclePolicy(
                        SchemaLifecycleStrategy.KEEP_EXISTING_IF_COMPATIBLE,
                        false,
                        "",
                        SchemaLifecyclePolicy.NPDEV_TABLE_SCOPE
                ),
                "test-fingerprint",
                tempDir.resolve("database-" + name + ".json"),
                List.of("test")
        );
    }
}
