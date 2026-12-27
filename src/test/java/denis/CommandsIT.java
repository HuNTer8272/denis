package denis;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.Response;
import redis.clients.jedis.args.ListDirection;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.params.LPosParams;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.params.SetParams;
import redis.clients.jedis.params.ZAddParams;
import redis.clients.jedis.params.ZParams;
import redis.clients.jedis.params.ZRangeParams;
import redis.clients.jedis.resps.ScanResult;
import redis.clients.jedis.resps.Tuple;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Command behaviour, checked through Jedis, a real Redis client library. */
class CommandsIT {
    private static TestServer ts;
    private Jedis j;

    @BeforeAll
    static void startServer() throws Exception {
        ts = TestServer.start();
    }

    @AfterAll
    static void stopServer() throws Exception {
        ts.close();
    }

    @BeforeEach
    void connect() {
        j = ts.client();
        j.flushAll();
    }

    @AfterEach
    void disconnect() {
        j.close();
    }

    // ------------------------------------------------------------------ strings

    @Test
    void setAndGetWithOptions() {
        assertEquals("OK", j.set("k", "v"));
        assertEquals("v", j.get("k"));
        assertNull(j.set("k", "x", SetParams.setParams().nx()));
        assertEquals("v", j.get("k"));
        assertNull(j.set("missing", "x", SetParams.setParams().xx()));
        assertEquals("v", j.setGet("k", "w"));
        assertEquals("w", j.get("k"));
        j.set("t", "v", SetParams.setParams().ex(100));
        long ttl = j.ttl("t");
        assertTrue(ttl > 98 && ttl <= 100, "ttl " + ttl);
        j.set("t", "v2", SetParams.setParams().keepTtl());
        assertTrue(j.ttl("t") > 98);
        j.set("t", "v3");
        assertEquals(-1, j.ttl("t"));
        JedisDataException e = assertThrows(JedisDataException.class,
                () -> j.set("k", "v", SetParams.setParams().ex(0)));
        assertTrue(e.getMessage().contains("invalid expire time"));
    }

    @Test
    void counters() {
        assertEquals(1, j.incr("n"));
        assertEquals(11, j.incrBy("n", 10));
        assertEquals(10, j.decr("n"));
        assertEquals(5, j.decrBy("n", 5));
        assertEquals(10.5, j.incrByFloat("f", 10.5));
        assertEquals(10.6, j.incrByFloat("f", 0.1), 1e-9);
        assertEquals("10.6", j.get("f"));
        j.set("s", "abc");
        assertThrows(JedisDataException.class, () -> j.incr("s"));
        j.set("big", Long.toString(Long.MAX_VALUE));
        JedisDataException e = assertThrows(JedisDataException.class, () -> j.incr("big"));
        assertTrue(e.getMessage().contains("overflow"));
    }

    @Test
    void stringRangesAndAppend() {
        assertEquals(5, j.append("s", "Hello"));
        assertEquals(11, j.append("s", " World"));
        assertEquals("World", j.getrange("s", -5, -1));
        assertEquals("Hello", j.getrange("s", 0, 4));
        assertEquals("", j.getrange("s", 20, 30));
        assertEquals(11, j.setrange("s", 6, "Denis"));
        assertEquals("Hello Denis", j.get("s"));
        assertEquals(13, j.setrange("pad", 10, "abc"));
        assertEquals(11, j.strlen("s"));
        j.mset("a", "1", "b", "2");
        assertEquals(List.of("1", "2", "x"), nullsAs(j.mget("a", "b", "nope"), "x"));
        assertEquals(0, j.msetnx("a", "9", "c", "3"));
        assertNull(j.get("c"));
        assertEquals("1", j.getDel("a"));
        assertNull(j.get("a"));
    }

    private static List<String> nullsAs(List<String> in, String replacement) {
        List<String> out = new ArrayList<>();
        for (String s : in) {
            out.add(s == null ? replacement : s);
        }
        return out;
    }

    @Test
    void wrongTypeErrors() {
        j.rpush("list", "a");
        JedisDataException e = assertThrows(JedisDataException.class, () -> j.get("list"));
        assertTrue(e.getMessage().startsWith("WRONGTYPE"));
        assertThrows(JedisDataException.class, () -> j.sadd("list", "x"));
    }

    // ------------------------------------------------------------------ keys & expiry

    @Test
    void keyspaceCommands() {
        j.set("a", "1");
        j.set("b", "2");
        j.rpush("l", "x");
        assertEquals(2, j.exists("a", "b", "c"));
        assertEquals("string", j.type("a"));
        assertEquals("list", j.type("l"));
        assertEquals("none", j.type("zz"));
        assertEquals(Set.of("a", "b"), j.keys("[ab]"));
        assertEquals(2, j.del("a", "b", "c"));
        assertEquals(1, j.dbSize());
        j.set("src", "v");
        j.expire("src", 100);
        assertEquals("OK", j.rename("src", "dst"));
        assertEquals("v", j.get("dst"));
        assertTrue(j.ttl("dst") > 90);
        assertThrows(JedisDataException.class, () -> j.rename("nope", "x"));
        assertEquals(0, j.renamenx("dst", "l"));
        assertTrue(Set.of("dst", "l").contains(j.randomKey()));
    }

    @Test
    void expiryOptionsAndPersist() {
        j.set("k", "v");
        assertEquals(-1, j.ttl("k"));
        assertEquals(1, j.expire("k", 100));
        assertEquals(0, j.expire("k", 50, redis.clients.jedis.args.ExpiryOption.GT));
        assertEquals(1, j.expire("k", 50, redis.clients.jedis.args.ExpiryOption.LT));
        assertTrue(j.pttl("k") <= 50_000);
        assertEquals(1, j.persist("k"));
        assertEquals(-1, j.ttl("k"));
        assertEquals(-2, j.ttl("missing"));
        assertEquals(1, j.pexpireAt("k", System.currentTimeMillis() - 1000));
        assertFalse(j.exists("k"), "a deadline in the past deletes the key");
    }

    @Test
    void keysExpireLazilyAndActively() throws Exception {
        j.psetex("lazy", 50, "v");
        Thread.sleep(80);
        assertNull(j.get("lazy"), "read after the TTL passed");
        for (int i = 0; i < 200; i++) {
            j.psetex("active:" + i, 50, "v");
        }
        j.set("keep", "v");
        // nobody reads these keys; only the background sampler can remove them
        TestServer.await("active expiry", 5000, () -> {
            try (Jedis c = ts.client()) {
                return c.dbSize() == 1;
            }
        });
        String stats = j.info("stats");
        assertTrue(stats.contains("expired_keys:"));
    }

    @Test
    void scanReturnsEveryKeyEvenWhileDeleting() {
        Set<String> all = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            j.set("key:" + i, "v");
            all.add("key:" + i);
        }
        Set<String> seen = new HashSet<>();
        String cursor = ScanParams.SCAN_POINTER_START;
        int round = 0;
        do {
            ScanResult<String> r = j.scan(cursor, new ScanParams().count(50));
            seen.addAll(r.getResult());
            cursor = r.getCursor();
            // delete keys we have already seen: Redis's guarantee says the rest must still be returned
            if (round++ % 2 == 0) {
                for (String k : r.getResult()) {
                    if (k.hashCode() % 3 == 0) {
                        j.del(k);
                        all.remove(k);
                    }
                }
            }
        } while (!cursor.equals("0"));
        assertTrue(seen.containsAll(all));
        ScanResult<String> filtered = j.scan("0", new ScanParams().match("key:1?").count(10_000));
        assertTrue(filtered.getResult().stream().allMatch(k -> k.matches("key:1\\d")));
    }

    // ------------------------------------------------------------------ lists

    @Test
    void listCommands() {
        assertEquals(3, j.rpush("l", "a", "b", "c"));
        assertEquals(4, j.lpush("l", "z"));
        assertEquals(List.of("z", "a", "b", "c"), j.lrange("l", 0, -1));
        assertEquals("c", j.lindex("l", -1));
        assertEquals("OK", j.lset("l", 0, "y"));
        assertEquals(5, j.linsert("l", redis.clients.jedis.args.ListPosition.BEFORE, "b", "x"));
        assertEquals(List.of("y", "a", "x", "b", "c"), j.lrange("l", 0, -1));
        assertEquals(2, j.lpos("l", "x"));
        j.rpush("l", "a");
        assertEquals(List.of(1L, 5L), j.lpos("l", "a", LPosParams.lPosParams(), 0));
        assertEquals(2, j.lrem("l", 0, "a"));
        assertEquals("OK", j.ltrim("l", 1, 2));
        assertEquals(List.of("x", "b"), j.lrange("l", 0, -1));
        assertEquals("x", j.lpop("l"));
        assertEquals("b", j.rpop("l"));
        assertFalse(j.exists("l"), "empty lists are deleted");
        assertNull(j.lpop("l"));
        j.rpush("src", "1", "2");
        assertEquals("2", j.lmove("src", "dst", ListDirection.RIGHT, ListDirection.LEFT));
        assertEquals(List.of("2"), j.lrange("dst", 0, -1));
        assertEquals(0, j.lpushx("nope", "v"));
    }

    @Test
    void blockingPopWaitsForAPush() throws Exception {
        Thread pusher = new Thread(() -> {
            try (Jedis other = ts.client()) {
                Thread.sleep(200);
                other.rpush("queue", "job-1");
            } catch (InterruptedException ignored) {
                // test ends anyway
            }
        });
        pusher.start();
        long start = System.currentTimeMillis();
        List<String> got = j.blpop(5, "queue");
        assertEquals(List.of("queue", "job-1"), got);
        assertTrue(System.currentTimeMillis() - start >= 150);
        pusher.join();
        assertFalse(j.exists("queue"));
    }

    @Test
    void blockingPopTimesOutAndServesInArrivalOrder() throws Exception {
        long start = System.currentTimeMillis();
        assertNull(j.brpop(0.3, "empty"));
        assertTrue(System.currentTimeMillis() - start >= 250);

        List<String> order = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Thread> waiters = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            int id = i;
            Thread t = new Thread(() -> {
                try (Jedis c = ts.client()) {
                    List<String> r = c.blpop(5, "q");
                    order.add(id + "=" + r.get(1));
                }
            });
            t.start();
            waiters.add(t);
            Thread.sleep(100); // make arrival order deterministic
        }
        j.rpush("q", "a", "b", "c");
        for (Thread t : waiters) {
            t.join(5000);
        }
        assertEquals(Set.of("0=a", "1=b", "2=c"), new HashSet<>(order));
    }

    @Test
    void blmoveParksAndMoves() throws Exception {
        Thread t = new Thread(() -> {
            try (Jedis c = ts.client()) {
                Thread.sleep(150);
                c.lpush("in", "item");
            } catch (InterruptedException ignored) {
                // done
            }
        });
        t.start();
        assertEquals("item", j.blmove("in", "out", ListDirection.LEFT, ListDirection.RIGHT, 5));
        assertEquals(List.of("item"), j.lrange("out", 0, -1));
        t.join();
    }

    // ------------------------------------------------------------------ hashes & sets

    @Test
    void hashCommands() {
        assertEquals(2, j.hset("h", Map.of("a", "1", "b", "2")));
        assertEquals("1", j.hget("h", "a"));
        assertEquals(0, j.hsetnx("h", "a", "9"));
        assertEquals(12, j.hincrBy("h", "a", 11));
        assertEquals(2.5, j.hincrByFloat("h", "c", 2.5));
        assertEquals(Map.of("a", "12", "b", "2", "c", "2.5"), j.hgetAll("h"));
        assertEquals(Set.of("a", "b", "c"), j.hkeys("h"));
        assertEquals(3, j.hlen("h"));
        assertTrue(j.hexists("h", "b"));
        assertEquals(2, j.hdel("h", "a", "b", "zz"));
        assertEquals(1, j.hlen("h"));
        assertEquals(1, j.hdel("h", "c"));
        assertFalse(j.exists("h"));
    }

    @Test
    void setCommands() {
        assertEquals(3, j.sadd("s1", "a", "b", "c"));
        assertEquals(0, j.sadd("s1", "a"));
        j.sadd("s2", "b", "c", "d");
        assertEquals(Set.of("b", "c"), j.sinter("s1", "s2"));
        assertEquals(Set.of("a", "b", "c", "d"), j.sunion("s1", "s2"));
        assertEquals(Set.of("a"), j.sdiff("s1", "s2"));
        assertEquals(2, j.sinterstore("dst", "s1", "s2"));
        assertEquals(Set.of("b", "c"), j.smembers("dst"));
        assertTrue(j.sismember("s1", "a"));
        assertEquals(List.of(true, false), j.smismember("s1", "a", "z"));
        assertEquals(1, j.smove("s1", "s2", "a"));
        assertTrue(j.sismember("s2", "a"));
        String popped = j.spop("s2");
        assertFalse(j.sismember("s2", popped));
        assertEquals(3, j.scard("s2"));
        assertEquals(3, j.srandmember("s2", 10).size());
        assertEquals(10, j.srandmember("s2", -10).size());
    }

    // ------------------------------------------------------------------ sorted sets

    @Test
    void sortedSetCommands() {
        assertEquals(3, j.zadd("z", Map.of("a", 1.0, "b", 2.0, "c", 3.0)));
        assertEquals(List.of("a", "b", "c"), j.zrange("z", 0, -1));
        assertEquals(List.of("c", "b"), j.zrevrange("z", 0, 1));
        assertEquals(2.0, j.zscore("z", "b"));
        assertEquals(2L, j.zrank("z", "c"));
        assertEquals(0L, j.zrevrank("z", "c"));
        assertEquals(4.5, j.zincrby("z", 2.5, "b"));
        assertEquals(List.of("a", "c", "b"), j.zrange("z", 0, -1));
        assertEquals(2, j.zcount("z", "(1", "+inf"));
        assertEquals(List.of("c", "b"), j.zrangeByScore("z", "(1", "5"));
        assertEquals(List.of("b"), j.zrevrangeByScore("z", "+inf", "-inf", 0, 1));
        // like Redis, BYSCORE REV takes (max, min)
        List<String> byScoreRev = j.zrange("z", ZRangeParams.zrangeByScoreParams(10, 0).rev());
        assertEquals(List.of("b", "c", "a"), byScoreRev);
        assertEquals(0, j.zadd("z", 10, "a", ZAddParams.zAddParams().lt()));
        assertEquals(1.0, j.zscore("z", "a"));
        assertEquals(1, j.zadd("z", 0, "a", ZAddParams.zAddParams().lt().ch()));
        assertEquals(0.0, j.zscore("z", "a"));
        List<Tuple> min = j.zpopmin("z", 1);
        assertEquals("a", min.get(0).getElement());
        assertEquals(1, j.zremrangeByScore("z", "4", "5"));
        assertEquals(List.of("c"), j.zrange("z", 0, -1));
        j.zadd("z1", Map.of("x", 1.0, "y", 2.0));
        j.zadd("z2", Map.of("y", 3.0, "w", 4.0));
        assertEquals(3, j.zunionstore("u", "z1", "z2"));
        assertEquals(5.0, j.zscore("u", "y"));
        assertEquals(1, j.zinterstore("i", new ZParams().aggregate(ZParams.Aggregate.MAX), "z1", "z2"));
        assertEquals(3.0, j.zscore("i", "y"));
        assertEquals(List.of(new Tuple("y", 3.0)), j.zrangeWithScores("i", 0, -1));
    }

    @Test
    void sortedSetRanksScaleToManyMembers() {
        Pipeline p = j.pipelined();
        for (int i = 0; i < 10_000; i++) {
            p.zadd("big", i, "m" + i);
        }
        p.sync();
        assertEquals(10_000, j.zcard("big"));
        assertEquals(9_999L, j.zrank("big", "m9999"));
        assertEquals(List.of("m5000", "m5001"), j.zrange("big", 5000, 5001));
        assertEquals(1001, j.zcount("big", "1000", "2000"));
        assertEquals(500, j.zremrangeByRank("big", 0, 499));
        assertEquals(0L, j.zrank("big", "m500"));
    }

    // ------------------------------------------------------------------ transactions

    @Test
    void multiExecRunsAtomically() {
        redis.clients.jedis.Transaction tx = j.multi();
        tx.set("a", "1");
        tx.incr("a");
        tx.rpush("l", "x");
        List<Object> results = tx.exec();
        assertEquals(List.of("OK", 2L, 1L), results);
    }

    @Test
    void execAbortsAfterQueueingError() {
        j.sendCommand(redis.clients.jedis.Protocol.Command.MULTI);
        j.sendCommand(redis.clients.jedis.Protocol.Command.SET, "a", "1");
        assertThrows(JedisDataException.class, () -> j.sendCommand(() -> "NOSUCHCMD".getBytes()));
        JedisDataException e = assertThrows(JedisDataException.class,
                () -> j.sendCommand(redis.clients.jedis.Protocol.Command.EXEC));
        assertTrue(e.getMessage().startsWith("EXECABORT"));
        assertNull(j.get("a"));
    }

    @Test
    void watchAbortsWhenKeyChanges() {
        j.set("balance", "100");
        j.watch("balance");
        try (Jedis other = ts.client()) {
            other.set("balance", "50");
        }
        redis.clients.jedis.Transaction tx = j.multi();
        tx.set("balance", "200");
        assertNull(tx.exec());
        assertEquals("50", j.get("balance"));

        j.watch("balance");
        redis.clients.jedis.Transaction ok = j.multi();
        ok.incrBy("balance", 1);
        assertEquals(List.of(51L), ok.exec());
    }

    // ------------------------------------------------------------------ server

    @Test
    void pipeliningManyCommands() {
        Pipeline p = j.pipelined();
        List<Response<Long>> rs = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            rs.add(p.incr("counter"));
        }
        p.sync();
        assertEquals(20_000L, rs.get(rs.size() - 1).get());
    }

    @Test
    void serverIntrospection() {
        String info = j.info();
        assertTrue(info.contains("redis_version:7.2.0"));
        assertTrue(info.contains("# Keyspace"));
        assertEquals("PONG", j.ping());
        assertEquals("hi", j.echo("hi"));
        assertEquals(List.of("maxmemory-policy", "noeviction"), flatten(j.configGet("maxmemory-policy")));
        assertEquals("OK", j.configSet("maxmemory-policy", "allkeys-lru"));
        assertEquals("allkeys-lru", j.configGet("maxmemory-policy").get("maxmemory-policy"));
        j.configSet("maxmemory-policy", "noeviction");
        assertEquals("OK", j.clientSetname("tester"));
        assertEquals("tester", j.clientGetname());
        assertTrue(j.clientList().contains("name=tester"));
        assertTrue(j.commandCount() > 100);
        assertEquals("OK", j.select(3));
        j.set("in-db-3", "v");
        assertEquals(1, j.dbSize());
        j.select(0);
        assertFalse(j.exists("in-db-3"));
        assertThrows(JedisDataException.class, () -> j.select(99));
    }

    private static List<String> flatten(Map<String, String> m) {
        List<String> out = new ArrayList<>();
        m.forEach((k, v) -> {
            out.add(k);
            out.add(v);
        });
        return out;
    }
}
