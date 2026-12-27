package denis;

import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.exceptions.JedisDataException;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Authentication, raw protocol handling and connection management. */
class ConnectionIT {

    private static String exchange(int port, String request) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);
            OutputStream out = s.getOutputStream();
            out.write(request.getBytes(StandardCharsets.UTF_8));
            out.flush();
            Thread.sleep(150);
            InputStream in = s.getInputStream();
            byte[] buf = new byte[4096];
            int n = in.read(buf);
            return n <= 0 ? "" : new String(buf, 0, n, StandardCharsets.UTF_8);
        }
    }

    @Test
    void requirepassGatesCommands() throws Exception {
        try (TestServer ts = TestServer.start("--requirepass", "s3cret");
             Jedis j = ts.client()) {
            JedisDataException e = assertThrows(JedisDataException.class, () -> j.get("k"));
            assertTrue(e.getMessage().startsWith("NOAUTH"));
            assertThrows(JedisDataException.class, () -> j.auth("wrong"));
            assertEquals("OK", j.auth("s3cret"));
            assertEquals("OK", j.set("k", "v"));
            assertEquals("OK", j.auth("default", "s3cret"));
        }
    }

    @Test
    void inlineAndPipelinedRawProtocol() throws Exception {
        try (TestServer ts = TestServer.start()) {
            String reply = exchange(ts.port(), "SET a 1\r\nINCR a\r\n*2\r\n$3\r\nGET\r\n$1\r\na\r\n");
            assertEquals("+OK\r\n:2\r\n$1\r\n2\r\n", reply);
        }
    }

    @Test
    void protocolErrorClosesTheConnectionWithAnError() throws Exception {
        try (TestServer ts = TestServer.start()) {
            String reply = exchange(ts.port(), "*1\r\n+GET\r\n");
            assertTrue(reply.startsWith("-ERR Protocol error"), reply);
        }
    }

    @Test
    void quitRepliesThenCloses() throws Exception {
        try (TestServer ts = TestServer.start()) {
            assertEquals("+OK\r\n", exchange(ts.port(), "QUIT\r\n"));
        }
    }

    @Test
    void clientKillAndIdleTimeout() throws Exception {
        try (TestServer ts = TestServer.start();
             Jedis admin = ts.client();
             Jedis victim = ts.client()) {
            victim.clientSetname("victim");
            long id = victim.clientId();
            assertEquals(1, admin.clientKill(new redis.clients.jedis.params.ClientKillParams().id(Long.toString(id))));
            assertThrows(Exception.class, victim::ping);
            assertTrue(!admin.clientList().contains("name=victim"));
        }
        try (TestServer ts = TestServer.start("--timeout", "1");
             Jedis idle = ts.client()) {
            idle.ping();
            Thread.sleep(2500);
            assertThrows(Exception.class, idle::ping, "idle clients are closed after `timeout` seconds");
        }
    }

    @Test
    void unknownCommandAndArityErrorsMatchRedis() throws Exception {
        try (TestServer ts = TestServer.start();
             Jedis j = ts.client()) {
            JedisDataException e = assertThrows(JedisDataException.class,
                    () -> j.sendCommand(() -> "FOOBAR".getBytes(), "x"));
            assertEquals("ERR unknown command 'FOOBAR', with args beginning with: 'x' ", e.getMessage());
            e = assertThrows(JedisDataException.class,
                    () -> j.sendCommand(redis.clients.jedis.Protocol.Command.GET));
            assertEquals("ERR wrong number of arguments for 'get' command", e.getMessage());
        }
    }
}
