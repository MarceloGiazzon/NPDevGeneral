package com.npdev.runtime.support;

import com.npdev.kernel.dbschema.NpdevPackInstallIntentTable;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;

/**
 * Where the generated pack catalog keeps "someone asked for pack X" (REG-376): the durable
 * {@code npdev_pack_install_intent} table, or the local intents file.
 *
 * <p>The table is a JDBC-engine table. Deciding "durable" by {@code DataSource != null} was wrong for the
 * in-memory storage mode (REG-374's lesson): the step0/trial sandbox boots JPA over an EMPTY H2 for an
 * InMemory-engine model, so a DataSource exists but the table never does, and every read answered
 * HTTP 500 "Failed to read pack install intents". The storage mode the host says
 * ({@code npdev.storage.mode}, the same property that selects the in-memory ConceptStore and defaults the
 * same way) decides first; a JDBC app whose schema does not hold the table yet (older database, lifecycle
 * disabled) is answered from the file as well instead of failing, because "nothing recorded yet" is an
 * empty list, never an error.</p>
 */
public final class PackInstallIntentStorage {

    private PackInstallIntentStorage() {
    }

    /**
     * True only when intents live in the database: the host runs a JDBC storage mode, a DataSource exists and the
     * intent table is really there. Anything else (in-memory mode, no DataSource, table missing, the table
     * cannot be probed) means "use the local intents file".
     *
     * @param dataSource  the app's DataSource, or {@code null} when the engine has no physical database
     * @param storageMode the host's {@code npdev.storage.mode}; {@code in-memory} (any case) is the in-memory engine
     */
    public static boolean usesDatabase(DataSource dataSource, String storageMode) {
        if (dataSource == null || isInMemory(storageMode)) {
            return false;
        }
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData metaData = connection.getMetaData();
            String name = NpdevPackInstallIntentTable.NAME;
            return tableExists(metaData, name) || tableExists(metaData, name.toUpperCase(Locale.ROOT));
        } catch (SQLException cannotProbe) {
            return false;
        }
    }

    /** The same test {@code NpdevCapabilityBindingConfig} applies to the flag it hands the CRUD support. */
    static boolean isInMemory(String storageMode) {
        return storageMode != null && "in-memory".equalsIgnoreCase(storageMode.trim());
    }

    private static boolean tableExists(DatabaseMetaData metaData, String tableName) throws SQLException {
        try (ResultSet tables = metaData.getTables(null, null, tableName, new String[] {"TABLE"})) {
            return tables.next();
        }
    }
}
