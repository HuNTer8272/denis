package denis.server;

/** Counters reported by INFO stats. */
public final class Stats {
    public long totalConnections;
    public long rejectedConnections;
    public long totalCommands;
    public long expiredKeys;
    public long evictedKeys;
    public long keyspaceHits;
    public long keyspaceMisses;
    public long netInputBytes;
    public long netOutputBytes;
    public long pubsubMessages;
    public long syncFull;
    public long syncPartialOk;
    public long syncPartialErr;

    // instantaneous ops/sec, sampled by the cron
    private final long[] opsSamples = new long[16];
    private int sampleIndex;
    private long lastSampleTime;
    private long lastSampleCommands;

    void sample(long nowMs) {
        if (lastSampleTime == 0) {
            lastSampleTime = nowMs;
            lastSampleCommands = totalCommands;
            return;
        }
        long dt = nowMs - lastSampleTime;
        if (dt < 100) {
            return;
        }
        opsSamples[sampleIndex++ % opsSamples.length] = (totalCommands - lastSampleCommands) * 1000 / dt;
        lastSampleTime = nowMs;
        lastSampleCommands = totalCommands;
    }

    public long instantaneousOps() {
        long sum = 0;
        int n = Math.min(sampleIndex, opsSamples.length);
        for (int i = 0; i < n; i++) {
            sum += opsSamples[i];
        }
        return n == 0 ? 0 : sum / n;
    }

    public void reset() {
        totalConnections = 0;
        rejectedConnections = 0;
        totalCommands = 0;
        expiredKeys = 0;
        evictedKeys = 0;
        keyspaceHits = 0;
        keyspaceMisses = 0;
        netInputBytes = 0;
        netOutputBytes = 0;
        pubsubMessages = 0;
        syncFull = 0;
        syncPartialOk = 0;
        syncPartialErr = 0;
    }
}
