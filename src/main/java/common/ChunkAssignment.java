package common;

import common.ChunkLease;

public class ChunkAssignment {

    private final long chunkId;
    private final long start;
    private final long end;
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
