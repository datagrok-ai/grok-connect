package grok_connect.resultset;

import grok_connect.managers.datetime_column.DefaultDateTimeColumnManager;
import grok_connect.managers.float_column.converters.DoubleTypeConverter;
import grok_connect.providers.PostgresDataProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.core.Tuple;
import org.postgresql.jdbc.TimestampUtils;
import serialization.BufferAccessor;
import serialization.Column;
import serialization.DataFrame;
import serialization.DateTimeColumn;
import serialization.FloatColumn;
import serialization.IntColumn;
import serialization.StringColumn;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.TimeZone;

class PostgresValuesTest {
    private final TimeZone zone = TimeZone.getDefault();

    @BeforeEach
    void setZone() {
        TimeZone.setDefault(TimeZone.getTimeZone("GMT+05:30"));
    }

    @AfterEach
    void restoreZone() {
        TimeZone.setDefault(zone);
    }

    private static <T> T read(String type, boolean binary, byte[] value, Column<T> column) {
        return new UnparsedColumn<>(column, PostgresValues.of(type, binary), List.of(new Tuple(new byte[][]{value})), 0).get(0);
    }

    private static float number(String type, String s) {
        return read(type, false, s.getBytes(StandardCharsets.US_ASCII), new FloatColumn("a"));
    }

    private static void check(String s) {
        Assertions.assertEquals(DoubleTypeConverter.narrow(Double.parseDouble(s)), number("float8", s), s);
        Assertions.assertEquals(new BigDecimal(s).floatValue(), number("numeric", s), s);
        Assertions.assertEquals(Float.parseFloat(s), number("float4", s), s);
    }

    @Test
    void numbersAreThoseOfTheDriver() {
        Random random = new Random(1);
        for (int i = 0; i < 100_000; i++) {
            double value = (random.nextDouble() - 0.5) * Math.pow(10, random.nextInt(16) - 3);
            // halfway between two floats, and the doubles next to it
            float f = (float) value;
            double half = ((double) f + Math.nextUp(f)) / 2;
            for (double d : new double[]{value, half, Math.nextUp(half), Math.nextDown(half), f})
                check(new BigDecimal(Double.toString(d)).toPlainString());
        }
        for (String s : new String[]{"0", "-0.5", "999999999999999999", "1234567890123456789", "0.000000000000000001", "1e+30", "4.9e-324", "1e300"})
            check(s);
        Assertions.assertEquals(Float.NEGATIVE_INFINITY, number("numeric", "-Infinity"));
        Assertions.assertTrue(Float.isNaN(number("float8", "NaN")));
    }

    @Test
    void binaryNumbers() {
        // -12345.678: digits 1, 2345, 6780 of base 10,000, the first of weight 1
        ByteBuffer numeric = ByteBuffer.allocate(14);
        for (int part : new int[]{3, 1, 0x4000, 3, 1, 2345, 6780})
            numeric.putShort((short) part);
        Assertions.assertEquals(-12345.678f, read("numeric", true, numeric.array(), new FloatColumn("a")));
        // 32,768 digits of base 10,000: the count is not signed
        ByteBuffer longest = ByteBuffer.allocate(8 + 2 * 32_768).putShort((short) 32_768).putShort((short) 32_767).putShort((short) 0).putShort((short) 0).putShort((short) 1);
        Assertions.assertEquals(Float.POSITIVE_INFINITY, read("numeric", true, longest.array(), new FloatColumn("a")));
        Assertions.assertEquals(-5, read("int4", true, ByteBuffer.allocate(4).putInt(-5).array(), new IntColumn("a")));
        Assertions.assertEquals(Integer.MIN_VALUE, read("int4", false, "-2147483648".getBytes(StandardCharsets.US_ASCII), new IntColumn("a")));
        Assertions.assertEquals(IntColumn.None, read("int4", true, null, new IntColumn("a")));
    }

    @Test
    void timesAreThoseOfTheDriver() throws SQLException {
        TimestampUtils driver = new TimestampUtils(false, TimeZone::getDefault);
        DefaultDateTimeColumnManager manager = new DefaultDateTimeColumnManager();
        for (String s : new String[]{"2024-02-29 12:34:56.789012", "2000-03-01 00:00:00", "1969-12-31 23:59:59.9", "1590-01-01 00:00:00", "1582-10-04 00:00:00",
                "0044-03-15 00:00:00 BC", "9999-12-31 23:59:59.999999", "12024-01-01 00:00:00", "infinity", "-infinity"}) {
            byte[] text = s.getBytes(StandardCharsets.US_ASCII);
            Assertions.assertEquals(manager.convert(driver.toTimestamp(null, text), null), read("timestamp", false, text, new DateTimeColumn("a")), s);
        }
        for (String s : new String[]{"2024-02-29 12:34:56.789+00", "2024-02-29 12:34:56-03:30", "1890-01-01 00:00:00+05:53:28"}) {
            byte[] text = s.getBytes(StandardCharsets.US_ASCII);
            Assertions.assertEquals(manager.convert(driver.toTimestamp(null, text), null), read("timestamptz", false, text, new DateTimeColumn("a")), s);
        }
        for (long micros : new long[]{0, 1, -1, 762_525_296_789_012L, -13_000_000_000_000_000L, -14_000_000_000_000_000L, 252_455_616_000_000_000L, Long.MAX_VALUE, Long.MIN_VALUE}) {
            byte[] binary = ByteBuffer.allocate(8).putLong(micros).array();
            for (boolean instant : new boolean[]{false, true})
                Assertions.assertEquals(manager.convert(driver.toTimestampBin(TimeZone.getDefault(), binary, instant), null),
                        read(instant ? "timestamptz" : "timestamp", true, binary, new DateTimeColumn("a")), "" + micros);
        }
        for (int days : new int[]{0, -1, 9000, -200_000, 3_000_000, 213_503_983, Integer.MAX_VALUE, Integer.MIN_VALUE}) {
            byte[] binary = ByteBuffer.allocate(4).putInt(days).array();
            Assertions.assertEquals(manager.convert(driver.toDateBin(TimeZone.getDefault(), binary), null), read("date", true, binary, new DateTimeColumn("a")), "" + days);
        }
    }

    @Test
    void rowsHeldCountAsMemory() {
        byte[] value = "1".repeat(10_000).getBytes(StandardCharsets.US_ASCII);
        Column<?> column = new UnparsedColumn<>(new FloatColumn("a"), PostgresValues.of("numeric", false), Collections.nCopies(5000, new Tuple(new byte[][]{value})), 0);
        Assertions.assertTrue(column.memoryInBytes() >= 50_000_000);
    }

    /// A few rows of long text take their turn on the pool, not the thread of their query.
    @Test
    void longTextOfFewRowsIsEncodedOnThePool() {
        List<String> threads = Collections.synchronizedList(new ArrayList<>());
        StringColumn text = new StringColumn("a") {
            @Override
            public void encode(BufferAccessor buf) {
                threads.add(Thread.currentThread().getName());
                super.encode(buf);
            }
        };
        for (int length : new int[]{20_000, 10}) {
            byte[] value = "a".repeat(length).getBytes(StandardCharsets.US_ASCII);
            DataFrame table = new DataFrame();
            text.empty();
            table.addColumn(new UnparsedColumn<>(text, PostgresValues.STRING, Collections.nCopies(100, new Tuple(new byte[][]{value})), 0));
            new BufferAccessor().writeDataFrame(table);
        }
        Assertions.assertEquals(2, threads.size());
        Assertions.assertTrue(threads.get(0).startsWith("encode-"), threads.get(0));
        Assertions.assertEquals(Thread.currentThread().getName(), threads.get(1));
    }

    /// As [QueryManager.dryRun] asks a manager that has read nothing.
    @Test
    void noColumnsBeforeAQuery() {
        Assertions.assertNull(new PostgresDataProvider().getResultSetManager().getProcessedColumns());
    }

    @Test
    void timesOfAZoneWithClockChangesAreLeftToTheDriver() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
        Assertions.assertNull(PostgresValues.of("timestamp", false));
    }
}
