package org.postgresql.jdbc;

import org.postgresql.core.Tuple;

/// In the driver's package: its result set gives the row as the server sent it to nobody else.
public final class RawRow {
    private RawRow() {}

    public static Tuple of(PgResultSet resultSet) {
        return resultSet.thisRow;
    }

    public static boolean isBinary(PgResultSet resultSet, int index) {
        return resultSet.isBinary(index);
    }
}
