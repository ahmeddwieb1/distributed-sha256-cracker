
package coordinator;

import common.Config;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The master node of the cluster.
 *
 * Listens on a TCP port and, for every connecting worker, spawns a
 * {@link ClientHandler} on a cached thread pool. A second, single-thread
 * scheduler scans for expired chunk leases and requeues them, which is
 * the fault-tolerance path: a worker that crashes or loses Wi-Fi simply
 * stops answering, its leases expire, and its chunks return to the pool
 * for surviving workers.
 *
 * The server is shut down automatically when the run reaches a terminal
 * outcome (the handlers trigger it); {@link #close()} is idempotent, so
 * the JVM shutdown hook can also call it.
 */
public class CoordinatorServer implements AutoCloseable {

    /** Accepts new worker connections. */
    private final ServerSocket serverSocket;
    /** One thread per active worker connection; created/destroyed on demand. */
    private final ExecutorService clientPool;
    /** Live worker sockets; closed in bulk on shutdown to unblock readers. */
    private final Set<Socket> activeConnections = ConcurrentHashMap.newKeySet();
    /** Makes close() idempotent (safe from the shutdown hook too). */
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final CoordinatorState coordinatorState;
    private final ChunkManager chunkManager;
    private final WorkerRegistry workerRegistry;
    /** Milliseconds a worker holds a chunk before it may be requeued. */
    private final long leaseDuration;
    private final byte[] targetHash;
    /** Per-run cluster statistics shared with all client handlers. */
    private final RunStats runStats;
    /** Run start reference (ns) used for the final summary timing. */
    private final long startWallTimeNs;
    /** Total candidates in the keyspace (N^L), derived from the config. */
    private final long totalCandidates;
    /** Run keyspace: charset + length; sent to workers in REGISTER_ACK. */
    private final Config config;

    /** Accept-loop flag; cleared by close() to end start(). */
    private volatile boolean running;
    /** Scans for expired chunk leases so dead workers' work gets reclaimed. */
    private final ScheduledExecutorService leaseScheduler = Executors.newSingleThreadScheduledExecutor();
    /** Period of the lease scan, in ms. */
    private static final long LEASE_CHECK_INTERVAL = 20;

    /**
     * @param config run keyspace (charset + length N^L); forwarded to every
     *               worker on registration and used for the final summary
     * @throws IOException if the port cannot be bound
     */
    public CoordinatorServer(int port, ChunkManager chunkManager, WorkerRegistry workerRegistry, CoordinatorState coordinatorState, long leaseDuration, byte[] targetHash, Config config) throws IOException {
        this.chunkManager = Objects.requireNonNull(chunkManager, "ChunkManager is required");
        this.workerRegistry = Objects.requireNonNull(workerRegistry, "WorkerRegistry is required");
        this.coordinatorState = Objects.requireNonNull(coordinatorState, "coordinatorState is required");
        this.config = Objects.requireNonNull(config, "Config is required");
        if (leaseDuration <= 0) {
            throw new IllegalArgumentException("Lease duration must be positive");
        }
        this.leaseDuration = leaseDuration;

        if (targetHash == null || targetHash.length != 32) {
            throw new IllegalArgumentException("Invalid SHA-256 target hash");
        }
        this.targetHash = targetHash.clone();
        long totalCandidates = config.totalCombinations();
        if (totalCandidates <= 0) {
            throw new IllegalArgumentException("Total candidates must be positive");
        }
        this.totalCandidates = totalCandidates;

        // Per-run bookkeeping starts here: the run timer and the empty
        // stats accumulator that all client handlers share.
        this.runStats = new RunStats();
        this.startWallTimeNs = System.nanoTime();

        // Bind the listen socket (throws if the port is taken) and create
        // the pool that will run one handler per worker connection.
        this.serverSocket = new ServerSocket(port);
        this.clientPool = Executors.newCachedThreadPool();
    }

    /**
     * Blocks, accepting worker connections until the run finishes or
     * {@link #close()} is called.
     *
     * Each accepted socket is tracked in {@code activeConnections} and a
     * {@link ClientHandler} is submitted to the client pool. If the run
     * reaches a terminal outcome a handler calls close() from another
     * thread: accept() then throws SocketException, the loop exits, and
     * the finally-block close() is a no-op (idempotent).
     */
    public void start() throws IOException {
        if (closed.get()) {
            throw new IllegalStateException("Server is already closed");
        }

        if (running) {
            throw new IllegalStateException("Server is already running");
        }

        running = true;
        System.out.println("Coordinator listening on port "+ serverSocket.getLocalPort());
        // Start detecting dead workers (expired leases) immediately.
        startLeaseScheduler();
        try {
            while (running) {
                Socket clientSocket = serverSocket.accept();
                System.out.println("New connection: " + clientSocket.getRemoteSocketAddress());
                // Track the socket so close() can unblock its handler.
                activeConnections.add(clientSocket);

                try {
                    clientPool.execute(
                            new ClientHandler(
                                    clientSocket,
                                    activeConnections,
                                    chunkManager,
                                    workerRegistry,
                                    coordinatorState,
                                    leaseDuration,
                                    targetHash,
                                    this,
                                    runStats,
                                    startWallTimeNs,
                                    totalCandidates,
                                    config.getCharset(),
                                    config.getLength()
                            )
                    );
                } catch (RejectedExecutionException e) {
                    activeConnections.remove(clientSocket);
                    clientSocket.close();
                    if (running) {
                        throw e;
                    }
                }
            }
        } catch (SocketException e) {
            if (running) {
                throw e;
            }
        } finally {
            close();
        }
    }

    /**
     * Stops the coordinator: no more connections, all worker sockets
     * closed, schedulers and handler pools drained. Idempotent, so it
     * can be triggered concurrently by a handler, the JVM shutdown hook,
     * or the accept loop's finally block.
     *
     * <b>Caller restriction:</b> never call this from a client-pool
     * thread: step 4 awaits that pool's termination, which would deadlock
     * (a pool task waiting for its own pool). The terminal run cleanup in
     * {@link ClientHandler} therefore spawns a dedicated one-shot thread.
     */
    @Override
    public void close() {
        // Only the first caller performs the shutdown.
        if (!closed.compareAndSet(false, true)) {
            return;
        }

        // Tell the accept loop to stop.
        running = false;

        // 1. Stop accepting new connections.
        try {
            if (serverSocket != null && !serverSocket.isClosed()) {
                serverSocket.close();
            }
        } catch (IOException e) {
            System.err.println("[Coordinator] Error closing server socket: " + e.getMessage());
        }

        // 2. Close active client sockets to unblock their handlers.
        for (Socket socket : activeConnections) {
            try {
                socket.close();
            } catch (IOException e) {
                System.err.println("[Coordinator] Error closing client socket: " + e.getMessage());
            }
        }

        // 3. Stop the lease scheduler.
        leaseScheduler.shutdown();

        // 4. Let client handlers finish gracefully.
        clientPool.shutdown();

        awaitTermination(leaseScheduler, "Lease scheduler");
        awaitTermination(clientPool, "Client pool");

        activeConnections.clear();

        System.out.println("[Coordinator] Shutdown complete.");
    }

    /**
     * Waits up to 5 s for an executor to finish; escalates to
     * shutdownNow() and a final warning if it does not.
     */
    private void awaitTermination(ExecutorService executor, String name) {
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                System.out.println("[Coordinator] Forcing shutdown of " + name);
                executor.shutdownNow();

                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    System.err.println("[Coordinator] " + name + " did not terminate.");
                }
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void startLeaseScheduler() {
        leaseScheduler.scheduleWithFixedDelay(() -> {
            try {
                int requeued = chunkManager.requeueExpiredChunks();
                if (requeued > 0) {
                    System.out.printf("[Coordinator] Requeued %d expired chunks%n", requeued);
                }
            } catch (Exception e) {
                System.err.println(
                        "[Coordinator] Lease scheduler error: " + e.getMessage()
                );
            }
        }, LEASE_CHECK_INTERVAL, LEASE_CHECK_INTERVAL, TimeUnit.MILLISECONDS);
    }
}
