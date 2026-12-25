package com.npdev.generator.dbconfig;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Foreign keys and unique fields as SQL Server accepts them; the other engines keep the declared actions. */
final class SchemaRealizationEmitterSqlServerKeysTest {

    private static final String ID = "{ \"name\": \"id\", \"type\": \"uuid\", \"id\": true, \"required\": true }";

    @TempDir
    Path tempDir;

    @Test
    void refusingADeleteIsWrittenTheWayTheEngineSpellsIt() throws Exception {
        CompiledModel model = model(concept("Customer", ID), concept("Order", ID, reference("customer", "Customer", "restrict")));

        String sqlServer = sql(model, DatabaseEngine.SQL_SERVER);
        assertTrue(sqlServer.contains("ON DELETE NO ACTION"), sqlServer);
        assertFalse(sqlServer.contains("RESTRICT"), sqlServer);
        assertTrue(sql(model, DatabaseEngine.POSTGRES).contains("ON DELETE RESTRICT"));
    }

    @Test
    void theSecondWayToOneTableRefusesTheDeleteAndIsReported() throws Exception {
        CompiledModel model = model(concept("Person", ID),
                concept("Trip", ID, reference("driver", "Person", "nullify"), reference("rider", "Person", "nullify")));

        String sqlServer = sql(model, DatabaseEngine.SQL_SERVER);
        assertEquals(1, count(sqlServer, "ON DELETE SET NULL"), sqlServer);
        assertEquals(1, count(sqlServer, "ON DELETE NO ACTION"), sqlServer);
        List<String> notes = ReferentialActions.plan(model, DatabaseEngine.SQL_SERVER).notes();
        assertEquals(1, notes.size(), notes.toString());
        assertTrue(notes.get(0).startsWith("Trip.rider: "), notes.toString());

        assertEquals(2, count(sql(model, DatabaseEngine.POSTGRES), "ON DELETE SET NULL"));
        assertEquals(List.of(), ReferentialActions.plan(model, DatabaseEngine.POSTGRES).notes());
    }

    @Test
    void aTableThatPointsAtItselfRefusesTheDelete() throws Exception {
        CompiledModel model = model(concept("Folder", ID, reference("parent", "Folder", "cascade")));

        String sqlServer = sql(model, DatabaseEngine.SQL_SERVER);
        assertEquals(0, count(sqlServer, "ON DELETE CASCADE"), sqlServer);
        assertEquals(1, count(sqlServer, "ON DELETE NO ACTION"), sqlServer);
    }

    @Test
    void aCascadeGoesFirstAndAPathThatOnlyEmptiesAFieldStopsThere() throws Exception {
        // Company -> Site and Company -> Team empty a field, so a deleted company never reaches Visit.
        CompiledModel model = model(concept("Company", ID),
                concept("Site", ID, reference("company", "Company", "nullify")),
                concept("Team", ID, reference("company", "Company", "nullify")),
                concept("Visit", ID, reference("site", "Site", "cascade"), reference("team", "Team", "cascade")));

        assertEquals(List.of(), ReferentialActions.plan(model, DatabaseEngine.SQL_SERVER).notes());
        assertEquals(2, count(sql(model, DatabaseEngine.SQL_SERVER), "ON DELETE CASCADE"));
    }

    @Test
    void manyRecordsMayLeaveAUniqueFieldEmpty() throws Exception {
        CompiledModel model = model(concept("Product", ID,
                "{ \"name\": \"barcode\", \"type\": \"string\", \"unique\": true, \"maxLength\": 40 }",
                "{ \"name\": \"code\", \"type\": \"string\", \"unique\": true, \"required\": true, \"maxLength\": 40 }"));

        String sqlServer = sql(model, DatabaseEngine.SQL_SERVER);
        assertTrue(sqlServer.contains("(tenant_id, barcode) WHERE barcode IS NOT NULL;"), sqlServer);
        assertTrue(sqlServer.contains("(tenant_id, code);"), sqlServer);
        assertTrue(sql(model, DatabaseEngine.POSTGRES).contains("(tenant_id, barcode);"));
    }

    private static String reference(String name, String target, String onDelete) {
        return "{ \"name\": \"" + name + "\", \"type\": \"reference\", \"reference\": { \"target\": \"" + target
                + "\", \"onDelete\": \"" + onDelete + "\" } }";
    }

    private static String concept(String name, String... fields) {
        return "{ \"name\": \"" + name + "\", \"fields\": [" + String.join(", ", fields) + "] }";
    }

    private CompiledModel model(String... concepts) throws Exception {
        Path file = tempDir.resolve("model.json");
        Files.writeString(file, "{ \"namespace\": \"keys.test\", \"version\": \"1.0\", \"concepts\": ["
                + String.join(", ", concepts) + "] }");
        return new ModelCompiler().compile(new JsonModelParser().parse(file));
    }

    private String sql(CompiledModel model, DatabaseEngine engine) throws Exception {
        Path root = tempDir.resolve("app-" + engine);
        new SchemaRealizationEmitter().emit(model, root, plan(engine), tempDir.resolve("model.json"));
        return Files.readString(root.resolve("src/main/resources/db/schema-realization/V1__npdev_schema_realization.sql"));
    }

    private static int count(String text, String part) {
        return text.split(java.util.regex.Pattern.quote(part), -1).length - 1;
    }

    private GeneratedDatabasePlan plan(DatabaseEngine engine) {
        return new GeneratedDatabasePlan("keys-test", engine, engine.storageMode(), true, false, "keys-test",
                "keys-test", "test", tempDir.resolve("data").toString(), "db-instance", "", "", 0, 0, "jdbc:test",
                "org.h2.Driver", "sa", "", "", 0, "", "", false, true,
                new SchemaLifecyclePolicy(SchemaLifecycleStrategy.KEEP_EXISTING_IF_COMPATIBLE, false, "",
                        SchemaLifecyclePolicy.NPDEV_TABLE_SCOPE),
                "test-fingerprint", tempDir.resolve("database.json"), List.of("test"));
    }
}
