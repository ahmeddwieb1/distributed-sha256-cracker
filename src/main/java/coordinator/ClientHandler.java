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

public class ClientHandler implements Runnable {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Socket socket;
    private final Set<Socket> activeConnections;
    private final ChunkManager chunkManager;
    private final WorkerRegistry workerRegistry;
    private final CoordinatorState coordinatorState;
    private final long leaseDuration;

    private String workerId;
    private final byte[] targetHash;

    public ClientHandler(
            Socket socket,
            Set<Socket> activeConnections,
            ChunkManager chunkManager,
            WorkerRegistry workerRegistry,
            CoordinatorState coordinatorState,
            long leaseDuration,
            byte[] targetHash
    ) {
        this.socket = socket;
        this.activeConnections = activeConnections;
        this.chunkManager = chunkManager;
        this.workerRegistry = workerRegistry;
        this.coordinatorState = coordinatorState;
        this.leaseDuration = leaseDuration;
        this.targetHash = targetHash.clone();
    }

    @Override
    public void run() {
        String clientAddress = socket.getRemoteSocketAddress().toString();

        try (
                socket;
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(
                                socket.getInputStream(),
                                StandardCharsets.UTF_8
                        )
                );
                BufferedWriter writer = new BufferedWriter(
                        new OutputStreamWriter(
                                socket.getOutputStream(),
                                StandardCharsets.UTF_8
                        )
                )
        ) {
            String line;
            while ((line = reader.readLine()) != null) {
                try {
                    Message message = Message.fromJson(line);
                    System.out.printf("[%s] Received: %s | Request ID: %s%n", clientAddress, message.getType(), message.getRequestId());
                    handleMessage(message, writer);
                } catch (IllegalArgumentException e) {
                    System.err.printf("[%s] Invalid message: %s%n", clientAddress, e.getMessage());
                    try {
                        sendError(writer, "unknown", "Invalid message: " + e.getMessage());
                    } catch (IOException sendError) {
                        // The connection is already broken; stop reading.
                        break;
                    }
                }
            }
        } catch (IOException e) {
            System.err.printf("[%s] Connection error: %s%n", clientAddress, e.getMessage());
        } finally {
            if (workerId != null) {
                workerRegistry.remove(workerId);
                System.out.printf("[%s] Worker unregistered: %s%n", clientAddress, workerId);
            }
            activeConnections.remove(socket);
            System.out.printf("[%s] Disconnected%n", clientAddress);
        }
    }

    private void handleMessage(Message message, BufferedWriter writer) throws IOException {
        switch (message.getType()) {
            case REGISTER:
                handleRegister(message, writer);
                break;
            case REQUEST_CHUNK:
                handleChunkRequest(message, writer);
                break;
            case CHUNK_RESULT:
                handleChunkResult(message, writer);
                break;
            default:
                sendError(writer, message.getRequestId(), "Unsupported message type: " + message.getType());
        }
    }

    private void handleRegister(Message message, BufferedWriter writer) throws IOException {
        if (workerId != null) {
            sendError(writer, message.getRequestId(), "Worker is already registered");
            return;
        }

        JsonNode payload = message.getPayload();

        if (payload == null
                || !payload.hasNonNull("hostname")
                || !payload.hasNonNull("threadCount")) {
            sendError(writer, message.getRequestId(), "REGISTER requires hostname and threadCount");
            return;
        }

        JsonNode threadCountNode = payload.get("threadCount");

        if (!threadCountNode.isIntegralNumber()
                || !threadCountNode.canConvertToInt()) {
            sendError(writer, message.getRequestId(), "threadCount must be an integer");
            return;
        }

        String hostname = payload.get("hostname").asText();
        int threadCount = threadCountNode.asInt();

        String deviceType = payload.hasNonNull("deviceType")
                ? payload.get("deviceType").asText()
                : "UNKNOWN";

        try {
            WorkerInfo worker = workerRegistry.register(hostname, deviceType, threadCount, socket.getRemoteSocketAddress().toString());

            workerId = worker.getWorkerId();

            ObjectNode responsePayload = MAPPER.createObjectNode();
            responsePayload.put("workerId", workerId);

            sendMessage(writer, MessageType.REGISTER_ACK, message.getRequestId(), responsePayload);

            System.out.printf("[Coordinator] Registered worker: %s (%s), threads: %d%n", workerId, hostname, threadCount);

        } catch (IllegalArgumentException e) {
            sendError(writer, message.getRequestId(), e.getMessage());
        }
    }

    private void handleChunkRequest(Message message, BufferedWriter writer) throws IOException {
        if (workerId == null) {
            sendError(writer, message.getRequestId(), "Worker must register before requesting chunks");
            return;
        }

        MessageType responseType;
        ObjectNode responsePayload;
        String assignmentLog = null;

        // Build the response while holding the coordinator lock, but do not
        // perform blocking socket I/O while holding it.
        synchronized (coordinatorState) {
            // 1. Stop workers if the target password has been found.
            if (coordinatorState.isPasswordFound()) {
                responseType = MessageType.ABORT;
                responsePayload = MAPPER.createObjectNode();
                responsePayload.put("message", "Target password has been found");
            } else {
                // 2. Try to assign the next available chunk.
                ChunkAssignment assignment = chunkManager.assignNextAssignment(workerId, leaseDuration);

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

        sendMessage(writer, responseType, message.getRequestId(), responsePayload);

        if (assignmentLog != null) {
            System.out.println(assignmentLog);
        }
    }

    private void handleChunkResult(
            Message message,
            BufferedWriter writer
    ) throws IOException {
        if (workerId == null) {
            sendError(writer, message.getRequestId(), "Worker must register before submitting results");
            return;
        }

        JsonNode payload = message.getPayload();

        if (payload == null
                || !payload.hasNonNull("workerId")
                || !payload.hasNonNull("chunkId")
                || !payload.hasNonNull("generation")
                || !payload.hasNonNull("found")) {

            sendError(writer, message.getRequestId(), "CHUNK_RESULT requires workerId, chunkId, generation and found");
            return;
        }

        if (!workerId.equals(payload.get("workerId").asText())) {
            sendError(writer, message.getRequestId(), "Worker ID does not match this connection");
            return;
        }

        JsonNode chunkIdNode = payload.get("chunkId");
        JsonNode generationNode = payload.get("generation");
        JsonNode foundNode = payload.get("found");

        if (!chunkIdNode.isIntegralNumber()
                || !chunkIdNode.canConvertToLong()
                || !generationNode.isIntegralNumber()
                || !generationNode.canConvertToLong()
                || !foundNode.isBoolean()) {

            sendError(writer, message.getRequestId(), "Invalid CHUNK_RESULT field types");
            return;
        }

        long chunkId = chunkIdNode.asLong();
        long generation = generationNode.asLong();
        boolean found = foundNode.asBoolean();

        String password = null;

        if (found) {
            if (!payload.hasNonNull("password")
                    || !payload.get("password").isTextual()
                    || payload.get("password").asText().isBlank()) {

                sendError(writer, message.getRequestId(), "Password is required when found is true");
                return;
            }

            password = payload.get("password").asText();
        }

        if (found && !HashingService.matches(password, targetHash)) {
            sendError(writer, message.getRequestId(), "Reported password does not match target SHA-256 hash");
            return;
        }

        boolean passwordRecorded = false;

        try {
            synchronized (coordinatorState) {
                chunkManager.completeChunk(chunkId, workerId, generation);

                if (found) {
                    passwordRecorded = coordinatorState.reportPassword(password);
                }
            }

            // Send RESULT_ACK after the atomic state update.
            ObjectNode responsePayload = MAPPER.createObjectNode();

            responsePayload.put("accepted", true);
            responsePayload.put("workerId", workerId);
            responsePayload.put("chunkId", chunkId);
            responsePayload.put("found", found);
            responsePayload.put("passwordRecorded", passwordRecorded);

            sendMessage(
                    writer,
                    MessageType.RESULT_ACK,
                    message.getRequestId(),
                    responsePayload
            );

        } catch (IllegalArgumentException | IllegalStateException e) {
            sendError(
                    writer,
                    message.getRequestId(),
                    "Chunk result rejected: " + e.getMessage()
            );
            return;
        }

        System.out.printf("[Coordinator] Completed chunk %d from worker %s | found=%s%n", chunkId, workerId, found);

        if (passwordRecorded) {
            System.out.println("[Coordinator] Target password found: " + password);
        }
    }

    private void sendError(BufferedWriter writer, String requestId, String errorMessage) throws IOException {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("message", errorMessage);

        sendMessage(writer, MessageType.ERROR, requestId, payload);
    }

    private void sendMessage(BufferedWriter writer, MessageType type, String requestId, ObjectNode payload) throws IOException {
        Message response = new Message(type, requestId, payload);
        writer.write(response.toJson());
        writer.newLine();
        writer.flush();
    }
}
