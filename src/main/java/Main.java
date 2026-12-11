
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


    private static final String TARGET_HEX = TARGET_99999;

    // Keyspace: charset and password length L (defaults from Config).
    private static final String CHARSET = Config.CHARSET_DEFAULT;
    private static final int PASSWORD_LENGTH = Config.LENGTH_DEFAULT;

    // Lease duration: 10 seconds
    private static final long LEASE_DURATION = 10_000L;

    // Target number of chunks. Chunk size is rounded up so the coordinator
    // creates exactly this many chunks.
    private static final long TARGET_CHUNK_COUNT = 100L;

    public static void main(String[] args) {

        // The target is a RUNTIME argument, so switching to a different
        // secret never requires a rebuild: the value is forwarded to every
        // worker in the REGISTER_ACK.
        String targetHex = resolveTarget(args);

        Config config = new Config(targetHex, CHARSET, PASSWORD_LENGTH);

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

            System.out.println("Target hash: " + config.getTargetHash()
                    + (targetHex.equals(TARGET_HEX) ? "" : " (from command line)"));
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

    /**
     * Resolves the target hash: an optional first CLI argument, otherwise the
     * compiled default. Accepts either a known vector name
     * ({@code aaaaa}, {@code z9x2a}, {@code 99999}, {@code imcq6},
     * {@code not-found}) or a raw 64-char lowercase SHA-256 hex digest of any
     * secret you choose.
     *
     * <pre>
     * java -cp ds-cracker.jar Main                  # default target (TARGET_HEX)
     * java -cp ds-cracker.jar Main aaaaa             # named vector
     * java -cp ds-cracker.jar Main ed968e84...f51a6e2  # raw SHA-256 hex
     * </pre>
     */
    private static String resolveTarget(String[] args) {
        if (args.length == 0 || args[0].isBlank()) {
            return TARGET_HEX;
        }

        String a = args[0];

        switch (a.toLowerCase()) {
            case "aaaaa":
                return TARGET_AAAAA;
            case "z9x2a":
                return TARGET_Z9X2A;
            case "99999":
                return TARGET_99999;
            case "imcq6":
                return TARGET_IMCQ6;
            case "not-found":
            case "notfound":
                return TARGET_NOT_FOUND;
            default:
                if (a.matches("[0-9a-f]{64}")) {
                    return a;
                }
                // Uppercase hex is accepted but normalised (Config requires lowercase).
                if (a.toLowerCase().matches("[0-9a-f]{64}")) {
                    return a.toLowerCase();
                }
                throw new IllegalArgumentException(
                        "Unknown target: '" + a + "'.\n"
                        + "  Use a vector name (aaaaa | z9x2a | 99999 | imcq6 | not-found)\n"
                        + "  or a 64-char SHA-256 hex digest of the secret.\n"
                        + "  Compute one with:  echo -n <password> | sha256sum");
        }
    }
}
