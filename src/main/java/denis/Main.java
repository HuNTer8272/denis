package denis;

import denis.server.Config;
import denis.server.Server;

/**
 * Entry point. Usage mirrors redis-server:
 *
 * <pre>
 *   java -jar denis.jar                              defaults, port 6379
 *   java -jar denis.jar denis.conf                   load a config file
 *   java -jar denis.jar --port 7000 --appendonly yes override options
 * </pre>
 */
public final class Main {
    private static final String BANNER = """

             ____             _
            |  _ \\  ___ _ __ (_)___     Denis %s (Redis %s compatible)
            | | | |/ _ \\ '_ \\| / __|    Port: %d   PID: %d
            | |_| |  __/ | | | \\__ \\    Java %s
            |____/ \\___|_| |_|_|___/

            """;

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && (args[0].equals("-v") || args[0].equals("--version"))) {
            System.out.println("Denis server v=" + Version.VERSION + " redis_compat=" + Version.REDIS_COMPAT);
            return;
        }
        if (args.length == 1 && (args[0].equals("-h") || args[0].equals("--help"))) {
            System.out.println("Usage: java -jar denis.jar [/path/to/denis.conf] [--option value ...]");
            System.out.println("Example: java -jar denis.jar --port 7000 --appendonly yes --maxmemory 100mb");
            return;
        }
        Config config;
        try {
            config = Config.fromArgs(args);
        } catch (IllegalArgumentException e) {
            System.err.println("*** FATAL CONFIG FILE ERROR ***");
            System.err.println(e.getMessage());
            System.exit(1);
            return;
        }
        Server server = new Server(config);
        System.out.printf(BANNER, Version.VERSION, Version.REDIS_COMPAT, config.port,
                ProcessHandle.current().pid(), System.getProperty("java.version"));
        try {
            server.start();
        } catch (java.io.IOException e) {
            server.log.warning("Fatal error starting the server: %s", e.getMessage());
            System.exit(1);
        }
        // Ctrl+C / SIGTERM: save and exit cleanly, like Redis does on SIGTERM
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (server.loop().isRunning()) {
                server.log.warning("Received shutdown signal, scheduling shutdown...");
                server.stop();
            }
        }, "denis-shutdown"));
        server.awaitTermination();
        System.exit(0);
    }
}
