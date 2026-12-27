package denis.replication;

/**
 * The replication backlog: a fixed-size ring buffer holding the most recent bytes of the replication
 * stream. A replica that briefly loses its connection reconnects with the offset it reached; if those
 * bytes are still in the ring, the master sends only the missing tail (partial resync) instead of a
 * whole new snapshot.
 */
final class Backlog {
    private final byte[] ring;
    private int writeIndex;
    private long histlen;

    Backlog(long size) {
        ring = new byte[(int) Math.min(Math.max(size, 16 * 1024), Integer.MAX_VALUE - 16)];
    }

    int capacity() {
        return ring.length;
    }

    long histlen() {
        return histlen;
    }

    void append(byte[] data, int off, int len) {
        int cap = ring.length;
        if (len >= cap) {
            // only the last `cap` bytes can be kept
            System.arraycopy(data, off + len - cap, ring, 0, cap);
            writeIndex = 0;
            histlen = cap;
            return;
        }
        int first = Math.min(len, cap - writeIndex);
        System.arraycopy(data, off, ring, writeIndex, first);
        if (first < len) {
            System.arraycopy(data, off + first, ring, 0, len - first);
        }
        writeIndex = (writeIndex + len) % cap;
        histlen = Math.min(cap, histlen + len);
    }

    /** True if the stream from {@code offset} up to {@code end} (the current offset) is still held. */
    boolean covers(long offset, long end) {
        return offset >= end - histlen && offset <= end;
    }

    /** Copies the stream bytes in [offset, end). The caller must check {@link #covers} first. */
    byte[] copy(long offset, long end) {
        int n = (int) (end - offset);
        byte[] out = new byte[n];
        int cap = ring.length;
        int start = Math.floorMod(writeIndex - n, cap);
        int first = Math.min(n, cap - start);
        System.arraycopy(ring, start, out, 0, first);
        if (first < n) {
            System.arraycopy(ring, 0, out, first, n - first);
        }
        return out;
    }
}
