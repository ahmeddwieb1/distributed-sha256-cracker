package common;

public enum MessageType {
    REGISTER,
    REGISTER_ACK,
    REQUEST_CHUNK,
    CHUNK_ASSIGNMENT,
    CHUNK_RESULT,
    HEARTBEAT,
    ABORT,
    WAIT,
    ERROR
}
