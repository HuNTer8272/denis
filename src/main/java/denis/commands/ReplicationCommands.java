package denis.commands;

import denis.server.BlockState;
import denis.server.Client;

import java.nio.charset.StandardCharsets;

import static denis.commands.Command.ADMIN;
import static denis.commands.Command.FAST;
import static denis.commands.Util.is;
import static denis.commands.Util.parseLong;

/** REPLICAOF, the replica handshake (REPLCONF, PSYNC, SYNC), WAIT and ROLE. */
final class ReplicationCommands {
    private ReplicationCommands() {
    }

    static void register(CommandTable t) {
        t.add("replicaof", 3, ADMIN, 0, 0, 0, ReplicationCommands::replicaof);
        t.add("slaveof", 3, ADMIN, 0, 0, 0, ReplicationCommands::replicaof);
        t.add("replconf", -1, ADMIN, 0, 0, 0, ReplicationCommands::replconf);
        t.add("psync", -3, ADMIN, 0, 0, 0, (c, a) -> {
            if (c.inMulti) {
                throw new CommandError("ERR Replica can't be used inside a transaction");
            }
            long offset;
            try {
                offset = Long.parseLong(new String(a[2], StandardCharsets.US_ASCII));
            } catch (NumberFormatException e) {
                throw CommandError.NOT_INTEGER;
            }
            c.server.repl.psync(c, new String(a[1], StandardCharsets.US_ASCII), offset);
        });
        t.add("sync", 1, ADMIN, 0, 0, 0, (c, a) -> c.server.repl.fullResync(c, false));
        t.add("wait", 3, 0, 0, 0, 0, ReplicationCommands::waitCmd);
        t.add("role", 1, FAST, 0, 0, 0, (c, a) -> c.server.repl.role(c));
    }

    private static void replicaof(Client c, byte[][] a) {
        if (is(a[1], "no") && is(a[2], "one")) {
            c.server.repl.replicaOfNoOne();
            c.ok();
            return;
        }
        long port = parseLong(a[2]);
        if (port < 1 || port > 65535) {
            throw new CommandError("ERR Invalid master port");
        }
        String host = new String(a[1], StandardCharsets.UTF_8);
        if (c.server.isReplica() && host.equals(c.server.repl.masterHost()) && port == c.server.repl.masterPort()) {
            c.simple("OK Already connected to specified master");
            return;
        }
        c.server.repl.replicaOf(host, (int) port);
        c.ok();
    }

    private static void replconf(Client c, byte[][] a) {
        if (a.length % 2 == 0) {
            throw CommandError.SYNTAX;
        }
        for (int i = 1; i < a.length; i += 2) {
            String opt = Util.lower(a[i]);
            switch (opt) {
                case "listening-port" -> c.replListeningPort = (int) parseLong(a[i + 1]);
                case "ip-address", "capa" -> {
                    // accepted for compatibility
                }
                case "ack" -> {
                    // REPLCONF ACK never gets a reply
                    c.server.repl.ack(c, parseLong(a[i + 1]));
                    return;
                }
                case "getack" -> {
                    if (c.is(Client.FLAG_MASTER)) {
                        c.server.repl.replyAck(c);
                    }
                    return;
                }
                default -> throw new CommandError("ERR Unrecognized REPLCONF option: " + opt);
            }
        }
        c.ok();
    }

    /**
     * WAIT numreplicas timeout: blocks until that many replicas acknowledged every write made so far, or
     * the timeout (ms, 0 = forever) passes; replies with the number of replicas that acknowledged.
     */
    private static void waitCmd(Client c, byte[][] a) {
        if (c.server.isReplica()) {
            throw new CommandError("ERR WAIT cannot be used with replica instances. "
                    + "Please also note that since Redis 4.0 if a replica is configured to be writable "
                    + "(which is not the default) writes to replicas are just local and are not propagated.");
        }
        long numReplicas = parseLong(a[1]);
        long timeout = parseLong(a[2]);
        if (timeout < 0) {
            throw new CommandError("ERR timeout is negative");
        }
        long target = c.server.repl.offset();
        int acked = c.server.repl.countAcked(target);
        if (acked >= numReplicas || c.server.isInExec()) {
            c.integer(acked);
            return;
        }
        long deadline = timeout == 0 ? 0 : System.currentTimeMillis() + timeout;
        c.server.block(c, BlockState.waitForReplicas(target, (int) Math.min(numReplicas, Integer.MAX_VALUE), deadline));
        c.server.repl.requestAcks();
    }
}
