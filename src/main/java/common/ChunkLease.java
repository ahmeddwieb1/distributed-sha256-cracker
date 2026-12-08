package common;

/**
 * Immutable lease binding a chunk to a worker for one assignment round.
 *
 * The (workerId, generation) pair is the fencing token: a result is only
 * valid while it still matches the current lease, so a slow worker's
 * stale result can never overwrite a newer assignment after a requeue.
 */
public class ChunkLease {

    private final long chunkId;
    /** Worker that holds this lease. */
    private final String workerId;
    /** Bumped on every (re)assignment; guards against stale results. */
    private final long generation;
    /** Wall-clock ms after which the lease is considered expired. */
    private final long expiresAt;

    public ChunkLease(long chunkId, String workerId, long generation, long expiresAt ) {
        this.chunkId = chunkId;
        this.workerId = workerId;
        this.generation = generation;
        this.expiresAt = expiresAt;
    }
    public long getChunkId() {
        return chunkId;
    }

    public String getWorkerId() {
        return workerId;
    }

    public long getGeneration() {
        return generation;
    }

    public long getExpiresAt() {
        return expiresAt;
    }
    /** True once the lease deadline has passed (chunk may be requeued). */
    public boolean isExpired(long currentTime) {
        return currentTime >= expiresAt;
    }
}