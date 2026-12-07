package coordinator;

import common.Chunk;
import common.ChunkAssignment;
import common.ChunkLease;
import common.ChunkStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

public class ChunkManager {

    private final List<Chunk> chunks = new ArrayList<>();

    private final AtomicLong completedCandidates = new AtomicLong();
    private long nextChunkId = 0;
    // determine the end by cal start + chunksize and create chunks and put in arraylist
    public ChunkManager(long totalCombinations, long chunkSize) {
        if (totalCombinations <= 0 || chunkSize <= 0) {
            throw new IllegalArgumentException("Invalid keyspace");
        }
        for (long start = 0; start < totalCombinations;) {
            long end = start + Math.min(chunkSize, totalCombinations - start);
            chunks.add(new Chunk(nextChunkId++, start, end));
            start = end;
        }
    }

    public synchronized ChunkAssignment assignNextAssignment(String workerId, long leaseDuration) {
        for (Chunk chunk : chunks) {
            if (chunk.getStatus() == ChunkStatus.PENDING) {
                ChunkLease lease = chunk.assign(workerId, leaseDuration);
                System.out.printf("[Coordinator] Chunk %d assigned to worker %s | generation=%d%n", chunk.getChunkId(), workerId, lease.getGeneration());
                return new ChunkAssignment(
                        chunk.getChunkId(),
                        chunk.getStart(),
                        chunk.getEnd(),
                        lease
                );
            }
        }
        return null;
    }

    public synchronized void completeChunk(long chunkId, String workerId, long generation) {
        Chunk chunk = findChunkByChunkId(chunkId);
        if (chunk == null) {
            throw new IllegalArgumentException("Chunk not found");
        }
        chunk.complete(workerId, generation);
        completedCandidates.addAndGet(chunk.getEnd() - chunk.getStart());
    }

    /** Freezes the queue: every chunk that is not yet COMPLETED becomes CANCELLED. */
    public synchronized int cancelAll() {
        int cancelled = 0;
        for (Chunk chunk : chunks) {
            if (chunk.getStatus() != ChunkStatus.COMPLETED) {
                chunk.cancel();
                cancelled++;
            }
        }
        return cancelled;
    }

    /** Sum of the index ranges of all COMPLETED chunks (unique work searched). */
    public synchronized long getCompletedCandidates() {
        return completedCandidates.get();
    }

    /** Number of candidates covered by a chunk, or -1 if it does not exist. */
    public synchronized long getChunkCandidates(long chunkId) {
        Chunk chunk = findChunkByChunkId(chunkId);
        return chunk == null ? -1 : chunk.getEnd() - chunk.getStart();
    }

    public synchronized int requeueExpiredChunks() {
        int requeued = 0;
        for (Chunk chunk : chunks) {
            if (chunk.requeueIfExpired()) {
                requeued++;
            }
        }
        return requeued;
    }

    private Chunk findChunkByChunkId(long chunkId) {
        for (Chunk chunk : chunks) {
            if (chunk.getChunkId() == chunkId) {
                return chunk;
            }
        }
        return null;
    }

    public synchronized int getTotalChunks() {
        return chunks.size();
    }

    public synchronized long getCompletedChunks() {

        return chunks.stream()
                .filter(c -> c.getStatus() == ChunkStatus.COMPLETED)
                .count();
    }

    public synchronized long getFinishedChunks() {

        return chunks.stream()
                .filter(c -> c.getStatus() == ChunkStatus.COMPLETED
                        || c.getStatus() == ChunkStatus.CANCELLED)
                .count();
    }

    public synchronized long getPendingChunks() {

        return chunks.stream()
                .filter(c -> c.getStatus() == ChunkStatus.PENDING)
                .count();
    }

    public synchronized long getLeasedChunks() {

        return chunks.stream()
                .filter(c -> c.getStatus() == ChunkStatus.ASSIGNED)
                .count();
    }
}