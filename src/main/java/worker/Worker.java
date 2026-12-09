package worker;

import common.Chunk;
import hashing.PasswordGenerator;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The local hashing engine of a worker node.
 *
 * Owns a fixed pool of {@code threadCount} hashing threads (the thread
 * count is a CLI input, defaulting to the machine's core count) and
 * splits every assigned chunk into equal ranges, one per thread.
 *
 * The pool is created once and reused across all chunks, so thread
 * startup cost is paid a single time per worker lifetime.
 */
public class Worker implements AutoCloseable {

    /** Id assigned by the coordinator; used in logs only. */
    private final String workerId;
    /** Number of local hashing threads. */
    private final int threadCount;

    /** Hashing thread pool, shared by all chunks of this worker. */
    private final ExecutorService executor;
    /**
     * Cancellation flag for the chunk currently being processed - the
     * {@link #cancelCurrentChunk()} contract (interrupting a running
     * chunk from another thread). null between chunks.
     */
    private volatile AtomicBoolean activeCancellation;

    /**
     * Creates the worker and its fixed-size hashing pool.
     *
     * @param threadCount number of local hashing threads (must be > 0)
     */
    public Worker(String workerId, int threadCount) {
        if (threadCount <= 0) {
            throw new IllegalArgumentException("Invalid thread count");
        }
        this.workerId = workerId;
        this.threadCount = threadCount;
        this.executor = Executors.newFixedThreadPool(threadCount);
        System.out.printf("Worker %s initialized with %d threads%n", workerId, threadCount);
    }

    /**
     * Searches the whole chunk across all local threads.
     *
     * The chunk range is divided evenly (the remainder is distributed
     * one extra index at a time to the first threads so nothing is
     * skipped). Each thread searches its slice via
     * {@link HashCracker#searchRange}; threads check the shared
     * {@code found} flag so they stop as soon as anyone finds the
     * password.
     *
     * @param generator  keyspace (charset + length) all candidates are decoded with
     * @param targetHash target SHA-256 bytes
     * @return the found password, or null if the chunk contained no match
     */
    public String processChunk(Chunk chunk, PasswordGenerator generator, byte[] targetHash)
            throws InterruptedException, ExecutionException {
        long start = chunk.getStart();
        long end = chunk.getEnd();

        long total = end - start;

        // Even split: base size per thread + one extra index for the
        // first `remainder` threads, so the slices exactly cover
        // [start, end) with no overlaps or gaps.
        long chunkSize = total / threadCount;
        long remainder = total % threadCount;

        // Shared stop flags for this chunk:
        // - found: set by the thread that found the password; the other
        //   threads see it on their next loop iteration and stop early.
        // - cancelled: the cooperative cancellation switch (cancelCurrentChunk).
        AtomicBoolean found = new AtomicBoolean(false);
        // CompletionService decouples task submission from completion:
        // whichever thread finishes first is the first to be taken below.
        CompletionService<String> completion = new ExecutorCompletionService<>(executor);
        List<Future<String>> futures = new ArrayList<>();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        // Expose the flag (volatile read) to cancelCurrentChunk() callers.
        activeCancellation = cancelled;
        long currentStart = start;

        // Submit one task per thread, each covering one slice.
        for (int i = 0; i < threadCount; i++) {
            long currentSize = chunkSize + (i < remainder ? 1 : 0);
            if (currentSize == 0) {
                continue;
            }
            long currentEnd = currentStart + currentSize;
            long taskStart = currentStart;
            long taskEnd = currentEnd;
            futures.add(completion.submit(() -> {
                String threadName = Thread.currentThread().getName();
                long taskStartTime = System.currentTimeMillis();
                System.out.printf("[Worker %s] Thread %s STARTED | Range [%d, %d)%n", workerId, threadName, taskStart, taskEnd);
                try {
                    return HashCracker.searchRange(taskStart, taskEnd, generator, targetHash, found, cancelled);
                }
                finally {
                    long duration = System.currentTimeMillis() - taskStartTime;
                    System.out.printf("[Worker %s] Thread %s FINISHED | Duration: %d ms%n", workerId, threadName, duration);
                }
            }));
            currentStart = currentEnd;
        }
        try {
            // Reap tasks in completion order: the first non-null result is
            // the password; everything else returned null (slice clean).
            for (int i = 0; i < futures.size(); i++) {
                String result = completion.take().get();
                if (result != null) {
                    // Found: interrupt the still-running sibling tasks.
                    for (Future<String> future : futures) {
                        future.cancel(true);
                    }
                    return result;
                }
            }
            return null;
        } catch (InterruptedException | ExecutionException e) {
            // Propagate the failure, but never leave tasks running.
            for (Future<String> future : futures) {
                future.cancel(true);
            }
            throw e;
        } finally {
            // No chunk is in flight anymore; detach the flag.
            activeCancellation = null;
        }
    }

    /**
     * Cooperative cancellation of the chunk in progress (PDF
     * "cancellation" requirement): sets the shared flag that the
     * cracker threads check every iteration. No-op between chunks.
     */
    public void cancelCurrentChunk() {
        AtomicBoolean cancellation = activeCancellation;

        if (cancellation != null) {
            cancellation.set(true);
        }
    }

    /**
     * Worker shutdown: cancel any in-flight chunk, stop the pool, and
     * escalate to a forced shutdown if the threads miss the 5 s window.
     */
    @Override
    public void close() {
        cancelCurrentChunk();
        executor.shutdown();

        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                System.out.println("[Worker] Forcing shutdown of local threads.");
                executor.shutdownNow();

                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    System.err.println("[Worker] Some threads did not terminate.");
                }
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public String getWorkerId() {
        return workerId;
    }
}