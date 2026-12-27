package denis.commands;

/**
 * Thrown by a command handler to reply with a Redis error. Handlers validate their input before
 * writing any reply, so throwing never leaves a half-written reply behind. No stack trace is captured:
 * these are ordinary control flow, not bugs.
 */
public final class CommandError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public static final CommandError WRONGTYPE =
            new CommandError("WRONGTYPE Operation against a key holding the wrong kind of value");
    public static final CommandError SYNTAX = new CommandError("ERR syntax error");
    public static final CommandError NOT_INTEGER = new CommandError("ERR value is not an integer or out of range");
    public static final CommandError NOT_FLOAT = new CommandError("ERR value is not a valid float");
    public static final CommandError OVERFLOW = new CommandError("ERR increment or decrement would overflow");
    public static final CommandError NO_SUCH_KEY = new CommandError("ERR no such key");
    public static final CommandError INDEX_OUT_OF_RANGE = new CommandError("ERR index out of range");
    public static final CommandError MIN_MAX_NOT_FLOAT = new CommandError("ERR min or max is not a float");
    public static final CommandError NOT_POSITIVE =
            new CommandError("ERR value is out of range, must be positive");

    public CommandError(String message) {
        super(message, null, false, false);
    }
}
