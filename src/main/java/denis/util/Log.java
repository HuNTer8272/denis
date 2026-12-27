package denis.util;

import java.io.PrintStream;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.function.Supplier;

/** A small logger that prints lines in the same shape as Redis's log: {@code pid:role date level msg}. */
public final class Log {
    public enum Level { DEBUG, VERBOSE, NOTICE, WARNING }

    private static final DateTimeFormatter FORMAT =
            DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm:ss.SSS", Locale.ENGLISH);
    private static final long PID = ProcessHandle.current().pid();

    private volatile Level level;
    private final Supplier<Character> role;
    private final PrintStream out;

    public Log(Level level, Supplier<Character> role) {
        this(level, role, System.out);
    }

    public Log(Level level, Supplier<Character> role, PrintStream out) {
        this.level = level;
        this.role = role;
        this.out = out;
    }

    public void setLevel(Level level) {
        this.level = level;
    }

    public Level level() {
        return level;
    }

    public void debug(String fmt, Object... args) {
        log(Level.DEBUG, '.', fmt, args);
    }

    public void verbose(String fmt, Object... args) {
        log(Level.VERBOSE, '-', fmt, args);
    }

    public void notice(String fmt, Object... args) {
        log(Level.NOTICE, '*', fmt, args);
    }

    public void warning(String fmt, Object... args) {
        log(Level.WARNING, '#', fmt, args);
    }

    private void log(Level at, char mark, String fmt, Object... args) {
        if (at.ordinal() < level.ordinal()) {
            return;
        }
        String msg = args.length == 0 ? fmt : String.format(fmt, args);
        out.println(PID + ":" + role.get() + " " + FORMAT.format(LocalDateTime.now()) + " " + mark + " " + msg);
    }
}
