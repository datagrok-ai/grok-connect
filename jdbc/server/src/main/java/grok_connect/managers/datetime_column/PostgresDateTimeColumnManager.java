package grok_connect.managers.datetime_column;

import grok_connect.resultset.ColumnMeta;
import serialization.Column;
import serialization.DateTimeColumn;
import java.nio.ByteBuffer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

/// Reads `timestamp` columns from what the server sent, text or, from the fifth run of a query on, binary: a java.sql.Timestamp
/// takes several times longer.
public class PostgresDateTimeColumnManager extends DefaultDateTimeColumnManager {
    private static final long OFFSET = ZoneId.systemDefault().getRules().getOffset(Instant.EPOCH).getTotalSeconds() * 1_000_000L;
    private static final long EPOCH_2000 = 946_684_800_000_000L;
    // from 1583, java.sql.Timestamp counts earlier dates in the Julian calendar, to 9999; not infinity
    private static final long MIN = -13_159_238_400_000_000L;
    private static final long MAX = 252_455_616_000_000_000L;

    private static final int[] POWERS = {1, 10, 100, 1000, 10_000, 100_000, 1_000_000};

    // java.sql.Timestamp has its own rules for times a clock change skips or repeats: left to it
    @Override
    public boolean canReadFast(ColumnMeta columnMeta) {
        return columnMeta.getTypeName().equals("timestamp") && ZoneId.systemDefault().getRules().isFixedOffset();
    }

    @Override
    public void readFast(ResultSet resultSet, int index, Column<?> column, ColumnMeta columnMeta) throws SQLException {
        byte[] bytes = resultSet.getBytes(index);
        long micros = bytes == null ? Long.MIN_VALUE : bytes.length == 8 ? ByteBuffer.wrap(bytes).getLong() : parse(bytes);
        ((DateTimeColumn) column).add(micros >= MIN && micros < MAX ? (Double) (double) (micros + EPOCH_2000 - OFFSET)
                : convert(resultSet.getObject(index), columnMeta));
    }

    // "2020-01-31 12:34:56" and up to 6 digits of a fraction, as microseconds since 2000; the least long for anything else
    static long parse(byte[] s) {
        if (s.length < 19 || s.length == 20 || s.length > 26 || s.length > 19 && s[19] != '.' || s[4] != '-' || s[s.length - 1] > '9')
            return Long.MIN_VALUE;
        long day = LocalDate.of(number(s, 0, 4), number(s, 5, 7), number(s, 8, 10)).toEpochDay();
        long seconds = day * 86400 + number(s, 11, 13) * 3600 + number(s, 14, 16) * 60 + number(s, 17, 19);
        return seconds * 1_000_000 - EPOCH_2000 + (s.length == 19 ? 0 : (long) number(s, 20, s.length) * POWERS[26 - s.length]);
    }

    private static int number(byte[] s, int from, int to) {
        int n = 0;
        for (int i = from; i < to; i++)
            n = n * 10 + s[i] - '0';
        return n;
    }
}
