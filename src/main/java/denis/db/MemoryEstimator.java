package denis.db;

import denis.types.HashValue;
import denis.types.ListValue;
import denis.types.SetValue;
import denis.types.ZSet;
import denis.util.ByteString;

import java.util.Iterator;
import java.util.Map;

/**
 * Estimates how many bytes of heap a key uses. The JVM does not expose per-object sizes, so the
 * estimate is built from the object layouts of a 64-bit JVM with compressed pointers. Collections are
 * sampled (like Redis's MEMORY USAGE ... SAMPLES 5) so estimating a million-element list stays O(1).
 */
public final class MemoryEstimator {
    private static final int SAMPLES = 5;
    private static final long ENTRY_OVERHEAD = 96; // Entry object + HashMap node + slot array reference
    private static final long BYTES_OVERHEAD = 16; // array header

    private MemoryEstimator() {
    }

    public static long estimate(ByteString key, Object value) {
        return ENTRY_OVERHEAD + bytes(key.length()) + 24 + value(value);
    }

    private static long bytes(int n) {
        return BYTES_OVERHEAD + ((n + 7L) & ~7L);
    }

    /** A ByteString wrapper plus its array. */
    private static long str(ByteString s) {
        return 24 + bytes(s.length());
    }

    static long value(Object v) {
        if (v instanceof byte[] b) {
            return bytes(b.length);
        }
        if (v instanceof ListValue l) {
            int n = l.size();
            if (n == 0) {
                return 32;
            }
            long sum = 0;
            int k = Math.min(SAMPLES, n);
            for (int i = 0; i < k; i++) {
                sum += str(l.get(i * (n / k)));
            }
            return 32 + 4L * Integer.highestOneBit(Math.max(8, n) * 2 - 1) + (sum / k) * n;
        }
        if (v instanceof HashValue h) {
            int n = h.size();
            if (n == 0) {
                return 48;
            }
            long sum = 0;
            int k = 0;
            for (Iterator<Map.Entry<ByteString, ByteString>> it = h.entrySet().iterator(); it.hasNext() && k < SAMPLES; k++) {
                Map.Entry<ByteString, ByteString> e = it.next();
                sum += str(e.getKey()) + str(e.getValue());
            }
            return 48 + (sum / k + 48) * n; // 32-byte HashMap.Node + table slot share
        }
        if (v instanceof SetValue s) {
            int n = s.size();
            if (n == 0) {
                return 64;
            }
            long sum = 0;
            int k = Math.min(SAMPLES, n);
            for (int i = 0; i < k; i++) {
                sum += str(s.at(i * (n / k)));
            }
            return 64 + (sum / k + 72) * n; // HashMap node + boxed Integer + array slot
        }
        if (v instanceof ZSet z) {
            int n = z.size();
            if (n == 0) {
                return 96;
            }
            long sum = 0;
            int k = 0;
            for (Iterator<ByteString> it = z.dict().keySet().iterator(); it.hasNext() && k < SAMPLES; k++) {
                sum += str(it.next());
            }
            // dict node + boxed Double + skip list node with on average 1.33 levels of (pointer, span)
            return 96 + (sum / k + 48 + 16 + 72) * n;
        }
        return 16;
    }
}
