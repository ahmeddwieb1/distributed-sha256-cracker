package worker;

import common.Chunk;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

public class Worker implements AutoCloseable {

    private final String workerId;
    private final int threadCount;

    private final ExecutorService executor;
    private volatile AtomicBoolean activeCancellation;

    public Worker(String workerId, int threadCount) {
        if (threadCount <= 0) {
            throw new IllegalArgumentException("Invalid thread count");
        }
        this.workerId = workerId;
        this.threadCount = threadCount;
        this.executor = Executors.newFixedThreadPool(threadCount);
        System.out.printf("Worker %s initialized with %d threads%n", workerId, threadCount);
    }

    //    Implement Chunk Execution
    public String processChunk(Chunk chunk, byte[] targetHash)
            throws InterruptedException, ExecutionException {
        long start = chunk.getStart();
        long end = chunk.getEnd();

        long total = end - start;

        long chunkSize = total / threadCount;
        long remainder = total % threadCount;

        AtomicBoolean found = new AtomicBoolean(false);
        CompletionService<String> completion = new ExecutorCompletionService<>(executor);
        List<Future<String>> futures = new ArrayList<>();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        activeCancellation = cancelled;
        long currentStart = start;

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
                    return HashCracker.searchRange(taskStart, taskEnd, targetHash, found, cancelled);
                }
                finally {
                    long duration = System.currentTimeMillis() - taskStartTime;
                    System.out.printf("[Worker %s] Thread %s FINISHED | Duration: %d ms%n", workerId, threadName, duration);
                }
            }));
            currentStart = currentEnd;
        }
        try {
            for (int i = 0; i < futures.size(); i++) {
                String result = completion.take().get();
                if (result != null) {
                    for (Future<String> future : futures) {
                        future.cancel(true);
                    }
                    return result;
                }
            }
            return null;
        } catch (InterruptedException | ExecutionException e) {
            for (Future<String> future : futures) {
                future.cancel(true);
            }
            throw e;
        }finally {
            activeCancellation = null;
        }
    }
    //   cancel method
    public void cancelCurrentChunk() {
        AtomicBoolean cancellation = activeCancellation;

        if (cancellation != null) {
            cancellation.set(true);
        }
    }

    //Worker Shutdown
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