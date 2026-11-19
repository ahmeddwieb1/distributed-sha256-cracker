import hashing.HashingService;
import hashing.PasswordGenerator;
import worker.HashCracker;

import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class Main {

    private static final String TARGET_HEX =
            "fd5f56b40a79a385708428e7b32ab996a681100a166a2206e750eb4819186145";

    private static final int THREAD_COUNT = Runtime.getRuntime().availableProcessors();

    public static void main(String[] args) {

        byte[] targetHash = HashingService.targetToBytes(TARGET_HEX);
        AtomicBoolean found = new AtomicBoolean(false);
        ExecutorService executor = Executors.newFixedThreadPool(THREAD_COUNT);
        CompletionService<String> completionService = new ExecutorCompletionService<>(executor);
        long startTime = System.nanoTime();

        try {
            long chunkSize = PasswordGenerator.TOTAL_COMBINATIONS / THREAD_COUNT;
            long remainder = PasswordGenerator.TOTAL_COMBINATIONS % THREAD_COUNT;
            // Submit one independent search task per worker.
            long startIndex = 0;

            for (int worker = 0; worker < THREAD_COUNT; worker++) {
                System.out.println("chunk size: " + chunkSize+" worker " + worker);
                long currentChunk = chunkSize + (worker < remainder ? 1 : 0);
                long endIndex = startIndex + currentChunk;

                final long workerStart = startIndex;
                final long workerEnd = endIndex;

                completionService.submit(() -> HashCracker.searchRange(workerStart, workerEnd, targetHash, found));
                startIndex = endIndex;
            }

            String result = null;

            // Collect results as workers complete.
            for (int i = 0; i < THREAD_COUNT; i++) {
                Future<String> future = completionService.take();
                String password = future.get();

                if (password != null) {
                    result = password;
                    found.set(true);
                    break;
                }
            }

            long endTime = System.nanoTime();
            double elapsedSeconds = (endTime - startTime) / 1_000_000_000.0;

            if (result != null) {
                System.out.println("[+] Password found: " + result);
            } else {
                System.out.println("[-] Password not found.");
            }

            System.out.printf("Execution time: %.3f seconds%n", elapsedSeconds);

            System.out.println("Worker threads: " + THREAD_COUNT);

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("Search interrupted.");
        } catch (ExecutionException e) {
            System.err.println("Worker failed: " + e.getCause());
        } finally {
            // Stop remaining tasks and release executor resources.
            executor.shutdownNow();

            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    System.err.println("Some workers did not terminate.");
                }
            } catch (InterruptedException e) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }
}