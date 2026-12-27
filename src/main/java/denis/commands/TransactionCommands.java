package denis.commands;

import static denis.commands.Command.FAST;
import static denis.commands.Command.TX_CONTROL;
import static denis.commands.Util.key;

/**
 * MULTI / EXEC / DISCARD / WATCH. Queued commands run back to back on the single event-loop thread, so a
 * transaction is atomic without locks. WATCH gives optimistic locking: any change to a watched key
 * (a write, an expiry, an eviction, a flush) marks the watching clients dirty, and their EXEC then
 * returns a null reply instead of running.
 */
final class TransactionCommands {
    private TransactionCommands() {
    }

    static void register(CommandTable t) {
        t.add("multi", 1, TX_CONTROL | FAST, 0, 0, 0, (c, a) -> {
            if (c.inMulti) {
                throw new CommandError("ERR MULTI calls can not be nested");
            }
            c.inMulti = true;
            c.ok();
        });
        t.add("exec", 1, TX_CONTROL, 0, 0, 0, (c, a) -> c.server.exec(c));
        t.add("discard", 1, TX_CONTROL | FAST, 0, 0, 0, (c, a) -> {
            if (!c.inMulti) {
                throw new CommandError("ERR DISCARD without MULTI");
            }
            c.server.discardTransaction(c);
            c.ok();
        });
        t.add("watch", -2, TX_CONTROL | FAST, 1, -1, 1, (c, a) -> {
            if (c.inMulti) {
                throw new CommandError("ERR WATCH inside MULTI is not allowed");
            }
            for (int i = 1; i < a.length; i++) {
                c.server.watch(c, key(a[i]));
            }
            c.ok();
        });
        t.add("unwatch", 1, FAST, 0, 0, 0, (c, a) -> {
            c.server.unwatchAll(c);
            c.ok();
        });
    }
}
