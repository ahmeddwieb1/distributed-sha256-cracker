package common;

/**
 * A work unit handed to a worker: the candidate index range
 * {@code [start, end)} plus its lease. Serialized into the
 * CHUNK_ASSIGNMENT protocol message.
 */
public class ChunkAssignment {

    private final long chunkId;
    /** First candidate index (inclusive). */
    private final long start;
    /** Last candidate index (exclusive). */
    private final long end;
    /** Lease carrying the fencing generation and expiry. */
    private final ChunkLease lease;

    public ChunkAssignment(
            long chunkId,
            long start,
            long end,
            ChunkLease lease
    ) {
        this.chunkId = chunkId;
        this.start = start;
        this.end = end;
        this.lease = lease;
    }

    public long getChunkId() {
        return chunkId;
    }

    public long getStart() {
        return start;
    }

    public long getEnd() {
        return end;
    }

    public ChunkLease getLease() {
        return lease;
    }
}
