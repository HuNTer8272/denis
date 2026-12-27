package denis.types;

import denis.util.ByteString;

import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The ordered index behind sorted sets: a skip list sorted by (score, member) with a span on every
 * forward link. Spans count how many level-0 nodes a link jumps over, which turns rank queries
 * (ZRANK, ZRANGE by index) into O(log n) walks instead of O(n) scans. The design follows the
 * zskiplist in Redis's t_zset.c: max 32 levels, promotion probability 1/4, a backward pointer
 * on level 0 for reverse iteration.
 */
public final class SkipList {
    static final int MAX_LEVEL = 32;

    public static final class Node {
        final ByteString member;
        double score;
        Node backward;
        final Node[] forward;
        final long[] span;

        Node(ByteString member, double score, int levels) {
            this.member = member;
            this.score = score;
            this.forward = new Node[levels];
            this.span = new long[levels];
        }

        public ByteString member() {
            return member;
        }

        public double score() {
            return score;
        }

        public Node next() {
            return forward[0];
        }

        public Node prev() {
            return backward;
        }
    }

    private final Node header = new Node(null, 0, MAX_LEVEL);
    private Node tail;
    private long length;
    private int level = 1;

    public long length() {
        return length;
    }

    public Node first() {
        return header.forward[0];
    }

    public Node last() {
        return tail;
    }

    private static int randomLevel() {
        int lvl = 1;
        ThreadLocalRandom r = ThreadLocalRandom.current();
        while (lvl < MAX_LEVEL && r.nextInt(4) == 0) {
            lvl++;
        }
        return lvl;
    }

    /** True if node x sorts strictly before (score, member). */
    private static boolean before(Node x, double score, ByteString member) {
        return x.score < score || (x.score == score && x.member.compareTo(member) < 0);
    }

    /** Inserts a member that the caller guarantees is not already present. */
    public Node insert(double score, ByteString member) {
        Node[] update = new Node[MAX_LEVEL];
        long[] rank = new long[MAX_LEVEL];
        Node x = header;
        for (int i = level - 1; i >= 0; i--) {
            rank[i] = i == level - 1 ? 0 : rank[i + 1];
            while (x.forward[i] != null && before(x.forward[i], score, member)) {
                rank[i] += x.span[i];
                x = x.forward[i];
            }
            update[i] = x;
        }
        int lvl = randomLevel();
        if (lvl > level) {
            for (int i = level; i < lvl; i++) {
                rank[i] = 0;
                update[i] = header;
                update[i].span[i] = length;
            }
            level = lvl;
        }
        x = new Node(member, score, lvl);
        for (int i = 0; i < lvl; i++) {
            x.forward[i] = update[i].forward[i];
            update[i].forward[i] = x;
            x.span[i] = update[i].span[i] - (rank[0] - rank[i]);
            update[i].span[i] = (rank[0] - rank[i]) + 1;
        }
        for (int i = lvl; i < level; i++) {
            update[i].span[i]++;
        }
        x.backward = update[0] == header ? null : update[0];
        if (x.forward[0] != null) {
            x.forward[0].backward = x;
        } else {
            tail = x;
        }
        length++;
        return x;
    }

    private void deleteNode(Node x, Node[] update) {
        for (int i = 0; i < level; i++) {
            if (update[i].forward[i] == x) {
                update[i].span[i] += x.span[i] - 1;
                update[i].forward[i] = x.forward[i];
            } else {
                update[i].span[i] -= 1;
            }
        }
        if (x.forward[0] != null) {
            x.forward[0].backward = x.backward;
        } else {
            tail = x.backward;
        }
        while (level > 1 && header.forward[level - 1] == null) {
            level--;
        }
        length--;
    }

    public boolean delete(double score, ByteString member) {
        Node[] update = new Node[MAX_LEVEL];
        Node x = header;
        for (int i = level - 1; i >= 0; i--) {
            while (x.forward[i] != null && before(x.forward[i], score, member)) {
                x = x.forward[i];
            }
            update[i] = x;
        }
        x = x.forward[0];
        if (x != null && x.score == score && x.member.equals(member)) {
            deleteNode(x, update);
            return true;
        }
        return false;
    }

    /** Moves a member to a new score, in place when its position does not change. */
    public void updateScore(double oldScore, ByteString member, double newScore) {
        Node[] update = new Node[MAX_LEVEL];
        Node x = header;
        for (int i = level - 1; i >= 0; i--) {
            while (x.forward[i] != null && before(x.forward[i], oldScore, member)) {
                x = x.forward[i];
            }
            update[i] = x;
        }
        x = x.forward[0];
        if (x == null || x.score != oldScore || !x.member.equals(member)) {
            throw new IllegalStateException("member missing from skip list");
        }
        if ((x.backward == null || x.backward.score < newScore)
                && (x.forward[0] == null || x.forward[0].score > newScore)) {
            x.score = newScore;
            return;
        }
        deleteNode(x, update);
        insert(newScore, member);
    }

    /** 1-based rank of the member, or 0 if absent. */
    public long rank(double score, ByteString member) {
        long rank = 0;
        Node x = header;
        for (int i = level - 1; i >= 0; i--) {
            while (x.forward[i] != null
                    && (x.forward[i].score < score
                    || (x.forward[i].score == score && x.forward[i].member.compareTo(member) <= 0))) {
                rank += x.span[i];
                x = x.forward[i];
            }
            if (x.member != null && x.member.equals(member)) {
                return rank;
            }
        }
        return 0;
    }

    /** Node at a 1-based rank, or null when out of range. */
    public Node byRank(long rank) {
        if (rank < 1 || rank > length) {
            return null;
        }
        long traversed = 0;
        Node x = header;
        for (int i = level - 1; i >= 0; i--) {
            while (x.forward[i] != null && traversed + x.span[i] <= rank) {
                traversed += x.span[i];
                x = x.forward[i];
            }
            if (traversed == rank) {
                return x;
            }
        }
        return null;
    }

    private boolean overlaps(ScoreRange r) {
        if (r.isEmpty() || tail == null || !r.aboveMin(tail.score)) {
            return false;
        }
        Node first = header.forward[0];
        return first != null && r.belowMax(first.score);
    }

    /** Lowest-ranked node whose score is inside the range. */
    public Node firstInRange(ScoreRange r) {
        if (!overlaps(r)) {
            return null;
        }
        Node x = header;
        for (int i = level - 1; i >= 0; i--) {
            while (x.forward[i] != null && !r.aboveMin(x.forward[i].score)) {
                x = x.forward[i];
            }
        }
        x = x.forward[0];
        return x != null && r.belowMax(x.score) ? x : null;
    }

    /** Highest-ranked node whose score is inside the range. */
    public Node lastInRange(ScoreRange r) {
        if (!overlaps(r)) {
            return null;
        }
        Node x = header;
        for (int i = level - 1; i >= 0; i--) {
            while (x.forward[i] != null && r.belowMax(x.forward[i].score)) {
                x = x.forward[i];
            }
        }
        return x != header && r.aboveMin(x.score) ? x : null;
    }

    /** Deletes every node with a score inside the range, also removing it from the member dictionary. */
    public long deleteRangeByScore(ScoreRange r, Map<ByteString, Double> dict) {
        Node[] update = new Node[MAX_LEVEL];
        Node x = header;
        for (int i = level - 1; i >= 0; i--) {
            while (x.forward[i] != null && !r.aboveMin(x.forward[i].score)) {
                x = x.forward[i];
            }
            update[i] = x;
        }
        x = x.forward[0];
        long removed = 0;
        while (x != null && r.belowMax(x.score)) {
            Node next = x.forward[0];
            deleteNode(x, update);
            dict.remove(x.member);
            removed++;
            x = next;
        }
        return removed;
    }

    /** Deletes nodes with 1-based ranks start..end inclusive. */
    public long deleteRangeByRank(long start, long end, Map<ByteString, Double> dict) {
        Node[] update = new Node[MAX_LEVEL];
        long traversed = 0;
        Node x = header;
        for (int i = level - 1; i >= 0; i--) {
            while (x.forward[i] != null && traversed + x.span[i] < start) {
                traversed += x.span[i];
                x = x.forward[i];
            }
            update[i] = x;
        }
        traversed++;
        x = x.forward[0];
        long removed = 0;
        while (x != null && traversed <= end) {
            Node next = x.forward[0];
            deleteNode(x, update);
            dict.remove(x.member);
            removed++;
            traversed++;
            x = next;
        }
        return removed;
    }
}
