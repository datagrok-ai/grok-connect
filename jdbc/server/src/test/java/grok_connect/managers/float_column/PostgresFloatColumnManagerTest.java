package grok_connect.managers.float_column;

import grok_connect.managers.float_column.converters.DoubleTypeConverter;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Random;

class PostgresFloatColumnManagerTest {
    private static float parse(String s) {
        return PostgresFloatColumnManager.parse(s.getBytes(StandardCharsets.US_ASCII));
    }

    private static void check(String s) {
        float actual = parse(s);
        if (!Float.isNaN(actual))
            Assertions.assertEquals(DoubleTypeConverter.narrow(Double.parseDouble(s)), actual, s);
    }

    @Test
    void valuesAreThoseOfParseDouble() {
        Random random = new Random(1);
        int read = 0;
        for (int i = 0; i < 300_000; i++) {
            double value = (random.nextDouble() - 0.5) * Math.pow(10, random.nextInt(16) - 3);
            String s = new BigDecimal(Double.toString(value)).toPlainString();
            check(s);
            if (!Float.isNaN(parse(s)))
                read++;
            // halfway between two floats, and the doubles next to it
            float f = (float) value;
            double half = ((double) f + Math.nextUp(f)) / 2;
            for (double d : new double[]{half, Math.nextUp(half), Math.nextDown(half), f})
                check(new BigDecimal(Double.toString(d)).toPlainString());
        }
        Assertions.assertTrue(read > 200_000, "read fast: " + read);
    }

    @Test
    void edges() {
        for (String s : new String[]{"0", "-0", "-0.5", "1", "100000000000000000", "999999999999999999", "0.00000000000000001", "-12345.678901"}) {
            check(s);
            Assertions.assertFalse(Float.isNaN(parse(s)), s);
        }
        for (String s : new String[]{"", "-", ".", "NaN", "Infinity", "-Infinity", "1e300", "4.9e-324", "12.34567", "1.2.3", "1234567890123456789", "0.000000000000000001"})
            Assertions.assertTrue(Float.isNaN(parse(s)), s);
        Assertions.assertTrue(Float.isNaN(PostgresFloatColumnManager.parse(null)));
    }
}
