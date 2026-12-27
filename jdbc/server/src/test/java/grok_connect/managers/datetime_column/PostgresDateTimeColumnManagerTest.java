package grok_connect.managers.datetime_column;

import grok_connect.resultset.ColumnMeta;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import serialization.DateTimeColumn;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;

class PostgresDateTimeColumnManagerTest {
    private static final PostgresDateTimeColumnManager MANAGER = new PostgresDateTimeColumnManager();
    private static final ColumnMeta META = new ColumnMeta(java.sql.Types.TIMESTAMP, "timestamp", 0, 0, "t", 1);

    private static Double read(byte[] bytes, Timestamp object) throws SQLException {
        DateTimeColumn column = new DateTimeColumn("t", 1);
        MANAGER.readFast((ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> method.getName().equals("getBytes") ? bytes : object), 1, column, META);
        return column.isNone(0) ? null : column.get(0);
    }

    // a zone that changes its clocks is left to the driver, so its times are not compared
    @Test
    void valuesAreThoseOfTimestamp() throws SQLException {
        if (!MANAGER.canReadFast(META))
            return;
        for (String text : new String[]{"1583-01-01T00:00", "1969-12-31T23:59:59.999999", "2000-01-01T00:00", "2020-01-31T01:02:03.5", "2020-02-29T12:34:56.789012", "9999-12-31T23:59:59.999999"}) {
            LocalDateTime time = LocalDateTime.parse(text);
            byte[] bytes = ByteBuffer.allocate(8).putLong(ChronoUnit.MICROS.between(LocalDateTime.of(2000, 1, 1, 0, 0), time)).array();
            Assertions.assertEquals(MANAGER.convert(Timestamp.valueOf(time), META), read(bytes, null), text);
            // as the server writes it: no fraction of zero, no zeros after the others
            String sent = Timestamp.valueOf(time).toString().replaceFirst("\\.0$", "");
            Assertions.assertEquals(MANAGER.convert(Timestamp.valueOf(time), META), read(sent.getBytes(StandardCharsets.US_ASCII), null), sent);
        }
    }

    @Test
    void otherValuesAreLeftToTheDriver() throws SQLException {
        Timestamp object = new Timestamp(12345);
        long julian = ChronoUnit.MICROS.between(LocalDateTime.of(2000, 1, 1, 0, 0), LocalDateTime.of(1582, 12, 31, 23, 59));
        for (long micros : new long[]{Long.MAX_VALUE, Long.MIN_VALUE, julian})
            Assertions.assertEquals(MANAGER.convert(object, META), read(ByteBuffer.allocate(8).putLong(micros).array(), object));
        for (String text : new String[]{"infinity", "-infinity", "1582-12-31 23:59:59", "4713-01-01 00:00:00 BC", "4713-01-01 00:00:00.5 BC",
                "4713-01-01 00:00:00.25 BC", "10000-01-01 00:00:00", "12020-01-31 12:34:56.5", "2020-01-31 12:34:56.", "2020-01-31"})
            Assertions.assertEquals(MANAGER.convert(object, META), read(text.getBytes(StandardCharsets.US_ASCII), object), text);
        Assertions.assertNull(read(null, null));
    }
}
