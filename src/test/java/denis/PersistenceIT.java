package denis;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.Pipeline;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Data survives restarts through the AOF and through snapshots. */
class PersistenceIT {
    private Path dir;

    @BeforeEach
    void makeDir() throws IOException {
        dir = Files.createTempDirectory("denis-persist");
    }

    @AfterEach
    void removeDir() throws IOException {
        TestServer.deleteRecursively(dir);
    }

    private static void writeSampleData(Jedis j) {
        j.set("str", "hello");
        j.set("ttl", "v");
        j.expire("ttl", 1000);
        j.incrBy("counter", 41);
        j.incr("counter");
        j.rpush("list", "a", "b", "c");
        j.lpop("list");
        j.hset("hash", Map.of("f1", "v1", "f2", "v2"));
        j.sadd("set", "x", "y", "z");
        j.srem("set", "y");
        j.zadd("zset", Map.of("one", 1.0, "two", 2.0, "pi", 3.14159));
        j.select(5);
        j.set("db5", "five");
        j.select(0);
        j.set("deleted", "x");
        j.del("deleted");
    }

    private static void assertSampleData(Jedis j) {
        assertEquals("hello", j.get("str"));
        long ttl = j.ttl("ttl");
        assertTrue(ttl > 900 && ttl <= 1000, "ttl survives restart: " + ttl);
        assertEquals("42", j.get("counter"));
        assertEquals(List.of("b", "c"), j.lrange("list", 0, -1));
        assertEquals(Map.of("f1", "v1", "f2", "v2"), j.hgetAll("hash"));
        assertEquals(Set.of("x", "z"), j.smembers("set"));
        assertEquals(3.14159, j.zscore("zset", "pi"));
        assertEquals(List.of("one", "two", "pi"), j.zrange("zset", 0, -1));
        assertFalse(j.exists("deleted"));
        j.select(5);
        assertEquals("five", j.get("db5"));
        j.select(0);
    }

    @Test
    void aofRestoresDataAfterRestart() throws Exception {
        try (TestServer ts = TestServer.start(dir, false, "--appendonly", "yes");
             Jedis j = ts.client()) {
            writeSampleData(j);
        }
        String aof = Files.readString(dir.resolve("appendonly.aof"), StandardCharsets.ISO_8859_1);
        assertTrue(aof.contains("PEXPIREAT"), "relative EXPIRE is logged as an absolute PEXPIREAT");
        try (TestServer ts = TestServer.start(dir, false, "--appendonly", "yes");
             Jedis j = ts.client()) {
            assertSampleData(j);
        }
    }

    @Test
    void snapshotRestoresDataAfterRestart() throws Exception {
        try (TestServer ts = TestServer.start(dir, false);
             Jedis j = ts.client()) {
            writeSampleData(j);
            assertEquals("OK", j.save());
        }
        assertTrue(Files.exists(dir.resolve("dump.rdb")));
        try (TestServer ts = TestServer.start(dir, false);
             Jedis j = ts.client()) {
            assertSampleData(j);
        }
    }

    @Test
    void backgroundSaveAndShutdownSave() throws Exception {
        try (TestServer ts = TestServer.start(dir, false, "--save", "3600", "1");
             Jedis j = ts.client()) {
            j.set("before-bgsave", "1");
            long last = j.lastsave();
            j.bgsave();
            TestServer.await("bgsave", 5000, () -> {
                try (Jedis c = ts.client()) {
                    return c.info("persistence").contains("rdb_bgsave_in_progress:0")
                            && c.info("persistence").contains("rdb_changes_since_last_save:0");
                }
            });
            assertTrue(j.lastsave() >= last);
            j.set("after-bgsave", "2"); // only saved by the shutdown snapshot
        }
        try (TestServer ts = TestServer.start(dir, false);
             Jedis j = ts.client()) {
            assertEquals("1", j.get("before-bgsave"));
            assertEquals("2", j.get("after-bgsave"));
        }
    }

    @Test
    void aofRewriteKeepsWritesMadeDuringTheRewrite() throws Exception {
        try (TestServer ts = TestServer.start(dir, false, "--appendonly", "yes");
             Jedis j = ts.client()) {
            Pipeline p = j.pipelined();
            for (int i = 0; i < 5000; i++) {
                p.incr("counter");             // 5000 commands that compact to one SET
                p.set("key:" + (i % 500), "v" + i);
            }
            p.sync();
            long before = Files.size(dir.resolve("appendonly.aof"));
            j.bgrewriteaof();
            for (int i = 0; i < 100; i++) {
                j.rpush("during", Integer.toString(i)); // races with the background rewrite
            }
            TestServer.await("rewrite", 5000, () -> {
                try (Jedis c = ts.client()) {
                    return c.info("persistence").contains("aof_rewrite_in_progress:0");
                }
            });
            j.set("after", "yes");
            long after = Files.size(dir.resolve("appendonly.aof"));
            assertTrue(after < before / 5, "rewritten AOF should be much smaller: " + before + " -> " + after);
        }
        try (TestServer ts = TestServer.start(dir, false, "--appendonly", "yes");
             Jedis j = ts.client()) {
            assertEquals("5000", j.get("counter"));
            assertEquals("v4999", j.get("key:499"));
            assertEquals(100, j.llen("during"));
            assertEquals("yes", j.get("after"));
        }
    }

    @Test
    void truncatedAofIsRepairedOnLoad() throws Exception {
        try (TestServer ts = TestServer.start(dir, false, "--appendonly", "yes");
             Jedis j = ts.client()) {
            j.set("a", "1");
            j.set("b", "2");
        }
        Path aof = dir.resolve("appendonly.aof");
        long goodSize = Files.size(aof);
        // simulate a crash in the middle of writing a command
        Files.write(aof, "*3\r\n$3\r\nSET\r\n$1\r\nc\r\n$5\r\nhal".getBytes(StandardCharsets.US_ASCII),
                StandardOpenOption.APPEND);
        try (TestServer ts = TestServer.start(dir, false, "--appendonly", "yes");
             Jedis j = ts.client()) {
            assertEquals("1", j.get("a"));
            assertEquals("2", j.get("b"));
            assertNull(j.get("c"));
            j.set("d", "4");
        }
        assertTrue(Files.size(aof) > goodSize);
        try (TestServer ts = TestServer.start(dir, false, "--appendonly", "yes");
             Jedis j = ts.client()) {
            assertEquals("4", j.get("d"), "the file stays valid after the repair");
        }
    }

    @Test
    void appendfsyncAlwaysWritesBeforeReplying() throws Exception {
        try (TestServer ts = TestServer.start(dir, false, "--appendonly", "yes", "--appendfsync", "always");
             Jedis j = ts.client()) {
            j.set("durable", "value-123");
            // the reply arrived, so the command must already be in the file
            String aof = Files.readString(dir.resolve("appendonly.aof"), StandardCharsets.ISO_8859_1);
            assertTrue(aof.contains("value-123"));
        }
    }

    @Test
    void enablingAofAtRuntimeCapturesExistingData() throws Exception {
        try (TestServer ts = TestServer.start(dir, false);
             Jedis j = ts.client()) {
            j.set("old", "1");
            j.configSet("appendonly", "yes");
            j.set("new", "2");
        }
        try (TestServer ts = TestServer.start(dir, false, "--appendonly", "yes");
             Jedis j = ts.client()) {
            assertEquals("1", j.get("old"));
            assertEquals("2", j.get("new"));
        }
    }

    @Test
    void nonDeterministicCommandsAreLoggedByEffect() throws Exception {
        try (TestServer ts = TestServer.start(dir, false, "--appendonly", "yes");
             Jedis j = ts.client()) {
            j.sadd("s", "a", "b", "c", "d");
            String popped = j.spop("s");
            j.rpush("q", "1", "2");
            j.blpop(1, "q");
            j.incrByFloat("f", 1.1);
            String aof = Files.readString(dir.resolve("appendonly.aof"), StandardCharsets.ISO_8859_1);
            assertFalse(aof.contains("SPOP"), "SPOP is random, so the AOF records SREM of the popped member");
            assertTrue(aof.contains("SREM"));
            assertTrue(aof.contains("LPOP") && !aof.contains("BLPOP"));
            assertFalse(aof.contains("INCRBYFLOAT"), "float increments are logged as the resulting SET");
            assertFalse(j.sismember("s", popped));
        }
        try (TestServer ts = TestServer.start(dir, false, "--appendonly", "yes");
             Jedis j = ts.client()) {
            assertEquals(3, j.scard("s"));
            assertEquals(List.of("2"), j.lrange("q", 0, -1));
            assertEquals("1.1", j.get("f"));
        }
    }
}
