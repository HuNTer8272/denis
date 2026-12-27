package denis.types;

import denis.util.ByteString;

import java.util.HashMap;

/**
 * A Redis sorted set: a hash map from member to score for O(1) ZSCORE, plus a {@link SkipList}
 * ordered by (score, member) for ranges and ranks. The two are always updated together.
 */
public final class ZSet {
    private final HashMap<ByteString, Double> dict = new HashMap<>();
    private final SkipList list = new SkipList();

    public int size() {
        return dict.size();
    }

    public boolean isEmpty() {
        return dict.isEmpty();
    }

    public Double score(ByteString member) {
        return dict.get(member);
    }

    public SkipList list() {
        return list;
    }

    public HashMap<ByteString, Double> dict() {
        return dict;
    }

    /** Sets the member's score; returns true if the member is new. */
    public boolean put(ByteString member, double score) {
        Double old = dict.get(member);
        if (old == null) {
            dict.put(member, score);
            list.insert(score, member);
            return true;
        }
        if (old != score) {
            list.updateScore(old, member, score);
            dict.put(member, score);
        }
        return false;
    }

    public boolean remove(ByteString member) {
        Double old = dict.remove(member);
        if (old == null) {
            return false;
        }
        list.delete(old, member);
        return true;
    }

    /** 0-based rank, counted from the highest score when reverse is set; -1 if absent. */
    public long rank(ByteString member, boolean reverse) {
        Double s = dict.get(member);
        if (s == null) {
            return -1;
        }
        long r = list.rank(s, member); // 1-based
        return reverse ? list.length() - r : r - 1;
    }
}
