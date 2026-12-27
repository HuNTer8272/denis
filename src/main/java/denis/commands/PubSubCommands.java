package denis.commands;

import denis.server.Client;
import denis.util.ByteString;

import java.util.List;

import static denis.commands.Command.FAST;
import static denis.commands.Command.PUBSUB_OK;
import static denis.commands.Util.is;

/** SUBSCRIBE, PSUBSCRIBE, PUBLISH and the PUBSUB introspection command. */
final class PubSubCommands {
    private PubSubCommands() {
    }

    static void register(CommandTable t) {
        t.add("subscribe", -2, PUBSUB_OK, 0, 0, 0, (c, a) -> {
            noSubscribeInTransaction(c, "SUBSCRIBE");
            for (int i = 1; i < a.length; i++) {
                c.server.pubsub.subscribe(c, ByteString.of(a[i]));
            }
        });
        t.add("psubscribe", -2, PUBSUB_OK, 0, 0, 0, (c, a) -> {
            noSubscribeInTransaction(c, "PSUBSCRIBE");
            for (int i = 1; i < a.length; i++) {
                c.server.pubsub.psubscribe(c, ByteString.of(a[i]));
            }
        });
        t.add("unsubscribe", -1, PUBSUB_OK, 0, 0, 0, (c, a) -> {
            if (a.length == 1) {
                c.server.pubsub.unsubscribeAllChannels(c, true);
            } else {
                for (int i = 1; i < a.length; i++) {
                    c.server.pubsub.unsubscribe(c, ByteString.of(a[i]), true);
                }
            }
        });
        t.add("punsubscribe", -1, PUBSUB_OK, 0, 0, 0, (c, a) -> {
            if (a.length == 1) {
                c.server.pubsub.unsubscribeAllPatterns(c, true);
            } else {
                for (int i = 1; i < a.length; i++) {
                    c.server.pubsub.punsubscribe(c, ByteString.of(a[i]), true);
                }
            }
        });
        t.add("publish", 3, FAST, 0, 0, 0, PubSubCommands::publish);
        t.add("pubsub", -2, 0, 0, 0, 0, PubSubCommands::pubsub);
    }

    private static void noSubscribeInTransaction(Client c, String name) {
        if (c.server.isInExec()) {
            throw new CommandError("ERR " + name + " isn't allowed for a DENY BLOCKING client");
        }
    }

    private static void publish(Client c, byte[][] a) {
        int receivers = c.server.pubsub.publish(ByteString.of(a[1]), ByteString.of(a[2]));
        // replicas re-publish to their own subscribers; PUBLISH is not data, so it never goes to the AOF
        if (!c.is(Client.FLAG_MASTER)) {
            c.server.repl.feed(c.db.id, a);
        }
        c.integer(receivers);
    }

    private static void pubsub(Client c, byte[][] a) {
        if (is(a[1], "channels") && a.length <= 3) {
            List<ByteString> channels = c.server.pubsub.activeChannels(a.length == 3 ? a[2] : null);
            c.array(channels.size());
            for (ByteString ch : channels) {
                c.bulk(ch);
            }
        } else if (is(a[1], "numsub")) {
            c.array((a.length - 2) * 2);
            for (int i = 2; i < a.length; i++) {
                ByteString ch = ByteString.of(a[i]);
                c.bulk(ch);
                c.integer(c.server.pubsub.subscriberCount(ch));
            }
        } else if (is(a[1], "numpat") && a.length == 2) {
            c.integer(c.server.pubsub.patternCount());
        } else {
            throw new CommandError("ERR unknown subcommand or wrong number of arguments for '"
                    + new String(a[1]) + "'. Try PUBSUB HELP.");
        }
    }
}
