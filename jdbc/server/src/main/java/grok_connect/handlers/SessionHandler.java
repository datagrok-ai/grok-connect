package grok_connect.handlers;

import grok_connect.connectors_info.DataQueryRunResult;
import grok_connect.log.EventType;
import grok_connect.providers.DatabricksProvider;
import grok_connect.utils.ErrorClassifier;
import grok_connect.utils.GrokConnectException;
import grok_connect.utils.QueryChunkNotSent;
import grok_connect.utils.QueryManager;
import grok_connect.utils.QueryMonitor;
import grok_connect.table_mutation.MutationManager;
import grok_connect.table_mutation.MutationResult;
import grok_connect.table_mutation.MutationValidationException;
import org.eclipse.jetty.websocket.api.Session;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.IntConsumer;
import java.util.stream.Collectors;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;
import grok_connect.GrokConnect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.Marker;
import serialization.BufferAccessor;
import serialization.Column;
import serialization.DataFrame;
import serialization.EncodePool;
import serialization.TablesBlob;

public class SessionHandler {
    public static final Logger LOGGER = LoggerFactory.getLogger(SessionHandler.class);
    private static final List<String> DEFAULT_LOG_LEVELS = Arrays.asList("info", "warn", "error");
    private static final String COMPLETED_OK = "COMPLETED_OK";
    private static final String MESSAGE_START = "QUERY";
    private static final String OK_RESPONSE = "PART OK";
    private static final String END_MESSAGE = "EOF";
    private static final String SIZE_RECEIVED_MESSAGE = "DATAFRAME PART SIZE RECEIVED";
    private static final String MUTATION_START = "MUTATION ";
    private static final String MUTATION_EOF = "MUTATION EOF";
    private static final String MUTATION_READY = "MUTATION READY";
    private static final long MUTATION_IDLE_TIMEOUT_MS = 10 * 60 * 1000;
    private static final String RESULT_PREFIX = "RESULT ";
    private static final long CANCEL_JOIN_TIMEOUT_MS = 5000;
    private static final int GZIP_SLICE = 256 * 1024;
    // compressed strings do not get smaller: a slice whose sample does not is stored, for the reader's sake too
    private static final int GZIP_SAMPLE = 8 * 1024;
    private static final String PIPELINE_PROPERTY = "grok.connect.pipelineFetch";
    private static final String PIPELINE_PROPERTY_VALUE = System.getProperty(PIPELINE_PROPERTY);
    private static final int PROCESSORS = Runtime.getRuntime().availableProcessors();
    // zlib allocates and clears 256 KB for each, so they are reused
    private static final BlockingQueue<Deflater> DEFLATERS = new ArrayBlockingQueue<>(PROCESSORS);
    // Fetches run one after another, each chunk is encoded meanwhile. With one chunk ahead the two would wait for each other
    private static final int CHUNKS_AHEAD = 3;
    static boolean PIPELINE = pipelineEnabled(PIPELINE_PROPERTY_VALUE, PROCESSORS);
    private final Session session;
    private final boolean skipLogging;
    // The chunks after [frame], in order, and the last fetch started for them
    private final Deque<CompletableFuture<Frame>> ahead = new ArrayDeque<>();
    private CompletableFuture<DataFrame> fetchFuture;
    private Frame frame;
    private Boolean firstTry = true;
    private Boolean oneDfSent = false;
    private int dfNumber = 1;
    private QueryManager queryManager;
    private MutationManager mutationManager;
    private boolean completedOk = false;

    static boolean pipelineEnabled(String property, int processors) {
        return property == null ? processors > 1 : Boolean.parseBoolean(property);
    }

    public static void logPipelineFetch() {
        LOGGER.info("Fetch pipeline {} ({} processors, {}={})", PIPELINE ? "on" : "off", PROCESSORS, PIPELINE_PROPERTY,
                PIPELINE_PROPERTY_VALUE == null ? "unset" : PIPELINE_PROPERTY_VALUE);
    }

    SessionHandler(Session session, boolean skipLog) {
        this.session = session;
        this.skipLogging = skipLog;
    }

    public void onError(Throwable err) {
        if (err instanceof OutOfMemoryError) {
            // guess it won't work because there is no memory left!
            GrokConnect.needToReboot = true;
        }
        if (err.getClass().equals(GrokConnectException.class) && err.getCause() != null)
            err = err.getCause();
        String message = err.getMessage();
        // todo: improve this
        if (queryManager != null && queryManager.provider.getClass().equals(DatabricksProvider.class))
            message = DatabricksProvider.simplifyDatabricksError(message);
        String stackTrace = Arrays.stream(err.getStackTrace()).map(StackTraceElement::toString)
                .collect(Collectors.joining(System.lineSeparator()));
        LOGGER.error(EventType.ERROR.getMarker(), message, err);
        DataQueryRunResult result = new DataQueryRunResult();
        result.errorMessage = message;
        result.errorStackTrace = stackTrace;
        result.errorType = ErrorClassifier.errorType(err);
        session.getRemote().sendStringByFuture(String.format("ERROR: %s", GrokConnect.gson.toJson(result)));
        closeQueryManagerQuietly();
        session.close();
    }

    public void onMessage(String message) throws Throwable {
        try {
            onMessageInternal(message);
        } catch (Throwable t) {
            // Ensure the DB connection is released even if onClose never fires
            // (half-open WS, datlas crash mid-stream, errors before COMPLETED_OK).
            closeQueryManagerQuietly();
            throw t;
        }
    }

    public void onBinary(byte[] payload, int offset, int len) throws Throwable {
        try {
            if (mutationManager == null)
                throw new MutationValidationException("Received a binary frame outside a mutation session");
            // Jetty reuses the frame buffer after this call returns — copy before handing to the loader.
            byte[] chunk = Arrays.copyOfRange(payload, offset, offset + len);
            mutationManager.feed(chunk);
            session.getRemote().sendStringByFuture(OK_RESPONSE);
        } catch (Throwable t) {
            closeQueryManagerQuietly();
            throw t;
        }
    }

    private void onMessageInternal(String message) throws Throwable {
        if (message.equals(MUTATION_EOF)) {
            if (mutationManager == null)
                throw new MutationValidationException("No mutation session to finish");
            MutationResult result = mutationManager.finish();
            session.getRemote().sendStringByFuture(RESULT_PREFIX + GrokConnect.gson.toJson(result));
            session.close();
            return;
        }
        if (message.startsWith(MUTATION_START)) {
            if (queryManager != null)
                throw new MutationValidationException("Query session cannot process mutation messages");
            if (mutationManager != null)
                throw new MutationValidationException("Mutation already started for this session");
            LOGGER.debug("Received bulk mutation header from the server");
            // Queries keep the connect-time idle timeout of 0 (a long-running statement legitimately
            // produces no WS traffic), but a mutation session receives chunks continuously — prolonged
            // silence means the sender died. Without a timeout a half-open socket would hold the open
            // transaction (and its pooled connection) forever; on timeout Jetty fires onError/onClose,
            // which reach mutationManager.abort() -> rollback before the connection returns to the pool.
            session.setIdleTimeout(MUTATION_IDLE_TIMEOUT_MS);
            mutationManager = new MutationManager(message.substring(MUTATION_START.length()));
            mutationManager.start();
            session.getRemote().sendStringByFuture(MUTATION_READY);
            return;
        }
        if (message.startsWith(MESSAGE_START)) {
            if (mutationManager != null)
                throw new MutationValidationException("Mutation session cannot process query messages");
            LOGGER.debug("Received message with json call from the server");
            message = message.substring(6);
            queryManager = new QueryManager(message);
            if (queryManager.isDebug) {
                LOGGER.info(EventType.DRY_RUN.getMarker(EventType.Stage.START), "Running dry run...");
                for (int i = 0; i < 2; i++) {
                    LOGGER.debug("Running #{} dry run {} logging dataframe filling times...", i + 1, i == 0 ? "without" : "with");
                    queryManager.dryRun(i == 0);
                    LOGGER.debug("Finished #{} dry run.", i + 1);
                }
                LOGGER.info(EventType.DRY_RUN.getMarker(EventType.Stage.END), "Dry run finished");
            }

            queryManager.initResultSet(queryManager.getQuery());
            frame = serialize(queryManager.isResultSetInitialized() ? queryManager.getSubDF(dfNumber) : new DataFrame(), dfNumber);
            if (PIPELINE && queryManager.isResultSetInitialized())
                prepare(1);
        }
        else if (message.startsWith(SIZE_RECEIVED_MESSAGE)) {
            if (queryManager.isResultSetInitialized())
                prepare(PIPELINE ? CHUNKS_AHEAD : 1);
            Marker start = EventType.SOCKET_BINARY_DATA_EXCHANGE.getMarker(dfNumber, EventType.Stage.START);
            LOGGER.debug(start, "Sending binary data with id {} to the server...", dfNumber);
            session.getRemote().sendBytesByFuture(ByteBuffer.wrap(frame.bytes));
            return;
        }
        else if (message.startsWith(COMPLETED_OK)) {
            completedOk = true;
            session.getRemote().sendStringByFuture(END_MESSAGE);
            session.close();
            return;
        }
        else {
            if (!message.equals(OK_RESPONSE)) {
                if (!firstTry)
                    throw new QueryChunkNotSent();
                else
                    firstTry = false;
            }
            else {
                firstTry = true;
                oneDfSent = true;
                if (queryManager.isResultSetInitialized()) {
                    LOGGER.debug("-- GrokConnect thread is doing nothing. Blocking to receive next dataframe --");
                    try {
                        frame = ahead.remove().join();
                    } catch (CompletionException e) {
                        // rethrow exact cause
                        throw e.getCause();
                    }
                    LOGGER.debug("-- Received next dataframe from executing thread --");
                    if (frame.rowCount != 0) dfNumber++;
                }
            }
        }
        if (frame != null && (frame.rowCount != 0 || !oneDfSent)) {
            LOGGER.debug(EventType.CHECKSUM_SEND.getMarker(dfNumber, EventType.Stage.START), "Sending checksum message. Data size: {}", frame.bytes.length);
            session.getRemote().sendStringByFuture(String.format("DATAFRAME PART SIZE: %d%s", frame.bytes.length, frame.gzipped ? " gzip=true" : ""));
        }
        else {
            // Commit BEFORE the COMPLETED token: Datlas resolves the caller's future on it, and WS
            // frames are FIFO — commit-before-send is the happens-before edge that closes the
            // commit-visibility race. Safe only here: the state machine reaches this branch with a
            // fully-drained resultset. A failed commit propagates as a query ERROR instead of being
            // swallowed post-success in onClose.
            if (queryManager != null)
                queryManager.commitPending();
            // The RAW_WRITE token carries the §6.2 post-hoc raw-write detection (WO-B13) to Datlas,
            // which audit-logs it; older servers only read the chunk-count token and ignore the rest.
            String rawWrite = queryManager != null && queryManager.isRawWriteDetected() ? " RAW_WRITE" : "";
            session.getRemote().sendStringByFuture(String.format("COMPLETED %s%s", dfNumber, rawWrite));
        }
    }

    public void onClose() throws SQLException {
        cancelTasks();
        if (queryManager != null)
            queryManager.close(completedOk);
        if (mutationManager != null)
            mutationManager.abort(); // no-op if finish() already committed and closed
    }

    private void cancelTasks() {
        if (fetchFuture != null && queryManager != null) {
            // cancel(true) never interrupts a running pool task: flag the query so the row loop throws
            // QueryCancelledByUser, and wait for that before the result set and connection are closed under it.
            QueryMonitor.getInstance().addCancelledResultSet(queryManager.getQuery().id);
            try {
                fetchFuture.get(CANCEL_JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception ignore) {}
        }
        ahead.forEach(chunk -> chunk.cancel(true));
    }

    /// Starts fetching and encoding up to [count] chunks after the current one: a re-announced chunk starts nothing.
    private void prepare(int count) {
        Map<String, String> context = MDC.getCopyOfContextMap();
        float bytesPerRow = frame.bytesPerRow;
        while (ahead.size() < count) {
            int number = dfNumber + ahead.size() + 1;
            CompletableFuture<DataFrame> previous = fetchFuture;
            Callable<DataFrame> fetch = () -> queryManager.getSubDF(number, bytesPerRow);
            fetchFuture = previous == null ? async(context, fetch)
                    : previous.thenCompose(df -> df.rowCount == 0 ? previous : async(context, fetch));
            ahead.add(fetchFuture.thenCompose(df -> async(context, () -> toFrame(df, number))));
        }
    }

    private static <T> CompletableFuture<T> async(Map<String, String> context, Callable<T> body) {
        return GrokConnect.submitPoolTask(() -> {
            try {
                if (context != null)
                    MDC.setContextMap(context);
                return body.call();
            } catch (Exception e) {
                throw new CompletionException(e);
            } finally {
                MDC.clear();
            }
        });
    }

    private Frame toFrame(DataFrame df, int chunkNumber) throws IOException {
        return df.rowCount != 0 ? serialize(df, chunkNumber) : new Frame(null, false, 0, 0);
    }

    private void closeQueryManagerQuietly() {
        cancelTasks();
        if (queryManager != null) {
            try {
                queryManager.close(false);
            } catch (Throwable t) {
                LOGGER.warn("Failed to close QueryManager during cleanup", t);
            }
        }
        if (mutationManager != null) {
            try {
                mutationManager.abort();
            } catch (Throwable t) {
                LOGGER.warn("Failed to abort MutationManager during cleanup", t);
            }
        }
    }

    Frame serialize(DataFrame df, int chunkNumber) throws IOException {
        LOGGER.debug(EventType.DATAFRAME_TO_BYTEARRAY_CONVERSION.getMarker(chunkNumber, EventType.Stage.START), "Converting DataFrame with id {} to binary data...", chunkNumber);
        TablesBlob blob = df.toBlob(QueryManager.d42Level(queryManager.getQuery().options), chunkNumber > 1);
        byte[] bytes = blob.toByteArray();
        LOGGER.debug(EventType.DATAFRAME_TO_BYTEARRAY_CONVERSION.getMarker(chunkNumber, EventType.Stage.END), "Converted DataFrame with id {} to binary data", chunkNumber);
        Map<String, Object> options = queryManager.getQuery().options;
        if (queryManager.isDebug)
            LOGGER.debug(EventType.MISC.getMarker(chunkNumber), "COLUMN SIZES {}", GrokConnect.gson.toJson(columnSizes(df, blob, bytes, QueryManager.columnTimings(options))));
        if (!QueryManager.gzipChunk(options, chunkNumber))
            return new Frame(bytes, false, df.rowCount, bytes.length);
        LOGGER.debug(EventType.COMPRESSION.getMarker(chunkNumber, EventType.Stage.START), "Compressing binary data with id {}...", chunkNumber);
        byte[] gzipped = gzip(bytes, QueryManager.gzipLevel(options));
        LOGGER.debug(EventType.COMPRESSION.getMarker(chunkNumber, EventType.Stage.END), "Compressed binary data with id {}: {} -> {} bytes", chunkNumber, bytes.length, gzipped.length);
        return new Frame(gzipped, true, df.rowCount, bytes.length);
    }

    // One gzip member, as any reader expects, its deflate blocks compressed by slices in parallel (as pigz does).
    static byte[] gzip(byte[] data, int level) throws IOException {
        int slices = Math.max(1, Math.ceilDiv(data.length, GZIP_SLICE));
        byte[][] deflated = new byte[slices][];
        IntConsumer deflate = n -> deflated[n] = deflate(data, n * GZIP_SLICE,
                Math.min(GZIP_SLICE, data.length - n * GZIP_SLICE), level, n == slices - 1);
        // a small result does not wait for the large ones
        if (slices == 1)
            deflate.accept(0);
        else
            EncodePool.forEach(slices, deflate);
        CRC32 crc = new CRC32();
        crc.update(data);
        int size = 18;
        for (byte[] slice : deflated)
            size += slice.length;
        ByteBuffer out = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        out.put(new byte[]{0x1f, (byte) 0x8b, Deflater.DEFLATED, 0, 0, 0, 0, 0, 0, (byte) 0xff});
        for (byte[] slice : deflated)
            out.put(slice);
        out.putInt((int) crc.getValue()).putInt(data.length);
        return out.array();
    }

    private static byte[] deflate(byte[] data, int from, int length, int level, boolean last) {
        Deflater pooled = DEFLATERS.poll();
        Deflater deflater = pooled == null ? new Deflater(level, true) : pooled;
        try {
            if (length > GZIP_SAMPLE && deflate(deflater, data, from + (length - GZIP_SAMPLE) / 2, GZIP_SAMPLE, 1, false).length > GZIP_SAMPLE * 0.9)
                level = Deflater.NO_COMPRESSION;
            return deflate(deflater, data, from, length, level, last);
        } finally {
            if (!DEFLATERS.offer(deflater))
                deflater.end();
        }
    }

    private static byte[] deflate(Deflater deflater, byte[] data, int from, int length, int level, boolean last) {
        try {
            byte[] out = new byte[length + length / 16 + 64];
            // the first call after a change of level only changes it, and may take no input
            deflater.setLevel(level);
            deflater.deflate(out, 0, out.length, Deflater.NO_FLUSH);
            deflater.setInput(data, from, length);
            if (last)
                deflater.finish();
            int size = 0;
            // a call that leaves room in the buffer has written everything, the flush included
            while (true) {
                size += deflater.deflate(out, size, out.length - size, Deflater.SYNC_FLUSH);
                if (last ? deflater.finished() : size < out.length)
                    return Arrays.copyOf(out, size);
                out = Arrays.copyOf(out, out.length * 2);
            }
        } finally {
            deflater.reset();
        }
    }

    static final class Frame {
        final byte[] bytes;
        final boolean gzipped;
        final int rowCount;
        final float bytesPerRow;

        Frame(byte[] bytes, boolean gzipped, int rowCount, int plainLength) {
            this.bytes = bytes;
            this.gzipped = gzipped;
            this.rowCount = rowCount;
            bytesPerRow = rowCount == 0 ? 0 : plainLength / (float) rowCount;
        }
    }

    private static List<Map<String, Object>> columnSizes(DataFrame df, TablesBlob blob, byte[] bytes, boolean timings) throws IOException {
        int[] offsets = blob.getColumnsOffsets(0);
        BufferAccessor reader = new BufferAccessor(bytes);
        List<Map<String, Object>> result = new ArrayList<>();
        for (int i = 0; i < offsets.length; i++) {
            int end = i + 1 < offsets.length ? offsets[i + 1] : blob.getLength();
            reader.bufPos = offsets[i];
            ByteArrayOutputStream gz = new ByteArrayOutputStream();
            try (GZIPOutputStream out = new GZIPOutputStream(gz)) {
                out.write(bytes, offsets[i], end - offsets[i]);
            }
            Column<?> col = df.getColumn(i);
            Map<String, Object> column = new LinkedHashMap<>();
            column.put("name", col.getName());
            column.put("type", col.getType());
            column.put("enc", reader.readColumnEncoderId());
            column.put("bytes", end - offsets[i]);
            column.put("gz", gz.size());
            if (timings) {
                // Opt-in re-encode of the column alone: the serialization writer exposes no per-column timing.
                long start = System.nanoTime();
                col.encode(new BufferAccessor());
                column.put("ms", Math.round((System.nanoTime() - start) / 1e5) / 10.0);
            }
            result.add(column);
        }
        return result;
    }

    public boolean skipLog(String level) {
        return skipLogging && !DEFAULT_LOG_LEVELS.contains(level);
    }

    public Session getSession() {
        return this.session;
    }
}
