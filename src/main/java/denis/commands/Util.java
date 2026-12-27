package denis.commands;

import denis.db.Entry;
import denis.server.Client;
import denis.types.HashValue;
import denis.types.ListValue;
import denis.types.SetValue;
import denis.types.ZSet;
import denis.util.ByteString;
import denis.util.Numbers;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Argument parsing and typed key lookup shared by all command implementations. */
final class Util {
    private Util() {
    }

    static ByteString key(byte[] b) {
        return ByteString.of(b);
    }

    static String lower(byte[] b) {
        return new String(b, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
    }

    static boolean is(byte[] arg, String lowerWord) {
        if (arg.length != lowerWord.length()) {
            return false;
        }
        for (int i = 0; i < arg.length; i++) {
            int c = arg[i];
            if (c >= 'A' && c <= 'Z') {
                c += 32;
            }
            if (c != lowerWord.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    static long parseLong(byte[] b) {
        Long v = Numbers.parseLong(b);
        if (v == null) {
            throw CommandError.NOT_INTEGER;
        }
        return v;
    }

    static int parseInt(byte[] b) {
        long v = parseLong(b);
        if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
            throw CommandError.NOT_INTEGER;
        }
        return (int) v;
    }

    static int parsePositiveCount(byte[] b) {
        long v = parseLong(b);
        if (v < 0) {
            throw CommandError.NOT_POSITIVE;
        }
        return (int) Math.min(v, Integer.MAX_VALUE);
    }

    static double parseDouble(byte[] b) {
        Double d = Numbers.parseDouble(b);
        if (d == null) {
            throw CommandError.NOT_FLOAT;
        }
        return d;
    }

    /** Parses a blocking timeout in (possibly fractional) seconds into an absolute deadline; 0 = forever. */
    static long timeoutDeadline(Client c, byte[] b) {
        Double d = Numbers.parseDouble(b);
        if (d == null || Double.isInfinite(d)) {
            throw new CommandError("ERR timeout is not a float or out of range");
        }
        if (d < 0) {
            throw new CommandError("ERR timeout is negative");
        }
        long ms = (long) Math.ceil(d * 1000);
        return ms == 0 ? 0 : c.server.now() + ms;
    }

    // ---- typed lookups: return null for a missing key, throw WRONGTYPE for the wrong kind

    static Entry read(Client c, ByteString key) {
        Entry e = c.db.lookup(key);
        if (e == null) {
            c.server.stats.keyspaceMisses++;
        } else {
            c.server.stats.keyspaceHits++;
        }
        return e;
    }

    static byte[] readString(Client c, ByteString key) {
        Entry e = read(c, key);
        if (e == null) {
            return null;
        }
        if (e.value instanceof byte[] b) {
            return b;
        }
        throw CommandError.WRONGTYPE;
    }

    static Entry typed(Entry e, Class<?> type) {
        if (e != null && !type.isInstance(e.value)) {
            throw CommandError.WRONGTYPE;
        }
        return e;
    }

    static ListValue list(Entry e) {
        return e == null ? null : (ListValue) typed(e, ListValue.class).value;
    }

    static HashValue hash(Entry e) {
        return e == null ? null : (HashValue) typed(e, HashValue.class).value;
    }

    static SetValue set(Entry e) {
        return e == null ? null : (SetValue) typed(e, SetValue.class).value;
    }

    static ZSet zset(Entry e) {
        return e == null ? null : (ZSet) typed(e, ZSet.class).value;
    }

    static String typeName(Object v) {
        if (v instanceof byte[]) {
            return "string";
        }
        if (v instanceof ListValue) {
            return "list";
        }
        if (v instanceof HashValue) {
            return "hash";
        }
        if (v instanceof SetValue) {
            return "set";
        }
        if (v instanceof ZSet) {
            return "zset";
        }
        return "none";
    }

    /** Normalizes Redis start/end indices (negative counts from the end) against a length; null if empty. */
    static long[] range(long start, long end, long len) {
        if (start < 0) {
            start = len + start;
        }
        if (end < 0) {
            end = len + end;
        }
        if (start < 0) {
            start = 0;
        }
        if (start > end || start >= len) {
            return null;
        }
        if (end >= len) {
            end = len - 1;
        }
        return new long[]{start, end};
    }

    static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
