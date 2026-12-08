package grok_connect.managers.string_column;

import grok_connect.resultset.ColumnMeta;
import grok_connect.resultset.DefaultResultSetManager;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import java.util.Arrays;

class ArrayTypeConverterTest {
    private static final ColumnMeta META = new ColumnMeta(java.sql.Types.BINARY, "BINARY", 0, 0, "bin", 1);

    private static String convert(Object value) {
        return new DefaultStringColumnManager().convert(value, META);
    }

    @Test
    void binaryColumnsFallBackToTheStringManager() {
        Assertions.assertTrue(DefaultResultSetManager.getDefaultManager().getApplicableColumnManager(META) instanceof DefaultStringColumnManager);
    }

    @Test
    void byteArrays() {
        Assertions.assertEquals("[]", convert(new byte[0]));
        Assertions.assertEquals("[-1, -128, 0, 127]", convert(new byte[] {-1, -128, 0, 127}));
        byte[] all = new byte[256];
        for (int i = 0; i < all.length; i++)
            all[i] = (byte) i;
        Assertions.assertEquals(Arrays.toString(all), convert(all));
    }

    @Test
    void otherArrays() {
        Assertions.assertEquals("[1, -2, 3]", convert(new int[] {1, -2, 3}));
        Assertions.assertEquals("[a, b]", convert(new String[] {"a", "b"}));
        Assertions.assertEquals("[[1, -1], [2], x]", convert(new Object[] {new byte[] {1, -1}, new int[] {2}, "x"}));
        Assertions.assertEquals("[[1, 2], [], [-3]]", convert(new byte[][] {{1, 2}, {}, {-3}}));
    }
}
