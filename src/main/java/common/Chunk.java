package common;

/**
 * A slice of the keyspace: candidate index range {@code [start, end)}.
 *
 * A chunk moves through {@link ChunkStatus} values as it is assigned,
 * searched, requeued on faults, or cancelled at run completion. All
 * state changes are made under the {@code ChunkManager} lock.
 */
public class Chunk {

    private final long chunkId;
    /** First candidate index (inclusive). Non-final only so an unassigned
     *  (PENDING) chunk can be resliced for dynamic chunk sizing - see
     *  {@link #reslice}; it is never touched once a chunk is leased. */
    private long start;
    /** Last candidate index (exclusive); see {@link #start}. */
    private long end;

    /** Current lifecycle state (see {@link ChunkStatus}). */
    private ChunkStatus status;
    /** Assignment counter; bumped on every assign() to fence stale results. */
    private long generation;
    /** Active lease, or null when not ASSIGNED. */
    private ChunkLease lease;

    public Chunk(long chunkId, long start, long end) {
        if (chunkId < 0 || start < 0 || end <= start) {
            throw new IllegalArgumentException("Invalid chunk parameters");
        }

        this.chunkId = chunkId;
        this.start = start;
        this.end = end;

        this.status = ChunkStatus.PENDING;
        this.generation = 0;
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

    public ChunkStatus getStatus() {
        return status;
    }

    /**
     * Assigns this chunk to a worker (PENDING -> ASSIGNED) and creates its
     * lease. Bumps the generation fence.
     */
    public ChunkLease assign(String workerId, long leaseDuration) {
        if (status != ChunkStatus.PENDING) {
            throw new IllegalStateException("Chunk is not available");
        }
        generation++;
        long expiresAt = System.currentTimeMillis() + leaseDuration;
        lease = new ChunkLease(workerId, generation, expiresAt);
        status = ChunkStatus.ASSIGNED;
        return lease;
    }

    public void complete(String workerId, long generation) {
        validateLease(workerId, generation);
        // Expiry is handled by requeueIfExpired(). If the chunk is still
        // assigned to this worker and generation, the result is valid even if
        // the deadline has just passed. Once requeued or reassigned, the
        // status/worker/generation checks above reject stale results.
        status = ChunkStatus.COMPLETED;
        lease = null;
    }
    // work when main.java.worker down or timeout change state form Leased
    public boolean requeueIfExpired() {
        if (status != ChunkStatus.ASSIGNED) {
            return false;
        }
        if (!lease.isExpired(System.currentTimeMillis())) {
            return false;
        }
        status = ChunkStatus.PENDING;
        lease = null;
        return true;
    }

    /**
     * Requeues this chunk if the given worker still holds it, regardless
     * of the lease deadline - used when its heartbeats stopped (dead
     * worker detected). A PENDING chunk whose last assignee is the same
     * worker is left alone: the generic lease sweep already covers it.
     */
    public boolean requeueIfHeldBy(String workerId) {
        if (status == ChunkStatus.ASSIGNED
                && lease != null
                && workerId.equals(lease.getWorkerId())) {
            status = ChunkStatus.PENDING;
            lease = null;
            return true;
        }
        return false;
    }
    /**
     * Redefines the range of a NOT YET ASSIGNED chunk to a subrange of its
     * current range (dynamic chunk sizing, bonus B): the coordinator carves
     * a smaller slice off a PENDING chunk for a low-capability (mobile)
     * worker. Only legal on PENDING chunks, so no live lease, generation,
     * or stats can ever observe the resliced range.
     */
    public void reslice(long newStart, long newEnd) {
        if (status != ChunkStatus.PENDING) {
            throw new IllegalStateException("Only a PENDING chunk can be resliced");
        }
        if (newStart < start || newEnd > end || newEnd <= newStart) {
            throw new IllegalArgumentException("Resliced range must be inside the current range");
        }
        this.start = newStart;
        this.end = newEnd;
    }

    public void cancel() {
        if (status == ChunkStatus.COMPLETED) {
            throw new IllegalStateException("Chunk already completed");
        }
        status = ChunkStatus.CANCELLED;
        lease = null;
    }

    private void validateLease(String workerId, long generation) {
        if (status != ChunkStatus.ASSIGNED
                || lease == null
                || !lease.getWorkerId().equals(workerId)
                || lease.getGeneration() != generation) {

            throw new IllegalStateException("Invalid chunk lease");
        }
    }
}