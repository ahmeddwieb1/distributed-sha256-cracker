package worker;

import common.Chunk;

import java.util.concurrent.*;

public class WorkerCancellationTest {

    public static void main(String[] args) throws Exception {

        Worker worker = new Worker("worker-1", 4);

        Chunk chunk = new Chunk(
                1, 0, 36L * 36 * 36 * 36 * 36
        );

        byte[] target = new byte[32];

        ExecutorService testExecutor =
                Executors.newSingleThreadExecutor();

        Future<String> future = testExecutor.submit(
                () -> worker.processChunk(chunk, target)
        );

        Thread.sleep(100);

        worker.cancelCurrentChunk();

        String result = future.get(2, TimeUnit.SECONDS);

        assert result == null;

        System.out.println("Cancellation test PASS");

        worker.close();
        testExecutor.shutdownNow();
    }
}