package grok_connect.managers.string_column;

import grok_connect.managers.ColumnManager;
import grok_connect.resultset.ColumnMeta;
import grok_connect.resultset.DefaultResultSetManager;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Array;
import java.util.Random;

// A BINARY column (no manager applies, so the string fallback) renders byte[] as "[1, -2, ...]". The byte[] fast
// path must produce exactly the text of the reflective path it replaced, kept here as the reference.
class ArrayTypeConverterTest {
    private static final ColumnMeta META = new ColumnMeta(java.sql.Types.BINARY, "BINARY", 0, 0, "bin", 1);

    private static String reflective(Object array) {
        int length = Array.getLength(array);
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < length; i++) {
            Object o = Array.get(array, i);
            if (o.getClass().isArray())
                builder.append(reflective(o));
            else
                builder.append(o);
            if (i != length - 1)
                builder.append(", ");
        }
        builder.append("]");
        return builder.toString();
    }

    private static String convert(Object value) {
        ColumnManager<String> manager = new DefaultStringColumnManager();
        return manager.convert(value, META);
    }

    private static void assertSameText(Object value) {
        Assertions.assertEquals(reflective(value), convert(value));
    }

    @Test
    void binaryColumnsFallBackToTheStringManager() {
        Assertions.assertTrue(DefaultResultSetManager.getDefaultManager().getApplicableColumnManager(META) instanceof DefaultStringColumnManager);
    }

    @Test
    void nullIsEmptyText() {
        Assertions.assertEquals("", convert(null));
    }

    @Test
    void byteArraysMatchTheReflectivePath() {
        assertSameText(new byte[0]);
        assertSameText(new byte[] {7});
        assertSameText(new byte[] {-1, -128, 0, 127, -42});
        byte[] all = new byte[256];
        for (int i = 0; i < all.length; i++)
            all[i] = (byte) i;
        assertSameText(all);
        byte[] large = new byte[1 << 20];
        new Random(42).nextBytes(large);
        assertSameText(large);
        Assertions.assertEquals("[]", convert(new byte[0]));
        Assertions.assertEquals("[-1, -128, 0, 127]", convert(new byte[] {-1, -128, 0, 127}));
    }

    @Test
    void otherArraysAreUnchanged() {
        assertSameText(new int[] {1, -2, 3});
        assertSameText(new long[0]);
        assertSameText(new String[] {"a", "b"});
        assertSameText(new Integer[] {1, 2});
        assertSameText(new Object[] {new byte[] {1, -1}, new int[] {2}, "x"});
        assertSameText(new byte[][] {{1, 2}, {}, {-3}});
        Assertions.assertEquals("[1, -2, 3]", convert(new int[] {1, -2, 3}));
        Assertions.assertEquals("[]", convert(new long[0]));
        Assertions.assertEquals("[a, b]", convert(new String[] {"a", "b"}));
        Assertions.assertEquals("[1, 2]", convert(new Integer[] {1, 2}));
        Assertions.assertEquals("[[1, -1], [2], x]", convert(new Object[] {new byte[] {1, -1}, new int[] {2}, "x"}));
        Assertions.assertEquals("[[1, 2], [], [-3]]", convert(new byte[][] {{1, 2}, {}, {-3}}));
    }
}
