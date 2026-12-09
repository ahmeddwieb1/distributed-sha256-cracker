package worker;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import common.Chunk;
import common.Message;
import common.MessageType;
import hashing.HashingService;
import hashing.PasswordGenerator;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Thin TCP/JSON-line transport used by the worker to talk to the
 * coordinator. One message per line, serialized with
 * {@link Message#toJson()}.
 *
 * send()/receive() are synchronized: the worker speaks strictly
 * request-then-response, so both directions share the one socket and
 * must never interleave.
 */
public class WorkerClient implements AutoCloseable {

    /** Give up on the initial TCP connection after 5 s. */
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    /** Max time to wait for a single coordinator reply before giving up. */
    private static final int READ_TIMEOUT_MS = 120_000;

    private final Socket socket;
    /** Line reader over the socket; null on EOF (connection closed). */
    private final BufferedReader reader;
    /** Line writer over the socket. */
    private final BufferedWriter writer;

    /**
     * Connects to the coordinator and prepares the buffered I/O pair.
     * Closes the socket on failure so no resource leaks.
     *
     * @throws IOException if the host is unreachable or the port refuses
     */
    public WorkerClient(String host, int port) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
        } catch (IOException e) {
            try {
                socket.close();
            } catch (IOException closeError) {
                e.addSuppressed(closeError);
            }
            throw e;
        }
        socket.setSoTimeout(READ_TIMEOUT_MS);
        this.socket = socket;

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

    /** Writes one protocol message as a JSON line and flushes. */
    public synchronized void send(Message message) throws IOException {
        String json = message.toJson();

        writer.write(json);
        writer.newLine();
        writer.flush();
    }

    /**
     * Blocks until the next protocol message arrives.
     *
     * @return the message, or null when the coordinator closed the connection
     */
    public synchronized Message receive() throws IOException {
        String line = reader.readLine();

        if (line == null) {
            return null;
        }
        return Message.fromJson(line);
    }

    /** Closes the socket; any blocked reader then sees EOF/exception. */
    @Override
    public void close() throws IOException {
        socket.close();
        System.out.println("Disconnected from Coordinator.");
    }

    /** Best-effort hostname reported in REGISTER (device identification). */
    private static String localHostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "worker";
        }
    }

    /**
     * Worker entry point.
     *
     * Usage: {@code java worker.WorkerClient <host> [port] [threads] [device-label]}
     *
     * The worker carries NO per-run data: the target hash, charset, and
     * password length L arrive from the coordinator inside the
     * REGISTER_ACK (single source of truth), and the device label
     * (4th argument, e.g. LAPTOP / DESKTOP / PHONE) is only a tag the
     * coordinator displays in logs and the run summary.
     *
     * Protocol flow: REGISTER -> { REQUEST_CHUNK ->
     * CHUNK_ASSIGNMENT|WAIT|ABORT|DONE }* -> exit when the coordinator
     * says DONE/ABORT, the connection closes, or the password is found.
     */
    public static void main(String[] args) throws Exception {
        long startNs = System.nanoTime();
        // ---- CLI arguments (all optional) ----
        String host = args.length > 0 ? args[0] : "127.0.0.1";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 5000;
        // Hashing threads: default to the machine's logical core count.
        int threadCount = args.length > 2
                ? Integer.parseInt(args[2])
                : Runtime.getRuntime().availableProcessors();
        if (threadCount <= 0) {
            throw new IllegalArgumentException("Thread count must be positive");
        }
        // Device label reported to the coordinator in REGISTER (gap 8):
        // used for identification in logs and in the run summary.
        String deviceType = args.length > 3 ? args[3] : "LAPTOP";
        System.out.printf("Using %d hashing thread(s)%n", threadCount);

        var factory = JsonNodeFactory.instance;

        try (WorkerClient client = new WorkerClient(host, port)) {
            // ---------------- REGISTER ----------------

            String regReqId = UUID.randomUUID().toString();
            var regPayload = factory.objectNode()
                    .put("hostname", localHostname())
                    .put("threadCount", threadCount)
                    .put("deviceType", deviceType);

            client.send(new Message(MessageType.REGISTER, regReqId, regPayload));
            // Registration is either acknowledged (with our workerId) or the
            // run cannot proceed at all.
            Message ack = client.receive();
            if (ack == null || ack.getType() != MessageType.REGISTER_ACK) {
                throw new IllegalStateException("Worker registration failed: " + (ack == null ? "Connection closed" : ack.getPayload()));
            }

            String workerId = ack.getPayload().path("workerId").asText();

            if (workerId.isBlank()) {
                throw new IllegalStateException("Invalid workerId");
            }

            // ---- Run parameters from the coordinator (single source of truth) ----
            // The REGISTER_ACK carries targetHashHex, charset and
            // passwordLength; the worker therefore works on whatever
            // keyspace the coordinator configured, without its own copy.
            var ackPayload = ack.getPayload();
            String targetHex = ackPayload.path("targetHashHex").asText();
            String charset = ackPayload.path("charset").asText();
            int passwordLength = ackPayload.path("passwordLength").asInt();
            if (targetHex.isEmpty() || charset.isEmpty() || passwordLength <= 0) {
                throw new IllegalStateException(
                        "REGISTER_ACK missing run parameters (targetHashHex/charset/passwordLength): " + ackPayload);
            }

            byte[] targetHash = HashingService.targetToBytes(targetHex);
            PasswordGenerator generator = new PasswordGenerator(charset, passwordLength);

            System.out.println("Registered worker: " + workerId);
            System.out.printf("Run: target=%s charset=%s length=%d keyspace=%d%n", targetHex, charset, passwordLength, generator.getTotalCombinations());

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
                            // No work right now (all chunks leased); poll again
                            // shortly instead of holding a connection slot.
                            System.out.println("No chunks available. Waiting...");
                            Thread.sleep(500);
                            continue;
                        case DONE:
                            System.out.println("All chunks completed.");
                            System.out.println("Run finished: NOT FOUND");
                            break;
                        case ABORT:
                            System.out.println("Received ABORT: " + response.getPayload());
                            System.out.println("Run finished: target found on another device");
                            break;
                        case ERROR:
                            throw new IllegalStateException("Coordinator error: " + response.getPayload());

                        case CHUNK_ASSIGNMENT:

                            // ---- Decode the assignment payload ----
                            var p = response.getPayload();

                            long chunkId = p.path("chunkId").asLong();
                            long start = p.path("start").asLong();
                            long end = p.path("end").asLong();
                            long generation = p.path("generation").asLong();

                            System.out.printf("Assigned chunk %d | range [%d, %d) | generation=%d%n", chunkId, start, end, generation);

                            Chunk chunk = new Chunk(chunkId, start, end);

                            long chunkStartNs = System.nanoTime();

                            // Fan the range out over the local thread pool;
                            // returns the password if this chunk contains it.
                            String foundPassword = worker.processChunk(chunk, generator, targetHash);

                            long elapsedMs = (System.nanoTime() - chunkStartNs) / 1_000_000;

                            System.out.printf("Chunk %d processed in %d ms | found=%b%n", chunkId, elapsedMs, foundPassword != null);

                            // ---- Report the result back to the coordinator ----
                            // workerId + chunkId + generation tie the result
                            // to the lease; found=true must carry the password
                            // so the coordinator can verify it itself.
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

                            // Wait for the coordinator's verdict before doing
                            // more work (it may reject stale results).
                            Message resultAck = client.receive();

                            if (resultAck == null) {
                                throw new IllegalStateException("Connection closed before RESULT_ACK");
                            }
                            if (resultAck.getType() != MessageType.RESULT_ACK) {
                                throw new IllegalStateException("Chunk result rejected: " + resultAck.getPayload());
                            }
                            totalChunksProcessed++;
                            System.out.printf("Chunk %d accepted. Total processed: %d%n", chunkId, totalChunksProcessed);
                            // Local early exit when the password came from US.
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
                // Always hand the local thread pool back, even on errors.
                worker.close();
            }

            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;

            // Per-worker end-of-run summary (feeds the report's benchmarks).
            System.out.println("--------------------------------");
            System.out.println("Worker finished.");
            System.out.println("Chunks processed: " + totalChunksProcessed);
            System.out.println("Total execution time: " + elapsedMs + " ms");
        }
    }

}