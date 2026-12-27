package denis.server;

import denis.commands.Command;
import denis.commands.CommandError;
import denis.commands.CommandTable;
import denis.commands.ListCommands;
import denis.db.Database;
import denis.db.Entry;
import denis.db.Evictor;
import denis.persistence.Persistence;
import denis.protocol.ProtocolException;
import denis.replication.Replication;
import denis.util.ByteString;
import denis.util.Log;
import denis.util.OutBuf;

import java.io.IOException;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * The server: owns the databases and every subsystem, and implements the command pipeline
 * (lookup, arity/auth/state checks, MULTI queueing, execution, propagation, serving blocked clients).
 *
 * <p>Like Redis, Denis executes every command on one thread, the event loop. That removes all locking
 * from the data structures and makes each command atomic for free. Slow work that does not touch the
 * dataset (fsync, writing snapshot files) runs on a background I/O thread and reports back to the loop.
 */
public final class Server {
    private static final byte[] DEL = bytes("DEL");
    private static final byte[] MULTI = bytes("MULTI");
    private static final byte[] EXEC = bytes("EXEC");

    private final Config config;
    public final Log log;
    private final Database[] dbs;
    private final CommandTable commands;
    public final PubSub pubsub;
    public final Stats stats = new Stats();
    public final Persistence persistence;
    public final Replication repl;
    private final Evictor evictor;
    private final EventLoop loop;
    public final ExecutorService bio;

    final LinkedHashMap<Long, Client> clients = new LinkedHashMap<>();
    public final List<Client> monitors = new ArrayList<>();
    private final LinkedHashSet<Client> blockedClients = new LinkedHashSet<>();
    private final ArrayDeque<ReadyKey> readyKeys = new ArrayDeque<>();
    private final HashSet<ReadyKey> readySet = new HashSet<>();
    private final ArrayDeque<Client> unblockedClients = new ArrayDeque<>();

    private record ReadyKey(Database db, ByteString key) {
    }

    public final String runId;
    public final long startTime = System.currentTimeMillis();
    private long nextClientId = 1;
    private long dirty;
    private long mstime = System.currentTimeMillis();
    private boolean loading;
    private Client current;

    // propagation state for the command being executed
    private boolean inExec;
    private boolean execMultiPropagated;
    private List<byte[][]> propagationOverride;
    private boolean suppressPropagation;

    public Server(Config config) {
        this.config = config;
        this.log = new Log(config.loglevel, this::roleChar);
        byte[] id = new byte[20];
        new SecureRandom().nextBytes(id);
        this.runId = HexFormat.of().formatHex(id);
        this.dbs = new Database[config.databases];
        for (int i = 0; i < dbs.length; i++) {
            dbs[i] = new Database(i, this);
        }
        this.commands = CommandTable.create();
        this.pubsub = new PubSub(this);
        this.evictor = new Evictor(this);
        this.bio = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "denis-bio");
            t.setDaemon(true);
            return t;
        });
        this.persistence = new Persistence(this);
        this.repl = new Replication(this);
        this.loop = new EventLoop(this);
    }

    private char roleChar() {
        return repl != null && repl.isReplica() ? 'S' : 'M';
    }

    // ------------------------------------------------------------------ lifecycle

    /** Loads persisted data, binds the port and starts the event loop thread. */
    public void start() throws IOException {
        persistence.loadOnStartup();
        loop.bind(config.bind, config.port);
        log.notice("Ready to accept connections tcp on port %d", loop.port());
        if (config.replicaof != null) {
            String[] hp = config.replicaof.split(" ");
            repl.replicaOf(hp[0], Integer.parseInt(hp[1]));
        }
        loop.start();
    }

    /** Port actually bound (useful when started with port 0). */
    public int port() {
        return loop.port();
    }

    /** Stops the server from another thread, saving like SHUTDOWN does, and waits for the loop to exit. */
    public void stop() {
        if (!loop.isRunning()) {
            return;
        }
        loop.post(() -> shutdown(null));
        loop.join();
    }

    /**
     * Graceful shutdown: flush the AOF, write a final snapshot when save points are configured
     * (or when forced), then close every connection. Runs on the loop thread.
     *
     * @param save true = always save, false = never, null = save if save points are configured
     */
    public boolean shutdown(Boolean save) {
        log.warning("User requested shutdown...");
        repl.shutdown();
        if (!persistence.prepareShutdown(save)) {
            return false;
        }
        for (Client c : new ArrayList<>(clients.values())) {
            loop.writeNow(c);
            freeClient(c);
        }
        loop.stopRunning();
        bio.shutdown();
        try {
            bio.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        log.warning("Denis is now ready to exit, bye bye...");
        return true;
    }

    public void awaitTermination() {
        loop.join();
    }

    // ------------------------------------------------------------------ accessors

    public Config config() {
        return config;
    }

    public Database[] databases() {
        return dbs;
    }

    public CommandTable commands() {
        return commands;
    }

    public EventLoop loop() {
        return loop;
    }

    public Evictor evictor() {
        return evictor;
    }

    /** Current time in unix ms, cached once per command so a command sees a single consistent instant. */
    public long now() {
        return mstime;
    }

    public void updateClock() {
        mstime = System.currentTimeMillis();
    }

    public long dirty() {
        return dirty;
    }

    public void incrDirty() {
        dirty++;
    }

    public void subtractDirty(long n) {
        dirty = Math.max(0, dirty - n);
    }

    public boolean isLoading() {
        return loading;
    }

    public void setLoading(boolean loading) {
        this.loading = loading;
    }

    public boolean isReplica() {
        return repl.isReplica();
    }

    /** True while executing a command that arrived on the link from our master. */
    public boolean isExecutingMasterStream() {
        return current != null && current.is(Client.FLAG_MASTER);
    }

    public boolean usesLfu() {
        return config.maxmemoryPolicy.endsWith("-lfu");
    }

    public boolean isInExec() {
        return inExec;
    }

    public Client currentClient() {
        return current;
    }

    public long usedMemory() {
        long sum = 0;
        for (Database db : dbs) {
            sum += db.memory();
        }
        return sum;
    }

    public int clientCount() {
        return clients.size();
    }

    public Iterable<Client> clients() {
        return clients.values();
    }

    public Client client(long id) {
        return clients.get(id);
    }

    public int blockedClientCount() {
        return blockedClients.size();
    }

    // ------------------------------------------------------------------ clients

    Client createClient(SocketChannel ch, String addr, String laddr) {
        Client c = new Client(nextClientId++, this, ch, addr, laddr);
        clients.put(c.id, c);
        stats.totalConnections++;
        return c;
    }

    /** A client with no socket, used to replay the AOF and to execute the master's stream on a replica. */
    public Client createFakeClient(int flags) {
        Client c = new Client(nextClientId++, this, null, "", "");
        c.flags = flags;
        c.authenticated = true;
        c.muted = true;
        return c;
    }

    public void freeClient(Client c) {
        if (c.closed) {
            return;
        }
        c.closed = true;
        unwatchAll(c);
        pubsub.unsubscribeAll(c, false);
        if (c.blocked != null) {
            unblock(c);
        }
        monitors.remove(c);
        if (c.is(Client.FLAG_REPLICA)) {
            repl.replicaDisconnected(c);
        }
        if (c.is(Client.FLAG_MASTER)) {
            repl.masterClientFreed(c);
        }
        clients.remove(c.id);
        loop.closeChannel(c);
    }

    // ------------------------------------------------------------------ command pipeline

    /** Parses and executes every complete command buffered for this client. */
    public void processInput(Client c) {
        while (!c.closed && c.blocked == null && !c.closeAfterReply) {
            byte[][] argv;
            try {
                argv = c.reader.next();
            } catch (ProtocolException e) {
                log.verbose("Protocol error from client %s: %s", c.addr, e.getMessage());
                c.error("ERR Protocol error: " + e.getMessage());
                c.closeAfterReply = true;
                break;
            }
            if (argv == null) {
                break;
            }
            if (argv.length == 0) {
                continue;
            }
            processCommand(c, argv);
            if (c.is(Client.FLAG_MASTER)) {
                repl.masterCommandApplied(argv, c.reader.lastCommandBytes());
            }
        }
    }

    /** Validates a command and either queues it (inside MULTI) or executes it. */
    public void processCommand(Client c, byte[][] argv) {
        String name = new String(argv[0], StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
        Command cmd = commands.get(name);
        c.lastCommand = name;
        c.lastInteraction = mstime;
        if (cmd == null) {
            flagTransactionError(c);
            c.error(unknownCommandError(argv));
            return;
        }
        if (!cmd.arityOk(argv.length)) {
            flagTransactionError(c);
            c.error("ERR wrong number of arguments for '" + cmd.name() + "' command");
            return;
        }
        if (!c.authenticated && !cmd.has(Command.NO_AUTH)) {
            flagTransactionError(c);
            c.error("NOAUTH Authentication required.");
            return;
        }
        if (c.isSubscribed() && !cmd.has(Command.PUBSUB_OK)) {
            c.error("ERR Can't execute '" + cmd.name()
                    + "': only (P|S)SUBSCRIBE / (P|S)UNSUBSCRIBE / PING / QUIT / RESET are allowed in this context");
            return;
        }
        if (cmd.has(Command.WRITE) && repl.isReplica() && !c.is(Client.FLAG_MASTER) && !c.is(Client.FLAG_FAKE)) {
            flagTransactionError(c);
            c.error("READONLY You can't write against a read only replica.");
            return;
        }
        if (config.maxmemory > 0 && cmd.has(Command.DENYOOM) && !loading && !repl.isReplica()
                && !evictor.freeMemoryIfNeeded()) {
            flagTransactionError(c);
            c.error("OOM command not allowed when used memory > 'maxmemory'.");
            return;
        }
        if (c.inMulti && !cmd.has(Command.TX_CONTROL)) {
            c.queued.add(new Client.QueuedCommand(cmd, argv));
            c.simple("QUEUED");
            return;
        }
        call(c, cmd, argv);
        if (!readyKeys.isEmpty()) {
            serveBlockedClients();
        }
    }

    private static void flagTransactionError(Client c) {
        if (c.inMulti) {
            c.multiError = true;
        }
    }

    private static String unknownCommandError(byte[][] argv) {
        StringBuilder sb = new StringBuilder("ERR unknown command '")
                .append(new String(argv[0], StandardCharsets.UTF_8)).append("', with args beginning with: ");
        for (int i = 1; i < argv.length && sb.length() < 256; i++) {
            sb.append('\'').append(new String(argv[i], StandardCharsets.UTF_8)).append("' ");
        }
        return sb.toString();
    }

    /** Executes a command and propagates its effect to the AOF and to replicas. */
    public void call(Client c, Command cmd, byte[][] argv) {
        updateClock();
        if (!monitors.isEmpty() && !cmd.has(Command.SKIP_MONITOR) && !loading) {
            feedMonitors(c, argv);
        }
        Client prevCurrent = current;
        List<byte[][]> prevOverride = propagationOverride;
        boolean prevSuppress = suppressPropagation;
        current = c;
        propagationOverride = null;
        suppressPropagation = false;
        int dbId = c.db.id;
        long dirtyBefore = dirty;
        try {
            cmd.handler().run(c, argv);
        } catch (CommandError e) {
            c.error(e.getMessage());
        } catch (RuntimeException e) {
            log.warning("Internal error executing '%s': %s", cmd.name(), e);
            c.error("ERR internal error: " + e);
        }
        stats.totalCommands++;
        if (cmd.has(Command.WRITE) && dirty != dirtyBefore && !suppressPropagation) {
            if (propagationOverride != null) {
                for (byte[][] p : propagationOverride) {
                    propagate(dbId, p);
                }
            } else {
                propagate(dbId, argv);
            }
        }
        current = prevCurrent;
        propagationOverride = prevOverride;
        suppressPropagation = prevSuppress;
    }

    /** Runs a transaction's queued commands back to back; nothing else can run in between. */
    public void exec(Client c) {
        if (!c.inMulti) {
            c.error("ERR EXEC without MULTI");
            return;
        }
        if (c.multiError) {
            discardTransaction(c);
            c.error("EXECABORT Transaction discarded because of previous errors.");
            return;
        }
        if (c.dirtyCas) {
            discardTransaction(c);
            c.nullArray();
            return;
        }
        List<Client.QueuedCommand> queue = new ArrayList<>(c.queued);
        discardTransaction(c);
        c.array(queue.size());
        inExec = true;
        execMultiPropagated = false;
        try {
            for (Client.QueuedCommand q : queue) {
                call(c, q.cmd(), q.argv());
            }
        } finally {
            if (execMultiPropagated) {
                feed(-1, new byte[][]{EXEC});
            }
            inExec = false;
            execMultiPropagated = false;
        }
    }

    public void discardTransaction(Client c) {
        c.inMulti = false;
        c.multiError = false;
        c.queued.clear();
        unwatchAll(c);
    }

    public void watch(Client c, ByteString key) {
        for (Client.WatchedKey w : c.watched) {
            if (w.db() == c.db && w.key().equals(key)) {
                return;
            }
        }
        c.watched.add(new Client.WatchedKey(c.db, key));
        c.db.watchedKeys.computeIfAbsent(key, k -> new ArrayList<>()).add(c);
    }

    public void unwatchAll(Client c) {
        for (Client.WatchedKey w : c.watched) {
            List<Client> watchers = w.db().watchedKeys.get(w.key());
            if (watchers != null) {
                watchers.remove(c);
                if (watchers.isEmpty()) {
                    w.db().watchedKeys.remove(w.key());
                }
            }
        }
        c.watched.clear();
        c.dirtyCas = false;
    }

    private void feedMonitors(Client c, byte[][] argv) {
        StringBuilder sb = new StringBuilder();
        long now = System.currentTimeMillis();
        sb.append(now / 1000).append('.').append(String.format("%06d", (now % 1000) * 1000))
                .append(" [").append(c.db.id).append(' ')
                .append(c.channel == null ? (c.is(Client.FLAG_MASTER) ? "master" : "aof") : c.addr).append(']');
        for (byte[] a : argv) {
            sb.append(" \"");
            for (byte b : a) {
                int ch = b & 0xFF;
                if (ch == '"' || ch == '\\') {
                    sb.append('\\').append((char) ch);
                } else if (ch < 32 || ch > 126) {
                    sb.append(String.format("\\x%02x", ch));
                } else {
                    sb.append((char) ch);
                }
            }
            sb.append('"');
        }
        String line = sb.toString();
        for (Client m : monitors) {
            if (m != c) {
                m.simple(line);
            }
        }
    }

    // ------------------------------------------------------------------ propagation

    /** Replaces what gets propagated for the current command (e.g. EXPIRE becomes PEXPIREAT). */
    public void alsoPropagateInstead(byte[]... argv) {
        if (propagationOverride == null) {
            propagationOverride = new ArrayList<>(2);
        }
        propagationOverride.add(argv);
    }

    /** The current command changed data but must not be propagated as-is (its handler propagated itself). */
    public void preventPropagation() {
        suppressPropagation = true;
    }

    /** Sends a write to the AOF and to replicas, wrapping transactions in MULTI/EXEC. */
    public void propagate(int dbId, byte[][] argv) {
        if (loading) {
            return;
        }
        if (inExec && !execMultiPropagated) {
            execMultiPropagated = true;
            feed(-1, new byte[][]{MULTI});
        }
        feed(dbId, argv);
    }

    private void feed(int dbId, byte[][] argv) {
        persistence.feedAof(dbId, argv);
        // On a replica the master's raw stream is proxied to sub-replicas separately, byte for byte.
        if (current == null || !current.is(Client.FLAG_MASTER)) {
            repl.feed(dbId, argv);
        }
    }

    public void onKeyExpired(Database db, ByteString key) {
        stats.expiredKeys++;
        dirty++;
        propagate(db.id, new byte[][]{DEL, key.bytes()});
    }

    public void onKeyEvicted(Database db, ByteString key) {
        stats.evictedKeys++;
        dirty++;
        propagate(db.id, new byte[][]{DEL, key.bytes()});
    }

    // ------------------------------------------------------------------ blocking

    public void block(Client c, BlockState state) {
        c.blocked = state;
        blockedClients.add(c);
        if (state.type == BlockState.Type.LIST) {
            for (ByteString key : state.keys) {
                state.db.blockingKeys.computeIfAbsent(key, k -> new ArrayDeque<>()).add(c);
            }
        }
    }

    public void unblock(Client c) {
        BlockState state = c.blocked;
        if (state == null) {
            return;
        }
        if (state.type == BlockState.Type.LIST) {
            for (ByteString key : state.keys) {
                ArrayDeque<Client> q = state.db.blockingKeys.get(key);
                if (q != null) {
                    q.remove(c);
                    if (q.isEmpty()) {
                        state.db.blockingKeys.remove(key);
                    }
                }
            }
        }
        blockedClients.remove(c);
        c.blocked = null;
        if (!c.closed) {
            unblockedClients.add(c);
        }
    }

    public void markKeyReady(Database db, ByteString key) {
        ReadyKey rk = new ReadyKey(db, key);
        if (readySet.add(rk)) {
            readyKeys.add(rk);
        }
    }

    /** Hands elements pushed to watched lists to the clients blocked on them, oldest first. */
    private void serveBlockedClients() {
        while (!readyKeys.isEmpty()) {
            ReadyKey rk = readyKeys.poll();
            readySet.remove(rk);
            ArrayDeque<Client> waiting = rk.db.blockingKeys.get(rk.key);
            if (waiting == null) {
                continue;
            }
            for (Client bc : new ArrayList<>(waiting)) {
                Entry e = rk.db.lookup(rk.key);
                if (e == null) {
                    break;
                }
                if (!ListCommands.serveBlocked(bc, rk.db, e)) {
                    break;
                }
                unblock(bc);
            }
        }
    }

    /** Replies to blocked clients whose timeout passed and returns the next deadline (0 = none). */
    long checkBlockedTimeouts() {
        if (blockedClients.isEmpty()) {
            return 0;
        }
        long now = System.currentTimeMillis();
        long next = 0;
        for (Iterator<Client> it = new ArrayList<>(blockedClients).iterator(); it.hasNext(); ) {
            Client c = it.next();
            BlockState s = c.blocked;
            if (s == null || s.timeoutAt == 0) {
                continue;
            }
            if (now >= s.timeoutAt) {
                if (s.type == BlockState.Type.WAIT) {
                    c.integer(repl.countAcked(s.waitOffset));
                } else if (s.moveTarget != null) {
                    c.nullBulk();
                } else {
                    c.nullArray();
                }
                unblock(c);
            } else if (next == 0 || s.timeoutAt < next) {
                next = s.timeoutAt;
            }
        }
        return next;
    }

    /** Unblocks WAIT callers once enough replicas have acknowledged their offset. */
    public void checkWaitingClients() {
        for (Client c : new ArrayList<>(blockedClients)) {
            BlockState s = c.blocked;
            if (s != null && s.type == BlockState.Type.WAIT) {
                int acked = repl.countAcked(s.waitOffset);
                if (acked >= s.waitReplicas) {
                    c.integer(acked);
                    unblock(c);
                }
            }
        }
    }

    /** Resumes reading the pipelined input of clients that were just unblocked. */
    void processUnblockedClients() {
        while (!unblockedClients.isEmpty()) {
            Client c = unblockedClients.poll();
            if (!c.closed && c.blocked == null) {
                processInput(c);
            }
        }
    }

    // ------------------------------------------------------------------ cron

    /** Periodic housekeeping, run {@code hz} times per second on the loop thread. */
    void cron() {
        updateClock();
        if (!repl.isReplica()) {
            activeExpireCycle();
        }
        persistence.cron();
        repl.cron();
        if (config.timeout > 0) {
            closeIdleClients();
        }
        stats.sample(mstime);
    }

    /**
     * Samples keys with a TTL and deletes expired ones, repeating while more than 25% of a sample was
     * expired, within a small time budget. Together with lazy expiry on access this keeps memory from
     * filling up with dead keys that nobody reads.
     */
    private void activeExpireCycle() {
        long deadline = System.nanoTime() + 25_000_000L / Math.max(1, config.hz / 10);
        for (Database db : dbs) {
            if (db.expiresCount() == 0) {
                continue;
            }
            int expired;
            do {
                expired = db.activeExpireRound(20);
            } while (expired > 5 && System.nanoTime() < deadline);
        }
    }

    private void closeIdleClients() {
        long limit = config.timeout * 1000L;
        long now = System.currentTimeMillis();
        for (Client c : new ArrayList<>(clients.values())) {
            if (c.is(Client.FLAG_REPLICA) || c.is(Client.FLAG_MASTER) || c.blocked != null || c.isSubscribed()) {
                continue;
            }
            if (now - c.lastInteraction > limit) {
                log.verbose("Closing idle client %s", c.addr);
                freeClient(c);
            }
        }
    }

    /** Work done right before the loop waits for I/O: unblocked clients, AOF flush, replication acks. */
    void beforeSleep() {
        processUnblockedClients();
        repl.beforeSleep();
        persistence.flushAof(false);
    }

    /** Encodes a command into RESP, used where a whole encoded buffer is needed. */
    public static OutBuf encode(byte[][] argv) {
        return new OutBuf(64).command(argv);
    }

    public static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
