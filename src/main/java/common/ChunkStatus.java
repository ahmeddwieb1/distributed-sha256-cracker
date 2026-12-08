package common;

/**
 * Lifecycle state of a chunk in the coordinator's queue.
 *
 * <pre>PENDING -> ASSIGNED -> COMPLETED
 *            \-> (lease expiry) -> PENDING   (fault tolerance)
 *            /-> CANCELLED (run finished, work no longer needed)</pre>
 */
public enum ChunkStatus {
    /** Not yet assigned to any worker. */
    PENDING,
    /** Leased to a worker; may be requeued if the lease expires. */
    ASSIGNED,
    /** Fully searched and accepted by the coordinator. */
    COMPLETED,
    /** Frozen after the run reached a terminal outcome. */
    CANCELLED
}