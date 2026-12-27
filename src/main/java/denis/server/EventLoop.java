package denis.server;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;

/**
 * A single-threaded reactor built on java.nio's Selector (epoll on Linux, kqueue on macOS), the same
 * shape as Redis's ae event loop:
 *
 * <pre>
 *   loop:
 *     beforeSleep()       resume unblocked clients, flush the AOF, then write replies
 *     select(timeout)     wait for sockets or the next timer
 *     accept / read       parse and execute every complete command
 *     run posted tasks    results from the background I/O thread and the replica link
 *     cron                expiry, save points, replication heartbeats
 * </pre>
 *
 * Replies are buffered during command execution and written in beforeSleep, after the AOF has been
 * flushed, so with appendfsync=always a client never sees a reply for a write that is not on disk.
 */
public final class EventLoop {
    private static final int READ_CHUNK = 16 * 1024;
    private static final long REPLICA_OUTPUT_LIMIT = 256L * 1024 * 1024;
    private static final long PUBSUB_OUTPUT_LIMIT = 32L * 1024 * 1024;

    private final Server server;
    private Selector selector;
    private ServerSocketChannel listener;
    private final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    private final ArrayList<Client> pendingWrites = new ArrayList<>();
    private volatile boolean running;
    private final CountDownLatch stopped = new CountDownLatch(1);
    private Thread thread;
    private int port;
    private long nextCron;

    EventLoop(Server server) {
        this.server = server;
    }

    void bind(String host, int requestedPort) throws IOException {
        selector = Selector.open();
        listener = ServerSocketChannel.open();
        listener.setOption(StandardSocketOptions.SO_REUSEADDR, true);
        listener.bind(new InetSocketAddress(host, requestedPort), 511);
        listener.configureBlocking(false);
        listener.register(selector, SelectionKey.OP_ACCEPT);
        port = ((InetSocketAddress) listener.getLocalAddress()).getPort();
    }

    int port() {
        return port;
    }

    void start() {
        running = true;
        thread = new Thread(this::run, "denis-main");
        thread.start();
    }

    public boolean isRunning() {
        return running;
    }

    public boolean inLoopThread() {
        return Thread.currentThread() == thread;
    }

    void stopRunning() {
        running = false;
    }

    void join() {
        try {
            stopped.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Runs a task on the loop thread; safe to call from any thread. */
    public void post(Runnable task) {
        tasks.add(task);
        Selector s = selector;
        if (s != null) {
            s.wakeup();
        }
    }

    void schedulePendingWrite(Client c) {
        pendingWrites.add(c);
    }

    private void run() {
        nextCron = System.currentTimeMillis();
        try {
            while (running) {
                try {
                    iterate();
                } catch (Throwable t) {
                    server.log.warning("Event loop error: %s", t);
                }
            }
        } finally {
            try {
                listener.close();
                selector.close();
            } catch (IOException ignored) {
                // closing anyway
            }
            stopped.countDown();
        }
    }

    private void iterate() throws IOException {
        beforeSleep();
        long now = System.currentTimeMillis();
        long timeout = Math.max(1, nextCron - now);
        long blockedDeadline = server.checkBlockedTimeouts();
        if (blockedDeadline > 0) {
            timeout = Math.max(1, Math.min(timeout, blockedDeadline - now));
        }
        if (tasks.isEmpty() && pendingWrites.isEmpty()) {
            selector.select(timeout);
        } else {
            selector.selectNow();
        }
        server.updateClock();
        Iterator<SelectionKey> it = selector.selectedKeys().iterator();
        while (it.hasNext()) {
            SelectionKey key = it.next();
            it.remove();
            if (!key.isValid()) {
                continue;
            }
            if (key.isAcceptable()) {
                accept();
                continue;
            }
            Client c = (Client) key.attachment();
            if (key.isReadable()) {
                read(c);
            }
            if (key.isValid() && key.isWritable() && !c.closed) {
                write(c);
            }
        }
        Runnable task;
        while ((task = tasks.poll()) != null) {
            task.run();
            if (!running) {
                return;
            }
        }
        if (System.currentTimeMillis() >= nextCron) {
            server.cron();
            nextCron = System.currentTimeMillis() + 1000 / server.config().hz;
        }
    }

    private void beforeSleep() {
        server.beforeSleep();
        if (pendingWrites.isEmpty()) {
            return;
        }
        ArrayList<Client> batch = new ArrayList<>(pendingWrites);
        pendingWrites.clear();
        for (Client c : batch) {
            c.pendingWrite = false;
            if (c.closed) {
                continue;
            }
            if (c.channel == null) {
                if (c.is(Client.FLAG_MASTER)) {
                    server.repl.writeToMaster(c);
                } else {
                    c.out.clear();
                }
                continue;
            }
            long limit = c.is(Client.FLAG_REPLICA) ? REPLICA_OUTPUT_LIMIT
                    : c.isSubscribed() ? PUBSUB_OUTPUT_LIMIT : 0;
            if (limit > 0 && c.out.size() > limit) {
                server.log.warning("Client %s closed for overcoming of output buffer limits.", c.addr);
                server.freeClient(c);
                continue;
            }
            write(c);
        }
    }

    private void accept() throws IOException {
        SocketChannel ch;
        while ((ch = listener.accept()) != null) {
            ch.configureBlocking(false);
            ch.setOption(StandardSocketOptions.TCP_NODELAY, true);
            ch.setOption(StandardSocketOptions.SO_KEEPALIVE, true);
            if (server.clientCount() >= server.config().maxclients) {
                server.stats.rejectedConnections++;
                try {
                    ch.write(ByteBuffer.wrap("-ERR max number of clients reached\r\n".getBytes()));
                } catch (IOException ignored) {
                    // best effort
                }
                ch.close();
                continue;
            }
            Client c = server.createClient(ch, address(ch.getRemoteAddress()), address(ch.getLocalAddress()));
            c.selectionKey = ch.register(selector, SelectionKey.OP_READ, c);
            server.log.verbose("Accepted %s", c.addr);
        }
    }

    private static String address(java.net.SocketAddress a) {
        if (a instanceof InetSocketAddress in) {
            return in.getAddress().getHostAddress() + ":" + in.getPort();
        }
        return String.valueOf(a);
    }

    private void read(Client c) {
        if (c.closed) {
            return;
        }
        long wanted = c.reader.bytesWanted();
        int chunk = (int) Math.max(READ_CHUNK, Math.min(wanted, 64L * 1024 * 1024));
        c.reader.reserve(chunk);
        byte[] buf = c.reader.buffer();
        int off = c.reader.writeOffset();
        int n;
        try {
            n = c.channel.read(ByteBuffer.wrap(buf, off, buf.length - off));
        } catch (IOException e) {
            server.log.verbose("Reading from client %s: %s", c.addr, e.getMessage());
            server.freeClient(c);
            return;
        }
        if (n < 0) {
            server.log.verbose("Client closed connection %s", c.addr);
            server.freeClient(c);
            return;
        }
        if (n == 0) {
            return;
        }
        c.reader.advanceWrite(n);
        c.lastInteraction = System.currentTimeMillis();
        server.stats.netInputBytes += n;
        if (c.is(Client.FLAG_REPLICA)) {
            // a replica only ever sends REPLCONF ACK on this link
            server.repl.readFromReplica(c);
            return;
        }
        server.processInput(c);
    }

    /** Writes as much of the client's output buffer as the socket accepts without blocking. */
    private void write(Client c) {
        while (!c.out.isEmpty()) {
            int n;
            try {
                n = c.channel.write(ByteBuffer.wrap(c.out.array(), c.out.start(), c.out.size()));
            } catch (IOException e) {
                server.log.verbose("Error writing to client %s: %s", c.addr, e.getMessage());
                server.freeClient(c);
                return;
            }
            if (n == 0) {
                break;
            }
            c.out.consume(n);
            server.stats.netOutputBytes += n;
        }
        SelectionKey key = c.selectionKey;
        if (key == null || !key.isValid()) {
            return;
        }
        if (c.out.isEmpty()) {
            if ((key.interestOps() & SelectionKey.OP_WRITE) != 0) {
                key.interestOps(SelectionKey.OP_READ);
            }
            if (c.closeAfterReply) {
                server.freeClient(c);
            }
        } else if ((key.interestOps() & SelectionKey.OP_WRITE) == 0) {
            key.interestOps(SelectionKey.OP_READ | SelectionKey.OP_WRITE);
        }
    }

    /** Best-effort synchronous flush used during shutdown. */
    void writeNow(Client c) {
        if (c.channel != null && !c.closed) {
            write(c);
        }
    }

    void closeChannel(Client c) {
        if (c.selectionKey != null) {
            c.selectionKey.cancel();
        }
        if (c.channel != null) {
            try {
                c.channel.close();
            } catch (IOException ignored) {
                // already gone
            }
        }
    }

    /** Registers a connected socket (e.g. accepted through another path) as a client. */
    public Client register(SocketChannel ch) throws IOException {
        ch.configureBlocking(false);
        Client c = server.createClient(ch, address(ch.getRemoteAddress()), address(ch.getLocalAddress()));
        c.selectionKey = ch.register(selector, SelectionKey.OP_READ, c);
        return c;
    }
}
