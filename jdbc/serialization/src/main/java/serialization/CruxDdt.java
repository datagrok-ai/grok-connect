package serialization;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Level;
import java.util.logging.Logger;

/// The prebuilt Crux ddt library (grok-connect `native/README.md`): sorts, compresses and writes string columns
/// several times faster than [StringColumn], for a reader of writer level 3. Without it the Java encoders are used.
public final class CruxDdt {
    /// Names the library file; nothing is loaded without it.
    public static final String LIBRARY_VARIABLE = "GROK_CRUX_DDT_LIB";
    /// The writer level its columns need of their reader (core `ColumnTypeMeta.writerLevel`).
    public static final int LEVEL = 3;

    private static final int ABI_VERSION = 1;
    static final int KIND_STRING = 4;
    static final int KIND_BIGINT = 5;
    /// A string column compressed however small, for a reader that merges it with others.
    static final int KIND_STRING_PART = 6;
    private static final Logger LOGGER = Logger.getLogger(CruxDdt.class.getName());
    private static final CruxDdt INSTANCE = load(System.getenv(LIBRARY_VARIABLE));

    private final MethodHandle encode;
    private final MethodHandle free;
    private final MethodHandle lastError;

    private CruxDdt(SymbolLookup library) throws Throwable {
        Linker linker = Linker.nativeLinker();
        int abi = (int) linker.downcallHandle(library.findOrThrow("ddt_abi_version"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT)).invokeExact();
        if (abi != ABI_VERSION)
            throw new IllegalStateException("API version " + abi + ", this binding speaks " + ABI_VERSION);
        encode = linker.downcallHandle(library.findOrThrow("ddt_d42_column"), FunctionDescriptor.of(ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        free = linker.downcallHandle(library.findOrThrow("ddt_free"),
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
        lastError = linker.downcallHandle(library.findOrThrow("ddt_last_error"),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
    }

    private static CruxDdt load(String path) {
        // the image names the file whether it was built with it or not
        if (path == null || !Files.isRegularFile(Path.of(path)))
            return null;
        try {
            return new CruxDdt(SymbolLookup.libraryLookup(Path.of(path), Arena.global()));
        } catch (Throwable e) {
            LOGGER.log(Level.WARNING, "Crux ddt library not loaded from " + path + ", using the Java encoders", e);
            return null;
        }
    }

    public static boolean isAvailable() {
        return INSTANCE != null;
    }

    /// Writes the encoder id and data of a string or bigint column (null and "" both missing) to [buf]; false when its
    /// reader cannot read them, the library is not there or refuses, [buf] untouched.
    static boolean encode(int kind, StringColumn column, BufferAccessor buf) {
        if (INSTANCE == null || buf.readerLevel < LEVEL)
            return false;
        try (Arena arena = Arena.ofConfined()) {
            int length = column.getLength(), size = 0;
            byte[][] values = new byte[length][];
            int[] ends = new int[length];
            for (int i = 0; i < length; i++) {
                values[i] = column.getUtf8(i);
                ends[i] = size = Math.addExact(size, values[i].length);
            }
            MemorySegment text = arena.allocate(Math.max(1, size));
            for (int i = 0; i < length; i++)
                MemorySegment.copy(values[i], 0, text, ValueLayout.JAVA_BYTE, ends[i] - values[i].length, values[i].length);
            MemorySegment len = arena.allocate(ValueLayout.JAVA_LONG);
            MemorySegment result = (MemorySegment) INSTANCE.encode.invokeExact(kind, text, (long) size,
                    arena.allocateFrom(ValueLayout.JAVA_INT, ends), (long) length, len);
            if (result.equals(MemorySegment.NULL)) {
                MemorySegment message = (MemorySegment) INSTANCE.lastError.invokeExact(len);
                throw new IllegalStateException(new String(message.reinterpret(len.get(ValueLayout.JAVA_LONG, 0))
                        .toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_8));
            }
            long bytes = len.get(ValueLayout.JAVA_LONG, 0);
            try {
                buf.writeRawBytes(result.reinterpret(bytes).toArray(ValueLayout.JAVA_BYTE));
            } finally {
                INSTANCE.free.invokeExact(result, bytes);
            }
            return true;
        } catch (Throwable e) {
            LOGGER.log(Level.WARNING, "Crux ddt did not encode a column, using the Java encoder", e);
            return false;
        }
    }
}
