package denis.commands;

import denis.db.Entry;
import denis.server.Client;
import denis.types.HashValue;
import denis.util.ByteString;
import denis.util.Glob;
import denis.util.Numbers;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static denis.commands.Command.DENYOOM;
import static denis.commands.Command.FAST;
import static denis.commands.Command.READONLY;
import static denis.commands.Command.WRITE;
import static denis.commands.Util.b;
import static denis.commands.Util.is;
import static denis.commands.Util.key;
import static denis.commands.Util.parseLong;

/** Hash commands. */
final class HashCommands {
    private static final byte[] HSET = b("HSET");

    private HashCommands() {
    }

    static void register(CommandTable t) {
        int w = WRITE | DENYOOM;
        t.add("hset", -4, w | FAST, 1, 1, 1, (c, a) -> hset(c, a, false));
        t.add("hmset", -4, w | FAST, 1, 1, 1, (c, a) -> hset(c, a, true));
        t.add("hsetnx", 4, w | FAST, 1, 1, 1, HashCommands::hsetnx);
        t.add("hget", 3, READONLY | FAST, 1, 1, 1, (c, a) -> {
            HashValue h = Util.hash(Util.read(c, key(a[1])));
            ByteString v = h == null ? null : h.get(ByteString.of(a[2]));
            c.bulkOrNull(v == null ? null : v.bytes());
        });
        t.add("hmget", -3, READONLY | FAST, 1, 1, 1, HashCommands::hmget);
        t.add("hdel", -3, WRITE | FAST, 1, 1, 1, HashCommands::hdel);
        t.add("hexists", 3, READONLY | FAST, 1, 1, 1, (c, a) -> {
            HashValue h = Util.hash(Util.read(c, key(a[1])));
            c.integer(h != null && h.containsKey(ByteString.of(a[2])) ? 1 : 0);
        });
        t.add("hlen", 2, READONLY | FAST, 1, 1, 1, (c, a) -> {
            HashValue h = Util.hash(Util.read(c, key(a[1])));
            c.integer(h == null ? 0 : h.size());
        });
        t.add("hstrlen", 3, READONLY | FAST, 1, 1, 1, (c, a) -> {
            HashValue h = Util.hash(Util.read(c, key(a[1])));
            ByteString v = h == null ? null : h.get(ByteString.of(a[2]));
            c.integer(v == null ? 0 : v.length());
        });
        t.add("hkeys", 2, READONLY, 1, 1, 1, (c, a) -> getAll(c, a, true, false));
        t.add("hvals", 2, READONLY, 1, 1, 1, (c, a) -> getAll(c, a, false, true));
        t.add("hgetall", 2, READONLY, 1, 1, 1, (c, a) -> getAll(c, a, true, true));
        t.add("hincrby", 4, w | FAST, 1, 1, 1, HashCommands::hincrby);
        t.add("hincrbyfloat", 4, w | FAST, 1, 1, 1, HashCommands::hincrbyfloat);
        t.add("hrandfield", -2, READONLY, 1, 1, 1, HashCommands::hrandfield);
        t.add("hscan", -3, READONLY, 1, 1, 1, HashCommands::hscan);
    }

    private static HashValue getOrCreate(Client c, ByteString key) {
        HashValue h = Util.hash(c.db.lookup(key));
        if (h == null) {
            h = new HashValue();
            c.db.put(key, h);
        }
        return h;
    }

    private static void hset(Client c, byte[][] a, boolean legacy) {
        if (a.length % 2 != 0) {
            throw new CommandError("ERR wrong number of arguments for '" + (legacy ? "hmset" : "hset") + "' command");
        }
        ByteString key = key(a[1]);
        HashValue h = getOrCreate(c, key);
        int added = 0;
        for (int i = 2; i < a.length; i += 2) {
            if (h.put(ByteString.of(a[i]), ByteString.of(a[i + 1])) == null) {
                added++;
            }
        }
        c.db.modified(key);
        if (legacy) {
            c.ok();
        } else {
            c.integer(added);
        }
    }

    private static void hsetnx(Client c, byte[][] a) {
        ByteString key = key(a[1]);
        HashValue existing = Util.hash(c.db.lookup(key));
        if (existing != null && existing.containsKey(ByteString.of(a[2]))) {
            c.integer(0);
            return;
        }
        HashValue h = getOrCreate(c, key);
        h.put(ByteString.of(a[2]), ByteString.of(a[3]));
        c.db.modified(key);
        c.integer(1);
    }

    private static void hmget(Client c, byte[][] a) {
        HashValue h = Util.hash(Util.read(c, key(a[1])));
        c.array(a.length - 2);
        for (int i = 2; i < a.length; i++) {
            ByteString v = h == null ? null : h.get(ByteString.of(a[i]));
            c.bulkOrNull(v == null ? null : v.bytes());
        }
    }

    private static void hdel(Client c, byte[][] a) {
        ByteString key = key(a[1]);
        Entry e = c.db.lookup(key);
        HashValue h = Util.hash(e);
        if (h == null) {
            c.integer(0);
            return;
        }
        int removed = 0;
        for (int i = 2; i < a.length; i++) {
            if (h.remove(ByteString.of(a[i])) != null) {
                removed++;
            }
        }
        if (removed > 0) {
            c.db.modified(key);
            c.db.deleteIfEmpty(e, h.isEmpty());
        }
        c.integer(removed);
    }

    private static void getAll(Client c, byte[][] a, boolean keys, boolean values) {
        HashValue h = Util.hash(Util.read(c, key(a[1])));
        if (h == null) {
            c.array(0);
            return;
        }
        c.array(h.size() * ((keys ? 1 : 0) + (values ? 1 : 0)));
        for (Map.Entry<ByteString, ByteString> e : h.entrySet()) {
            if (keys) {
                c.bulk(e.getKey());
            }
            if (values) {
                c.bulk(e.getValue());
            }
        }
    }

    private static void hincrby(Client c, byte[][] a) {
        long by = parseLong(a[3]);
        ByteString key = key(a[1]);
        ByteString field = ByteString.of(a[2]);
        HashValue existing = Util.hash(c.db.lookup(key));
        long cur = 0;
        if (existing != null && existing.containsKey(field)) {
            Long v = Numbers.parseLong(existing.get(field).bytes());
            if (v == null) {
                throw new CommandError("ERR hash value is not an integer");
            }
            cur = v;
        }
        if ((by > 0 && cur > Long.MAX_VALUE - by) || (by < 0 && cur < Long.MIN_VALUE - by)) {
            throw CommandError.OVERFLOW;
        }
        long next = cur + by;
        getOrCreate(c, key).put(field, ByteString.of(Numbers.longBytes(next)));
        c.db.modified(key);
        c.integer(next);
    }

    private static void hincrbyfloat(Client c, byte[][] a) {
        double by = Util.parseDouble(a[3]);
        ByteString key = key(a[1]);
        ByteString field = ByteString.of(a[2]);
        HashValue existing = Util.hash(c.db.lookup(key));
        double cur = 0;
        if (existing != null && existing.containsKey(field)) {
            Double v = Numbers.parseDouble(existing.get(field).bytes());
            if (v == null) {
                throw new CommandError("ERR hash value is not a float");
            }
            cur = v;
        }
        double next = cur + by;
        if (Double.isNaN(next) || Double.isInfinite(next)) {
            throw new CommandError("ERR increment would produce NaN or Infinity");
        }
        byte[] value = b(StringCommands.plain(next));
        getOrCreate(c, key).put(field, ByteString.of(value));
        c.db.modified(key);
        c.server.alsoPropagateInstead(HSET, a[1], a[2], value);
        c.bulk(value);
    }

    /** HRANDFIELD key [count [WITHVALUES]] */
    private static void hrandfield(Client c, byte[][] a) {
        if (a.length > 4 || (a.length == 4 && !is(a[3], "withvalues"))) {
            throw CommandError.SYNTAX;
        }
        HashValue h = Util.hash(Util.read(c, key(a[1])));
        if (a.length == 2) {
            if (h == null) {
                c.nullBulk();
                return;
            }
            List<ByteString> fields = new ArrayList<>(h.keySet());
            c.bulk(fields.get(ThreadLocalRandom.current().nextInt(fields.size())));
            return;
        }
        long count = parseLong(a[2]);
        boolean withValues = a.length == 4;
        if (h == null) {
            c.array(0);
            return;
        }
        List<ByteString> fields = new ArrayList<>(h.keySet());
        List<ByteString> picked = new ArrayList<>();
        if (count >= 0) {
            Collections.shuffle(fields);
            picked.addAll(fields.subList(0, (int) Math.min(count, fields.size())));
        } else {
            for (long i = 0; i < -count; i++) {
                picked.add(fields.get(ThreadLocalRandom.current().nextInt(fields.size())));
            }
        }
        c.array(picked.size() * (withValues ? 2 : 1));
        for (ByteString f : picked) {
            c.bulk(f);
            if (withValues) {
                c.bulk(h.get(f));
            }
        }
    }

    /** HSCAN returns everything in one call (cursor 0), as Redis does for small hashes. */
    private static void hscan(Client c, byte[][] a) {
        KeyCommands.parseCursor(a[2]);
        KeyCommands.ScanOptions o = KeyCommands.ScanOptions.parse(a, 3, false);
        HashValue h = Util.hash(Util.read(c, key(a[1])));
        List<ByteString> out = new ArrayList<>();
        if (h != null) {
            for (Map.Entry<ByteString, ByteString> e : h.entrySet()) {
                if (o.match == null || Glob.match(o.match, e.getKey().bytes())) {
                    out.add(e.getKey());
                    out.add(e.getValue());
                }
            }
        }
        c.array(2);
        c.bulk("0");
        c.array(out.size());
        for (ByteString s : out) {
            c.bulk(s);
        }
    }
}
