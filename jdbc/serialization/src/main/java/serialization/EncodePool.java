package serialization;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/// The CPU-heavy work of every query (columns, gzip slices): a thread per CPU, tasks in the order they came. A query
/// waits for what was queued before it, never for what came later. On the common ForkJoinPool some queries got its
/// threads again and again while others waited: the slowest took twice as long.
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

    /// Runs [task] for 0..[count]-1 on the pool and waits for all of them, also when one fails: they share the caller's
    /// arrays. Throws an Error rather than an exception, when there are both. Not to be called from a task.
    public static void forEach(int count, IntConsumer task) {
        CompletableFuture<?>[] tasks = new CompletableFuture<?>[count];
        Throwable failure = null;
        try {
            for (int i = 0; i < count; i++) {
                int n = i;
                tasks[i] = CompletableFuture.runAsync(() -> task.accept(n), POOL);
            }
        } catch (Throwable e) {
            failure = e;
        }
        for (int i = 0; i < count && tasks[i] != null; i++)
            try {
                tasks[i].join();
            } catch (CompletionException e) {
                if (failure == null || e.getCause() instanceof Error && !(failure instanceof Error))
                    failure = e.getCause();
            }
        if (failure instanceof Error error)
            throw error;
        if (failure != null)
            throw (RuntimeException) failure;
    }
}
