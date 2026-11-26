package worker;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import common.Chunk;
import common.Message;
import common.MessageType;
import hashing.HashingService;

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
        long startNs = System.nanoTime();
        String host = args.length > 0 ? args[0] : "127.0.0.1";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 5000;
        int threadCount = Runtime.getRuntime().availableProcessors();
//         "ed968e840d10d2d313a870bc131a4e2c311d7ad09bdf32b3418147221f51a6e2";  // -----> aaaaa
//         "4bb69746315810346f5e4262a0c4e3bc5ee6e609625c9afee2b32b9e06fbd75f";   // >>>> z9x2a
//         "ae3c6b853e2ceac1b0a05b70a394d5076cc0045afe455a6c0b11a8e619d60d96";// ------> imcq6
        String TARGET_HEX = "fd5f56b40a79a385708428e7b32ab996a681080a166a2206e750eb4819186145"; // >>>> 99999

        byte[] targetHash = HashingService.targetToBytes(TARGET_HEX);

        var factory = JsonNodeFactory.instance;

        try (WorkerClient client = new WorkerClient(host, port)) {
            // ---------------- REGISTER ----------------

            String regReqId = UUID.randomUUID().toString();
            var regPayload = factory.objectNode()
                    .put("hostname", "worker-01")
                    .put("threadCount", threadCount)
                    .put("deviceType", "LAPTOP");

            client.send(new Message(MessageType.REGISTER, regReqId, regPayload));
            Message ack = client.receive();
            if (ack == null || ack.getType() != MessageType.REGISTER_ACK) {
                throw new IllegalStateException("Worker registration failed: " + (ack == null ? "Connection closed" : ack.getPayload()));
            }

            String workerId = ack.getPayload().path("workerId").asText();

            if (workerId.isBlank()) {
                throw new IllegalStateException("Invalid workerId");
            }

            System.out.println("Registered worker: " + workerId);

            // One Worker instance reuses its thread pool across chunks.
            Worker worker = new Worker(workerId, threadCount);

            long totalChunksProcessed = 0;

            try {

                // ---------------- WORK LOOP ----------------

                while (true) {
                    String requestId = UUID.randomUUID().toString();

                    var requestPayload = factory.objectNode().put("workerId", workerId);

                    client.send(new Message(MessageType.REQUEST_CHUNK, requestId, requestPayload));

                    Message response = client.receive();

                    if (response == null) {
                        System.out.println("Coordinator disconnected.");
                        break;
                    }

                    switch (response.getType()) {
                        case WAIT:
                            System.out.println("No chunks available. Waiting...");
                            Thread.sleep(500);
                            continue;
                        case DONE:
                            System.out.println("All chunks completed.");
                            break;
                        case ABORT:
                            System.out.println("Received ABORT: " + response.getPayload());
                            break;
                        case ERROR:
                            throw new IllegalStateException("Coordinator error: " + response.getPayload());

                        case CHUNK_ASSIGNMENT:

                            var p = response.getPayload();

                            long chunkId = p.path("chunkId").asLong();
                            long start = p.path("start").asLong();
                            long end = p.path("end").asLong();
                            long generation = p.path("generation").asLong();

                            System.out.printf("Assigned chunk %d | range [%d, %d)%n", chunkId, start, end);

                            Chunk chunk = new Chunk(chunkId, start, end);

                            long chunkStartNs = System.nanoTime();

                            String foundPassword = worker.processChunk(chunk, targetHash);

                            long elapsedMs = (System.nanoTime() - chunkStartNs) / 1_000_000;

                            System.out.printf("Chunk %d processed in %d ms | found=%b%n", chunkId, elapsedMs, foundPassword != null);

                            var resultPayload = factory.objectNode()
                                    .put("workerId", workerId)
                                    .put("chunkId", chunkId)
                                    .put("generation", generation)
                                    .put("found", foundPassword != null);
                            if (foundPassword != null) {
                                resultPayload.put("password", foundPassword);
                            }

                            String resultRequestId = UUID.randomUUID().toString();
                            client.send(new Message(MessageType.CHUNK_RESULT, resultRequestId, resultPayload));

                            Message resultAck = client.receive();

                            if (resultAck == null) {
                                throw new IllegalStateException("Connection closed before RESULT_ACK");
                            }
                            if (resultAck.getType() != MessageType.RESULT_ACK) {
                                throw new IllegalStateException("Chunk result rejected: " + resultAck.getPayload());
                            }
                            totalChunksProcessed++;
                            System.out.printf("Chunk %d accepted. Total processed: %d%n", chunkId, totalChunksProcessed);
                            if (foundPassword != null) {
                                System.out.println("Password found: " + foundPassword);
                                break;
                            }
                            continue;
                        default:
                            throw new IllegalStateException("Unexpected response: " + response.getType());
                    }
                    // DONE or ABORT
                    break;
                }
            } finally {
                worker.close();
            }

            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;

            System.out.println("--------------------------------");
            System.out.println("Worker finished.");
            System.out.println("Chunks processed: " + totalChunksProcessed);
            System.out.println("Total execution time: " + elapsedMs + " ms");
        }
    }

}