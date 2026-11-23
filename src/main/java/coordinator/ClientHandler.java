
package coordinator;

import common.Message;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;

public class ClientHandler implements Runnable {

    private final Set<Socket> activeConnections;
    private final Socket socket;

    public ClientHandler(
            Socket socket,
            Set<Socket> activeConnections
    ) {
        this.socket = socket;
        this.activeConnections = activeConnections;
    }

    @Override
    public void run() {
        String clientAddress = socket.getRemoteSocketAddress().toString();

        try (
                socket;
                BufferedReader reader = new BufferedReader(new InputStreamReader(
                        socket.getInputStream(),
                        StandardCharsets.UTF_8))
        ) {
            String line;
            while ((line = reader.readLine()) != null) {
                try {
                    Message message = Message.fromJson(line);
                    System.out.printf("[%s] Received: %s | Request ID: %s%n", clientAddress, message.getType(), message.getRequestId());
                } catch (IllegalArgumentException e) {
                    System.err.println("[" + clientAddress + "] Invalid message: " + e.getMessage()
                    );
                }
            }

        } catch (IOException e) {
            System.err.println("[" + clientAddress + "] Connection error: " + e.getMessage());
        } finally {
            activeConnections.remove(socket);
            System.out.println("[" + clientAddress + "] Disconnected");
        }
    }
}
