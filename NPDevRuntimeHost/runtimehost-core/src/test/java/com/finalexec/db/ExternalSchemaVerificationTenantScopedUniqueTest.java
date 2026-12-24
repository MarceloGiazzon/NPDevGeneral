package com.finalexec.db;

import com.finalexec.db.schemastate.DesiredSchema;
import com.finalexec.db.schemastate.DesiredTable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code ExternallyManaged} verification against a database created by NPDev's OWN DDL.
 *
 * <p>The generated {@code schema-realization-manifest.json} declares a unique as its BARE columns plus
 * {@code tenantScoped: true}, and every unique NPDev creates is {@code (tenant_id, cols...)} (the V1/R__
 * DDL and {@link UniqueConstraintPass} both prepend {@code tenant_id}). {@code DesiredSchemaFactory} used
 * to ignore {@code tenantScoped}, so the verification compared the bare set with the live
 * {@code (tenant_id, ...)} one and reported EVERY tenant-scoped unique as "missing unique constraint" on a
 * database NPDev had just built. These tests pin the agreement between the manifest, the DDL and the check.
 */
class ExternalSchemaVerificationTenantScopedUniqueTest {

    private static final String WIDGETS = "CREATE TABLE widgets (id BIGINT PRIMARY KEY, "
            + "tenant_id VARCHAR(120) NOT NULL DEFAULT 'default', email VARCHAR(100), "
            + "sku VARCHAR(40), batch VARCHAR(40), status VARCHAR(20))";

    private static final List<String> COLUMNS = List.of("id", "tenant_id", "email", "sku", "batch", "status");
    private static final Map<String, String> TYPES = Map.of(
            "id", "BIGINT", "tenant_id", "VARCHAR(120)", "email", "VARCHAR(100)",
            "sku", "VARCHAR(40)", "batch", "VARCHAR(40)", "status", "VARCHAR(20)");

    private DataSource dataSource;

    @BeforeEach
    void setUp() {
        dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + getClass().getSimpleName() + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
    }

    @AfterEach
    void tearDown() throws SQLException {
        execute("DROP ALL OBJECTS");
    }

    @Test
    void uniquesCreatedByUniqueConstraintPassVerifyCleanly() throws SQLException {
        execute(WIDGETS);
        SchemaLifecycleExecutor.SchemaManifest manifest = manifest(
                List.of(unique("ux_widgets_email", List.of("email"), true),
                        unique("uq_widgets_sku_batch", List.of("sku", "batch"), true)),
                List.of());

        // The runtime's own pass applies exactly what the manifest declares: ADD CONSTRAINT ... UNIQUE (tenant_id, ...).
        UniqueConstraintPass.applyUniqueConstraints(dataSource, manifest);

        assertEquals(List.of(), ExternalSchemaVerification.findExternalSchemaIncompatibilities(dataSource, manifest));
    }

    @Test
    void uniquesAndIndexesCreatedByTheGeneratedDdlVerifyCleanly() throws SQLException {
        // The statements SchemaRealizationEmitter writes: a per-field unique INDEX, a compound unique
        // CONSTRAINT, and a tenant-composite secondary index -- every one led by tenant_id.
        execute(WIDGETS);
        execute("CREATE UNIQUE INDEX ux_widgets_email ON widgets (tenant_id, email)");
        execute("ALTER TABLE widgets ADD CONSTRAINT uq_widgets_sku_batch UNIQUE (tenant_id, sku, batch)");
        execute("CREATE INDEX idx_widgets_status ON widgets (tenant_id, status)");
        // ...and the declarations the generator now writes for them: bare unique columns + tenantScoped,
        // index lists that carry the leading tenant_id exactly as the DDL does.
        SchemaLifecycleExecutor.SchemaManifest manifest = manifest(
                List.of(unique("ux_widgets_email", List.of("email"), true),
                        unique("uq_widgets_sku_batch", List.of("sku", "batch"), true)),
                List.of(new SchemaLifecycleExecutor.IndexDecl(List.of("tenant_id", "email"), true),
                        new SchemaLifecycleExecutor.IndexDecl(List.of("tenant_id", "sku", "batch"), true),
                        new SchemaLifecycleExecutor.IndexDecl(List.of("tenant_id", "status"), false)));

        assertEquals(List.of(), ExternalSchemaVerification.findExternalSchemaIncompatibilities(dataSource, manifest));
    }

    @Test
    void aTenantScopedUniqueTheLiveSchemaLacksIsStillReportedWithItsRealColumns() throws SQLException {
        execute(WIDGETS);
        SchemaLifecycleExecutor.SchemaManifest manifest = manifest(
                List.of(unique("ux_widgets_email", List.of("email"), true)), List.of());

        List<String> problems = ExternalSchemaVerification.findExternalSchemaIncompatibilities(dataSource, manifest);

        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("missing unique constraint on [tenant_id, email]"), problems.get(0));
    }

    @Test
    void aWiderLiveUniqueDoesNotSatisfyIt() throws SQLException {
        execute(WIDGETS);
        // (tenant_id, email, sku) is weaker than (tenant_id, email): two rows may share the email.
        execute("CREATE UNIQUE INDEX ux_widgets_wider ON widgets (tenant_id, email, sku)");
        SchemaLifecycleExecutor.SchemaManifest manifest = manifest(
                List.of(unique("ux_widgets_email", List.of("email"), true)), List.of());

        List<String> problems = ExternalSchemaVerification.findExternalSchemaIncompatibilities(dataSource, manifest);

        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("missing unique constraint on [tenant_id, email]"), problems.get(0));
    }

    @Test
    void aStricterGlobalUniqueSatisfiesATenantScopedDeclaration() throws SQLException {
        // An externally managed schema may be STRICTER than the model: UNIQUE (email) across the whole
        // database already guarantees uniqueness per tenant. It satisfied the bare declaration before
        // tenantScoped was honoured, and it must keep doing so.
        execute(WIDGETS);
        execute("ALTER TABLE widgets ADD CONSTRAINT uq_widgets_email_global UNIQUE (email)");
        // The generator declares BOTH: the unique constraint and the physical index, (tenant_id, email).
        SchemaLifecycleExecutor.SchemaManifest manifest = manifest(
                List.of(unique("ux_widgets_email", List.of("email"), true)),
                List.of(new SchemaLifecycleExecutor.IndexDecl(List.of("tenant_id", "email"), true)));

        assertEquals(List.of(), ExternalSchemaVerification.findExternalSchemaIncompatibilities(dataSource, manifest));
    }

    @Test
    void anIndexWithoutTheLeadingTenantIdSatisfiesADeclaredTenantIndex() throws SQLException {
        // A schema built by hand: the plain indexes carry the model's columns, not NPDev's tenant_id lead.
        execute(WIDGETS);
        execute("CREATE INDEX idx_widgets_status ON widgets (status)");
        execute("CREATE INDEX idx_widgets_sku_batch ON widgets (sku, batch)");
        SchemaLifecycleExecutor.SchemaManifest manifest = manifest(List.of(),
                List.of(new SchemaLifecycleExecutor.IndexDecl(List.of("tenant_id", "status"), false),
                        new SchemaLifecycleExecutor.IndexDecl(List.of("tenant_id", "sku", "batch"), false)));

        assertEquals(List.of(), ExternalSchemaVerification.findExternalSchemaIncompatibilities(dataSource, manifest));
    }

    @Test
    void aPlainIndexDoesNotSatisfyAUniqueDeclaration() throws SQLException {
        execute(WIDGETS);
        execute("CREATE INDEX idx_widgets_email ON widgets (email)");
        SchemaLifecycleExecutor.SchemaManifest manifest = manifest(
                List.of(unique("ux_widgets_email", List.of("email"), true)),
                List.of(new SchemaLifecycleExecutor.IndexDecl(List.of("tenant_id", "email"), true)));

        List<String> problems = ExternalSchemaVerification.findExternalSchemaIncompatibilities(dataSource, manifest);

        assertEquals(2, problems.size(), problems.toString());
        assertTrue(problems.get(1).contains("missing unique index on [tenant_id, email]"), problems.get(1));
    }

    @Test
    void anIndexOnOtherColumnsDoesNotSatisfyADeclaredTenantIndex() throws SQLException {
        execute(WIDGETS);
        execute("CREATE INDEX idx_widgets_tenant ON widgets (tenant_id)");
        execute("CREATE INDEX idx_widgets_sku ON widgets (sku)");
        SchemaLifecycleExecutor.SchemaManifest manifest = manifest(List.of(),
                List.of(new SchemaLifecycleExecutor.IndexDecl(List.of("tenant_id", "status"), false)));

        List<String> problems = ExternalSchemaVerification.findExternalSchemaIncompatibilities(dataSource, manifest);

        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("missing index on [tenant_id, status]"), problems.get(0));
    }

    @Test
    void aGlobalUniqueKeepsItsBareColumns() throws SQLException {
        execute(WIDGETS);
        execute("ALTER TABLE widgets ADD CONSTRAINT uq_widgets_email_global UNIQUE (email)");
        SchemaLifecycleExecutor.SchemaManifest globalDeclared = manifest(
                List.of(unique("uq_widgets_email", List.of("email"), false)), List.of());

        DesiredTable desired = DesiredSchemaFactory.fromManifest(globalDeclared).tables().get("widgets");
        assertEquals(List.of("email"), desired.uniques().get(0).columns(), "a global unique is NOT prefixed");
        assertEquals(List.of(), ExternalSchemaVerification.findExternalSchemaIncompatibilities(dataSource, globalDeclared));

        // The reverse: a per-tenant unique does not enforce a GLOBAL one, so it must not satisfy it.
        execute("ALTER TABLE widgets DROP CONSTRAINT uq_widgets_email_global");
        execute("ALTER TABLE widgets ADD CONSTRAINT uq_widgets_email_tenant UNIQUE (tenant_id, email)");
        List<String> problems = ExternalSchemaVerification.findExternalSchemaIncompatibilities(dataSource, globalDeclared);
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("missing unique constraint on [email]"), problems.get(0));
    }

    @Test
    void desiredSchemaPrefixesTenantIdOnlyForTenantScopedUniques() {
        SchemaLifecycleExecutor.SchemaManifest manifest = manifest(
                List.of(unique("ux_widgets_email", List.of("email"), true),
                        unique("uq_widgets_sku_batch", List.of("SKU", "Batch"), true),
                        unique("uq_widgets_status", List.of("status"), false)),
                List.of());

        DesiredTable widgets = DesiredSchemaFactory.fromManifest(manifest).tables().get("widgets");

        assertEquals(List.of("tenant_id", "email"), widgets.uniques().get(0).columns());
        assertEquals(List.of("tenant_id", "sku", "batch"), widgets.uniques().get(1).columns(),
                "tenant_id leads, the declared order is kept, names are lower-cased");
        assertEquals(List.of("status"), widgets.uniques().get(2).columns());
    }

    @Test
    void snapshotsRoundTripTheTenantComposedUniqueAndStillReadAnOlderBareOne() {
        DesiredSchema desired = DesiredSchemaFactory.fromManifest(manifest(
                List.of(unique("ux_widgets_email", List.of("email"), true)), List.of()));

        String json = SchemaSnapshotStore.toJson(desired);
        assertTrue(json.contains("\"uniques\":[[\"tenant_id\",\"email\"]]"), json);
        assertEquals(List.of("tenant_id", "email"),
                SchemaSnapshotStore.fromJson(json).tables().get("widgets").uniques().get(0).columns());

        // A snapshot written before this change holds the bare list; it still parses as written (nothing
        // diffs a stored snapshot's uniques against a freshly built desired schema).
        String legacy = "{\"tables\":{\"widgets\":{\"name\":\"widgets\",\"columns\":{},"
                + "\"uniques\":[[\"email\"]],\"foreignKeys\":[],\"indexes\":[]}}}";
        assertFalse(SchemaSnapshotStore.fromJson(legacy).tables().get("widgets").uniques().isEmpty());
        assertEquals(List.of("email"),
                SchemaSnapshotStore.fromJson(legacy).tables().get("widgets").uniques().get(0).columns());
    }

    @Test
    void aBareForeignKeyToTheAnchorSatisfiesATenantScopedBond() throws SQLException {
        createCustomersWithANaturalKey();
        SchemaLifecycleExecutor.SchemaManifest manifest = bondManifest();

        assertEquals(1, ExternalSchemaVerification.findExternalSchemaIncompatibilities(dataSource, manifest).size(),
                "control: no foreign key at all is still refused");

        execute("ALTER TABLE widgets ADD CONSTRAINT fk_widgets_sku FOREIGN KEY (sku) REFERENCES customers (code)");

        assertEquals(List.of(), ExternalSchemaVerification.findExternalSchemaIncompatibilities(dataSource, manifest));
    }

    @Test
    void aBareForeignKeyToAnotherColumnDoesNotSatisfyATenantScopedBond() throws SQLException {
        createCustomersWithANaturalKey();
        // The right column and the right table, but not the anchor the model bonds to.
        execute("ALTER TABLE widgets ADD CONSTRAINT fk_widgets_sku FOREIGN KEY (sku) REFERENCES customers (other_code)");

        assertEquals(1, ExternalSchemaVerification
                .findExternalSchemaIncompatibilities(dataSource, bondManifest()).size());
    }

    private void createCustomersWithANaturalKey() throws SQLException {
        execute("CREATE TABLE customers (id BIGINT PRIMARY KEY, tenant_id VARCHAR(120) NOT NULL, "
                + "code VARCHAR(40) NOT NULL UNIQUE, other_code VARCHAR(40) NOT NULL UNIQUE)");
        execute(WIDGETS);
    }

    /** widgets.sku bonded to customers.code, declared as NPDev's own DDL creates it: tenant_id on both sides. */
    private static SchemaLifecycleExecutor.SchemaManifest bondManifest() {
        return new SchemaLifecycleExecutor.SchemaManifest(
                "H2Local", "jdbc", true, "sha256:foreign-key-bond-test",
                List.of(), List.of("widgets"),
                Map.of("widgets", COLUMNS), Map.of(), Map.of("widgets", TYPES),
                Map.of(), Map.of(), false,
                "KeepExistingIfCompatible", "NpdevOwnedTablesOnly", "", "",
                Map.of(), Map.of(), Map.of(), Map.of(),
                List.of(), "ExternallyManaged",
                Map.of("widgets", List.of(new SchemaLifecycleExecutor.ForeignKeyDecl(
                        List.of("tenant_id", "sku"), "customers", List.of("tenant_id", "code")))),
                Map.of());
    }

    private static SchemaLifecycleExecutor.UniqueConstraintDecl unique(String name, List<String> columns, boolean tenantScoped) {
        return new SchemaLifecycleExecutor.UniqueConstraintDecl(name, columns, tenantScoped);
    }

    private static SchemaLifecycleExecutor.SchemaManifest manifest(
            List<SchemaLifecycleExecutor.UniqueConstraintDecl> uniques,
            List<SchemaLifecycleExecutor.IndexDecl> indexes) {
        return new SchemaLifecycleExecutor.SchemaManifest(
                "H2Local", "jdbc", true, "sha256:tenant-scoped-unique-test",
                List.of(), List.of("widgets"),
                Map.of("widgets", COLUMNS), Map.of(), Map.of("widgets", TYPES),
                Map.of(), Map.of(), false,
                "KeepExistingIfCompatible", "NpdevOwnedTablesOnly", "", "",
                Map.of(), Map.of(), Map.of(), Map.of("widgets", uniques),
                List.of(), "ExternallyManaged",
                Map.of(), Map.of("widgets", indexes));
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
