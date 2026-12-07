package grok_connect.managers.string_column.converters;

import grok_connect.managers.Converter;
import java.lang.reflect.Array;

public class ArrayTypeConverter implements Converter<String> {
    @Override
    public String convert(Object value) {
        return getStringArrayRepresentation(value);
    }

    private String getStringArrayRepresentation(Object array) {
        if (array instanceof byte[])
            return getByteArrayRepresentation((byte[]) array);
        int length = Array.getLength(array);
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < length; i++) {
            Object o = Array.get(array, i);
            if (o.getClass().isArray()) {
                builder.append(getStringArrayRepresentation(o));
            } else {
                builder.append(o);
            }
            if (i != length - 1) {
                builder.append(", ");
            }
        }
        builder.append("]");
        return builder.toString();
    }

    // Same text as the reflective path, without its per-byte Array.get and throwaway String from append(Object).
    private static String getByteArrayRepresentation(byte[] bytes) {
        StringBuilder builder = new StringBuilder((int) Math.min(2 + 5L * bytes.length, Integer.MAX_VALUE - 8));
        builder.append('[');
        for (int i = 0; i < bytes.length; i++) {
            if (i != 0)
                builder.append(", ");
            builder.append(bytes[i]);
        }
        return builder.append(']').toString();
    }
}
