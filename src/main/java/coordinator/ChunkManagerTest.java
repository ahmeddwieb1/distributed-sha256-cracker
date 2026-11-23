package coordinator;

import common.ChunkLease;

public class ChunkManagerTest {

    public static void main(String[] args) throws InterruptedException {

        ChunkManager manager = new ChunkManager(1000, 100);

        assert manager.getTotalChunks() == 10;
        System.out.println("Test 1 PASS: Chunk generation");

        ChunkLease lease = manager.assignNext("worker-1", 10000);

        assert lease != null;
        assert manager.getLeasedChunks() == 1;
        System.out.println("Test 2 PASS: Assignment");

        manager.completeChunk(
                lease.getChunkId(),
                "worker-1",
                lease.getGeneration()
        );

        assert manager.getCompletedChunks() == 1;
        System.out.println("Test 3 PASS: Completion");

        ChunkLease expired = manager.assignNext("worker-2", 1);

        Thread.sleep(10);

        int requeued = manager.requeueExpiredChunks();

        assert requeued == 1;
        assert manager.getPendingChunks() == 9;
        System.out.println("Test 4 PASS: Lease expiration");

        ChunkLease reassigned = manager.assignNext("worker-3", 10000);

        assert reassigned.getChunkId() == expired.getChunkId();
        assert reassigned.getGeneration() == 2;
        System.out.println("Test 5 PASS: Reassignment");

        System.out.println("All tests passed!");
    }
}