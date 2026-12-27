package denis.server;

import denis.util.ByteString;
import denis.util.Glob;
import denis.util.OutBuf;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Channel and pattern subscriptions. Messages are encoded once and copied into each subscriber's buffer. */
public final class PubSub {
    private static final byte[] MESSAGE = Server.bytes("message");
    private static final byte[] PMESSAGE = Server.bytes("pmessage");
    private static final byte[] SUBSCRIBE = Server.bytes("subscribe");
    private static final byte[] UNSUBSCRIBE = Server.bytes("unsubscribe");
    private static final byte[] PSUBSCRIBE = Server.bytes("psubscribe");
    private static final byte[] PUNSUBSCRIBE = Server.bytes("punsubscribe");

    private final Server server;
    private final HashMap<ByteString, LinkedHashSet<Client>> channels = new HashMap<>();
    private final LinkedHashMap<ByteString, LinkedHashSet<Client>> patterns = new LinkedHashMap<>();

    PubSub(Server server) {
        this.server = server;
    }

    public void subscribe(Client c, ByteString channel) {
        if (c.channels.add(channel)) {
            channels.computeIfAbsent(channel, k -> new LinkedHashSet<>()).add(c);
        }
        confirm(c, SUBSCRIBE, channel);
    }

    public void psubscribe(Client c, ByteString pattern) {
        if (c.patterns.add(pattern)) {
            patterns.computeIfAbsent(pattern, k -> new LinkedHashSet<>()).add(c);
        }
        confirm(c, PSUBSCRIBE, pattern);
    }

    public void unsubscribe(Client c, ByteString channel, boolean notify) {
        if (c.channels.remove(channel)) {
            LinkedHashSet<Client> subs = channels.get(channel);
            if (subs != null) {
                subs.remove(c);
                if (subs.isEmpty()) {
                    channels.remove(channel);
                }
            }
        }
        if (notify) {
            confirm(c, UNSUBSCRIBE, channel);
        }
    }

    public void punsubscribe(Client c, ByteString pattern, boolean notify) {
        if (c.patterns.remove(pattern)) {
            LinkedHashSet<Client> subs = patterns.get(pattern);
            if (subs != null) {
                subs.remove(c);
                if (subs.isEmpty()) {
                    patterns.remove(pattern);
                }
            }
        }
        if (notify) {
            confirm(c, PUNSUBSCRIBE, pattern);
        }
    }

    /** UNSUBSCRIBE with no arguments: leaves every channel, replying once per channel. */
    public void unsubscribeAllChannels(Client c, boolean notify) {
        if (c.channels.isEmpty()) {
            if (notify) {
                confirm(c, UNSUBSCRIBE, null);
            }
            return;
        }
        for (ByteString ch : new ArrayList<>(c.channels)) {
            unsubscribe(c, ch, notify);
        }
    }

    public void unsubscribeAllPatterns(Client c, boolean notify) {
        if (c.patterns.isEmpty()) {
            if (notify) {
                confirm(c, PUNSUBSCRIBE, null);
            }
            return;
        }
        for (ByteString p : new ArrayList<>(c.patterns)) {
            punsubscribe(c, p, notify);
        }
    }

    void unsubscribeAll(Client c, boolean notify) {
        if (!c.channels.isEmpty()) {
            unsubscribeAllChannels(c, notify);
        }
        if (!c.patterns.isEmpty()) {
            unsubscribeAllPatterns(c, notify);
        }
    }

    private static void confirm(Client c, byte[] kind, ByteString name) {
        c.array(3);
        c.bulk(kind);
        if (name == null) {
            c.nullBulk();
        } else {
            c.bulk(name);
        }
        c.integer(c.subscriptionCount());
    }

    /** Delivers a message to channel and pattern subscribers; returns how many received it. */
    public int publish(ByteString channel, ByteString message) {
        int receivers = 0;
        LinkedHashSet<Client> subs = channels.get(channel);
        if (subs != null && !subs.isEmpty()) {
            OutBuf msg = new OutBuf(32 + channel.length() + message.length());
            msg.arrayHeader(3).bulk(MESSAGE).bulk(channel).bulk(message);
            for (Client c : subs) {
                c.raw(msg);
                receivers++;
            }
        }
        for (Map.Entry<ByteString, LinkedHashSet<Client>> e : patterns.entrySet()) {
            if (!Glob.match(e.getKey(), channel)) {
                continue;
            }
            OutBuf msg = new OutBuf(48 + e.getKey().length() + channel.length() + message.length());
            msg.arrayHeader(4).bulk(PMESSAGE).bulk(e.getKey()).bulk(channel).bulk(message);
            for (Client c : e.getValue()) {
                c.raw(msg);
                receivers++;
            }
        }
        server.stats.pubsubMessages++;
        return receivers;
    }

    public List<ByteString> activeChannels(byte[] pattern) {
        List<ByteString> out = new ArrayList<>();
        for (ByteString ch : channels.keySet()) {
            if (pattern == null || Glob.match(pattern, ch.bytes())) {
                out.add(ch);
            }
        }
        return out;
    }

    public int subscriberCount(ByteString channel) {
        LinkedHashSet<Client> subs = channels.get(channel);
        return subs == null ? 0 : subs.size();
    }

    public int patternCount() {
        return patterns.size();
    }

    public int channelCount() {
        return channels.size();
    }
}
