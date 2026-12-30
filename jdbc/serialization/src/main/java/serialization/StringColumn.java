package serialization;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class StringColumn extends AbstractColumn<String> {
    private static final String TYPE = Types.STRING;

    // Strings, or their UTF-8 as the database sent it (addUtf8)
    private Object[] data;
    private int[] idxs;
    private List<String> categories;

    // Decoded categorical state (set by decode): resolve get(idx) via
    // categories[catIndexes[idx]] WITHOUT re-categorizing / re-sorting.
    private int[] catIndexes;
    private boolean decoded;

    public StringColumn(String name) {
        super(name);
        data = new Object[initColumnSize];
    }

    public StringColumn(String name, int initColumnSize) {
        super(name, initColumnSize);
        data = new Object[initColumnSize];
    }

    public StringColumn(String name, String[] values) {
        super(name);
        data = new Object[initColumnSize];
        addAll(values);
    }

    @Override
    public String getType() {
        return TYPE;
    }

    @Override
    public void empty() {
        length = 0;
        decoded = false;
        catIndexes = null;
        data = new Object[initColumnSize];
        categorize();
    }

    @Override
    public void encode(BufferAccessor buf) {
        if (CruxDdt.encode(buf.laterPart ? CruxDdt.KIND_STRING_PART : CruxDdt.KIND_STRING, this, buf))
            return;
        materialize();
        categorize();
        // string:tokens (id 4, GROK-20761) vs plain categories (id 0): the row->category index
        // column costs the same either way, so compare the category payloads only.
        serialization.codecs.StringTokens tokens = IntColumn.ADVANCED_ENCODERS && IntColumn.WRITER_LEVEL >= 2
                ? serialization.codecs.StringTokens.analyze(categories) : null;
        if (tokens != null && tokens.estimate() < categoriesPayloadSize()) {
            buf.writeInt32(4);
            tokens.encode(buf);
        }
        else {
            buf.writeInt32(0);
            buf.writeStringList(categories.toArray(new String[0]));
        }
        new IntColumn("", idxs).encode(buf);
    }

    // Mirrors Dart's _StringCategoriesEncoder.estimate (StringList framing + per-category cost),
    // minus the shared index column.
    private int categoriesPayloadSize() {
        int size = 26;
        for (String c : categories)
            size += c.length() + 4;
        return size;
    }

    // The id-0 payload estimate for this column used as a nested string:tokens part:
    // categories + best index encoding (the nested payload carries its own index column).
    public int estimateCategoriesPayload() {
        materialize();
        categorize();
        return categoriesPayloadSize() + 4 + IntColumn.Encoding.choose(idxs, idxs.length).size;
    }

    // Plain id-0 payload; used for nested string:tokens parts, which are never tokens
    // themselves (mirrors Dart's StringTokensEncoder._nesting guard).
    public void encodeCategories(BufferAccessor buf) {
        materialize();
        categorize();
        buf.writeInt32(0);
        buf.writeStringList(categories.toArray(new String[0]));
        new IntColumn("", idxs).encode(buf);
    }

    @Override
    public void decode(BufferAccessor buf) {
        int id = buf.readInt32();
        String[] cats;
        switch (id) {
            case 0: // categories: StringList + nested int column of indices.
                cats = buf.readStringList();
                break;
            case 1: // prefixes: common prefix + per-category postfixes.
                cats = decodePrefixes(buf);
                break;
            case 2: // squash: fixed-length strings squashed by differing positions.
                cats = serialization.codecs.StringSquash.decode(buf);
                break;
            case 3: // zlib (write-disabled, read-supported for old blobs).
                cats = decodeZlib(buf);
                break;
            case 4: // tokens: literal / int / long-int / string parts (GROK-20761).
                cats = serialization.codecs.StringTokens.decode(buf, name);
                break;
            case 5: // strz: compressed sorted categories (writer level 3; decode only in Java).
                cats = decodeStrz(buf, name);
                break;
            default:
                throw new RuntimeException("decoding " + name + ": string encoder " + id + " not supported");
        }
        // All string encoders finish with a nested int column of row -> category indices.
        IntColumn intCol = new IntColumn("", 0);
        intCol.decode(buf);
        int[] indices = (int[]) intCol.toArray();
        if (id == 5)
            checkIndexes(name, indices, cats.length);
        adoptDecoded(cats, indices);
    }

    // As StringStrzEncoder.decode (string_column_encoders.dart): every row's category in range.
    static void checkIndexes(String name, int[] indices, int n) {
        for (int i = 0; i < indices.length; i++)
            if (indices[i] < 0 || indices[i] >= n)
                throw new serialization.codecs.Strz.FormatException("decoding " + name + ": string:strz row " + i
                        + " has category " + indices[i] + " of " + n);
    }

    // string:strz (id 5) up to, but not including, the trailing indices int column:
    //   int8 version = 1, int32 emptyCatIdx (-1: no empty string; it sorts last),
    //   int32 N, N bytes: the strz blob (serialization.codecs.Strz) of the categories in Dart order.
    // Read as the Dart reader reads it (StringStrzEncoder.decode, strz.dart StrzReader): the blob is
    // checked when opened, its strings decoded without checking them against the header's totals
    // (as Dart: malformed UTF-8 is replaced, not rejected). emptyCatIdx is -1, or strings - 1 with
    // the last string empty; anything else throws (Dart accepts any index in [-1, strings), the
    // core side is to reject the rest too). A damaged blob throws Strz.FormatException.
    static String[] decodeStrz(BufferAccessor buf, String name) {
        int version = buf.readInt8();
        if (version != 1)
            throw new RuntimeException("decoding " + name + ": string:strz version " + version + " not supported");
        int emptyCatIdx = buf.readInt32();
        int len = buf.readInt32();
        if (len < 0 || len > buf.remaining())
            throw new serialization.codecs.Strz.FormatException("decoding " + name + ": blob length " + len
                    + ", " + buf.remaining() + " bytes left");
        serialization.codecs.Strz strz = serialization.codecs.Strz.open(buf.array(), buf.bufPos, len);
        buf.bufPos += len;
        String[] cats = strz.decodeAll();
        int n = cats.length;
        if (emptyCatIdx == -1 || (emptyCatIdx == n - 1 && cats[n - 1].isEmpty()))
            return cats;
        throw new serialization.codecs.Strz.FormatException("decoding " + name + ": empty category index "
                + emptyCatIdx + " of " + n + (emptyCatIdx == n - 1 ? ", the last string is not empty" : ""));
    }

    // Ports StringPrefixEncoder.decode (string_column_encoders.dart:99-137) up to,
    // but not including, the trailing indices int column (read by the caller).
    private static String[] decodePrefixes(BufferAccessor buf) {
        String prefix = buf.readString();
        int length = buf.readInt32();
        boolean transpose = buf.readInt8() == 1;
        int[] lengths;
        if (transpose)
            lengths = new int[]{ buf.readInt32() };
        else {
            IntColumn lc = new IntColumn("", 0);
            lc.decode(buf);
            lengths = (int[]) lc.toArray();
        }
        int archive = buf.readInt8();
        byte[] bytes = buf.readUint8List();
        if (archive == ColumnEncoderArchiveType.ARCHIVE_TYPE_ZLIB)
            bytes = Zlib.inflate(bytes);
        String[] postfixes = serialization.codecs.StringListBytes.decode(bytes, length, lengths, transpose);
        String[] cats = new String[postfixes.length];
        for (int i = 0; i < postfixes.length; i++)
            cats[i] = postfixes[i].equals("$&") ? "" : prefix + postfixes[i];
        return cats;
    }

    // Ports StringZLibEncoder.decode (string_column_encoders.dart:224-250) up to,
    // but not including, the trailing indices int column (read by the caller). The
    // zlib bytes precede the indices column on the wire and building the categories
    // does not depend on the indices, so the read order is preserved.
    private static String[] decodeZlib(BufferAccessor buf) {
        int length = buf.readInt32();
        boolean transpose = buf.readInt8() == 1;
        int[] lengths;
        if (transpose)
            lengths = new int[]{ buf.readInt32() };
        else {
            IntColumn lc = new IntColumn("", 0);
            lc.decode(buf);
            lengths = (int[]) lc.toArray();
        }
        byte[] decoded = Zlib.inflate(buf.readUint8List());
        return serialization.codecs.StringListBytes.decode(decoded, length, lengths, transpose);
    }

    // Adopts decoded categories + indices directly (no re-sort).
    void adoptDecoded(String[] cats, int[] indices) {
        categories = new ArrayList<>(Arrays.asList(cats));
        catIndexes = indices;
        length = indices.length;
        decoded = true;
        data = null;
    }

    @Override
    public void add(String value) {
        materialize();
        ensureSpace(1);
        data[length++] = value;
    }

    /// Adds a value given as UTF-8 (null: missing). The array is kept: no String is made if [CruxDdt] encodes the column.
    public void addUtf8(byte[] value) {
        add("");
        if (value != null)
            data[length - 1] = value;
    }

    byte[] getUtf8(int idx) {
        if (!decoded && data[idx] instanceof byte[] bytes)
            return bytes;
        String value = get(idx);
        return (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void addAll(String[] values) {
        materialize();
        ensureSpace(values.length);
        for (String value : values)
            data[length++] = value;
    }

    @Override
    public String get(int idx) {
        if (decoded)
            return categories.get(catIndexes[idx]);
        return data[idx] instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : (String) data[idx];
    }

    @Override
    public void set(int index, String value) {
        materialize();
        data[index] = value;
    }

    @Override
    public long memoryInBytes() {
        return textLength() * 2 + (decoded ? (long) catIndexes.length * 4 : (long) data.length * 16);
    }

    /// Characters (bytes, where they came as bytes) of the values, of the categories once decoded.
    long textLength() {
        long size = 0;
        if (decoded) {
            for (String s : categories)
                if (s != null)
                    size += s.length();
            return size;
        }
        for (Object value : data)
            if (value != null)
                size += value instanceof byte[] bytes ? bytes.length : ((String) value).length();
        return size;
    }

    @Override
    public boolean isNone(int idx) {
        String v = get(idx);
        return v == null || v.equals("");
    }

    @Override
    public Object toArray() {
        String[] arr = new String[length];
        for (int i = 0; i < length; i++)
            arr[i] = get(i);
        return arr;
    }

    private void ensureSpace(int extraLength) {
        if (length + extraLength > data.length) {
            Object[] newData = new Object[data.length * 2 + Math.max(0, length + extraLength - data.length * 2)];
            System.arraycopy(data, 0, newData, 0, data.length);
            data = newData;
        }
    }

    // Rebuilds the flat [data] array from decoded categorical state so mutating /
    // re-encoding paths keep working after a decode.
    private void materialize() {
        if (!decoded)
            return;
        data = Arrays.copyOf((Object[]) toArray(), length, Object[].class);
        catIndexes = null;
        decoded = false;
    }

    private void categorize() {
        Map<String, Integer> categoryMap = new HashMap<>();
        int[] tempIdxs = new int[length];

        for (int n = 0; n < length; n++) {
            String value = data[n] == null ? "" : get(n);
            data[n] = value;
            tempIdxs[n] = categoryMap.computeIfAbsent(value, k -> categoryMap.size());
        }

        categories = new ArrayList<>(categoryMap.keySet());
        categories.sort((a, b) -> {
            if (a.isEmpty() && b.isEmpty()) return 0;
            if (a.isEmpty()) return 1;
            if (b.isEmpty()) return -1;
            return a.compareTo(b);
        });

        int[] remap = new int[categoryMap.size()];
        for (int i = 0; i < categories.size(); i++)
            remap[categoryMap.get(categories.get(i))] = i;

        for (int n = 0; n < length; n++)
            tempIdxs[n] = remap[tempIdxs[n]];
        idxs = tempIdxs;
    }
}
