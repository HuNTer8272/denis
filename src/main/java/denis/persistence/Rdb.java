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
import denis.util.OutBuf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * Point-in-time snapshot format ("Denis RDB"). Compact binary, one pass to write, one pass to read:
 *
 * <pre>
 *   "DENIS-RDB" version:u8
 *   { 0xFA aux-key aux-value }                      metadata (version, creation time)
 *   { 0xFE db:varint                                select database
 *     { [0xFC expire-ms:i64] type:u8 key value } }  one record per key
 *   0xFF crc32:i64                                  end marker and checksum of everything before it
 * </pre>
 *
 * Strings are a varint length followed by the bytes. Collections are a varint count followed by
 * their elements; sorted-set scores are stored as raw IEEE-754 bits so they round-trip exactly.
 * This is Denis's own format, not Redis's RDB: real Redis files cannot be loaded and vice versa.
 */
public final class Rdb {
    static final byte[] MAGIC = "DENIS-RDB".getBytes(StandardCharsets.US_ASCII);
    static final int VERSION = 1;

    static final int OP_AUX = 0xFA;
    static final int OP_EXPIRE_MS = 0xFC;
    static final int OP_SELECTDB = 0xFE;
    static final int OP_EOF = 0xFF;

    static final int TYPE_STRING = 0;
    static final int TYPE_LIST = 1;
    static final int TYPE_SET = 2;
    static final int TYPE_ZSET = 3;
    static final int TYPE_HASH = 4;

    private Rdb() {
    }

    /** Serializes every database. Runs on the loop thread, so the snapshot is consistent. */
    public static OutBuf serialize(Server server) {
        OutBuf out = new OutBuf(64 * 1024);
        out.write(MAGIC).write(VERSION);
        aux(out, "denis-ver", denis.Version.VERSION);
        aux(out, "ctime", Long.toString(System.currentTimeMillis() / 1000));
        long now = System.currentTimeMillis();
        for (Database db : server.databases()) {
            if (db.size() == 0) {
                continue;
            }
            out.write(OP_SELECTDB).writeVarLong(db.id);
            for (Entry e : db.entries()) {
                if (e.expireAt >= 0 && e.expireAt <= now && !server.isReplica()) {
                    continue; // already expired: no point saving it
                }
                if (e.expireAt >= 0) {
                    out.write(OP_EXPIRE_MS).writeInt64(e.expireAt);
                }
                writeEntry(out, e.key, e.value);
            }
        }
        out.write(OP_EOF);
        CRC32 crc = new CRC32();
        crc.update(out.array(), out.start(), out.size());
        out.writeInt64(crc.getValue());
        return out;
    }

    private static void aux(OutBuf out, String key, String value) {
        out.write(OP_AUX);
        str(out, key.getBytes(StandardCharsets.UTF_8));
        str(out, value.getBytes(StandardCharsets.UTF_8));
    }

    private static void str(OutBuf out, byte[] b) {
        out.writeVarLong(b.length).write(b);
    }

    private static void writeEntry(OutBuf out, ByteString key, Object value) {
        if (value instanceof byte[] b) {
            out.write(TYPE_STRING);
            str(out, key.bytes());
            str(out, b);
        } else if (value instanceof ListValue l) {
            out.write(TYPE_LIST);
            str(out, key.bytes());
            out.writeVarLong(l.size());
            for (ByteString s : l) {
                str(out, s.bytes());
            }
        } else if (value instanceof SetValue s) {
            out.write(TYPE_SET);
            str(out, key.bytes());
            out.writeVarLong(s.size());
            for (ByteString m : s) {
                str(out, m.bytes());
            }
        } else if (value instanceof ZSet z) {
            out.write(TYPE_ZSET);
            str(out, key.bytes());
            out.writeVarLong(z.size());
            for (SkipList.Node n = z.list().first(); n != null; n = n.next()) {
                str(out, n.member().bytes());
                out.writeInt64(Double.doubleToRawLongBits(n.score()));
            }
        } else if (value instanceof HashValue h) {
            out.write(TYPE_HASH);
            str(out, key.bytes());
            out.writeVarLong(h.size());
            for (Map.Entry<ByteString, ByteString> f : h.entrySet()) {
                str(out, f.getKey().bytes());
                str(out, f.getValue().bytes());
            }
        } else {
            throw new IllegalStateException("cannot serialize " + value.getClass());
        }
    }

    /**
     * Loads a snapshot into the server's databases (which the caller has emptied).
     *
     * @param keepExpired replicas keep keys whose TTL already passed and wait for the master's DEL
     * @return number of keys loaded
     */
    public static long load(Server server, byte[] data, boolean keepExpired) throws IOException {
        Reader r = new Reader(data);
        for (byte m : MAGIC) {
            if (r.u8() != (m & 0xFF)) {
                throw new IOException("Wrong signature trying to load DB from file");
            }
        }
        int version = r.u8();
        if (version != VERSION) {
            throw new IOException("Can't handle RDB format version " + version);
        }
        if (data.length < MAGIC.length + 1 + 9) {
            throw new IOException("Short read loading DB");
        }
        CRC32 crc = new CRC32();
        crc.update(data, 0, data.length - 8);
        long stored = 0;
        for (int i = data.length - 8; i < data.length; i++) {
            stored = (stored << 8) | (data[i] & 0xFF);
        }
        if (stored != crc.getValue()) {
            throw new IOException("Wrong RDB checksum. Aborting now.");
        }
        Database[] dbs = server.databases();
        Database db = dbs[0];
        long now = System.currentTimeMillis();
        long loaded = 0;
        long expireAt = -1;
        while (true) {
            int op = r.u8();
            switch (op) {
                case OP_EOF -> {
                    return loaded;
                }
                case OP_AUX -> {
                    r.bytes();
                    r.bytes();
                }
                case OP_SELECTDB -> {
                    long id = r.varLong();
                    if (id < 0 || id >= dbs.length) {
                        throw new IOException("FATAL: Data file was created with a Denis server configured "
                                + "to handle more than " + dbs.length + " databases.");
                    }
                    db = dbs[(int) id];
                }
                case OP_EXPIRE_MS -> expireAt = r.i64();
                default -> {
                    ByteString key = ByteString.of(r.bytes());
                    Object value = readValue(r, op);
                    if (expireAt < 0 || expireAt > now || keepExpired) {
                        db.load(key, value, expireAt);
                        loaded++;
                    }
                    expireAt = -1;
                }
            }
        }
    }

    private static Object readValue(Reader r, int type) throws IOException {
        switch (type) {
            case TYPE_STRING:
                return r.bytes();
            case TYPE_LIST: {
                long n = r.varLong();
                ListValue l = new ListValue();
                for (long i = 0; i < n; i++) {
                    l.addLast(ByteString.of(r.bytes()));
                }
                return l;
            }
            case TYPE_SET: {
                long n = r.varLong();
                SetValue s = new SetValue();
                for (long i = 0; i < n; i++) {
                    s.add(ByteString.of(r.bytes()));
                }
                return s;
            }
            case TYPE_ZSET: {
                long n = r.varLong();
                ZSet z = new ZSet();
                for (long i = 0; i < n; i++) {
                    ByteString m = ByteString.of(r.bytes());
                    z.put(m, Double.longBitsToDouble(r.i64()));
                }
                return z;
            }
            case TYPE_HASH: {
                long n = r.varLong();
                HashValue h = new HashValue();
                for (long i = 0; i < n; i++) {
                    ByteString f = ByteString.of(r.bytes());
                    h.put(f, ByteString.of(r.bytes()));
                }
                return h;
            }
            default:
                throw new IOException("Unknown RDB value type " + type);
        }
    }

    /** Bounds-checked reader over a snapshot. */
    static final class Reader {
        private final byte[] data;
        private int pos;

        Reader(byte[] data) {
            this.data = data;
        }

        int u8() throws IOException {
            if (pos >= data.length) {
                throw new IOException("Short read loading DB");
            }
            return data[pos++] & 0xFF;
        }

        long varLong() throws IOException {
            long v = 0;
            int shift = 0;
            while (true) {
                int b = u8();
                v |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    return v;
                }
                shift += 7;
                if (shift > 63) {
                    throw new IOException("Corrupt length in DB");
                }
            }
        }

        long i64() throws IOException {
            long v = 0;
            for (int i = 0; i < 8; i++) {
                v = (v << 8) | u8();
            }
            return v;
        }

        byte[] bytes() throws IOException {
            long n = varLong();
            if (n < 0 || n > data.length - pos) {
                throw new IOException("Short read loading DB");
            }
            byte[] b = java.util.Arrays.copyOfRange(data, pos, pos + (int) n);
            pos += (int) n;
            return b;
        }
    }
}
