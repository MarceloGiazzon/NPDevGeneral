package com.finalexec.testsupport;

import com.npdev.kernel.storage.sql.SqlDialect;
import com.npdev.kernel.storage.sql.SqlDialects;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The database a storage proof runs on: a fresh H2 in memory or, when {@code NPDEV_PROOF_DB_URL} names one, a real
 * server (the engine-support workflow runs the same tests on PostgreSQL, MySQL and SQL Server).
 *
 * <p>Opening it DROPS every table it finds, so a server database is only accepted when its name starts with
 * {@code npdev_proof}. It also prints which engine answered: CI reads that line, so a run that quietly stayed on H2
 * cannot pass for a run on the server.</p>
 */
public final class ProofDatabase implements AutoCloseable {

    private static final String SERVER_URL = "NPDEV_PROOF_DB_URL";
    private static final String SERVER_DATABASE_PREFIX = "npdev_proof";

    private final DataSource dataSource;
    private final SqlDialect dialect;

    private ProofDatabase(DataSource dataSource, SqlDialect dialect) {
        this.dataSource = dataSource;
        this.dialect = dialect;
    }

    public static ProofDatabase open() throws SQLException {
        return open("");
    }

    /** {@code h2Options} are added to the H2 URL only; a server is used as it was started. */
    public static ProofDatabase open(String h2Options) throws SQLException {
        String url = System.getenv(SERVER_URL);
        boolean server = url != null && !url.isBlank();
        DataSource dataSource = server
                ? new DriverManagerDataSource(url, System.getenv("NPDEV_PROOF_DB_USER"),
                        System.getenv("NPDEV_PROOF_DB_PASSWORD"))
                : new DriverManagerDataSource(
                        "jdbc:h2:mem:proof-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1" + h2Options, "sa", "");
        try (Connection connection = dataSource.getConnection()) {
            String catalog = connection.getCatalog();
            if (server && (catalog == null || !catalog.regionMatches(
                    true, 0, SERVER_DATABASE_PREFIX, 0, SERVER_DATABASE_PREFIX.length()))) {
                throw new IllegalStateException(SERVER_URL + " must name a database starting with "
                        + SERVER_DATABASE_PREFIX + ", because every table in it is dropped");
            }
            SqlDialect dialect = SqlDialects.forConnection(connection);
            System.out.println("storage proof: " + connection.getMetaData().getDatabaseProductName() + " "
                    + connection.getMetaData().getDatabaseProductVersion().lines().findFirst().orElse(""));
            // what a generated app pins at boot
            SqlDialects.setActive(dialect);
            ProofDatabase database = new ProofDatabase(dataSource, dialect);
            database.dropTables();
            return database;
        }
    }

    public DataSource dataSource() {
        return dataSource;
    }

    public SqlDialect dialect() {
        return dialect;
    }

    /** The tables of this database, as the engine spells them. */
    public List<String> tables() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData metaData = connection.getMetaData();
            List<String> tables = new ArrayList<>();
            try (ResultSet rs = metaData.getTables(connection.getCatalog(), connection.getSchema(), "%", null)) {
                while (rs.next()) {
                    String type = rs.getString("TABLE_TYPE");
                    if ("TABLE".equals(type) || "BASE TABLE".equals(type)) {
                        tables.add(rs.getString("TABLE_NAME"));
                    }
                }
            }
            return tables;
        }
    }

    private void dropTables() throws SQLException {
        List<String> left = tables();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            // an engine refuses to drop a table a foreign key still points at: it goes in a later pass
            while (!left.isEmpty()) {
                List<String> refused = new ArrayList<>();
                SQLException why = null;
                for (String table : left) {
                    try {
                        statement.execute("DROP TABLE " + dialect.identifier(table));
                    } catch (SQLException stillReferenced) {
                        refused.add(table);
                        why = stillReferenced;
                    }
                }
                if (refused.size() == left.size()) {
                    throw why;
                }
                left = refused;
            }
        }
    }

    @Override
    public void close() throws SQLException {
        try {
            dropTables();
        } finally {
            SqlDialects.resetActiveForTesting();
        }
    }
}
