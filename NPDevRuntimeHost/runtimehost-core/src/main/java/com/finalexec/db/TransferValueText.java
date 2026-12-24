package com.finalexec.db;

import java.sql.Clob;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/**
 * The one text form {@code db export} writes a column value in, shared by the CSV and SQL-insert
 * serializers. java.time values go through the ISO formatters rather than {@code toString()}:
 * {@code OffsetDateTime.toString()} drops zero seconds ("2026-10-01T07:00-03:00"), which H2
 * refuses to parse back as a TIMESTAMP WITH TIME ZONE literal -- found live on Pigmentampas
 * (2026-10-01, GPU-1 G4), where no export holding a datetime could be imported again.
 */
final class TransferValueText {

    private TransferValueText() {
    }

    /**
     * One column of the current row, as the value {@link #text} can write: a JSON document and a
     * large text are read as their text, not as the driver's handle or byte array.
     */
    static Object read(ResultSet resultSet, int column, boolean json) throws SQLException {
        if (json) {
            return resultSet.getString(column);
        }
        Object value = resultSet.getObject(column);
        return value instanceof Clob ? resultSet.getString(column) : value;
    }

    static String text(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof OffsetDateTime offset) {
            return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(offset);
        }
        if (value instanceof ZonedDateTime zoned) {
            return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(zoned);
        }
        if (value instanceof LocalDateTime local) {
            return DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(local);
        }
        return String.valueOf(value);
    }
}
