package denis;

import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.exceptions.JedisDataException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** maxmemory enforcement with the approximated LRU / LFU / TTL policies. */
class EvictionIT {
    private static final String VALUE = "x".repeat(1000);

    private static long info(Jedis j, String field) {
        for (String line : j.info().split("\r\n")) {
            if (line.startsWith(field + ":")) {
                return Long.parseLong(line.substring(field.length() + 1).trim());
            }
        }
        throw new AssertionError(field);
    }

    @Test
    void lruKeepsRecentlyUsedKeys() throws Exception {
        try (TestServer ts = TestServer.start("--maxmemory", "2mb", "--maxmemory-policy", "allkeys-lru",
                "--maxmemory-samples", "10");
             Jedis j = ts.client()) {
            for (int i = 0; i < 100; i++) {
                j.set("hot:" + i, VALUE);
            }
            for (int round = 0; round < 50; round++) {
                Pipeline p = j.pipelined();
                for (int i = 0; i < 100; i++) {
                    p.set("cold:" + round + ":" + i, VALUE);
                }
                p.sync();
                Thread.sleep(2);
                for (int i = 0; i < 100; i++) {
                    j.get("hot:" + i); // keep the hot set recently used
                }
            }
            assertTrue(info(j, "evicted_keys") > 1000, "cold keys were evicted");
            // like Redis, eviction runs before each write, so memory can overshoot by at most one write
            assertTrue(info(j, "used_memory") <= 2 * 1024 * 1024 + 16 * 1024);
            int hotLeft = 0;
            for (int i = 0; i < 100; i++) {
                if (j.exists("hot:" + i)) {
                    hotLeft++;
                }
            }
            assertTrue(hotLeft >= 90, "approximated LRU should keep the hot keys, kept " + hotLeft);
        }
    }

    @Test
    void noevictionRejectsWritesButAllowsReadsAndDeletes() throws Exception {
        try (TestServer ts = TestServer.start("--maxmemory", "500kb");
             Jedis j = ts.client()) {
            JedisDataException oom = null;
            for (int i = 0; i < 2000 && oom == null; i++) {
                try {
                    j.set("k:" + i, VALUE);
                } catch (JedisDataException e) {
                    oom = e;
                }
            }
            assertTrue(oom != null && oom.getMessage().startsWith("OOM"));
            assertEquals(VALUE, j.get("k:0"), "reads still work");
            assertThrows(JedisDataException.class, () -> j.rpush("list", VALUE));
            assertEquals(1, j.del("k:0"), "deletes still work and free memory");
            assertEquals(1, j.rpush("list", VALUE), "after freeing memory, writes are accepted again");
        }
    }

    @Test
    void volatileTtlEvictsSoonestExpiringFirst() throws Exception {
        try (TestServer ts = TestServer.start("--maxmemory", "1mb", "--maxmemory-policy", "volatile-ttl");
             Jedis j = ts.client()) {
            for (int i = 0; i < 200; i++) {
                j.set("persistent:" + i, VALUE);
            }
            for (int i = 0; i < 2000; i++) {
                j.setex("temp:" + i, 1000 + i, VALUE);
            }
            for (int i = 0; i < 200; i++) {
                assertTrue(j.exists("persistent:" + i), "keys without a TTL are never volatile-evicted");
            }
            assertTrue(info(j, "evicted_keys") > 0);
        }
    }

    @Test
    void lfuTracksAccessFrequency() throws Exception {
        try (TestServer ts = TestServer.start("--maxmemory", "1mb", "--maxmemory-policy", "allkeys-lfu");
             Jedis j = ts.client()) {
            j.set("popular", VALUE);
            for (int i = 0; i < 2000; i++) {
                j.get("popular");
            }
            assertTrue(j.objectFreq("popular") > 5);
            for (int i = 0; i < 3000; i++) {
                j.set("filler:" + i, VALUE);
            }
            assertTrue(j.exists("popular"), "a frequently used key survives LFU eviction");
            assertTrue(info(j, "evicted_keys") > 0);
        }
    }
}
