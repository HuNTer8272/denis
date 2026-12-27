package denis;

import denis.server.Config;
import denis.server.Server;
import redis.clients.jedis.Jedis;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/** Starts an in-process Denis on a free port with its own data directory. */
final class TestServer implements AutoCloseable {
    final Server server;
    final Path dir;
    private final boolean ownsDir;

    private TestServer(Server server, Path dir, boolean ownsDir) {
        this.server = server;
        this.dir = dir;
        this.ownsDir = ownsDir;
    }

    static TestServer start(String... options) throws IOException {
        Path dir = Files.createTempDirectory("denis-test");
        return start(dir, true, options);
    }

    /** Starts on an existing data directory, e.g. to test what survives a restart. */
    static TestServer start(Path dir, boolean ownsDir, String... options) throws IOException {
        List<String> args = new ArrayList<>(List.of("--port", "0", "--bind", "127.0.0.1", "--save", "",
                "--dir", dir.toString(), "--loglevel", "warning"));
        args.addAll(List.of(options));
        Config config = Config.fromArgs(args.toArray(new String[0]));
        Server server = new Server(config);
        server.start();
        return new TestServer(server, dir, ownsDir);
    }

    int port() {
        return server.port();
    }

    Jedis client() {
        return new Jedis("127.0.0.1", port(), 10_000);
    }

    /** Stops the server but keeps its data directory. */
    void stop() {
        server.stop();
    }

    @Override
    public void close() throws IOException {
        server.stop();
        if (ownsDir) {
            deleteRecursively(dir);
        }
    }

    static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    static void await(String what, long timeoutMs, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("timed out waiting for " + what);
    }
}
