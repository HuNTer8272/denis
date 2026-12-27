package denis.commands;

import denis.db.Entry;
import denis.server.Client;
import denis.types.ScoreRange;
import denis.types.SetValue;
import denis.types.SkipList;
import denis.types.ZSet;
import denis.util.ByteString;
import denis.util.Glob;
import denis.util.Numbers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static denis.commands.Command.DENYOOM;
import static denis.commands.Command.FAST;
import static denis.commands.Command.READONLY;
import static denis.commands.Command.WRITE;
import static denis.commands.Util.b;
import static denis.commands.Util.is;
import static denis.commands.Util.key;
import static denis.commands.Util.parseLong;

/** Sorted set commands, backed by {@link ZSet} (hash map + skip list). */
final class ZSetCommands {
    private static final byte[] ZADD = b("ZADD");
    private static final byte[] ZREM = b("ZREM");
    private static final byte[] DEL = b("DEL");

    private ZSetCommands() {
    }

    static void register(CommandTable t) {
        int w = WRITE | DENYOOM;
        t.add("zadd", -4, w | FAST, 1, 1, 1, ZSetCommands::zadd);
        t.add("zincrby", 4, w | FAST, 1, 1, 1, ZSetCommands::zincrby);
        t.add("zrem", -3, WRITE | FAST, 1, 1, 1, ZSetCommands::zrem);
        t.add("zscore", 3, READONLY | FAST, 1, 1, 1, (c, a) -> {
            ZSet z = Util.zset(Util.read(c, key(a[1])));
            Double s = z == null ? null : z.score(ByteString.of(a[2]));
            if (s == null) {
                c.nullBulk();
            } else {
                c.bulkDouble(s);
            }
        });
        t.add("zmscore", -3, READONLY | FAST, 1, 1, 1, (c, a) -> {
            ZSet z = Util.zset(Util.read(c, key(a[1])));
            c.array(a.length - 2);
            for (int i = 2; i < a.length; i++) {
                Double s = z == null ? null : z.score(ByteString.of(a[i]));
                if (s == null) {
                    c.nullBulk();
                } else {
                    c.bulkDouble(s);
                }
            }
        });
        t.add("zcard", 2, READONLY | FAST, 1, 1, 1, (c, a) -> {
            ZSet z = Util.zset(Util.read(c, key(a[1])));
            c.integer(z == null ? 0 : z.size());
        });
        t.add("zcount", 4, READONLY | FAST, 1, 1, 1, ZSetCommands::zcount);
        t.add("zrank", -3, READONLY | FAST, 1, 1, 1, (c, a) -> zrank(c, a, false));
        t.add("zrevrank", -3, READONLY | FAST, 1, 1, 1, (c, a) -> zrank(c, a, true));
        t.add("zrange", -4, READONLY, 1, 1, 1, ZSetCommands::zrange);
        t.add("zrevrange", -4, READONLY, 1, 1, 1, (c, a) -> legacyRange(c, a, false, true));
        t.add("zrangebyscore", -4, READONLY, 1, 1, 1, (c, a) -> legacyRange(c, a, true, false));
        t.add("zrevrangebyscore", -4, READONLY, 1, 1, 1, (c, a) -> legacyRange(c, a, true, true));
        t.add("zpopmin", -2, WRITE | FAST, 1, 1, 1, (c, a) -> zpop(c, a, false));
        t.add("zpopmax", -2, WRITE | FAST, 1, 1, 1, (c, a) -> zpop(c, a, true));
        t.add("zremrangebyrank", 4, WRITE, 1, 1, 1, ZSetCommands::zremrangebyrank);
        t.add("zremrangebyscore", 4, WRITE, 1, 1, 1, ZSetCommands::zremrangebyscore);
        t.add("zunionstore", -4, w, 1, 1, 1, (c, a) -> combine(c, a, true, true));
        t.add("zinterstore", -4, w, 1, 1, 1, (c, a) -> combine(c, a, false, true));
        t.add("zunion", -3, READONLY, 0, 0, 0, (c, a) -> combine(c, a, true, false));
        t.add("zinter", -3, READONLY, 0, 0, 0, (c, a) -> combine(c, a, false, false));
        t.add("zscan", -3, READONLY, 1, 1, 1, ZSetCommands::zscan);
    }

    private static ZSet getOrCreate(Client c, ByteString key) {
        ZSet z = Util.zset(c.db.lookup(key));
        if (z == null) {
            z = new ZSet();
            c.db.put(key, z);
        }
        return z;
    }

    /** ZADD key [NX|XX] [GT|LT] [CH] [INCR] score member [score member ...] */
    private static void zadd(Client c, byte[][] a) {
        boolean nx = false;
        boolean xx = false;
        boolean gt = false;
        boolean lt = false;
        boolean ch = false;
        boolean incr = false;
        int i = 2;
        for (; i < a.length; i++) {
            if (is(a[i], "nx")) {
                nx = true;
            } else if (is(a[i], "xx")) {
                xx = true;
            } else if (is(a[i], "gt")) {
                gt = true;
            } else if (is(a[i], "lt")) {
                lt = true;
            } else if (is(a[i], "ch")) {
                ch = true;
            } else if (is(a[i], "incr")) {
                incr = true;
            } else {
                break;
            }
        }
        int pairs = a.length - i;
        if (pairs == 0 || pairs % 2 != 0) {
            throw CommandError.SYNTAX;
        }
        if (nx && xx) {
            throw new CommandError("ERR XX and NX options at the same time are not compatible");
        }
        if ((gt && nx) || (lt && nx) || (gt && lt)) {
            throw new CommandError("ERR GT, LT, and/or NX options at the same time are not compatible");
        }
        if (incr && pairs != 2) {
            throw new CommandError("ERR INCR option supports a single increment-element pair");
        }
        double[] scores = new double[pairs / 2];
        for (int k = 0; k < scores.length; k++) {
            scores[k] = Util.parseDouble(a[i + 2 * k]);
        }
        ByteString key = key(a[1]);
        ZSet z = Util.zset(c.db.lookup(key));
        int added = 0;
        int changed = 0;
        Double incrResult = null;
        for (int k = 0; k < scores.length; k++) {
            ByteString member = ByteString.of(a[i + 2 * k + 1]);
            double score = scores[k];
            Double cur = z == null ? null : z.score(member);
            if (cur != null) {
                if (nx) {
                    continue;
                }
                double next = incr ? cur + score : score;
                if (Double.isNaN(next)) {
                    throw new CommandError("ERR resulting score is not a number (NaN)");
                }
                if ((lt && next >= cur) || (gt && next <= cur)) {
                    continue;
                }
                if (next != cur) {
                    z.put(member, next);
                    changed++;
                }
                incrResult = next;
            } else {
                if (xx) {
                    continue;
                }
                if (z == null) {
                    z = getOrCreate(c, key);
                }
                z.put(member, score);
                added++;
                incrResult = score;
            }
        }
        if (added + changed > 0) {
            c.db.modified(key);
        }
        if (incr) {
            if (incrResult == null) {
                c.nullBulk();
            } else {
                c.bulkDouble(incrResult);
                c.server.alsoPropagateInstead(ZADD, a[1], Numbers.doubleBytes(incrResult), a[a.length - 1]);
            }
        } else {
            c.integer(ch ? added + changed : added);
        }
    }

    private static void zincrby(Client c, byte[][] a) {
        double by = Util.parseDouble(a[2]);
        ByteString key = key(a[1]);
        ByteString member = ByteString.of(a[3]);
        ZSet existing = Util.zset(c.db.lookup(key));
        Double cur = existing == null ? null : existing.score(member);
        double next = (cur == null ? 0 : cur) + by;
        if (Double.isNaN(next)) {
            throw new CommandError("ERR resulting score is not a number (NaN)");
        }
        getOrCreate(c, key).put(member, next);
        c.db.modified(key);
        c.server.alsoPropagateInstead(ZADD, a[1], Numbers.doubleBytes(next), a[3]);
        c.bulkDouble(next);
    }

    private static void zrem(Client c, byte[][] a) {
        ByteString key = key(a[1]);
        Entry e = c.db.lookup(key);
        ZSet z = Util.zset(e);
        if (z == null) {
            c.integer(0);
            return;
        }
        int removed = 0;
        for (int i = 2; i < a.length; i++) {
            if (z.remove(ByteString.of(a[i]))) {
                removed++;
            }
        }
        if (removed > 0) {
            c.db.modified(key);
            c.db.deleteIfEmpty(e, z.isEmpty());
        }
        c.integer(removed);
    }

    private static void zcount(Client c, byte[][] a) {
        ScoreRange r = ScoreRange.parse(a[2], a[3]);
        ZSet z = Util.zset(Util.read(c, key(a[1])));
        if (z == null) {
            c.integer(0);
            return;
        }
        SkipList.Node first = z.list().firstInRange(r);
        if (first == null) {
            c.integer(0);
            return;
        }
        SkipList.Node last = z.list().lastInRange(r);
        // ranks make this O(log n) instead of walking the range
        long count = z.list().rank(last.score(), last.member()) - z.list().rank(first.score(), first.member()) + 1;
        c.integer(count);
    }

    private static void zrank(Client c, byte[][] a, boolean reverse) {
        boolean withScore = false;
        if (a.length == 4 && is(a[3], "withscore")) {
            withScore = true;
        } else if (a.length != 3) {
            throw CommandError.SYNTAX;
        }
        ZSet z = Util.zset(Util.read(c, key(a[1])));
        ByteString member = ByteString.of(a[2]);
        long rank = z == null ? -1 : z.rank(member, reverse);
        if (rank < 0) {
            if (withScore) {
                c.nullArray();
            } else {
                c.nullBulk();
            }
            return;
        }
        if (withScore) {
            c.array(2);
            c.integer(rank);
            c.bulkDouble(z.score(member));
        } else {
            c.integer(rank);
        }
    }

    /** ZRANGE key start stop [BYSCORE] [REV] [LIMIT offset count] [WITHSCORES] */
    private static void zrange(Client c, byte[][] a) {
        boolean byScore = false;
        boolean rev = false;
        boolean withScores = false;
        long offset = 0;
        long count = -1;
        boolean limit = false;
        for (int i = 4; i < a.length; i++) {
            if (is(a[i], "byscore")) {
                byScore = true;
            } else if (is(a[i], "bylex")) {
                throw new CommandError("ERR BYLEX is not supported by Denis");
            } else if (is(a[i], "rev")) {
                rev = true;
            } else if (is(a[i], "withscores")) {
                withScores = true;
            } else if (is(a[i], "limit") && i + 2 < a.length) {
                offset = parseLong(a[i + 1]);
                count = parseLong(a[i + 2]);
                limit = true;
                i += 2;
            } else {
                throw CommandError.SYNTAX;
            }
        }
        if (limit && !byScore) {
            throw new CommandError("ERR syntax error, LIMIT is only supported in combination with either BYSCORE or BYLEX");
        }
        if (byScore) {
            // with REV the arguments come as (max, min)
            ScoreRange r = rev ? ScoreRange.parse(a[3], a[2]) : ScoreRange.parse(a[2], a[3]);
            rangeByScore(c, key(a[1]), r, rev, withScores, offset, count);
        } else {
            rangeByRank(c, key(a[1]), parseLong(a[2]), parseLong(a[3]), rev, withScores);
        }
    }

    /** ZREVRANGE / ZRANGEBYSCORE / ZREVRANGEBYSCORE with their older argument shapes. */
    private static void legacyRange(Client c, byte[][] a, boolean byScore, boolean rev) {
        boolean withScores = false;
        long offset = 0;
        long count = -1;
        for (int i = 4; i < a.length; i++) {
            if (is(a[i], "withscores")) {
                withScores = true;
            } else if (byScore && is(a[i], "limit") && i + 2 < a.length) {
                offset = parseLong(a[i + 1]);
                count = parseLong(a[i + 2]);
                i += 2;
            } else {
                throw CommandError.SYNTAX;
            }
        }
        if (byScore) {
            ScoreRange r = rev ? ScoreRange.parse(a[3], a[2]) : ScoreRange.parse(a[2], a[3]);
            rangeByScore(c, key(a[1]), r, rev, withScores, offset, count);
        } else {
            rangeByRank(c, key(a[1]), parseLong(a[2]), parseLong(a[3]), rev, withScores);
        }
    }

    private static void rangeByRank(Client c, ByteString key, long start, long end, boolean rev, boolean withScores) {
        ZSet z = Util.zset(Util.read(c, key));
        long[] r = z == null ? null : Util.range(start, end, z.size());
        if (r == null) {
            c.array(0);
            return;
        }
        int n = (int) (r[1] - r[0] + 1);
        SkipList list = z.list();
        // jump straight to the first rank in O(log n), then walk
        SkipList.Node node = rev ? list.byRank(list.length() - r[0]) : list.byRank(r[0] + 1);
        c.array(withScores ? n * 2 : n);
        for (int i = 0; i < n && node != null; i++) {
            c.bulk(node.member());
            if (withScores) {
                c.bulkDouble(node.score());
            }
            node = rev ? node.prev() : node.next();
        }
    }

    private static void rangeByScore(Client c, ByteString key, ScoreRange r, boolean rev, boolean withScores,
                                     long offset, long count) {
        ZSet z = Util.zset(Util.read(c, key));
        List<SkipList.Node> out = new ArrayList<>();
        if (z != null && offset >= 0) {
            SkipList.Node node = rev ? z.list().lastInRange(r) : z.list().firstInRange(r);
            while (node != null && offset > 0) {
                node = rev ? node.prev() : node.next();
                offset--;
            }
            while (node != null && count != 0 && r.contains(node.score())) {
                out.add(node);
                node = rev ? node.prev() : node.next();
                if (count > 0) {
                    count--;
                }
            }
        }
        c.array(withScores ? out.size() * 2 : out.size());
        for (SkipList.Node n : out) {
            c.bulk(n.member());
            if (withScores) {
                c.bulkDouble(n.score());
            }
        }
    }

    private static void zpop(Client c, byte[][] a, boolean max) {
        if (a.length > 3) {
            throw CommandError.SYNTAX;
        }
        long count = 1;
        if (a.length == 3) {
            count = parseLong(a[2]);
            if (count < 0) {
                throw CommandError.NOT_POSITIVE;
            }
        }
        ByteString key = key(a[1]);
        Entry e = c.db.lookup(key);
        ZSet z = Util.zset(e);
        if (z == null || count == 0) {
            c.array(0);
            return;
        }
        int n = (int) Math.min(count, z.size());
        List<SkipList.Node> popped = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            SkipList.Node node = max ? z.list().last() : z.list().first();
            popped.add(node);
            z.remove(node.member());
        }
        byte[][] prop = new byte[n + 2][];
        prop[0] = ZREM;
        prop[1] = a[1];
        c.array(n * 2);
        for (int i = 0; i < n; i++) {
            SkipList.Node node = popped.get(i);
            prop[i + 2] = node.member().bytes();
            c.bulk(node.member());
            c.bulkDouble(node.score());
        }
        c.db.modified(key);
        c.db.deleteIfEmpty(e, z.isEmpty());
        c.server.alsoPropagateInstead(prop);
    }

    private static void zremrangebyrank(Client c, byte[][] a) {
        long start = parseLong(a[2]);
        long end = parseLong(a[3]);
        ByteString key = key(a[1]);
        Entry e = c.db.lookup(key);
        ZSet z = Util.zset(e);
        long[] r = z == null ? null : Util.range(start, end, z.size());
        if (r == null) {
            c.integer(0);
            return;
        }
        long removed = z.list().deleteRangeByRank(r[0] + 1, r[1] + 1, z.dict());
        if (removed > 0) {
            c.db.modified(key);
            c.db.deleteIfEmpty(e, z.isEmpty());
        }
        c.integer(removed);
    }

    private static void zremrangebyscore(Client c, byte[][] a) {
        ScoreRange r = ScoreRange.parse(a[2], a[3]);
        ByteString key = key(a[1]);
        Entry e = c.db.lookup(key);
        ZSet z = Util.zset(e);
        if (z == null || r.isEmpty()) {
            c.integer(0);
            return;
        }
        long removed = z.list().deleteRangeByScore(r, z.dict());
        if (removed > 0) {
            c.db.modified(key);
            c.db.deleteIfEmpty(e, z.isEmpty());
        }
        c.integer(removed);
    }

    /**
     * ZUNIONSTORE/ZINTERSTORE dest numkeys key... and ZUNION/ZINTER numkeys key..., with
     * [WEIGHTS w...] [AGGREGATE SUM|MIN|MAX] (and WITHSCORES for the non-store forms).
     * Plain sets take part with a score of 1, as in Redis.
     */
    private static void combine(Client c, byte[][] a, boolean union, boolean store) {
        int numIdx = store ? 2 : 1;
        long numkeys = parseLong(a[numIdx]);
        if (numkeys < 1) {
            throw new CommandError("ERR at least 1 input key is needed for '" + Util.lower(a[0]) + "' command");
        }
        if (numkeys > a.length - numIdx - 1) {
            throw CommandError.SYNTAX;
        }
        int keysStart = numIdx + 1;
        int n = (int) numkeys;
        double[] weights = new double[n];
        java.util.Arrays.fill(weights, 1);
        String aggregate = "sum";
        boolean withScores = false;
        for (int i = keysStart + n; i < a.length; i++) {
            if (is(a[i], "weights") && i + n < a.length) {
                for (int k = 0; k < n; k++) {
                    Double w = Numbers.parseDouble(a[i + 1 + k]);
                    if (w == null) {
                        throw new CommandError("ERR weight value is not a float");
                    }
                    weights[k] = w;
                }
                i += n;
            } else if (is(a[i], "aggregate") && i + 1 < a.length) {
                aggregate = Util.lower(a[++i]);
                if (!aggregate.equals("sum") && !aggregate.equals("min") && !aggregate.equals("max")) {
                    throw CommandError.SYNTAX;
                }
            } else if (!store && is(a[i], "withscores")) {
                withScores = true;
            } else {
                throw CommandError.SYNTAX;
            }
        }
        List<Map<ByteString, Double>> inputs = new ArrayList<>();
        for (int k = 0; k < n; k++) {
            Entry e = Util.read(c, key(a[keysStart + k]));
            if (e == null) {
                inputs.add(null);
            } else if (e.value instanceof ZSet z) {
                inputs.add(z.dict());
            } else if (e.value instanceof SetValue s) {
                Map<ByteString, Double> m = new HashMap<>();
                for (ByteString member : s) {
                    m.put(member, 1.0);
                }
                inputs.add(m);
            } else {
                throw CommandError.WRONGTYPE;
            }
        }
        Map<ByteString, Double> acc = new HashMap<>();
        String agg = aggregate;
        if (union) {
            for (int k = 0; k < n; k++) {
                if (inputs.get(k) == null) {
                    continue;
                }
                for (Map.Entry<ByteString, Double> en : inputs.get(k).entrySet()) {
                    acc.merge(en.getKey(), en.getValue() * weights[k], (x, y) -> aggregate(x, y, agg));
                }
            }
        } else if (!inputs.contains(null)) {
            int smallest = 0;
            for (int k = 1; k < n; k++) {
                if (inputs.get(k).size() < inputs.get(smallest).size()) {
                    smallest = k;
                }
            }
            outer:
            for (ByteString member : inputs.get(smallest).keySet()) {
                double v = 0;
                boolean first = true;
                for (int k = 0; k < n; k++) {
                    Double s = inputs.get(k).get(member);
                    if (s == null) {
                        continue outer;
                    }
                    double w = s * weights[k];
                    v = first ? w : aggregate(v, w, aggregate);
                    first = false;
                }
                acc.put(member, v);
            }
        }
        ZSet result = new ZSet();
        for (Map.Entry<ByteString, Double> en : acc.entrySet()) {
            double v = Double.isNaN(en.getValue()) ? 0 : en.getValue();
            result.put(en.getKey(), v);
        }
        if (store) {
            ByteString dest = key(a[1]);
            boolean existed = c.db.delete(dest);
            if (!result.isEmpty()) {
                c.db.put(dest, result);
            } else if (existed) {
                c.server.alsoPropagateInstead(DEL, a[1]);
            }
            c.integer(result.size());
            return;
        }
        c.array(withScores ? result.size() * 2 : result.size());
        for (SkipList.Node node = result.list().first(); node != null; node = node.next()) {
            c.bulk(node.member());
            if (withScores) {
                c.bulkDouble(node.score());
            }
        }
    }

    private static double aggregate(double x, double y, String how) {
        if (how == null || how.equals("sum")) {
            return x + y;
        }
        return how.equals("min") ? Math.min(x, y) : Math.max(x, y);
    }

    private static void zscan(Client c, byte[][] a) {
        KeyCommands.parseCursor(a[2]);
        KeyCommands.ScanOptions o = KeyCommands.ScanOptions.parse(a, 3, false);
        ZSet z = Util.zset(Util.read(c, key(a[1])));
        List<SkipList.Node> out = new ArrayList<>();
        if (z != null) {
            for (SkipList.Node node = z.list().first(); node != null; node = node.next()) {
                if (o.match == null || Glob.match(o.match, node.member().bytes())) {
                    out.add(node);
                }
            }
        }
        c.array(2);
        c.bulk("0");
        c.array(out.size() * 2);
        for (SkipList.Node node : out) {
            c.bulk(node.member());
            c.bulkDouble(node.score());
        }
    }
}
