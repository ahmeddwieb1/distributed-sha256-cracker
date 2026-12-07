package coordinator;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-run cluster statistics tracked by the coordinator.
 * Only accepted chunk results are counted, so requeued/duplicated work is
 * not double-counted.
 */
public class RunStats {

    private final ConcurrentMap<String, WorkerStats> perWorker = new ConcurrentHashMap<>();

    public void recordResult(String workerId, long candidates) {
        if (candidates > 0) {
            perWorker.computeIfAbsent(workerId, k -> new WorkerStats()).add(candidates);
        }
    }

    public long totalCandidates() {
        return perWorker.values().stream()
                .mapToLong(WorkerStats::candidates)
                .sum();
    }

    public int workerCount() {
        return perWorker.size();
    }

    public ConcurrentMap<String, WorkerStats> snapshot() {
        return new ConcurrentHashMap<>(perWorker);
    }

    public static final class WorkerStats {

        private final AtomicLong candidates = new AtomicLong();
        private final AtomicInteger chunks = new AtomicInteger();

        void add(long n) {
            candidates.addAndGet(n);
            chunks.incrementAndGet();
        }

        public long candidates() {
            return candidates.get();
        }

        public int chunks() {
            return chunks.get();
        }
    }
}
