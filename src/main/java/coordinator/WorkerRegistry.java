package coordinator;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Directory of workers currently connected to the coordinator.
 * Backed by a concurrent map; add/remove happens from the client-handler
 * threads (on REGISTER and on connection close).
 */
public class WorkerRegistry {

    /** workerId -> metadata for the connected worker. */
    private final ConcurrentMap<String, WorkerInfo> workers = new ConcurrentHashMap<>();

    /**
     * Adds a new worker and returns its record (assigns a fresh workerId).
     * Throws IllegalArgumentException for invalid input so the handler can
     * answer with an ERROR message.
     */
    public WorkerInfo register(String hostname, String deviceType, int threadCount, String remoteAddress) {
        if (hostname == null || hostname.isBlank()) {
            throw new IllegalArgumentException("Hostname is required");
        }
        if (threadCount <= 0 || threadCount > 256) {
            throw new IllegalArgumentException("Invalid thread count");
        }
        String workerId = UUID.randomUUID().toString();
        WorkerInfo worker = new WorkerInfo(workerId, hostname, deviceType, threadCount, remoteAddress);
        workers.put(workerId, worker);
        return worker;
    }

    public WorkerInfo getWorker(String workerId) {
        return workers.get(workerId);
    }

    public boolean remove(String workerId) {
        return workers.remove(workerId) != null;
    }

    public int getWorkerCount() {
        return workers.size();
    }

    /** Snapshot of all currently registered workers (for scheduler sweeps). */
    public java.util.List<WorkerInfo> snapshot() {
        return new java.util.ArrayList<>(workers.values());
    }
}