
package coordinator;

import common.Config;
import common.Message;
import common.MessageType;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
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
    /** Live client handlers; the global-cancellation ABORT is broadcast to all of them. */
    private final Set<ClientHandler> activeHandlers = ConcurrentHashMap.newKeySet();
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

    /** Maps the one-shot broadcast ABORT message to JSON lines. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Accept-loop flag; cleared by close() to end start(). */
    private volatile boolean running;
    /** Scans for expired chunk leases / silent (dead) workers. */
    private final ScheduledExecutorService leaseScheduler = Executors.newSingleThreadScheduledExecutor();
    /** Period of the lease / heartbeat scan, in ms. */
    private static final long LEASE_CHECK_INTERVAL = 20;
    /** A worker is declared dead after this much heartbeat silence (3+
     *  missed pings at the worker's 2 s interval). Must stay above the
     *  worker's heartbeat interval. */
    private static final long HEARTBEAT_DEAD_AFTER_MS = 7_000;
    /** Live monitoring dashboard port (bonus A); read-only, separate from
     *  the worker protocol port. */
    private static final int MONITOR_PORT = 5001;

    /** The optional monitoring dashboard; null when its port is taken. */
    private MonitorServer monitorServer;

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

        // Bonus A: start the read-only monitoring dashboard next to the
        // protocol port. A busy monitor port must not kill a run - just
        // log it and continue without the dashboard.
        try {
            this.monitorServer = new MonitorServer(
                    MONITOR_PORT,
                    this.workerRegistry,
                    this.chunkManager,
                    this.runStats,
                    this.coordinatorState,
                    this.startWallTimeNs,
                    this.config,
                    this.totalCandidates
            );
        } catch (IOException e) {
            System.err.printf(
                    "[Coordinator] Monitoring dashboard disabled: port %d unavailable (%s)%n",
                    MONITOR_PORT, e.getMessage());
        }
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
        // Bonus A: the dashboard mirrors state, so it is fine to start
        // any time after construction.
        if (monitorServer != null) {
            monitorServer.start();
        }
        try {
            while (running) {
                Socket clientSocket = serverSocket.accept();
                System.out.println("New connection: " + clientSocket.getRemoteSocketAddress());
                // Track the socket so close() can unblock its handler.
                activeConnections.add(clientSocket);

                ClientHandler handler = new ClientHandler(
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
                );
                // Track the handler so the global-cancellation ABORT can be
                // broadcast to every live worker (removed in its finally).
                activeHandlers.add(handler);
                try {
                    clientPool.execute(handler);
                } catch (RejectedExecutionException e) {
                    activeHandlers.remove(handler);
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
        activeHandlers.clear();

        // The dashboard is just a viewer: stop it when the run is over.
        if (monitorServer != null) {
            monitorServer.close();
        }

        System.out.println("[Coordinator] Shutdown complete.");
    }

    /**
     * Pushes an explicit ABORT to every live worker connection (PDF
     * Requirement 3, low-latency global cancellation).
     *
     * The handler's socket write is synchronized on its own writer, so a
     * handler that is mid-send of a normal response simply yields and
     * this push lands right after. Workers that are blocked in a receive
     * wake up immediately and stop their in-flight chunk within one hash
     * iteration; the later {@link #close()} that severs the sockets is
     * the safety net in case a push races a disconnected peer.
     */
    void broadcastAbort(String reason) {
        Message abort = new Message(MessageType.ABORT, UUID.randomUUID().toString(),
                MAPPER.createObjectNode().put("message", reason));
        for (ClientHandler handler : activeHandlers) {
            handler.pushAbort(abort);
        }
    }

    /** Removes a handler whose connection has ended (called from its finally). */
    void unregisterHandler(ClientHandler handler) {
        activeHandlers.remove(handler);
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
                detectDeadWorkers();
            } catch (Exception e) {
                System.err.println(
                        "[Coordinator] Lease scheduler error: " + e.getMessage()
                );
            }
        }, LEASE_CHECK_INTERVAL, LEASE_CHECK_INTERVAL, TimeUnit.MILLISECONDS);
    }

    /**
     * Heartbeat liveness sweep (PDF Requirement 2): a worker that has not
     * sent a HEARTBEAT for {@link #HEARTBEAT_DEAD_AFTER_MS} is declared
     * dead (crash, closed lid, Wi-Fi off). Its exact chunk - remembered
     * from the last heartbeat and/or still visible as ASSIGNED - is
     * requeued immediately, so a surviving device takes over the same
     * range without waiting for the full lease to expire.
     *
     * Called by the lease scheduler (single thread); the stale-result
     * fencing (generation bump on re-assignment) still protects against a
     * zombie worker that comes back and reports late results.
     */
    private void detectDeadWorkers() {
        long now = System.currentTimeMillis();
        List<WorkerInfo> workers = workerRegistry.snapshot();
        if (workers.isEmpty()) {
            return;
        }
        for (WorkerInfo info : workers) {
            long sinceMs = now - info.getLastHeartbeatMs();
            if (sinceMs < HEARTBEAT_DEAD_AFTER_MS) {
                continue;
            }
            // Heartbeat stopped: log once, then reclaim the exact range
            // it was holding. (Requeue details are logged by ChunkManager.)
            if (info.flagDead()) {
                System.out.printf(
                        "[Coordinator] Worker %s (%s) declared dead: no heartbeat for %d ms%n",
                        info.getWorkerId(), info.getHostname(), sinceMs);
            }
            chunkManager.requeueWorkerChunks(info.getWorkerId());
        }
    }
}
