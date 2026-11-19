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
    public ChunkLease assign(String workerId, long leaseDuration) {
        if (status != ChunkStatus.PENDING) {
            throw new IllegalStateException("Chunk is not available");
        }
        generation++;
        long expiresAt = System.currentTimeMillis() + leaseDuration;
        lease = new ChunkLease(chunkId, workerId, generation, expiresAt );
        status = ChunkStatus.LEASED;
        return lease;
    }

    public void complete(String workerId, long generation) {
        validateLease(workerId, generation);
        if (lease.isExpired(System.currentTimeMillis())) {
            throw new IllegalStateException("Lease expired");
        }
        status = ChunkStatus.COMPLETED;
        lease = null;
    }
    public boolean requeueIfExpired() {
        if (status != ChunkStatus.LEASED) {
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
        if (status != ChunkStatus.LEASED
                || lease == null
                || !lease.getWorkerId().equals(workerId)
                || lease.getGeneration() != generation) {

            throw new IllegalStateException("Invalid chunk lease");
        }
    }
}