package coordinator;

public class WorkerInfo {
    String workerId;
    String hostname;
    String deviceType;
    int threadCount;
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