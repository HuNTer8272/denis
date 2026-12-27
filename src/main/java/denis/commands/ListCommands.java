package denis.commands;

import denis.db.Database;
import denis.db.Entry;
import denis.server.BlockState;
import denis.server.Client;
import denis.types.ListValue;
import denis.util.ByteString;

import java.util.ArrayList;
import java.util.List;

import static denis.commands.Command.BLOCKING;
import static denis.commands.Command.DENYOOM;
import static denis.commands.Command.FAST;
import static denis.commands.Command.READONLY;
import static denis.commands.Command.WRITE;
import static denis.commands.Util.b;
import static denis.commands.Util.is;
import static denis.commands.Util.key;
import static denis.commands.Util.parseLong;

/** List commands, including the blocking pops that park a client until another client pushes. */
public final class ListCommands {
    private static final byte[] LPOP = b("LPOP");
    private static final byte[] RPOP = b("RPOP");
    private static final byte[] LMOVE = b("LMOVE");
    private static final byte[] LEFT = b("LEFT");
    private static final byte[] RIGHT = b("RIGHT");

    private ListCommands() {
    }

    static void register(CommandTable t) {
        int w = WRITE | DENYOOM;
        t.add("lpush", -3, w | FAST, 1, 1, 1, (c, a) -> push(c, a, true, false));
        t.add("rpush", -3, w | FAST, 1, 1, 1, (c, a) -> push(c, a, false, false));
        t.add("lpushx", -3, w | FAST, 1, 1, 1, (c, a) -> push(c, a, true, true));
        t.add("rpushx", -3, w | FAST, 1, 1, 1, (c, a) -> push(c, a, false, true));
        t.add("lpop", -2, WRITE | FAST, 1, 1, 1, (c, a) -> pop(c, a, true));
        t.add("rpop", -2, WRITE | FAST, 1, 1, 1, (c, a) -> pop(c, a, false));
        t.add("llen", 2, READONLY | FAST, 1, 1, 1, (c, a) -> {
            ListValue l = Util.list(Util.read(c, key(a[1])));
            c.integer(l == null ? 0 : l.size());
        });
        t.add("lindex", 3, READONLY, 1, 1, 1, ListCommands::lindex);
        t.add("lset", 4, w, 1, 1, 1, ListCommands::lset);
        t.add("lrange", 4, READONLY, 1, 1, 1, ListCommands::lrange);
        t.add("linsert", 5, w, 1, 1, 1, ListCommands::linsert);
        t.add("lrem", 4, WRITE, 1, 1, 1, ListCommands::lrem);
        t.add("ltrim", 4, WRITE, 1, 1, 1, ListCommands::ltrim);
        t.add("lpos", -3, READONLY, 1, 1, 1, ListCommands::lpos);
        t.add("lmove", 5, w, 1, 2, 1, (c, a) -> move(c, a[1], a[2], side(a[3]), side(a[4])));
        t.add("rpoplpush", 3, w, 1, 2, 1, (c, a) -> move(c, a[1], a[2], false, true));
        t.add("blpop", -3, WRITE | BLOCKING, 1, -2, 1, (c, a) -> bpop(c, a, true));
        t.add("brpop", -3, WRITE | BLOCKING, 1, -2, 1, (c, a) -> bpop(c, a, false));
        t.add("blmove", 6, w | BLOCKING, 1, 2, 1,
                (c, a) -> bmove(c, a[1], a[2], side(a[3]), side(a[4]), a[5]));
        t.add("brpoplpush", 4, w | BLOCKING, 1, 2, 1, (c, a) -> bmove(c, a[1], a[2], false, true, a[3]));
    }

    private static boolean side(byte[] b) {
        if (is(b, "left")) {
            return true;
        }
        if (is(b, "right")) {
            return false;
        }
        throw CommandError.SYNTAX;
    }

    private static void push(Client c, byte[][] a, boolean left, boolean onlyIfExists) {
        ByteString key = key(a[1]);
        Entry e = c.db.lookup(key);
        ListValue l = Util.list(e);
        if (l == null) {
            if (onlyIfExists) {
                c.integer(0);
                return;
            }
            l = new ListValue();
            c.db.put(key, l);
        }
        for (int i = 2; i < a.length; i++) {
            if (left) {
                l.addFirst(ByteString.of(a[i]));
            } else {
                l.addLast(ByteString.of(a[i]));
            }
        }
        c.db.modified(key);
        c.db.signalReady(key);
        c.integer(l.size());
    }

    private static void pop(Client c, byte[][] a, boolean left) {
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
        ListValue l = Util.list(e);
        if (l == null) {
            if (count < 0) {
                c.nullBulk();
            } else {
                c.nullArray();
            }
            return;
        }
        if (count < 0) {
            c.bulk(left ? l.pollFirst() : l.pollLast());
        } else {
            int n = (int) Math.min(count, l.size());
            c.array(n);
            for (int i = 0; i < n; i++) {
                c.bulk(left ? l.pollFirst() : l.pollLast());
            }
            if (n == 0) {
                return;
            }
        }
        c.db.modified(key);
        c.db.deleteIfEmpty(e, l.isEmpty());
    }

    private static void lindex(Client c, byte[][] a) {
        long idx = parseLong(a[2]);
        ListValue l = Util.list(Util.read(c, key(a[1])));
        if (l == null) {
            c.nullBulk();
            return;
        }
        if (idx < 0) {
            idx += l.size();
        }
        if (idx < 0 || idx >= l.size()) {
            c.nullBulk();
        } else {
            c.bulk(l.get((int) idx));
        }
    }

    private static void lset(Client c, byte[][] a) {
        long idx = parseLong(a[2]);
        ByteString key = key(a[1]);
        ListValue l = Util.list(c.db.lookup(key));
        if (l == null) {
            throw CommandError.NO_SUCH_KEY;
        }
        if (idx < 0) {
            idx += l.size();
        }
        if (idx < 0 || idx >= l.size()) {
            throw CommandError.INDEX_OUT_OF_RANGE;
        }
        l.set((int) idx, ByteString.of(a[3]));
        c.db.modified(key);
        c.ok();
    }

    private static void lrange(Client c, byte[][] a) {
        long start = parseLong(a[2]);
        long end = parseLong(a[3]);
        ListValue l = Util.list(Util.read(c, key(a[1])));
        long[] r = l == null ? null : Util.range(start, end, l.size());
        if (r == null) {
            c.array(0);
            return;
        }
        c.array((int) (r[1] - r[0] + 1));
        for (long i = r[0]; i <= r[1]; i++) {
            c.bulk(l.get((int) i));
        }
    }

    private static void linsert(Client c, byte[][] a) {
        boolean before;
        if (is(a[2], "before")) {
            before = true;
        } else if (is(a[2], "after")) {
            before = false;
        } else {
            throw CommandError.SYNTAX;
        }
        ByteString key = key(a[1]);
        ListValue l = Util.list(c.db.lookup(key));
        if (l == null) {
            c.integer(0);
            return;
        }
        int pivot = l.indexOf(ByteString.of(a[3]));
        if (pivot < 0) {
            c.integer(-1);
            return;
        }
        l.insert(before ? pivot : pivot + 1, ByteString.of(a[4]));
        c.db.modified(key);
        c.integer(l.size());
    }

    private static void lrem(Client c, byte[][] a) {
        long count = parseLong(a[2]);
        ByteString key = key(a[1]);
        Entry e = c.db.lookup(key);
        ListValue l = Util.list(e);
        if (l == null) {
            c.integer(0);
            return;
        }
        int removed = l.removeMatching(ByteString.of(a[3]), (int) Math.min(Math.abs(count), Integer.MAX_VALUE), count < 0);
        if (removed > 0) {
            c.db.modified(key);
            c.db.deleteIfEmpty(e, l.isEmpty());
        }
        c.integer(removed);
    }

    private static void ltrim(Client c, byte[][] a) {
        long start = parseLong(a[2]);
        long end = parseLong(a[3]);
        ByteString key = key(a[1]);
        Entry e = c.db.lookup(key);
        ListValue l = Util.list(e);
        if (l == null) {
            c.ok();
            return;
        }
        long[] r = Util.range(start, end, l.size());
        if (r == null) {
            l.clear();
        } else {
            l.trim((int) r[0], (int) r[1]);
        }
        c.db.modified(key);
        c.db.deleteIfEmpty(e, l.isEmpty());
        c.ok();
    }

    /** LPOS key element [RANK rank] [COUNT num-matches] [MAXLEN len] */
    private static void lpos(Client c, byte[][] a) {
        long rank = 1;
        long count = -1;
        long maxlen = 0;
        for (int i = 3; i < a.length; i++) {
            if (is(a[i], "rank") && i + 1 < a.length) {
                rank = parseLong(a[++i]);
                if (rank == 0) {
                    throw new CommandError("ERR RANK can't be zero: use 1 to start from the first match, "
                            + "2 from the second ... or use negative to start from the end of the list");
                }
                if (rank == Long.MIN_VALUE) {
                    throw new CommandError("ERR value is out of range");
                }
            } else if (is(a[i], "count") && i + 1 < a.length) {
                count = parseLong(a[++i]);
                if (count < 0) {
                    throw new CommandError("ERR COUNT can't be negative");
                }
            } else if (is(a[i], "maxlen") && i + 1 < a.length) {
                maxlen = parseLong(a[++i]);
                if (maxlen < 0) {
                    throw new CommandError("ERR MAXLEN can't be negative");
                }
            } else {
                throw CommandError.SYNTAX;
            }
        }
        ListValue l = Util.list(Util.read(c, key(a[1])));
        List<Long> matches = new ArrayList<>();
        if (l != null) {
            ByteString target = ByteString.of(a[2]);
            int n = l.size();
            boolean fromTail = rank < 0;
            long skip = Math.abs(rank) - 1;
            long limit = count < 0 ? 1 : (count == 0 ? Long.MAX_VALUE : count);
            for (int k = 0; k < n && (maxlen == 0 || k < maxlen) && matches.size() < limit; k++) {
                int i = fromTail ? n - 1 - k : k;
                if (l.get(i).equals(target)) {
                    if (skip > 0) {
                        skip--;
                    } else {
                        matches.add((long) i);
                    }
                }
            }
        }
        if (count < 0) {
            if (matches.isEmpty()) {
                c.nullBulk();
            } else {
                c.integer(matches.get(0));
            }
            return;
        }
        c.array(matches.size());
        for (long m : matches) {
            c.integer(m);
        }
    }

    private static void move(Client c, byte[] srcArg, byte[] dstArg, boolean fromLeft, boolean toLeft) {
        ByteString src = key(srcArg);
        ByteString dst = key(dstArg);
        Entry se = c.db.lookup(src);
        ListValue sl = Util.list(se);
        if (sl == null) {
            c.nullBulk();
            return;
        }
        Util.list(c.db.lookup(dst)); // WRONGTYPE check on destination before changing anything
        ByteString v = doMove(c.db, se, sl, dst, fromLeft, toLeft);
        c.server.alsoPropagateInstead(LMOVE, srcArg, dstArg, fromLeft ? LEFT : RIGHT, toLeft ? LEFT : RIGHT);
        c.bulk(v);
    }

    private static ByteString doMove(Database db, Entry se, ListValue sl, ByteString dst,
                                     boolean fromLeft, boolean toLeft) {
        ByteString v = fromLeft ? sl.pollFirst() : sl.pollLast();
        db.modified(se.key);
        db.deleteIfEmpty(se, sl.isEmpty());
        Entry de = db.lookup(dst);
        ListValue dl;
        if (de == null) {
            dl = new ListValue();
            db.put(dst, dl);
        } else {
            dl = (ListValue) de.value;
        }
        if (toLeft) {
            dl.addFirst(v);
        } else {
            dl.addLast(v);
        }
        db.modified(dst);
        db.signalReady(dst);
        return v;
    }

    private static void bpop(Client c, byte[][] a, boolean left) {
        long deadline = Util.timeoutDeadline(c, a[a.length - 1]);
        List<ByteString> keys = new ArrayList<>();
        for (int i = 1; i < a.length - 1; i++) {
            ByteString key = key(a[i]);
            keys.add(key);
            Entry e = c.db.lookup(key);
            ListValue l = Util.list(e);
            if (l != null && !l.isEmpty()) {
                ByteString v = left ? l.pollFirst() : l.pollLast();
                c.db.modified(key);
                c.db.deleteIfEmpty(e, l.isEmpty());
                c.server.alsoPropagateInstead(left ? LPOP : RPOP, a[i]);
                c.array(2);
                c.bulk(key);
                c.bulk(v);
                return;
            }
        }
        if (c.server.isInExec() || c.is(Client.FLAG_FAKE)) {
            c.nullArray(); // inside a transaction blocking would freeze the server, so time out at once
            return;
        }
        c.server.block(c, BlockState.list(c.db, keys, deadline, left, null, false));
    }

    private static void bmove(Client c, byte[] src, byte[] dst, boolean fromLeft, boolean toLeft, byte[] timeout) {
        long deadline = Util.timeoutDeadline(c, timeout);
        Entry se = c.db.lookup(key(src));
        ListValue sl = Util.list(se);
        if (sl != null && !sl.isEmpty()) {
            move(c, src, dst, fromLeft, toLeft);
            return;
        }
        if (c.server.isInExec() || c.is(Client.FLAG_FAKE)) {
            c.nullBulk();
            return;
        }
        c.server.block(c, BlockState.list(c.db, List.of(key(src)), deadline, fromLeft, key(dst), toLeft));
    }

    /**
     * Serves one blocked client from a list that just received elements. Called by the server after the
     * pushing command finished, oldest waiter first. Returns false if the list cannot serve this client.
     */
    public static boolean serveBlocked(Client bc, Database db, Entry e) {
        if (!(e.value instanceof ListValue l) || l.isEmpty() || bc.blocked == null) {
            return false;
        }
        BlockState s = bc.blocked;
        if (s.moveTarget == null) {
            ByteString v = s.popLeft ? l.pollFirst() : l.pollLast();
            db.modified(e.key);
            db.deleteIfEmpty(e, l.isEmpty());
            bc.array(2);
            bc.bulk(e.key);
            bc.bulk(v);
            bc.server.propagate(db.id, new byte[][]{s.popLeft ? LPOP : RPOP, e.key.bytes()});
            return true;
        }
        Entry de = db.lookup(s.moveTarget);
        if (de != null && !(de.value instanceof ListValue)) {
            bc.error(CommandError.WRONGTYPE.getMessage());
            return true;
        }
        ByteString v = doMove(db, e, l, s.moveTarget, s.popLeft, s.pushLeft);
        bc.bulk(v);
        bc.server.propagate(db.id, new byte[][]{LMOVE, e.key.bytes(), s.moveTarget.bytes(),
                s.popLeft ? LEFT : RIGHT, s.pushLeft ? LEFT : RIGHT});
        return true;
    }
}
