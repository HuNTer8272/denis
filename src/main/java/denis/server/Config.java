package denis.server;

import denis.util.Glob;
import denis.util.Log;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Server configuration. Parameters can come from a redis.conf-style file, from {@code --name value}
 * command line options, and at runtime from CONFIG SET. Every parameter is registered once with a
 * getter and a validating setter, so all three paths share the same parsing and error messages.
 */
public final class Config {
    public String bind = "0.0.0.0";
    public int port = 6379;
    public String dir = ".";
    public String dbfilename = "dump.rdb";
    public boolean appendonly = false;
    public String appendfilename = "appendonly.aof";
    public String appendfsync = "everysec";
    public List<long[]> savePoints = new ArrayList<>(List.of(
            new long[]{3600, 1}, new long[]{300, 100}, new long[]{60, 10000}));
    public long maxmemory = 0;
    public String maxmemoryPolicy = "noeviction";
    public int maxmemorySamples = 5;
    public int lfuLogFactor = 10;
    public int lfuDecayTime = 1;
    public String requirepass = null;
    public String masterauth = null;
    public String replicaof = null;
    public int databases = 16;
    public int hz = 10;
    public long replBacklogSize = 1024 * 1024;
    public int replTimeout = 60;
    public int replPingPeriod = 10;
    public int maxclients = 10000;
    public int timeout = 0;
    public Log.Level loglevel = Log.Level.NOTICE;
    public String configFile = null;

    private record Param(Supplier<String> get, Consumer<String> set, boolean mutable) {
    }

    private final Map<String, Param> params = new LinkedHashMap<>();

    public Config() {
        param("bind", () -> bind, v -> bind = v, false);
        param("port", () -> Integer.toString(port), v -> port = intRange(v, 0, 65535), false);
        param("dir", () -> dir, v -> dir = v, false);
        param("dbfilename", () -> dbfilename, v -> dbfilename = fileName(v), true);
        param("appendonly", () -> yesNo(appendonly), v -> appendonly = parseYesNo(v), true);
        param("appendfilename", () -> appendfilename, v -> appendfilename = fileName(v), false);
        param("appendfsync", () -> appendfsync, v -> appendfsync = oneOf(v, "always", "everysec", "no"), true);
        param("save", this::saveText, v -> savePoints = parseSave(v), true);
        param("maxmemory", () -> Long.toString(maxmemory), v -> maxmemory = parseMemory(v), true);
        param("maxmemory-policy", () -> maxmemoryPolicy, v -> maxmemoryPolicy = oneOf(v, "noeviction",
                "allkeys-lru", "volatile-lru", "allkeys-lfu", "volatile-lfu", "allkeys-random",
                "volatile-random", "volatile-ttl"), true);
        param("maxmemory-samples", () -> Integer.toString(maxmemorySamples),
                v -> maxmemorySamples = intRange(v, 1, 64), true);
        param("lfu-log-factor", () -> Integer.toString(lfuLogFactor), v -> lfuLogFactor = intRange(v, 0, 1000), true);
        param("lfu-decay-time", () -> Integer.toString(lfuDecayTime), v -> lfuDecayTime = intRange(v, 0, 1000), true);
        param("requirepass", () -> requirepass == null ? "" : requirepass,
                v -> requirepass = v.isEmpty() ? null : v, true);
        param("masterauth", () -> masterauth == null ? "" : masterauth,
                v -> masterauth = v.isEmpty() ? null : v, true);
        param("replicaof", () -> replicaof == null ? "" : replicaof, v -> replicaof = parseReplicaOf(v), false);
        param("databases", () -> Integer.toString(databases), v -> databases = intRange(v, 1, 1024), false);
        param("hz", () -> Integer.toString(hz), v -> hz = intRange(v, 1, 500), true);
        param("repl-backlog-size", () -> Long.toString(replBacklogSize),
                v -> replBacklogSize = Math.max(16 * 1024, parseMemory(v)), true);
        param("repl-timeout", () -> Integer.toString(replTimeout), v -> replTimeout = intRange(v, 1, 3600), true);
        param("repl-ping-replica-period", () -> Integer.toString(replPingPeriod),
                v -> replPingPeriod = intRange(v, 1, 3600), true);
        param("maxclients", () -> Integer.toString(maxclients), v -> maxclients = intRange(v, 1, 1_000_000), true);
        param("timeout", () -> Integer.toString(timeout), v -> timeout = intRange(v, 0, Integer.MAX_VALUE), true);
        param("loglevel", () -> loglevel.name().toLowerCase(Locale.ROOT),
                v -> loglevel = Log.Level.valueOf(oneOf(v, "debug", "verbose", "notice", "warning").toUpperCase(Locale.ROOT)),
                true);
    }

    private void param(String name, Supplier<String> get, Consumer<String> set, boolean mutable) {
        params.put(name, new Param(get, set, mutable));
    }

    /** Applies a parameter; throws IllegalArgumentException with a user-facing message if invalid. */
    public void set(String name, String value) {
        String key = alias(name.toLowerCase(Locale.ROOT));
        Param p = params.get(key);
        if (p == null) {
            throw new IllegalArgumentException("Unknown option or number of arguments for CONFIG SET - '" + name + "'");
        }
        p.set.accept(value);
    }

    /** Same as {@link #set} but refuses parameters that can only be given at startup. */
    public void setAtRuntime(String name, String value) {
        String key = alias(name.toLowerCase(Locale.ROOT));
        Param p = params.get(key);
        if (p != null && !p.mutable) {
            throw new IllegalArgumentException("can't set immutable config '" + key + "'");
        }
        set(name, value);
    }

    public String get(String name) {
        Param p = params.get(alias(name.toLowerCase(Locale.ROOT)));
        return p == null ? null : p.get.get();
    }

    /** Name/value pairs of every parameter whose name matches a glob pattern (CONFIG GET). */
    public List<String[]> matching(String pattern) {
        List<String[]> out = new ArrayList<>();
        byte[] p = pattern.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
        for (Map.Entry<String, Param> e : params.entrySet()) {
            if (Glob.match(p, e.getKey().getBytes(StandardCharsets.UTF_8))) {
                out.add(new String[]{e.getKey(), e.getValue().get.get()});
            }
        }
        return out;
    }

    private static String alias(String name) {
        return name.equals("slaveof") ? "replicaof" : name;
    }

    // ------------------------------------------------------------------ loading

    /**
     * Builds a config from command line arguments: an optional config file path first, then any number
     * of {@code --name value...} overrides, exactly like redis-server.
     */
    public static Config fromArgs(String[] args) throws IOException {
        Config c = new Config();
        int i = 0;
        if (args.length > 0 && !args[0].startsWith("--")) {
            c.configFile = args[0];
            c.loadFile(Path.of(args[0]));
            i = 1;
        }
        while (i < args.length) {
            String a = args[i];
            if (!a.startsWith("--")) {
                throw new IllegalArgumentException("Invalid argument '" + a + "'");
            }
            String name = a.substring(2);
            StringBuilder value = new StringBuilder();
            i++;
            while (i < args.length && !args[i].startsWith("--")) {
                if (!value.isEmpty()) {
                    value.append(' ');
                }
                value.append(args[i]);
                i++;
            }
            c.set(name, value.toString());
        }
        return c;
    }

    void loadFile(Path path) throws IOException {
        int lineNo = 0;
        boolean sawSave = false;
        for (String raw : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            lineNo++;
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int sp = line.indexOf(' ');
            String name = sp < 0 ? line : line.substring(0, sp);
            String value = sp < 0 ? "" : unquote(line.substring(sp + 1).strip());
            try {
                if (name.equalsIgnoreCase("save") && !sawSave) {
                    savePoints = new ArrayList<>(); // first save line replaces the defaults
                    sawSave = true;
                }
                if (name.equalsIgnoreCase("save") && !value.isEmpty()) {
                    savePoints.addAll(parseSave(value));
                } else {
                    set(name, value);
                }
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(path + ":" + lineNo + ": " + e.getMessage());
            }
        }
    }

    private static String unquote(String v) {
        if (v.length() >= 2 && (v.startsWith("\"") && v.endsWith("\"") || v.startsWith("'") && v.endsWith("'"))) {
            return v.substring(1, v.length() - 1);
        }
        return v;
    }

    // ------------------------------------------------------------------ parsers

    private static int intRange(String v, int min, int max) {
        try {
            int n = Integer.parseInt(v.trim());
            if (n < min || n > max) {
                throw new IllegalArgumentException("argument must be between " + min + " and " + max + " inclusive");
            }
            return n;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("argument couldn't be parsed into an integer");
        }
    }

    private static boolean parseYesNo(String v) {
        return switch (v.toLowerCase(Locale.ROOT)) {
            case "yes" -> true;
            case "no" -> false;
            default -> throw new IllegalArgumentException("argument must be 'yes' or 'no'");
        };
    }

    private static String yesNo(boolean b) {
        return b ? "yes" : "no";
    }

    private static String oneOf(String v, String... allowed) {
        String lower = v.toLowerCase(Locale.ROOT);
        for (String a : allowed) {
            if (a.equals(lower)) {
                return a;
            }
        }
        throw new IllegalArgumentException("argument(s) must be one of the following: " + String.join(", ", allowed));
    }

    private static String fileName(String v) {
        if (v.isEmpty() || v.contains("/") || v.contains("\\")) {
            throw new IllegalArgumentException("dbfilename can't be a path, just a filename");
        }
        return v;
    }

    /** Parses sizes like 100mb, 1gb, 512k or plain bytes. */
    public static long parseMemory(String v) {
        String s = v.trim().toLowerCase(Locale.ROOT);
        long mul = 1;
        String[][] units = {{"gb", "1073741824"}, {"mb", "1048576"}, {"kb", "1024"},
                {"g", "1000000000"}, {"m", "1000000"}, {"k", "1000"}, {"b", "1"}};
        for (String[] u : units) {
            if (s.endsWith(u[0])) {
                mul = Long.parseLong(u[1]);
                s = s.substring(0, s.length() - u[0].length());
                break;
            }
        }
        try {
            long n = Long.parseLong(s.trim());
            if (n < 0) {
                throw new IllegalArgumentException("argument must be a memory value");
            }
            return n * mul;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("argument must be a memory value");
        }
    }

    private static List<long[]> parseSave(String v) {
        List<long[]> out = new ArrayList<>();
        String s = v.trim();
        if (s.isEmpty() || s.equals("\"\"")) {
            return out;
        }
        String[] parts = s.split("\\s+");
        if (parts.length % 2 != 0) {
            throw new IllegalArgumentException("Invalid save parameters");
        }
        for (int i = 0; i < parts.length; i += 2) {
            try {
                out.add(new long[]{Long.parseLong(parts[i]), Long.parseLong(parts[i + 1])});
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid save parameters");
            }
        }
        return out;
    }

    private String saveText() {
        StringBuilder sb = new StringBuilder();
        for (long[] p : savePoints) {
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(p[0]).append(' ').append(p[1]);
        }
        return sb.toString();
    }

    private static String parseReplicaOf(String v) {
        String s = v.trim();
        if (s.isEmpty() || s.equalsIgnoreCase("no one")) {
            return null;
        }
        String[] parts = s.split("\\s+");
        if (parts.length != 2) {
            throw new IllegalArgumentException("replicaof needs a host and a port");
        }
        intRange(parts[1], 1, 65535);
        return parts[0] + " " + parts[1];
    }
}
