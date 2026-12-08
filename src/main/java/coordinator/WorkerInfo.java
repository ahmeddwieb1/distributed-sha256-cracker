package coordinator;

/**
 * Metadata for one connected worker, as reported during REGISTER.
 * Used in logs and in the final run summary (device identification).
 */
public class WorkerInfo {
    /** Unique id assigned by the coordinator. */
    String workerId;
    /** Hostname reported by the worker (identifies the physical device). */
    String hostname;
    /** Optional device label, e.g. LAPTOP / DESKTOP / PHONE. */
    String deviceType;
    /** Number of hashing threads this worker uses locally. */
    int threadCount;
    /** Peer address of the worker's TCP connection. */
    String remoteAddress;

    public WorkerInfo(String workerId, String hostname, String deviceType, int threadCount, String remoteAddress) {
        this.workerId = workerId;
        this.hostname = hostname;
        this.deviceType = deviceType;
        this.threadCount = threadCount;
        this.remoteAddress = remoteAddress;
    }

    public String getWorkerId() {
        return workerId;
    }

    public void setWorkerId(String workerId) {
        this.workerId = workerId;
    }

    public String getHostname() {
        return hostname;
    }

    public void setHostname(String hostname) {
        this.hostname = hostname;
    }

    public String getDeviceType() {
        return deviceType;
    }

    public void setDeviceType(String deviceType) {
        this.deviceType = deviceType;
    }

    public int getThreadCount() {
        return threadCount;
    }

    public void setThreadCount(int threadCount) {
        this.threadCount = threadCount;
    }

    public String getRemoteAddress() {
        return remoteAddress;
    }

    public void setRemoteAddress(String remoteAddress) {
        this.remoteAddress = remoteAddress;
    }


}