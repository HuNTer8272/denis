package denis.persistence;

import denis.db.Database;
import denis.db.Entry;
import denis.server.Server;
import denis.types.HashValue;
import denis.types.ListValue;
import denis.types.SetValue;
import denis.types.SkipList;
import denis.types.ZSet;
import denis.util.ByteString;
import denis.util.Numbers;
import denis.util.OutBuf;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The append-only file: every write command, in the same RESP encoding clients use. Commands are
 * buffered while the loop executes them and written in one go before replies are sent; when the file
 * should be fsynced depends on appendfsync (always / everysec / no).
 *
 * <p>While a rewrite is running, new commands are also copied into a rewrite buffer; when the compacted
 * file is ready, that buffer is appended to it so no write made during the rewrite is lost.
 */
final class Aof {
    private static final byte[] SELECT = "SELECT".getBytes(StandardCharsets.US_ASCII);
    static final int ITEMS_PER_COMMAND = 64;

    final Path path;
    private FileChannel channel;
    private final OutBuf buf = new OutBuf(64 * 1024);
    private int selectedDb = -1;

    OutBuf rewriteBuf;
    private int rewriteSelectedDb = -1;

    /** Bytes written to the OS but not yet fsynced; read by the background fsync. */
    final AtomicLong unsynced = new AtomicLong();
    long currentSize;
    long baseSize;

    Aof(Path path) {
        this.path = path;
    }

    boolean isOpen() {
        return channel != null;
    }

    void open() throws IOException {
        channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        currentSize = channel.size();
        selectedDb = -1;
    }

    void feed(int db, byte[][] argv) {
        if (channel != null) {
            selectedDb = append(buf, selectedDb, db, argv);
        }
        if (rewriteBuf != null) {
            rewriteSelectedDb = append(rewriteBuf, rewriteSelectedDb, db, argv);
        }
    }

    /** Appends a command, preceded by SELECT when the database changes; returns the new selected db. */
    private static int append(OutBuf out, int selected, int db, byte[][] argv) {
        if (db >= 0 && db != selected) {
            out.command(new byte[][]{SELECT, Integer.toString(db).getBytes(StandardCharsets.US_ASCII)});
            selected = db;
        }
        out.command(argv);
        return selected;
    }

    boolean hasPending() {
        return !buf.isEmpty();
    }

    /** Writes buffered commands to the file and optionally fsyncs before returning. */
    void flush(boolean fsync) throws IOException {
        if (channel == null) {
            buf.clear();
            return;
        }
        if (!buf.isEmpty()) {
            ByteBuffer bb = ByteBuffer.wrap(buf.array(), buf.start(), buf.size());
            int n = buf.size();
            while (bb.hasRemaining()) {
                channel.write(bb);
            }
            buf.clear();
            currentSize += n;
            unsynced.addAndGet(n);
        }
        if (fsync && unsynced.get() > 0) {
            fsync();
        }
    }

    /** Forces written data to disk; safe to call from the background thread. */
    void fsync() throws IOException {
        FileChannel ch = channel;
        if (ch == null) {
            return;
        }
        long pending = unsynced.get();
        if (pending == 0) {
            return;
        }
        ch.force(false);
        unsynced.addAndGet(-pending);
    }

    void startRewrite() {
        rewriteBuf = new OutBuf(64 * 1024);
        rewriteSelectedDb = -1;
    }

    void abortRewrite() {
        rewriteBuf = null;
    }

    void close() throws IOException {
        if (channel != null) {
            flush(true);
            channel.close();
            channel = null;
        }
    }

    /** Reopens the file after the rewritten version replaced it. */
    void reopenAfterRewrite() throws IOException {
        open();
        baseSize = currentSize;
        rewriteBuf = null;
    }

    /**
     * Produces the shortest command sequence that rebuilds the current dataset: one SET / RPUSH /
     * SADD / HSET / ZADD per key (batched 64 elements per command) plus PEXPIREAT for keys with a TTL.
     */
    static OutBuf rewrite(Server server) {
        OutBuf out = new OutBuf(64 * 1024);
        long now = System.currentTimeMillis();
        for (Database db : server.databases()) {
            if (db.size() == 0) {
                continue;
            }
            out.command(new byte[][]{SELECT, Integer.toString(db.id).getBytes(StandardCharsets.US_ASCII)});
            for (Entry e : db.entries()) {
                if (e.expireAt >= 0 && e.expireAt <= now) {
                    continue;
                }
                byte[] key = e.key.bytes();
                Object v = e.value;
                if (v instanceof byte[] b) {
                    out.command(new byte[][]{bytes("SET"), key, b});
                } else if (v instanceof ListValue l) {
                    batched(out, "RPUSH", key, l, 1);
                } else if (v instanceof SetValue s) {
                    batched(out, "SADD", key, s, 1);
                } else if (v instanceof HashValue h) {
                    List<ByteString> flat = new ArrayList<>(h.size() * 2);
                    for (Map.Entry<ByteString, ByteString> f : h.entrySet()) {
                        flat.add(f.getKey());
                        flat.add(f.getValue());
                    }
                    batched(out, "HSET", key, flat, 2);
                } else if (v instanceof ZSet z) {
                    List<ByteString> flat = new ArrayList<>(z.size() * 2);
                    for (SkipList.Node n = z.list().first(); n != null; n = n.next()) {
                        flat.add(ByteString.of(Numbers.doubleBytes(n.score())));
                        flat.add(n.member());
                    }
                    batched(out, "ZADD", key, flat, 2);
                }
                if (e.expireAt >= 0) {
                    out.command(new byte[][]{bytes("PEXPIREAT"), key, Numbers.longBytes(e.expireAt)});
                }
            }
        }
        return out;
    }

    private static void batched(OutBuf out, String cmd, byte[] key, Iterable<ByteString> items, int itemWidth) {
        List<byte[]> argv = new ArrayList<>();
        int perCommand = ITEMS_PER_COMMAND * itemWidth;
        for (ByteString item : items) {
            if (argv.isEmpty()) {
                argv.add(bytes(cmd));
                argv.add(key);
            }
            argv.add(item.bytes());
            if (argv.size() - 2 == perCommand) {
                out.command(argv.toArray(new byte[0][]));
                argv.clear();
            }
        }
        if (!argv.isEmpty()) {
            out.command(argv.toArray(new byte[0][]));
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}
