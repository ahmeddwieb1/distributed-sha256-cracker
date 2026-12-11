package coordinator;

import common.Chunk;
import common.ChunkAssignment;
import common.ChunkLease;
import common.ChunkStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The coordinator's chunk queue: the whole keyspace split into ranges
 * that workers pull one at a time.
 *
 * All public methods are synchronized - they form the single entry
 * point to chunk state changes (assign / complete / requeue / cancel),
 * which keeps allocation and fencing consistent even with many worker
 * threads plus the lease-expiry scheduler running concurrently.
 */
public class ChunkManager {

    /** All chunks, in creation order. */
    private final List<Chunk> chunks = new ArrayList<>();

    /** Size (candidate count) of all accepted work so far. */
    private final AtomicLong completedCandidates = new AtomicLong();
    /** Next chunk id to hand out. */
    private long nextChunkId = 0;
    /** Normal chunk size this keyspace was split into (constructor input); the reference for the mobile tier below. */
    private final long baseChunkSize;

    /** Bonus B (dynamic chunk sizing): a mobile / low-capability worker
     *  receives slices 1/N of the normal chunk size, so a slow phone
     *  finishes its share quickly instead of holding one big range as a
     *  straggler. The remainder of a carved chunk keeps full size. */
    private static final int MOBILE_SHRINK_FACTOR = 5;

    /**
     * Splits {@code totalCombinations} into ceil(total/chunkSize)
     * consecutive chunks covering [0, totalCombinations); the last one
     * is shorter when the keyspace does not divide evenly.
     */
    public ChunkManager(long totalCombinations, long chunkSize) {
        if (totalCombinations <= 0 || chunkSize <= 0) {
            throw new IllegalArgumentException("Invalid keyspace");
        }
        this.baseChunkSize = chunkSize;
        for (long start = 0; start < totalCombinations;) {
            long end = start + Math.min(chunkSize, totalCombinations - start);
            chunks.add(new Chunk(nextChunkId++, start, end));
            start = end;
        }
    }

    /**
     * Bonus B (dynamic chunk sizing): worker-aware variant of
     * {@link #assignNextAssignment}. For a {@code mobile} (low-capability)
     * worker, the first PENDING chunk that is too big is CARVED:
     *
     * <ul>
     *   <li>a small chunk of at most {@code baseChunkSize /
     *       MOBILE_SHRINK_FACTOR} candidates is handed to the mobile worker,
     *       covering the first part of the range,</li>
     *   <li>the remainder of the original range is split into a fresh full-size
     *       sibling chunk, so no part of the keyspace is lost.</li>
     * </ul>
     *
     * Only PENDING chunks are resliced, so no live lease or generation is
     * ever disturbed. Regular workers are unaffected. A chunk that is already
     * small enough (e.g. the last, short chunk of the keyspace) is simply
     * handed over as-is.
     */
    public synchronized ChunkAssignment assignNextAssignment(String workerId, long leaseDuration, boolean mobile) {
        if (mobile) {
            return assignMobileWorker(workerId, leaseDuration);
        }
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

    /**
     * Bonus B (dynamic chunk sizing): assignment path for a
     * {@code mobile} (low-capability) worker. Scans for the first PENDING
     * chunk; if it is bigger than {@code baseChunkSize / MOBILE_SHRINK_FACTOR}
     * it is CARVED: the original chunk keeps the tail, the front becomes a
     * fresh small chunk that is immediately leased to the mobile worker, so
     * a slow device finishes its share quickly and the keyspace is still
     * fully covered. A chunk already small enough is handed over as-is.
     * If nothing is pending, falls back to normal semantics (null).
     *
     * Only PENDING chunks are resliced, so no live lease, generation fence,
     * or completion count is ever disturbed.
     */
    private ChunkAssignment assignMobileWorker(String workerId, long leaseDuration) {
        long mobileSize = Math.max(1L, baseChunkSize / MOBILE_SHRINK_FACTOR);

        for (int i = 0; i < chunks.size(); i++) {
            Chunk chunk = chunks.get(i);
            if (chunk.getStatus() != ChunkStatus.PENDING) {
                continue;
            }
            long start = chunk.getStart();
            long end = chunk.getEnd();
            long size = end - start;

            if (size <= mobileSize) {
                // Already small enough for a mobile worker: hand it over whole.
                ChunkLease lease = chunk.assign(workerId, leaseDuration);
                System.out.printf("[Coordinator] Chunk %d (size %d) fits mobile worker %s | generation=%d%n", chunk.getChunkId(), size, workerId, lease.getGeneration());
                return new ChunkAssignment(chunk.getChunkId(), chunk.getStart(), chunk.getEnd(), lease);
            }

            // Carve a mobile-sized slice off the front; the original chunk
            // keeps the (still PENDING) tail, so all candidates stay covered.
            long sliceEnd = start + mobileSize;
            chunk.reslice(sliceEnd, end);

            Chunk mobileChunk = new Chunk(nextChunkId++, start, sliceEnd);
            chunks.add(i, mobileChunk);
            System.out.printf("[Coordinator] Mobile worker %s: split chunk %d -> slice [%d, %d) for worker + tail [%d, %d) stays queued%n", workerId, chunk.getChunkId(), start, sliceEnd, sliceEnd, end);

            ChunkLease lease = mobileChunk.assign(workerId, leaseDuration);
            return new ChunkAssignment(mobileChunk.getChunkId(), mobileChunk.getStart(), mobileChunk.getEnd(), lease);
        }
        return null;
    }

    /**
     * Accepts a finished chunk. Delegates to
     * {@link Chunk#complete(String, long)}, which rejects the update
     * (IllegalStateException) if the chunk is no longer ASSIGNED to this
     * worker/generation - i.e. the result is stale after a requeue.
     */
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

    /**
     * Fault-tolerance sweep, called periodically by the lease scheduler:
     * every ASSIGNED chunk whose lease has expired goes back to PENDING
     * (next assignment will bump its generation, invalidating any late
     * result of the dead worker). Returns the number of requeued chunks.
     */
    public synchronized int requeueExpiredChunks() {
        int requeued = 0;
        for (Chunk chunk : chunks) {
            if (chunk.requeueIfExpired()) {
                requeued++;
            }
        }
        return requeued;
    }

    /**
     * Fault-tolerance sweep for one specific worker (PDF Requirement 2):
     * returns every chunk this worker still holds - ASSIGNED, or even
     * PENDING but carrying a stale lease record of its - and puts it
     * back to PENDING so a surviving worker can take the exact same
     * range. Returns the number of requeued chunks.
     */
    public synchronized int requeueWorkerChunks(String workerId) {
        int requeued = 0;
        for (Chunk chunk : chunks) {
            if (chunk.requeueIfHeldBy(workerId)) {
                requeued++;
                System.out.printf("[Coordinator] Requeued chunk %d from dead worker %s%n",
                        chunk.getChunkId(), workerId);
            }
        }
        return requeued;
    }

    /** Linear lookup by id; chunk ids are dense (0..n-1) and runs are small. */
    private Chunk findChunkByChunkId(long chunkId) {
        for (Chunk chunk : chunks) {
            if (chunk.getChunkId() == chunkId) {
                return chunk;
            }
        }
        return null;
    }

    /** Total number of chunks the keyspace was split into. */
    public synchronized int getTotalChunks() {
        return chunks.size();
    }

    /** Chunks fully searched and accepted (feeds the "done" detection). */
    public synchronized long getCompletedChunks() {
        return chunks.stream()
                .filter(c -> c.getStatus() == ChunkStatus.COMPLETED)
                .count();
    }

    /** Chunks in any terminal state (COMPLETED or CANCELLED). */
    public synchronized long getFinishedChunks() {
        return chunks.stream()
                .filter(c -> c.getStatus() == ChunkStatus.COMPLETED
                        || c.getStatus() == ChunkStatus.CANCELLED)
                .count();
    }

    /** Chunks not yet assigned to any worker. */
    public synchronized long getPendingChunks() {
        return chunks.stream()
                .filter(c -> c.getStatus() == ChunkStatus.PENDING)
                .count();
    }

    /** Chunks currently leased to a worker (may be requeued on expiry). */
    public synchronized long getLeasedChunks() {
        return chunks.stream()
                .filter(c -> c.getStatus() == ChunkStatus.ASSIGNED)
                .count();
    }
}