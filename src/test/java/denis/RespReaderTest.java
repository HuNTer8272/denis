package denis;

import denis.protocol.ProtocolException;
import denis.protocol.RespReader;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RespReaderTest {

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String[] strings(byte[][] argv) {
        String[] out = new String[argv.length];
        for (int i = 0; i < argv.length; i++) {
            out[i] = new String(argv[i], StandardCharsets.UTF_8);
        }
        return out;
    }

    @Test
    void parsesMultiBulkCommand() throws ProtocolException {
        RespReader r = new RespReader();
        byte[] in = b("*3\r\n$3\r\nSET\r\n$3\r\nkey\r\n$5\r\nvalue\r\n");
        r.append(in, 0, in.length);
        assertArrayEquals(new String[]{"SET", "key", "value"}, strings(r.next()));
        assertNull(r.next());
        assertEquals(in.length, r.lastCommandBytes());
    }

    @Test
    void parsesCommandDeliveredOneByteAtATime() throws ProtocolException {
        RespReader r = new RespReader();
        byte[] in = b("*2\r\n$4\r\nECHO\r\n$11\r\nhello world\r\n*1\r\n$4\r\nPING\r\n");
        byte[][] first = null;
        int i = 0;
        for (; i < in.length && first == null; i++) {
            r.append(in, i, 1);
            first = r.next();
        }
        assertArrayEquals(new String[]{"ECHO", "hello world"}, strings(first));
        for (; i < in.length; i++) {
            r.append(in, i, 1);
        }
        assertArrayEquals(new String[]{"PING"}, strings(r.next()));
    }

    @Test
    void bulkStringsAreBinarySafe() throws ProtocolException {
        RespReader r = new RespReader();
        byte[] in = b("*2\r\n$3\r\nGET\r\n$4\r\na\r\nb\r\n");
        r.append(in, 0, in.length);
        assertArrayEquals(new String[]{"GET", "a\r\nb"}, strings(r.next()));
    }

    @Test
    void parsesInlineCommandsWithQuotes() throws ProtocolException {
        RespReader r = new RespReader();
        byte[] in = b("SET greeting \"hello world\"\r\nPING\n");
        r.append(in, 0, in.length);
        assertArrayEquals(new String[]{"SET", "greeting", "hello world"}, strings(r.next()));
        assertArrayEquals(new String[]{"PING"}, strings(r.next()));
    }

    @Test
    void rejectsMalformedInput() {
        RespReader r = new RespReader();
        byte[] in = b("*1\r\n+PING\r\n");
        r.append(in, 0, in.length);
        assertThrows(ProtocolException.class, r::next);

        RespReader r2 = new RespReader();
        byte[] bad = b("*x\r\n");
        r2.append(bad, 0, bad.length);
        assertThrows(ProtocolException.class, r2::next);
    }

    @Test
    void handlesLargeBulkAcrossManyChunks() throws ProtocolException {
        RespReader r = new RespReader(64);
        byte[] value = new byte[1_000_000];
        java.util.Arrays.fill(value, (byte) 'x');
        byte[] header = b("*2\r\n$3\r\nSET\r\n$1000000\r\n");
        r.append(header, 0, header.length);
        assertNull(r.next());
        for (int off = 0; off < value.length; off += 4096) {
            r.append(value, off, Math.min(4096, value.length - off));
            if (off + 4096 < value.length) {
                assertNull(r.next());
            }
        }
        r.append(b("\r\n"), 0, 2);
        byte[][] argv = r.next();
        assertEquals(1_000_000, argv[1].length);
    }
}
