package grok_connect.resultset;

import grok_connect.managers.datetime_column.DefaultDateTimeColumnManager;
import grok_connect.managers.float_column.converters.DoubleTypeConverter;
import org.postgresql.jdbc.TimestampUtils;
import serialization.BoolColumn;
import serialization.Column;
import serialization.DateTimeColumn;
import serialization.FloatColumn;
import serialization.IntColumn;
import serialization.StringColumn;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.ZoneId;
import java.util.Date;
import java.util.TimeZone;
import java.util.stream.IntStream;

/// Parses values as the Postgres server sends them: text, or binary from about the fifth run of a query on a connection.
/// The results are those of the driver, in a fraction of its time.
interface PostgresValues {
    long DAY = 86_400_000_000L;
    long EPOCH_2000 = 10_957 * DAY;
    // 1590 to 9999, and not infinity: java.sql.Timestamp counts days before 1583 by the Julian calendar
    long MIN = -138_427 * DAY;
    long MAX = 2_932_897 * DAY;
    double[] POWERS = IntStream.range(0, 23).mapToDouble(i -> Double.parseDouble("1e" + i)).toArray();
    PostgresValues STRING = (s, column) -> ((StringColumn) column).addUtf8(s);

    void add(byte[] s, Column<?> column) throws SQLException;

    /// Null for types left to the driver.
    static PostgresValues of(String type, boolean binary) {
        switch (type) {
            case "int2", "int4", "serial", "smallserial":
                return (s, column) -> ((IntColumn) column).add(s == null ? IntColumn.None : binary ? (int) big(s, 0, s.length) : integer(s));
            case "bool":
                return (s, column) -> ((BoolColumn) column).add(s != null && s[0] == (binary ? 1 : 't'));
            case "float4", "float8", "numeric":
                return (s, column) -> {
                    FloatColumn floats = (FloatColumn) column;
                    if (s == null)
                        floats.add(null);
                    else if (!binary)
                        floats.add(number(s, type));
                    else if (type.equals("numeric"))
                        floats.add(numeric(s));
                    else
                        floats.add(s.length == 4 ? ByteBuffer.wrap(s).getFloat() : DoubleTypeConverter.narrow(ByteBuffer.wrap(s).getDouble()));
                };
            case "date", "timestamp", "timestamptz":
                // java.sql.Timestamp has its own rules for times that a clock change skips or repeats
                if (!ZoneId.systemDefault().getRules().isFixedOffset())
                    return null;
                long offset = type.equals("timestamptz") ? 0 : TimeZone.getDefault().getRawOffset() * 1000L;
                TimestampUtils driver = new TimestampUtils(false, TimeZone::getDefault);
                return (s, column) -> {
                    DateTimeColumn dates = (DateTimeColumn) column;
                    long micros = s == null ? MAX : binary ? binaryTime(s) : time(s);
                    dates.add(s == null ? null : (Double) (micros >= MIN && micros < MAX ? (double) (micros - offset) : driverTime(driver, s, type, binary)));
                };
            default:
                return null;
        }
    }

    private static double driverTime(TimestampUtils driver, byte[] s, String type, boolean binary) throws SQLException {
        TimeZone zone = TimeZone.getDefault();
        // the driver's parser is of one connection, so of one thread; a column has its own, but chunks share it
        synchronized (driver) {
            Date date = type.equals("date") ? binary ? driver.toDateBin(zone, s) : driver.toDate(null, s)
                    : binary ? driver.toTimestampBin(zone, s, type.equals("timestamptz")) : driver.toTimestamp(null, s);
            return new DefaultDateTimeColumnManager().convert(date, null);
        }
    }

    private static long big(byte[] s, int from, int to) {
        long value = s[from];
        for (int i = from + 1; i < to; i++)
            value = value << 8 | s[i] & 0xFF;
        return value;
    }

    private static int digits(byte[] s, int from, int to) {
        int n = 0;
        for (int i = from; i < to; i++)
            n = n * 10 + s[i] - '0';
        return n;
    }

    private static int integer(byte[] s) {
        return s[0] == '-' ? -digits(s, 1, s.length) : digits(s, 0, s.length);
    }

    /// Microseconds, or days for a date, since 2000, as microseconds since 1970.
    private static long binaryTime(byte[] s) {
        long value = big(s, 0, s.length);
        return Math.abs(value) > (s.length == 4 ? MAX / DAY : MAX) ? MAX : (s.length == 4 ? value * DAY : value) + EPOCH_2000;
    }

    /// "2020-01-31", then maybe " 12:34:56", ".123456" and a zone "+05", "-03:30", as microseconds since 1970; MAX for other forms.
    private static long time(byte[] s) {
        if (s.length < 10 || s[4] != '-' || s[s.length - 1] > '9')
            return MAX;
        int year = digits(s, 0, 4), month = digits(s, 5, 7), day = digits(s, 8, 10);
        // years begin in March, so that February's days come last
        int y = month > 2 ? year : year - 1, m = month > 2 ? month - 3 : month + 9;
        long days = y * 365L + y / 4 - y / 100 + y / 400 + (m * 153 + 2) / 5 + day - 719_469;
        if (s.length == 10)
            return days * DAY;
        long seconds = days * 86400 + digits(s, 11, 13) * 3600 + digits(s, 14, 16) * 60 + digits(s, 17, 19);
        int at = 19, micros = 0;
        if (at < s.length && s[at] == '.')
            for (int unit = 100_000; ++at < s.length && s[at] >= '0' && s[at] <= '9'; unit /= 10)
                micros += (s[at] - '0') * unit;
        int zone = 0;
        for (int i = at + 1, unit = 3600; i < s.length; i += 3, unit /= 60)
            zone += digits(s, i, i + 2) * unit;
        return (seconds + (at < s.length && s[at] == '-' ? zone : -zone)) * 1_000_000 + micros;
    }

    /// Decimal digits as a float.
    private static float number(byte[] s, String type) {
        long digits = 0;
        int count = 0, point = -1, from = s[0] == '-' ? 1 : 0, i = from;
        for (; i < s.length && count <= 18; i++)
            if (s[i] == '.')
                point = i;
            else if (s[i] < '0' || s[i] > '9')
                break;
            else {
                digits = digits * 10 + s[i] - '0';
                count++;
            }
        float value = i < s.length || count > 18 ? Float.NaN : scaled(digits, point < 0 ? 0 : point + 1 - s.length);
        if (!Float.isNaN(value))
            return from == 1 ? -value : value;
        String text = new String(s, StandardCharsets.US_ASCII);
        return type.equals("float4") ? Float.parseFloat(text) : type.equals("numeric") && s[s.length - 1] <= '9'
                ? new BigDecimal(text).floatValue() : DoubleTypeConverter.narrow(Double.parseDouble(text));
    }

    /// The binary form of numeric: digits of base 10,000.
    private static float numeric(byte[] s) {
        int count = (int) big(s, 0, 2) & 0xFFFF, exponent = 4 * ((int) big(s, 2, 4) - count + 1), sign = (int) big(s, 4, 6) & 0xFFFF;
        if (sign > 0x4000)
            return sign == 0xD000 ? Float.POSITIVE_INFINITY : sign == 0xF000 ? Float.NEGATIVE_INFINITY : Float.NaN;
        long digits = 0;
        for (int i = 0; i < Math.min(count, 4); i++)
            digits = digits * 10_000 + big(s, 8 + i * 2, 10 + i * 2);
        float value = count > 4 ? Float.NaN : scaled(digits, count == 0 ? 0 : exponent);
        if (Float.isNaN(value)) {
            BigInteger all = BigInteger.ZERO;
            for (int i = 0; i < count; i++)
                all = all.multiply(BigInteger.valueOf(10_000)).add(BigInteger.valueOf(big(s, 8 + i * 2, 10 + i * 2)));
            value = new BigDecimal(all, -exponent).floatValue();
        }
        return sign == 0 ? value : -value;
    }

    /// [digits] times ten to the [exponent]; NaN when that may be nearest to another float: the double here can be a bit off
    /// the nearest one, so those around it must all give one float.
    private static float scaled(long digits, int exponent) {
        if (exponent < -22 || exponent > 22)
            return Float.NaN;
        double value = exponent < 0 ? digits / POWERS[-exponent] : digits * POWERS[exponent];
        float low = DoubleTypeConverter.narrow(value * (1 - 0x1p-51)), high = DoubleTypeConverter.narrow(value * (1 + 0x1p-51));
        return low == high ? low : Float.NaN;
    }
}
