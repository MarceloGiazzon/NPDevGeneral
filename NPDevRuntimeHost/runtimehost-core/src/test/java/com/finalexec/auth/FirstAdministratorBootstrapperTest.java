package com.finalexec.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.config.ModelHolder;
import com.finalexec.db.SqlIds;
import com.finalexec.testsupport.ProofDatabase;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.SqlTypeSupport;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.parser.ModelSourceResolver;
import com.npdev.kernel.dbschema.InternalColumnDefinition;
import com.npdev.kernel.dbschema.InternalColumnType;
import com.npdev.kernel.dbschema.InternalIndexDefinition;
import com.npdev.kernel.dbschema.InternalTableDefinition;
import com.npdev.kernel.dbschema.NpdevTenantTable;
import com.npdev.kernel.storage.sql.SqlDialect;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.mock.env.MockEnvironment;

/**
 * The first sign-in of a jwt app: one administrator, one owner-only file, and never when somebody can already sign in.
 *
 * <p>The tables are the identity pack's own, shaped the way generation shapes them. Runs on H2 by default and, through
 * {@link ProofDatabase}, on the server engine CI points it at.</p>
 */
class FirstAdministratorBootstrapperTest {

    private static final String HOME = "dev";
    private static final String TENANTS = NpdevTenantTable.NAME;

    @TempDir
    static Path modelFolder;
    private static CompiledModel identity;

    @TempDir
    Path folder;

    private ProofDatabase proof;
    private DataSource dataSource;

    /** One start of an app; the defaults are the local jwt app this feature is for. */
    private static final class Start {
        boolean authEnabled = true;
        String mode = "jwt";
        String storage = "jdbc";
        boolean throwawayDatabase;
        String privateKeyPath = "secrets/jwt/jwt-private-pkcs8.pem";
        String enabled = "";
        String[] profiles = {"dev", "trial"};
        CompiledModel model = identity;
        String superUserRole = "ADMIN";
        Path secrets;
    }

    @BeforeAll
    static void compileTheIdentityPack() throws IOException {
        Path pack = Path.of("..", "..", "NPDevContract", "packs", "identity", "pack.json").toAbsolutePath().normalize();
        Files.createDirectories(modelFolder.resolve("packs/identity"));
        Files.copy(pack, modelFolder.resolve("packs/identity/pack.json"));
        Files.writeString(modelFolder.resolve("model.json"), """
                {
                  "dslVersion": "3.0.0", "namespace": "proof.firstadmin", "version": "1.0",
                  "packs": [ { "$ref": "packs/identity/pack.json", "as": "identity" } ],
                  "concepts": [ { "name": "Note", "fields": [
                      { "name": "id", "type": "uuid", "id": true, "required": true } ] } ]
                }
                """);
        identity = new ModelCompiler().compile(
                new JsonModelParser().parse(new ModelSourceResolver().resolve(modelFolder.resolve("model.json"))));
    }

    @BeforeEach
    void createTheTables() throws Exception {
        // a second writer of one username waits for the first one, as on a server
        proof = ProofDatabase.open(";LOCK_TIMEOUT=10000");
        dataSource = proof.dataSource();
        SqlDialect dialect = proof.dialect();
        for (CompiledConcept concept : identity.getConcepts()) {
            if (concept.getName().startsWith("identity::")) {
                createConceptTable(dialect, concept);
            }
        }
        // the references the first administrator writes, as constraints: the order of the inserts matters
        reference("UserRole", "user_id", "User");
        reference("UserRole", "role_id", "Role");
        reference("Credential", "user_id", "User");
        createTenantTable(dialect);
    }

    @AfterEach
    void dropTheTables() throws SQLException {
        if (proof != null) {
            proof.close();
        }
    }

    private void createConceptTable(SqlDialect dialect, CompiledConcept concept) throws SQLException {
        String table = dialect.identifier(table(concept));
        List<String> columns = new ArrayList<>();
        List<String> unique = new ArrayList<>();
        for (CompiledField field : concept.getFields()) {
            String column = dialect.identifier(column(field.getName()));
            columns.add(column + " " + dialect.portableColumnType(SqlTypeSupport.sqlType(field))
                    + (field.isId() || field.isRequired() ? " NOT NULL" : ""));
            if (field.isUnique() && !field.isId()) {
                unique.add(column);
            }
        }
        columns.add("version " + dialect.portableColumnType("BIGINT") + " NOT NULL DEFAULT 0");
        columns.add("row_version " + dialect.portableColumnType("BIGINT") + " NOT NULL DEFAULT 0");
        columns.add("tenant_id " + dialect.portableColumnType("VARCHAR(120)") + " NOT NULL DEFAULT 'default'");
        columns.add("PRIMARY KEY (id)");
        execute("CREATE TABLE " + table + " (" + String.join(", ", columns) + ")");
        for (String column : unique) {
            execute("CREATE UNIQUE INDEX ux_" + table(concept) + "_" + column + " ON " + table
                    + " (tenant_id, " + column + ")");
        }
    }

    private void reference(String concept, String column, String target) throws SQLException {
        execute("ALTER TABLE " + table(concept) + " ADD CONSTRAINT fk_" + table(concept) + "_" + column
                + " FOREIGN KEY (" + column + ") REFERENCES " + table(target) + " (id)");
    }

    private void createTenantTable(SqlDialect dialect) throws SQLException {
        InternalTableDefinition tenants = NpdevTenantTable.definition();
        Set<String> keyed = new LinkedHashSet<>(tenants.primaryKey().columns());
        for (InternalIndexDefinition index : tenants.indexes()) {
            keyed.addAll(index.columns());
        }
        List<String> columns = new ArrayList<>();
        for (InternalColumnDefinition column : tenants.columns()) {
            String type = column.type() == InternalColumnType.BIGINT ? dialect.portableColumnType("BIGINT")
                    : keyed.contains(column.name()) ? dialect.keyableTextColumnType()
                            : dialect.portableColumnType("TEXT");
            columns.add(column.name() + " " + type);
        }
        columns.add("PRIMARY KEY (" + String.join(", ", tenants.primaryKey().columns()) + ")");
        execute("CREATE TABLE " + TENANTS + " (" + String.join(", ", columns) + ")");
    }

    private static String column(String name) {
        return name.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }

    private static String table(CompiledConcept concept) {
        return concept.getTableName() == null || concept.getTableName().isBlank()
                ? column(concept.getName().substring(concept.getName().indexOf("::") + 2)) + "s"
                : concept.getTableName();
    }

    private static String table(String identityConcept) {
        return table(identity.findConcept("identity::" + identityConcept).orElseThrow());
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private FirstAdministratorBootstrapper bootstrapper(Consumer<Start> change) {
        return bootstrapper(dataSource, change);
    }

    @SuppressWarnings("unchecked")
    private FirstAdministratorBootstrapper bootstrapper(DataSource database, Consumer<Start> change) {
        Start start = new Start();
        start.secrets = folder.resolve("secrets");
        change.accept(start);
        ObjectProvider<DataSource> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(database);
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(start.profiles);
        return new FirstAdministratorBootstrapper(provider, new ModelHolder(start.model), environment,
                start.authEnabled, start.mode, start.storage, start.throwawayDatabase, start.privateKeyPath,
                start.enabled, start.secrets.toString(), HOME, table("Credential"), "user_id", "password_hash",
                start.superUserRole);
    }

    private void run(Consumer<Start> change) {
        bootstrapper(change).createWhenNobodyCanSignIn();
    }

    private Path file() {
        return folder.resolve("secrets").resolve("FIRST_ADMIN.txt");
    }

    private long rows(String table) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            result.next();
            return result.getLong(1);
        }
    }

    /** Everything one first administrator writes, with how many rows of it. */
    private Map<String, Long> written() throws SQLException {
        return Map.of("User", rows(table("User")), "Role", rows(table("Role")), "UserRole", rows(table("UserRole")),
                "Credential", rows(table("Credential")), "tenant", rows(TENANTS));
    }

    private static Map<String, Long> ofEach(long count) {
        return Map.of("User", count, "Role", count, "UserRole", count, "Credential", count, "tenant", count);
    }

    private String passwordInFile() throws IOException {
        List<String> data = Files.readAllLines(file(), StandardCharsets.UTF_8).stream()
                .filter(line -> !line.startsWith("#"))
                .toList();
        assertEquals(2, data.size(), "exactly two data lines: " + data.size());
        assertEquals("username=admin", data.get(0));
        assertTrue(data.get(1).startsWith("password="));
        return data.get(1).substring("password=".length());
    }

    private void assertSavedAccountHasThisPassword(String password) throws SQLException {
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement =
                connection.prepareStatement("SELECT c.password_hash, u.tenant_id, u.active, r.name "
                        + "FROM " + table("User") + " u JOIN " + table("Credential") + " c ON c.user_id = u.id "
                        + "JOIN " + table("UserRole") + " ur ON ur.user_id = u.id JOIN " + table("Role")
                        + " r ON r.id = ur.role_id WHERE u.username = 'admin'");
                ResultSet result = statement.executeQuery()) {
            assertTrue(result.next());
            assertTrue(PasswordHasher.verify(password, result.getString(1)), "the file matches the database");
            assertEquals(HOME, result.getString(2));
            assertTrue(result.getBoolean(3));
            assertEquals("ADMIN", result.getString(4));
        }
    }

    private void insertUser(Connection connection, String username, boolean active, String tenant)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO " + table("User")
                + " (id, username, display_name, active, tenant_id) VALUES (?, ?, ?, ?, ?)")) {
            SqlIds.bind(statement, 1, UUID.randomUUID());
            statement.setString(2, username);
            statement.setString(3, username);
            statement.setBoolean(4, active);
            statement.setString(5, tenant);
            statement.executeUpdate();
        }
    }

    private void assertNoAccountAndNoFile() throws SQLException {
        assertEquals(ofEach(0), written());
        assertFalse(Files.exists(file()));
    }

    @Test
    void makesTheAdministratorOnceAndTellsOnlyWhereThePasswordIs() throws Exception {
        List<String> said = new ArrayList<>();
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        PrintStream original = System.out;
        Handler handler = handler(record -> said.add(record.getMessage() + " " + record.getThrown()));
        Logger logger = Logger.getLogger(FirstAdministratorBootstrapper.class.getName());
        logger.addHandler(handler);
        System.setOut(new PrintStream(console, true, StandardCharsets.UTF_8));
        try {
            run(start -> { });
        } finally {
            System.setOut(original);
            logger.removeHandler(handler);
        }

        String password = passwordInFile();
        assertTrue(PasswordPolicy.violation(password, "admin") == null && password.length() >= 20);
        String printed = console.toString(StandardCharsets.UTF_8);
        assertTrue(printed.contains("FIRST_ADMIN.txt"), printed);
        assertFalse(printed.contains(password), "the password is never printed");
        assertFalse(said.toString().contains(password), "nor logged");
        assertEquals(ofEach(1), written());
        assertSavedAccountHasThisPassword(password);

        String firstFile = Files.readString(file());
        run(start -> { });

        assertEquals(firstFile, Files.readString(file()), "a second start leaves the file alone");
        assertEquals(ofEach(1), written(), "and makes nothing");
    }

    @Test
    void theAdministratorInTheFileCanSignIn() throws Exception {
        run(start -> { });
        LoginController login = new LoginController(dataSource, new ObjectMapper(), new DefaultResourceLoader(),
                identity, table("Credential"), "user_id", "password_hash",
                "classpath:npdev/security/test-jwt-private.pem", "https://issuer.npdev.test", "npdev", 600L);

        var signedIn = login.login(new LoginController.LoginRequest("admin", passwordInFile(), HOME), null);

        assertEquals(200, signedIn.getStatusCode().value(), String.valueOf(signedIn.getBody()));
        assertEquals("[ADMIN]", String.valueOf(signedIn.getBody().get("roles")));
        assertEquals(1, rows(table("UserSession")), "the session is saved on this engine too");
    }

    /** The concepts a role restricts are granted to the app's own super-user role, the admin routes ask for ADMIN. */
    @Test
    void anAppWithItsOwnSuperUserRoleGivesItToTheAdministratorToo() throws Exception {
        run(start -> start.superUserRole = " OWNER ");
        assertEquals(Set.of("ADMIN", "OWNER"), rolesAtSignIn());
    }

    /** SUPERUSER is the platform key's role: a user never gets it. */
    @Test
    void theAdministratorNeverGetsThePlatformRole() throws Exception {
        run(start -> start.superUserRole = "SUPERUSER");
        assertEquals(Set.of("ADMIN"), rolesAtSignIn());
        assertEquals(1, rows(table("Role")));
    }

    private Set<String> rolesAtSignIn() throws Exception {
        LoginController login = new LoginController(dataSource, new ObjectMapper(), new DefaultResourceLoader(),
                identity, table("Credential"), "user_id", "password_hash",
                "classpath:npdev/security/test-jwt-private.pem", "https://issuer.npdev.test", "npdev", 600L);
        var signedIn = login.login(new LoginController.LoginRequest("admin", passwordInFile(), HOME), null);
        assertEquals(200, signedIn.getStatusCode().value(), String.valueOf(signedIn.getBody()));
        Set<String> roles = new LinkedHashSet<>();
        ((Collection<?>) signedIn.getBody().get("roles")).forEach(role -> roles.add(String.valueOf(role)));
        return roles;
    }

    @Test
    void anyUserAtAllMeansNoAdministratorEvenADisabledOneOfAnotherTenant() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            insertUser(connection, "ada", false, "acme");
        }

        run(start -> { });

        assertEquals(1, rows(table("User")));
        assertFalse(Files.exists(file()));
    }

    @Test
    void staysAwayWhereItDoesNotBelong() throws Exception {
        List<Consumer<Start>> elsewhere = List.of(
                start -> start.mode = "apikey",
                start -> start.authEnabled = false,
                start -> start.storage = "in-memory",
                start -> start.throwawayDatabase = true,
                start -> start.privateKeyPath = "",
                start -> start.model = new CompiledModel("test", "1.0.0", Map.of()),
                start -> start.profiles = new String[0],
                start -> start.profiles = new String[] {"prod"},
                start -> start.profiles = new String[] {"prod", "trial"},
                start -> start.enabled = "false");
        for (Consumer<Start> change : elsewhere) {
            run(change);
            assertNoAccountAndNoFile();
        }
    }

    @Test
    void theSwitchTurnsItOnOutsideDevAndTrial() throws Exception {
        run(start -> {
            start.profiles = new String[] {"prod"};
            start.enabled = "true";
        });

        assertEquals(ofEach(1), written());
        assertTrue(Files.exists(file()));
    }

    /** User, role, link, credential and tenant are written before the file: all of them must go with it. */
    @Test
    void aFileThatCannotBeWrittenLeavesNoAccount() throws Exception {
        Path notAFolder = Files.writeString(folder.resolve("taken"), "a file where the folder should be");

        run(start -> start.secrets = notAFolder);

        assertNoAccountAndNoFile();
    }

    /**
     * Another start has saved its admin and not committed. Whatever the engine does then (hold the reader, hold the
     * second writer of the username, or give up on the lock), this one saves nothing and leaves the other's file.
     */
    @Test
    void aStartThatMeetsAnotherOneSavesNothingAndWritesNoFile() throws Exception {
        ExecutorService starts = Executors.newSingleThreadExecutor();
        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            insertUser(other, "admin", true, HOME);
            Files.createDirectories(file().getParent());
            Files.writeString(file(), "the other start's file");

            Future<?> second = starts.submit(() -> run(start -> { }));
            try {
                second.get(3, TimeUnit.SECONDS);
            } catch (TimeoutException heldByTheDatabase) {
                // the usual case: it ends once the first one has committed
            }
            other.commit();
            second.get(60, TimeUnit.SECONDS);
        } finally {
            starts.shutdownNow();
        }

        assertEquals("the other start's file", Files.readString(file()),
                "the one that saves no account must not touch the file");
        assertEquals(1, rows(table("User")));
        assertEquals(0, rows(table("Credential")));
    }

    /** Two starts that both saw nobody: the unique username lets one in, and the engine turns the other away. */
    @Test
    void twoStartsAtOnceMakeOneAdministrator() throws Exception {
        DataSource together = meetingBeforeTheUserIsInserted(new CyclicBarrier(2));
        List<Throwable> turnedAway = Collections.synchronizedList(new ArrayList<>());
        Handler handler = handler(record -> turnedAway.add(record.getThrown()));
        Logger logger = Logger.getLogger(FirstAdministratorBootstrapper.class.getName());
        logger.addHandler(handler);
        ExecutorService starts = Executors.newFixedThreadPool(2);
        try {
            Collection<Future<?>> both = List.of(
                    starts.submit(() -> bootstrapper(together, start -> { }).createWhenNobodyCanSignIn()),
                    starts.submit(() -> bootstrapper(together, start -> { }).createWhenNobodyCanSignIn()));
            for (Future<?> one : both) {
                one.get(90, TimeUnit.SECONDS);
            }
        } finally {
            starts.shutdownNow();
            logger.removeHandler(handler);
        }

        assertEquals(ofEach(1), written());
        assertSavedAccountHasThisPassword(passwordInFile());
        assertEquals(1, turnedAway.size(), "exactly one start saves nothing: " + turnedAway);
        assertTrue(turnedAway.get(0) instanceof SQLException, String.valueOf(turnedAway.get(0)));
        SQLException refusal = (SQLException) turnedAway.get(0);
        // the duplicate key (class 23); SQL Server may see the same meeting as a deadlock (class 40)
        String state = String.valueOf(refusal.getSQLState());
        assertTrue(state.startsWith("23") || state.startsWith("40"),
                state + " " + refusal.getErrorCode() + " " + refusal.getMessage());
        System.out.println("first administrator, two starts at once: the second was told " + state + " / "
                + refusal.getErrorCode());
    }

    /** Holds each start just before it inserts its user, until both have found the user table empty. */
    private DataSource meetingBeforeTheUserIsInserted(CyclicBarrier barrier) {
        String insert = "INSERT INTO " + table("User") + " ";
        return new DelegatingDataSource(dataSource) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection real = super.getConnection();
                return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                        new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                            if (method.getName().equals("prepareStatement") && String.valueOf(args[0]).startsWith(insert)) {
                                barrier.await(30, TimeUnit.SECONDS);
                            }
                            try {
                                return method.invoke(real, args);
                            } catch (InvocationTargetException failure) {
                                throw failure.getCause();
                            }
                        });
            }
        };
    }

    private static Handler handler(Consumer<LogRecord> on) {
        return new Handler() {
            @Override
            public void publish(LogRecord record) {
                on.accept(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
    }

    @Test
    void theFileIsForItsOwnerOnly() throws Exception {
        run(start -> { });

        if (file().getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file())));
        } else {
            AclFileAttributeView view = Files.getFileAttributeView(file(), AclFileAttributeView.class);
            UserPrincipal me = file().getFileSystem().getUserPrincipalLookupService()
                    .lookupPrincipalByName(System.getProperty("user.name"));
            for (AclEntry entry : view.getAcl()) {
                assertTrue(entry.principal().equals(me) || entry.principal().equals(view.getOwner()),
                        "somebody else may read it: " + entry.principal().getName());
            }
        }
    }

    @Test
    void everyPasswordIsDifferent() {
        assertNotEquals(FirstAdministratorBootstrapper.newPassword(), FirstAdministratorBootstrapper.newPassword());
    }
}
