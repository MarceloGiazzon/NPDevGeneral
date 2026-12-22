package com.npdev.generator.dbconfig;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledIndex;
import com.npdev.dsl.v1.compiled.CompiledInvariant;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledQuery;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The manifest's {@code businessTableIndexes} must describe the index the DDL actually creates --
 * same columns, same ORDER ({@code ConstraintSurplusClassifier} matches by order). Every author
 * {@code indexes[]} entry and every unique kind is created as {@code (tenant_id, cols...)}, but the
 * manifest used to declare them as bare {@code [cols...]}: REG-145's mismatch, fixed for the implicit
 * indexes and left behind for these two families.
 *
 * <p>There is no "non-tenant" business concept to test against: {@code appendBusinessTableShape} gives
 * EVERY business table a {@code tenant_id} column, and no index DDL leaves it out. The tests below
 * check that premise (the manifest lists {@code tenant_id} as a column of each concept) and cover a
 * plain concept and a soft-delete concept. A soft-delete concept's UNIQUE fields/indexes are the one
 * place the manifest deliberately stays silent (R5.4: their physical shape depends on the engine), so
 * that concept is compared on its non-unique indexes only.
 *
 * <p>{@code businessTableUniqueConstraints} is NOT changed and is pinned here too: bare columns plus
 * {@code tenantScoped: true}, which is the contract the runtime's {@code UniqueConstraintPass} reads.
 */
final class SchemaRealizationEmitterAuthorIndexManifestTest {

    private static final String V1 = "src/main/resources/db/schema-realization/V1__npdev_schema_realization.sql";
    private static final String R = "src/main/resources/db/schema-realization/R__npdev_schema_additive_columns.sql";

    private static final Pattern CREATE_INDEX = Pattern.compile(
            "CREATE (UNIQUE )?INDEX (?:IF NOT EXISTS )?(\\w+) ON (\\w+) \\(([^)]*)\\)");
    private static final Pattern ADD_UNIQUE = Pattern.compile(
            "ALTER TABLE (\\w+)\\s+ADD CONSTRAINT (?:IF NOT EXISTS )?(\\w+) UNIQUE \\(([^)]*)\\)");

    private static final List<DatabaseEngine> ENGINES = List.of(
            DatabaseEngine.H2_LOCAL, DatabaseEngine.POSTGRES, DatabaseEngine.MYSQL, DatabaseEngine.SQL_SERVER);

    @TempDir
    Path tempDir;

    @Test
    void theManifestDeclaresAuthorIndexesAndEveryUniqueKindExactlyAsTheDdlCreatesThemOnEveryEngine() throws Exception {
        for (DatabaseEngine engine : ENGINES) {
            Path out = emit(shipmentModel(), engine, "plain-" + engine.name());

            Set<String> declared = manifestIndexes(out, "shipments", true, true);
            // The contract by hand, so a change to BOTH sides cannot pass by agreeing with itself.
            assertEquals(Set.of(
                            // single unique field (ux_)
                            "U:tenant_id,code",
                            // compound unique invariant (uq_)
                            "U:tenant_id,carrier,tracking_code",
                            // author unique index (uqx_)
                            "U:tenant_id,tracking_code",
                            // LNCH-6 implicit secondary index on the queried field, which the author
                            // index "dup" repeats column for column (declared once)
                            "N:tenant_id,warehouse_id",
                            // author multi-column plain index (idxx_)
                            "N:tenant_id,carrier,warehouse_id"),
                    declared, engine + ": " + declared);

            // And the DDL, parsed back out of both migrations, creates exactly those.
            assertEquals(declared, ddlIndexes(read(out, V1), "shipments"), engine + " V1");
            assertEquals(declared, ddlIndexes(read(out, R), "shipments"), engine + " R__");
        }
    }

    @Test
    void aSoftDeleteConceptsAuthorIndexIsDeclaredTenantCompositeAndItsUniquesStayUndeclared() throws Exception {
        for (DatabaseEngine engine : ENGINES) {
            Path out = emit(ledgerModel(), engine, "soft-" + engine.name());

            Set<String> declared = manifestIndexes(out, "ledgers", true, true);
            // R5.4: no unique entry for a soft-delete concept; the non-unique author index is real
            // and plain on every engine, so it is declared with its tenant_id.
            assertEquals(Set.of("N:tenant_id,kind,amount"), declared, engine + ": " + declared);
            assertEquals(declared, ddlIndexes(read(out, V1), "ledgers", false), engine + " V1");
            assertEquals(declared, ddlIndexes(read(out, R), "ledgers", false), engine + " R__");
        }
    }

    @Test
    void everyBusinessTableCarriesTenantIdSoThereIsNoNonTenantIndexShapeToDeclare() throws Exception {
        Path out = emit(shipmentModel(), DatabaseEngine.POSTGRES, "premise");
        JsonNode manifest = manifest(out);
        for (String table : List.of("shipments")) {
            boolean hasTenantColumn = false;
            for (JsonNode column : manifest.path("businessTableColumns").path(table)) {
                hasTenantColumn |= "tenant_id".equals(column.asText());
            }
            assertTrue(hasTenantColumn, table + " must list tenant_id: " + manifest.path("businessTableColumns").path(table));
            for (JsonNode index : manifest.path("businessTableIndexes").path(table)) {
                assertEquals("tenant_id", index.path("columns").get(0).asText(),
                        "an index over a tenant-scoped table leads with tenant_id: " + index);
            }
        }
    }

    @Test
    void theUniqueConstraintContractStaysBareColumnsPlusTenantScoped() throws Exception {
        Path out = emit(shipmentModel(), DatabaseEngine.POSTGRES, "contract");
        Set<String> constraints = new LinkedHashSet<>();
        for (JsonNode decl : manifest(out).path("businessTableUniqueConstraints").path("shipments")) {
            List<String> columns = Arrays.stream(decl.path("columns").toString()
                    .replaceAll("[\\[\\]\"]", "").split(",")).toList();
            constraints.add(decl.path("tenantScoped").asBoolean() + ":" + String.join(",", columns));
        }
        // UniqueConstraintPass prepends tenant_id itself when tenantScoped is true: these stay bare.
        assertEquals(Set.of("true:code", "true:carrier,tracking_code", "true:tracking_code"), constraints);
    }

    // ------------------------------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------------------------------

    private static CompiledModel shipmentModel() {
        CompiledConcept shipment = new CompiledConcept(
                "Shipment", "Shipment", "shipments",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("carrier", "string", "String", false, true, false),
                        new CompiledField("trackingCode", "string", "String", false, true, false),
                        new CompiledField("warehouseId", "string", "String", false, true, false),
                        new CompiledField("code", "string", "String", false, true, true)),
                List.of(),
                List.of(new CompiledInvariant(
                        "unique(carrier,trackingCode)", "unique", "carrier", null, List.of("carrier", "trackingCode"))),
                null, null, null, null,
                List.of(
                        new CompiledIndex(null, List.of("carrier", "warehouseId"), false),
                        new CompiledIndex("ux_shipment_tracking", List.of("trackingCode"), true),
                        // Same columns as the implicit index the query below creates.
                        new CompiledIndex("dup", List.of("warehouseId"), false)));
        CompiledQuery byWarehouse = new CompiledQuery(
                "byWarehouse", "Shipment", "warehouseId == 'x'", List.of(),
                null, List.of(), List.of(), Map.of(), List.of(), List.of(), null);
        return model(List.of(shipment), byWarehouse);
    }

    private static CompiledModel ledgerModel() {
        CompiledConcept ledger = new CompiledConcept(
                "Ledger", "Ledger", "ledgers",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("kind", "string", "String", false, true, false),
                        new CompiledField("amount", "int", "Integer", false, true, false)),
                List.of(), List.of(), null, null, null, null,
                List.of(new CompiledIndex("by_kind_amount", List.of("kind", "amount"), false)),
                null, null, null, null, true);
        return model(List.of(ledger));
    }

    private static CompiledModel model(List<CompiledConcept> concepts, CompiledQuery... queries) {
        Map<String, CompiledConcept> byName = new LinkedHashMap<>();
        for (CompiledConcept concept : concepts) {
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

    /** "U:a,b" / "N:a,b" for every entry the manifest declares for {@code table}. */
    private static Set<String> manifestIndexes(Path outRoot, String table, boolean unique, boolean plain) throws Exception {
        Set<String> result = new LinkedHashSet<>();
        for (JsonNode index : manifest(outRoot).path("businessTableIndexes").path(table)) {
            boolean isUnique = index.path("unique").asBoolean();
            if ((isUnique && !unique) || (!isUnique && !plain)) {
                continue;
            }
            StringBuilder columns = new StringBuilder();
            for (JsonNode column : index.path("columns")) {
                columns.append(columns.length() == 0 ? "" : ",").append(column.asText());
            }
            result.add((isUnique ? "U:" : "N:") + columns);
        }
        return result;
    }

    private static Set<String> ddlIndexes(String sql, String table) {
        return ddlIndexes(sql, table, true);
    }

    /** Every index {@code table} gets in the script: plain, unique index and UNIQUE constraint alike. */
    private static Set<String> ddlIndexes(String sql, String table, boolean includeUnique) {
        Set<String> result = new LinkedHashSet<>();
        Matcher index = CREATE_INDEX.matcher(sql);
        while (index.find()) {
            if (!index.group(3).equals(table)) {
                continue;
            }
            boolean unique = index.group(1) != null;
            if (unique && !includeUnique) {
                continue;
            }
            result.add((unique ? "U:" : "N:") + columns(index.group(4)));
        }
        if (includeUnique) {
            Matcher constraint = ADD_UNIQUE.matcher(sql);
            while (constraint.find()) {
                if (constraint.group(1).equals(table)) {
                    result.add("U:" + columns(constraint.group(3)));
                }
            }
        }
        return result;
    }

    private static String columns(String list) {
        return String.join(",", Arrays.stream(list.split(",")).map(String::trim).toList());
    }

    private GeneratedDatabasePlan plan(DatabaseEngine engine, String name) {
        return new GeneratedDatabasePlan(
                "author-index-" + name,
                engine,
                engine.storageMode(),
                true,
                false, // externallyProvisioned (STOR-14) -- NPDev provisioned this test's database
                "author-index-" + name,
                "author-index-" + name,
                "test",
                tempDir.resolve("data-" + name).toString(),
                "db-instance",
                "",
                "",
                0,
                0,
                "jdbc:h2:mem:author-index-" + name,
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
