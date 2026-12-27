package serialization;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;

class StringColumnUtf8Test {
    private static final String[] VALUES = {"b", null, "", "\u00e9\ud83d\ude00", "a", "b"};

    private static StringColumn utf8() {
        StringColumn column = new StringColumn("s", 2);
        for (String value : VALUES)
            column.addUtf8(value == null ? null : value.getBytes(StandardCharsets.UTF_8));
        return column;
    }

    private static void check(StringColumn column, String... more) {
        Assertions.assertEquals(VALUES.length + more.length, column.getLength());
        for (int i = 0; i < column.getLength(); i++) {
            String expected = i < VALUES.length ? VALUES[i] : more[i - VALUES.length];
            Assertions.assertEquals(expected == null ? "" : expected, column.get(i));
        }
    }

    @Test
    void bytesReadAsTheirStrings() {
        check(utf8());
        Assertions.assertTrue(utf8().isNone(1));
        Assertions.assertTrue(utf8().isNone(2));
        Assertions.assertTrue(utf8().memoryInBytes() > 0);
    }

    @Test
    void bytesAndStringsMix() {
        StringColumn column = utf8();
        column.add("x");
        column.addUtf8("y".getBytes(StandardCharsets.UTF_8));
        column.addUtf8(null);
        column.addAll(new String[]{"z"});
        check(column, "x", "y", null, "z");
        column.set(0, "changed");
        Assertions.assertEquals("changed", column.get(0));
        column.empty();
        Assertions.assertEquals(0, column.getLength());
        column.addUtf8("again".getBytes(StandardCharsets.UTF_8));
        Assertions.assertEquals("again", column.get(0));
    }

    @Test
    void encodesAsTheSameStrings() {
        StringColumn strings = new StringColumn("s");
        for (String value : VALUES)
            strings.add(value == null ? "" : value);
        BufferAccessor a = new BufferAccessor(), b = new BufferAccessor();
        strings.encode(a);
        utf8().encode(b);
        Assertions.assertArrayEquals(a.toUint8List(), b.toUint8List());
    }
}
