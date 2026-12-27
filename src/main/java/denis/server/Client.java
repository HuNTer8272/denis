package denis.server;

import denis.commands.Command;
import denis.db.Database;
import denis.protocol.RespReader;
import denis.util.ByteString;
import denis.util.Numbers;
import denis.util.OutBuf;

import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Per-connection state: buffers, selected database, transaction queue, subscriptions, blocking state
 * and replication role. Replies go through the helper methods here, which append RESP to the output
 * buffer and schedule a flush; the event loop writes the bytes out before it next waits for I/O.
 */
public final class Client {
    public static final int FLAG_MASTER = 1;   // the link this replica receives its master's stream on
    public static final int FLAG_REPLICA = 2;  // a replica connected to this server
    public static final int FLAG_MONITOR = 4;
    public static final int FLAG_FAKE = 8;     // AOF loading; no socket

    public final long id;
    public final Server server;
    public final SocketChannel channel;
    public final String addr;
    public final String laddr;
    SelectionKey selectionKey;

    public final RespReader reader = new RespReader();
    public final OutBuf out = new OutBuf();

    public int flags;
    public Database db;
    public String name;
    public String libName;
    public String libVer;
    public final long createdAt;
    public long lastInteraction;
    public boolean authenticated;
    public boolean muted;
    public boolean closeAfterReply;
    public boolean closed;
    boolean pendingWrite;
    public String lastCommand = "NULL";

    // MULTI / EXEC
    public boolean inMulti;
    public boolean multiError;
    public boolean dirtyCas;
    public final List<QueuedCommand> queued = new ArrayList<>();
    public final List<WatchedKey> watched = new ArrayList<>();

    public record QueuedCommand(Command cmd, byte[][] argv) {
    }

    public record WatchedKey(Database db, ByteString key) {
    }

    // Pub/Sub
    public final LinkedHashSet<ByteString> channels = new LinkedHashSet<>();
    public final LinkedHashSet<ByteString> patterns = new LinkedHashSet<>();

    // Blocking commands (BLPOP, BRPOP, BLMOVE, WAIT)
    public BlockState blocked;

    // Replication (master side: this client is a replica)
    public long replAckOffset;
    public long replAckTime;
    public int replListeningPort;

    Client(long id, Server server, SocketChannel channel, String addr, String laddr) {
        this.id = id;
        this.server = server;
        this.channel = channel;
        this.addr = addr;
        this.laddr = laddr;
        this.createdAt = System.currentTimeMillis();
        this.lastInteraction = createdAt;
        this.db = server.databases()[0];
        this.authenticated = server.config().requirepass == null;
    }

    public boolean is(int flag) {
        return (flags & flag) != 0;
    }

    public boolean isSubscribed() {
        return !channels.isEmpty() || !patterns.isEmpty();
    }

    public int subscriptionCount() {
        return channels.size() + patterns.size();
    }

    private void wrote() {
        if (!pendingWrite) {
            pendingWrite = true;
            server.loop().schedulePendingWrite(this);
        }
    }

    // ------------------------------------------------------------------ replies

    public void ok() {
        if (!muted) {
            out.ok();
            wrote();
        }
    }

    public void simple(String s) {
        if (!muted) {
            out.simple(s);
            wrote();
        }
    }

    public void error(String s) {
        if (!muted) {
            out.error(s);
            wrote();
        }
    }

    public void integer(long v) {
        if (!muted) {
            out.integer(v);
            wrote();
        }
    }

    public void bulk(byte[] b) {
        if (!muted) {
            out.bulk(b);
            wrote();
        }
    }

    public void bulk(ByteString s) {
        bulk(s.bytes());
    }

    public void bulk(String s) {
        if (!muted) {
            out.bulk(s);
            wrote();
        }
    }

    /** Bulk reply, or a null bulk when b is null. */
    public void bulkOrNull(byte[] b) {
        if (b == null) {
            nullBulk();
        } else {
            bulk(b);
        }
    }

    public void bulkDouble(double d) {
        bulk(Numbers.formatDouble(d));
    }

    public void nullBulk() {
        if (!muted) {
            out.nullBulk();
            wrote();
        }
    }

    public void array(int n) {
        if (!muted) {
            out.arrayHeader(n);
            wrote();
        }
    }

    public void nullArray() {
        if (!muted) {
            out.nullArray();
            wrote();
        }
    }

    /** Appends bytes that are already RESP-encoded (pub/sub messages, the replication stream). */
    public void raw(OutBuf encoded) {
        if (!muted) {
            out.write(encoded);
            wrote();
        }
    }

    public void raw(byte[] encoded, int off, int len) {
        if (!muted) {
            out.write(encoded, off, len);
            wrote();
        }
    }

    public String describe() {
        StringBuilder flagsText = new StringBuilder();
        if (is(FLAG_MASTER)) {
            flagsText.append('M');
        }
        if (is(FLAG_REPLICA)) {
            flagsText.append('S');
        }
        if (is(FLAG_MONITOR)) {
            flagsText.append('O');
        }
        if (inMulti) {
            flagsText.append('x');
        }
        if (blocked != null) {
            flagsText.append('b');
        }
        if (flagsText.isEmpty()) {
            flagsText.append('N');
        }
        long now = System.currentTimeMillis();
        return "id=" + id
                + " addr=" + addr
                + " laddr=" + laddr
                + " name=" + (name == null ? "" : name)
                + " age=" + (now - createdAt) / 1000
                + " idle=" + (now - lastInteraction) / 1000
                + " flags=" + flagsText
                + " db=" + db.id
                + " sub=" + channels.size()
                + " psub=" + patterns.size()
                + " multi=" + (inMulti ? queued.size() : -1)
                + " qbuf=" + reader.pending()
                + " obl=" + out.size()
                + " cmd=" + lastCommand.toLowerCase()
                + " lib-name=" + (libName == null ? "" : libName)
                + " lib-ver=" + (libVer == null ? "" : libVer);
    }
}
