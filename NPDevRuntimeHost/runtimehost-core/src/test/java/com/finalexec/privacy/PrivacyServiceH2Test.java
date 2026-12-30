package com.finalexec.privacy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.collab.AttachmentRef;
import com.finalexec.collab.JdbcRecordCommentStore;
import com.finalexec.collab.RecordComment;
import com.finalexec.collab.RecordCommentStore;
import com.finalexec.config.DefaultTenant;
import com.finalexec.config.ModelHolder;
import com.finalexec.db.JdbcBusinessConceptStore;
import com.finalexec.notify.JdbcNotificationStore;
import com.finalexec.notify.NotificationStore;
import com.finalexec.testsupport.ProofDatabase;
import com.npdev.adapters.audit.jdbc.JdbcAuditLogStore;
import com.npdev.adapters.filestore.inproc.FileSystemFileStoreAdapter;
import com.npdev.adapters.webhook.http.WebhookDeliveryRecordStore;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.SqlTypeSupport;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.parser.ModelSourceResolver;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.audit.AuditRecord;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.dbschema.InternalColumnDefinition;
import com.npdev.kernel.dbschema.InternalIndexDefinition;
import com.npdev.kernel.dbschema.InternalTableDefinition;
import com.npdev.kernel.dbschema.NpdevInternalTables;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.ports.FileHandle;
import com.npdev.kernel.ports.FileStoreContract;
import com.npdev.kernel.storage.sql.SqlDialect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Anonymises one person on real JDBC stores and then reads every column of every table, the file store and the import
 * results looking for any of their values. A second person's rows must not move.
 *
 * <p>Runs on H2 by default and, through {@link ProofDatabase}, on the server engine CI points it at.</p>
 */
class PrivacyServiceH2Test {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TENANT = "dev";
    /** Past the 64 KB a MySQL TEXT column holds, so a long stored document is rewritten whole or not at all. */
    private static final int LONG_TEXT = 70_000;
    /** A real moment: MySQL refuses a TIMESTAMP near 1970. */
    private static final long SEEDED_AT = 1_700_000_000_000L;

    // accented: a column or a driver that loses them would leave a half-name the sweep cannot see
    private static final String NAME = "Marisól Canárywood";
    private static final String OLD_NAME = "Olympia Formerly";
    private static final String CPF = "529.982.247-25";
    private static final String EMAIL = "marisol.canary@example.test";
    private static final String USERNAME = "marisol.canary";
    private static final String BIRTH = "1981-03-07";
    private static final String PHOTO = "marisol-canary-face.png";
    private static final String SCAN = "marisol-canary-scan.pdf";
    private static final String NOTE = "Allergic canary remark";
    private static final String AGENT = "CanaryBrowser/9.9 erase-me";
    private static final String ADDRESS = "203.0.113.77";
    private static final String SUBJECT = "google-canary-subject-42";

    private static final List<String> CANARIES = List.of(NAME, NAME.toUpperCase(Locale.ROOT), OLD_NAME, CPF, EMAIL,
            USERNAME, BIRTH, PHOTO, SCAN, NOTE, AGENT, ADDRESS, SUBJECT);

    private static final ExecutionContext ADMIN =
            new ExecutionContext(TENANT, "boss.admin", Map.of(), Set.of("ADMIN"));

    @TempDir
    Path temp;

    private ProofDatabase proof;
    private DataSource dataSource;
    private CompiledModel model;
    private JdbcBusinessConceptStore store;
    private FileStoreContract files;
    private RecordCommentStore comments;
    private NotificationStore notifications;
    private AuditLogStore audit;
    private PrivacyService privacy;

    private final String person = UUID.randomUUID().toString();
    private final String other = UUID.randomUUID().toString();
    private final String login = UUID.randomUUID().toString();
    private final String boss = UUID.randomUUID().toString();
    private final String visit = UUID.randomUUID().toString();
    private final String trashedVisit = UUID.randomUUID().toString();
    private final String otherVisit = UUID.randomUUID().toString();
    private final String invoice = UUID.randomUUID().toString();
    private FileHandle photo;
    private FileHandle scan;

    @BeforeEach
    void setUp() throws Exception {
        model = compile();
        proof = ProofDatabase.open();
        dataSource = proof.dataSource();
        createSchema();
        store = new JdbcBusinessConceptStore(dataSource, model);
        files = new FileSystemFileStoreAdapter(temp.resolve("files"));
        comments = new JdbcRecordCommentStore(dataSource);
        notifications = new JdbcNotificationStore(dataSource);
        audit = new JdbcAuditLogStore(dataSource, JSON, proof.dialect());
        privacy = service();
        seedRecords();
        seedPlatform();
        seedImportRun();
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (proof != null) {
            proof.close();
        }
    }

    private PrivacyService service() {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("store", store);
        beans.addBean("dataSource", dataSource);
        beans.addBean("transactions", new DataSourceTransactionManager(dataSource));
        beans.addBean("files", files);
        beans.addBean("comments", comments);
        beans.addBean("audit", audit);
        return new PrivacyService(beans.getBeanProvider(ConceptStore.class), new ModelHolder(model),
                beans.getBeanProvider(DataSource.class), beans.getBeanProvider(PlatformTransactionManager.class),
                beans.getBeanProvider(FileStoreContract.class), beans.getBeanProvider(RecordCommentStore.class),
                beans.getBeanProvider(AuditLogStore.class), JSON,
                temp.resolve("imports").toString(), temp.resolve("privacy").toString());
    }

    @Test
    void thePreviewNamesWhatWouldChangeAndWritesNothing() throws Exception {
        Map<String, List<String>> before = dump();

        Map<String, Object> preview = privacy.preview(ADMIN, "Person", person);

        assertEquals(before, dump(), "a preview must not write");
        String text = JSON.writeValueAsString(preview);
        assertTrue(text.contains("\"linkedBy\":\"reference\""), text);
        assertTrue(text.contains("{\"concept\":\"Visit\",\"live\":1,\"trashed\":1}"), text);
        assertTrue(text.contains("\"fields\":[\"city\"]"), "the unmarked text field is named: " + text);
        assertEquals(2, preview.get("files"), "the photo and the comment's attachment");
        assertEquals(1, preview.get("waitingFlows"));
    }

    @Test
    void noValueOfThePersonIsLeftAnywhere() throws Exception {
        Set<String> seeded = found();
        assertEquals(new LinkedHashSet<>(CANARIES), seeded, "the sweep must be able to see every canary it looks for");
        List<String> othersBefore = rowsHolding(dump(), other);
        long invoicesBefore = count("SELECT SUM(amount) FROM invoices");

        Map<String, Object> receipt = privacy.anonymise(ADMIN, "Person", person, List.of(login));

        assertEquals(Set.of(), found(), "values left behind");
        assertEquals(othersBefore, rowsHolding(dump(), other), "the other person's rows must not change");
        assertEquals(invoicesBefore, count("SELECT SUM(amount) FROM invoices"));
        assertEquals(2, count("SELECT COUNT(*) FROM persons"));
        assertEquals(3, count("SELECT COUNT(*) FROM visits"));
        assertEquals(1, count("SELECT COUNT(*) FROM invoices"));
        assertEquals(1, receipt.get("loginsRemoved"));
        assertEquals(2, receipt.get("filesDeleted"));
        assertEquals(0, receipt.get("failedFiles"));
        assertFalse(files.exists(photo));
        assertFalse(files.exists(scan));

        ConceptRecord after = store.findById(TENANT, "Person", person).orElseThrow();
        String marker = String.valueOf(after.data().get("name"));
        assertTrue(marker.startsWith("removed-"), marker);
        assertEquals(marker.toUpperCase(Locale.ROOT), after.data().get("greeting"), "the derived value is recomputed");
        assertEquals("Recife", after.data().get("city"), "an unmarked field stays");
        assertTrue(store.findDeletedById(TENANT, "Visit", trashedVisit).isPresent(), "a trashed record stays trashed");

        assertEquals(0, count("SELECT COUNT(*) FROM " + table("identity::Credential")));
        assertEquals(0, count("SELECT COUNT(*) FROM npdev_oauth_refresh_token"));
        assertEquals(0, count("SELECT COUNT(*) FROM npdev_push_subscription"));
        assertEquals(0, count("SELECT COUNT(*) FROM npdev_agent_pending_action"));
        assertEquals(1, count("SELECT COUNT(*) FROM npdev_api_credential WHERE status = 'REVOKED'"));
        // what the login wrote about other things stays, under the marker
        assertEquals(1, count("SELECT COUNT(*) FROM npdev_record_comment WHERE comment_id = 'm-3'"
                + " AND author LIKE 'removed-%' AND body = 'Sent by post'"));
        assertTrue(Files.readString(temp.resolve("privacy/erasures.jsonl")).contains(person));
        // the long document came back whole, and the JSON column still holds JSON of the same shape
        assertTrue(one("SELECT payload_json FROM npdev_event_store WHERE event_id = 'e-1'").length() > LONG_TEXT);
        JsonNode sent = JSON.readTree(one("SELECT payload FROM npdev_webhook_delivery WHERE id = 'w-1'"));
        assertTrue(sent.isObject() && person.equals(sent.path("id").asText()), "w-1 is still the record's document");
        JsonNode note = JSON.readTree(one("SELECT payload FROM npdev_webhook_delivery WHERE id = 'w-2'"));
        assertTrue(note.isTextual() && note.asText().equals("Hello [removed]"), "w-2 is still a JSON string: " + note);
    }

    @Test
    void aSecondRunChangesNothing() throws Exception {
        privacy.anonymise(ADMIN, "Person", person, List.of(login));
        Map<String, List<String>> first = dump();

        privacy.anonymise(ADMIN, "Person", person, List.of(login));

        Map<String, List<String>> second = dump();
        second.get("NPDEV_AUDIT_LOG").removeIf(row -> row.contains("privacy.anonymise"));
        first.get("NPDEV_AUDIT_LOG").removeIf(row -> row.contains("privacy.anonymise"));
        assertEquals(first, second);
    }

    @Test
    void aFormOpenSinceBeforeCannotWriteTheNameBack() {
        ConceptRecord open = store.findById(TENANT, "Person", person).orElseThrow();

        privacy.anonymise(ADMIN, "Person", person, List.of(login));

        assertThrows(RuntimeException.class, () -> store.save(open));
        ConceptRecord now = store.findById(TENANT, "Person", person).orElseThrow();
        assertTrue(String.valueOf(now.data().get("name")).startsWith("removed-"));
        // a form carries `version`, not row_version: without this the generated update accepts the old values
        assertTrue(((Number) now.data().get("version")).longValue() > ((Number) open.data().get("version")).longValue(),
                "the version a form sends back must be stale");
    }

    @Test
    void twoAnonymisedPeopleDoNotCollideOnAUniqueField() {
        privacy.anonymise(ADMIN, "Person", person, List.of(login));
        privacy.anonymise(ADMIN, "Person", other, List.of());

        String first = String.valueOf(store.findById(TENANT, "Person", person).orElseThrow().data().get("cpf"));
        String second = String.valueOf(store.findById(TENANT, "Person", other).orElseThrow().data().get("cpf"));
        assertTrue(first.startsWith("removed-") && second.startsWith("removed-") && !first.equals(second),
                first + " " + second);
    }

    @Test
    void anAdministratorWhoDoesNotOwnTheAppLeavesTheAppWideLogsAlone() throws Exception {
        insert("npdev_pack_install_intent", "intent_id", "i-1", "alias", "crm", "requested_at_ms", 1L,
                "requested_by", USERNAME, "config_written", "true");
        new DefaultTenant("owner-tenant");
        try {
            privacy.anonymise(ADMIN, "Person", person, List.of(login));
        } finally {
            new DefaultTenant(DefaultTenant.FALLBACK);
        }

        assertTrue(dump().get("NPDEV_PACK_INSTALL_INTENT").get(0).contains(USERNAME));
    }

    @Test
    void aFailureLeavesTheRecordsAsTheyWere() throws Exception {
        // a column only the credential clean-up touches: the run fails after the records and logins were written
        execute("ALTER TABLE npdev_api_credential DROP COLUMN status");

        assertThrows(RuntimeException.class, () -> privacy.anonymise(ADMIN, "Person", person, List.of(login)));

        assertEquals(NAME, store.findById(TENANT, "Person", person).orElseThrow().data().get("name"));
        assertEquals(1, count("SELECT COUNT(*) FROM " + table("identity::Credential")));
    }

    @Test
    void refusals() {
        assertRefused(404, "unknownRecord",
                () -> privacy.preview(ADMIN, "Person", UUID.randomUUID().toString()));
        assertRefused(404, "unknownConcept", () -> privacy.preview(ADMIN, "Nobody", person));
        assertRefused(422, "noPersonalData", () -> privacy.preview(ADMIN, "Invoice", invoice));
        assertRefused(422, "unknownLogin", () -> privacy.anonymise(ADMIN, "Person", person, List.of(boss)));
        ExecutionContext self = new ExecutionContext(TENANT, USERNAME, Map.of(), Set.of("ADMIN"));
        assertRefused(422, "ownLogin", () -> privacy.anonymise(self, "Person", person, List.of(login)));
        assertRefused(422, "lastAdmin", () -> privacy.anonymise(new ExecutionContext(TENANT, "root", Map.of(),
                Set.of("SUPERUSER")), "identity::User", boss, List.of(boss)));
        ExecutionContext elsewhere = new ExecutionContext("another", "boss.admin", Map.of(), Set.of("ADMIN"));
        assertRefused(404, "unknownRecord", () -> privacy.preview(elsewhere, "Person", person));
    }

    @Test
    void aRecordOnlyPointedAtByAPersonalReferenceCanBeThePickedOne() throws Exception {
        String household = UUID.randomUUID().toString();
        String member = UUID.randomUUID().toString();
        put("Household", household, "label", "Flat 4");
        put("Member", member, "householdId", household, "nickname", "Zed");

        String preview = JSON.writeValueAsString(privacy.preview(ADMIN, "Household", household));
        privacy.anonymise(ADMIN, "Household", household, List.of());

        assertTrue(preview.contains("{\"concept\":\"Member\",\"live\":1,\"trashed\":0}"), preview);
        assertEquals(null, store.findById(TENANT, "Member", member).orElseThrow().data().get("nickname"));
    }

    private static void assertRefused(int status, String code, Runnable request) {
        PrivacyService.Refused refused = assertThrows(PrivacyService.Refused.class, request::run);
        assertEquals(code, refused.getMessage());
        assertEquals(status, refused.status());
    }

    // ---- what is in the database -----------------------------------------------------------------------------

    private Set<String> found() throws Exception {
        StringBuilder everything = new StringBuilder();
        dump().values().forEach(rows -> rows.forEach(row -> everything.append(row).append('\n')));
        try (Stream<Path> paths = Files.walk(temp)) {
            paths.filter(Files::isRegularFile).forEach(path -> {
                try {
                    everything.append(path.getFileName()).append(' ')
                            .append(new String(Files.readAllBytes(path), StandardCharsets.UTF_8)).append('\n');
                } catch (IOException exception) {
                    throw new UncheckedIOException(exception);
                }
            });
        }
        String text = everything.toString();
        Set<String> found = new LinkedHashSet<>();
        CANARIES.stream().filter(text::contains).forEach(found::add);
        return found;
    }

    /** Every table's rows as text, under the table's name in upper case whatever the engine calls it. */
    private Map<String, List<String>> dump() throws SQLException {
        Map<String, List<String>> out = new LinkedHashMap<>();
        List<String> tables = proof.tables();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            for (String table : tables) {
                List<String> rows = new ArrayList<>();
                try (ResultSet rs = statement.executeQuery("SELECT * FROM " + proof.dialect().identifier(table))) {
                    int columns = rs.getMetaData().getColumnCount();
                    while (rs.next()) {
                        StringBuilder row = new StringBuilder();
                        for (int i = 1; i <= columns; i++) {
                            row.append(rs.getString(i)).append('|');
                        }
                        rows.add(row.toString());
                    }
                }
                rows.sort(String::compareTo);
                out.put(table.toUpperCase(Locale.ROOT), rows);
            }
        }
        return out;
    }

    private static List<String> rowsHolding(Map<String, List<String>> dump, String id) {
        // SQL Server hands a uuid column back in upper case
        return dump.values().stream().flatMap(List::stream)
                .filter(row -> row.toLowerCase(Locale.ROOT).contains(id)).toList();
    }

    private String one(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            assertTrue(rs.next(), sql);
            return rs.getString(1);
        }
    }

    private long count(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    // ---- the app ----------------------------------------------------------------------------------------------

    private CompiledModel compile() throws IOException {
        Path pack = Path.of("..", "..", "NPDevContract", "packs", "identity", "pack.json").toAbsolutePath().normalize();
        Path source = Files.createDirectories(temp.resolve("model"));
        Files.createDirectories(source.resolve("packs/identity"));
        Files.copy(pack, source.resolve("packs/identity/pack.json"));
        Files.writeString(source.resolve("model.json"), """
                {
                  "dslVersion": "3.0.0", "namespace": "clinic.privacy", "version": "1.0",
                  "packs": [ { "$ref": "packs/identity/pack.json", "as": "identity" } ],
                  "concepts": [
                    { "name": "Person", "softDelete": true, "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "name", "type": "string", "required": true, "maxLength": 120, "personal": true },
                        { "name": "cpf", "type": "string", "unique": true, "maxLength": 40, "personal": true },
                        { "name": "email", "type": "string", "personal": true },
                        { "name": "birthDate", "type": "date", "personal": true },
                        { "name": "photo", "type": "file", "personal": true },
                        { "name": "greeting", "type": "string", "derivedExpression": "uppercase(name)" },
                        { "name": "accountId", "type": "reference", "reference": { "target": "identity::User" },
                          "personal": true },
                        { "name": "city", "type": "string" }
                    ] },
                    { "name": "Visit", "softDelete": true, "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "personId", "type": "reference", "reference": { "target": "Person" },
                          "personal": true },
                        { "name": "note", "type": "string", "personal": true }
                    ] },
                    { "name": "Invoice", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "personId", "type": "reference", "reference": { "target": "Person" } },
                        { "name": "amount", "type": "int" },
                        { "name": "createdBy", "type": "string", "defaultExpression": "$user.id" }
                    ] },
                    { "name": "Household", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "label", "type": "string" }
                    ] },
                    { "name": "Member", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "householdId", "type": "reference", "reference": { "target": "Household" },
                          "personal": true },
                        { "name": "nickname", "type": "string", "personal": true }
                    ] }
                  ]
                }
                """);
        return new ModelCompiler().compile(
                new JsonModelParser().parse(new ModelSourceResolver().resolve(source.resolve("model.json"))));
    }

    private static String column(String name) {
        return name.replaceAll("([a-z0-9])([A-Z])", "$1_$2").replaceAll("[^A-Za-z0-9]+", "_")
                .replaceAll("^_+|_+$", "").toLowerCase(Locale.ROOT);
    }

    private String table(String concept) {
        CompiledConcept found = model.getConcepts().stream()
                .filter(c -> c.getName().equals(concept)).findFirst().orElseThrow();
        return found.getTableName() == null || found.getTableName().isBlank()
                ? column(found.getName()) + "s" : found.getTableName();
    }

    private void createSchema() throws SQLException, IOException {
        SqlDialect dialect = proof.dialect();
        for (CompiledConcept concept : model.getConcepts()) {
            List<String> columns = new ArrayList<>();
            for (CompiledField field : concept.getFields()) {
                columns.add(dialect.identifier(column(field.getName())) + " "
                        + dialect.portableColumnType(SqlTypeSupport.sqlType(field)));
                if (field.getName().equals("cpf")) {
                    columns.add("UNIQUE (cpf)");
                }
            }
            columns.add("tenant_id VARCHAR(120) NOT NULL");
            columns.add("row_version BIGINT DEFAULT 0");
            columns.add("version BIGINT DEFAULT 0"); // the generated app's own column, the one its update checks
            if (concept.isSoftDelete()) {
                columns.add("deleted_at " + dialect.portableColumnType("TIMESTAMP WITH TIME ZONE"));
            }
            columns.add("PRIMARY KEY (id)");
            execute("CREATE TABLE " + dialect.identifier(table(concept.getName()))
                    + " (" + String.join(", ", columns) + ")");
        }
        for (InternalTableDefinition table : NpdevInternalTables.all()) {
            Set<String> keyed = new LinkedHashSet<>(table.primaryKey().columns());
            for (InternalIndexDefinition index : table.indexes()) {
                keyed.addAll(index.columns());
            }
            List<String> columns = new ArrayList<>();
            for (InternalColumnDefinition column : table.columns()) {
                String type = switch (column.type()) {
                    case TEXT, LARGE_TEXT, JSON_DOCUMENT -> keyed.contains(column.name())
                            ? dialect.keyableTextColumnType() : dialect.portableColumnType("TEXT");
                    case TIMESTAMP -> dialect.portableColumnType("TIMESTAMP");
                    case INTEGER -> dialect.portableColumnType("INTEGER");
                    case BIGINT -> dialect.portableColumnType("BIGINT");
                };
                columns.add(column.name() + " " + type);
            }
            columns.add("PRIMARY KEY (" + String.join(", ", table.primaryKey().columns()) + ")");
            execute("CREATE TABLE " + table.name() + " (" + String.join(", ", columns) + ")");
        }
        try (Connection connection = dataSource.getConnection()) {
            new WebhookDeliveryRecordStore(dialect).ensureSchema(connection);
        }
    }

    // ---- what the app holds ----------------------------------------------------------------------------------

    private void put(String concept, String id, Object... pairs) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        for (int i = 0; i < pairs.length; i += 2) {
            data.put((String) pairs[i], pairs[i + 1]);
        }
        store.save(new ConceptRecord(concept, id, TENANT, data));
    }

    private FileHandle upload(String name) {
        byte[] bytes = "not a real file".getBytes(StandardCharsets.UTF_8);
        return files.put(TENANT, name, "application/octet-stream", bytes.length, new ByteArrayInputStream(bytes));
    }

    private void seedRecords() {
        String role = UUID.randomUUID().toString();
        put("identity::Role", role, "name", "ADMIN");
        put("identity::User", boss, "username", "boss.admin", "displayName", "The Boss", "active", true);
        put("identity::UserRole", UUID.randomUUID().toString(), "userId", boss, "roleId", role);
        put("identity::User", login, "username", USERNAME, "displayName", NAME, "email", EMAIL, "active", true,
                "tokenVersion", 1);
        put("identity::Credential", UUID.randomUUID().toString(), "userId", login, "passwordHash", "hash");
        put("identity::UserSession", UUID.randomUUID().toString(), "sessionId", "s-1", "userId", login,
                "createdAt", "2026-01-01T10:00:00Z", "userAgent", AGENT, "ipAddress", ADDRESS);
        put("identity::ExternalIdentity", UUID.randomUUID().toString(), "userId", login, "provider", "google",
                "providerSubject", SUBJECT);

        photo = upload(PHOTO);
        Map<String, Object> handle = Map.of("storeId", photo.storeId(), "key", photo.key(),
                "contentType", photo.contentType(), "sizeBytes", photo.sizeBytes(), "originalName", PHOTO);
        put("Person", person, "name", NAME, "cpf", CPF, "email", EMAIL, "birthDate", BIRTH,
                "photo", JSON.valueToTree(handle), "greeting", NAME.toUpperCase(Locale.ROOT), "accountId", login,
                "city", "Recife");
        put("Person", other, "name", "Teodor Unrelated", "cpf", "111.444.777-35", "email", "teo@example.test",
                "birthDate", "1990-12-01", "greeting", "TEODOR UNRELATED", "city", "Natal");
        put("Visit", visit, "personId", person, "note", NOTE);
        put("Visit", trashedVisit, "personId", person, "note", NOTE + " (trashed)");
        store.deleteById(TENANT, "Visit", trashedVisit);
        put("Visit", otherVisit, "personId", other, "note", "Unrelated remark");
        put("Invoice", invoice, "personId", person, "amount", 70, "createdBy", USERNAME);
    }

    private void seedPlatform() throws Exception {
        audit.append(AuditRecord.create(TENANT, USERNAME, Set.of("USER"), "update", "PERSON", person, "SUCCESS", null,
                Map.of(), Map.of(
                        "fieldDiff", "name: " + OLD_NAME + " -> " + NAME,
                        "fieldChanges", JSON.writeValueAsString(List.of(
                                Map.of("field", "name", "before", OLD_NAME, "after", NAME),
                                Map.of("field", "birthDate", "before", "1970-01-01", "after", BIRTH))))));
        audit.append(AuditRecord.create(TENANT, "boss.admin", Set.of("ADMIN"), "update", "PERSON", other, "SUCCESS",
                null, Map.of(), Map.of("fieldDiff", "city: Olinda -> Natal")));

        String recordJson = JSON.writeValueAsString(Map.of("id", person, "name", NAME, "birthDate", BIRTH,
                "attached", "x".repeat(LONG_TEXT)));
        insert("npdev_event_store", "event_id", "e-1", "event_name", "PersonSaved", "correlation_id", "corr-1",
                "tenant_id", TENANT, "actor_id", USERNAME, "payload_json", recordJson,
                "metadata_json", JSON.writeValueAsString(Map.of("note", "sent to " + EMAIL.toUpperCase(Locale.ROOT))));
        insert("npdev_trace", "execution_id", "x-1", "correlation_id", "corr-1", "tenant_id", TENANT,
                "actor_id", SUBJECT, "trace_json",
                JSON.writeValueAsString(Map.of("message", "Welcome " + OLD_NAME + ", cpf " + CPF)));
        insert("npdev_flow_instance", "execution_id", "x-2", "flow_name", "Onboard", "correlation_id", "corr-1",
                "tenant_id", TENANT, "actor_id", USERNAME, "status", "WAITING_EVENT", "state_json", recordJson);
        insert("npdev_scheduled_event", "id", "s-1", "tenant_id", TENANT, "trigger_correlation_id", "corr-1",
                "payload", JSON.writeValueAsString(Map.of("greet", "Hello " + NAME)));
        insert("npdev_agent_pending_action", "confirm_id", "c-1", "tenant_id", TENANT, "username", USERNAME,
                "payload", "{}");
        insert("npdev_idempotency", "tenant_id", TENANT, "capability", "mail", "operation", "send",
                "idempotency_key", "k-1", "status", "OK",
                "result_json_redacted", JSON.writeValueAsString(Map.of("to", EMAIL)));
        insert("npdev_api_credential", "credential_id", "a-1", "tenant_id", TENANT, "actor_id", USERNAME,
                "status", "ACTIVE");
        insert("npdev_oauth_refresh_token", "token_hash", "t-1", "tenant_id", TENANT, "username", USERNAME);
        insert("npdev_push_subscription", "subscription_id", "p-1", "tenant_id", TENANT, "actor_id", USERNAME,
                "endpoint_hash", "h-1", "endpoint", "https://fcm.googleapis.com/fcm/send/x", "p256dh", "k",
                "auth", "a", "key_id", "k1", "created_at", java.sql.Timestamp.from(Instant.now()),
                "last_seen_at", java.sql.Timestamp.from(Instant.now()));

        scan = upload(SCAN);
        comments.insert(new RecordComment("m-1", TENANT, "Person", person, "boss.admin", "Met " + NAME + " today",
                RecordComment.KIND_ATTACHMENT, new AttachmentRef(scan.storeId(), scan.key(), "application/pdf",
                scan.sizeBytes(), SCAN).toJson(), SEEDED_AT, null));
        comments.insert(new RecordComment("m-2", TENANT, "Person", other, "boss.admin", "An unrelated remark",
                RecordComment.KIND_COMMENT, null, SEEDED_AT + 1, null));
        comments.insert(new RecordComment("m-3", TENANT, "Invoice", invoice, USERNAME, "Sent by post",
                RecordComment.KIND_COMMENT, null, SEEDED_AT + 2, null));
        notifications.insert(new NotificationStore.Notification("n-1", TENANT, USERNAME, "Welcome", "Hi", null,
                "test", SEEDED_AT, null));
        notifications.insert(new NotificationStore.Notification("n-2", TENANT, "boss.admin", "New person",
                NAME + " registered", null, "test", SEEDED_AT + 1, null));
        try (Connection connection = dataSource.getConnection()) {
            WebhookDeliveryRecordStore webhooks = new WebhookDeliveryRecordStore(proof.dialect());
            webhooks.insertQueued(connection, "w-1", TENANT, "hooks.example.test",
                    "https://hooks.example.test/in", recordJson, "PersonSaved", Instant.now());
            webhooks.insertQueued(connection, "w-2", TENANT, "hooks.example.test",
                    "https://hooks.example.test/in", JSON.writeValueAsString("Hello " + NAME), "Note", Instant.now());
        }
    }

    private void insert(String table, Object... pairs) throws SQLException {
        List<String> columns = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        for (int i = 0; i < pairs.length; i += 2) {
            columns.add((String) pairs[i]);
            values.add(pairs[i + 1]);
        }
        try (Connection connection = dataSource.getConnection();
             var statement = connection.prepareStatement("INSERT INTO " + table + " (" + String.join(", ", columns)
                     + ") VALUES (" + String.join(", ", columns.stream().map(c -> "?").toList()) + ")")) {
            for (int i = 0; i < values.size(); i++) {
                statement.setObject(i + 1, values.get(i));
            }
            statement.executeUpdate();
        }
    }

    private void seedImportRun() throws IOException {
        Path runs = Files.createDirectories(temp.resolve("imports/runs"));
        Files.writeString(runs.resolve("run-1.json"), JSON.writeValueAsString(Map.of("tenantId", TENANT,
                "messages", List.of("row 2: " + NAME + " already exists"))));
        Files.writeString(runs.resolve("run-1.rejected.csv"), "line,reason,values\n2,\"duplicate\",\""
                + JSON.writeValueAsString(Map.of("name", NAME, "cpf", CPF)).replace("\"", "\"\"") + "\"\n");
    }
}
