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
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Thin TCP/JSON-line transport used by the worker to talk to the
 * coordinator. One message per line, serialized with
 * {@link Message#toJson()}.
 *
 * Receiving is handled by a <b>dedicated reader thread</b> that blocks
 * on the socket and feeds an inbox queue; {@link #receive()} (called
 * from the main working thread) just drains the inbox. That design is
 * what makes global cancellation cheap (PDF Requirement 3): the moment
 * the reader sees an ABORT or the coordinator closing the connection,
 * it can invoke the cancellation hook and unblock the main thread even
 * while a chunk is still being hashed.
 *
 * send() is synchronized: the worker speaks strictly request-then-
 * response, so outgoing lines never interleave with each other.
 */
public class WorkerClient implements AutoCloseable {

    /** Give up on the initial TCP connection after 5 s. */
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    /** Max time the main thread waits for the next coordinator reply. */
    private static final int READ_TIMEOUT_MS = 15_000;
    /** Liveness ping interval (PDF Requirement 2). The coordinator declares
     *  a worker dead after ~3 missed pings, so keep this well below that
     *  window; see HEARTBEAT_DEAD_AFTER_MS in CoordinatorServer. */
    private static final long HEARTBEAT_INTERVAL_MS = 2_000;

    /** Sentinel placed in the inbox when the coordinator closed the
     *  connection (as opposed to an explicit ABORT message). */
    private static final Message POISON = new Message(
            MessageType.ABORT,
            "run-ended",
            JsonNodeFactory.instance.objectNode());

    private final Socket socket;
    /** Line reader over the socket; null on EOF (connection closed). */
    private final BufferedReader reader;
    /** Line writer over the socket. */
    private final BufferedWriter writer;

    /** Coordinator replies, delivered by the reader thread. */
    private final BlockingQueue<Message> inbox = new LinkedBlockingQueue<>();

    /** Set by the reader thread as soon as the connection ends remotely
     *  (ABORT or EOF); checked by main to skip now-pointless steps
     *  (e.g. reporting the result of a cancelled chunk). */
    private volatile boolean runEnded;
    /** Invoked on ABORT/EOF so the in-flight chunk is cancelled locally. */
    private volatile Runnable cancellationHook;
    /** The socket's dedicated reader thread (daemon, ends with the JVM). */
    private Thread readerThread;
    /** Run start reference (ns at construction) for the cancellation log line. */
    private final long startNano = System.nanoTime();

    /** Chunk the main loop is hashing right now, -1 when idle. Published
     *  by the main thread, read by the heartbeat thread so every ping
     *  carries the in-flight chunk id/generation - that is what lets the
     *  coordinator requeue our exact range if we die mid-chunk. */
    private volatile long activeChunkId = -1;
    /** Generation of the in-flight chunk (meaningful only with a chunk id). */
    private volatile long activeGeneration = 0;
    /** Liveness-ping thread (daemon, ends with the JVM / connection). */
    private Thread heartbeatThread;
    /** Stops the heartbeat thread once the connection is over. */
    private volatile boolean heartbeatStopped;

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

    /**
     * Starts the dedicated socket-reader thread. Must be called before
     * the first {@code send()}; it runs until the connection ends.
     */
    public void start() {
        this.readerThread = new Thread(this::readLoop, "worker-socket-reader");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    /**
     * Installs the hook the reader thread invokes the moment the run
     * ends remotely (typically {@code worker::cancelCurrentChunk}).
     *
     * @param cancellationHook called on ABORT/EOF to stop the in-flight chunk
     */
    public void setCancellationHook(Runnable cancellationHook) {
        this.cancellationHook = cancellationHook;
    }

    /**
     * Starts the liveness-ping thread (PDF Requirement 2). Every
     * {@link #HEARTBEAT_INTERVAL_MS} the worker sends a one-way HEARTBEAT
     * carrying its workerId plus the chunk it is hashing right now
     * (published by the main loop as assignments arrive). One-way by
     * design: the coordinator answers with nothing, so a healthy worker
     * never waits on the network for liveness.
     *
     * The thread is a daemon and stops itself when the connection ends:
     * sending on a closed socket throws IOException, which is the stop
     * signal - once that happens it exits and stays out (the JVM exits
     * anyway, so no restart is attempted). Must be called after
     * REGISTER, when the workerId is known.
     */
    public void startHeartbeats(String workerId) {
        heartbeatThread = new Thread(() -> {
            while (!heartbeatStopped && !runEnded && !socket.isClosed()) {
                try {
                    var payload = JsonNodeFactory.instance.objectNode()
                            .put("workerId", workerId)
                            .put("chunkId", activeChunkId)
                            .put("generation", activeGeneration);
                    // Fire-and-forget: no response is expected.
                    send(new Message(MessageType.HEARTBEAT,
                            UUID.randomUUID().toString(), payload));
                } catch (IOException e) {
                    // Socket died. The reader thread is the authority on
                    // the run ending; just stop pinging on this socket.
                    break;
                }
                try {
                    Thread.sleep(HEARTBEAT_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "worker-heartbeat");
        heartbeatThread.setDaemon(true);
        heartbeatThread.start();
    }

    /**
     * The reader thread's loop: one line per message. Normal responses
     * go to the inbox. An explicit ABORT - or any connection end (EOF /
     * I/O error, i.e. the coordinator shutting down) - triggers the
     * cancellation hook and unblocks the main thread via the poison /
     * the ABORT message itself.
     */
    private void readLoop() {
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                Message message;
                try {
                    message = Message.fromJson(line);
                } catch (IllegalArgumentException e) {
                    System.err.println("Malformed coordinator message: " + e.getMessage());
                    continue;
                }
                if (message.getType() == MessageType.ABORT) {
                    long elapsedMs = (System.nanoTime() - startNano) / 1_000_000;
                    System.out.printf(
                            "Global cancellation signal (ABORT) at t+%d ms | %s%n",
                            elapsedMs, message.getPayload());
                    onRemoteEnd();
                    deliver(message);
                } else {
                    deliver(message);
                }
            }
            // readLine returned null: the coordinator closed the connection.
            onConnectionEnd("coordinator closed the connection");
        } catch (IOException e) {
            onConnectionEnd("coordinator closed the connection: " + e.getMessage());
        }
    }

    /** Marks the run as over and cancels the in-flight chunk (if any). */
    private void onRemoteEnd() {
        runEnded = true;
        Runnable hook = cancellationHook;
        if (hook != null) {
            hook.run();
        }
    }

    /**
     * Hands a decoded message to the inbox. Unbounded queue, so the
     * offer cannot block and the reader thread stays responsive.
     */
    private void deliver(Message message) {
        inbox.offer(message);
    }

    /** EOF / I/O error path: same as ABORT, but no message to deliver. */
    private void onConnectionEnd(String reason) {
        onRemoteEnd();
        System.out.println("Coordinator connection ended: " + reason);
        inbox.offer(POISON);
    }

    /**
     * Run-termination flag: set once the coordinator ends the run
     * (pushed ABORT or connection close) while we are working.
     */
    public boolean isRunEnded() {
        return runEnded;
    }

    /** Writes one protocol message as a JSON line and flushes. */
    public synchronized void send(Message message) throws IOException {
        String json = message.toJson();

        writer.write(json);
        writer.newLine();
        writer.flush();
    }

    /**
     * Blocks (with a timeout) for the next coordinator reply delivered
     * by the reader thread.
     *
     * @return the message, or null when the run ended on the
     *         coordinator's side (ABORT or connection closed)
     * @throws TimeoutException if no reply arrived within READ_TIMEOUT_MS
     */
    public Message receive() throws TimeoutException {
        try {
            Message message = inbox.poll(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (message == null || message == POISON) {
                return null;
            }
            return message;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Worker interrupted while waiting for coordinator", e);
        }
    }

    /**
     * Publishes the chunk the main loop is hashing right now to the
     * heartbeat thread (-1 when idle), so a dead worker's pings told the
     * coordinator exactly which range it held.
     */
    public void setActiveChunk(long chunkId, long generation) {
        this.activeChunkId = chunkId;
        this.activeGeneration = generation;
    }

    /** Closes the socket; the reader thread and the heartbeat thread
     *  then observe the dead socket and end. */
    @Override
    public void close() throws IOException {
        heartbeatStopped = true;
        socket.close();
        System.out.println("Disconnected from Coordinator.");
    }

    /** Milliseconds elapsed since {@code startNs}; used by the run logs that
     *  feed the report's cancellation-timing evidence. */
    private static long nowMs(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000;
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
     * Usage: {@code java worker.WorkerClient <host> [port] [threads] [device-label] [mobile]}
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
     *
     * Global cancellation (PDF Requirement 3): the reader thread
     * watches the connection; on ABORT/EOF it cancels the in-flight
     * chunk, and the main thread detects that on its next step, skips
     * further protocol work, and exits cleanly - well within 1 second.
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
        // Optional mobile flag (bonus B): marks this machine as low-capability so
        // the coordinator gives it smaller chunks. Also inferred from a PHONE/TABLET
        // device label on the coordinator side, so the flag is a redundant safety net.
        boolean mobile = args.length > 4 && Boolean.parseBoolean(args[4]);
        System.out.printf("Using %d hashing thread(s)%n", threadCount);

        var factory = JsonNodeFactory.instance;

        try (WorkerClient client = new WorkerClient(host, port)) {

            // Dedicated reader thread: unblocks us the instant the
            // coordinator pushes ABORT or drops the connection.
            client.start();

            // ---------------- REGISTER ----------------

            String regReqId = UUID.randomUUID().toString();
            var regPayload = factory.objectNode()
                    .put("hostname", localHostname())
                    .put("threadCount", threadCount)
                    .put("deviceType", deviceType)
                    .put("mobile", mobile);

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
            // The reader thread cancels the in-flight chunk on ABORT/EOF.
            client.setCancellationHook(worker::cancelCurrentChunk);
            // Liveness pings to the coordinator (PDF Requirement 2).
            client.startHeartbeats(workerId);

            long totalChunksProcessed = 0;

            try {

                // ---------------- WORK LOOP ----------------

                while (true) {
                    // Idle again (no chunk in flight) until a new assignment
                    // arrives; the heartbeat reports that state.
                    client.setActiveChunk(-1, 0);
                    String requestId = UUID.randomUUID().toString();

                    var requestPayload = factory.objectNode().put("workerId", workerId);

                    client.send(new Message(MessageType.REQUEST_CHUNK, requestId, requestPayload));

                    Message response;
                    try {
                        response = client.receive();
                    } catch (TimeoutException e) {
                        System.err.println("No reply from coordinator for " + READ_TIMEOUT_MS + " ms; exiting.");
                        break;
                    }

                    if (response == null) {
                        // ABORT or closed connection: the run ended remotely.
                        System.out.printf("Stopping: run ended on the coordinator side (t+%d ms)%n", nowMs(startNs));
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

                            // Tell the heartbeat thread what we are about to
                            // hash, so a ping mid-chunk reports this exact
                            // range to the coordinator.
                            client.setActiveChunk(chunkId, generation);

                            long chunkStartNs = System.nanoTime();

                            // Fan the range out over the local thread pool;
                            // returns the password if this chunk contains it.
                            // If the run got cancelled mid-chunk (ABORT/EOF),
                            // the threads stop within one hash iteration and
                            // this returns null almost immediately.
                            String foundPassword = worker.processChunk(chunk, generator, targetHash);

                            long elapsedMs = (System.nanoTime() - chunkStartNs) / 1_000_000;

                            System.out.printf("Chunk %d processed in %d ms | found=%b%n", chunkId, elapsedMs, foundPassword != null);

                            // The run ended while we were hashing: do not send
                            // the now-meaningless CHUNK_RESULT, just exit cleanly.
                            if (client.isRunEnded()) {
                                System.out.printf("Cancelled chunk %d dropped (run ended); exiting (t+%d ms)%n", chunkId, nowMs(startNs));
                                break;
                            }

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
                                System.out.println("Run ended while reporting a result; exiting.");
                                break;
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
            } catch (IOException e) {
                // Connection dropped mid-protocol (e.g. coordinator gone):
                // exit cleanly; the worker has nothing more to do.
                System.out.println("Coordinator connection lost: " + e.getMessage());
            } finally {
                // Always hand the local thread pool back, even on errors.
                worker.close();
            }

            // Per-worker end-of-run summary (feeds the report's benchmarks).
            System.out.println("--------------------------------");
            System.out.println("Worker finished.");
            System.out.println("Chunks processed: " + totalChunksProcessed);
            System.out.printf("Total execution time: %d ms%n", nowMs(startNs));
        }
    }

}
