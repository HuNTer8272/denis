package denis.db;

import denis.server.Server;
import denis.util.ByteString;

import java.util.ArrayList;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Frees memory when the dataset grows past {@code maxmemory}, using Redis's approximated algorithms:
 * rather than keeping every key in an exact LRU list (a pointer pair per key and a list update on every
 * read), it samples a few random keys, keeps the best candidates seen so far in a small pool, and evicts
 * the best one. With 5 samples this is very close to true LRU at a fraction of the cost.
 */
public final class Evictor {
    private static final int POOL_SIZE = 16;

    private record Candidate(Database db, ByteString key, long score) {
    }

    private final Server server;
    private final ArrayList<Candidate> pool = new ArrayList<>(POOL_SIZE + 1);
    private int nextDb;

    public Evictor(Server server) {
        this.server = server;
    }

    /**
     * Evicts keys until memory is under the limit. Returns false when the server is still over the
     * limit and nothing more can be evicted, in which case write commands are refused with OOM.
     */
    public boolean freeMemoryIfNeeded() {
        long max = server.config().maxmemory;
        if (max <= 0 || server.usedMemory() <= max) {
            return true;
        }
        String policy = server.config().maxmemoryPolicy;
        if (policy.equals("noeviction")) {
            return false;
        }
        boolean volatileOnly = policy.startsWith("volatile-");
        while (server.usedMemory() > max) {
            Database db;
            Entry victim;
            if (policy.endsWith("-random")) {
                db = null;
                victim = null;
                Database[] dbs = server.databases();
                for (int i = 0; i < dbs.length && victim == null; i++) {
                    db = dbs[(nextDb + i) % dbs.length];
                    victim = volatileOnly ? db.randomVolatile() : db.randomEntry();
                }
                nextDb = (nextDb + 1) % dbs.length;
            } else {
                Candidate best = bestCandidate(policy, volatileOnly);
                if (best == null) {
                    return false;
                }
                db = best.db;
                victim = db.peek(best.key);
            }
            if (victim == null) {
                return false;
            }
            db.evict(victim);
            server.onKeyEvicted(db, victim.key);
        }
        return true;
    }

    private Candidate bestCandidate(String policy, boolean volatileOnly) {
        int samples = Math.max(1, server.config().maxmemorySamples);
        long now = server.now();
        for (Database db : server.databases()) {
            int available = volatileOnly ? db.expiresCount() : db.size();
            for (int i = 0; i < Math.min(samples, available); i++) {
                Entry e = volatileOnly ? db.randomVolatile() : db.randomEntry();
                long score = switch (policy) {
                    case "allkeys-lru", "volatile-lru" -> now - e.lastAccess;
                    case "allkeys-lfu", "volatile-lfu" -> 255 - db.lfuDecayed(e, now);
                    case "volatile-ttl" -> Long.MAX_VALUE - e.expireAt;
                    default -> ThreadLocalRandom.current().nextLong();
                };
                offer(new Candidate(db, e.key, score));
            }
        }
        // take the highest-scoring candidate whose key still exists
        while (!pool.isEmpty()) {
            Candidate c = pool.remove(pool.size() - 1);
            Entry e = c.db.peek(c.key);
            if (e != null && (!volatileOnly || e.expireAt >= 0)) {
                return c;
            }
        }
        return null;
    }

    /** Keeps the pool sorted by ascending score, holding at most POOL_SIZE distinct keys. */
    private void offer(Candidate c) {
        for (int i = 0; i < pool.size(); i++) {
            Candidate p = pool.get(i);
            if (p.db == c.db && p.key.equals(c.key)) {
                pool.remove(i);
                break;
            }
        }
        if (pool.size() >= POOL_SIZE && c.score <= pool.get(0).score) {
            return;
        }
        int i = 0;
        while (i < pool.size() && pool.get(i).score < c.score) {
            i++;
        }
        pool.add(i, c);
        if (pool.size() > POOL_SIZE) {
            pool.remove(0);
        }
    }

    public void clearPool() {
        pool.clear();
    }
}
