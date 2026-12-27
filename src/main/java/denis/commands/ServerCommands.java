package denis.commands;

import denis.Version;
import denis.db.Database;
import denis.server.Client;
import denis.server.Server;
import denis.util.Log;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static denis.commands.Command.ADMIN;
import static denis.commands.Command.FAST;
import static denis.commands.Command.NO_AUTH;
import static denis.commands.Command.PUBSUB_OK;
import static denis.commands.Command.READONLY;
import static denis.commands.Command.SKIP_MONITOR;
import static denis.commands.Command.TX_CONTROL;
import static denis.commands.Command.WRITE;
import static denis.commands.Util.is;
import static denis.commands.Util.parseLong;

/** Connection and server administration: PING, AUTH, SELECT, INFO, CONFIG, CLIENT, persistence triggers, ... */
final class ServerCommands {
    private ServerCommands() {
    }

    static void register(CommandTable t) {
        t.add("ping", -1, PUBSUB_OK | FAST, 0, 0, 0, ServerCommands::ping);
        t.add("echo", 2, FAST, 0, 0, 0, (c, a) -> c.bulk(a[1]));
        t.add("quit", -1, TX_CONTROL | PUBSUB_OK | NO_AUTH, 0, 0, 0, (c, a) -> {
            c.ok();
            c.closeAfterReply = true;
        });
        t.add("reset", 1, TX_CONTROL | PUBSUB_OK | NO_AUTH, 0, 0, 0, ServerCommands::reset);
        t.add("auth", -2, NO_AUTH | SKIP_MONITOR | FAST, 0, 0, 0, ServerCommands::auth);
        t.add("hello", -1, NO_AUTH | SKIP_MONITOR | FAST, 0, 0, 0, ServerCommands::hello);
        t.add("select", 2, FAST, 0, 0, 0, ServerCommands::select);
        t.add("dbsize", 1, READONLY | FAST, 0, 0, 0, (c, a) -> c.integer(c.db.size()));
        t.add("flushdb", -1, WRITE, 0, 0, 0, (c, a) -> flush(c, a, false));
        t.add("flushall", -1, WRITE, 0, 0, 0, (c, a) -> flush(c, a, true));
        t.add("info", -1, 0, 0, 0, 0, ServerCommands::info);
        t.add("config", -2, ADMIN, 0, 0, 0, ServerCommands::config);
        t.add("client", -2, 0, 0, 0, 0, ServerCommands::client);
        t.add("command", -1, 0, 0, 0, 0, ServerCommands::command);
        t.add("time", 1, FAST, 0, 0, 0, (c, a) -> {
            long micros = System.currentTimeMillis() * 1000 + (System.nanoTime() / 1000) % 1000;
            c.array(2);
            c.bulk(Long.toString(micros / 1_000_000));
            c.bulk(Long.toString(micros % 1_000_000));
        });
        t.add("lastsave", 1, FAST, 0, 0, 0, (c, a) -> c.integer(c.server.persistence.lastSave() / 1000));
        t.add("save", 1, ADMIN, 0, 0, 0, (c, a) -> {
            if (c.server.persistence.bgsaveInProgress()) {
                throw new CommandError("ERR Background save already in progress");
            }
            if (!c.server.persistence.saveNow()) {
                throw new CommandError("ERR Failed to save, check the server log");
            }
            c.ok();
        });
        t.add("bgsave", -1, ADMIN, 0, 0, 0, (c, a) -> {
            if (c.server.persistence.bgsaveInProgress()) {
                throw new CommandError("ERR Background save already in progress");
            }
            c.server.persistence.bgsave();
            c.simple("Background saving started");
        });
        t.add("bgrewriteaof", 1, ADMIN, 0, 0, 0, (c, a) -> {
            if (c.server.persistence.rewriteInProgress()) {
                throw new CommandError("ERR Background append only file rewriting already in progress");
            }
            c.server.persistence.rewriteAof();
            c.simple("Background append only file rewriting started");
        });
        t.add("shutdown", -1, ADMIN | NO_AUTH, 0, 0, 0, ServerCommands::shutdown);
        t.add("monitor", 1, ADMIN, 0, 0, 0, (c, a) -> {
            if (!c.is(Client.FLAG_MONITOR)) {
                c.flags |= Client.FLAG_MONITOR;
                c.server.monitors.add(c);
            }
            c.ok();
        });
        t.add("debug", -2, ADMIN, 0, 0, 0, ServerCommands::debug);
        t.add("lolwut", -1, READONLY | FAST, 0, 0, 0, (c, a) ->
                c.bulk("Denis ver. " + Version.VERSION + " -- a Redis-compatible server written in Java.\n"));
    }

    private static void ping(Client c, byte[][] a) {
        if (a.length > 2) {
            throw new CommandError("ERR wrong number of arguments for 'ping' command");
        }
        if (c.isSubscribed()) {
            c.array(2);
            c.bulk("pong");
            c.bulk(a.length == 2 ? a[1] : new byte[0]);
        } else if (a.length == 2) {
            c.bulk(a[1]);
        } else {
            c.simple("PONG");
        }
    }

    private static void reset(Client c, byte[][] a) {
        c.server.discardTransaction(c);
        c.server.unwatchAll(c);
        c.server.pubsub.unsubscribeAllChannels(c, false);
        c.server.pubsub.unsubscribeAllPatterns(c, false);
        c.server.monitors.remove(c);
        c.flags &= ~Client.FLAG_MONITOR;
        c.db = c.server.databases()[0];
        c.name = null;
        c.authenticated = c.server.config().requirepass == null;
        c.simple("RESET");
    }

    private static void auth(Client c, byte[][] a) {
        if (a.length > 3) {
            throw CommandError.SYNTAX;
        }
        authenticate(c, a.length == 3 ? a[1] : null, a[a.length - 1]);
        c.ok();
    }

    /** Checks the password (and the only user, "default"); throws WRONGPASS on a mismatch. */
    private static void authenticate(Client c, byte[] user, byte[] password) {
        String pass = c.server.config().requirepass;
        if (pass == null) {
            throw new CommandError("ERR AUTH <password> called without any password configured for the default user. "
                    + "Are you sure your configuration is correct?");
        }
        boolean userOk = user == null || is(user, "default");
        if (userOk && pass.equals(new String(password, java.nio.charset.StandardCharsets.UTF_8))) {
            c.authenticated = true;
        } else {
            throw new CommandError("WRONGPASS invalid username-password pair or user is disabled.");
        }
    }

    /** HELLO [protover [AUTH user pass] [SETNAME name]] (RESP2 only). */
    private static void hello(Client c, byte[][] a) {
        int i = 1;
        if (a.length > 1) {
            long ver;
            try {
                ver = parseLong(a[1]);
            } catch (CommandError e) {
                throw new CommandError("ERR Protocol version is not an integer or out of range");
            }
            if (ver != 2) {
                throw new CommandError("NOPROTO unsupported protocol version");
            }
            i = 2;
        }
        for (; i < a.length; i++) {
            if (is(a[i], "auth") && i + 2 < a.length) {
                authenticate(c, a[i + 1], a[i + 2]);
                i += 2;
            } else if (is(a[i], "setname") && i + 1 < a.length) {
                c.name = new String(a[++i], java.nio.charset.StandardCharsets.UTF_8);
            } else {
                throw CommandError.SYNTAX;
            }
        }
        if (!c.authenticated) {
            throw new CommandError("NOAUTH HELLO must be called with the client already authenticated, "
                    + "otherwise the HELLO <proto> AUTH <user> <pass> option can be used to authenticate the client "
                    + "and select the RESP protocol version at the same time");
        }
        c.array(14);
        c.bulk("server");
        c.bulk("denis");
        c.bulk("version");
        c.bulk(Version.REDIS_COMPAT);
        c.bulk("proto");
        c.integer(2);
        c.bulk("id");
        c.integer(c.id);
        c.bulk("mode");
        c.bulk("standalone");
        c.bulk("role");
        c.bulk(c.server.isReplica() ? "replica" : "master");
        c.bulk("modules");
        c.array(0);
    }

    private static void select(Client c, byte[][] a) {
        long idx;
        try {
            idx = parseLong(a[1]);
        } catch (CommandError e) {
            throw new CommandError("ERR invalid DB index");
        }
        if (idx < 0 || idx >= c.server.databases().length) {
            throw new CommandError("ERR DB index is out of range");
        }
        c.db = c.server.databases()[(int) idx];
        c.ok();
    }

    private static void flush(Client c, byte[][] a, boolean all) {
        if (a.length > 2 || (a.length == 2 && !is(a[1], "async") && !is(a[1], "sync"))) {
            throw CommandError.SYNTAX;
        }
        Database[] targets = all ? c.server.databases() : new Database[]{c.db};
        for (Database db : targets) {
            db.flush();
        }
        c.server.incrDirty();
        c.server.evictor().clearPool();
        c.ok();
    }

    // ------------------------------------------------------------------ INFO

    private static void info(Client c, byte[][] a) {
        Set<String> sections = new LinkedHashSet<>();
        for (int i = 1; i < a.length; i++) {
            sections.add(Util.lower(a[i]));
        }
        boolean all = sections.isEmpty() || sections.contains("all") || sections.contains("everything")
                || sections.contains("default");
        StringBuilder sb = new StringBuilder();
        Server s = c.server;
        if (all || sections.contains("server")) {
            long uptime = (System.currentTimeMillis() - s.startTime) / 1000;
            section(sb, "Server");
            line(sb, "redis_version", Version.REDIS_COMPAT);
            line(sb, "denis_version", Version.VERSION);
            line(sb, "redis_mode", "standalone");
            line(sb, "os", System.getProperty("os.name") + " " + System.getProperty("os.version") + " "
                    + System.getProperty("os.arch"));
            line(sb, "java_version", System.getProperty("java.version"));
            line(sb, "multiplexing_api", "java.nio");
            line(sb, "process_id", ProcessHandle.current().pid());
            line(sb, "run_id", s.runId);
            line(sb, "tcp_port", s.port());
            line(sb, "server_time_usec", System.currentTimeMillis() * 1000);
            line(sb, "uptime_in_seconds", uptime);
            line(sb, "uptime_in_days", uptime / 86400);
            line(sb, "hz", s.config().hz);
            line(sb, "executable", "denis");
            line(sb, "config_file", s.config().configFile == null ? "" : s.config().configFile);
        }
        if (all || sections.contains("clients")) {
            section(sb, "Clients");
            line(sb, "connected_clients", s.clientCount());
            line(sb, "maxclients", s.config().maxclients);
            line(sb, "blocked_clients", s.blockedClientCount());
            line(sb, "pubsub_clients", countSubscribers(s));
        }
        if (all || sections.contains("memory")) {
            Runtime rt = Runtime.getRuntime();
            long used = s.usedMemory();
            section(sb, "Memory");
            line(sb, "used_memory", used);
            line(sb, "used_memory_human", human(used));
            line(sb, "used_memory_dataset", used);
            line(sb, "jvm_heap_used", rt.totalMemory() - rt.freeMemory());
            line(sb, "jvm_heap_used_human", human(rt.totalMemory() - rt.freeMemory()));
            line(sb, "jvm_heap_max", rt.maxMemory());
            line(sb, "maxmemory", s.config().maxmemory);
            line(sb, "maxmemory_human", human(s.config().maxmemory));
            line(sb, "maxmemory_policy", s.config().maxmemoryPolicy);
            line(sb, "mem_allocator", "jvm");
        }
        if (all || sections.contains("persistence")) {
            section(sb, "Persistence");
            s.persistence.info(sb);
        }
        if (all || sections.contains("stats")) {
            section(sb, "Stats");
            line(sb, "total_connections_received", s.stats.totalConnections);
            line(sb, "total_commands_processed", s.stats.totalCommands);
            line(sb, "instantaneous_ops_per_sec", s.stats.instantaneousOps());
            line(sb, "total_net_input_bytes", s.stats.netInputBytes);
            line(sb, "total_net_output_bytes", s.stats.netOutputBytes);
            line(sb, "rejected_connections", s.stats.rejectedConnections);
            line(sb, "sync_full", s.stats.syncFull);
            line(sb, "sync_partial_ok", s.stats.syncPartialOk);
            line(sb, "sync_partial_err", s.stats.syncPartialErr);
            line(sb, "expired_keys", s.stats.expiredKeys);
            line(sb, "evicted_keys", s.stats.evictedKeys);
            line(sb, "keyspace_hits", s.stats.keyspaceHits);
            line(sb, "keyspace_misses", s.stats.keyspaceMisses);
            line(sb, "pubsub_channels", s.pubsub.channelCount());
            line(sb, "pubsub_patterns", s.pubsub.patternCount());
            line(sb, "total_published_messages", s.stats.pubsubMessages);
        }
        if (all || sections.contains("replication")) {
            section(sb, "Replication");
            s.repl.info(sb);
        }
        if (all || sections.contains("cpu")) {
            section(sb, "CPU");
            var os = ManagementFactory.getOperatingSystemMXBean();
            double load = os.getSystemLoadAverage();
            line(sb, "available_processors", os.getAvailableProcessors());
            line(sb, "system_load_average", load < 0 ? "n/a" : String.format(Locale.ROOT, "%.2f", load));
        }
        if (all || sections.contains("keyspace")) {
            section(sb, "Keyspace");
            for (Database db : s.databases()) {
                if (db.size() > 0) {
                    line(sb, "db" + db.id, "keys=" + db.size() + ",expires=" + db.expiresCount()
                            + ",avg_ttl=" + db.avgTtl());
                }
            }
        }
        c.bulk(sb.toString());
    }

    private static int countSubscribers(Server s) {
        int n = 0;
        for (Client c : s.clients()) {
            if (c.isSubscribed()) {
                n++;
            }
        }
        return n;
    }

    private static void section(StringBuilder sb, String name) {
        if (!sb.isEmpty()) {
            sb.append("\r\n");
        }
        sb.append("# ").append(name).append("\r\n");
    }

    static void line(StringBuilder sb, String key, Object value) {
        sb.append(key).append(':').append(value).append("\r\n");
    }

    static String human(long bytes) {
        if (bytes < 1024) {
            return bytes + "B";
        }
        String[] units = {"K", "M", "G", "T"};
        double v = bytes;
        int u = -1;
        while (v >= 1024 && u < units.length - 1) {
            v /= 1024;
            u++;
        }
        return String.format(Locale.ROOT, "%.2f%s", v, units[u]);
    }

    // ------------------------------------------------------------------ CONFIG

    private static void config(Client c, byte[][] a) {
        String sub = Util.lower(a[1]);
        Server s = c.server;
        switch (sub) {
            case "get" -> {
                if (a.length < 3) {
                    throw new CommandError("ERR wrong number of arguments for 'config|get' command");
                }
                List<String[]> out = new ArrayList<>();
                Set<String> seen = new LinkedHashSet<>();
                for (int i = 2; i < a.length; i++) {
                    for (String[] kv : s.config().matching(new String(a[i], java.nio.charset.StandardCharsets.UTF_8))) {
                        if (seen.add(kv[0])) {
                            out.add(kv);
                        }
                    }
                }
                c.array(out.size() * 2);
                for (String[] kv : out) {
                    c.bulk(kv[0]);
                    c.bulk(kv[1]);
                }
            }
            case "set" -> {
                if (a.length < 4 || a.length % 2 != 0) {
                    throw new CommandError("ERR wrong number of arguments for 'config|set' command");
                }
                for (int i = 2; i < a.length; i += 2) {
                    String name = Util.lower(a[i]);
                    String value = new String(a[i + 1], java.nio.charset.StandardCharsets.UTF_8);
                    boolean wasAof = s.config().appendonly;
                    try {
                        s.config().setAtRuntime(name, value);
                    } catch (IllegalArgumentException e) {
                        throw new CommandError("ERR CONFIG SET failed (possibly related to argument '" + name
                                + "') - " + e.getMessage());
                    }
                    applyConfigChange(s, name, wasAof);
                }
                c.ok();
            }
            case "resetstat" -> {
                s.stats.reset();
                c.ok();
            }
            case "rewrite" -> {
                if (s.config().configFile == null) {
                    throw new CommandError("ERR The server is running without a config file");
                }
                throw new CommandError("ERR CONFIG REWRITE is not supported by Denis");
            }
            default -> throw new CommandError("ERR unknown subcommand '" + sub + "'. Try CONFIG HELP.");
        }
    }

    private static void applyConfigChange(Server s, String name, boolean wasAof) {
        switch (name) {
            case "appendonly" -> {
                if (s.config().appendonly && !wasAof) {
                    s.persistence.startAof();
                } else if (!s.config().appendonly && wasAof) {
                    s.persistence.stopAof();
                }
            }
            case "maxmemory" -> s.evictor().freeMemoryIfNeeded();
            case "loglevel" -> s.log.setLevel(s.config().loglevel);
            case "maxmemory-policy" -> s.evictor().clearPool();
            default -> {
            }
        }
    }

    // ------------------------------------------------------------------ CLIENT

    private static void client(Client c, byte[][] a) {
        String sub = Util.lower(a[1]);
        switch (sub) {
            case "id" -> c.integer(c.id);
            case "getname" -> c.bulkOrNull(c.name == null ? null : Util.b(c.name));
            case "setname" -> {
                if (a.length != 3) {
                    throw CommandError.SYNTAX;
                }
                String name = new String(a[2], java.nio.charset.StandardCharsets.UTF_8);
                if (name.chars().anyMatch(ch -> ch <= ' ' || ch > '~')) {
                    throw new CommandError("ERR Client names cannot contain spaces, newlines or special characters.");
                }
                c.name = name.isEmpty() ? null : name;
                c.ok();
            }
            case "setinfo" -> {
                if (a.length != 4) {
                    throw CommandError.SYNTAX;
                }
                String attr = Util.lower(a[2]);
                String value = new String(a[3], java.nio.charset.StandardCharsets.UTF_8);
                if (attr.equals("lib-name")) {
                    c.libName = value;
                } else if (attr.equals("lib-ver")) {
                    c.libVer = value;
                } else {
                    throw new CommandError("ERR Unrecognized option '" + attr + "'");
                }
                c.ok();
            }
            case "info" -> c.bulk(c.describe() + "\n");
            case "list" -> {
                StringBuilder sb = new StringBuilder();
                List<Client> all = new ArrayList<>();
                for (Client other : c.server.clients()) {
                    all.add(other);
                }
                all.sort(Comparator.comparingLong(x -> x.id));
                for (Client other : all) {
                    sb.append(other.describe()).append('\n');
                }
                c.bulk(sb.toString());
            }
            case "kill" -> clientKill(c, a);
            case "no-evict", "no-touch" -> c.ok();
            default -> throw new CommandError("ERR unknown subcommand '" + sub + "'. Try CLIENT HELP.");
        }
    }

    private static void clientKill(Client c, byte[][] a) {
        if (a.length == 3) {
            // legacy form: CLIENT KILL addr:port
            String addr = new String(a[2], java.nio.charset.StandardCharsets.UTF_8);
            for (Client other : new ArrayList<Client>(toList(c.server.clients()))) {
                if (other.addr.equals(addr)) {
                    kill(c, other);
                    c.ok();
                    return;
                }
            }
            throw new CommandError("ERR No such client");
        }
        if ((a.length - 2) % 2 != 0) {
            throw CommandError.SYNTAX;
        }
        int killed = 0;
        for (Client other : toList(c.server.clients())) {
            boolean match = true;
            for (int i = 2; i < a.length; i += 2) {
                String filter = Util.lower(a[i]);
                String value = new String(a[i + 1], java.nio.charset.StandardCharsets.UTF_8);
                switch (filter) {
                    case "id" -> match &= Long.toString(other.id).equals(value);
                    case "addr" -> match &= other.addr.equals(value);
                    case "laddr" -> match &= other.laddr.equals(value);
                    case "skipme" -> match &= !(value.equalsIgnoreCase("yes") && other == c);
                    default -> throw CommandError.SYNTAX;
                }
            }
            if (match) {
                kill(c, other);
                killed++;
            }
        }
        c.integer(killed);
    }

    private static List<Client> toList(Iterable<Client> it) {
        List<Client> out = new ArrayList<>();
        it.forEach(out::add);
        return out;
    }

    private static void kill(Client self, Client target) {
        if (target == self) {
            target.closeAfterReply = true;
        } else {
            self.server.freeClient(target);
        }
    }

    // ------------------------------------------------------------------ COMMAND

    private static void command(Client c, byte[][] a) {
        if (a.length == 1) {
            List<Command> all = new ArrayList<>(c.server.commands().all());
            c.array(all.size());
            for (Command cmd : all) {
                commandInfo(c, cmd);
            }
            return;
        }
        String sub = Util.lower(a[1]);
        switch (sub) {
            case "count" -> c.integer(c.server.commands().size());
            case "info" -> {
                c.array(a.length - 2);
                for (int i = 2; i < a.length; i++) {
                    Command cmd = c.server.commands().get(Util.lower(a[i]));
                    if (cmd == null) {
                        c.nullArray();
                    } else {
                        commandInfo(c, cmd);
                    }
                }
            }
            case "docs" -> c.array(0);
            case "list" -> {
                List<Command> all = new ArrayList<>(c.server.commands().all());
                c.array(all.size());
                for (Command cmd : all) {
                    c.bulk(cmd.name());
                }
            }
            default -> throw new CommandError("ERR unknown subcommand '" + sub + "'. Try COMMAND HELP.");
        }
    }

    private static void commandInfo(Client c, Command cmd) {
        List<String> flags = new ArrayList<>();
        if (cmd.has(Command.WRITE)) {
            flags.add("write");
        }
        if (cmd.has(Command.READONLY)) {
            flags.add("readonly");
        }
        if (cmd.has(Command.DENYOOM)) {
            flags.add("denyoom");
        }
        if (cmd.has(Command.ADMIN)) {
            flags.add("admin");
        }
        if (cmd.has(Command.PUBSUB_OK)) {
            flags.add("pubsub");
        }
        if (cmd.has(Command.BLOCKING)) {
            flags.add("blocking");
        }
        if (cmd.has(Command.FAST)) {
            flags.add("fast");
        }
        c.array(6);
        c.bulk(cmd.name());
        c.integer(cmd.arity());
        c.array(flags.size());
        for (String f : flags) {
            c.simple(f);
        }
        c.integer(cmd.firstKey());
        c.integer(cmd.lastKey());
        c.integer(cmd.step());
    }

    // ------------------------------------------------------------------ SHUTDOWN / DEBUG

    private static void shutdown(Client c, byte[][] a) {
        Boolean save = null;
        for (int i = 1; i < a.length; i++) {
            if (is(a[i], "nosave")) {
                save = false;
            } else if (is(a[i], "save")) {
                save = true;
            } else if (!is(a[i], "now") && !is(a[i], "force")) {
                throw CommandError.SYNTAX;
            }
        }
        if (!c.authenticated && c.server.config().requirepass != null) {
            throw new CommandError("NOAUTH Authentication required.");
        }
        if (!c.server.shutdown(save)) {
            throw new CommandError("ERR Errors trying to SHUTDOWN. Check logs.");
        }
        // on success the connection is already closed; there is no reply, as in Redis
    }

    private static void debug(Client c, byte[][] a) {
        String sub = Util.lower(a[1]);
        switch (sub) {
            case "sleep" -> {
                if (a.length != 3) {
                    throw CommandError.SYNTAX;
                }
                double secs = Util.parseDouble(a[2]);
                try {
                    Thread.sleep((long) (secs * 1000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                c.ok();
            }
            case "reload" -> {
                if (!c.server.persistence.saveNow()) {
                    throw new CommandError("ERR Error trying to save the DB");
                }
                c.server.persistence.reloadSnapshot();
                c.ok();
            }
            case "loglevel" -> {
                c.server.log.setLevel(Log.Level.valueOf(Util.lower(a[2]).toUpperCase(Locale.ROOT)));
                c.ok();
            }
            default -> throw new CommandError("ERR unknown subcommand '" + sub + "'. Try DEBUG HELP.");
        }
    }
}
