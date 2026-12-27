package denis.types;

import denis.commands.CommandError;
import denis.util.Numbers;

/** A score interval such as {@code (1.5 +inf}, with optional exclusive ends, used by ZRANGEBYSCORE and friends. */
public record ScoreRange(double min, boolean minExclusive, double max, boolean maxExclusive) {

    public static ScoreRange parse(byte[] min, byte[] max) {
        Bound lo = bound(min);
        Bound hi = bound(max);
        return new ScoreRange(lo.value, lo.exclusive, hi.value, hi.exclusive);
    }

    private record Bound(double value, boolean exclusive) {
    }

    private static Bound bound(byte[] b) {
        boolean exclusive = b.length > 0 && b[0] == '(';
        byte[] num = exclusive ? java.util.Arrays.copyOfRange(b, 1, b.length) : b;
        Double d = Numbers.parseDouble(num);
        if (d == null) {
            throw CommandError.MIN_MAX_NOT_FLOAT;
        }
        return new Bound(d, exclusive);
    }

    public boolean aboveMin(double v) {
        return minExclusive ? v > min : v >= min;
    }

    public boolean belowMax(double v) {
        return maxExclusive ? v < max : v <= max;
    }

    public boolean contains(double v) {
        return aboveMin(v) && belowMax(v);
    }

    public boolean isEmpty() {
        return min > max || (min == max && (minExclusive || maxExclusive));
    }
}
