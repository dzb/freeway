package com.jujin.freeway.db.internal;

import com.jujin.freeway.db.PoolStats;
import com.jujin.freeway.db.Pool;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.db.PooledConnection;
import com.jujin.freeway.db.SqlException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class PoolDefault implements Pool {

    private static final Logger LOG = LoggerFactory.getLogger(
        PoolDefault.class
    );
    private static final Duration FRESH_IDLE_THRESHOLD = Duration.ofSeconds(5);
    private static final Duration LEAK_THRESHOLD = Duration.ofSeconds(30);

    private final PoolConfig config;
    private final Semaphore semaphore;
    private final ConcurrentLinkedDeque<PooledConnectionImpl> idle;
    private final ConcurrentLinkedDeque<PooledConnectionImpl> active;
    /** Expired connections removed by the cleaner, awaiting physical close after replacements dial. */
    private final ConcurrentLinkedDeque<PooledConnectionImpl> retiring = new ConcurrentLinkedDeque<>();
    private final AtomicInteger total;
    private final AtomicLong borrowCount;
    private final AtomicLong borrowWaitNanos;
    /**
     * Serializes release()'s check-and-offer against close()'s drain loops so
     * a connection released concurrently with shutdown is either recycled
     * before the drain or destroyed, never stranded in a closed pool.
     */
    private final Object lifecycleLock = new Object();
    private volatile boolean closed;
    private Thread cleanThread;

    /**
     * Test-only hook, invoked immediately before a borrowed connection is
     * registered in {@link #active} — i.e. between the caller's
     * {@code closed} re-check and the locked activation. Lets tests park a
     * borrower exactly in the close-vs-borrow race window so close()'s drain
     * deterministically passes first. {@code null} in production.
     */
    volatile Runnable beforeActivateHook;

    public PoolDefault(PoolConfig config) {
        this.config = config;
        this.semaphore = new Semaphore(config.maxSize(), true);
        this.idle = new ConcurrentLinkedDeque<>();
        this.active = new ConcurrentLinkedDeque<>();
        this.total = new AtomicInteger();
        this.borrowCount = new AtomicLong();
        this.borrowWaitNanos = new AtomicLong();
        warmUp();
        startCleaner();
    }

    /**
     * Borrows a pooled connection, waiting up to {@code connectionTimeout}.
     * Design: the pool fails fast with {@link SqlException} when exhausted —
     * no queueing or degradation — matching Freeway's explicit-failure style.
     */
    @Override
    public PooledConnection borrow() {
        requireOpen();
        long waitStart = System.nanoTime();
        try {
            if (
                !semaphore.tryAcquire(
                    config.connectionTimeout().toMillis(),
                    TimeUnit.MILLISECONDS
                )
            ) {
                throw new SqlException(
                    closed
                        ? "Database is closed"
                        : "Connection pool exhausted after " +
                            config.connectionTimeout()
                );
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SqlException(
                "Interrupted while waiting for a connection",
                e
            );
        }

        boolean success = false;
        try {
            if (closed) {
                throw new SqlException("Database is closed");
            }
            PooledConnectionImpl conn = idle.pollFirst();
            if (conn != null) {
                // A freshly returned connection skips the network health
                // check, but maxLifetime and physical closure still apply —
                // they are local checks and an expired connection must never
                // be handed out just because it was returned moments ago.
                if (
                    isAlive(conn) &&
                    (conn.isFresh(FRESH_IDLE_THRESHOLD) || healthCheck(conn))
                ) {
                    handOut(conn, waitStart);
                    success = true;
                    return new Handle(this, conn);
                }
                // Replace the stale connection BEFORE destroying it, so the
                // pool never transiently drops to zero connections. Databases
                // that drop state when their last connection closes (e.g. H2
                // in-memory without DB_CLOSE_DELAY=-1) would lose the database.
                PooledConnectionImpl stale = conn;
                try {
                    conn = createConnection();
                } catch (RuntimeException e) {
                    // Do not leak the stale connection if the replacement fails.
                    destroy(stale);
                    throw e;
                }
                incrementTotal();
                if (closed) {
                    // Pool shut down while we were dialing the replacement.
                    destroy(conn);
                    destroy(stale);
                    throw new SqlException("Database is closed");
                }
                destroy(stale);
            } else {
                conn = createConnection();
                incrementTotal();
                if (closed) {
                    destroy(conn);
                    throw new SqlException("Database is closed");
                }
            }
            handOut(conn, waitStart);
            success = true;
            return new Handle(this, conn);
        } finally {
            if (!success) {
                semaphore.release();
            }
        }
    }

    /**
     * Marks {@code conn} borrowed and registers it in {@link #active} under
     * {@link #lifecycleLock}, re-checking {@link #closed} inside the lock.
     *
     * <p>The locked re-check closes a race: without it, close()'s final drain
     * could pass between the caller's {@code closed} re-check and
     * {@code active.add}, leaving a freshly created connection stranded in
     * the closed pool's active set where it is never closed (surfacing only
     * as "N connection(s) still tracked"). When the pool has closed, the
     * connection is destroyed instead of being handed out, and the caller's
     * {@code finally} releases the acquired permit — no deadlock: this is the
     * same lifecycleLock ordering already used by release() and close().
     *
     * @throws SqlException if the pool closed while the connection was being
     *         prepared — the connection is destroyed and the caller must not
     *         use it.
     */
    private void handOut(PooledConnectionImpl conn, long waitStart) {
        conn.markBorrowed();
        Runnable hook = beforeActivateHook;
        if (hook != null) {
            hook.run();
        }
        synchronized (lifecycleLock) {
            if (closed) {
                destroy(conn);
                throw new SqlException("Database is closed");
            }
            active.add(conn);
        }
        recordBorrow(waitStart);
    }

    /**
     * Per-borrow handle — the proxy-isolation reason HikariCP gives a borrow
     * its own object: the pool tracks the connection in {@link #active} as a
     * {@link PooledConnectionImpl}, and every {@code release()}/{@code
     * invalidate()} consumes exactly the handle that borrowed it. A late or
     * duplicated call through a spent handle is therefore indistinguishable
     * from the benign repeat-close and is dropped — it can never recycle or
     * destroy a connection another thread currently holds.
     */
    static final class Handle implements PooledConnection {
        private final PoolDefault pool;
        final PooledConnectionImpl pooled;
        /** Guarded by {@code this}: consumed by the first release/invalidate. */
        private boolean settled;

        Handle(PoolDefault pool, PooledConnectionImpl pooled) {
            this.pool = pool;
            this.pooled = pooled;
        }

        @Override
        public Connection connection() {
            return pooled.connection();
        }
    }

    /**
     * Resolves {@code conn} to the pooled entity this handle borrowed,
     * consuming the handle. Returns null when nothing is to be done: a spent
     * handle (benign repeat) or an entity already force-closed during pool
     * shutdown (no longer active).
     */
    private PooledConnectionImpl claim(PooledConnection conn, String verb) {
        Objects.requireNonNull(conn, "conn");
        if (!(conn instanceof Handle h) || h.pool != this) {
            throw new SqlException(
                "Foreign PooledConnection rejected: " +
                    conn.getClass().getName() +
                    " does not belong to this PoolDefault — " + verb +
                    " connections only to the pool that borrowed them"
            );
        }
        synchronized (h) {
            if (h.settled) {
                return null;
            }
            h.settled = true;
        }
        if (!active.remove(h.pooled)) {
            return null;
        }
        return h.pooled;
    }

    @Override
    public void release(PooledConnection conn) {
        PooledConnectionImpl pc = claim(conn, "release");
        if (pc == null) {
            return;
        }
        // The closed-check and the offer must be atomic with close()'s drain
        // loops: otherwise a release racing shutdown can offer the connection
        // to the idle deque after close() drained it, leaking the physical
        // connection forever.
        synchronized (lifecycleLock) {
            if (closed || !isAlive(pc)) {
                destroy(pc);
                semaphore.release();
                return;
            }
            pc.markReturned();
            idle.offerFirst(pc);
            semaphore.release();
        }
    }

    @Override
    public void invalidate(PooledConnection conn) {
        PooledConnectionImpl pc = claim(conn, "invalidate");
        if (pc == null) {
            // Already returned, already invalidated, or force-closed during
            // shutdown — destroying again would double-decrement total.
            return;
        }
        // Destroying inside the lock keeps the accounting atomic with
        // close()'s drains, exactly like release()'s offer: either the drain
        // still sees the connection and closes it, or this path removes and
        // destroys it first.
        synchronized (lifecycleLock) {
            destroy(pc);
            semaphore.release();
        }
    }

    @Override
    public PoolStats stats() {
        int longLeased = 0;
        for (PooledConnectionImpl conn : active) {
            if (conn.isLeaked(LEAK_THRESHOLD)) {
                longLeased++;
            }
        }
        return new PoolStats(
            active.size(),
            idle.size(),
            total.get(),
            semaphore.getQueueLength(),
            config.maxSize(),
            longLeased,
            borrowCount.get(),
            borrowWaitNanos.get()
        );
    }

    /**
     * Shuts down the pool in four phases:
     * 1. Stop the cleaner thread
     * 2. Close all idle connections immediately
     * 3. Wait (up to connectionTimeout) for active connections to return
     * 4. Force-close any remaining active connections
     *
     * <p>Drains take {@link #lifecycleLock} so a concurrent release either
     * completes its offer before a drain (and is closed by it) or sees
     * {@code closed} and destroys the connection itself — never both, never
     * neither.
     */
    @Override
    public void close() {
        PooledConnectionImpl conn;
        Thread cleaner;
        synchronized (lifecycleLock) {
            closed = true;
            cleaner = cleanThread;
        }
        // Join the cleaner outside lifecycleLock: it may be dialing and about
        // to take that lock to observe closed; holding the lock across join
        // would force a full connection-timeout stall.
        if (cleaner != null && cleaner != Thread.currentThread()) {
            cleaner.interrupt();
            try {
                cleaner.join(config.connectionTimeout().toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (lifecycleLock) {
            while ((conn = idle.pollFirst()) != null) {
                closePhysical(conn);
                total.decrementAndGet();
            }
            // Retiring connections were already removed from total; close
            // their physical handles if the cleaner stopped mid-eviction.
            while ((conn = retiring.pollFirst()) != null) {
                closePhysical(conn);
            }
        }

        // Wait for active connections to be returned. Releases during this
        // window see closed==true and destroy+decrement immediately.
        long deadline =
            System.nanoTime() + config.connectionTimeout().toNanos();
        while (total.get() > 0 && System.nanoTime() < deadline) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        synchronized (lifecycleLock) {
            // Close any remaining idle connections (returned during the wait)
            while ((conn = idle.pollFirst()) != null) {
                closePhysical(conn);
                total.decrementAndGet();
            }
            while ((conn = retiring.pollFirst()) != null) {
                closePhysical(conn);
            }
            // Force-close any still-active connections
            while ((conn = active.pollFirst()) != null) {
                closePhysical(conn);
                total.decrementAndGet();
            }
        }

        int remaining = total.get();
        if (remaining > 0) {
            LOG.warn(
                "Database closed with {} connection(s) still tracked",
                remaining
            );
        }

        // Wake borrows still parked in tryAcquire (they passed requireOpen
        // before we set closed) so they fail fast with "Database is closed"
        // instead of burning the full connection timeout. Best-effort: a
        // waiter that starts after this point hits requireOpen directly.
        int waiting = semaphore.getQueueLength();
        if (waiting > 0) {
            semaphore.release(waiting);
        }
    }

    /**
     * Pre-creates minIdle connections. Each acquire/release pair ensures
     * we don't overshoot maxSize — even during warmup the semaphore is
     * the single source of truth for pool capacity.
     */
    private void warmUp() {
        int warmed = 0;
        try {
            for (int i = 0; i < config.minIdle(); i++) {
                if (!semaphore.tryAcquire()) {
                    throw new SqlException(
                        "Failed to warm up connection pool: no permits available"
                    );
                }
                try {
                    PooledConnectionImpl conn = createConnection();
                    total.incrementAndGet();
                    idle.offerFirst(conn);
                    warmed++;
                } finally {
                    semaphore.release();
                }
            }
        } catch (RuntimeException e) {
            closeWarmUpConnections(warmed);
            throw new SqlException("Failed to warm up connection pool", e);
        }
    }

    private void closeWarmUpConnections(int warmed) {
        for (int i = 0; i < warmed; i++) {
            PooledConnectionImpl conn = idle.pollFirst();
            if (conn == null) {
                break;
            }
            closePhysical(conn);
            total.decrementAndGet();
        }
    }

    private void startCleaner() {
        cleanThread = Thread.ofVirtual()
            .name("freeway-db-cleaner")
            .start(() -> {
                while (!closed) {
                    try {
                        Thread.sleep(config.cleanInterval().toMillis());
                        if (closed) {
                            break;
                        }
                        clean();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            });
    }

    private void clean() {
        Instant now = Instant.now();
        List<PooledConnectionImpl> expired = new ArrayList<>();
        for (PooledConnectionImpl conn : idle) {
            if (conn.isExpired(now, config.maxLifetime(), config.maxIdleTime())) {
                expired.add(conn);
            }
        }

        List<PooledConnectionImpl> retiringNow = new ArrayList<>();
        if (!expired.isEmpty()) {
            // Claim expired entries atomically under lifecycleLock. Removing
            // them from idle (and from total) before replacements dial keeps
            // the capacity calculation exact: a concurrent borrow either takes
            // the entry before this claim (so it is not claimed) or cannot see
            // it at all. Their physical handles stay open until replacements
            // exist, preserving the no-zero-connection window.
            synchronized (lifecycleLock) {
                for (PooledConnectionImpl conn : expired) {
                    if (idle.remove(conn)) {
                        retiring.add(conn);
                        retiringNow.add(conn);
                        total.decrementAndGet();
                    }
                }
            }

            if (!retiringNow.isEmpty()) {
                int healthyIdle = idle.size();
                int replacements = Math.min(
                    Math.max(0, config.minIdle() - healthyIdle),
                    Math.max(0, config.maxSize() - total.get())
                );

                // Create replacements BEFORE closing the retired handles.
                // Closing them all first leaves a zero-connection window;
                // databases that drop state when their last connection closes
                // (e.g. H2 in-memory without DB_CLOSE_DELAY=-1) would lose the
                // database during idle cleanup.
                try {
                    for (int i = 0; i < replacements; i++) {
                        if (!createIdleConnection()) {
                            break;
                        }
                    }
                } finally {
                    for (PooledConnectionImpl conn : retiringNow) {
                        if (retiring.remove(conn)) {
                            closePhysical(conn);
                        }
                    }
                }
            }
        }

        // Top up to minIdle with remaining capacity — also covers the case
        // where connections were borrowed while the cleaner was running.
        while (idle.size() < config.minIdle() && total.get() < config.maxSize()) {
            if (!createIdleConnection()) {
                break;
            }
        }
    }

    private boolean createIdleConnection() {
        if (!semaphore.tryAcquire()) {
            return false;
        }
        try {
            PooledConnectionImpl conn = createConnection();
            synchronized (lifecycleLock) {
                if (closed || total.get() >= config.maxSize()) {
                    // Pool shut down while we were dialing (e.g. the cleaner was
                    // mid-create during close()), or a concurrent borrow used
                    // the last capacity slot — never strand the new connection.
                    closePhysical(conn);
                    return false;
                }
                total.incrementAndGet();
                idle.offerFirst(conn);
            }
            return true;
        } catch (Exception e) {
            LOG.debug("Failed to create idle connection", e);
            return false;
        } finally {
            semaphore.release();
        }
    }

    private int healthCheckTimeoutSeconds() {
        return timeoutSeconds(config.healthCheckTimeout());
    }

    private int connectionTimeoutSeconds() {
        return timeoutSeconds(config.connectionTimeout());
    }

    private static int timeoutSeconds(Duration timeout) {
        return (int) Math.max(1, (timeout.toMillis() + 999) / 1000);
    }

    private PooledConnectionImpl createConnection() {
        Connection conn = null;
        try {
            // Bound the connect+login phase instead of letting it hang on the
            // driver's default (login timeout 0 = infinite). A dial that
            // outlives connectionTimeout would hold its pool permit the whole
            // time and stall every queued borrower behind the fair semaphore.
            // DriverManager.setLoginTimeout is process-global (JDBC has no
            // portable per-connection login timeout), so pools share the last
            // value written here; callers that need a per-pool bound can put
            // a driver-specific login/socket timeout in the JDBC URL/properties.
            DriverManager.setLoginTimeout(connectionTimeoutSeconds());
            Properties properties = new Properties();
            properties.setProperty("user", config.username());
            properties.setProperty("password", config.password());
            conn = DriverManager.getConnection(config.url(), properties);
            conn.setAutoCommit(true);

            if (!conn.isValid(healthCheckTimeoutSeconds())) {
                try {
                    conn.close();
                } catch (SQLException ignored) {}
                throw new SqlException(
                    "Newly created connection failed health check: " +
                        config.url()
                );
            }
            return new PooledConnectionImpl(conn, Instant.now());
        } catch (SQLException e) {
            // setAutoCommit/isValid throwing after a successful getConnection
            // must not leak the physical connection.
            if (conn != null) {
                try {
                    conn.close();
                } catch (SQLException ignored) {}
            }
            throw new SqlException(
                "Failed to create connection: " + e.getMessage(),
                e
            );
        }
    }

    private boolean isAlive(PooledConnectionImpl conn) {
        // maxIdleTime deliberately does NOT apply here: lastReturned is only
        // refreshed on release, so a connection legitimately borrowed longer
        // than maxIdleTime (long transaction, long stream) would be destroyed
        // on release despite never having been idle. maxIdleTime is enforced
        // by clean() eviction and borrow()'s stale check, where the
        // connection really is idle.
        if (Duration.between(conn.createdAt(), Instant.now()).compareTo(config.maxLifetime()) > 0) {
            return false;
        }
        // The physical connection may have been closed out-of-band (database
        // restart, restoreConnectionState failure, driver reset). isClosed()
        // is a local flag — no network round trip — so check it before the
        // connection is recycled into the idle pool.
        try {
            return !conn.connection().isClosed();
        } catch (SQLException e) {
            return false;
        }
    }

    private boolean healthCheck(PooledConnectionImpl pooled) {
        try {
            Connection conn = pooled.connection();
            int timeoutSec = healthCheckTimeoutSeconds();
            if (!conn.isValid(timeoutSec)) {
                return false;
            }
            String query = config.healthCheckQuery();
            if (query != null && !query.isBlank()) {
                try (Statement stmt = conn.createStatement()) {
                    stmt.setQueryTimeout(timeoutSec);
                    stmt.execute(query);
                }
            }
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    private void closePhysical(PooledConnectionImpl conn) {
        try {
            conn.connection().close();
        } catch (SQLException e) {
            LOG.trace("Error closing physical connection", e);
        }
    }

    private void incrementTotal() {
        synchronized (lifecycleLock) {
            total.incrementAndGet();
        }
    }

    private void destroy(PooledConnectionImpl conn) {
        closePhysical(conn);
        synchronized (lifecycleLock) {
            total.decrementAndGet();
        }
    }

    private void recordBorrow(long waitStart) {
        borrowCount.incrementAndGet();
        borrowWaitNanos.addAndGet(System.nanoTime() - waitStart);
    }

    private void requireOpen() {
        if (closed) {
            throw new SqlException("Database is closed");
        }
    }
}
