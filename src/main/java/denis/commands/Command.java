package denis.commands;

import denis.server.Client;

/**
 * A command table entry. Arity follows Redis: a positive value is the exact argument count (command
 * name included), a negative value is a minimum. Key positions let MULTI/COMMAND INFO describe the command.
 */
public record Command(String name, int arity, int flags, int firstKey, int lastKey, int step, Handler handler) {

    @FunctionalInterface
    public interface Handler {
        void run(Client c, byte[][] argv);
    }

    /** Modifies the dataset; refused on replicas and propagated to the AOF and replicas. */
    public static final int WRITE = 1;
    /** Only reads data. */
    public static final int READONLY = 1 << 1;
    /** May grow memory; refused with OOM when over maxmemory and nothing can be evicted. */
    public static final int DENYOOM = 1 << 2;
    /** Administrative (SAVE, CONFIG, SHUTDOWN, ...). */
    public static final int ADMIN = 1 << 3;
    /** Allowed while the connection is in subscribe mode. */
    public static final int PUBSUB_OK = 1 << 4;
    /** Runs immediately inside MULTI instead of being queued (EXEC, DISCARD, MULTI, WATCH, QUIT, RESET). */
    public static final int TX_CONTROL = 1 << 5;
    /** Allowed before AUTH. */
    public static final int NO_AUTH = 1 << 6;
    /** May block the client. */
    public static final int BLOCKING = 1 << 7;
    /** O(1) or O(log n). */
    public static final int FAST = 1 << 8;
    /** Hidden from MONITOR (it would echo secrets). */
    public static final int SKIP_MONITOR = 1 << 9;

    public boolean has(int flag) {
        return (flags & flag) != 0;
    }

    public boolean arityOk(int argc) {
        return arity > 0 ? argc == arity : argc >= -arity;
    }
}
