package denis;

/** Version strings. Clients use the Redis version Denis reports for feature detection. */
public final class Version {
    public static final String VERSION = "1.0.0";
    /** The Redis version whose RESP2 command surface Denis follows. */
    public static final String REDIS_COMPAT = "7.2.0";

    private Version() {
    }
}
