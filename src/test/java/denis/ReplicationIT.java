package denis;

import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.exceptions.JedisDataException;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Master-replica replication: full sync, streaming, WAIT, partial resync and failover. */
class ReplicationIT {

    private static TestServer replicaOf(TestServer master, String... extra) throws Exception {
        String[] args = new String[extra.length + 3];
        args[0] = "--replicaof";
        args[1] = "127.0.0.1";
        args[2] = Integer.toString(master.port());
        System.arraycopy(extra, 0, args, 3, extra.length);
        TestServer r = TestServer.start(args);
        awaitLinkUp(r);
        return r;
    }

    private static void awaitLinkUp(TestServer replica) throws InterruptedException {
        TestServer.await("replication link", 10_000, () -> {
            try (Jedis j = replica.client()) {
                return j.info("replication").contains("master_link_status:up");
            }
        });
    }

    private static long infoLong(Jedis j, String section, String field) {
        for (String line : j.info(section).split("\r\n")) {
            if (line.startsWith(field + ":")) {
                return Long.parseLong(line.substring(field.length() + 1).trim());
            }
        }
        throw new AssertionError(field + " not in INFO " + section);
    }

    private static void awaitInSync(Jedis master, Jedis replica) throws InterruptedException {
        TestServer.await("replica offset", 10_000, () ->
                infoLong(master, "replication", "master_repl_offset")
                        == infoLong(replica, "replication", "slave_repl_offset"));
    }

    @Test
    void replicaReceivesSnapshotThenLiveWrites() throws Exception {
        try (TestServer master = TestServer.start(); Jedis m = master.client()) {
            m.set("before", "snapshot");
            m.rpush("list", "a", "b");
            try (TestServer replica = replicaOf(master); Jedis r = replica.client()) {
                assertEquals("snapshot", r.get("before"));
                m.set("after", "stream");
                m.hset("h", Map.of("f", "v"));
                m.zadd("z", 1.5, "m");
                m.select(2);
                m.set("other-db", "x");
                m.select(0);
                m.lpop("list");
                m.expire("before", 500);
                awaitInSync(m, r);
                assertEquals("stream", r.get("after"));
                assertEquals("v", r.hget("h", "f"));
                assertEquals(1.5, r.zscore("z", "m"));
                assertEquals(List.of("b"), r.lrange("list", 0, -1));
                assertTrue(r.ttl("before") > 400);
                r.select(2);
                assertEquals("x", r.get("other-db"));
                assertEquals("slave", r.role().get(0));
                assertEquals("master", m.role().get(0));
            }
        }
    }

    @Test
    void replicasAreReadOnly() throws Exception {
        try (TestServer master = TestServer.start();
             TestServer replica = replicaOf(master);
             Jedis r = replica.client()) {
            JedisDataException e = assertThrows(JedisDataException.class, () -> r.set("k", "v"));
            assertTrue(e.getMessage().startsWith("READONLY"));
            assertNull(r.get("k"));
        }
    }

    @Test
    void waitCountsAcknowledgingReplicas() throws Exception {
        try (TestServer master = TestServer.start();
             TestServer r1 = replicaOf(master);
             TestServer r2 = replicaOf(master);
             Jedis m = master.client()) {
            m.set("k", "v");
            assertEquals(2, m.waitReplicas(2, 5000));
            assertEquals(0, m.waitReplicas(0, 0));
            try (Jedis a = r1.client(); Jedis b = r2.client()) {
                assertEquals("v", a.get("k"));
                assertEquals("v", b.get("k"));
            }
        }
    }

    @Test
    void waitTimesOutWhenReplicasAreMissing() throws Exception {
        try (TestServer master = TestServer.start(); Jedis m = master.client()) {
            m.set("k", "v");
            long start = System.currentTimeMillis();
            assertEquals(0, m.waitReplicas(1, 300));
            assertTrue(System.currentTimeMillis() - start >= 250);
        }
    }

    @Test
    void reconnectingReplicaUsesPartialResync() throws Exception {
        try (TestServer master = TestServer.start();
             TestServer replica = replicaOf(master);
             Jedis m = master.client();
             Jedis r = replica.client()) {
            m.set("a", "1");
            awaitInSync(m, r);
            assertEquals(1, infoLong(m, "stats", "sync_full"));

            // drop the link from the master's side, then keep writing while the replica is away
            String replicaClient = m.clientList().lines().filter(l -> l.contains("flags=S")).findFirst().orElseThrow();
            String id = replicaClient.split(" ")[0].substring(3);
            m.clientKill(new redis.clients.jedis.params.ClientKillParams().id(id));
            m.set("b", "2");
            m.incr("counter");

            awaitLinkUp(replica);
            awaitInSync(m, r);
            assertEquals("2", r.get("b"));
            assertEquals("1", r.get("counter"));
            assertEquals(1, infoLong(m, "stats", "sync_full"), "no second full sync");
            assertEquals(1, infoLong(m, "stats", "sync_partial_ok"));
        }
    }

    @Test
    void failoverPromotesReplicaAndOldMasterFollowsWithoutFullSync() throws Exception {
        try (TestServer a = TestServer.start();
             TestServer b = replicaOf(a);
             Jedis ja = a.client();
             Jedis jb = b.client()) {
            ja.set("x", "1");
            awaitInSync(ja, jb);

            assertEquals("OK", jb.replicaofNoOne());
            assertEquals("master", jb.role().get(0));
            jb.set("y", "2"); // the new master accepts writes
            ja.replicaof("127.0.0.1", b.port());
            awaitLinkUp(a);
            awaitInSync(jb, ja);
            assertEquals("2", ja.get("y"));
            assertEquals("1", ja.get("x"));
            assertEquals(1, infoLong(jb, "stats", "sync_partial_ok"),
                    "the old master continues the shared history through replid2");
            assertEquals(0, infoLong(jb, "stats", "sync_full"));
        }
    }

    @Test
    void expiryIsDrivenByTheMaster() throws Exception {
        try (TestServer master = TestServer.start();
             TestServer replica = replicaOf(master);
             Jedis m = master.client();
             Jedis r = replica.client()) {
            m.psetex("short", 100, "v");
            awaitInSync(m, r);
            Thread.sleep(150);
            assertNull(r.get("short"), "replica hides a logically expired key");
            // the master's active expiry deletes it and replicates the DEL
            TestServer.await("expired key removed on replica", 5000, () -> {
                try (Jedis c = replica.client()) {
                    return c.dbSize() == 0;
                }
            });
        }
    }

    @Test
    void chainedReplicaFollowsTheStream() throws Exception {
        try (TestServer master = TestServer.start();
             TestServer middle = replicaOf(master);
             TestServer leaf = replicaOf(middle);
             Jedis m = master.client();
             Jedis l = leaf.client()) {
            m.set("chained", "yes");
            TestServer.await("leaf replica", 5000, () -> {
                try (Jedis c = leaf.client()) {
                    return "yes".equals(c.get("chained"));
                }
            });
            assertFalse(l.info("replication").contains("master_link_status:down"));
        }
    }
}
