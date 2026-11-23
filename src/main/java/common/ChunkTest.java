package common;

public class ChunkTest {

    public static void main(String[] args) throws InterruptedException {

        // Test 1: Initial state
        Chunk chunk = new Chunk(1, 0, 100);

        assert chunk.getStatus() == ChunkStatus.PENDING;
        System.out.println("Test 1 PASS");

        // Test 2: Assign chunk
        ChunkLease lease = chunk.assign("main.java.worker-1", 10000);

        assert chunk.getStatus() == ChunkStatus.ASSIGNED;
        assert lease.getWorkerId().equals("main.java.worker-1");
        assert lease.getGeneration() == 1;
        System.out.println("Test 2 PASS");

        // Test 3: Reject duplicate assignment
        try {
            chunk.assign("main.java.worker-2", 10000);
            assert false;
        } catch (IllegalStateException e) {
            System.out.println("Test 3 PASS");
        }

        // Test 4: Reject wrong owner
        try {
            chunk.complete("main.java.worker-2", 1);
            assert false;
        } catch (IllegalStateException e) {
            System.out.println("Test 4 PASS");
        }

        // Test 5: Complete successfully
        chunk.complete("main.java.worker-1", 1);

        assert chunk.getStatus() == ChunkStatus.COMPLETED;
        System.out.println("Test 5 PASS");

        // Test 6: Expired lease
        Chunk expiredChunk = new Chunk(2, 100, 200);
        expiredChunk.assign("main.java.worker-1", 1);

        Thread.sleep(10);

        assert expiredChunk.requeueIfExpired();
        assert expiredChunk.getStatus() == ChunkStatus.PENDING;
        System.out.println("Test 6 PASS");

        // Test 7: Reassignment increments generation
        ChunkLease newLease = expiredChunk.assign("main.java.worker-2", 10000);

        assert newLease.getGeneration() == 2;
        System.out.println("Test 7 PASS");

        // Test 8: Cancellation
        expiredChunk.cancel();

        assert expiredChunk.getStatus() == ChunkStatus.CANCELLED;
        System.out.println("Test 8 PASS");

        System.out.println("All tests passed!");
    }
}