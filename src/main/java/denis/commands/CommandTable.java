package denis.commands;

import java.util.Collection;
import java.util.HashMap;

/** Name to {@link Command} lookup, filled by each command family's register method. */
public final class CommandTable {
    private final HashMap<String, Command> map = new HashMap<>();

    public static CommandTable create() {
        CommandTable t = new CommandTable();
        StringCommands.register(t);
        KeyCommands.register(t);
        ListCommands.register(t);
        HashCommands.register(t);
        SetCommands.register(t);
        ZSetCommands.register(t);
        PubSubCommands.register(t);
        TransactionCommands.register(t);
        ServerCommands.register(t);
        ReplicationCommands.register(t);
        return t;
    }

    void add(String name, int arity, int flags, int firstKey, int lastKey, int step, Command.Handler h) {
        map.put(name, new Command(name, arity, flags, firstKey, lastKey, step, h));
    }

    public Command get(String lowerName) {
        return map.get(lowerName);
    }

    public Collection<Command> all() {
        return map.values();
    }

    public int size() {
        return map.size();
    }
}
