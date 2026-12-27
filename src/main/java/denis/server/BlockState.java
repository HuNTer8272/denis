package denis.server;

import denis.db.Database;
import denis.util.ByteString;

import java.util.List;

/** Why and until when a client is blocked: on list keys (BLPOP/BRPOP/BLMOVE) or on replica acks (WAIT). */
public final class BlockState {
    public enum Type { LIST, WAIT }

    public final Type type;
    /** Absolute deadline in unix ms, or 0 to block forever. */
    public final long timeoutAt;

    // LIST
    public final Database db;
    public final List<ByteString> keys;
    public final boolean popLeft;
    /** BLMOVE destination, or null for BLPOP/BRPOP. */
    public final ByteString moveTarget;
    public final boolean pushLeft;

    // WAIT
    public final long waitOffset;
    public final int waitReplicas;

    private BlockState(Type type, long timeoutAt, Database db, List<ByteString> keys, boolean popLeft,
                       ByteString moveTarget, boolean pushLeft, long waitOffset, int waitReplicas) {
        this.type = type;
        this.timeoutAt = timeoutAt;
        this.db = db;
        this.keys = keys;
        this.popLeft = popLeft;
        this.moveTarget = moveTarget;
        this.pushLeft = pushLeft;
        this.waitOffset = waitOffset;
        this.waitReplicas = waitReplicas;
    }

    public static BlockState list(Database db, List<ByteString> keys, long timeoutAt, boolean popLeft,
                                  ByteString moveTarget, boolean pushLeft) {
        return new BlockState(Type.LIST, timeoutAt, db, keys, popLeft, moveTarget, pushLeft, 0, 0);
    }

    public static BlockState waitForReplicas(long offset, int replicas, long timeoutAt) {
        return new BlockState(Type.WAIT, timeoutAt, null, List.of(), false, null, false, offset, replicas);
    }
}
