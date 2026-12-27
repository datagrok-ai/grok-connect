package grok_connect.managers.float_column;

import grok_connect.managers.float_column.converters.DoubleTypeConverter;
import grok_connect.resultset.ColumnMeta;
import serialization.Column;
import serialization.FloatColumn;
import java.sql.ResultSet;
import java.sql.SQLException;

/// Reads `float8` from the text the server sent: Double.parseDouble takes several times longer.
public class PostgresFloatColumnManager extends DefaultFloatColumnManager {
    private static final double[] POWERS = new double[23];

    static {
        for (int i = 0; i < POWERS.length; i++)
            POWERS[i] = Double.parseDouble("1e" + i);
    }

    @Override
    public void readFast(ResultSet resultSet, int index, Column<?> column, ColumnMeta columnMeta) throws SQLException {
        float value = columnMeta.getTypeName().equals("float8") ? parse(resultSet.getBytes(index)) : Float.NaN;
        if (Float.isNaN(value))
            super.readFast(resultSet, index, column, columnMeta);
        else
            ((FloatColumn) column).add(value);
    }

    /// The nearest double of [s] as a float; NaN when it is to be read the usual way: not plain digits, too many of them,
    /// or 8 bytes, which may be the binary format.
    static float parse(byte[] s) {
        if (s == null || s.length == 8)
            return Float.NaN;
        long digits = 0;
        int count = 0, point = -1, from = s.length > 0 && s[0] == '-' ? 1 : 0;
        for (int i = from; i < s.length; i++)
            if (s[i] == '.' && point < 0)
                point = i;
            else if (s[i] < '0' || s[i] > '9' || ++count > 18)
                return Float.NaN;
            else
                digits = digits * 10 + s[i] - '0';
        if (count == 0)
            return Float.NaN;
        double value = (from == 1 ? -1.0 : 1.0) * digits / POWERS[point < 0 ? 0 : s.length - point - 1];
        // [value] may be a bit off the nearest double: used when all around it give one float
        float low = DoubleTypeConverter.narrow(value * (1 - 0x1p-51)), high = DoubleTypeConverter.narrow(value * (1 + 0x1p-51));
        return low == high ? low : Float.NaN;
    }
}
