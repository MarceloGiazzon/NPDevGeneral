package com.npdev.generator.dbconfig;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledInvariant;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledReferenceSemantics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SER-G8: the schema-realization manifest carries the model's declared INDEXES (and, for a bonded model,
 * foreign keys) so the runtime can VERIFY that dimension instead of being blind to it — the last gap in
 * the {@code ExternallyManaged} full-shape check (P5.2) and the FK/index deferral the schema-engine
 * rebuild tracked as P0.2.
 *
 * <p>Both are emitted <b>name-lessly</b> (columns + referenced table + uniqueness only): constraint and
 * index names are engine-generated and differ between H2 and Postgres, so the runtime matches by COLUMN
 * SET. Asserting the absence of a name here is part of the contract, not an omission.
 */
final class SchemaRealizationEmitterForeignKeyIndexManifestTest {

    @TempDir
    Path tempDir;

    @Test
    void aDeclaredUniqueInvariantBecomesAUniqueIndexEntryInTheManifest() throws Exception {
        CompiledConcept membership = new CompiledConcept(
                "Membership", "Membership", "memberships",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("orgId", "string", "String", false, true, false),
                        new CompiledField("email", "string", "String", false, true, false)
                ),
                List.of(),
                List.of(new CompiledInvariant(
                        "unique(orgId,email)", "unique", "orgId", null, List.of("orgId", "email")
                ))
        );
        CompiledModel model = new CompiledModel("test", "1.0.0", "1.0.0", Map.of(membership.getName(), membership));

        Path outRoot = tempDir.resolve("app");
        new SchemaRealizationEmitter().emit(model, outRoot, plan(), tempDir.resolve("model.json"));

        JsonNode manifest = readManifest(outRoot);
        JsonNode indexes = manifest.path("businessTableIndexes").path("memberships");
        assertTrue(indexes.isArray() && indexes.size() >= 1,
                "the model's unique invariant must appear in businessTableIndexes: " + manifest.path("businessTableIndexes"));

        JsonNode unique = indexes.get(0);
        assertEquals(true, unique.path("unique").asBoolean(), "a unique invariant emits a UNIQUE index: " + unique);
        assertTrue(unique.path("columns").isArray() && unique.path("columns").size() >= 2,
                "the compound unique must carry both columns: " + unique);
        assertTrue(unique.path("name").isMissingNode(),
                "index entries are name-less by contract (matched by column set): " + unique);
    }

    @Test
    void aModelWithNoBondsAndNoUniquesEmitsTheKeysButNoEntriesForThatTable() throws Exception {
        CompiledConcept widget = new CompiledConcept(
                "Widget", "Widget", "widgets",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("name", "string", "String", false, true, false)
                ),
                List.of(),
                List.of()
        );
        CompiledModel model = new CompiledModel("test", "1.0.0", "1.0.0", Map.of(widget.getName(), widget));

        Path outRoot = tempDir.resolve("app");
        new SchemaRealizationEmitter().emit(model, outRoot, plan(), tempDir.resolve("model.json"));

        JsonNode manifest = readManifest(outRoot);
        // The KEYS must always be present (a manifest consumer can rely on them existing); a table with
        // nothing to declare simply contributes no entry -- NOT an entry with an empty array.
        assertTrue(manifest.has("businessTableForeignKeys"), "manifest must always carry businessTableForeignKeys");
        assertTrue(manifest.has("businessTableIndexes"), "manifest must always carry businessTableIndexes");
        assertTrue(manifest.path("businessTableForeignKeys").path("widgets").isMissingNode(),
                "a bond-free table contributes no FK entry: " + manifest.path("businessTableForeignKeys"));
    }

    /**
     * A many-to-many bond (reference {@code multiple: true}) has NO column on its source table -- its
     * membership lives in a junction table -- so the manifest must not declare a scalar FK or index on a
     * column that does not exist. It did ({@code stock_locations.related_entries}): the runtime diffed it as
     * a missing FK/index on every boot, ExternallyManaged verification refused a correct database, and a
     * manifest-driven table creation hit "column not found". The scalar (N:1) bond on the same table is the
     * positive control: it keeps its FK and index entries.
     */
    @Test
    void aManyToManyBondDeclaresNoScalarForeignKeyOrIndexButItsJunctionTableIsStillRealized() throws Exception {
        CompiledConcept widget = new CompiledConcept(
                "Widget", "Widget", "widgets",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("name", "string", "String", false, true, false)
                ),
                List.of(),
                List.of()
        );
        CompiledReferenceSemantics single = new CompiledReferenceSemantics(
                "Widget", false, null, List.of(), List.of(), null, null, List.of(), null, null);
        CompiledReferenceSemantics many = new CompiledReferenceSemantics(
                "Widget", true, null, List.of(), List.of(), null, null, List.of(), null, null);
        CompiledConcept shelf = new CompiledConcept(
                "Shelf", "Shelf", "shelves",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("mainWidget", "reference", "java.util.UUID", false, false, false,
                                List.of(), "Widget", single, null, null, List.of(), null, null),
                        new CompiledField("relatedWidgets", "reference", "java.util.UUID", false, false, false,
                                List.of(), "Widget", many, null, null, List.of(), null, null)
                ),
                List.of(),
                List.of()
        );
        Map<String, CompiledConcept> concepts = new java.util.LinkedHashMap<>();
        concepts.put(widget.getName(), widget);
        concepts.put(shelf.getName(), shelf);
        CompiledModel model = new CompiledModel("test", "1.0.0", "1.0.0", concepts);

        Path outRoot = tempDir.resolve("app");
        new SchemaRealizationEmitter().emit(model, outRoot, plan(), tempDir.resolve("model.json"));

        JsonNode manifest = readManifest(outRoot);
        JsonNode foreignKeys = manifest.path("businessTableForeignKeys").path("shelves");
        assertEquals(1, foreignKeys.size(), "only the scalar bond declares a FK: " + foreignKeys);
        assertEquals("main_widget", foreignKeys.get(0).path("columns").get(0).asText());

        List<String> indexedColumns = new java.util.ArrayList<>();
        manifest.path("businessTableIndexes").path("shelves")
                .forEach(index -> index.path("columns").forEach(column -> indexedColumns.add(column.asText())));
        assertTrue(indexedColumns.contains("main_widget"), "the scalar bond keeps its index: " + indexedColumns);
        assertTrue(!indexedColumns.contains("related_widgets"),
                "a many-to-many bond has no column to index: " + indexedColumns);

        List<String> columns = new java.util.ArrayList<>();
        manifest.path("businessTableColumns").path("shelves").forEach(column -> columns.add(column.asText()));
        assertTrue(columns.contains("main_widget") && !columns.contains("related_widgets"),
                "the manifest columns and the manifest FKs/indexes must describe the same table: " + columns);

        String v1 = Files.readString(outRoot.resolve("src/main/resources/db/schema-realization/V1__npdev_schema_realization.sql"));
        assertTrue(v1.contains("CREATE TABLE IF NOT EXISTS shelves_related_widgets"),
                "the junction table is realized by the migration SQL: " + v1);
    }

    private static JsonNode readManifest(Path outRoot) throws Exception {
        Path manifestPath = outRoot.resolve("src/main/resources/npdev/db/schema-realization-manifest.json");
        return new ObjectMapper().readTree(Files.readString(manifestPath));
    }

    private GeneratedDatabasePlan plan() {
        return new GeneratedDatabasePlan(
                "fk-index-manifest-test",
                DatabaseEngine.H2_LOCAL,
                DatabaseEngine.H2_LOCAL.storageMode(),
                true,
                false, // externallyProvisioned (STOR-14) -- NPDev provisioned this test's database
                "fk-index-manifest-test",
                "fk-index-manifest-test",
                "test",
                tempDir.resolve("data").toString(),
                "db-instance",
                "",
                "",
                0,
                0,
                "jdbc:h2:mem:fk-index-manifest-test",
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
                tempDir.resolve("database.json"),
                List.of("test")
        );
    }
}
