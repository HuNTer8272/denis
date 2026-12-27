package denis;

import denis.types.ListValue;
import denis.types.ScoreRange;
import denis.types.SetValue;
import denis.types.SkipList;
import denis.types.ZSet;
import denis.util.ByteString;
import denis.util.Glob;
import denis.util.Numbers;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Randomized tests that compare Denis's data structures against simple reference implementations. */
class DataStructureTest {

    private static ByteString s(String v) {
        return ByteString.of(v);
    }

    @Test
    void ringBufferListMatchesArrayList() {
        Random rnd = new Random(42);
        ListValue list = new ListValue();
        List<ByteString> ref = new ArrayList<>();
        for (int step = 0; step < 50_000; step++) {
            ByteString v = s(Integer.toString(rnd.nextInt(1000)));
            switch (rnd.nextInt(8)) {
                case 0 -> {
                    list.addFirst(v);
                    ref.add(0, v);
                }
                case 1 -> {
                    list.addLast(v);
                    ref.add(v);
                }
                case 2 -> assertEquals(ref.isEmpty() ? null : ref.remove(0), list.pollFirst());
                case 3 -> assertEquals(ref.isEmpty() ? null : ref.remove(ref.size() - 1), list.pollLast());
                case 4 -> {
                    int i = rnd.nextInt(ref.size() + 1);
                    list.insert(i, v);
                    ref.add(i, v);
                }
                case 5 -> {
                    if (!ref.isEmpty()) {
                        int i = rnd.nextInt(ref.size());
                        assertEquals(ref.remove(i), list.remove(i));
                    }
                }
                case 6 -> {
                    if (!ref.isEmpty()) {
                        int i = rnd.nextInt(ref.size());
                        list.set(i, v);
                        ref.set(i, v);
                    }
                }
                default -> {
                    if (!ref.isEmpty()) {
                        int i = rnd.nextInt(ref.size());
                        assertEquals(ref.get(i), list.get(i));
                    }
                }
            }
            assertEquals(ref.size(), list.size());
        }
        List<ByteString> all = new ArrayList<>();
        list.forEach(all::add);
        assertEquals(ref, all);
    }

    @Test
    void removeMatchingHonoursCountAndDirection() {
        ListValue l = new ListValue();
        for (String v : new String[]{"a", "b", "a", "c", "a"}) {
            l.addLast(s(v));
        }
        assertEquals(2, l.removeMatching(s("a"), 2, true)); // from the tail
        List<String> left = new ArrayList<>();
        l.forEach(x -> left.add(x.toString()));
        assertEquals(List.of("a", "b", "c"), left);
    }

    @Test
    void skipListRanksMatchSortedReference() {
        Random rnd = new Random(7);
        ZSet z = new ZSet();
        TreeSet<String> ref = new TreeSet<>((x, y) -> {
            double sx = Double.parseDouble(x.split(":")[0]);
            double sy = Double.parseDouble(y.split(":")[0]);
            if (sx != sy) {
                return Double.compare(sx, sy);
            }
            return x.split(":")[1].compareTo(y.split(":")[1]);
        });
        java.util.Map<String, Double> scores = new java.util.HashMap<>();
        for (int step = 0; step < 20_000; step++) {
            String member = "m" + rnd.nextInt(2000);
            if (rnd.nextInt(4) == 0) {
                Double old = scores.remove(member);
                if (old != null) {
                    ref.remove(old + ":" + member);
                }
                assertEquals(old != null, z.remove(s(member)));
            } else {
                double score = rnd.nextInt(500);
                Double old = scores.put(member, score);
                if (old != null) {
                    ref.remove(old + ":" + member);
                }
                ref.add(score + ":" + member);
                z.put(s(member), score);
            }
        }
        assertEquals(ref.size(), z.size());
        List<String> ordered = new ArrayList<>(ref);
        SkipList list = z.list();
        int rank = 0;
        for (SkipList.Node n = list.first(); n != null; n = n.next(), rank++) {
            String expected = ordered.get(rank);
            assertEquals(expected.split(":")[1], n.member().toString());
            assertEquals(rank, z.rank(n.member(), false));
            assertEquals(ordered.size() - 1 - rank, z.rank(n.member(), true));
            assertEquals(n, list.byRank(rank + 1));
        }
        assertEquals(ordered.size(), rank);
    }

    @Test
    void skipListScoreRanges() {
        ZSet z = new ZSet();
        for (int i = 1; i <= 10; i++) {
            z.put(s("m" + i), i);
        }
        ScoreRange r = ScoreRange.parse("(3".getBytes(), "7".getBytes());
        assertEquals("m4", z.list().firstInRange(r).member().toString());
        assertEquals("m7", z.list().lastInRange(r).member().toString());
        assertNull(z.list().firstInRange(ScoreRange.parse("11".getBytes(), "+inf".getBytes())));
        assertEquals(4, z.list().deleteRangeByScore(r, z.dict()));
        assertEquals(6, z.size());
        assertEquals(2, z.list().deleteRangeByRank(1, 2, z.dict()));
        assertEquals("m3", z.list().first().member().toString());
    }

    @Test
    void setRandomAndRemoveStayConsistent() {
        SetValue set = new SetValue();
        Set<ByteString> ref = new HashSet<>();
        Random rnd = new Random(3);
        for (int i = 0; i < 10_000; i++) {
            ByteString v = s(Integer.toString(rnd.nextInt(300)));
            if (rnd.nextBoolean()) {
                assertEquals(ref.add(v), set.add(v));
            } else {
                assertEquals(ref.remove(v), set.remove(v));
            }
            if (!ref.isEmpty()) {
                assertTrue(ref.contains(set.random()));
            }
        }
        assertEquals(ref.size(), set.size());
    }

    @Test
    void globMatchesLikeRedis() {
        assertTrue(match("*", "anything"));
        assertTrue(match("user:*", "user:42"));
        assertFalse(match("user:*", "order:1"));
        assertTrue(match("h?llo", "hello"));
        assertTrue(match("h[ae]llo", "hallo"));
        assertFalse(match("h[^e]llo", "hello"));
        assertTrue(match("h[a-c]llo", "hbllo"));
        assertTrue(match("a\\*b", "a*b"));
        assertFalse(match("a\\*b", "axb"));
        assertTrue(match("*:*:end", "a:b:end"));
        assertFalse(match("", "x"));
        assertTrue(match("", ""));
    }

    private static boolean match(String p, String s) {
        return Glob.match(p.getBytes(StandardCharsets.UTF_8), s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void numbersFollowRedisRules() {
        assertEquals(42L, Numbers.parseLong("42".getBytes()));
        assertEquals(Long.MIN_VALUE, Numbers.parseLong("-9223372036854775808".getBytes()));
        assertNull(Numbers.parseLong("9223372036854775808".getBytes()));
        assertNull(Numbers.parseLong("042".getBytes()));
        assertNull(Numbers.parseLong("+1".getBytes()));
        assertNull(Numbers.parseLong(" 1".getBytes()));
        assertNull(Numbers.parseDouble("1d".getBytes()));
        assertNull(Numbers.parseDouble("nan".getBytes()));
        assertEquals(Double.POSITIVE_INFINITY, Numbers.parseDouble("+inf".getBytes()));
        assertEquals("1.5", Numbers.formatDouble(1.5));
        assertEquals("3", Numbers.formatDouble(3.0));
        assertEquals("-inf", Numbers.formatDouble(Double.NEGATIVE_INFINITY));
        assertEquals("0.30000000000000004", Numbers.formatDouble(0.1 + 0.2));
    }
}
