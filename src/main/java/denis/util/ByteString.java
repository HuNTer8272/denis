package denis.util;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * An immutable, binary-safe string. Redis keys and collection members are arbitrary bytes,
 * so they cannot be java.lang.String; this wrapper gives byte arrays value semantics
 * (equals, hashCode, unsigned lexicographic ordering) so they can live in hash maps and skip lists.
 */
public final class ByteString implements Comparable<ByteString> {
    public static final ByteString EMPTY = new ByteString(new byte[0]);

    private final byte[] bytes;
    private int hash;

    private ByteString(byte[] bytes) {
        this.bytes = bytes;
    }

    /** Wraps the array without copying; the caller must not modify it afterwards. */
    public static ByteString of(byte[] bytes) {
        return new ByteString(bytes);
    }

    public static ByteString of(String s) {
        return new ByteString(s.getBytes(StandardCharsets.UTF_8));
    }

    public byte[] bytes() {
        return bytes;
    }

    public int length() {
        return bytes.length;
    }

    @Override
    public boolean equals(Object o) {
        return this == o || (o instanceof ByteString other && Arrays.equals(bytes, other.bytes));
    }

    @Override
    public int hashCode() {
        int h = hash;
        if (h == 0) {
            h = Arrays.hashCode(bytes);
            hash = h;
        }
        return h;
    }

    @Override
    public int compareTo(ByteString o) {
        return Arrays.compareUnsigned(bytes, o.bytes);
    }

    @Override
    public String toString() {
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
