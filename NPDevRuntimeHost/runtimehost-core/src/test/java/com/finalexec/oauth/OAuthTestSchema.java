package com.finalexec.oauth;

import com.npdev.kernel.dbschema.InternalColumnDefinition;
import com.npdev.kernel.dbschema.InternalIndexDefinition;
import com.npdev.kernel.dbschema.InternalTableDefinition;
import com.npdev.kernel.dbschema.NpdevOAuthClientTable;
import com.npdev.kernel.dbschema.NpdevOAuthRefreshTokenTable;
import com.npdev.kernel.storage.sql.H2Dialect;
import com.npdev.kernel.storage.sql.SqlDialect;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Test support for SURF-7/8: a fresh in-memory H2 whose OAuth tables are created from the Kernel
 * dbschema definitions themselves (the same logical-to-dialect mapping the schema realization uses),
 * never from hand-written DDL.
 */
final class OAuthTestSchema {

    private OAuthTestSchema() {
    }

    /** A new, isolated in-memory database (kept alive across connections). */
    static DataSource freshH2() {
        return new DriverManagerDataSource("jdbc:h2:mem:oauth-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
    }

    /** Both OAuth tables, created from the registry definitions. */
    static void createOAuthTables(DataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            for (String ddl : ddlFor(NpdevOAuthClientTable.definition())) {
                statement.execute(ddl);
            }
            for (String ddl : ddlFor(NpdevOAuthRefreshTokenTable.definition())) {
                statement.execute(ddl);
            }
        }
    }

    /** CREATE TABLE + CREATE INDEX for one registry definition, typed the way SchemaRealizationEmitter types it for H2. */
    static List<String> ddlFor(InternalTableDefinition table) {
        SqlDialect dialect = H2Dialect.INSTANCE;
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
            columns.add(column.name() + " " + type + (column.required() ? " NOT NULL" : ""));
        }
        columns.add("PRIMARY KEY (" + String.join(", ", table.primaryKey().columns()) + ")");
        List<String> statements = new ArrayList<>();
        statements.add("CREATE TABLE " + table.name() + " (" + String.join(", ", columns) + ")");
        for (InternalIndexDefinition index : table.indexes()) {
            statements.add("CREATE " + (index.unique() ? "UNIQUE " : "") + "INDEX " + index.name()
                    + " ON " + table.name() + " (" + String.join(", ", index.columns()) + ")");
        }
        return statements;
    }
}
