package common;

public class ChunkLease {

    private final long chunkId;
    private final String workerId;
    private final long generation;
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
    public boolean isExpired(long currentTime) {
        return currentTime >= expiresAt;
    }
}