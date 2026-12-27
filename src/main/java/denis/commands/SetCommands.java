package denis.commands;

import denis.db.Entry;
import denis.server.Client;
import denis.types.SetValue;
import denis.util.ByteString;
import denis.util.Glob;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static denis.commands.Command.DENYOOM;
import static denis.commands.Command.FAST;
import static denis.commands.Command.READONLY;
import static denis.commands.Command.WRITE;
import static denis.commands.Util.b;
import static denis.commands.Util.key;
import static denis.commands.Util.parseLong;

/** Set commands, including the algebra (SINTER/SUNION/SDIFF and their STORE forms). */
final class SetCommands {
    private static final byte[] SREM = b("SREM");
    private static final byte[] DEL = b("DEL");

    private enum Op { UNION, INTER, DIFF }

    private SetCommands() {
    }

    static void register(CommandTable t) {
        int w = WRITE | DENYOOM;
        t.add("sadd", -3, w | FAST, 1, 1, 1, SetCommands::sadd);
        t.add("srem", -3, WRITE | FAST, 1, 1, 1, SetCommands::srem);
        t.add("smembers", 2, READONLY, 1, 1, 1, (c, a) -> {
            SetValue s = Util.set(Util.read(c, key(a[1])));
            reply(c, s);
        });
        t.add("sismember", 3, READONLY | FAST, 1, 1, 1, (c, a) -> {
            SetValue s = Util.set(Util.read(c, key(a[1])));
            c.integer(s != null && s.contains(ByteString.of(a[2])) ? 1 : 0);
        });
        t.add("smismember", -3, READONLY | FAST, 1, 1, 1, (c, a) -> {
            SetValue s = Util.set(Util.read(c, key(a[1])));
            c.array(a.length - 2);
            for (int i = 2; i < a.length; i++) {
                c.integer(s != null && s.contains(ByteString.of(a[i])) ? 1 : 0);
            }
        });
        t.add("scard", 2, READONLY | FAST, 1, 1, 1, (c, a) -> {
            SetValue s = Util.set(Util.read(c, key(a[1])));
            c.integer(s == null ? 0 : s.size());
        });
        t.add("spop", -2, WRITE | FAST, 1, 1, 1, SetCommands::spop);
        t.add("srandmember", -2, READONLY, 1, 1, 1, SetCommands::srandmember);
        t.add("smove", 4, WRITE | FAST, 1, 2, 1, SetCommands::smove);
        t.add("sinter", -2, READONLY, 1, -1, 1, (c, a) -> algebra(c, a, 1, Op.INTER, null));
        t.add("sunion", -2, READONLY, 1, -1, 1, (c, a) -> algebra(c, a, 1, Op.UNION, null));
        t.add("sdiff", -2, READONLY, 1, -1, 1, (c, a) -> algebra(c, a, 1, Op.DIFF, null));
        t.add("sinterstore", -3, w, 1, -1, 1, (c, a) -> algebra(c, a, 2, Op.INTER, key(a[1])));
        t.add("sunionstore", -3, w, 1, -1, 1, (c, a) -> algebra(c, a, 2, Op.UNION, key(a[1])));
        t.add("sdiffstore", -3, w, 1, -1, 1, (c, a) -> algebra(c, a, 2, Op.DIFF, key(a[1])));
        t.add("sintercard", -3, READONLY, 0, 0, 0, SetCommands::sintercard);
        t.add("sscan", -3, READONLY, 1, 1, 1, SetCommands::sscan);
    }

    private static void reply(Client c, SetValue s) {
        if (s == null) {
            c.array(0);
            return;
        }
        c.array(s.size());
        for (ByteString m : s) {
            c.bulk(m);
        }
    }

    private static void sadd(Client c, byte[][] a) {
        ByteString key = key(a[1]);
        SetValue s = Util.set(c.db.lookup(key));
        if (s == null) {
            s = new SetValue();
            c.db.put(key, s);
        }
        int added = 0;
        for (int i = 2; i < a.length; i++) {
            if (s.add(ByteString.of(a[i]))) {
                added++;
            }
        }
        if (added > 0) {
            c.db.modified(key);
        }
        c.integer(added);
    }

    private static void srem(Client c, byte[][] a) {
        ByteString key = key(a[1]);
        Entry e = c.db.lookup(key);
        SetValue s = Util.set(e);
        if (s == null) {
            c.integer(0);
            return;
        }
        int removed = 0;
        for (int i = 2; i < a.length; i++) {
            if (s.remove(ByteString.of(a[i]))) {
                removed++;
            }
        }
        if (removed > 0) {
            c.db.modified(key);
            c.db.deleteIfEmpty(e, s.isEmpty());
        }
        c.integer(removed);
    }

    /** SPOP is random, so it is propagated as the SREM of the members actually removed. */
    private static void spop(Client c, byte[][] a) {
        if (a.length > 3) {
            throw CommandError.SYNTAX;
        }
        long count = -1;
        if (a.length == 3) {
            count = parseLong(a[2]);
            if (count < 0) {
                throw CommandError.NOT_POSITIVE;
            }
        }
        ByteString key = key(a[1]);
        Entry e = c.db.lookup(key);
        SetValue s = Util.set(e);
        if (s == null) {
            if (count < 0) {
                c.nullBulk();
            } else {
                c.array(0);
            }
            return;
        }
        int n = count < 0 ? 1 : (int) Math.min(count, s.size());
        List<ByteString> popped = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            ByteString m = s.random();
            s.remove(m);
            popped.add(m);
        }
        if (n > 0) {
            byte[][] prop = new byte[popped.size() + 2][];
            prop[0] = SREM;
            prop[1] = a[1];
            for (int i = 0; i < popped.size(); i++) {
                prop[i + 2] = popped.get(i).bytes();
            }
            c.server.alsoPropagateInstead(prop);
            c.db.modified(key);
            c.db.deleteIfEmpty(e, s.isEmpty());
        }
        if (count < 0) {
            c.bulk(popped.get(0));
        } else {
            c.array(popped.size());
            for (ByteString m : popped) {
                c.bulk(m);
            }
        }
    }

    private static void srandmember(Client c, byte[][] a) {
        if (a.length > 3) {
            throw CommandError.SYNTAX;
        }
        SetValue s = Util.set(Util.read(c, key(a[1])));
        if (a.length == 2) {
            ByteString m = s == null ? null : s.random();
            c.bulkOrNull(m == null ? null : m.bytes());
            return;
        }
        long count = parseLong(a[2]);
        if (s == null || count == 0) {
            c.array(0);
            return;
        }
        if (count < 0) {
            // repetitions allowed
            c.array((int) Math.min(-count, Integer.MAX_VALUE));
            for (long i = 0; i < -count; i++) {
                c.bulk(s.random());
            }
            return;
        }
        if (count >= s.size()) {
            reply(c, s);
            return;
        }
        // distinct members: partial Fisher-Yates over a copy of the dense array
        List<ByteString> all = new ArrayList<>(s.size());
        for (ByteString m : s) {
            all.add(m);
        }
        java.util.concurrent.ThreadLocalRandom r = java.util.concurrent.ThreadLocalRandom.current();
        c.array((int) count);
        for (int i = 0; i < count; i++) {
            int j = i + r.nextInt(all.size() - i);
            ByteString t = all.get(j);
            all.set(j, all.get(i));
            all.set(i, t);
            c.bulk(t);
        }
    }

    private static void smove(Client c, byte[][] a) {
        ByteString src = key(a[1]);
        ByteString dst = key(a[2]);
        ByteString member = ByteString.of(a[3]);
        Entry se = c.db.lookup(src);
        SetValue s = Util.set(se);
        SetValue d = Util.set(c.db.lookup(dst));
        if (s == null || !s.contains(member)) {
            c.integer(0);
            return;
        }
        if (src.equals(dst)) {
            c.integer(1);
            return;
        }
        s.remove(member);
        c.db.modified(src);
        c.db.deleteIfEmpty(se, s.isEmpty());
        if (d == null) {
            d = new SetValue();
            c.db.put(dst, d);
        }
        d.add(member);
        c.db.modified(dst);
        c.integer(1);
    }

    private static SetValue compute(Client c, byte[][] a, int from, Op op) {
        List<SetValue> sets = new ArrayList<>();
        for (int i = from; i < a.length; i++) {
            sets.add(Util.set(Util.read(c, key(a[i])))); // may be null for missing keys
        }
        SetValue out = new SetValue();
        switch (op) {
            case UNION -> {
                for (SetValue s : sets) {
                    if (s != null) {
                        for (ByteString m : s) {
                            out.add(m);
                        }
                    }
                }
            }
            case INTER -> {
                if (sets.contains(null)) {
                    return out;
                }
                // iterate the smallest set, probe the others
                List<SetValue> sorted = new ArrayList<>(sets);
                sorted.sort(Comparator.comparingInt(SetValue::size));
                outer:
                for (ByteString m : sorted.get(0)) {
                    for (int i = 1; i < sorted.size(); i++) {
                        if (!sorted.get(i).contains(m)) {
                            continue outer;
                        }
                    }
                    out.add(m);
                }
            }
            case DIFF -> {
                SetValue first = sets.get(0);
                if (first == null) {
                    return out;
                }
                outer:
                for (ByteString m : first) {
                    for (int i = 1; i < sets.size(); i++) {
                        SetValue other = sets.get(i);
                        if (other != null && other.contains(m)) {
                            continue outer;
                        }
                    }
                    out.add(m);
                }
            }
        }
        return out;
    }

    private static void algebra(Client c, byte[][] a, int from, Op op, ByteString dest) {
        SetValue result = compute(c, a, from, op);
        if (dest == null) {
            reply(c, result);
            return;
        }
        boolean existed = c.db.delete(dest);
        if (!result.isEmpty()) {
            c.db.put(dest, result);
        } else if (existed) {
            c.server.alsoPropagateInstead(DEL, dest.bytes());
        }
        c.integer(result.size());
    }

    /** SINTERCARD numkeys key [key ...] [LIMIT limit] */
    private static void sintercard(Client c, byte[][] a) {
        long numkeys = parseLong(a[1]);
        if (numkeys <= 0) {
            throw new CommandError("ERR numkeys should be greater than 0");
        }
        if (numkeys > a.length - 2) {
            throw new CommandError("ERR Number of keys can't be greater than number of args");
        }
        long limit = 0;
        int end = 2 + (int) numkeys;
        if (end < a.length) {
            if (end + 2 != a.length || !Util.is(a[end], "limit")) {
                throw CommandError.SYNTAX;
            }
            limit = parseLong(a[end + 1]);
            if (limit < 0) {
                throw new CommandError("ERR LIMIT can't be negative");
            }
        }
        byte[][] keys = java.util.Arrays.copyOfRange(a, 0, end);
        SetValue result = compute(c, keys, 2, Op.INTER);
        c.integer(limit > 0 ? Math.min(limit, result.size()) : result.size());
    }

    /**
     * SSCAN with a real cursor: the set's dense array is walked from the top down, the same trick SCAN
     * uses, so members present for the whole scan are always returned.
     */
    private static void sscan(Client c, byte[][] a) {
        long cursor = KeyCommands.parseCursor(a[2]);
        KeyCommands.ScanOptions o = KeyCommands.ScanOptions.parse(a, 3, false);
        SetValue s = Util.set(Util.read(c, key(a[1])));
        List<ByteString> out = new ArrayList<>();
        long next = 0;
        if (s != null) {
            int idx = cursor == 0 ? s.size() - 1 : (int) Math.min(cursor - 1, s.size() - 1L);
            int visited = 0;
            while (idx >= 0 && visited < o.count) {
                ByteString m = s.at(idx--);
                visited++;
                if (o.match == null || Glob.match(o.match, m.bytes())) {
                    out.add(m);
                }
            }
            next = idx < 0 ? 0 : idx + 1L;
        }
        c.array(2);
        c.bulk(Long.toString(next));
        c.array(out.size());
        for (ByteString m : out) {
            c.bulk(m);
        }
    }
}
