package coordinator;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public class WorkerRegistry {

    private final ConcurrentMap<String, WorkerInfo> workers = new ConcurrentHashMap<>();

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
}