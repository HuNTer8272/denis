package denis.commands;

import denis.db.Database;
import denis.db.Entry;
import denis.db.MemoryEstimator;
import denis.server.Client;
import denis.types.HashValue;
import denis.types.ListValue;
import denis.types.SetValue;
import denis.types.ZSet;
import denis.util.ByteString;
import denis.util.Glob;
import denis.util.Numbers;

import java.util.ArrayList;
import java.util.List;

import static denis.commands.Command.FAST;
import static denis.commands.Command.READONLY;
import static denis.commands.Command.WRITE;
import static denis.commands.Util.b;
import static denis.commands.Util.is;
import static denis.commands.Util.key;
import static denis.commands.Util.parseLong;

/** Generic keyspace commands: DEL, EXISTS, expiry, TYPE, KEYS, SCAN, RENAME, OBJECT, MEMORY. */
final class KeyCommands {
    private static final byte[] DEL = b("DEL");
    private static final byte[] PEXPIREAT = b("PEXPIREAT");

    private KeyCommands() {
    }

    static void register(CommandTable t) {
        t.add("del", -2, WRITE, 1, -1, 1, KeyCommands::del);
        t.add("unlink", -2, WRITE | FAST, 1, -1, 1, KeyCommands::del);
        t.add("exists", -2, READONLY | FAST, 1, -1, 1, KeyCommands::exists);
        t.add("touch", -2, READONLY | FAST, 1, -1, 1, KeyCommands::exists);
        t.add("expire", -3, WRITE | FAST, 1, 1, 1, (c, a) -> expire(c, a, c.server.now(), 1000));
        t.add("pexpire", -3, WRITE | FAST, 1, 1, 1, (c, a) -> expire(c, a, c.server.now(), 1));
        t.add("expireat", -3, WRITE | FAST, 1, 1, 1, (c, a) -> expire(c, a, 0, 1000));
        t.add("pexpireat", -3, WRITE | FAST, 1, 1, 1, (c, a) -> expire(c, a, 0, 1));
        t.add("ttl", 2, READONLY | FAST, 1, 1, 1, (c, a) -> ttl(c, a, false));
        t.add("pttl", 2, READONLY | FAST, 1, 1, 1, (c, a) -> ttl(c, a, true));
        t.add("expiretime", 2, READONLY | FAST, 1, 1, 1, (c, a) -> expiretime(c, a, false));
        t.add("pexpiretime", 2, READONLY | FAST, 1, 1, 1, (c, a) -> expiretime(c, a, true));
        t.add("persist", 2, WRITE | FAST, 1, 1, 1, KeyCommands::persist);
        t.add("type", 2, READONLY | FAST, 1, 1, 1, (c, a) -> {
            Entry e = c.db.lookup(key(a[1]));
            c.simple(e == null ? "none" : Util.typeName(e.value));
        });
        t.add("keys", 2, READONLY, 0, 0, 0, KeyCommands::keys);
        t.add("scan", -2, READONLY, 0, 0, 0, KeyCommands::scan);
        t.add("randomkey", 1, READONLY, 0, 0, 0, KeyCommands::randomkey);
        t.add("rename", 3, WRITE, 1, 2, 1, (c, a) -> rename(c, a, false));
        t.add("renamenx", 3, WRITE | FAST, 1, 2, 1, (c, a) -> rename(c, a, true));
        t.add("copy", -3, WRITE | Command.DENYOOM, 1, 2, 1, KeyCommands::copy);
        t.add("object", -2, READONLY, 2, 2, 1, KeyCommands::object);
        t.add("memory", -2, READONLY, 0, 0, 0, KeyCommands::memory);
    }

    private static void del(Client c, byte[][] a) {
        int deleted = 0;
        for (int i = 1; i < a.length; i++) {
            if (c.db.delete(key(a[i]))) {
                deleted++;
            }
        }
        c.integer(deleted);
    }

    private static void exists(Client c, byte[][] a) {
        int n = 0;
        for (int i = 1; i < a.length; i++) {
            if (c.db.lookup(key(a[i])) != null) {
                n++;
            }
        }
        c.integer(n);
    }

    /** EXPIRE/PEXPIRE/EXPIREAT/PEXPIREAT key time [NX|XX|GT|LT], always propagated as PEXPIREAT. */
    private static void expire(Client c, byte[][] a, long base, long unit) {
        boolean nx = false;
        boolean xx = false;
        boolean gt = false;
        boolean lt = false;
        for (int i = 3; i < a.length; i++) {
            if (is(a[i], "nx")) {
                nx = true;
            } else if (is(a[i], "xx")) {
                xx = true;
            } else if (is(a[i], "gt")) {
                gt = true;
            } else if (is(a[i], "lt")) {
                lt = true;
            } else {
                throw new CommandError("ERR Unsupported option " + new String(a[i]));
            }
        }
        if (nx && (xx || gt || lt)) {
            throw new CommandError("ERR NX and XX, GT or LT options at the same time are not compatible");
        }
        if (gt && lt) {
            throw new CommandError("ERR GT and LT options at the same time are not compatible");
        }
        String name = Util.lower(a[0]);
        long when = parseLong(a[2]);
        CommandError invalid = new CommandError("ERR invalid expire time in '" + name + "' command");
        if (unit == 1000 && (when > Long.MAX_VALUE / 1000 || when < Long.MIN_VALUE / 1000)) {
            throw invalid;
        }
        when *= unit;
        if ((when > 0 && base > Long.MAX_VALUE - when)) {
            throw invalid;
        }
        when += base;

        ByteString key = key(a[1]);
        Entry e = c.db.lookup(key);
        if (e == null) {
            c.integer(0);
            return;
        }
        long cur = e.expireAt;
        if ((nx && cur >= 0) || (xx && cur < 0) || (gt && (cur < 0 || when <= cur)) || (lt && cur >= 0 && when >= cur)) {
            c.integer(0);
            return;
        }
        boolean fromMaster = c.is(Client.FLAG_MASTER);
        if (when <= c.server.now() && !c.server.isLoading() && !fromMaster) {
            // a deadline in the past deletes the key right away
            c.db.delete(key);
            c.server.alsoPropagateInstead(DEL, a[1]);
        } else {
            c.db.setExpire(e, when);
            c.db.modified(key);
            c.server.alsoPropagateInstead(PEXPIREAT, a[1], Numbers.longBytes(when));
        }
        c.integer(1);
    }

    private static void ttl(Client c, byte[][] a, boolean millis) {
        Entry e = c.db.lookup(key(a[1]));
        if (e == null) {
            c.integer(-2);
        } else if (e.expireAt < 0) {
            c.integer(-1);
        } else {
            long left = Math.max(0, e.expireAt - c.server.now());
            c.integer(millis ? left : (left + 500) / 1000);
        }
    }

    private static void expiretime(Client c, byte[][] a, boolean millis) {
        Entry e = c.db.lookup(key(a[1]));
        if (e == null) {
            c.integer(-2);
        } else if (e.expireAt < 0) {
            c.integer(-1);
        } else {
            c.integer(millis ? e.expireAt : e.expireAt / 1000);
        }
    }

    private static void persist(Client c, byte[][] a) {
        ByteString key = key(a[1]);
        Entry e = c.db.lookup(key);
        if (e != null && c.db.clearExpire(e)) {
            c.db.modified(key);
            c.integer(1);
        } else {
            c.integer(0);
        }
    }

    private static void keys(Client c, byte[][] a) {
        byte[] pattern = a[1];
        boolean all = Glob.matchesAll(pattern);
        List<ByteString> out = new ArrayList<>();
        for (Entry e : c.db.entries()) {
            if (c.db.isExpired(e)) {
                continue;
            }
            if (all || Glob.match(pattern, e.key.bytes())) {
                out.add(e.key);
            }
        }
        c.array(out.size());
        for (ByteString k : out) {
            c.bulk(k);
        }
    }

    /** Parses an unsigned SCAN cursor. */
    static long parseCursor(byte[] b) {
        try {
            return Long.parseUnsignedLong(new String(b));
        } catch (NumberFormatException e) {
            throw new CommandError("ERR invalid cursor");
        }
    }

    /**
     * SCAN cursor [MATCH pattern] [COUNT n] [TYPE type].
     *
     * <p>Keys sit in a dense array where a delete moves the last key into the hole. Walking that array
     * from the top down makes the cursor safe: a key moved by a delete always comes from a position
     * already visited, so every key present for the whole scan is returned at least once.
     * The cursor is (next position + 1), with 0 meaning the scan is complete.
     */
    private static void scan(Client c, byte[][] a) {
        long cursor = parseCursor(a[1]);
        ScanOptions o = ScanOptions.parse(a, 2, true);
        Database db = c.db;
        int idx = cursor == 0 ? db.slots() - 1 : (int) Math.min(cursor - 1, db.slots() - 1L);
        List<ByteString> out = new ArrayList<>();
        int visited = 0;
        while (idx >= 0 && visited < o.count) {
            Entry e = db.at(idx);
            idx--;
            visited++;
            if (db.isExpired(e)) {
                continue;
            }
            if (o.match != null && !Glob.match(o.match, e.key.bytes())) {
                continue;
            }
            if (o.type != null && !Util.typeName(e.value).equals(o.type)) {
                continue;
            }
            out.add(e.key);
        }
        long next = idx < 0 ? 0 : idx + 1L;
        c.array(2);
        c.bulk(Long.toUnsignedString(next));
        c.array(out.size());
        for (ByteString k : out) {
            c.bulk(k);
        }
    }

    /** Options shared by SCAN, SSCAN, HSCAN and ZSCAN. */
    static final class ScanOptions {
        byte[] match;
        int count = 10;
        String type;

        static ScanOptions parse(byte[][] a, int from, boolean allowType) {
            ScanOptions o = new ScanOptions();
            for (int i = from; i < a.length; i++) {
                if (is(a[i], "match") && i + 1 < a.length) {
                    o.match = a[++i];
                    if (Glob.matchesAll(o.match)) {
                        o.match = null;
                    }
                } else if (is(a[i], "count") && i + 1 < a.length) {
                    long n = parseLong(a[++i]);
                    if (n < 1) {
                        throw CommandError.SYNTAX;
                    }
                    o.count = (int) Math.min(n, Integer.MAX_VALUE);
                } else if (allowType && is(a[i], "type") && i + 1 < a.length) {
                    o.type = Util.lower(a[++i]);
                } else {
                    throw CommandError.SYNTAX;
                }
            }
            return o;
        }
    }

    private static void randomkey(Client c, byte[][] a) {
        Database db = c.db;
        for (int tries = 0; tries < 100 && db.size() > 0; tries++) {
            Entry e = db.randomEntry();
            if (db.lookup(e.key) != null) {
                c.bulk(e.key);
                return;
            }
        }
        c.nullBulk();
    }

    private static void rename(Client c, byte[][] a, boolean nx) {
        ByteString src = key(a[1]);
        ByteString dst = key(a[2]);
        Database db = c.db;
        Entry e = db.lookup(src);
        if (e == null) {
            throw CommandError.NO_SUCH_KEY;
        }
        if (src.equals(dst)) {
            if (nx) {
                c.integer(0);
            } else {
                c.ok();
            }
            return;
        }
        if (nx && db.lookup(dst) != null) {
            c.integer(0);
            return;
        }
        Object value = e.value;
        long expireAt = e.expireAt;
        db.delete(src);
        Entry moved = db.put(dst, value);
        if (expireAt >= 0) {
            db.setExpire(moved, expireAt);
        }
        if (value instanceof ListValue) {
            db.signalReady(dst);
        }
        if (nx) {
            c.integer(1);
        } else {
            c.ok();
        }
    }

    /** COPY source destination [DB index] [REPLACE] */
    private static void copy(Client c, byte[][] a) {
        Database dstDb = c.db;
        boolean replace = false;
        for (int i = 3; i < a.length; i++) {
            if (is(a[i], "replace")) {
                replace = true;
            } else if (is(a[i], "db") && i + 1 < a.length) {
                long idx = parseLong(a[++i]);
                if (idx < 0 || idx >= c.server.databases().length) {
                    throw new CommandError("ERR DB index is out of range");
                }
                dstDb = c.server.databases()[(int) idx];
            } else {
                throw CommandError.SYNTAX;
            }
        }
        ByteString src = key(a[1]);
        ByteString dst = key(a[2]);
        if (dstDb == c.db && src.equals(dst)) {
            throw new CommandError("ERR source and destination objects are the same");
        }
        Entry e = c.db.lookup(src);
        if (e == null) {
            c.integer(0);
            return;
        }
        if (dstDb.lookup(dst) != null) {
            if (!replace) {
                c.integer(0);
                return;
            }
            dstDb.delete(dst);
        }
        Entry copy = dstDb.put(dst, deepCopy(e.value));
        if (e.expireAt >= 0) {
            dstDb.setExpire(copy, e.expireAt);
        }
        c.integer(1);
    }

    static Object deepCopy(Object v) {
        if (v instanceof byte[] b) {
            return b;
        }
        if (v instanceof ListValue l) {
            ListValue n = new ListValue();
            for (ByteString s : l) {
                n.addLast(s);
            }
            return n;
        }
        if (v instanceof HashValue h) {
            HashValue n = new HashValue();
            n.putAll(h);
            return n;
        }
        if (v instanceof SetValue s) {
            SetValue n = new SetValue();
            for (ByteString m : s) {
                n.add(m);
            }
            return n;
        }
        if (v instanceof ZSet z) {
            ZSet n = new ZSet();
            z.dict().forEach(n::put);
            return n;
        }
        throw new IllegalStateException("unknown type");
    }

    private static void object(Client c, byte[][] a) {
        String sub = Util.lower(a[1]);
        if (sub.equals("help")) {
            String[] help = {"OBJECT <subcommand> [<arg> [value] [opt] ...]. Subcommands are:",
                    "ENCODING <key>", "FREQ <key>", "IDLETIME <key>", "REFCOUNT <key>"};
            c.array(help.length);
            for (String h : help) {
                c.simple(h);
            }
            return;
        }
        if (a.length != 3) {
            throw new CommandError("ERR unknown subcommand or wrong number of arguments for '" + sub + "'. Try OBJECT HELP.");
        }
        Entry e = c.db.peek(key(a[2]));
        if (e == null || c.db.isExpired(e)) {
            c.nullBulk();
            return;
        }
        switch (sub) {
            case "encoding" -> c.bulk(encoding(e.value));
            case "idletime" -> c.integer((c.server.now() - e.lastAccess()) / 1000);
            case "freq" -> {
                if (!c.server.usesLfu()) {
                    throw new CommandError("ERR An LFU maxmemory policy is not selected, access frequency not tracked.");
                }
                c.integer(c.db.lfuDecayed(e, c.server.now()));
            }
            case "refcount" -> c.integer(1);
            default -> throw new CommandError("ERR unknown subcommand '" + sub + "'. Try OBJECT HELP.");
        }
    }

    private static String encoding(Object v) {
        if (v instanceof byte[] b) {
            return Numbers.parseLong(b) != null ? "int" : b.length <= 44 ? "embstr" : "raw";
        }
        if (v instanceof ListValue) {
            return "ringbuffer";
        }
        if (v instanceof HashValue) {
            return "hashtable";
        }
        if (v instanceof SetValue) {
            return "hashtable";
        }
        return "skiplist";
    }

    private static void memory(Client c, byte[][] a) {
        String sub = Util.lower(a[1]);
        if (sub.equals("usage") && (a.length == 3 || a.length == 5)) {
            Entry e = c.db.lookup(key(a[2]));
            if (e == null) {
                c.nullBulk();
            } else {
                c.integer(MemoryEstimator.estimate(e.key, e.value));
            }
        } else if (sub.equals("doctor")) {
            c.bulk("Sam, I have no memory problems");
        } else {
            throw new CommandError("ERR unknown subcommand '" + sub + "'. Try MEMORY HELP.");
        }
    }
}
