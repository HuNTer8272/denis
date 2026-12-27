package denis.replication;

import denis.db.Database;
import denis.persistence.Rdb;
import denis.protocol.ProtocolException;
import denis.server.Client;
import denis.server.Server;
import denis.util.OutBuf;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Master-replica replication, following Redis's PSYNC protocol.
 *
 * <p><b>As a master</b>, every write is appended to a replication stream: the same RESP commands that go
 * to the AOF. The stream has an id (replid) and a byte offset. It is copied to each connected replica
 * and into a ring-buffer backlog. A new replica gets {@code +FULLRESYNC <replid> <offset>} followed by a
 * snapshot and then the live stream; a replica that reconnects with an offset still in the backlog gets
 * {@code +CONTINUE} and only the bytes it missed.
 *
 * <p><b>As a replica</b>, a background thread runs the handshake (PING, REPLCONF, PSYNC), receives the
 * snapshot and then reads the stream, handing each chunk to the event loop, which executes the commands
 * exactly as the master did. The replica proxies the same bytes into its own backlog, so its offset
 * always equals the master's and it can serve partial resyncs to its own replicas or after a failover.
 */
public final class Replication {
    private static final byte[] PING = bytes("PING");
    private static final byte[] REPLCONF = bytes("REPLCONF");
    private static final byte[] GETACK = bytes("GETACK");
    private static final byte[] STAR = bytes("*");
    private static final byte[] SELECT = bytes("SELECT");

    public enum LinkState { NONE, CONNECT, CONNECTING, SYNC, CONNECTED }

    private final Server server;

    // ---- stream identity (both roles)
    private String replId = newReplId();
    private String replId2 = "0".repeat(40);
    private long secondReplOffset = -1;
    private long masterReplOffset;
    private Backlog backlog;

    // ---- master role
    private final List<Client> replicas = new ArrayList<>();
    private int streamSelectedDb = -1;
    private boolean getAckPending;
    private long lastPing;

    // ---- replica role
    private String masterHost;
    private int masterPort;
    private LinkState linkState = LinkState.NONE;
    private Client masterClient;
    private OutputStream masterOut;
    private volatile Socket masterSocket;
    private final AtomicInteger linkGeneration = new AtomicInteger();
    private long lastMasterIo;
    private long lastAckSent;
    private int cachedMasterDb;
    private boolean hasHistory;

    public Replication(Server server) {
        this.server = server;
    }

    private static String newReplId() {
        byte[] b = new byte[20];
        new SecureRandom().nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    public boolean isReplica() {
        return masterHost != null;
    }

    public long offset() {
        return masterReplOffset;
    }

    public String replId() {
        return replId;
    }

    // ================================================================== master side

    /** Appends a write to the replication stream (no-op when nobody has ever replicated from us). */
    public void feed(int db, byte[][] argv) {
        if (isReplica() || (backlog == null && replicas.isEmpty())) {
            return;
        }
        OutBuf enc = new OutBuf(64);
        if (db >= 0 && db != streamSelectedDb) {
            enc.command(new byte[][]{SELECT, bytes(Integer.toString(db))});
            streamSelectedDb = db;
        }
        enc.command(argv);
        appendToStream(enc.array(), enc.start(), enc.size());
    }

    private void appendToStream(byte[] data, int off, int len) {
        if (backlog == null) {
            backlog = new Backlog(server.config().replBacklogSize);
        }
        backlog.append(data, off, len);
        masterReplOffset += len;
        for (Client r : replicas) {
            r.raw(data, off, len);
        }
    }

    /**
     * PSYNC replid offset. Accepts a partial resync when the replica's history matches ours (same replid,
     * or our previous replid up to the point we switched) and the missing bytes are still in the backlog.
     */
    public void psync(Client c, String requestedId, long psyncOffset) {
        if (c.is(Client.FLAG_REPLICA)) {
            return;
        }
        long need = psyncOffset - 1;
        boolean idMatches = requestedId.equals(replId)
                || (requestedId.equals(replId2) && psyncOffset <= secondReplOffset);
        if (!requestedId.equals("?") && idMatches && backlog != null && backlog.covers(need, masterReplOffset)) {
            c.flags |= Client.FLAG_REPLICA;
            c.replAckOffset = need;
            c.replAckTime = System.currentTimeMillis();
            c.simple("CONTINUE " + replId);
            if (need < masterReplOffset) {
                byte[] missing = backlog.copy(need, masterReplOffset);
                c.raw(missing, 0, missing.length);
            }
            replicas.add(c);
            server.stats.syncPartialOk++;
            server.log.notice("Partial resynchronization request from %s accepted. Sending %d bytes of backlog "
                    + "starting from offset %d.", c.addr, masterReplOffset - need, psyncOffset);
            return;
        }
        if (!requestedId.equals("?")) {
            server.stats.syncPartialErr++;
        }
        fullResync(c, true);
    }

    /** Sends a snapshot taken right now, at the current offset, followed by the live stream. */
    public void fullResync(Client c, boolean psyncReply) {
        if (backlog == null) {
            backlog = new Backlog(server.config().replBacklogSize);
        }
        streamSelectedDb = -1; // the next command re-establishes the database for the new replica
        OutBuf rdb = Rdb.serialize(server);
        c.flags |= Client.FLAG_REPLICA;
        c.replAckOffset = masterReplOffset;
        c.replAckTime = System.currentTimeMillis();
        if (psyncReply) {
            c.simple("FULLRESYNC " + replId + " " + masterReplOffset);
        }
        OutBuf header = new OutBuf(32);
        header.write('$').writeLong(rdb.size()).crlf();
        c.raw(header);
        c.raw(rdb); // no trailing CRLF: the stream follows immediately
        replicas.add(c);
        server.stats.syncFull++;
        server.log.notice("Replica %s asks for synchronization; full resync with snapshot of %d bytes at offset %d",
                c.addr, rdb.size(), masterReplOffset);
    }

    /** Input on a replica's link: only REPLCONF ACK is expected there. */
    public void readFromReplica(Client c) {
        while (true) {
            byte[][] argv;
            try {
                argv = c.reader.next();
            } catch (ProtocolException e) {
                server.freeClient(c);
                return;
            }
            if (argv == null) {
                return;
            }
            if (argv.length >= 3 && is(argv[0], "replconf") && is(argv[1], "ack")) {
                try {
                    ack(c, Long.parseLong(new String(argv[2], StandardCharsets.US_ASCII)));
                } catch (NumberFormatException ignored) {
                    // malformed ack: ignore
                }
            }
        }
    }

    public void ack(Client c, long offset) {
        if (offset > c.replAckOffset) {
            c.replAckOffset = offset;
        }
        c.replAckTime = System.currentTimeMillis();
        server.checkWaitingClients();
    }

    public int countAcked(long offset) {
        int n = 0;
        for (Client r : replicas) {
            if (r.replAckOffset >= offset) {
                n++;
            }
        }
        return n;
    }

    public int replicaCount() {
        return replicas.size();
    }

    /** WAIT asked for acknowledgements; GETACK is sent once per loop iteration, however many clients wait. */
    public void requestAcks() {
        getAckPending = true;
    }

    public void replicaDisconnected(Client c) {
        if (replicas.remove(c)) {
            server.log.notice("Connection with replica %s lost.", c.addr);
        }
    }

    public void beforeSleep() {
        if (getAckPending && !replicas.isEmpty()) {
            feedAlways(new byte[][]{REPLCONF, GETACK, STAR});
        }
        getAckPending = false;
    }

    /** Like {@link #feed} but also on a master with no backlog yet; db-independent commands only. */
    private void feedAlways(byte[][] argv) {
        if (isReplica()) {
            return;
        }
        OutBuf enc = new OutBuf(64).command(argv);
        appendToStream(enc.array(), enc.start(), enc.size());
    }

    // ================================================================== replica side

    /** REPLICAOF host port: start following a master (dropping any previous one). */
    public void replicaOf(String host, int port) {
        if (host.equals(masterHost) && port == masterPort) {
            return;
        }
        cancelLink();
        if (!isReplica()) {
            // our own history may continue on the new master (e.g. it used to be our replica)
            hasHistory = backlog != null;
        }
        masterHost = host;
        masterPort = port;
        linkState = LinkState.CONNECT;
        disconnectReplicas(); // they must resync from the new history
        server.config().replicaof = host + " " + port;
        server.log.notice("Connecting to MASTER %s:%d", host, port);
        startLinkThread();
    }

    /** REPLICAOF NO ONE: become a master, keeping the data and continuing the stream under a new id. */
    public void replicaOfNoOne() {
        if (!isReplica()) {
            return;
        }
        cancelLink();
        masterHost = null;
        masterPort = 0;
        linkState = LinkState.NONE;
        server.config().replicaof = null;
        // remember the old id so replicas of our old master can partially resync with us
        replId2 = replId;
        secondReplOffset = masterReplOffset + 1;
        replId = newReplId();
        streamSelectedDb = -1;
        server.log.notice("MASTER MODE enabled (user request from '%s')",
                server.currentClient() == null ? "config" : server.currentClient().addr);
    }

    private void cancelLink() {
        linkGeneration.incrementAndGet();
        closeMasterSocket();
        if (masterClient != null) {
            cachedMasterDb = masterClient.db.id;
            Client mc = masterClient;
            masterClient = null;
            server.freeClient(mc);
        }
        masterOut = null;
    }

    public void shutdown() {
        linkGeneration.incrementAndGet();
        closeMasterSocket();
    }

    private void closeMasterSocket() {
        Socket s = masterSocket;
        masterSocket = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // closing anyway
            }
        }
    }

    private void disconnectReplicas() {
        for (Client r : new ArrayList<>(replicas)) {
            server.freeClient(r);
        }
        replicas.clear();
    }

    private void startLinkThread() {
        int gen = linkGeneration.get();
        String host = masterHost;
        int port = masterPort;
        Thread t = new Thread(() -> linkLoop(gen, host, port), "denis-replica-link");
        t.setDaemon(true);
        t.start();
    }

    private boolean current(int gen) {
        return gen == linkGeneration.get();
    }

    private void linkLoop(int gen, String host, int port) {
        while (current(gen)) {
            try {
                syncWithMaster(gen, host, port);
            } catch (IOException e) {
                if (current(gen)) {
                    server.log.warning("Error condition on socket for SYNC: %s", e.getMessage());
                }
            } catch (Exception e) {
                if (current(gen)) {
                    server.log.warning("Replication link error: %s", e);
                }
            }
            if (!current(gen)) {
                return;
            }
            server.loop().post(() -> linkLost(gen));
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Runs on the link thread: handshake, PSYNC, snapshot transfer, then streaming. */
    private void syncWithMaster(int gen, String host, int port) throws Exception {
        Socket s = new Socket();
        masterSocket = s;
        if (!current(gen)) {
            s.close();
            return;
        }
        s.connect(new InetSocketAddress(host, port), 5000);
        s.setTcpNoDelay(true);
        s.setSoTimeout(server.config().replTimeout * 1000);
        InputStream in = new BufferedInputStream(s.getInputStream(), 64 * 1024);
        OutputStream out = s.getOutputStream();
        server.loop().post(() -> {
            if (current(gen)) {
                linkState = LinkState.CONNECTING;
            }
        });
        server.log.notice("MASTER <-> REPLICA sync started");

        if (server.config().masterauth != null) {
            send(out, bytes("AUTH"), bytes(server.config().masterauth));
            expectOk(in, "AUTH");
        }
        send(out, PING);
        String pong = readLine(in);
        if (pong.startsWith("-") && !pong.startsWith("-NOAUTH")) {
            throw new IOException("Error reply to PING from master: " + pong);
        }
        if (pong.startsWith("-NOAUTH")) {
            throw new IOException("Master requires authentication (set masterauth)");
        }
        send(out, REPLCONF, bytes("listening-port"), bytes(Integer.toString(server.port())));
        readLine(in);
        send(out, REPLCONF, bytes("capa"), bytes("psync2"));
        readLine(in);

        CompletableFuture<String[]> args = new CompletableFuture<>();
        server.loop().post(() -> args.complete(hasHistory
                ? new String[]{replId, Long.toString(masterReplOffset + 1)}
                : new String[]{"?", "-1"}));
        String[] psync = args.get();
        send(out, bytes("PSYNC"), bytes(psync[0]), bytes(psync[1]));
        String reply = readLine(in);
        while (reply.isEmpty()) {
            reply = readLine(in); // masters may send newlines as keepalive while preparing
        }
        if (reply.startsWith("+FULLRESYNC")) {
            String[] parts = reply.split(" ");
            String id = parts[1];
            long offset = Long.parseLong(parts[2].trim());
            server.log.notice("Full resync from master: %s:%d", id, offset);
            byte[] rdb = readBulkPayload(in);
            server.log.notice("MASTER <-> REPLICA sync: received %d bytes of snapshot", rdb.length);
            server.loop().post(() -> fullSyncLoaded(gen, id, offset, rdb, out));
        } else if (reply.startsWith("+CONTINUE")) {
            String newId = reply.length() > 10 ? reply.substring(10).trim() : null;
            server.log.notice("Successful partial resynchronization with master.");
            server.loop().post(() -> partialSyncAccepted(gen, newId, out));
        } else {
            throw new IOException("Unexpected reply to PSYNC from master: " + reply);
        }

        byte[] chunk = new byte[16 * 1024];
        while (current(gen)) {
            int n = in.read(chunk);
            if (n < 0) {
                throw new EOFException("connection closed by master");
            }
            byte[] copy = Arrays.copyOf(chunk, n);
            server.loop().post(() -> feedFromMaster(gen, copy));
        }
    }

    private static void send(OutputStream out, byte[]... argv) throws IOException {
        out.write(new OutBuf(64).command(argv).toByteArray());
        out.flush();
    }

    private static void expectOk(InputStream in, String what) throws IOException {
        String line = readLine(in);
        if (!line.startsWith("+")) {
            throw new IOException("Unable to " + what + " to MASTER: " + line);
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (true) {
            int b = in.read();
            if (b < 0) {
                throw new EOFException("connection closed by master");
            }
            if (b == '\n') {
                byte[] raw = line.toByteArray();
                int len = raw.length > 0 && raw[raw.length - 1] == '\r' ? raw.length - 1 : raw.length;
                return new String(raw, 0, len, StandardCharsets.UTF_8);
            }
            line.write(b);
            if (line.size() > 64 * 1024) {
                throw new IOException("line too long from master");
            }
        }
    }

    private static byte[] readBulkPayload(InputStream in) throws IOException {
        String header = readLine(in);
        while (header.isEmpty()) {
            header = readLine(in);
        }
        if (!header.startsWith("$")) {
            throw new IOException("Bad protocol from MASTER, the first byte is not '$': " + header);
        }
        long len = Long.parseLong(header.substring(1));
        if (len < 0 || len > Integer.MAX_VALUE - 16) {
            throw new IOException("Invalid snapshot length from master: " + len);
        }
        byte[] data = new byte[(int) len];
        int off = 0;
        while (off < data.length) {
            int n = in.read(data, off, data.length - off);
            if (n < 0) {
                throw new EOFException("connection closed while receiving the snapshot");
            }
            off += n;
        }
        return data;
    }

    // ---- these run on the loop thread

    private void fullSyncLoaded(int gen, String id, long offset, byte[] rdb, OutputStream out) {
        if (!current(gen)) {
            return;
        }
        server.log.notice("MASTER <-> REPLICA sync: Flushing old data");
        for (Database db : server.databases()) {
            db.flush();
        }
        server.evictor().clearPool();
        server.setLoading(true);
        try {
            long keys = Rdb.load(server, rdb, true);
            server.log.notice("MASTER <-> REPLICA sync: Loading DB in memory (%d keys)", keys);
        } catch (IOException e) {
            server.log.warning("Failed trying to load the MASTER synchronization DB from socket: %s", e.getMessage());
            server.setLoading(false);
            closeMasterSocket();
            return;
        } finally {
            server.setLoading(false);
        }
        replId = id;
        replId2 = "0".repeat(40);
        secondReplOffset = -1;
        masterReplOffset = offset;
        backlog = new Backlog(server.config().replBacklogSize);
        hasHistory = true;
        disconnectReplicas();
        attachMaster(out, 0);
        server.persistence.datasetReplaced();
        server.log.notice("MASTER <-> REPLICA sync: Finished with success");
    }

    private void partialSyncAccepted(int gen, String newId, OutputStream out) {
        if (!current(gen)) {
            return;
        }
        if (newId != null && !newId.isEmpty() && !newId.equals(replId)) {
            // the master changed id (e.g. it was promoted); keep the old one for our own replicas
            replId2 = replId;
            secondReplOffset = masterReplOffset + 1;
            replId = newId;
            disconnectReplicas();
        }
        if (backlog == null) {
            backlog = new Backlog(server.config().replBacklogSize);
        }
        hasHistory = true;
        attachMaster(out, cachedMasterDb);
    }

    private void attachMaster(OutputStream out, int db) {
        Client mc = server.createFakeClient(Client.FLAG_MASTER);
        mc.db = server.databases()[db];
        masterClient = mc;
        masterOut = out;
        linkState = LinkState.CONNECTED;
        lastMasterIo = System.currentTimeMillis();
        sendAck();
    }

    private void feedFromMaster(int gen, byte[] data) {
        if (!current(gen) || masterClient == null) {
            return;
        }
        lastMasterIo = System.currentTimeMillis();
        masterClient.reader.append(data, 0, data.length);
        server.stats.netInputBytes += data.length;
        server.processInput(masterClient);
    }

    /**
     * Called after each command from the master was applied: advances our offset by its wire size and
     * proxies the same bytes to our backlog and our own replicas.
     */
    public void masterCommandApplied(byte[][] argv, long wireBytes) {
        OutBuf enc = new OutBuf(64).command(argv);
        if (backlog == null) {
            backlog = new Backlog(server.config().replBacklogSize);
        }
        backlog.append(enc.array(), enc.start(), enc.size());
        masterReplOffset += wireBytes;
        for (Client r : replicas) {
            r.raw(enc);
        }
    }

    private void linkLost(int gen) {
        if (!current(gen)) {
            return;
        }
        if (masterClient != null) {
            cachedMasterDb = masterClient.db.id;
            Client mc = masterClient;
            masterClient = null;
            server.freeClient(mc);
            server.log.warning("Connection with master lost.");
        }
        masterOut = null;
        linkState = LinkState.CONNECT;
    }

    public void masterClientFreed(Client c) {
        if (c == masterClient) {
            masterClient = null;
        }
    }

    /** REPLCONF GETACK from our master: reply with the offset processed so far. */
    public void replyAck(Client c) {
        boolean wasMuted = c.muted;
        c.muted = false;
        c.array(3);
        c.bulk(REPLCONF);
        c.bulk("ACK");
        c.bulk(Long.toString(masterReplOffset));
        c.muted = wasMuted;
    }

    /** Sends the master client's buffered output (only ACKs) over the link socket. */
    public void writeToMaster(Client c) {
        if (c.out.isEmpty()) {
            return;
        }
        byte[] data = c.out.toByteArray();
        c.out.clear();
        OutputStream out = masterOut;
        if (out == null || c != masterClient) {
            return;
        }
        try {
            out.write(data);
            out.flush();
        } catch (IOException e) {
            closeMasterSocket();
        }
    }

    private void sendAck() {
        OutputStream out = masterOut;
        if (out == null) {
            return;
        }
        lastAckSent = System.currentTimeMillis();
        try {
            send(out, REPLCONF, bytes("ACK"), bytes(Long.toString(masterReplOffset)));
        } catch (IOException e) {
            closeMasterSocket();
        }
    }

    // ================================================================== cron & INFO

    public void cron() {
        long now = System.currentTimeMillis();
        if (isReplica()) {
            if (linkState == LinkState.CONNECTED) {
                if (now - lastAckSent >= 1000) {
                    sendAck();
                }
                if (now - lastMasterIo > server.config().replTimeout * 1000L) {
                    server.log.warning("MASTER timeout: no data nor PING received...");
                    closeMasterSocket();
                }
            }
            return;
        }
        if (!replicas.isEmpty() && now - lastPing >= server.config().replPingPeriod * 1000L) {
            lastPing = now;
            feedAlways(new byte[][]{PING});
        }
        for (Client r : new ArrayList<>(replicas)) {
            if (now - r.replAckTime > server.config().replTimeout * 1000L) {
                server.log.warning("Disconnecting timedout replica: %s", r.addr);
                server.freeClient(r);
            }
        }
    }

    public void info(StringBuilder sb) {
        long now = System.currentTimeMillis();
        line(sb, "role", isReplica() ? "slave" : "master");
        if (isReplica()) {
            line(sb, "master_host", masterHost);
            line(sb, "master_port", masterPort);
            line(sb, "master_link_status", linkState == LinkState.CONNECTED ? "up" : "down");
            line(sb, "master_last_io_seconds_ago", linkState == LinkState.CONNECTED ? (now - lastMasterIo) / 1000 : -1);
            line(sb, "master_sync_in_progress", linkState == LinkState.CONNECTING || linkState == LinkState.SYNC ? 1 : 0);
            line(sb, "slave_read_repl_offset", masterReplOffset);
            line(sb, "slave_repl_offset", masterReplOffset);
            line(sb, "slave_priority", 100);
            line(sb, "slave_read_only", 1);
        }
        line(sb, "connected_slaves", replicas.size());
        int i = 0;
        for (Client r : replicas) {
            String ip = r.addr.substring(0, r.addr.lastIndexOf(':'));
            line(sb, "slave" + i++, "ip=" + ip + ",port=" + r.replListeningPort + ",state=online,offset="
                    + r.replAckOffset + ",lag=" + (now - r.replAckTime) / 1000);
        }
        line(sb, "master_replid", replId);
        line(sb, "master_replid2", replId2);
        line(sb, "master_repl_offset", masterReplOffset);
        line(sb, "second_repl_offset", secondReplOffset);
        line(sb, "repl_backlog_active", backlog != null ? 1 : 0);
        line(sb, "repl_backlog_size", backlog != null ? backlog.capacity() : server.config().replBacklogSize);
        line(sb, "repl_backlog_first_byte_offset", backlog != null ? masterReplOffset - backlog.histlen() + 1 : 0);
        line(sb, "repl_backlog_histlen", backlog != null ? backlog.histlen() : 0);
    }

    /** ROLE reply. */
    public void role(Client c) {
        if (isReplica()) {
            c.array(5);
            c.bulk("slave");
            c.bulk(masterHost);
            c.integer(masterPort);
            c.bulk(switch (linkState) {
                case CONNECT -> "connect";
                case CONNECTING -> "connecting";
                case SYNC -> "sync";
                case CONNECTED -> "connected";
                case NONE -> "none";
            });
            c.integer(masterReplOffset);
            return;
        }
        c.array(3);
        c.bulk("master");
        c.integer(masterReplOffset);
        c.array(replicas.size());
        for (Client r : replicas) {
            c.array(3);
            c.bulk(r.addr.substring(0, r.addr.lastIndexOf(':')));
            c.bulk(Integer.toString(r.replListeningPort));
            c.bulk(Long.toString(r.replAckOffset));
        }
    }

    public String masterHost() {
        return masterHost;
    }

    public int masterPort() {
        return masterPort;
    }

    public LinkState linkState() {
        return linkState;
    }

    private static void line(StringBuilder sb, String k, Object v) {
        sb.append(k).append(':').append(v).append("\r\n");
    }

    private static boolean is(byte[] arg, String lower) {
        return new String(arg, StandardCharsets.UTF_8).equalsIgnoreCase(lower);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
