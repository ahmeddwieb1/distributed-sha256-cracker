package common;

/**
 * All message types of the coordinator<->worker protocol.
 */
public enum MessageType {
    /** worker -> coordinator: join the cluster. */
    REGISTER,
    /** coordinator -> worker: registration accepted; carries workerId. */
    REGISTER_ACK,
    /** worker -> coordinator: ask for the next work unit. */
    REQUEST_CHUNK,
    /** coordinator -> worker: work unit + lease. */
    CHUNK_ASSIGNMENT,
    /** worker -> coordinator: work unit done (optionally with the password). */
    CHUNK_RESULT,
    /** coordinator -> worker: result accepted (or politely rejected). */
    RESULT_ACK,
    /** worker -> coordinator: liveness ping every 2 s while a worker is
     *  connected; carries the chunk being hashed (so a dead worker's exact
     *  range can be requeued); answered with nothing. */
    HEARTBEAT,
    /** coordinator -> worker: stop all work, password already found. */
    ABORT,
    /** coordinator -> worker: no work right now, try again later. */
    WAIT,
    /** coordinator -> worker: run complete, exit. */
    DONE,
    /** coordinator -> worker: request rejected with a reason. */
    ERROR
}