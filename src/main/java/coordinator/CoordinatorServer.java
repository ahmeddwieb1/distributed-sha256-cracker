package coordinator;
import java.util.concurrent.atomic.AtomicBoolean;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class CoordinatorServer implements AutoCloseable {

//  todo : learn more about ServerSocket and AutoCloseable and ExecutorService
    private final ServerSocket serverSocket;
    private final ExecutorService clientPool;
    private final Set<Socket> activeConnections = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean(false);
//  todo what is the volatile
    private volatile boolean running;

    public CoordinatorServer(int port) throws IOException {
        this.serverSocket = new ServerSocket(port);
        this.clientPool = Executors.newCachedThreadPool();
    }

    public void start() throws IOException {
        if (running) {
            throw new IllegalStateException("Server is already running");
        }

        running = true;
        System.out.println("Coordinator listening on port "+ serverSocket.getLocalPort());

        try {
            while (running) {
                Socket clientSocket = serverSocket.accept();
                System.out.println("New connection: " + clientSocket.getRemoteSocketAddress());
                activeConnections.add(clientSocket);
                clientPool.submit(
                        new ClientHandler(clientSocket, activeConnections)
                );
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

        activeConnections.clear();
        clientPool.shutdownNow();
        System.out.println("Coordinator stopped.");
    }

    public static void main(String[] args) throws IOException {
        int port = 5000;
        CoordinatorServer server = new CoordinatorServer(port);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        server.start();
    }
}
