
import common.Config;
import coordinator.ChunkManager;
import coordinator.CoordinatorServer;
import coordinator.CoordinatorState;
import coordinator.RunOutcome;
import coordinator.WorkerRegistry;
import hashing.HashingService;

import static common.Config.*;

/**
 * Entry point of the COORDINATOR (master node).
 *
 * The run definition (target hash, charset, length L) lives in the
 * constants below - the single place to edit to configure a run. The
 * config is forwarded to every worker in the REGISTER_ACK, so the
 * worker carries no per-run data.
 */
public class Main {

    private static final int PORT = 5000;


    private static final String TARGET_HEX = TARGET_AAAAA;

    // Keyspace: charset and password length L (defaults from Config).
    private static final String CHARSET = Config.CHARSET_DEFAULT;
    private static final int PASSWORD_LENGTH = Config.LENGTH_DEFAULT;

    // Lease duration: 10 seconds
    private static final long LEASE_DURATION = 10_000L;

    // Target number of chunks. Chunk size is rounded up so the coordinator
    // creates exactly this many chunks.
    private static final long TARGET_CHUNK_COUNT = 30L;

    public static void main(String[] args) {

        Config config = new Config(TARGET_HEX, CHARSET, PASSWORD_LENGTH);

        long totalCombinations = config.totalCombinations();

        if (totalCombinations <= 0) {
            throw new IllegalStateException("Total combinations must be greater than zero.");
        }

        long chunkSize = Math.max(1L, Math.ceilDiv(totalCombinations, TARGET_CHUNK_COUNT));
        ChunkManager chunkManager = new ChunkManager(totalCombinations, chunkSize);
        WorkerRegistry workerRegistry = new WorkerRegistry();
        CoordinatorState coordinatorState = new CoordinatorState();
        byte[] targetHash = HashingService.targetToBytes(config.getTargetHash());

        try {
            CoordinatorServer server = new CoordinatorServer(
                    PORT,
                    chunkManager,
                    workerRegistry,
                    coordinatorState,
                    LEASE_DURATION,
                    targetHash,
                    config
            );

            // Ctrl+C / kill -TERM also ends the run cleanly.
            Runtime.getRuntime().addShutdownHook(new Thread(server::close));

            System.out.println("Target hash: " + config.getTargetHash());
            System.out.println("Total combinations: " + totalCombinations);
            System.out.println("Chunk size: " + chunkSize);
            System.out.println("Total chunks: " + chunkManager.getTotalChunks());
            // Blocks until the run terminates (found / exhausted / close).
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
