
package coordinator;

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

public class CoordinatorServer implements AutoCloseable {

    private final ServerSocket serverSocket;
    private final ExecutorService clientPool;
    private final Set<Socket> activeConnections = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final CoordinatorState coordinatorState;
    //  todo what is the volatile
    private final ChunkManager chunkManager;
    private final WorkerRegistry workerRegistry;
    private final long leaseDuration;

    private volatile boolean running;
    //  todo ScheduledExecutorService
    private final ScheduledExecutorService leaseScheduler = Executors.newSingleThreadScheduledExecutor();
    private static final long LEASE_CHECK_INTERVAL = 20;

    public CoordinatorServer(int port, ChunkManager chunkManager, WorkerRegistry workerRegistry, CoordinatorState coordinatorState, long leaseDuration) throws IOException {
        this.chunkManager = Objects.requireNonNull(
                chunkManager, "ChunkManager is required"
        );
        this.workerRegistry = Objects.requireNonNull(workerRegistry, "WorkerRegistry is required");
        this.coordinatorState = Objects.requireNonNull(coordinatorState, "coordinatorState is required");
        if (leaseDuration <= 0) {
            throw new IllegalArgumentException("Lease duration must be positive");
        }
        this.leaseDuration = leaseDuration;
        this.serverSocket = new ServerSocket(port);
        this.clientPool = Executors.newCachedThreadPool();
    }

    public void start() throws IOException {
        if (closed.get()) {
            throw new IllegalStateException("Server is already closed");
        }

        if (running) {
            throw new IllegalStateException("Server is already running");
        }

        running = true;
        System.out.println("Coordinator listening on port "+ serverSocket.getLocalPort());
        startLeaseScheduler();
        try {
            while (running) {
                Socket clientSocket = serverSocket.accept();
                System.out.println("New connection: " + clientSocket.getRemoteSocketAddress());
                activeConnections.add(clientSocket);

                try {
                    clientPool.execute(
                            new ClientHandler(
                                    clientSocket,
                                    activeConnections,
                                    chunkManager,
                                    workerRegistry,
                                    coordinatorState,
                                    leaseDuration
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

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }

        running = false;
        try {
            serverSocket.close();
        } catch (IOException e) {
            System.err.println("Error closing server: " + e.getMessage());
        }

        for (Socket socket : activeConnections) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }

        leaseScheduler.shutdownNow();
        activeConnections.clear();
        clientPool.shutdownNow();
        System.out.println("Coordinator stopped.");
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
