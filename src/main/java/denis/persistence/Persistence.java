package denis.persistence;

import denis.db.Database;
import denis.protocol.ProtocolException;
import denis.protocol.RespReader;
import denis.server.Client;
import denis.server.Server;
import denis.util.OutBuf;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates both persistence mechanisms: RDB snapshots (SAVE, BGSAVE, save points, shutdown) and the
 * AOF (feeding, fsync policy, rewrite, startup replay).
 *
 * <p><b>Background saves without fork().</b> Redis takes snapshots in a forked child that shares memory
 * copy-on-write. The JVM cannot fork, so Denis serializes the dataset on the event loop (a fast
 * in-memory pass that gives a consistent point-in-time image) and hands the slow part, writing and
 * fsyncing the file, to the background I/O thread. The loop is blocked only for the serialization.
 */
public final class Persistence {
    private final Server server;
    private Aof aof;

    private long lastSave = System.currentTimeMillis();
    private boolean lastBgsaveOk = true;
    private boolean bgsaveInProgress;
    private long dirtyAtBgsaveStart;
    private long lastBgsaveTry;
    private int tempCounter;

    private boolean rewriteInProgress;
    private boolean lastRewriteOk = true;
    private long lastFsyncSubmit;
    private final AtomicBoolean fsyncInFlight = new AtomicBoolean();

    public Persistence(Server server) {
        this.server = server;
    }

    private Path dir() {
        return Path.of(server.config().dir);
    }

    private Path rdbPath() {
        return dir().resolve(server.config().dbfilename);
    }

    private Path aofPath() {
        return dir().resolve(server.config().appendfilename);
    }

    public long lastSave() {
        return lastSave;
    }

    public boolean bgsaveInProgress() {
        return bgsaveInProgress;
    }

    public boolean rewriteInProgress() {
        return rewriteInProgress;
    }

    // ------------------------------------------------------------------ startup

    /** Loads the AOF when AOF is enabled (it is the more complete record), otherwise the snapshot. */
    public void loadOnStartup() throws IOException {
        Files.createDirectories(dir());
        long start = System.currentTimeMillis();
        if (server.config().appendonly) {
            Path p = aofPath();
            if (Files.exists(p)) {
                long n = loadAof(p);
                server.log.notice("DB loaded from append only file: %.3f seconds (%d commands)",
                        (System.currentTimeMillis() - start) / 1000.0, n);
            } else if (Files.exists(rdbPath())) {
                loadRdbFile();
            }
            aof = new Aof(p);
            if (!Files.exists(p)) {
                // create the AOF from whatever is in memory so it is complete from the start
                writeFileAtomically(p, Aof.rewrite(server));
            }
            aof.open();
            aof.baseSize = aof.currentSize;
        } else if (Files.exists(rdbPath())) {
            loadRdbFile();
        }
    }

    private void loadRdbFile() throws IOException {
        long start = System.currentTimeMillis();
        byte[] data = Files.readAllBytes(rdbPath());
        server.setLoading(true);
        try {
            long n = Rdb.load(server, data, false);
            server.log.notice("DB loaded from disk: %.3f seconds (%d keys)", (System.currentTimeMillis() - start) / 1000.0, n);
        } finally {
            server.setLoading(false);
        }
    }

    /**
     * Replays the AOF through the normal command pipeline using a client with no socket. A file that ends
     * in the middle of a command (or inside an unfinished MULTI) is truncated to the last complete
     * command, which is what Redis does with aof-load-truncated yes; garbage in the middle is fatal.
     */
    private long loadAof(Path p) throws IOException {
        byte[] data = Files.readAllBytes(p);
        RespReader reader = RespReader.over(data);
        Client fake = server.createFakeClient(Client.FLAG_FAKE);
        server.setLoading(true);
        long commands = 0;
        long lastGood = 0;
        long multiStart = -1;
        try {
            while (true) {
                byte[][] argv;
                try {
                    argv = reader.next();
                } catch (ProtocolException e) {
                    throw new IOException("Bad file format reading the append only file at offset " + lastGood
                            + ": " + e.getMessage() + ". Make a backup of your AOF file, then fix it by hand.");
                }
                if (argv == null) {
                    break;
                }
                if (argv.length == 0) {
                    lastGood = reader.consumed();
                    continue;
                }
                String name = new String(argv[0], StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                if (name.equals("multi")) {
                    multiStart = lastGood;
                }
                server.processCommand(fake, argv);
                commands++;
                lastGood = reader.consumed();
                if (name.equals("exec")) {
                    multiStart = -1;
                }
            }
            boolean partialTail = reader.pending() > 0 || reader.consumed() != lastGood;
            if (partialTail || fake.inMulti) {
                long truncateAt = fake.inMulti ? multiStart : lastGood;
                if (fake.inMulti) {
                    server.discardTransaction(fake);
                }
                server.log.warning("!!! Warning: short read while loading the AOF file %s!!!", p.getFileName());
                server.log.warning("AOF loaded anyway because aof-load-truncated is enabled; "
                        + "truncating the AOF at offset %d", truncateAt);
                try (FileChannel ch = FileChannel.open(p, StandardOpenOption.WRITE)) {
                    ch.truncate(truncateAt);
                }
            }
        } finally {
            server.setLoading(false);
        }
        return commands;
    }

    // ------------------------------------------------------------------ AOF feed / flush

    public void feedAof(int db, byte[][] argv) {
        if (aof != null) {
            aof.feed(db, argv);
        }
    }

    /** Writes buffered AOF data; with appendfsync=always also fsyncs, before any reply goes out. */
    public void flushAof(boolean force) {
        if (aof == null || (!aof.hasPending() && !force)) {
            return;
        }
        try {
            aof.flush(force || server.config().appendfsync.equals("always"));
        } catch (IOException e) {
            server.log.warning("Error writing to the AOF file: %s", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ cron

    public void cron() {
        long now = System.currentTimeMillis();
        if (aof != null && server.config().appendfsync.equals("everysec") && now - lastFsyncSubmit >= 1000
                && aof.unsynced.get() > 0 && fsyncInFlight.compareAndSet(false, true)) {
            lastFsyncSubmit = now;
            Aof target = aof;
            server.bio.execute(() -> {
                try {
                    target.fsync();
                } catch (IOException e) {
                    // the channel may have been closed by a rewrite or shutdown; the next cycle retries
                } finally {
                    fsyncInFlight.set(false);
                }
            });
        }
        if (!bgsaveInProgress && !rewriteInProgress) {
            for (long[] point : server.config().savePoints) {
                boolean due = server.dirty() >= point[1] && now - lastSave > point[0] * 1000;
                // after a failed save, wait a few seconds before retrying
                boolean allowed = lastBgsaveOk || now - lastBgsaveTry > 5000;
                if (due && allowed) {
                    server.log.notice("%d changes in %d seconds. Saving...", point[1], point[0]);
                    bgsave();
                    break;
                }
            }
        }
        if (aof != null && !rewriteInProgress && !bgsaveInProgress && aof.currentSize > 64L * 1024 * 1024
                && aof.currentSize > aof.baseSize * 2) {
            server.log.notice("Starting automatic rewriting of AOF on %d%% growth",
                    aof.baseSize == 0 ? 100 : (aof.currentSize - aof.baseSize) * 100 / aof.baseSize);
            rewriteAof();
        }
    }

    // ------------------------------------------------------------------ snapshots

    /** SAVE: blocking snapshot on the loop thread. */
    public boolean saveNow() {
        try {
            long dirty = server.dirty();
            writeFileAtomically(rdbPath(), Rdb.serialize(server));
            lastSave = System.currentTimeMillis();
            server.subtractDirty(dirty);
            lastBgsaveOk = true;
            server.log.notice("DB saved on disk");
            return true;
        } catch (IOException e) {
            server.log.warning("Failed saving the DB: %s", e.getMessage());
            lastBgsaveOk = false;
            return false;
        }
    }

    /** BGSAVE: serialize now, write in the background. */
    public void bgsave() {
        OutBuf snapshot = Rdb.serialize(server);
        dirtyAtBgsaveStart = server.dirty();
        bgsaveInProgress = true;
        lastBgsaveTry = System.currentTimeMillis();
        Path target = rdbPath();
        server.log.notice("Background saving started");
        server.bio.execute(() -> {
            boolean ok;
            try {
                writeFileAtomically(target, snapshot);
                ok = true;
            } catch (IOException e) {
                server.log.warning("Background save failed: %s", e.getMessage());
                ok = false;
            }
            boolean result = ok;
            server.loop().post(() -> bgsaveDone(result));
        });
    }

    private void bgsaveDone(boolean ok) {
        bgsaveInProgress = false;
        lastBgsaveOk = ok;
        if (ok) {
            lastSave = System.currentTimeMillis();
            server.subtractDirty(dirtyAtBgsaveStart);
            server.log.notice("Background saving terminated with success");
        }
    }

    /** Writes a temp file, fsyncs it and renames it over the target, so a crash never leaves a torn file. */
    void writeFileAtomically(Path target, OutBuf content) throws IOException {
        Path tmp = target.resolveSibling("temp-" + ProcessHandle.current().pid() + "-" + (tempCounter++) + "-"
                + target.getFileName());
        try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer bb = ByteBuffer.wrap(content.array(), content.start(), content.size());
            while (bb.hasRemaining()) {
                ch.write(bb);
            }
            ch.force(true);
        }
        move(tmp, target);
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** DEBUG RELOAD: empty the dataset and load the snapshot back. */
    public void reloadSnapshot() {
        for (Database db : server.databases()) {
            db.flush();
        }
        try {
            loadRdbFile();
        } catch (IOException e) {
            server.log.warning("Reload failed: %s", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ AOF rewrite

    /**
     * BGREWRITEAOF: compacts the AOF. The command list that rebuilds the dataset is generated on the loop
     * (consistent image), written to a temp file in the background, and commands executed meanwhile are
     * collected in the rewrite buffer and appended at the end, before the new file atomically replaces the
     * old one.
     */
    public void rewriteAof() {
        if (aof == null || rewriteInProgress) {
            return;
        }
        OutBuf snapshot = Aof.rewrite(server);
        aof.startRewrite();
        rewriteInProgress = true;
        Aof target = aof;
        Path tmp = aof.path.resolveSibling("temp-rewriteaof-" + ProcessHandle.current().pid() + ".aof");
        server.log.notice("Background append only file rewriting started");
        server.bio.execute(() -> {
            boolean ok;
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer bb = ByteBuffer.wrap(snapshot.array(), snapshot.start(), snapshot.size());
                while (bb.hasRemaining()) {
                    ch.write(bb);
                }
                ch.force(true);
                ok = true;
            } catch (IOException e) {
                server.log.warning("Background AOF rewrite failed: %s", e.getMessage());
                ok = false;
            }
            boolean result = ok;
            server.loop().post(() -> rewriteDone(target, tmp, result));
        });
    }

    private void rewriteDone(Aof target, Path tmp, boolean ok) {
        rewriteInProgress = false;
        if (target != aof) {
            // AOF was switched off while rewriting
            deleteQuietly(tmp);
            return;
        }
        if (!ok) {
            aof.abortRewrite();
            lastRewriteOk = false;
            deleteQuietly(tmp);
            return;
        }
        try {
            aof.flush(true);
            OutBuf diff = aof.rewriteBuf;
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                ByteBuffer bb = ByteBuffer.wrap(diff.array(), diff.start(), diff.size());
                while (bb.hasRemaining()) {
                    ch.write(bb);
                }
                ch.force(true);
            }
            aof.close(); // Windows cannot rename over an open file
            move(tmp, aof.path);
            aof.reopenAfterRewrite();
            lastRewriteOk = true;
            server.log.notice("Background AOF rewrite finished successfully");
        } catch (IOException e) {
            lastRewriteOk = false;
            server.log.warning("Error finishing the AOF rewrite: %s", e.getMessage());
            aof.abortRewrite();
            try {
                if (!aof.isOpen()) {
                    aof.open();
                }
            } catch (IOException e2) {
                server.log.warning("Cannot reopen the AOF: %s", e2.getMessage());
            }
            deleteQuietly(tmp);
        }
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
            // nothing useful to do
        }
    }

    /** CONFIG SET appendonly yes: build the AOF from the current dataset, then start appending. */
    public void startAof() {
        if (aof != null) {
            return;
        }
        Aof fresh = new Aof(aofPath());
        try {
            writeFileAtomically(fresh.path, Aof.rewrite(server));
            fresh.open();
            fresh.baseSize = fresh.currentSize;
            aof = fresh;
            server.log.notice("AOF enabled, file written with the current dataset");
        } catch (IOException e) {
            server.config().appendonly = false;
            server.log.warning("Could not enable AOF: %s", e.getMessage());
        }
    }

    public void stopAof() {
        if (aof == null) {
            return;
        }
        try {
            aof.close();
        } catch (IOException e) {
            server.log.warning("Error closing the AOF: %s", e.getMessage());
        }
        aof = null;
    }

    /** Called by replicas after a full resync replaced the dataset. */
    public void datasetReplaced() {
        if (aof != null && !rewriteInProgress) {
            rewriteAof();
        }
    }

    // ------------------------------------------------------------------ shutdown & INFO

    /**
     * Makes everything durable before exit: flush and fsync the AOF and, when save points are configured
     * (or SHUTDOWN SAVE was given), write a final snapshot.
     */
    public boolean prepareShutdown(Boolean save) {
        if (aof != null) {
            try {
                aof.close();
            } catch (IOException e) {
                server.log.warning("Error flushing the AOF on shutdown: %s", e.getMessage());
            }
        }
        boolean doSave = save != null ? save : !server.config().savePoints.isEmpty();
        if (doSave) {
            server.log.notice("Saving the final RDB snapshot before exiting.");
            return saveNow();
        }
        return true;
    }

    public void info(StringBuilder sb) {
        line(sb, "loading", server.isLoading() ? 1 : 0);
        line(sb, "rdb_changes_since_last_save", server.dirty());
        line(sb, "rdb_bgsave_in_progress", bgsaveInProgress ? 1 : 0);
        line(sb, "rdb_last_save_time", lastSave / 1000);
        line(sb, "rdb_last_bgsave_status", lastBgsaveOk ? "ok" : "err");
        line(sb, "aof_enabled", aof != null ? 1 : 0);
        line(sb, "aof_rewrite_in_progress", rewriteInProgress ? 1 : 0);
        line(sb, "aof_last_bgrewrite_status", lastRewriteOk ? "ok" : "err");
        if (aof != null) {
            line(sb, "aof_current_size", aof.currentSize);
            line(sb, "aof_base_size", aof.baseSize);
            line(sb, "aof_fsync_policy", server.config().appendfsync);
        }
    }

    private static void line(StringBuilder sb, String k, Object v) {
        sb.append(k).append(':').append(v).append("\r\n");
    }
}
