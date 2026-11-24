package worker;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import common.Chunk;
import common.Message;
import common.MessageType;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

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

    public static void main(String[] args) throws Exception {
        String host = args.length > 0 ? args[0] : "127.0.0.1";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 5000;
        int threadCount = Runtime.getRuntime().availableProcessors();



        try (WorkerClient client = new WorkerClient(host, port)) {
            var factory = JsonNodeFactory.instance;

            String regReqId = UUID.randomUUID().toString();
            var regPayload = factory.objectNode()
                    .put("hostname", "worker-01")
                    .put("threadCount", threadCount)
                    .put("deviceType", "LAPTOP");

            client.send(new Message(MessageType.REGISTER, regReqId, regPayload));
            Message ack = client.receive();
            if (ack == null) {
                System.out.println("Server closed connection before REGISTER_ACK");
                return;
            }
            System.out.println("Received: " + ack.getType() + " | payload: " + ack.getPayload());
            if (ack.getType() != MessageType.REGISTER_ACK || ack.getPayload() == null || !ack.getPayload().hasNonNull("workerId")) {
                return;
            }
            String workerId = ack.getPayload().get("workerId").asText();

            String chunkReqId = UUID.randomUUID().toString();
            var chunkPayload = factory.objectNode().put("workerId", workerId);
            client.send(new Message(MessageType.REQUEST_CHUNK, chunkReqId, chunkPayload));

            Message resp = client.receive();
            if (resp == null) {
                System.out.println("Server closed connection before chunk response");
                return;
            }
            System.out.println("Received: " + resp.getType() + " | payload: " + resp.getPayload());

            if (resp.getType() == MessageType.CHUNK_ASSIGNMENT && resp.getPayload() != null) {
                var p = resp.getPayload();
                long chunkId = p.path("chunkId").asLong();
                long start = p.path("start").asLong();
                long end = p.path("end").asLong();
                long generation = p.path("generation").asLong();
                long expiresAt = p.path("expiresAt").asLong();

                System.out.printf("Assigned -> chunkId=%d, start=%d, end=%d, generation=%d, expiresAt=%d%n",
                        chunkId, start, end, generation, expiresAt);

                Chunk chunk = new Chunk(chunkId, start, end);
                String foundPassword = null; // استبدلها بـ: worker.processChunk(chunk, targetHash);
//                String foundPassword =  worker.processChunk(chunk, targetHash);

                var resultPayload = factory.objectNode()
                        .put("workerId", workerId)
                        .put("chunkId", chunkId)
                        .put("generation", generation)
                        .put("found", foundPassword != null);
                if (foundPassword != null) {
                    resultPayload.put("password", foundPassword);
                }

                String resultReqId = UUID.randomUUID().toString();
                client.send(new Message(MessageType.CHUNK_RESULT, resultReqId, resultPayload));
                Message resultAck = client.receive();

                if (resultAck == null) {
                    System.out.println("Server closed connection before RESULT_ACK");
                    return;
                }
                System.out.println("Received: " + resultAck.getType() + " | payload: " + resultAck.getPayload());
                if (resultAck.getType() == MessageType.RESULT_ACK) {
                    System.out.println("Chunk result accepted by Coordinator.");
                } else if (resultAck.getType() == MessageType.ERROR) {
                    System.out.println("Chunk result rejected: " + resultAck.getPayload());
                }
                System.out.println("Sent CHUNK_RESULT for chunkId=" + chunkId + " | found=" + (foundPassword != null));
            }
        }
    }
}