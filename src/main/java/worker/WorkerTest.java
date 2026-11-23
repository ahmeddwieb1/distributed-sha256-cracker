package worker;

import common.Chunk;
import hashing.HashingService;

public class WorkerTest {

    public static void main(String[] args) throws Exception {

        String target =
                "fd5f56b40a79a385708428e7b32ab996a681080a166a2206e750eb4819186145";

        byte[] targetHash = HashingService.targetToBytes(target);

        Chunk chunk = new Chunk(1, 0,
                hashing.PasswordGenerator.TOTAL_COMBINATIONS);

        try (Worker worker = new Worker("worker-1", 4)) {

            long start = System.nanoTime();

            String result = worker.processChunk(chunk, targetHash);

            long end = System.nanoTime();

            System.out.println("Worker: " + worker.getWorkerId());
            System.out.println("Result: " + result);

            System.out.printf(
                    "Execution time: %.3f seconds%n",
                    (end - start) / 1_000_000_000.0
            );

            assert "99999".equals(result);
        }

        System.out.println("Worker test PASS");
    }
}