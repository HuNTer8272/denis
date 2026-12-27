package denis.protocol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Incremental RESP request parser. Bytes arrive in arbitrary chunks from the socket; {@link #next()}
 * returns a whole command once all of it has arrived and null otherwise. Parsing state survives
 * between calls, so a large multi-bulk request is never re-parsed from the start.
 *
 * <p>Both protocol forms are supported: multi-bulk arrays ({@code *2\r\n$3\r\nGET\r\n$1\r\nk\r\n}),
 * which every client library sends, and inline commands ({@code GET k\r\n}) for telnet users.
 */
public final class RespReader {
    public static final int MAX_INLINE = 64 * 1024;
    public static final int MAX_MULTIBULK = 1024 * 1024;
    public static final long MAX_BULK = 512L * 1024 * 1024;
    private static final byte[][] EMPTY = new byte[0][];

    private byte[] buf;
    private int pos;
    private int len;

    // state of a partially parsed multi-bulk command
    private int argsTotal = -1;
    private byte[][] args;
    private int argIndex;
    private long bulkLen = -1;

    private long consumed;         // total bytes consumed since creation
    private long commandStart;     // value of `consumed` when the current command began
    private long lastCommandBytes; // size of the most recently returned command on the wire

    public RespReader() {
        this(16 * 1024);
    }

    public RespReader(int capacity) {
        buf = new byte[capacity];
    }

    /** Creates a reader over a complete in-memory byte range (used to replay an AOF file). */
    public static RespReader over(byte[] data) {
        RespReader r = new RespReader(Math.max(16, data.length));
        System.arraycopy(data, 0, r.buf, 0, data.length);
        r.len = data.length;
        return r;
    }

    public byte[] buffer() {
        return buf;
    }

    public int writeOffset() {
        return len;
    }

    public void advanceWrite(int n) {
        len += n;
    }

    /** Bytes received but not yet consumed by a complete command. */
    public int pending() {
        return len - pos;
    }

    public long consumed() {
        return consumed;
    }

    /** Wire size of the command most recently returned by {@link #next()}. */
    public long lastCommandBytes() {
        return lastCommandBytes;
    }

    /** True if no command is partly parsed, i.e. the reader is at a command boundary. */
    public boolean atBoundary() {
        return argsTotal < 0 && pos == len;
    }

    /** Makes room for at least {@code min} more bytes at the write offset, compacting first. */
    public void reserve(int min) {
        if (pos > 0) {
            System.arraycopy(buf, pos, buf, 0, len - pos);
            len -= pos;
            pos = 0;
        }
        if (buf.length - len < min) {
            long want = Math.max((long) buf.length * 2, (long) len + min);
            buf = Arrays.copyOf(buf, (int) Math.min(want, Integer.MAX_VALUE - 16));
        }
    }

    public void append(byte[] data, int off, int n) {
        reserve(n);
        System.arraycopy(data, off, buf, len, n);
        len += n;
    }

    private void advance(int n) {
        pos += n;
        consumed += n;
    }

    /**
     * Returns the next complete command, an empty array for a blank inline line,
     * or null when more bytes are needed.
     */
    public byte[][] next() throws ProtocolException {
        if (argsTotal < 0) {
            if (pos >= len) {
                return null;
            }
            commandStart = consumed;
            if (buf[pos] != '*') {
                return inline();
            }
            int eol = findCrlf(pos);
            if (eol < 0) {
                if (len - pos > MAX_INLINE) {
                    throw new ProtocolException("too big mbulk count string");
                }
                return null;
            }
            long n = parseNumber(pos + 1, eol);
            if (n == Long.MIN_VALUE || n > MAX_MULTIBULK) {
                throw new ProtocolException("invalid multibulk length");
            }
            advance(eol + 2 - pos);
            if (n <= 0) {
                lastCommandBytes = consumed - commandStart;
                return EMPTY;
            }
            argsTotal = (int) n;
            args = new byte[argsTotal][];
            argIndex = 0;
        }
        while (argIndex < argsTotal) {
            if (bulkLen < 0) {
                if (pos >= len) {
                    return null;
                }
                if (buf[pos] != '$') {
                    throw new ProtocolException("expected '$', got '" + (char) buf[pos] + "'");
                }
                int eol = findCrlf(pos);
                if (eol < 0) {
                    if (len - pos > MAX_INLINE) {
                        throw new ProtocolException("too big bulk count string");
                    }
                    return null;
                }
                long n = parseNumber(pos + 1, eol);
                if (n < 0 || n > MAX_BULK) {
                    throw new ProtocolException("invalid bulk length");
                }
                bulkLen = n;
                advance(eol + 2 - pos);
            }
            if (len - pos < bulkLen + 2) {
                return null;
            }
            int n = (int) bulkLen;
            args[argIndex++] = Arrays.copyOfRange(buf, pos, pos + n);
            advance(n + 2);
            bulkLen = -1;
        }
        byte[][] result = args;
        args = null;
        argsTotal = -1;
        lastCommandBytes = consumed - commandStart;
        return result;
    }

    /** Bytes the next bulk payload still needs, so the caller can size its read buffer. */
    public long bytesWanted() {
        if (bulkLen >= 0) {
            return bulkLen + 2 - (len - pos);
        }
        return 0;
    }

    private byte[][] inline() throws ProtocolException {
        int nl = -1;
        for (int i = pos; i < len; i++) {
            if (buf[i] == '\n') {
                nl = i;
                break;
            }
        }
        if (nl < 0) {
            if (len - pos > MAX_INLINE) {
                throw new ProtocolException("too big inline request");
            }
            return null;
        }
        int end = nl;
        if (end > pos && buf[end - 1] == '\r') {
            end--;
        }
        String line = new String(buf, pos, end - pos, StandardCharsets.UTF_8);
        advance(nl + 1 - pos);
        lastCommandBytes = consumed - commandStart;
        List<byte[]> parts = splitArgs(line);
        return parts.toArray(new byte[0][]);
    }

    /** Splits an inline command line, honouring double and single quotes like redis-cli does. */
    static List<byte[]> splitArgs(String line) throws ProtocolException {
        List<byte[]> out = new ArrayList<>();
        int i = 0;
        int n = line.length();
        while (true) {
            while (i < n && Character.isWhitespace(line.charAt(i))) {
                i++;
            }
            if (i >= n) {
                return out;
            }
            StringBuilder cur = new StringBuilder();
            char quote = 0;
            while (i < n) {
                char c = line.charAt(i);
                if (quote == 0) {
                    if (Character.isWhitespace(c)) {
                        break;
                    }
                    if (c == '"' || c == '\'') {
                        quote = c;
                    } else {
                        cur.append(c);
                    }
                } else if (c == '\\' && quote == '"' && i + 1 < n) {
                    char e = line.charAt(++i);
                    switch (e) {
                        case 'n' -> cur.append('\n');
                        case 'r' -> cur.append('\r');
                        case 't' -> cur.append('\t');
                        default -> cur.append(e);
                    }
                } else if (c == quote) {
                    quote = 0;
                    if (i + 1 < n && !Character.isWhitespace(line.charAt(i + 1))) {
                        throw new ProtocolException("unbalanced quotes in request");
                    }
                } else {
                    cur.append(c);
                }
                i++;
            }
            if (quote != 0) {
                throw new ProtocolException("unbalanced quotes in request");
            }
            out.add(cur.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private int findCrlf(int from) {
        for (int i = from; i < len - 1; i++) {
            if (buf[i] == '\r' && buf[i + 1] == '\n') {
                return i;
            }
        }
        return -1;
    }

    /** Parses the decimal between from and to; Long.MIN_VALUE signals invalid input. */
    private long parseNumber(int from, int to) {
        if (from >= to || to - from > 19) {
            return Long.MIN_VALUE;
        }
        boolean neg = buf[from] == '-';
        int i = neg ? from + 1 : from;
        if (i >= to) {
            return Long.MIN_VALUE;
        }
        long v = 0;
        for (; i < to; i++) {
            int d = buf[i] - '0';
            if (d < 0 || d > 9) {
                return Long.MIN_VALUE;
            }
            v = v * 10 + d;
        }
        return neg ? -v : v;
    }
}
