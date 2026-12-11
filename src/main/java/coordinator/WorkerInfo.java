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
    /** Wall clock (ms) at which this worker registered; the base of the
     *  per-device throughput (candidates / time-since-join) on the
     *  monitoring dashboard. */
    final long registeredAtMs;
    /** Wall clock (ms) of the last HEARTBEAT received; 0 until the first one. */
    volatile long lastHeartbeatMs;
    /** Chunk the worker is hashing right now, per its latest HEARTBEAT (-1 = idle). */
    volatile long activeChunkId;
    /** Lease generation of the worker's current chunk (per its HEARTBEAT). */
    volatile long activeGeneration;

    /** The scheduler already reported this worker as dead; cleared again
     *  by {@link #touch} if heartbeats resume. */
    volatile boolean deadFlagged;

    /** Liveness mark from a received HEARTBEAT. */
    public void touch(long nowMs, long activeChunkId, long activeGeneration) {
        this.lastHeartbeatMs = nowMs;
        this.activeChunkId = activeChunkId;
        this.activeGeneration = activeGeneration;
        this.deadFlagged = false;
    }

    /** Marks the worker dead (heartbeat silence exceeded); returns true
     *  only on the transition, so the log line prints once. */
    public boolean flagDead() {
        if (deadFlagged) {
            return false;
        }
        deadFlagged = true;
        return true;
    }

    public WorkerInfo(String workerId, String hostname, String deviceType, int threadCount, String remoteAddress) {
        this.workerId = workerId;
        this.hostname = hostname;
        this.deviceType = deviceType;
        this.threadCount = threadCount;
        this.remoteAddress = remoteAddress;
        // The worker counts as "last heard" at registration, so the
        // dead check has a full dead-after window before the first
        // expected HEARTBEAT (which arrives ~2 s in) can be missed.
        this.registeredAtMs = System.currentTimeMillis();
        this.lastHeartbeatMs = System.currentTimeMillis();
        this.activeChunkId = -1;
        this.activeGeneration = 0;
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

    public long getRegisteredAtMs() {
        return registeredAtMs;
    }

    public long getLastHeartbeatMs() {
        return lastHeartbeatMs;
    }

    public long getActiveChunkId() {
        return activeChunkId;
    }

    public long getActiveGeneration() {
        return activeGeneration;
    }

}