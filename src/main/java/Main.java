
import coordinator.ChunkManager;
import coordinator.CoordinatorServer;
import coordinator.CoordinatorState;
import coordinator.RunOutcome;
import coordinator.WorkerRegistry;
import hashing.PasswordGenerator;
import hashing.HashingService;

/**
 * Entry point of the COORDINATOR (master node).
 *
 * Wires up the run - keyspace parameters, chunking, target hash -
 * starts the {@link CoordinatorServer} and blocks on its accept loop.
 * When the run reaches a terminal outcome the server's handler shuts
 * it down; control returns here and the final outcome is printed.
 *
 * Workers join this coordinator over TCP (default port 5000) and pull
 * chunks until the whole keyspace is exhausted or the password is found.
 */
public class Main {

    /** Port the coordinator listens on for worker connections. */
    private static final int PORT = 5000;

//         "ed968e840d10d2d313a870bc131a4e2c311d7ad09bdf32b3418147221f51a6e2";  // -----> aaaaa
//         "4bb69746315810346f5e4262a0c4e3bc5ee6e609625c9afee2b32b9e06fbd75f";   // >>>> z9x2a
//         "ae3c6b853e2ceac1b0a05b70a394d5076cc0045afe455a6c0b11a8e619d60d96";// ------> imcq6
    /** The target SHA-256 hash the cluster searches for (the test vector "99999").
     *  Must be kept in sync with WorkerClient's copy. */
    private static final String TARGET_HEX = "fd5f56b40a79a385708428e7b32ab996a681080a166a2206e750eb4819186145"; // >>>> 99999

    /** Lease duration: 10 seconds. If a worker misses it, its chunk
     *  is requeued and picked up by another node (fault tolerance). */
    private static final long LEASE_DURATION = 10_000L;

    /** Approximate number of chunks the keyspace is split into. The
     *  chunk size is ceil-divided so the ChunkManager creates exactly
     *  this many chunks (last one possibly shorter). */
    private static final long TARGET_CHUNK_COUNT = 30L;

    public static void main(String[] args) {

        // Keyspace: N (charset size) ^ L (password length), e.g. 36^5.
        long totalCombinations = PasswordGenerator.TOTAL_COMBINATIONS;

        if (totalCombinations <= 0) {
            throw new IllegalStateException("Total combinations must be greater than zero.");
        }

        // ceilDiv so the chunk count stays at (roughly) TARGET_CHUNK_COUNT.
        long chunkSize = Math.max(1L, Math.ceilDiv(totalCombinations, TARGET_CHUNK_COUNT));
        ChunkManager chunkManager = new ChunkManager(totalCombinations, chunkSize);
        WorkerRegistry workerRegistry = new WorkerRegistry();
        CoordinatorState coordinatorState = new CoordinatorState();
        byte[] targetHash = HashingService.targetToBytes(TARGET_HEX);

        try {
            CoordinatorServer server = new CoordinatorServer(
                    PORT,
                    chunkManager,
                    workerRegistry,
                    coordinatorState,
                    LEASE_DURATION,
                    targetHash,
                    totalCombinations
            );

            // Ctrl+C / kill -TERM also ends the run cleanly.
            Runtime.getRuntime().addShutdownHook(new Thread(server::close));

            System.out.println("Total combinations: " + totalCombinations);
            System.out.println("Chunk size: " + chunkSize);
            System.out.println("Total chunks: " + chunkManager.getTotalChunks());
            // Blocks here until the run terminates (found / exhausted / close).
            server.start();

            RunOutcome outcome = coordinatorState.getOutcome();
            if (outcome != null && outcome.found()) {
                System.out.println("Final password: " + outcome.password());
            } else if (outcome != null) {
                System.out.println("Final result: NOT FOUND");
            }
        } catch (Exception e) {
            System.err.println("Coordinator failed: " + e.getMessage());
            e.printStackTrace();
        }
    }
}
