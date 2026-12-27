package denis.db;

import denis.server.Client;
import denis.server.Server;
import denis.util.ByteString;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * One logical database (Redis has 16, chosen with SELECT). Keys live in a hash map for O(1) lookup and
 * also in a dense array so the server can pick a uniformly random key in O(1), which the active-expiry
 * sampler, RANDOMKEY and approximated LRU/LFU eviction all depend on. Keys with a TTL are additionally
 * kept in their own dense array, so expiry sampling only looks at keys that can expire.
 *
 * <p>Every method runs on the event-loop thread; nothing here is synchronized.
 */
public final class Database {
    private static final int LFU_INIT_VAL = 5;

    public final int id;
    private final Server server;
    private final HashMap<ByteString, Entry> map = new HashMap<>();
    private final ArrayList<Entry> all = new ArrayList<>();
    private final ArrayList<Entry> volatileKeys = new ArrayList<>();
    private long memory;

    /** Clients blocked in BLPOP/BRPOP/BLMOVE on each key, in arrival order. */
    public final HashMap<ByteString, ArrayDeque<Client>> blockingKeys = new HashMap<>();
    /** Clients that WATCH each key. */
    public final HashMap<ByteString, List<Client>> watchedKeys = new HashMap<>();

    public Database(int id, Server server) {
        this.id = id;
        this.server = server;
    }

    public int size() {
        return map.size();
    }

    public int expiresCount() {
        return volatileKeys.size();
    }

    public long memory() {
        return memory;
    }

    // ------------------------------------------------------------------ reads

    /**
     * Finds a live key, deleting it first if its TTL has passed (lazy expiry), and records the access
     * for LRU/LFU. Returns null for missing or expired keys.
     */
    public Entry lookup(ByteString key) {
        Entry e = map.get(key);
        if (e == null || expireIfNeeded(e)) {
            return null;
        }
        touch(e);
        return e;
    }

    /** Finds a key without expiring it or counting an access (persistence, OBJECT, eviction). */
    public Entry peek(ByteString key) {
        return map.get(key);
    }

    public boolean isExpired(Entry e) {
        return e.expireAt >= 0 && server.now() >= e.expireAt;
    }

    /**
     * Applies lazy expiry and reports whether the key must be treated as missing. Replicas never
     * delete on their own: they hide logically expired keys from clients but keep them until the
     * master's DEL arrives, so their dataset never diverges from the master's.
     */
    private boolean expireIfNeeded(Entry e) {
        if (!isExpired(e) || server.isLoading()) {
            return false;
        }
        if (server.isReplica()) {
            return !server.isExecutingMasterStream();
        }
        deleteExpired(e);
        return true;
    }

    private void deleteExpired(Entry e) {
        unlink(e);
        server.onKeyExpired(this, e.key);
        touchWatched(e.key);
    }

    private void touch(Entry e) {
        long now = server.now();
        e.lastAccess = now;
        if (server.usesLfu()) {
            e.lfuCounter = lfuDecayed(e, now);
            e.lfuDecayMinute = now / 60_000;
            e.lfuCounter = lfuIncrement(e.lfuCounter, server.config().lfuLogFactor);
        }
    }

    /** The LFU counter after applying the time-based decay, without changing the entry. */
    public int lfuDecayed(Entry e, long now) {
        int decayTime = server.config().lfuDecayTime;
        if (decayTime <= 0) {
            return e.lfuCounter;
        }
        long periods = (now / 60_000 - e.lfuDecayMinute) / decayTime;
        return periods >= e.lfuCounter ? 0 : (int) (e.lfuCounter - periods);
    }

    /** Morris-style logarithmic increment: the higher the counter, the less likely it grows. */
    private static int lfuIncrement(int counter, int logFactor) {
        if (counter >= 255) {
            return 255;
        }
        double r = ThreadLocalRandom.current().nextDouble();
        double base = Math.max(0, counter - LFU_INIT_VAL);
        double p = 1.0 / (base * logFactor + 1);
        return r < p ? counter + 1 : counter;
    }

    // ------------------------------------------------------------------ writes

    /** Stores a value, discarding any TTL (the semantics of a plain SET). */
    public Entry put(ByteString key, Object value) {
        Entry e = map.get(key);
        if (e == null) {
            e = add(key, value);
        } else {
            e.value = value;
            if (e.expireAt >= 0) {
                clearExpire(e);
            }
            touch(e);
        }
        modified(key);
        return e;
    }

    /** Stores a value but keeps the key's TTL if it already had one (SET ... KEEPTTL). */
    public Entry putKeepTtl(ByteString key, Object value) {
        Entry e = map.get(key);
        if (e == null || isExpired(e)) {
            return put(key, value);
        }
        e.value = value;
        touch(e);
        modified(key);
        return e;
    }

    private Entry add(ByteString key, Object value) {
        Entry e = new Entry(key, value);
        e.lastAccess = server.now();
        e.lfuCounter = LFU_INIT_VAL;
        e.lfuDecayMinute = e.lastAccess / 60_000;
        e.slot = all.size();
        all.add(e);
        map.put(key, e);
        return e;
    }

    /** Inserts a key while loading a snapshot or applying a full resync; does not count as a change. */
    public Entry load(ByteString key, Object value, long expireAt) {
        Entry e = map.get(key);
        if (e != null) {
            unlink(e);
        }
        e = add(key, value);
        if (expireAt >= 0) {
            setExpire(e, expireAt);
        }
        recomputeMemory(e);
        return e;
    }

    /** Deletes a live key; returns false if it did not exist (or had already expired). */
    public boolean delete(ByteString key) {
        Entry e = lookup(key);
        if (e == null) {
            return false;
        }
        unlink(e);
        modified(key);
        return true;
    }

    /** Deletes the key when a collection value has become empty, as Redis never stores empty collections. */
    public void deleteIfEmpty(Entry e, boolean empty) {
        if (empty && map.get(e.key) == e) {
            unlink(e);
            modified(e.key);
        }
    }

    /** Removes an entry chosen by the evictor. */
    public void evict(Entry e) {
        unlink(e);
        touchWatched(e.key);
    }

    private void unlink(Entry e) {
        map.remove(e.key);
        int i = e.slot;
        Entry last = all.remove(all.size() - 1);
        if (last != e) {
            all.set(i, last);
            last.slot = i;
        }
        e.slot = -1;
        if (e.volatileSlot >= 0) {
            removeVolatile(e);
        }
        memory -= e.memory;
        e.memory = 0;
    }

    public void setExpire(Entry e, long at) {
        e.expireAt = at;
        if (e.volatileSlot < 0) {
            e.volatileSlot = volatileKeys.size();
            volatileKeys.add(e);
        }
    }

    /** Removes a TTL; returns false if the key had none. */
    public boolean clearExpire(Entry e) {
        if (e.expireAt < 0) {
            return false;
        }
        e.expireAt = -1;
        removeVolatile(e);
        return true;
    }

    private void removeVolatile(Entry e) {
        int i = e.volatileSlot;
        Entry last = volatileKeys.remove(volatileKeys.size() - 1);
        if (last != e) {
            volatileKeys.set(i, last);
            last.volatileSlot = i;
        }
        e.volatileSlot = -1;
    }

    /**
     * Must be called after every change to a key: invalidates WATCHers, refreshes the memory estimate
     * and bumps the server's dirty counter (which drives propagation and snapshot save points).
     */
    public void modified(ByteString key) {
        Entry e = map.get(key);
        if (e != null) {
            recomputeMemory(e);
        }
        touchWatched(key);
        server.incrDirty();
    }

    private void recomputeMemory(Entry e) {
        long m = MemoryEstimator.estimate(e.key, e.value);
        memory += m - e.memory;
        e.memory = m;
    }

    private void touchWatched(ByteString key) {
        if (watchedKeys.isEmpty()) {
            return;
        }
        List<Client> watchers = watchedKeys.get(key);
        if (watchers != null) {
            for (Client c : watchers) {
                c.dirtyCas = true;
            }
        }
    }

    /** Tells the server a list key received elements, so clients blocked on it can be served. */
    public void signalReady(ByteString key) {
        if (blockingKeys.containsKey(key)) {
            server.markKeyReady(this, key);
        }
    }

    public void flush() {
        map.clear();
        all.clear();
        volatileKeys.clear();
        memory = 0;
        for (List<Client> watchers : watchedKeys.values()) {
            for (Client c : watchers) {
                c.dirtyCas = true;
            }
        }
    }

    // ------------------------------------------------------------------ sampling & iteration

    public Entry randomEntry() {
        if (all.isEmpty()) {
            return null;
        }
        return all.get(ThreadLocalRandom.current().nextInt(all.size()));
    }

    public Entry randomVolatile() {
        if (volatileKeys.isEmpty()) {
            return null;
        }
        return volatileKeys.get(ThreadLocalRandom.current().nextInt(volatileKeys.size()));
    }

    /** Number of positions in the dense key array; SCAN walks these from the top down. */
    public int slots() {
        return all.size();
    }

    public Entry at(int slot) {
        return all.get(slot);
    }

    /** A snapshot of all entries, for persistence and KEYS. */
    public List<Entry> entries() {
        return new ArrayList<>(all);
    }

    /**
     * One round of the active expiry sampler: tests up to {@code samples} random keys with a TTL and
     * deletes the expired ones. Returns how many were deleted, so the caller can repeat while
     * more than a quarter of each sample turns out to be expired.
     */
    public int activeExpireRound(int samples) {
        int expired = 0;
        int n = Math.min(samples, volatileKeys.size());
        for (int i = 0; i < n && !volatileKeys.isEmpty(); i++) {
            Entry e = randomVolatile();
            if (isExpired(e)) {
                deleteExpired(e);
                expired++;
            }
        }
        return expired;
    }

    /** Average remaining TTL of a sample of volatile keys, reported by INFO keyspace. */
    public long avgTtl() {
        int n = Math.min(64, volatileKeys.size());
        if (n == 0) {
            return 0;
        }
        long now = server.now();
        long sum = 0;
        for (int i = 0; i < n; i++) {
            sum += Math.max(0, randomVolatile().expireAt - now);
        }
        return sum / n;
    }
}
