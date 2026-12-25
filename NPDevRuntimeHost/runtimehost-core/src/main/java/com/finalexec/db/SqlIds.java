package com.finalexec.db;

import com.npdev.kernel.storage.sql.SqlDialects;
import com.npdev.runtime.support.crud.valuecoercion.ValueCoercionSupport;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Ids and instants of the identity tables, the same on every engine. An id is a UUID on PostgreSQL and
 * H2 and text on SQL Server and MySQL.
 */
public final class SqlIds {

    private SqlIds() {
    }

    public static UUID read(ResultSet rs, String column) throws SQLException {
        return ValueCoercionSupport.toUuid(rs.getObject(column));
    }

    public static UUID read(ResultSet rs, int column) throws SQLException {
        return ValueCoercionSupport.toUuid(rs.getObject(column));
    }

    /** A UUID is bound the way the connection's engine takes it; any other key value passes through. */
    public static void bind(PreparedStatement ps, int index, Object id) throws SQLException {
        ps.setObject(index, SqlDialects.forConnection(ps.getConnection()).bindableValue(id));
    }

    /** Sent with its offset: SQL Server reads the wall clock of a zone-less Timestamp as UTC. */
    public static void bindInstant(PreparedStatement ps, int index, Instant instant) throws SQLException {
        ps.setObject(index, instant.atOffset(ZoneOffset.UTC));
    }
}
