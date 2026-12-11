package coordinator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import common.ChunkAssignment;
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
import java.util.Set;

/**
 * Handles one TCP connection / one worker.
 *
 * Runs on a thread from the client pool of {@link CoordinatorServer}.
 * The handler owns the full worker lifecycle: registration, chunk
 * requests, result validation, and finally de-registration when the
 * connection closes.
 *
 * Terminal-state logic (gap 5): when the run ends (password found or
 * keyspace exhausted), the first handler to notice completes it via
 * {@link #finishRun}, guarded by a one-shot outcome flag so the
 * completion runs exactly once even if several workers notice at the
 * same time.
 */
public class ClientHandler implements Runnable {

    /** Shared Jackson mapper, used to serialize/deserialize protocol messages. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The worker connection this handler serves. */
    private final Socket socket;
    /** All live worker sockets; used by the server to close them on shutdown. */
    private final Set<Socket> activeConnections;
    /** Owns the chunk queue (assignment, completion, requeue, cancel). */
    private final ChunkManager chunkManager;
    /** Registry of connected workers (hostname, device type, thread count). */
    private final WorkerRegistry workerRegistry;
    /** Global run state: found password and the one-shot terminal outcome. */
    private final CoordinatorState coordinatorState;
    /** Lease given to each chunk; expired leases make the chunk requeueable. */
    private final long leaseDuration;
    /** Back-reference used to shut the whole server down when the run ends. */
    private final CoordinatorServer server;
    /** Per-run, per-worker statistics, reported in the final summary. */
    private final RunStats runStats;
    /** Wall-clock nanosecond time when the coordinator started (set in the
     *  server constructor) - the reference point for the run's wall-time
     *  and throughput numbers. */
    private final long startWallTimeNs;
    /** Total candidates in the keyspace (N^L), used for the summary's
     *  "searched vs. total" line. */
    private final long totalCandidates;

    /** Line reader on the worker connection; created in {@link #run()}. */
    private BufferedReader reader;
    /** Line writer on the worker connection; created in {@link #run()}.
     *  Also used by the terminal ABORT broadcast (see {@link #pushAbort}). */
    private BufferedWriter writer;

    /** Set once the worker registers on this connection; null until then. */
    private String workerId;
    /** Bonus B: true when this worker declared itself low-capability
     *  (mobile: true in REGISTER, or a PHONE/TABLET device label), so the
     *  ChunkManager hands it smaller chunks and it does not become a
     *  straggler. */
    private boolean mobileWorker;
    /** Raw target SHA-256 bytes; used to verify a reported password. */
    private final byte[] targetHash;
    /** Run charset; sent to each worker in REGISTER_ACK so the worker
     *  never has its own per-run key data (single source of truth). */
    private final String charset;
    /** Run password length L; sent with the charset as above. */
    private final int passwordLength;

    /**
     * @param socket         the worker connection to serve
     * @param activeConnections shared set of live worker sockets (cleanup on close)
     * @param chunkManager   queue of chunks to assign/complete/cancel
     * @param workerRegistry where this worker's metadata lives
     * @param coordinatorState global found/outcome state (also the lock target)
     * @param leaseDuration  chunk lease in ms
     * @param targetHash     SHA-256 bytes the search is looking for
     * @param server         back-reference for the terminal auto-shutdown
     * @param runStats       per-run, per-worker statistics accumulator
     * @param startWallTimeNs run start (ns), for the summary timing
     * @param totalCandidates total candidates in the keyspace
     * @param charset        run charset (sent to workers on registration)
     * @param passwordLength run password length L (sent to workers)
     */
    public ClientHandler(
            Socket socket,
            Set<Socket> activeConnections,
            ChunkManager chunkManager,
            WorkerRegistry workerRegistry,
            CoordinatorState coordinatorState,
            long leaseDuration,
            byte[] targetHash,
            CoordinatorServer server,
            RunStats runStats,
            long startWallTimeNs,
            long totalCandidates,
            String charset,
            int passwordLength
    ) {
        this.socket = socket;
        this.activeConnections = activeConnections;
        this.chunkManager = chunkManager;
        this.workerRegistry = workerRegistry;
        this.coordinatorState = coordinatorState;
        this.leaseDuration = leaseDuration;
        this.targetHash = targetHash.clone();
        this.server = server;
        this.runStats = runStats;
        this.startWallTimeNs = startWallTimeNs;
        this.totalCandidates = totalCandidates;
        this.charset = charset;
        this.passwordLength = passwordLength;
    }

    /**
     * Main read loop for this worker connection.
     *
     * Reads newline-delimited JSON messages until the peer closes the
     * connection. Every message is dispatched to the matching handler;
     * a malformed line is answered with an ERROR so the worker does not
     * hang waiting for a reply that will never come.
     *
     * In the finally block the worker is always de-registered (its
     * uncompleted chunks are recovered later via lease timeout) and the
     * socket is removed from the shared connection set.
     */
    @Override
    public void run() {
        String clientAddress = socket.getRemoteSocketAddress().toString();

        // Reader/writer are fields (not locals) so the terminal ABORT
        // broadcast can write on them while this read loop is running;
        // they are always closed by the finally below.
        try {
            this.reader = new BufferedReader(
                    new InputStreamReader(
                            socket.getInputStream(),
                            StandardCharsets.UTF_8
                    )
            );
            this.writer = new BufferedWriter(
                    new OutputStreamWriter(
                            socket.getOutputStream(),
                            StandardCharsets.UTF_8
                    )
            );
            String line;
            while ((line = reader.readLine()) != null) {
                try {
                    Message message = Message.fromJson(line);
                    System.out.printf("[%s] Received: %s | Request ID: %s%n", clientAddress, message.getType(), message.getRequestId());
                    handleMessage(message);
                } catch (IllegalArgumentException e) {
                    System.err.printf("[%s] Invalid message: %s%n", clientAddress, e.getMessage());
                    try {
                        sendError("unknown", "Invalid message: " + e.getMessage());
                    } catch (IOException sendError) {
                        // The connection is already broken; stop reading.
                        break;
                    }
                }
            }
        } catch (IOException e) {
            System.err.printf("[%s] Connection error: %s%n", clientAddress, e.getMessage());
        } finally {
            // Always release the connection's I/O, even on errors.
            try {
                if (reader != null) {
                    reader.close();
                }
            } catch (IOException ignored) {
                // closing may fail on a severed socket; nothing to do
            }
            try {
                if (writer != null) {
                    writer.close();
                }
            } catch (IOException ignored) {
                // same as above
            }
            // The socket itself is no longer auto-closed (the old
            // try-with-resources used to do it); release it explicitly.
            try {
                if (!socket.isClosed()) {
                    socket.close();
                }
            } catch (IOException ignored) {
                // best effort
            }
            if (workerId != null) {
                workerRegistry.remove(workerId);
                System.out.printf("[%s] Worker unregistered: %s%n", clientAddress, workerId);
            }
            activeConnections.remove(socket);
            server.unregisterHandler(this);
            System.out.printf("[%s] Disconnected%n", clientAddress);
        }
    }

    /**
     * Dispatches a protocol message to its specific handler.
     * Unknown types are answered with an ERROR so the worker can react
     * instead of hanging.
     */
    private void handleMessage(Message message) throws IOException {
        switch (message.getType()) {
            case REGISTER:
                handleRegister(message);
                break;
            case REQUEST_CHUNK:
                handleChunkRequest(message);
                break;
            case CHUNK_RESULT:
                handleChunkResult(message);
                break;
            case HEARTBEAT:
                handleHeartbeat(message);
                break;
            default:
                sendError(message.getRequestId(), "Unsupported message type: " + message.getType());
        }
    }

    /**
     * Handles a worker HEARTBEAT (PDF Requirement 2): a liveness ping
     * the worker sends every few seconds on its own thread. It carries
     * the chunk the worker is hashing right now, so the coordinator can
     * requeue exactly that range the moment heartbeats stop.
     *
     * One-way by design: nothing is answered, so a slow/dead worker
     * never has to wait for a response, and this stays O(1) per tick
     * even on a big cluster.
     */
    private void handleHeartbeat(Message message) {
        if (workerId == null) {
            return; // heartbeat on an unregistered connection: ignore
        }
        JsonNode payload = message.getPayload();

        long chunkId = payload != null ? payload.path("chunkId").asLong(-1) : -1;

        WorkerInfo info = workerRegistry.getWorker(workerId);
        if (info != null) {
            info.touch(System.currentTimeMillis(), chunkId);
        }
    }

    /**
     * Handles REGISTER: adds the worker to the registry and replies with
     * REGISTER_ACK carrying the new workerId plus the run's keyspace
     * parameters (charset, passwordLength) - the worker needs no local
     * per-run configuration from then on.
     *
     * One connection = one worker: a second REGISTER on the same
     * connection is rejected.
     */
    private void handleRegister(Message message) throws IOException {
        // A connection may only register a single worker.
        if (workerId != null) {
            sendError(message.getRequestId(), "Worker is already registered");
            return;
        }

        JsonNode payload = message.getPayload();

        if (payload == null
                || !payload.hasNonNull("hostname")
                || !payload.hasNonNull("threadCount")) {
            sendError(message.getRequestId(), "REGISTER requires hostname and threadCount");
            return;
        }

        JsonNode threadCountNode = payload.get("threadCount");

        if (!threadCountNode.isIntegralNumber()
                || !threadCountNode.canConvertToInt()) {
            sendError(message.getRequestId(), "threadCount must be an integer");
            return;
        }

        String hostname = payload.get("hostname").asText();
        int threadCount = threadCountNode.asInt();

        String deviceType = payload.hasNonNull("deviceType")
                ? payload.get("deviceType").asText()
                : "UNKNOWN";

        // Bonus B: a worker marks itself mobile (low-capability) either with an
        // explicit "mobile": true flag or with a PHONE/TABLET device label.
        String label = deviceType.toUpperCase();
        mobileWorker = payload.path("mobile").asBoolean(false)
                || label.equals("PHONE") || label.equals("TABLET") || label.equals("MOBILE");

        try {
            WorkerInfo worker = workerRegistry.register(hostname, deviceType, threadCount, socket.getRemoteSocketAddress().toString());

            workerId = worker.getWorkerId();

            ObjectNode responsePayload = MAPPER.createObjectNode();
            responsePayload.put("workerId", workerId);
            // Push the full run definition to the worker (single source of truth: the worker needs no local per-run configuration).
            responsePayload.put("targetHashHex", HashingService.toHex(targetHash));
            responsePayload.put("charset", charset);
            responsePayload.put("passwordLength", passwordLength);

            sendMessage(MessageType.REGISTER_ACK, message.getRequestId(), responsePayload);

            System.out.printf("[Coordinator] Registered worker: %s (%s), threads: %d%s%n", workerId, hostname, threadCount, mobileWorker ? " [mobile - small chunks]" : "");

        } catch (IllegalArgumentException e) {
            sendError(message.getRequestId(), e.getMessage());
        }
    }

    /**
     * Handles REQUEST_CHUNK and decides this worker's next step.
     *
     * Decision order:
     * 1. password already found           -> ABORT
     * 2. a PENDING chunk is available     -> CHUNK_ASSIGNMENT (with a lease)
     * 3. all chunks are in a terminal state-> DONE (and the run ends NOT_FOUND)
     * 4. no chunk available, run in flight-> WAIT (worker retries later)
     *
     * The state lookup and the decision are made under the coordinator
     * lock; the actual socket write happens after the lock is released
     * so a slow consumer can never block every other worker.
     */
    private void handleChunkRequest(Message message) throws IOException {
        if (workerId == null) {
            sendError(message.getRequestId(), "Worker must register before requesting chunks");
            return;
        }

        MessageType responseType;
        ObjectNode responsePayload;
        String assignmentLog = null;
        // Deferred to after the lock: the run just exhausted its keyspace,
        // so the terminal NOT_FOUND cleanup must run (exactly once).
        boolean runDone = false;

        // Build the response while holding the coordinator lock, but do not
        // perform blocking socket I/O while holding it.
        synchronized (coordinatorState) {
            // 1. Stop workers if the target password has been found.
            if (coordinatorState.isPasswordFound()) {
                responseType = MessageType.ABORT;
                responsePayload = MAPPER.createObjectNode();
                responsePayload.put("message", "Target password has been found");
            } else {
                // 2. Try to assign the next available chunk (mobile workers get smaller slices, bonus B).
                ChunkAssignment assignment = chunkManager.assignNextAssignment(workerId, leaseDuration, mobileWorker);

                if (assignment == null) {
                    long completedChunks = chunkManager.getCompletedChunks();
                    long finishedChunks = chunkManager.getFinishedChunks();
                    int totalChunks = chunkManager.getTotalChunks();

                    responsePayload = MAPPER.createObjectNode();
                    responsePayload.put("completedChunks", completedChunks);
                    responsePayload.put("totalChunks", totalChunks);

                    // 3. All chunks have reached a terminal state.
                    if (finishedChunks == totalChunks) {
                        responseType = MessageType.DONE;
                        responsePayload.put("message", "All chunks completed");
                        // The keyspace is exhausted; finish the run NOT_FOUND
                        // exactly once (after the lock, below).
                        runDone = true;
                    } else {
                        // 4. No available chunks, but work is still in progress.
                        responseType = MessageType.WAIT;
                        responsePayload.put("message", "No chunks currently available");
                    }
                } else {
                    // 5. Send chunk assignment.
                    responseType = MessageType.CHUNK_ASSIGNMENT;
                    responsePayload = MAPPER.createObjectNode();
                    responsePayload.put("workerId", workerId);
                    responsePayload.put("chunkId", assignment.getChunkId());
                    responsePayload.put("start", assignment.getStart());
                    responsePayload.put("end", assignment.getEnd());
                    responsePayload.put("generation", assignment.getLease().getGeneration());
                    responsePayload.put("expiresAt", assignment.getLease().getExpiresAt());

                    assignmentLog = String.format(
                            "[Coordinator] Assigned chunk %d to worker %s | generation=%d",
                            assignment.getChunkId(),
                            workerId,
                            assignment.getLease().getGeneration()
                    );
                }
            }
        }

        if (runDone) {
            // Outside the lock: cancel remaining chunks, print the final
            // summary, and shut the coordinator down asynchronously.
            finishRunIfFirst(RunOutcome.NOT_FOUND);
        }

        sendMessage(responseType, message.getRequestId(), responsePayload);

        if (assignmentLog != null) {
            System.out.println(assignmentLog);
        }
    }

    /**
     * Validates and accepts a CHUNK_RESULT from the registered worker.
     *
     * Checks, in order:
     * 1. run already finished        -> RESULT_ACK{accepted=false}, ignored
     * 2. payload fields present/typed -> ERROR otherwise
     * 3. workerId matches this connection
     * 4. if found=true, the reported password must actually hash to the
     *    target (a lying/broken worker can never "win" the run)
     * 5. state update (chunk completion + optional password) under the
     *    coordinator lock, atomic with the rest of the run state
     * 6. RESULT_ACK sent <b>after</b> the state update
     *
     * A result is additionally rejected by {@code completeChunk} itself
     * when the chunk has already been requeued/reassigned (stale worker):
     * status, worker and generation must all match.
     */
    private void handleChunkResult(Message message) throws IOException {
        if (workerId == null) {
            sendError(message.getRequestId(), "Worker must register before submitting results");
            return;
        }

        // After the run has ended (FOUND or NOT_FOUND), a worker may still
        // deliver the result it finished computing before the ABORT/DONE.
        // Accept it as a polite no-op: acknowledge with accepted=false so
        // the worker can shut down cleanly, and do not touch the state.
        if (coordinatorState.getOutcome() != null) {
            ObjectNode responsePayload = MAPPER.createObjectNode();
            responsePayload.put("accepted", false);
            responsePayload.put("workerId", workerId);
            responsePayload.put("found", false);
            responsePayload.put("passwordRecorded", false);
            responsePayload.put("message", "Run already finished; result ignored");
            sendMessage(MessageType.RESULT_ACK, message.getRequestId(), responsePayload);
            return;
        }

        JsonNode payload = message.getPayload();

        // All four fields are mandatory; reject early to keep the state
        // update below simple.
        if (payload == null
                || !payload.hasNonNull("workerId")
                || !payload.hasNonNull("chunkId")
                || !payload.hasNonNull("generation")
                || !payload.hasNonNull("found")) {

            sendError(message.getRequestId(), "CHUNK_RESULT requires workerId, chunkId, generation and found");
            return;
        }

        // A connection may only report results for its own worker.
        if (!workerId.equals(payload.get("workerId").asText())) {
            sendError(message.getRequestId(), "Worker ID does not match this connection");
            return;
        }

        JsonNode chunkIdNode = payload.get("chunkId");
        JsonNode generationNode = payload.get("generation");
        JsonNode foundNode = payload.get("found");

        // Explicit type checks: JSON numbers that overflow long or booleans
        // encoded as strings would otherwise be silently misread.
        if (!chunkIdNode.isIntegralNumber()
                || !chunkIdNode.canConvertToLong()
                || !generationNode.isIntegralNumber()
                || !generationNode.canConvertToLong()
                || !foundNode.isBoolean()) {

            sendError(message.getRequestId(), "Invalid CHUNK_RESULT field types");
            return;
        }

        long chunkId = chunkIdNode.asLong();
        long generation = generationNode.asLong();
        boolean found = foundNode.asBoolean();

        String password = null;

        if (found) {
            // A result claiming a find must carry the actual candidate.
            if (!payload.hasNonNull("password")
                    || !payload.get("password").isTextual()
                    || payload.get("password").asText().isBlank()) {

                sendError(message.getRequestId(), "Password is required when found is true");
                return;
            }

            password = payload.get("password").asText();
        }

        // Server-side re-hash: a reported "found" is only trusted after we
        // independently hash the candidate. This protects against a buggy
        // or malicious worker claiming a win.
        if (found && !HashingService.matches(password, targetHash)) {
            sendError(message.getRequestId(), "Reported password does not match target SHA-256 hash");
            return;
        }

        // True only if THIS handler is the one that records the password
        // (compareAndSet inside state). At most one worker in the cluster
        // can ever be granted the FOUND outcome.
        boolean passwordRecorded = false;

        try {
            // Chunk completion, optional password recording, and any
            // concurrent assignment/lease check must happen atomically.
            synchronized (coordinatorState) {
                chunkManager.completeChunk(chunkId, workerId, generation);

                if (found) {
                    passwordRecorded = coordinatorState.reportPassword(password);
                }
            }

            // Count the (unique) candidates of an accepted chunk once.
            // Only accepted results count, so redone/duplicate work
            // (a requeued chunk) is not double-counted.
            long candidates = chunkManager.getChunkCandidates(chunkId);
            if (candidates > 0) {
                runStats.recordResult(workerId, candidates);
            }

            // Send RESULT_ACK after the atomic state update so the worker
            // never proceeds on an assumption the state does not support.
            ObjectNode responsePayload = MAPPER.createObjectNode();

            responsePayload.put("accepted", true);
            responsePayload.put("workerId", workerId);
            responsePayload.put("chunkId", chunkId);
            responsePayload.put("found", found);
            responsePayload.put("passwordRecorded", passwordRecorded);

            sendMessage(
                    MessageType.RESULT_ACK,
                    message.getRequestId(),
                    responsePayload
            );

        } catch (IllegalArgumentException | IllegalStateException e) {
            // The chunk was already requeued/reassigned (stale worker), or
            // the parameters were inconsistent. Report the reason so the
            // worker can stop and not spin on retries.
            sendError(
                    message.getRequestId(),
                    "Chunk result rejected: " + e.getMessage()
            );
            return;
        }

        System.out.printf("[Coordinator] Completed chunk %d from worker %s | found=%s%n", chunkId, workerId, found);

        if (passwordRecorded) {
            System.out.println("[Coordinator] Target password found: " + password);
            // The target was found. End the run exactly once, after the
            // lock and the ack have both been handled.
            finishRunIfFirst(RunOutcome.found(password));
        }
    }

    /**
     * Completes the run exactly once. The outcome flag in
     * {@link CoordinatorState} makes concurrent triggers collide safely:
     * several workers may detect "run is over" in the same instant
     * (e.g. one reports the password while another already sees the done
     * count), and only the thread that wins the transition performs the
     * cleanup.
     */
    private void finishRunIfFirst(RunOutcome outcome) {
        if (!coordinatorState.setOutcome(outcome)) {
            return; // somebody else already completed the run
        }
        finishRun(outcome);
    }

    /**
     * Terminal cleanup for the run. Runs exactly once, outside the
     * coordinator lock.
     *
     * Steps (order matters):
     * 1. Freeze the chunk queue: every PENDING/ASSIGNED chunk becomes
     *    CANCELLED, so no further assignments or lease requeues can
     *    change the bookkeeping while the summary is being printed.
     * 2. Print the run summary: outcome, candidates searched, chunk
     *    counts, wall time, and aggregate + per-worker throughput
     *    (basic cluster stats for the project report).
     * 3. Shut the server down on a separate one-shot thread. Important:
     *    this method runs on a client-pool handler thread, and
     *    {@link CoordinatorServer#close()} awaits that very pool's
     *    termination - calling it here would deadlock. From a foreign
     *    thread the await is safe.
     */
    private void finishRun(RunOutcome outcome) {
        // Freeze the chunk queue so nothing new is assigned or requeued.
        int cancelled = chunkManager.cancelAll();

        // Global cancellation with the target found,
        // push an explicit ABORT to every live worker NOW, so any worker
        // blocked mid-chunk wakes up and stops within one hash iteration
        // instead of finishing its current chunk. The pushes are tiny
        // non-blocking writes, so this is safe to do from a client-pool
        // thread (they synchronize on their own writers). The socket
        // severing below is the safety net for a push that races.
        if (outcome.found()) {
            server.broadcastAbort("Target password has been found");
        }

        // ---- Run summary (the "terminal state" of the run) ----
        System.out.println();
        System.out.println("=========================================");
        if (outcome.found()) {
            System.out.printf("[Coordinator] RUN SUMMARY: FOUND %s%n", outcome.password());
        } else {
            System.out.println("[Coordinator] RUN SUMMARY: NOT FOUND");
        }
        // Only accepted, non-duplicated work (unique chunk ranges).
        long searched = chunkManager.getCompletedCandidates();
        System.out.printf("[Coordinator] Candidates searched: %d / %d%n", searched, totalCandidates);
        System.out.printf("[Coordinator] Chunks: %d/%d completed, %d cancelled%n",
                chunkManager.getCompletedChunks(), chunkManager.getTotalChunks(), cancelled);

        // Wall time since coordinator start; guarded against dividing by
        // zero for runs that finish almost instantly.
        double seconds = Math.max(0.001, (System.nanoTime() - startWallTimeNs) / 1_000_000_000.0);
        System.out.printf("[Coordinator] Wall time: %.1f s%n", seconds);
        System.out.printf("[Coordinator] Aggregate throughput: %.0f hashes/s%n", searched / seconds);
        // Per-worker detail: hostname (when still registered, i.e. the
        // worker is still connected) + unique candidates + chunks done.
        for (var entry : runStats.snapshot().entrySet()) {
            String name = workerRegistry.getWorker(entry.getKey()) != null
                    ? workerRegistry.getWorker(entry.getKey()).getHostname()
                    : entry.getKey();
            System.out.printf("[Coordinator]   %s: %d candidates | %d chunk(s)%n",
                    name, entry.getValue().candidates(), entry.getValue().chunks());
        }
        System.out.println("=========================================");

        // Shut down the coordinator on a separate one-shot thread so this
        // thread (a client-pool handler) never blocks awaiting client-pool
        // termination itself (see the javadoc). Closing the server also
        // closes the worker sockets, so every waiting worker breaks out
        // of its receive() and exits.
        new Thread(() -> {
            try {
                server.close();
            } catch (Exception e) {
                System.err.println("[Coordinator] Error closing server: " + e.getMessage());
            }
        }, "coordinator-shutdown").start();
    }

    /**
     * Pushes a coordinator-issued ABORT to this worker without waiting
     * for the worker to ask for work first (PDF Requirement 3).
     *
     * Called from {@link CoordinatorServer#broadcastAbort}, which runs on
     * another handler thread (the one that finished the run); this
     * handler's read loop keeps running in parallel. The write is
     * synchronized on the handler, so pushes and this handler's normal
     * replies never interleave mid-line. Failures are harmless: the
     * server's {@code close()} severs the socket right after, and the
     * worker's reader treats an EOF as a cancellation signal as well.
     */
    public void pushAbort(Message abort) {
        // writer is null if this handler never started (or already
        // finished): the worker is not actually connected either way,
        // so there is nothing to push.
        if (writer == null) {
            return;
        }
        try {
            sendMessage(
                    abort.getType(),
                    abort.getRequestId(),
                    (ObjectNode) abort.getPayload()
            );
        } catch (IOException e) {
            // Connection already gone; close() is the worker's escape hatch.
        }
    }

    /** Sends an ERROR response with the given message, echoing the request id. */
    private void sendError(String requestId, String errorMessage) throws IOException {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("message", errorMessage);

        sendMessage(MessageType.ERROR, requestId, payload);
    }

    /**
     * Writes one newline-delimited JSON protocol message to the worker.
     *
     * Synchronized on the handler itself: the normal response path runs
     * on this handler's thread, while the terminal ABORT broadcast
     * ({@link #pushAbort}) writes on the same writer from another
     * thread - they must not interleave mid-line.
     */
    private synchronized void sendMessage(MessageType type, String requestId, ObjectNode payload) throws IOException {
        Message response = new Message(type, requestId, payload);
        writer.write(response.toJson());
        writer.newLine();
        writer.flush();
    }
}
