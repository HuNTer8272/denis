package denis.db;

import denis.util.ByteString;

/** One key in a database, with its value and the bookkeeping that expiry and eviction need. */
public final class Entry {
    public final ByteString key;
    /** byte[] for strings, or ListValue / HashValue / SetValue / ZSet. */
    public Object value;
    /** Absolute expiry time in unix milliseconds, or -1 when the key never expires. */
    public long expireAt = -1;

    /** Last access time in milliseconds, for LRU eviction and OBJECT IDLETIME. */
    long lastAccess;
    /** Logarithmic access counter for LFU eviction (Morris counter, 0..255). */
    int lfuCounter;
    /** Minute of the last LFU counter decay. */
    long lfuDecayMinute;

    /** Position in the database's dense key array (for O(1) random keys and SCAN). */
    int slot = -1;
    /** Position in the dense array of keys with a TTL, or -1. */
    int volatileSlot = -1;
    /** Estimated memory footprint in bytes. */
    long memory;

    Entry(ByteString key, Object value) {
        this.key = key;
        this.value = value;
    }

    public long lastAccess() {
        return lastAccess;
    }

    public int lfuCounter() {
        return lfuCounter;
    }

    public long memory() {
        return memory;
    }
}
