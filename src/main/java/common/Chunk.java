package common;
public class Chunk {

    private final long chunkId;
    private final long start;
    private final long end;

    private ChunkStatus status;
    private long generation;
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

    public long getGeneration() {
        return generation;
    }

    public ChunkLease getLease() {
        return lease;
    }
    //    assign chunk to main.java.worker
    public ChunkLease assign(String workerId, long leaseDuration) {
        if (status != ChunkStatus.PENDING) {
            throw new IllegalStateException("Chunk is not available");
        }
        generation++;
        long expiresAt = System.currentTimeMillis() + leaseDuration;
        lease = new ChunkLease(chunkId, workerId, generation, expiresAt );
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