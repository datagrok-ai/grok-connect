package serialization;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import serialization.codecs.Strz;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

// strz reader (serialization.codecs.Strz) and the string:strz d42 encoder (id 5).
// Golden blobs under resources/strz are copies of the Rust reference fixtures (crux, ddt crate
// tests/fixtures/strz: <name>.strz + <name>.json with the decoded "strings").
public class StrzTest {
    static final String[] GOLDEN = {"empty", "ids", "long_copy", "long_string", "one_empty_string", "proteins_copy",
            "smiles", "smiles_level1", "unicode", "japanese"};

    static Stream<String> golden() {
        return Arrays.stream(GOLDEN);
    }

    static byte[] resource(String path) {
        try (InputStream in = StrzTest.class.getResourceAsStream(path)) {
            Assertions.assertNotNull(in, "missing test resource " + path);
            return in.readAllBytes();
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
    }

    static byte[] blob(String name) {
        return resource("/strz/" + name + ".strz");
    }

    static String[] strings(String name) {
        JsonArray a = JsonParser.parseString(new String(resource("/strz/" + name + ".json"), StandardCharsets.UTF_8))
                .getAsJsonObject().getAsJsonArray("strings");
        String[] s = new String[a.size()];
        for (int i = 0; i < s.length; i++)
            s[i] = a.get(i).getAsString();
        return s;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("golden")
    public void goldenBlobDecodes(String name) {
        byte[] b = blob(name);
        String[] want = strings(name);
        Strz z = Strz.open(b);
        Assertions.assertEquals(want.length, z.size(), name + ": size");
        Assertions.assertArrayEquals(want, z.decodeAll(), name + ": decodeAll");
        Assertions.assertArrayEquals(want, z.decodeAll(true), name + ": decodeAll(checked)");
        for (int i = 0; i < want.length; i++) {
            Assertions.assertEquals(want[i], z.get(i), name + "[" + i + "]");
            Assertions.assertArrayEquals(want[i].getBytes(StandardCharsets.UTF_8), z.getBytes(i), name + "[" + i + "] bytes");
        }
        // backwards, so get() never relies on the previous call's state
        for (int i = want.length - 1; i >= 0; i--)
            Assertions.assertEquals(want[i], z.get(i), name + "[" + i + "] backwards");
        z.verify();
        long bytes = 0, utf16 = 0;
        for (String s : want) {
            bytes += s.getBytes(StandardCharsets.UTF_8).length;
            utf16 += s.length();
        }
        Assertions.assertEquals(bytes, z.totalBytes(), name + ": total bytes");
        Assertions.assertEquals(utf16, z.totalUtf16(), name + ": total UTF-16");
        Assertions.assertThrows(IndexOutOfBoundsException.class, () -> z.get(want.length));
        Assertions.assertThrows(IndexOutOfBoundsException.class, () -> z.get(-1));
    }

    @Test
    public void opensASliceAndAByteBuffer() {
        byte[] b = blob("unicode");
        String[] want = strings("unicode");
        byte[] padded = new byte[b.length + 10];
        System.arraycopy(b, 0, padded, 7, b.length);
        Assertions.assertArrayEquals(want, Strz.open(padded, 7, b.length).decodeAll());
        ByteBuffer bb = ByteBuffer.wrap(padded, 7, b.length).slice();
        Assertions.assertArrayEquals(want, Strz.open(bb).decodeAll());
        ByteBuffer direct = ByteBuffer.allocateDirect(b.length);
        direct.put(b).flip();
        Assertions.assertArrayEquals(want, Strz.open(direct).decodeAll());
        Assertions.assertEquals(0, direct.position());
        Assertions.assertThrows(IllegalArgumentException.class, () -> Strz.open(padded, 7, padded.length));
    }

    @Test
    public void goldenBlobsExerciseTheFormat() {
        // the fixtures cover copies, non-ASCII, the empty string and the zero-string blob
        Assertions.assertFalse(Strz.open(blob("unicode")).isAscii());
        Assertions.assertTrue(Strz.open(blob("ids")).isAscii());
        Assertions.assertEquals(0, Strz.open(blob("empty")).size());
        Assertions.assertTrue((blob("proteins_copy")[5] & 2) != 0, "proteins_copy has the COPY flag");
        Assertions.assertTrue(Strz.open(blob("ids")).blocks() > 1);
    }

    // ---- damaged blobs: open() throws Strz.FormatException, or decoding is total ----

    // Opens [b] and, when it opens, decodes everything every way. Returns whether a
    // FormatException was thrown; any other exception fails the test.
    private static boolean damaged(byte[] b, String what) {
        try {
            Strz z = Strz.open(b);
            z.decodeAll();
            for (int i = 0; i < z.size(); i++)
                z.get(i);
            try {
                z.decodeAll(true);
            } catch (Strz.FormatException e) {
                return true;
            }
            z.verify();
            return false;
        } catch (Strz.FormatException e) {
            return true;
        } catch (Throwable t) {
            throw new AssertionError(what + ": " + t, t);
        }
    }

    @Test
    @Timeout(60)
    public void truncatedOrExtendedBlobsThrow() {
        int cases = 0;
        for (String name : GOLDEN) {
            byte[] b = blob(name);
            for (int len = 0; len < b.length; len++) {
                byte[] t = Arrays.copyOf(b, len);
                Assertions.assertThrows(Strz.FormatException.class, () -> Strz.open(t), name + " cut to " + len);
                cases++;
            }
            Assertions.assertThrows(Strz.FormatException.class, () -> Strz.open(Arrays.copyOf(b, b.length + 1)));
        }
        Assertions.assertTrue(cases > 2000, "cases " + cases);
    }

    @Test
    @Timeout(120)
    public void everyBitFlipIsCaughtOrDecodesTotally() {
        int cases = 0, caught = 0;
        for (String name : GOLDEN) {
            // random letters: almost any flip inside a token decodes to other valid letters
            if (name.equals("long_copy"))
                continue;
            byte[] b = blob(name);
            // every bit of the first 4 KB (header, tables, first blocks), every 13th past it (japanese: 12 KB)
            for (int bit = 0; bit < b.length * 8; bit += bit < 4096 * 8 ? 1 : 13) {
                byte[] t = b.clone();
                t[bit >> 3] ^= (byte) (1 << (bit & 7));
                if (damaged(t, name + " bit " + bit))
                    caught++;
                cases++;
            }
        }
        System.out.println("strz bit flips: " + caught + " of " + cases + " caught by open/decodeAll(true)/verify");
        Assertions.assertTrue(cases > 10000);
        // uncaught: flips that keep the strings valid UTF-8, sorted and of the same lengths (a token's
        // bytes, block padding, the informative rows-per-block byte, ...): about 80% are caught today
        Assertions.assertTrue(caught > cases * 0.7, caught + " of " + cases);
    }

    @Test
    @Timeout(120)
    public void randomDamageIsCaughtOrDecodesTotally() {
        Random rnd = new Random(20261220);
        int cases = 0;
        List<byte[]> blobs = new ArrayList<>();
        for (String name : GOLDEN)
            blobs.add(blob(name));
        // random bytes overwritten
        for (int c = 0; c < 5000; c++) {
            byte[] t = blobs.get(rnd.nextInt(blobs.size())).clone();
            int k = 1 + rnd.nextInt(8);
            for (int x = 0; x < k; x++)
                t[rnd.nextInt(t.length)] = (byte) rnd.nextInt(256);
            damaged(t, "random overwrite " + c);
            cases++;
        }
        // random header fields (u8 / u16 / u32 / u64 at random offsets) over a valid body
        for (int c = 0; c < 3000; c++) {
            byte[] t = blobs.get(rnd.nextInt(blobs.size())).clone();
            int at = rnd.nextInt(64);
            int w = 1 << rnd.nextInt(4);
            for (int x = 0; x < w && at + x < t.length; x++)
                t[at + x] = (byte) (rnd.nextBoolean() ? rnd.nextInt(256) : (rnd.nextBoolean() ? 0xFF : 0));
            damaged(t, "header field " + c);
            cases++;
        }
        // the bit stream replaced with random bits (open succeeds: decoding must be total)
        for (int c = 0; c < 2000; c++) {
            int which = rnd.nextInt(blobs.size());
            byte[] t = blobs.get(which).clone();
            long bitsLen = (t[40] & 0xFF) | (t[41] & 0xFF) << 8 | (t[42] & 0xFF) << 16 | (long) (t[43] & 0xFF) << 24;
            for (int x = (int) (t.length - bitsLen); x < t.length; x++)
                t[x] = (byte) rnd.nextInt(256);
            damaged(t, "random bits " + c);
            cases++;
        }
        // random garbage behind a valid magic and version
        for (int c = 0; c < 2000; c++) {
            byte[] t = new byte[rnd.nextInt(400)];
            rnd.nextBytes(t);
            if (t.length >= 5) {
                t[0] = 'S';
                t[1] = 'T';
                t[2] = 'R';
                t[3] = 'Z';
                t[4] = 1;
            }
            damaged(t, "garbage " + c);
            cases++;
        }
        Assertions.assertEquals(12000, cases);
    }

    @Test
    public void badHeadersThrow() {
        byte[] b = blob("ids");
        byte[] magic = b.clone();
        magic[0] = 'X';
        Assertions.assertThrows(Strz.FormatException.class, () -> Strz.open(magic));
        byte[] version = b.clone();
        version[4] = 2;
        Assertions.assertThrows(Strz.FormatException.class, () -> Strz.open(version));
        byte[] flags = b.clone();
        flags[5] |= 4;
        Assertions.assertThrows(Strz.FormatException.class, () -> Strz.open(flags));
        byte[] reserved = b.clone();
        reserved[60] = 1;
        Assertions.assertThrows(Strz.FormatException.class, () -> Strz.open(reserved));
        Assertions.assertThrows(Strz.FormatException.class, () -> Strz.open(new byte[0]));
    }

    // n empty strings, 255 a block: no tokens, no bits, END the one code.
    private static byte[] emptyStrings(long n) {
        int nb = (int) ((n + 254) / 255);
        byte[] lens = {0x10, (byte) 0xFF, 0, 0};
        byte[] b = new byte[64 + 5 * nb + 4 + lens.length];
        ByteBuffer bb = ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        bb.put(0, "STRZ".getBytes(StandardCharsets.US_ASCII)).put(4, (byte) 1).putInt(8, (int) n).putInt(12, nb)
                .putInt(36, lens.length);
        Arrays.fill(b, 64 + 4 * (nb + 1), 64 + 5 * (nb + 1) - 1, (byte) 255);
        b[64 + 5 * (nb + 1) - 2] = (byte) (n - 255L * (nb - 1));
        bb.put(b.length - lens.length, lens);
        return b;
    }

    // Empty strings take no bits: 2^31 of them fit a 42 MB blob, one past a Java index.
    @Test
    public void stringCountsPastAnIntAreRefused() {
        Strz small = Strz.open(emptyStrings(1000));
        Assertions.assertEquals(1000, small.size());
        Assertions.assertEquals("", small.get(999));
        Strz most = Strz.open(emptyStrings(Integer.MAX_VALUE));
        Assertions.assertEquals(Integer.MAX_VALUE, most.size());
        Assertions.assertEquals("", most.get(Integer.MAX_VALUE - 1));
        Strz.FormatException e = Assertions.assertThrows(Strz.FormatException.class,
                () -> Strz.open(emptyStrings(1L << 31)));
        Assertions.assertTrue(e.getMessage().contains("over 2^31 - 1"), e.getMessage());
        // a forged count on a small blob: refused for the count, before the blocks are read
        byte[] forged = blob("ids");
        ByteBuffer.wrap(forged).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(8, (int) 0xFFFFFFFFL);
        e = Assertions.assertThrows(Strz.FormatException.class, () -> Strz.open(forged));
        Assertions.assertTrue(e.getMessage().contains("over 2^31 - 1"), e.getMessage());
    }

    private static int le32(byte[] b, int i) {
        return java.nio.ByteBuffer.wrap(b, i, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
    }

    private static byte[] claiming(byte[] blob, long maxBlock, long total) {
        byte[] b = blob.clone();
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        bb.putInt(16, (int) maxBlock);
        bb.putLong(24, total);
        return b;
    }

    // A small blob claiming a large block or total is refused at open (no allocation for it); damaged bits at the
    // cap decode to at most MAX_RATIO bytes per byte of each block.
    @Test
    @Timeout(10)
    public void workCapRefusesClaimsPastTheRatio() {
        byte[] blob = blob("smiles");
        int nb = le32(blob, 12), bitsLen = le32(blob, 40), widest = 0;
        for (int i = 0; i < nb; i++)
            widest = Math.max(widest, le32(blob, 64 + 4 * (i + 1)) - le32(blob, 64 + 4 * i));
        long[][] claims = {{1L << 30, 1L << 30}, {1000, 1L << 40}, {1000, (long) Strz.MAX_RATIO * bitsLen + 1},
                {(long) Strz.MAX_RATIO * widest + 1, 1L << 30}};
        for (long[] c : claims) {
            Strz.FormatException e = Assertions.assertThrows(Strz.FormatException.class,
                    () -> Strz.open(claiming(blob, c[0], c[1])), c[0] + " " + c[1]);
            Assertions.assertTrue(e.getMessage().contains("ratio"), e.getMessage());
        }
        byte[] b = claiming(blob, (long) Strz.MAX_RATIO * widest, (long) Strz.MAX_RATIO * bitsLen);
        java.util.Arrays.fill(b, b.length - bitsLen, b.length, (byte) 0xFF);
        Strz z = Strz.open(b);
        long decoded = 0;
        for (String v : z.decodeAll())
            decoded += v.getBytes(StandardCharsets.UTF_8).length;
        Assertions.assertTrue(decoded <= (long) Strz.MAX_RATIO * bitsLen, "decoded " + decoded);
    }

    // ---- d42 string:strz (id 5) ----

    // A string column the test writes as string:strz (id 5), the layout the Dart writer uses:
    // int8 version, int32 emptyCatIdx, int32 N + N blob bytes, then the index int column as
    // _StringCategoriesEncoder (id 0) writes it.
    static final class StrzColumn extends StringColumn {
        final byte[] blob;
        final int emptyCatIdx;
        final int[] idxs;

        StrzColumn(String name, byte[] blob, int emptyCatIdx, int[] idxs) {
            super(name);
            this.blob = blob;
            this.emptyCatIdx = emptyCatIdx;
            this.idxs = idxs;
        }

        @Override
        public int getLength() {
            return idxs.length;
        }

        @Override
        public void encode(BufferAccessor buf) {
            buf.writeInt32(5);
            buf.writeInt8((byte) 1);
            buf.writeInt32(emptyCatIdx);
            buf.writeInt32(blob.length);
            for (byte x : blob)
                buf.writeInt8(x);
            new IntColumn("", idxs).encode(buf);
        }
    }

    private static int[] indexes(int cats, int rows, long seed) {
        Random rnd = new Random(seed);
        int[] idx = new int[rows];
        for (int i = 0; i < rows; i++)
            idx[i] = i < cats ? i : rnd.nextInt(cats);
        return idx;
    }

    private static DataFrame frameWith(StrzColumn col) {
        DataFrame df = new DataFrame();
        df.name = "strz";
        df.addColumn(col);
        df.addColumn(new IntColumn("n", new Integer[col.idxs.length]));
        df.rowCount = col.idxs.length;
        return df;
    }

    private static void assertColumn(String[] cats, int[] idx, DataFrame df) {
        StringColumn s = (StringColumn) df.getColumn("s");
        Assertions.assertEquals(idx.length, s.getLength());
        for (int i = 0; i < idx.length; i++) {
            Assertions.assertEquals(cats[idx[i]], s.get(i), "row " + i);
            Assertions.assertEquals(cats[idx[i]].isEmpty(), s.isNone(i), "row " + i + " none");
        }
        Assertions.assertEquals(idx.length, df.getColumn("n").getLength());
    }

    @Test
    public void id5ColumnDecodes() {
        // unicode: the empty string is the blob's last category
        String[] cats = strings("unicode");
        Assertions.assertEquals("", cats[cats.length - 1]);
        int[] idx = indexes(cats.length, 1000, 1);
        byte[] bytes = frameWith(new StrzColumn("s", blob("unicode"), cats.length - 1, idx)).toByteArray();
        Assertions.assertEquals(5, D42DartFixtureTest.scanEncoderIds(bytes).get("s").intValue());
        assertColumn(cats, idx, DataFrame.fromByteArray(bytes));

        // ids: no empty string
        String[] ids = strings("ids");
        int[] idx2 = indexes(ids.length, 5000, 2);
        assertColumn(ids, idx2, DataFrame.fromByteArray(
                frameWith(new StrzColumn("s", blob("ids"), -1, idx2)).toByteArray()));

        // copies, and the zero-row column over the zero-string blob
        String[] prot = strings("proteins_copy");
        int[] idx4 = indexes(prot.length, 300, 4);
        assertColumn(prot, idx4, DataFrame.fromByteArray(
                frameWith(new StrzColumn("s", blob("proteins_copy"), -1, idx4)).toByteArray()));
        assertColumn(new String[0], new int[0], DataFrame.fromByteArray(
                frameWith(new StrzColumn("s", blob("empty"), -1, new int[0])).toByteArray()));
    }

    @Test
    public void id5ColumnRejectsDamage() {
        String[] cats = strings("smiles");
        int[] idx = indexes(cats.length, 100, 5);
        // a damaged blob (a reserved header byte set)
        byte[] bad = blob("smiles");
        bad[46] = 1;
        byte[] d1 = frameWith(new StrzColumn("s", bad, -1, idx)).toByteArray();
        Assertions.assertThrows(Strz.FormatException.class, () -> DataFrame.fromByteArray(d1));
        // an empty category index that is not the last category
        byte[] d2 = frameWith(new StrzColumn("s", blob("smiles"), 0, idx)).toByteArray();
        Assertions.assertThrows(Strz.FormatException.class, () -> DataFrame.fromByteArray(d2));
        // emptyCatIdx = strings - 1 while the last category is not empty
        byte[] d3 = frameWith(new StrzColumn("s", blob("smiles"), cats.length - 1, idx)).toByteArray();
        Assertions.assertThrows(Strz.FormatException.class, () -> DataFrame.fromByteArray(d3));
        // a blob length past the end of the buffer
        BufferAccessor buf = new BufferAccessor();
        buf.writeInt32(5);
        buf.writeInt8((byte) 1);
        buf.writeInt32(-1);
        buf.writeInt32(1 << 30);
        byte[] d4 = buf.toUint8List();
        Assertions.assertThrows(Strz.FormatException.class, () -> new StringColumn("s", 0).decode(new BufferAccessor(d4)));
        // an unknown version
        BufferAccessor v = new BufferAccessor();
        v.writeInt32(5);
        v.writeInt8((byte) 2);
        byte[] d5 = v.toUint8List();
        RuntimeException e = Assertions.assertThrows(RuntimeException.class,
                () -> new StringColumn("s", 0).decode(new BufferAccessor(d5)));
        Assertions.assertTrue(e.getMessage().contains("strz version"), e.getMessage());
    }

    // As the Dart reader (StringStrzEncoder.decode): a row's category outside [0, strings) throws.
    @Test
    public void id5ColumnRejectsRowsOutOfRange() {
        String[] ids = strings("ids");
        int n = ids.length;
        for (int bad : new int[]{n, -1, Integer.MAX_VALUE, Integer.MIN_VALUE}) {
            int[] idx = indexes(n, 50, 6);
            idx[17] = bad;
            byte[] d = frameWith(new StrzColumn("s", blob("ids"), -1, idx)).toByteArray();
            Strz.FormatException e = Assertions.assertThrows(Strz.FormatException.class,
                    () -> DataFrame.fromByteArray(d), "category " + bad);
            Assertions.assertTrue(e.getMessage().contains("row 17"), e.getMessage());
        }
        // the zero-string blob: any row at all is out of range
        byte[] d0 = frameWith(new StrzColumn("s", blob("empty"), -1, new int[]{0})).toByteArray();
        Assertions.assertThrows(Strz.FormatException.class, () -> DataFrame.fromByteArray(d0));
    }

    // emptyCatIdx is -1, or strings - 1 with the last string empty. Dart rejects outside
    // [-1, strings); Java also rejects an index at a non-empty string (the core side will too).
    @Test
    public void id5ColumnEmptyCategoryIndex() {
        String[] ids = strings("ids");
        int n = ids.length;
        int[] idx = indexes(n, 100, 7);
        // strings: one past the last (an appended empty category is not part of the format)
        byte[] past = frameWith(new StrzColumn("s", blob("ids"), n, idx)).toByteArray();
        Assertions.assertThrows(Strz.FormatException.class, () -> DataFrame.fromByteArray(past));
        byte[] pastEmpty = frameWith(new StrzColumn("s", blob("empty"), 0, new int[0])).toByteArray();
        Assertions.assertThrows(Strz.FormatException.class, () -> DataFrame.fromByteArray(pastEmpty));
        // below -1
        byte[] below = frameWith(new StrzColumn("s", blob("ids"), -2, idx)).toByteArray();
        Assertions.assertThrows(Strz.FormatException.class, () -> DataFrame.fromByteArray(below));
        // in range, at a non-empty string: the first, a middle one, the last
        for (int e : new int[]{0, n / 2, n - 1}) {
            byte[] d = frameWith(new StrzColumn("s", blob("ids"), e, idx)).toByteArray();
            Assertions.assertThrows(Strz.FormatException.class, () -> DataFrame.fromByteArray(d), "index " + e);
        }
        // -1 is accepted even when the last string is empty (Dart does not check it either)
        String[] uni = strings("unicode");
        int[] ui = indexes(uni.length, 100, 8);
        assertColumn(uni, ui, DataFrame.fromByteArray(
                frameWith(new StrzColumn("s", blob("unicode"), -1, ui)).toByteArray()));
        // one_empty_string: the only string is the empty one, index 0
        String[] one = strings("one_empty_string");
        Assertions.assertArrayEquals(new String[]{""}, one);
        assertColumn(one, new int[]{0, 0, 0}, DataFrame.fromByteArray(
                frameWith(new StrzColumn("s", blob("one_empty_string"), 0, new int[]{0, 0, 0})).toByteArray()));
    }

    // Header totals Dart (and Rust) do not read back against the strings: a blob whose
    // maxString, total or UTF-16 total is off but that opens decodes, as in Dart.
    @Test
    public void id5ColumnDoesNotCheckHeaderTotals() {
        String[] cats = strings("smiles");
        int[] idx = indexes(cats.length, 200, 9);
        byte[] good = blob("smiles");
        // maxString (offset 20) lowered by one, total (24) raised by one, totalUtf16 (48) lowered by one
        for (int at : new int[]{20, 24, 48}) {
            byte[] b = good.clone();
            int v = (b[at] & 0xFF) | (b[at + 1] & 0xFF) << 8 | (b[at + 2] & 0xFF) << 16 | (b[at + 3] & 0xFF) << 24;
            v += at == 24 ? 1 : -1;
            for (int k = 0; k < 4; k++)
                b[at + k] = (byte) (v >>> (8 * k));
            Strz z = Strz.open(b);
            Assertions.assertThrows(Strz.FormatException.class, () -> z.decodeAll(true), "offset " + at);
            assertColumn(cats, idx, DataFrame.fromByteArray(
                    frameWith(new StrzColumn("s", b, -1, idx)).toByteArray()));
        }
    }

    // ---- the Dart-written id-5 fixture (added later by the Dart side) ----

    // Skipped until src/test/resources/d42/strz-dart.d42 exists (the Dart d42 fixture generator
    // writes it with its strz-dart.expected.json sidecar; D42DartFixtureTest then checks its
    // values like every other fixture). Here: it decodes, and its string columns use id 5.
    @Test
    public void dartWrittenStrzFixtureDecodes() {
        InputStream probe = StrzTest.class.getResourceAsStream("/d42/strz-dart.d42");
        org.junit.jupiter.api.Assumptions.assumeTrue(probe != null,
                "no Dart-written string:strz fixture yet (src/test/resources/d42/strz-dart.d42)");
        byte[] bytes = resource("/d42/strz-dart.d42");
        DataFrame df = DataFrame.fromByteArray(bytes);
        java.util.Map<String, Integer> ids = D42DartFixtureTest.scanEncoderIds(bytes);
        boolean any = false;
        for (int c = 0; c < df.getColumnCount(); c++) {
            Column<?> col = df.getColumn(c);
            if (col instanceof StringColumn && ids.get(col.getName()) == 5) {
                any = true;
                for (int r = 0; r < col.getLength(); r++)
                    col.get(r);
            }
        }
        Assertions.assertTrue(any, "strz-dart.d42 has no string:strz (id 5) column: " + ids);
    }
}
