package common;

public enum MessageType {
    REGISTER,
    REQUEST_CHUNK,
    CHUNK_ASSIGNMENT,
    CHUNK_RESULT,
    HEARTBEAT,
    ABORT,
    WAIT
}
