package serialization;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/// The CPU-heavy work of every query (columns, gzip slices): a thread per CPU, tasks in the order they came. Alone, a
/// query gets every CPU; under load the queries take turns. On the common ForkJoinPool some got its threads again and
/// again while others waited: the slowest took twice as long.
public final class EncodePool {
    private static final AtomicInteger THREADS = new AtomicInteger();
    private static final ThreadPoolExecutor POOL = (ThreadPoolExecutor) Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors(), r -> {
        Thread thread = new Thread(r, "encode-" + THREADS.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    });

    private EncodePool() {
    }

    static int queued() {
        return POOL.getQueue().size();
    }

    /// Runs [task] for 0..[count]-1 on the pool and waits for all of them; not to be called from a task.
    public static void forEach(int count, IntConsumer task) {
        CompletableFuture<?>[] tasks = new CompletableFuture<?>[count];
        for (int i = 0; i < count; i++) {
            int n = i;
            tasks[i] = CompletableFuture.runAsync(() -> task.accept(n), POOL);
        }
        try {
            CompletableFuture.allOf(tasks).join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause)
                throw cause;
            if (e.getCause() instanceof Error cause)
                throw cause;
            throw e;
        }
    }
}
