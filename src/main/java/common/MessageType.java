package common;

public enum MessageType {
    REGISTER,
    REGISTER_ACK,
    REQUEST_CHUNK,
    CHUNK_ASSIGNMENT,
    CHUNK_RESULT,
    RESULT_ACK,
    HEARTBEAT,
    ABORT,
    WAIT,
    DONE,
    ERROR
}