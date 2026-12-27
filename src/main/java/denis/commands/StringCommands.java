package denis.commands;

import denis.db.Database;
import denis.db.Entry;
import denis.server.Client;
import denis.util.ByteString;
import denis.util.Numbers;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static denis.commands.Command.DENYOOM;
import static denis.commands.Command.FAST;
import static denis.commands.Command.READONLY;
import static denis.commands.Command.WRITE;
import static denis.commands.Util.b;
import static denis.commands.Util.is;
import static denis.commands.Util.key;
import static denis.commands.Util.parseLong;

/** String commands: GET/SET and friends, counters, APPEND, ranges. */
final class StringCommands {
    private static final byte[] SET = b("SET");
    private static final byte[] PXAT = b("PXAT");
    private static final byte[] KEEPTTL = b("KEEPTTL");
    private static final byte[] PEXPIREAT = b("PEXPIREAT");
    private static final byte[] PERSIST = b("PERSIST");
    private static final byte[] DEL = b("DEL");
    static final long MAX_STRING = 512L * 1024 * 1024;

    private StringCommands() {
    }

    static void register(CommandTable t) {
        int w = WRITE | DENYOOM;
        t.add("get", 2, READONLY | FAST, 1, 1, 1, StringCommands::get);
        t.add("set", -3, w, 1, 1, 1, StringCommands::set);
        t.add("setnx", 3, w | FAST, 1, 1, 1, StringCommands::setnx);
        t.add("setex", 4, w, 1, 1, 1, (c, a) -> setWithTtl(c, a, 1000));
        t.add("psetex", 4, w, 1, 1, 1, (c, a) -> setWithTtl(c, a, 1));
        t.add("getset", 3, w | FAST, 1, 1, 1, StringCommands::getset);
        t.add("getdel", 2, WRITE | FAST, 1, 1, 1, StringCommands::getdel);
        t.add("getex", -2, WRITE | FAST, 1, 1, 1, StringCommands::getex);
        t.add("mget", -2, READONLY | FAST, 1, -1, 1, StringCommands::mget);
        t.add("mset", -3, w, 1, -1, 2, StringCommands::mset);
        t.add("msetnx", -3, w, 1, -1, 2, StringCommands::msetnx);
        t.add("incr", 2, w | FAST, 1, 1, 1, (c, a) -> incrBy(c, key(a[1]), 1));
        t.add("decr", 2, w | FAST, 1, 1, 1, (c, a) -> incrBy(c, key(a[1]), -1));
        t.add("incrby", 3, w | FAST, 1, 1, 1, (c, a) -> incrBy(c, key(a[1]), parseLong(a[2])));
        t.add("decrby", 3, w | FAST, 1, 1, 1, (c, a) -> {
            long by = parseLong(a[2]);
            if (by == Long.MIN_VALUE) {
                throw new CommandError("ERR decrement would overflow");
            }
            incrBy(c, key(a[1]), -by);
        });
        t.add("incrbyfloat", 3, w | FAST, 1, 1, 1, StringCommands::incrbyfloat);
        t.add("append", 3, w | FAST, 1, 1, 1, StringCommands::append);
        t.add("strlen", 2, READONLY | FAST, 1, 1, 1, (c, a) -> {
            byte[] v = Util.readString(c, key(a[1]));
            c.integer(v == null ? 0 : v.length);
        });
        t.add("getrange", 4, READONLY, 1, 1, 1, StringCommands::getrange);
        t.add("substr", 4, READONLY, 1, 1, 1, StringCommands::getrange);
        t.add("setrange", 4, w, 1, 1, 1, StringCommands::setrange);
    }

    private static void get(Client c, byte[][] a) {
        c.bulkOrNull(Util.readString(c, key(a[1])));
    }

    /** SET key value [NX|XX] [GET] [EX s|PX ms|EXAT ts|PXAT ms-ts|KEEPTTL] */
    private static void set(Client c, byte[][] a) {
        boolean nx = false;
        boolean xx = false;
        boolean get = false;
        boolean keepTtl = false;
        long expireAt = -1;
        for (int i = 3; i < a.length; i++) {
            byte[] opt = a[i];
            if (is(opt, "nx") && !xx) {
                nx = true;
            } else if (is(opt, "xx") && !nx) {
                xx = true;
            } else if (is(opt, "get")) {
                get = true;
            } else if (is(opt, "keepttl") && expireAt < 0) {
                keepTtl = true;
            } else if ((is(opt, "ex") || is(opt, "px") || is(opt, "exat") || is(opt, "pxat"))
                    && !keepTtl && expireAt < 0 && i + 1 < a.length) {
                long n = parseLong(a[++i]);
                expireAt = absoluteExpire(c, opt, n, "set");
            } else {
                throw CommandError.SYNTAX;
            }
        }
        Database db = c.db;
        ByteString key = key(a[1]);
        Entry e = db.lookup(key);
        byte[] old = null;
        if (get && e != null) {
            if (!(e.value instanceof byte[] v)) {
                throw CommandError.WRONGTYPE;
            }
            old = v;
        }
        if ((nx && e != null) || (xx && e == null)) {
            if (get) {
                c.bulkOrNull(old);
            } else {
                c.nullBulk();
            }
            return;
        }
        Entry ne = keepTtl ? db.putKeepTtl(key, a[2]) : db.put(key, a[2]);
        if (expireAt >= 0) {
            db.setExpire(ne, expireAt);
            c.server.alsoPropagateInstead(SET, a[1], a[2], PXAT, Numbers.longBytes(expireAt));
        } else if (keepTtl) {
            c.server.alsoPropagateInstead(SET, a[1], a[2], KEEPTTL);
        } else {
            c.server.alsoPropagateInstead(SET, a[1], a[2]);
        }
        if (get) {
            c.bulkOrNull(old);
        } else {
            c.ok();
        }
    }

    /** Converts EX/PX/EXAT/PXAT arguments to an absolute unix-ms deadline, validating the range. */
    static long absoluteExpire(Client c, byte[] unit, long n, String cmd) {
        CommandError invalid = new CommandError("ERR invalid expire time in '" + cmd + "' command");
        if (n <= 0) {
            throw invalid;
        }
        boolean seconds = is(unit, "ex") || is(unit, "exat");
        boolean relative = is(unit, "ex") || is(unit, "px");
        if (seconds) {
            if (n > Long.MAX_VALUE / 1000) {
                throw invalid;
            }
            n *= 1000;
        }
        if (relative) {
            if (n > Long.MAX_VALUE - c.server.now()) {
                throw invalid;
            }
            n += c.server.now();
        }
        return n;
    }

    private static void setnx(Client c, byte[][] a) {
        ByteString key = key(a[1]);
        if (c.db.lookup(key) != null) {
            c.integer(0);
            return;
        }
        c.db.put(key, a[2]);
        c.integer(1);
    }

    private static void setWithTtl(Client c, byte[][] a, long unitMs) {
        long n = parseLong(a[2]);
        String cmd = unitMs == 1000 ? "setex" : "psetex";
        long at = absoluteExpire(c, unitMs == 1000 ? b("ex") : b("px"), n, cmd);
        Entry e = c.db.put(key(a[1]), a[3]);
        c.db.setExpire(e, at);
        c.server.alsoPropagateInstead(SET, a[1], a[3], PXAT, Numbers.longBytes(at));
        c.ok();
    }

    private static void getset(Client c, byte[][] a) {
        ByteString key = key(a[1]);
        byte[] old = Util.readString(c, key);
        c.db.put(key, a[2]);
        c.server.alsoPropagateInstead(SET, a[1], a[2]);
        c.bulkOrNull(old);
    }

    private static void getdel(Client c, byte[][] a) {
        ByteString key = key(a[1]);
        byte[] v = Util.readString(c, key);
        if (v != null) {
            c.db.delete(key);
            c.server.alsoPropagateInstead(DEL, a[1]);
        }
        c.bulkOrNull(v);
    }

    /** GETEX key [EX s|PX ms|EXAT ts|PXAT ms-ts|PERSIST] */
    private static void getex(Client c, byte[][] a) {
        long expireAt = -1;
        boolean persist = false;
        for (int i = 2; i < a.length; i++) {
            if (is(a[i], "persist") && expireAt < 0 && !persist) {
                persist = true;
            } else if ((is(a[i], "ex") || is(a[i], "px") || is(a[i], "exat") || is(a[i], "pxat"))
                    && expireAt < 0 && !persist && i + 1 < a.length) {
                expireAt = absoluteExpire(c, a[i], parseLong(a[i + 1]), "getex");
                i++;
            } else {
                throw CommandError.SYNTAX;
            }
        }
        ByteString key = key(a[1]);
        Entry e = Util.read(c, key);
        if (e == null) {
            c.nullBulk();
            return;
        }
        if (!(e.value instanceof byte[] v)) {
            throw CommandError.WRONGTYPE;
        }
        if (expireAt >= 0) {
            c.db.setExpire(e, expireAt);
            c.db.modified(key);
            c.server.alsoPropagateInstead(PEXPIREAT, a[1], Numbers.longBytes(expireAt));
        } else if (persist && c.db.clearExpire(e)) {
            c.db.modified(key);
            c.server.alsoPropagateInstead(PERSIST, a[1]);
        }
        c.bulk(v);
    }

    private static void mget(Client c, byte[][] a) {
        c.array(a.length - 1);
        for (int i = 1; i < a.length; i++) {
            Entry e = Util.read(c, key(a[i]));
            if (e != null && e.value instanceof byte[] v) {
                c.bulk(v);
            } else {
                c.nullBulk();
            }
        }
    }

    private static void mset(Client c, byte[][] a) {
        if (a.length % 2 == 0) {
            throw new CommandError("ERR wrong number of arguments for 'mset' command");
        }
        for (int i = 1; i < a.length; i += 2) {
            c.db.put(key(a[i]), a[i + 1]);
        }
        c.ok();
    }

    private static void msetnx(Client c, byte[][] a) {
        if (a.length % 2 == 0) {
            throw new CommandError("ERR wrong number of arguments for 'msetnx' command");
        }
        for (int i = 1; i < a.length; i += 2) {
            if (c.db.lookup(key(a[i])) != null) {
                c.integer(0);
                return;
            }
        }
        for (int i = 1; i < a.length; i += 2) {
            c.db.put(key(a[i]), a[i + 1]);
        }
        c.integer(1);
    }

    private static void incrBy(Client c, ByteString key, long by) {
        Entry e = c.db.lookup(key);
        long cur = 0;
        if (e != null) {
            if (!(e.value instanceof byte[] v)) {
                throw CommandError.WRONGTYPE;
            }
            Long parsed = Numbers.parseLong(v);
            if (parsed == null) {
                throw CommandError.NOT_INTEGER;
            }
            cur = parsed;
        }
        if ((by > 0 && cur > Long.MAX_VALUE - by) || (by < 0 && cur < Long.MIN_VALUE - by)) {
            throw CommandError.OVERFLOW;
        }
        long next = cur + by;
        byte[] value = Numbers.longBytes(next);
        if (e != null) {
            e.value = value; // in place, so the TTL is kept
            c.db.modified(key);
        } else {
            c.db.put(key, value);
        }
        c.integer(next);
    }

    private static void incrbyfloat(Client c, byte[][] a) {
        ByteString key = key(a[1]);
        double by = Util.parseDouble(a[2]);
        Entry e = c.db.lookup(key);
        double cur = 0;
        if (e != null) {
            if (!(e.value instanceof byte[] v)) {
                throw CommandError.WRONGTYPE;
            }
            Double parsed = Numbers.parseDouble(v);
            if (parsed == null) {
                throw CommandError.NOT_FLOAT;
            }
            cur = parsed;
        }
        double next = cur + by;
        if (Double.isNaN(next) || Double.isInfinite(next)) {
            throw new CommandError("ERR increment would produce NaN or Infinity");
        }
        byte[] value = b(plain(next));
        if (e != null) {
            e.value = value;
            c.db.modified(key);
        } else {
            c.db.put(key, value);
        }
        // propagate the result, not the increment, so float rounding can never diverge
        c.server.alsoPropagateInstead(SET, a[1], value, KEEPTTL);
        c.bulk(value);
    }

    /** INCRBYFLOAT output: plain decimal notation, no exponent, no trailing zeros. */
    static String plain(double d) {
        if (d == Math.rint(d) && Math.abs(d) < 1e15) {
            return Long.toString((long) d);
        }
        return new BigDecimal(Double.toString(d)).stripTrailingZeros().toPlainString();
    }

    private static void append(Client c, byte[][] a) {
        ByteString key = key(a[1]);
        Entry e = c.db.lookup(key);
        if (e == null) {
            c.db.put(key, a[2]);
            c.integer(a[2].length);
            return;
        }
        if (!(e.value instanceof byte[] v)) {
            throw CommandError.WRONGTYPE;
        }
        if ((long) v.length + a[2].length > MAX_STRING) {
            throw new CommandError("ERR string exceeds maximum allowed size (proto-max-bulk-len)");
        }
        byte[] next = new byte[v.length + a[2].length];
        System.arraycopy(v, 0, next, 0, v.length);
        System.arraycopy(a[2], 0, next, v.length, a[2].length);
        e.value = next;
        c.db.modified(key);
        c.integer(next.length);
    }

    private static void getrange(Client c, byte[][] a) {
        long start = parseLong(a[2]);
        long end = parseLong(a[3]);
        byte[] v = Util.readString(c, key(a[1]));
        if (v == null || v.length == 0 || (start < 0 && end < 0 && start > end)) {
            c.bulk(new byte[0]);
            return;
        }
        long len = v.length;
        if (start < 0) {
            start = Math.max(0, len + start);
        }
        if (end < 0) {
            end = Math.max(0, len + end);
        }
        if (end >= len) {
            end = len - 1;
        }
        if (start > end) {
            c.bulk(new byte[0]);
            return;
        }
        c.bulk(java.util.Arrays.copyOfRange(v, (int) start, (int) end + 1));
    }

    private static void setrange(Client c, byte[][] a) {
        long offset = parseLong(a[2]);
        if (offset < 0) {
            throw new CommandError("ERR offset is out of range");
        }
        byte[] val = a[3];
        ByteString key = key(a[1]);
        Entry e = c.db.lookup(key);
        byte[] cur;
        if (e == null) {
            if (val.length == 0) {
                c.integer(0);
                return;
            }
            cur = new byte[0];
        } else {
            if (!(e.value instanceof byte[] v)) {
                throw CommandError.WRONGTYPE;
            }
            cur = v;
            if (val.length == 0) {
                c.integer(cur.length);
                return;
            }
        }
        if (offset + val.length > MAX_STRING) {
            throw new CommandError("ERR string exceeds maximum allowed size (proto-max-bulk-len)");
        }
        int needed = (int) offset + val.length;
        byte[] next = needed > cur.length ? java.util.Arrays.copyOf(cur, needed) : cur.clone();
        System.arraycopy(val, 0, next, (int) offset, val.length);
        if (e == null) {
            c.db.put(key, next);
        } else {
            e.value = next;
            c.db.modified(key);
        }
        c.integer(next.length);
    }

    static List<ByteString> keys(byte[][] a, int from) {
        List<ByteString> out = new ArrayList<>(a.length - from);
        for (int i = from; i < a.length; i++) {
            out.add(key(a[i]));
        }
        return out;
    }
}
