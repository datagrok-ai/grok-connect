package serialization;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.stream.IntStream;

public class EncodePoolTest {
    private static final int THREADS = Runtime.getRuntime().availableProcessors();

    @Test
    public void runsEveryTaskOnce() {
        AtomicIntegerArray runs = new AtomicIntegerArray(1000);
        EncodePool.forEach(1000, runs::incrementAndGet);
        for (int i = 0; i < 1000; i++)
            Assertions.assertEquals(1, runs.get(i));
        EncodePool.forEach(0, i -> Assertions.fail());
    }

    @Test
    public void manyQueriesUseAThreadPerCpu() {
        AtomicInteger running = new AtomicInteger(), most = new AtomicInteger();
        List<CompletableFuture<Void>> queries = IntStream.range(0, 20).mapToObj(q -> CompletableFuture.runAsync(() ->
                EncodePool.forEach(50, i -> {
                    most.accumulateAndGet(running.incrementAndGet(), Math::max);
                    Thread.onSpinWait();
                    running.decrementAndGet();
                }), r -> new Thread(r).start())).toList();
        queries.forEach(CompletableFuture::join);
        Assertions.assertTrue(most.get() <= THREADS, most + " tasks at once");
    }

    @Test
    public void theFirstQueryIsServedFirst() throws Exception {
        CountDownLatch busy = new CountDownLatch(THREADS), go = new CountDownLatch(1);
        CompletableFuture<Void> blocker = CompletableFuture.runAsync(() -> EncodePool.forEach(THREADS, i -> {
            busy.countDown();
            try {
                go.await();
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }), r -> new Thread(r).start());
        busy.await();
        AtomicInteger started = new AtomicInteger();
        int count = THREADS * 4;
        int[] order = new int[count * 2];
        CompletableFuture<?>[] queries = new CompletableFuture<?>[2];
        for (int q = 0; q < 2; q++) {
            int from = q * count;
            Thread thread = new Thread(() -> EncodePool.forEach(count, i -> order[from + i] = started.incrementAndGet()));
            queries[q] = CompletableFuture.runAsync(thread, r -> new Thread(r).start());
            // queued, all of it, before the next one comes
            while (EncodePool.queued() < from + count)
                Thread.onSpinWait();
        }
        go.countDown();
        CompletableFuture.allOf(queries).join();
        blocker.join();
        int firstDone = IntStream.range(0, count).map(i -> order[i]).max().getAsInt();
        Assertions.assertTrue(firstDone < count + THREADS, "the first query's last task started as number " + firstDone);
    }

    @Test
    public void throwsWhatTheTaskThrew() {
        Assertions.assertThrows(IllegalStateException.class, () -> EncodePool.forEach(3, i -> { throw new IllegalStateException(); }));
        // SessionHandler reboots the server on this one
        Assertions.assertThrows(OutOfMemoryError.class, () -> EncodePool.forEach(3, i -> { throw new OutOfMemoryError(); }));
    }
}
