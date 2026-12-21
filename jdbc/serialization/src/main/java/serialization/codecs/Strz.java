package serialization.codecs;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

// Reader of strz blobs: a string column's sorted categories, compressed, each readable on its own
// (string encoder id 5, string:strz). Port of the Rust reference reader, ddt crate
// src/strz/reader.rs + huffman.rs (crux); byte format: crates/ddt/docs/STRZ_FORMAT.md there.
//
// open() checks the blob once, as the Rust Reader::open does (header, sizes, every block offset
// and row count, the dictionary, every code length, complete codes) and throws
// Strz.FormatException on anything wrong; it never reads out of bounds. After that, decoding is
// total: whatever the bit stream holds, get() / decodeAll() return (wrong strings for a damaged
// blob, never an exception), by the spec's clamping rules. verify() decodes everything and checks
// the strings themselves (UTF-8, Dart's order, the header's totals) for blobs that must be right.
//
// An open reader is immutable and safe to share between threads.
public final class Strz {
    public static final class FormatException extends RuntimeException {
        public FormatException(String message) {
            super("strz: " + message);
        }
    }

    static final int VERSION = 1;
    static final int HEADER = 64;
    static final int MAX_TOKENS = 4096;
    static final int MAX_TOKEN_LEN = 32;
    static final int FLAG_ASCII = 1;
    static final int FLAG_COPY = 2;
    static final int MIN_COPY = 4;
    static final int COPY_CLASSES = 20;
    static final int MAX_CODE_LEN = 15;
    // Decode buffers keep this many bytes beyond the decoded ones (a token is copied whole before
    // the limit check, as in the Rust reader).
    static final int SLACK = 32;

    // Decoding tables: an entry is value << 4 | code length for a leaf, LINK | start << 4 | extra
    // bits for a link to a second-level table (start is an index into the same array).
    static final int LINK = 1 << 31;
    static final int MAIN_ROOT = 12;
    static final int PRE_ROOT = 8;
    static final int COPY_ROOT = 8;
    // Main-table leaf values: a token is its dictionary offset (18 bits) | (length - 1) << 18;
    // END and COPY are flags.
    static final int END = 1 << 26;
    static final int COPY = 1 << 25;
    static final int OFF_MASK = (1 << 18) - 1;
    // Blocks per entry of the string -> block directory.
    static final int GROUP = 16;
    // The most bytes a block decodes to per byte of its bits (STRZ_FORMAT.md, Limits): the work a damaged
    // blob can cause is bounded by its size.
    public static final int MAX_RATIO = 1024;

    private static final VarHandle BE_LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    // Copies b[from .. from + len) to b[to ..) 8 bytes at a time, writing up to 7 bytes past
    // to + len; to + len + 8 <= b.length. As reader.rs's wide copies: every byte the copy needs lies
    // below [to] (the previous string), so bytes it writes first are never read back.
    private static void copyForward(byte[] b, int from, int to, int len) {
        if (len > 64) {
            System.arraycopy(b, from, b, to, len);
            return;
        }
        for (int x = 0; x < len; x += 8)
            LONG.set(b, to + x, (long) LONG.get(b, from + x));
    }

    private final int n;
    private final int flags;
    private final int maxBlock;
    private final int maxString;
    private final long total;
    private final long totalUtf16;
    // per block the byte offset of its bits, and one past the end
    private final int[] offs;
    // per block its strings
    private final byte[] rows;
    // the first string of block GROUP * g, then n
    private final int[] gfirst;
    // the group of blocks holding string i << shift
    private final int[] byRow;
    private final int shift;
    // the bit stream, 8 zero bytes after it
    private final byte[] bits;
    // token bytes back to back, SLACK zero bytes after them
    private final byte[] dict;
    private final int[] main;
    private final int[] pre;
    private final int[] offT;
    private final int[] clT;

    private Strz(int n, int flags, int maxBlock, int maxString, long total, long totalUtf16, int[] offs,
                 byte[] rows, int[] gfirst, int[] byRow, int shift, byte[] bits, byte[] dict, int[] main,
                 int[] pre, int[] offT, int[] clT) {
        this.n = n;
        this.flags = flags;
        this.maxBlock = maxBlock;
        this.maxString = maxString;
        this.total = total;
        this.totalUtf16 = totalUtf16;
        this.offs = offs;
        this.rows = rows;
        this.gfirst = gfirst;
        this.byRow = byRow;
        this.shift = shift;
        this.bits = bits;
        this.dict = dict;
        this.main = main;
        this.pre = pre;
        this.offT = offT;
        this.clT = clT;
    }

    private static FormatException bad(String s) {
        return new FormatException("corrupt: " + s);
    }

    private static int u8(byte[] b, int i) {
        return b[i] & 0xFF;
    }

    private static int u16(byte[] b, int i) {
        return (b[i] & 0xFF) | (b[i + 1] & 0xFF) << 8;
    }

    private static long u32(byte[] b, int i) {
        return ((b[i] & 0xFF) | (b[i + 1] & 0xFF) << 8 | (b[i + 2] & 0xFF) << 16) | (long) (b[i + 3] & 0xFF) << 24;
    }

    private static long u64(byte[] b, int i) {
        return u32(b, i) | u32(b, i + 4) << 32;
    }

    public static Strz open(byte[] blob) {
        return open(blob, 0, blob.length);
    }

    // Opens the remaining bytes of [bb] (its position .. limit); [bb]'s position is not changed.
    public static Strz open(ByteBuffer bb) {
        if (bb.hasArray())
            return open(bb.array(), bb.arrayOffset() + bb.position(), bb.remaining());
        byte[] b = new byte[bb.remaining()];
        bb.duplicate().get(b);
        return open(b, 0, b.length);
    }

    // Checks and opens the blob at b[from .. from + len) (STRZ_FORMAT.md §Validation). Copies the
    // parts it reads; does not keep [b].
    public static Strz open(byte[] b, int from, int len) {
        if (from < 0 || len < 0 || from > b.length - len)
            throw new IllegalArgumentException("strz: range " + from + "+" + len + " of " + b.length);
        if (len < HEADER || b[from] != 'S' || b[from + 1] != 'T' || b[from + 2] != 'R' || b[from + 3] != 'Z')
            throw new FormatException("unsupported: not a strz blob");
        if (u8(b, from + 4) != VERSION)
            throw new FormatException("unsupported: strz version " + u8(b, from + 4));
        int flags = u8(b, from + 5);
        if ((flags & ~(FLAG_ASCII | FLAG_COPY)) != 0)
            throw new FormatException("unsupported: unknown flags");
        int k = u16(b, from + 6);
        long n = u32(b, from + 8), nb = u32(b, from + 12);
        long maxBlock = u32(b, from + 16), maxString = u32(b, from + 20);
        long total = u64(b, from + 24);
        long dictLen = u32(b, from + 32), lensLen = u32(b, from + 36), bitsLen = u32(b, from + 40);
        int maxTok = u8(b, from + 44);
        long totalUtf16 = u64(b, from + 48);
        if (b[from + 46] != 0 || b[from + 47] != 0 || u64(b, from + 56) != 0)
            throw bad("reserved header bytes");
        if (k > MAX_TOKENS || maxTok > MAX_TOKEN_LEN || (k == 0) != (maxTok == 0))
            throw bad("dictionary size");
        if ((n == 0) != (nb == 0) || nb > n)
            throw bad("block count");
        if (maxString > maxBlock || Long.compareUnsigned(maxBlock, total) > 0
                || Long.compareUnsigned(totalUtf16, total) > 0)
            throw bad("sizes");
        if (n > 0 && maxBlock == 0 && total != 0)
            throw bad("sizes");
        // Rust: (u32::MAX >> 1) - SLACK; a Java array stops a few bytes short of 2^31 - 1
        if (maxBlock > Integer.MAX_VALUE - 8 - SLACK)
            throw bad("block over 2 GB");
        // section sizes add up to the blob exactly (each is under 2^34, the sum cannot overflow)
        if (HEADER + 4 * (nb + 1) + nb + k + dictLen + lensLen + bitsLen != len)
            throw bad("section sizes do not add up to the blob");
        // empty strings take no bits: a blob of 42 MB holds 2^31 of them, past a Java index
        if (n > Integer.MAX_VALUE)
            throw new FormatException("unsupported: " + n + " strings, over 2^31 - 1");
        // from here every count fits an int: its section lies inside the blob, or it was checked
        int nbi = (int) nb, ni = (int) n;
        int p = from + HEADER;
        int rowsAt = p + 4 * (nbi + 1);
        int[] offs = new int[nbi + 1];
        int[] gfirst = new int[nbi / GROUP + 2];
        int ng = 0;
        long first = 0;
        long lastOff = 0, widest = 0;
        for (int i = 0; i <= nbi; i++) {
            long off = u32(b, p + 4 * i);
            if ((i == 0 && off != 0) || off < lastOff || (i == nbi && off != bitsLen))
                throw bad("block offsets");
            widest = Math.max(widest, off - lastOff);
            lastOff = off;
            offs[i] = (int) off;
            if (i % GROUP == 0 || i == nbi)
                gfirst[ng++] = (int) first;
            if (i < nbi) {
                int r = u8(b, rowsAt + i);
                if (r == 0)
                    throw bad("empty block");
                first += r;
                if (first > n)
                    throw bad("rows per block");
            }
        }
        if (first != n)
            throw bad("rows per block do not add up");
        if (maxBlock > MAX_RATIO * widest || Long.compareUnsigned(total, MAX_RATIO * bitsLen) > 0)
            throw bad("sizes past the ratio bound");
        if (ng != gfirst.length) {
            int[] g = new int[ng];
            System.arraycopy(gfirst, 0, g, 0, ng);
            gfirst = g;
        }
        p = rowsAt + nbi;
        int tl = p;
        p += k;
        long sum = 0;
        boolean hasMax = false;
        for (int i = 0; i < k; i++) {
            int l = u8(b, tl + i);
            if (l == 0 || l > maxTok)
                throw bad("token length");
            hasMax |= l == maxTok;
            sum += l;
        }
        if (sum != dictLen || (k > 0 && !hasMax))
            throw bad("dictionary length");
        int dl = (int) dictLen;
        byte[] dict = new byte[dl + SLACK];
        System.arraycopy(b, p, dict, 0, dl);
        p += dl;
        boolean copy = (flags & FLAG_COPY) != 0;
        int classes = copy ? 2 * COPY_CLASSES : 0;
        byte[] all = readLengths(b, p, (int) lensLen, k + 2 + 256 + classes);
        p += (int) lensLen;
        check(all, 0, k + 2);
        check(all, k + 2, 256);
        check(all, k + 2 + 256, classes / 2);
        check(all, k + 2 + 256 + classes / 2, classes / 2);
        if (!copy && all[k + 1] != 0)
            throw bad("COPY coded without the COPY flag");
        if (n > 0 && all[k] == 0)
            throw bad("no code for END");
        int[] vals = new int[k + 2];
        int off = 0;
        for (int i = 0; i < k; i++) {
            int l = u8(b, tl + i);
            vals[i] = off | (l - 1) << 18;
            off += l;
        }
        vals[k] = END;
        vals[k + 1] = END | COPY;
        int[] main = decodeTable(all, 0, k + 2, vals, MAIN_ROOT);
        int[] seq = new int[256];
        for (int i = 0; i < 256; i++)
            seq[i] = i;
        int[] pre = decodeTable(all, k + 2, 256, seq, PRE_ROOT);
        int[] offT, clT;
        if (copy) {
            offT = decodeTable(all, k + 2 + 256, COPY_CLASSES, seq, COPY_ROOT);
            clT = decodeTable(all, k + 2 + 256 + COPY_CLASSES, COPY_CLASSES, seq, COPY_ROOT);
        } else {
            offT = new int[1 << COPY_ROOT];
            clT = new int[1 << COPY_ROOT];
        }
        int bl = (int) bitsLen;
        byte[] bits = new byte[bl + 8];
        System.arraycopy(b, p, bits, 0, bl);
        byte[] rows = new byte[nbi];
        System.arraycopy(b, rowsAt, rows, 0, nbi);
        // string -> group: a sample every 2^shift strings, 2^shift <= the average strings per group
        int groups = gfirst.length - 1;
        int avg = ni / Math.max(groups, 1);
        int shift = avg <= 1 ? 0 : 31 - Integer.numberOfLeadingZeros(avg);
        int[] byRow = new int[ni == 0 ? 0 : ((ni - 1) >>> shift) + 1];
        int g = 0;
        for (int j = 0; j < byRow.length; j++) {
            int i = j << shift;
            while (gfirst[g + 1] <= i)
                g++;
            byRow[j] = g;
        }
        return new Strz(ni, flags, (int) maxBlock, (int) maxString, total, totalUtf16, offs, rows, gfirst, byRow,
                shift, bits, dict, main, pre, offT, clT);
    }

    // Reads [want] code lengths from the nibble stream b[from .. from + len), which must be used up
    // exactly (a final zero nibble pads an odd count).
    static byte[] readLengths(byte[] b, int from, int len, int want) {
        byte[] out = new byte[want];
        int o = 0;
        long nibbles = 2L * len;
        long i = 0;
        while (o < want) {
            if (i >= nibbles)
                throw bad("code length stream");
            int v = nib(b, from, i);
            if (v > 0) {
                out[o++] = (byte) v;
                i++;
            } else {
                if (i + 2 >= nibbles)
                    throw bad("code length stream");
                int run = nib(b, from, i + 1) * 16 + nib(b, from, i + 2) + 1;
                if (o + run > want)
                    throw bad("code length stream");
                o += run; // zeros already
                i += 3;
            }
        }
        long used = (i + 1) / 2;
        if (used != len || (i % 2 == 1 && (b[from + (int) (i / 2)] & 15) != 0))
            throw bad("code length stream");
        return out;
    }

    private static int nib(byte[] b, int from, long i) {
        int x = b[from + (int) (i >>> 1)] & 0xFF;
        return (i & 1) == 0 ? x >>> 4 : x & 15;
    }

    // Each length <= 15, and either no code, one code of length 1, or a complete prefix code.
    static void check(byte[] lens, int from, int count) {
        long kraft = 0;
        int used = 0;
        for (int i = from; i < from + count; i++) {
            int l = lens[i];
            if (l > MAX_CODE_LEN)
                throw bad("code length over 15");
            if (l > 0) {
                used++;
                kraft += 1L << (MAX_CODE_LEN - l);
            }
        }
        long full = 1L << MAX_CODE_LEN;
        if (used == 0 || (used == 1 && kraft == full / 2) || kraft == full)
            return;
        throw bad("code lengths are not a complete prefix code");
    }

    // Canonical codes for lens[from .. from + count) (0: no code), assigned in order of (length, symbol).
    static int[] codes(byte[] lens, int from, int count) {
        int[] cnt = new int[17];
        for (int i = from; i < from + count; i++)
            cnt[lens[i]]++;
        cnt[0] = 0;
        int[] next = new int[17];
        int c = 0;
        for (int l = 1; l < 17; l++) {
            c = (c + cnt[l - 1]) << 1;
            next[l] = c;
        }
        int[] out = new int[count];
        for (int s = 0; s < count; s++) {
            int l = lens[from + s];
            if (l > 0)
                out[s] = next[l]++;
        }
        return out;
    }

    // Two-level decoding table (huffman.rs decode_table): 1 << root first-level entries indexed by
    // the next root bits; a longer code goes through a link to a second-level table further on in
    // the same array, indexed by the bits after them.
    static int[] decodeTable(byte[] lens, int from, int count, int[] values, int root) {
        int[] cs = codes(lens, from, count);
        int used = 0, only = -1;
        for (int s = 0; s < count; s++)
            if (lens[from + s] > 0) {
                used++;
                only = s;
            }
        int rootSize = 1 << root;
        if (used == 1) {
            // one symbol, code 0: the format lets either bit pattern decode as it
            int[] t = new int[rootSize];
            java.util.Arrays.fill(t, values[only] << 4 | 1);
            return t;
        }
        int[] subBits = new int[rootSize];
        for (int s = 0; s < count; s++) {
            int l = lens[from + s];
            if (l > root) {
                int p = cs[s] >>> (l - root);
                subBits[p] = Math.max(subBits[p], l - root);
            }
        }
        int size = rootSize;
        for (int p = 0; p < rootSize; p++)
            if (subBits[p] > 0)
                size += 1 << subBits[p];
        int[] t = new int[size];
        int at = rootSize;
        for (int p = 0; p < rootSize; p++)
            if (subBits[p] > 0) {
                t[p] = LINK | at << 4 | subBits[p];
                at += 1 << subBits[p];
            }
        for (int s = 0; s < count; s++) {
            int l = lens[from + s];
            if (l == 0)
                continue;
            int e = values[s] << 4 | l;
            if (l <= root) {
                int a = cs[s] << (root - l);
                java.util.Arrays.fill(t, a, a + (1 << (root - l)), e);
            } else {
                int p = cs[s] >>> (l - root);
                int sb = subBits[p];
                int start = (t[p] & ~LINK) >>> 4;
                int low = cs[s] & ((1 << (l - root)) - 1);
                int a = start + (low << (sb - (l - root)));
                java.util.Arrays.fill(t, a, a + (1 << (sb - (l - root))), e);
            }
        }
        return t;
    }

    // Strings.
    public int size() {
        return n;
    }

    public int blocks() {
        return rows.length;
    }

    // Bytes of all strings (UTF-8), as the header says.
    public long totalBytes() {
        return total;
    }

    // UTF-16 code units of all strings, as the header says.
    public long totalUtf16() {
        return totalUtf16;
    }

    public int maxStringBytes() {
        return maxString;
    }

    public int maxBlockBytes() {
        return maxBlock;
    }

    public boolean isAscii() {
        return (flags & FLAG_ASCII) != 0;
    }

    // Decode scratch: a growing output buffer and each decoded string's range in it.
    static final class Scratch {
        byte[] out = new byte[256];
        final int[] starts = new int[256];
        final int[] ends = new int[256];
        int count;
        boolean cut;
        // a prefix or copy reached outside the previous string and was clamped (a damaged blob)
        boolean clamped;
        long endBit;

        void ensure(int need) {
            if (need > out.length) {
                byte[] o = new byte[(int) Math.min(Math.max((long) out.length * 2, need), Integer.MAX_VALUE - 8)];
                System.arraycopy(out, 0, o, 0, out.length);
                out = o;
            }
        }
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    // The block holding string i < n, and its first string (packed: block << 32 | first).
    private long blockOf(int i) {
        int g = byRow[i >>> shift];
        while (gfirst[g + 1] <= i)
            g++;
        int b = g * GROUP;
        int f = gfirst[g];
        while (true) {
            int r = rows[b] & 0xFF;
            if (f + r > i)
                return (long) b << 32 | f;
            f += r;
            b++;
        }
    }

    private long load(long bp) {
        int p = (int) Math.min(bp >>> 3, bits.length - 8);
        return (long) BE_LONG.get(bits, p) << (bp & 7);
    }

    // Decodes strings 0 .. upto-1 of block b into s.out from 0, writing no decoded byte at or past
    // maxBlock, nor MAX_RATIO per byte of the block's bits; each string's range to s.starts / s.ends.
    // Total: bounded by that, any bits.
    // Mirrors reader.rs decode_block, clamps included.
    private void decodeBlock(int b, int upto, Scratch s) {
        final byte[] bits = this.bits;
        final byte[] dict = this.dict;
        final int[] main = this.main, pre = this.pre;
        final int limit = (int) Math.min(maxBlock, (long) MAX_RATIO * (offs[b + 1] - offs[b]));
        final long maxp = bits.length - 8;
        byte[] out = s.out;
        int[] starts = s.starts, ends = s.ends;
        s.cut = false;
        s.clamped = false;
        s.count = 0;
        long bp = (long) offs[b] * 8;
        long w = load(bp);
        int avail = 64 - (int) (bp & 7);
        int at = 0, ps = 0, pl = 0;
        for (int j = 0; j < upto; j++) {
            int start = at;
            if (j > 0) {
                int e = pre[(int) (w >>> (64 - PRE_ROOT))];
                if ((e & LINK) != 0)
                    e = pre[((e & ~LINK) >>> 4) + (int) ((w << PRE_ROOT) >>> (64 - (e & 15)))];
                int nn = e & 15;
                bp += nn;
                w <<= nn;
                avail -= nn;
                if (avail < 32) {
                    w = load(bp);
                    avail = 64 - (int) (bp & 7);
                }
                int want = e >>> 4;
                s.clamped |= want > pl;
                want = Math.min(want, pl);
                int l = Math.min(want, limit - at);
                if (at + l + SLACK > out.length) {
                    s.ensure(at + l + SLACK);
                    out = s.out;
                }
                copyForward(out, ps, at, l);
                at += l;
                if (l < want) {
                    // the limit stopped the prefix: a cut, as in reader.rs
                    starts[s.count] = start;
                    ends[s.count++] = at;
                    s.cut = true;
                    s.endBit = bp;
                    return;
                }
            }
            while (true) {
                int e = main[(int) (w >>> (64 - MAIN_ROOT))];
                if ((e & LINK) != 0)
                    e = main[((e & ~LINK) >>> 4) + (int) ((w << MAIN_ROOT) >>> (64 - (e & 15)))];
                int nn = e & 15;
                bp += nn;
                w <<= nn;
                avail -= nn;
                if (avail < 32) {
                    w = load(bp);
                    avail = 64 - (int) (bp & 7);
                }
                int v = e >>> 4;
                if ((v & END) != 0) {
                    if ((v & COPY) == 0)
                        break;
                    // COPY: offset (zigzag, from the position in this string) and length - MIN_COPY,
                    // each a class code and its extra bits; clamped to the previous string and the
                    // limit (a valid blob needs neither); an empty copy ends the block as damaged
                    long z = 0, m = 0;
                    for (int q = 0; q < 2; q++) {
                        int[] t = q == 0 ? offT : clT;
                        int ce = t[(int) (w >>> (64 - COPY_ROOT))];
                        if ((ce & LINK) != 0)
                            ce = t[((ce & ~LINK) >>> 4) + (int) ((w << COPY_ROOT) >>> (64 - (ce & 15)))];
                        int cn = ce & 15;
                        bp += cn;
                        w <<= cn;
                        avail -= cn;
                        if (avail < 32) {
                            w = load(bp);
                            avail = 64 - (int) (bp & 7);
                        }
                        int c = Math.min(ce >>> 4, COPY_CLASSES - 1);
                        long x = c > 0 ? w >>> (64 - c) : 0;
                        bp += c;
                        w <<= c;
                        avail -= c;
                        if (avail < 32) {
                            w = load(bp);
                            avail = 64 - (int) (bp & 7);
                        }
                        long val = (1L << c) + x - 1;
                        if (q == 0)
                            z = val;
                        else
                            m = val;
                    }
                    long delta = (z & 1) == 0 ? z >> 1 : -(z >> 1) - 1;
                    long wantSrc = (long) (at - start) + delta;
                    int src = (int) Math.max(0, Math.min(wantSrc, pl));
                    long wantLen = m + MIN_COPY;
                    s.clamped |= wantSrc != src || wantLen > pl - src;
                    int want = (int) Math.min(wantLen, pl - src);
                    int l = Math.min(want, limit - at);
                    if (l == 0) {
                        starts[s.count] = start;
                        ends[s.count++] = at;
                        s.cut = true;
                        s.endBit = bp;
                        return;
                    }
                    if (at + l + SLACK > out.length) {
                        s.ensure(at + l + SLACK);
                        out = s.out;
                    }
                    copyForward(out, ps + src, at, l);
                    at += l;
                    if (l < want) {
                        // the limit stopped the copy: a cut, as in reader.rs
                        starts[s.count] = start;
                        ends[s.count++] = at;
                        s.cut = true;
                        s.endBit = bp;
                        return;
                    }
                    continue;
                }
                int o = v & OFF_MASK;
                int l = (v >>> 18) + 1;
                if (at + SLACK > out.length) {
                    s.ensure(at + SLACK);
                    out = s.out;
                }
                // the token's bytes and what follows them, up to 16 or 32 (dict and out have SLACK)
                LONG.set(out, at, (long) LONG.get(dict, o));
                LONG.set(out, at + 8, (long) LONG.get(dict, o + 8));
                if (l > 16) {
                    LONG.set(out, at + 16, (long) LONG.get(dict, o + 16));
                    LONG.set(out, at + 24, (long) LONG.get(dict, o + 24));
                }
                at += l;
                if (at > limit) {
                    starts[s.count] = start;
                    ends[s.count++] = limit;
                    s.cut = true;
                    s.endBit = bp;
                    return;
                }
            }
            starts[s.count] = start;
            ends[s.count++] = at;
            ps = start;
            pl = at - start;
        }
        s.endBit = bp;
    }

    // String i (0 <= i < size()), UTF-8 decoded. A damaged blob gives wrong strings, never an exception.
    public String get(int i) {
        return get(i, SCRATCH.get());
    }

    private String get(int i, Scratch s) {
        if (i < 0 || i >= n)
            throw new IndexOutOfBoundsException("strz: string " + i + " of " + n);
        long bf = blockOf(i);
        int b = (int) (bf >>> 32);
        int j = i - (int) bf;
        decodeBlock(b, j + 1, s);
        if (j >= s.count) // a damaged block ended before string j
            return "";
        return new String(s.out, s.starts[j], s.ends[j] - s.starts[j], StandardCharsets.UTF_8);
    }

    // String i's UTF-8 bytes.
    public byte[] getBytes(int i) {
        if (i < 0 || i >= n)
            throw new IndexOutOfBoundsException("strz: string " + i + " of " + n);
        Scratch s = SCRATCH.get();
        long bf = blockOf(i);
        int j = i - (int) bf;
        decodeBlock((int) (bf >>> 32), j + 1, s);
        if (j >= s.count)
            return new byte[0];
        return java.util.Arrays.copyOfRange(s.out, s.starts[j], s.ends[j]);
    }

    // Every string, UTF-8 decoded, decoding each block once. Total, as get().
    public String[] decodeAll() {
        return decodeAll(false);
    }

    // [checkTotals]: also throws FormatException when a block decodes past the header's bound or
    // ends early, or the strings' bytes, UTF-16 length or longest string differ from the header (a
    // cheap check that catches most damage to the bit stream; verify() checks everything).
    public String[] decodeAll(boolean checkTotals) {
        String[] res = new String[n];
        Scratch s = new Scratch();
        s.out = new byte[Math.min(maxBlock, 1 << 16) + SLACK];
        long bytes = 0, utf16 = 0;
        int longest = 0;
        int i = 0;
        for (int b = 0; b < rows.length; b++) {
            int r = rows[b] & 0xFF;
            decodeBlock(b, r, s);
            if (checkTotals && (s.cut || s.count != r))
                throw bad("a block decodes past the header's bound");
            if (checkTotals && s.clamped)
                throw bad("a prefix or copy reaches outside the previous string");
            byte[] out = s.out;
            for (int j = 0; j < r; j++) {
                String v;
                if (j < s.count) {
                    int len = s.ends[j] - s.starts[j];
                    v = new String(out, s.starts[j], len, StandardCharsets.UTF_8);
                    bytes += len;
                    longest = Math.max(longest, len);
                } else
                    v = "";
                utf16 += v.length();
                res[i++] = v;
            }
        }
        if (checkTotals && (bytes != total || utf16 != totalUtf16 || longest != maxString))
            throw bad("header totals");
        return res;
    }

    // Decodes everything and checks what open() cannot (reader.rs verify): each block's strings
    // within its bits and the header's bound, every string UTF-8, in Dart's order (UTF-16 code
    // units, the empty string last), the header's totals. Throws FormatException.
    public void verify() {
        Scratch s = new Scratch();
        CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        long bytes = 0, utf16 = 0;
        int longest = 0;
        boolean ascii = true;
        String prev = null;
        for (int b = 0; b < rows.length; b++) {
            int r = rows[b] & 0xFF;
            decodeBlock(b, r, s);
            if (s.cut || s.count != r)
                throw bad("a block decodes past the header's bound");
            if (s.clamped)
                throw bad("a prefix or copy reaches outside the previous string");
            for (int j = 0; j < r; j++) {
                int st = s.starts[j], len = s.ends[j] - st;
                String v;
                try {
                    CharBuffer cb = dec.reset().decode(ByteBuffer.wrap(s.out, st, len));
                    v = cb.toString();
                } catch (CharacterCodingException e) {
                    throw bad("a string is not UTF-8");
                }
                if (prev != null && compareDart(prev, v) > 0)
                    throw bad("strings out of Dart's order");
                for (int x = st; x < st + len; x++)
                    ascii &= s.out[x] >= 0;
                bytes += len;
                utf16 += v.length();
                longest = Math.max(longest, len);
                prev = v;
            }
            if (s.endBit > (long) offs[b + 1] * 8)
                throw bad("a block reads past its bits");
        }
        if (bytes != total || utf16 != totalUtf16 || longest != maxString || (isAscii() && !ascii))
            throw bad("header totals");
    }

    // Dart's category order: String.compareTo (UTF-16 code units), the empty string last.
    public static int compareDart(String a, String b) {
        if (a.isEmpty() || b.isEmpty())
            return a.isEmpty() ? (b.isEmpty() ? 0 : 1) : -1;
        return a.compareTo(b);
    }
}
