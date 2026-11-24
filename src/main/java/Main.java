
import coordinator.ChunkManager;
import coordinator.CoordinatorServer;
import coordinator.CoordinatorState;
import coordinator.WorkerRegistry;
import hashing.PasswordGenerator;

public class Main {

    private static final int PORT = 5000;

    // Lease duration: 30 seconds
    private static final long LEASE_DURATION = 30_000L;

    // Aim for around 1000 chunks to allow work distribution
    // across multiple workers.
    private static final long TARGET_CHUNK_COUNT = 1_0L;

    public static void main(String[] args) {

        long totalCombinations = PasswordGenerator.TOTAL_COMBINATIONS;

        if (totalCombinations <= 0) {
            throw new IllegalStateException("Total combinations must be greater than zero.");
        }

        long chunkSize = Math.max(1L, totalCombinations / TARGET_CHUNK_COUNT
        );

        ChunkManager chunkManager = new ChunkManager(totalCombinations, chunkSize);

        WorkerRegistry workerRegistry = new WorkerRegistry();
        CoordinatorState coordinatorState = new CoordinatorState();
        try {
            CoordinatorServer server = new CoordinatorServer(
                    PORT,
                    chunkManager,
                    workerRegistry,
                    coordinatorState,
                    LEASE_DURATION
            );

            Runtime.getRuntime().addShutdownHook(new Thread(server::close));

            System.out.println("Total combinations: " + totalCombinations);
            System.out.println("Chunk size: " + chunkSize);
            System.out.println("Total chunks: " + chunkManager.getTotalChunks());
            server.start();
            if (coordinatorState.isPasswordFound()) {
                System.out.println("Final password: " + coordinatorState.getFoundPassword());
            }
        } catch (Exception e) {
            System.err.println("Coordinator failed: " + e.getMessage());
            e.printStackTrace();
        }
    }
}
