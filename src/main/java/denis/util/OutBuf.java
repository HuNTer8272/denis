package denis.util;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * A growable byte buffer with a read cursor, used for client output buffers, the AOF buffer,
 * the replication stream and snapshot serialization. It also knows how to encode RESP2 values.
 */
public final class OutBuf {
    private static final byte[] CRLF = {'\r', '\n'};
    private static final byte[] NULL_BULK = "$-1\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] NULL_ARRAY = "*-1\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] OK = "+OK\r\n".getBytes(StandardCharsets.US_ASCII);

    private byte[] buf;
    private int start;
    private int end;

    public OutBuf() {
        this(256);
    }

    public OutBuf(int capacity) {
        buf = new byte[Math.max(16, capacity)];
    }

    public int size() {
        return end - start;
    }

    public boolean isEmpty() {
        return end == start;
    }

    public byte[] array() {
        return buf;
    }

    public int start() {
        return start;
    }

    /** Drops the first n readable bytes, typically after a socket write. */
    public void consume(int n) {
        start += n;
        if (start >= end) {
            start = 0;
            end = 0;
            if (buf.length > 1 << 20) {
                buf = new byte[16 * 1024]; // give back memory after a large burst
            }
        }
    }

    public void clear() {
        start = 0;
        end = 0;
    }

    public byte[] toByteArray() {
        return Arrays.copyOfRange(buf, start, end);
    }

    private void ensure(int n) {
        if (end + n <= buf.length) {
            return;
        }
        int live = end - start;
        if (start > 0 && live + n <= buf.length && start >= buf.length / 2) {
            System.arraycopy(buf, start, buf, 0, live);
        } else {
            long want = Math.max((long) buf.length * 2, (long) live + n);
            if (want > Integer.MAX_VALUE - 16) {
                want = Integer.MAX_VALUE - 16;
            }
            byte[] next = new byte[(int) want];
            System.arraycopy(buf, start, next, 0, live);
            buf = next;
        }
        start = 0;
        end = live;
    }

    public OutBuf write(int b) {
        ensure(1);
        buf[end++] = (byte) b;
        return this;
    }

    public OutBuf write(byte[] b) {
        return write(b, 0, b.length);
    }

    public OutBuf write(byte[] b, int off, int len) {
        ensure(len);
        System.arraycopy(b, off, buf, end, len);
        end += len;
        return this;
    }

    public OutBuf write(OutBuf other) {
        return write(other.buf, other.start, other.size());
    }

    public OutBuf writeAscii(String s) {
        int n = s.length();
        ensure(n);
        for (int i = 0; i < n; i++) {
            buf[end++] = (byte) s.charAt(i);
        }
        return this;
    }

    public OutBuf writeUtf8(String s) {
        return write(s.getBytes(StandardCharsets.UTF_8));
    }

    /** Writes the decimal digits of v without allocating. */
    public OutBuf writeLong(long v) {
        if (v == Long.MIN_VALUE) {
            return writeAscii("-9223372036854775808");
        }
        ensure(20);
        if (v < 0) {
            buf[end++] = '-';
            v = -v;
        }
        if (v < 10) {
            buf[end++] = (byte) ('0' + v);
            return this;
        }
        int digits = 0;
        for (long t = v; t > 0; t /= 10) {
            digits++;
        }
        int pos = end + digits;
        end = pos;
        while (v > 0) {
            buf[--pos] = (byte) ('0' + (v % 10));
            v /= 10;
        }
        return this;
    }

    // ---- 64-bit big-endian primitives for snapshot files ----

    public OutBuf writeInt64(long v) {
        ensure(8);
        for (int i = 7; i >= 0; i--) {
            buf[end++] = (byte) (v >>> (i * 8));
        }
        return this;
    }

    /** Unsigned LEB128 variable-length integer. */
    public OutBuf writeVarLong(long v) {
        ensure(10);
        while ((v & ~0x7FL) != 0) {
            buf[end++] = (byte) ((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        buf[end++] = (byte) v;
        return this;
    }

    // ---- RESP2 encoders ----

    public OutBuf crlf() {
        return write(CRLF);
    }

    public OutBuf simple(String s) {
        return write('+').writeAscii(s).crlf();
    }

    public OutBuf ok() {
        return write(OK);
    }

    public OutBuf error(String s) {
        // error strings must stay on a single line
        return write('-').writeUtf8(s.replace('\r', ' ').replace('\n', ' ')).crlf();
    }

    public OutBuf integer(long v) {
        return write(':').writeLong(v).crlf();
    }

    public OutBuf bulk(byte[] b) {
        return write('$').writeLong(b.length).crlf().write(b).crlf();
    }

    public OutBuf bulk(ByteString s) {
        return bulk(s.bytes());
    }

    public OutBuf bulk(String s) {
        return bulk(s.getBytes(StandardCharsets.UTF_8));
    }

    public OutBuf nullBulk() {
        return write(NULL_BULK);
    }

    public OutBuf arrayHeader(int n) {
        return write('*').writeLong(n).crlf();
    }

    public OutBuf nullArray() {
        return write(NULL_ARRAY);
    }

    /** Encodes a command as a RESP array of bulk strings, the form used by the AOF and replication. */
    public OutBuf command(byte[][] argv) {
        arrayHeader(argv.length);
        for (byte[] a : argv) {
            bulk(a);
        }
        return this;
    }
}
