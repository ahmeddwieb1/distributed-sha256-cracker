
package worker;

import common.Message;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

public class WorkerClient implements AutoCloseable {

    private final Socket socket;
    private final BufferedReader reader;
    private final BufferedWriter writer;

    public WorkerClient(String host, int port) throws IOException {
        this.socket = new Socket(host, port);

        this.reader = new BufferedReader(
                new InputStreamReader(
                        socket.getInputStream(),
                        StandardCharsets.UTF_8)
        );

        this.writer = new BufferedWriter(
                new OutputStreamWriter(
                        socket.getOutputStream(),
                        StandardCharsets.UTF_8)
        );

        System.out.println("Connected to Coordinator: " + host + ":" + port);
    }

    public synchronized void send(Message message) throws IOException {
        String json = message.toJson();

        writer.write(json);
        writer.newLine();
        writer.flush();
    }

    public Message receive() throws IOException {
        String line = reader.readLine();

        if (line == null) {
            return null;
        }
        return Message.fromJson(line);
    }

    @Override
    public void close() throws IOException {
        socket.close();
        System.out.println("Disconnected from Coordinator.");
    }

    public static void main(String[] args) throws IOException {
        try (WorkerClient client = new WorkerClient("127.0.0.1", 5000)) {

            Message register = new Message(
                    common.MessageType.REGISTER,
                    java.util.UUID.randomUUID().toString(),
                    com.fasterxml.jackson.databind.node.JsonNodeFactory
                            .instance.objectNode()
                            .put("hostname", "worker-01")
                            .put("threadCount",
                                    Runtime.getRuntime().availableProcessors())
            );

            client.send(register);

            System.out.println("REGISTER sent successfully.");
        }
    }
}
