package com.jujin.freeway.db.internal;

import com.jujin.freeway.commons.scoped.Defer;
import com.jujin.freeway.db.BatchQuery;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolStats;
import com.jujin.freeway.db.ExecuteResult;
import com.jujin.freeway.db.IsolationLevel;
import com.jujin.freeway.db.Pool;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.db.PooledConnection;
import com.jujin.freeway.db.Query;
import com.jujin.freeway.db.SqlException;
import com.jujin.freeway.db.Transactional;
import com.jujin.freeway.db.dialect.Dialect;
import com.jujin.freeway.db.SqlTextParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class DatabaseImpl implements Database {

    private static final Logger LOG = LoggerFactory.getLogger(
        DatabaseImpl.class
    );

    /**
     * Transaction binding for this Database instance. Instance-scoped so a
     * transaction on one Database never leaks into another Database's
     * queries (a static key made {@code db1.transaction(() -> catalog.find("audit").query(...))}
     * silently execute audit's SQL on db1's connection).
     */
    private final ScopedValue<TxBinding> tx = ScopedValue.newInstance();

    /**
     * Threads currently inside a transaction on this Database. Added when
     * {@code transaction()} starts; removed right after commit (before
     * post-commit deferred handlers drain) or in its {@code finally} when the
     * transaction failed.
     * ScopedValue does not propagate to child threads, so this set is
     * what lets the borrow guard reject DB calls that would otherwise
     * silently borrow an independent pooled connection and run outside the
     * transaction. A set, not a single field: parallel transactions started
     * by different threads on the same Database (legal — each borrows its own
     * connection) must not overwrite each other's registration, which would
     * both defeat the guard early and make {@link #inTransaction()} lie.
     */
    private final Set<Thread> activeTxThreads = ConcurrentHashMap.newKeySet();

    private final Pool pool;
    private final RowMapperResolver rowMapperResolver;
    private final Dialect dialect;
    private final int queryTimeoutSeconds;

    /**
     * The one assembly point for a database's service graph: applies the
     * standard pool and dialect when the caller does not supply them, then
     * hands every collaborator to the non-null constructor. The stand-alone
     * {@link Database#create} path and the container's {@code DbModule} both
     * use this deriving step.
     */
    public static DatabaseImpl assemble(
        PoolConfig config,
        RowMapperResolver rowMapperResolver,
        Pool pool,
        Dialect dialect
    ) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(rowMapperResolver, "rowMapperResolver");
        return new DatabaseImpl(
            config,
            rowMapperResolver,
            pool != null ? pool : new PoolDefault(config),
            dialect != null ? dialect : Dialect.of(config.url())
        );
    }

    private DatabaseImpl(
        PoolConfig config,
        RowMapperResolver rowMapperResolver,
        Pool pool,
        Dialect dialect
    ) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.rowMapperResolver = Objects.requireNonNull(
            rowMapperResolver, "rowMapperResolver");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        long millis = config.queryTimeout().toMillis();
        // 0 = no timeout (JDBC setQueryTimeout(0)); sub-second values round up
        // to a whole second.
        this.queryTimeoutSeconds = (int) Math.max(0, (millis + 999) / 1000);
    }

    @Override
    public Dialect dialect() {
        return dialect;
    }

    @Override
    public boolean inTransaction() {
        return activeTxThreads.contains(Thread.currentThread());
    }

    /** The caller's transaction binding, or null when outside a transaction. */
    private TxBinding currentTx() {
        return tx.isBound() ? tx.get() : null;
    }

    @Override
    public Query query(String sql, Object... params) {
        return new QueryImpl(
            this,
            currentTx(),
            sql,
            params,
            SqlTextParser.hasTopLevelInsert(sql, dialect)
        );
    }

    @Override
    public ExecuteResult execute(String sql, Object... params) {
        return new QueryImpl(
            this,
            currentTx(),
            sql,
            params,
            SqlTextParser.hasTopLevelInsert(sql, dialect)
        ).execute();
    }

    @Override
    public BatchQuery batch(String sql) {
        return new BatchQueryImpl(
            this,
            currentTx(),
            sql
        );
    }

    @Override
    public void transaction(Transactional work) {
        transaction(null, work);
    }

    /**
     * Runs {@code work} inside a JDBC transaction.
     *
     * <p>The transaction wraps via {@link Defer#within} so event published
     * during the work are buffered and only drained after commit — if the
     * transaction rolls back, the event are discarded.
     *
     * <p>The transaction covers only this {@code Database}'s connection: SQL
     * executed on other {@code Database} instances (e.g. obtained from a
     * {@link com.jujin.freeway.db.DatabaseCatalog}) commits independently and is not rolled back when
     * this transaction fails.
     */
    @Override
    public void transaction(IsolationLevel isolation, Transactional work) {
        if (tx.isBound()) {
            throw new IllegalStateException("Nested transaction not supported");
        }
        OwnedTransaction owned = OwnedTransaction.begin(this, isolation);
        activeTxThreads.add(Thread.currentThread());
        boolean[] committed = {false};
        try {
            TxBinding binding = new TxBinding(owned.connection());
            Defer.within(() -> {
                ScopedValue.where(tx, binding).run(() -> {
                    try {
                        work.run();
                    } catch (Exception e) {
                        throw e instanceof RuntimeException re
                            ? re
                            : new RuntimeException(e);
                    }
                });
                try {
                    owned.commit();
                } catch (SQLException e) {
                    throw new RuntimeException("Commit failed", e);
                }
                committed[0] = true;
                // The transaction is settled before post-commit deferred
                // actions drain: handlers must observe inTransaction() == false,
                // the connection is back in the pool, and neither another thread
                // nor a handler's own DB work is blocked by the finished transaction.
                activeTxThreads.remove(Thread.currentThread());
                owned.close();
                LOG.trace("Transaction committed");
            });
        } catch (Throwable e) {
            // Catch Throwable, not just Exception: an Error thrown by work
            // (e.g. AssertionError) must still roll back — the restore in
            // close() would otherwise silently COMMIT the failed transaction.
            if (!committed[0]) {
                LOG.debug("Transaction rolled back", e);
                owned.rollbackQuietly();
            }
            if (e instanceof RuntimeException re) throw re;
            if (e instanceof Error err) throw err;
            throw new RuntimeException(e);
        } finally {
            activeTxThreads.remove(Thread.currentThread());
            owned.close();
        }
    }

    @Override
    public boolean ping() {
        PooledConnection conn;
        try {
            conn = pool.borrow();
        } catch (Exception e) {
            return false;
        }
        boolean healthy = false;
        try {
            healthy = conn.connection().isValid(5);
            return healthy;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                if (healthy) {
                    pool.release(conn);
                } else {
                    pool.invalidate(conn);
                }
            } catch (RuntimeException ignored) {
                // ping's boolean result is authoritative
            }
        }
    }

    @Override
    public PoolStats stats() {
        return pool.stats();
    }

    @Override
    public void close() {
        pool.close();
    }

    int queryTimeoutSeconds() {
        return queryTimeoutSeconds;
    }

    RowMapperResolver rowMapperResolver() {
        return rowMapperResolver;
    }

    Pool pool() {
        return pool;
    }

    /**
     * Immutable identity handle for one transaction on this Database. Queries
     * and batches created inside a transaction capture the binding and are
     * validated against it at consumption time.
     */
    static final class TxBinding {

        private final PooledConnection conn;

        TxBinding(PooledConnection conn) {
            this.conn = conn;
        }

        PooledConnection conn() {
            return conn;
        }
    }

    /**
     * Guards against consuming a Query/BatchQuery created inside a
     * transaction after that transaction has released its connection, or on
     * a different thread (ScopedValue does not propagate). Identity-compared
     * against the current thread's binding, so concurrent transactions on
     * other threads never invalidate this one.
     */
    void checkBound(TxBinding binding) {
        if (!tx.isBound() || tx.get() != binding) {
            throw new SqlException(
                "Query/BatchQuery created inside a transaction must be consumed "
                    + "on the transaction thread before the transaction ends — "
                    + "the pooled connection is not bound to this thread"
            );
        }
    }

    /**
     * Guards unbound work (a Query/BatchQuery created outside a transaction)
     * against running while a transaction is active on this Database. A Query
     * created outside the transaction captured no binding, so consuming it
     * inside {@code transaction(...)} would borrow an independent pooled
     * connection and silently run outside the transaction (or fail with a
     * misleading "pool exhausted" error when maxSize = 1). Another thread's
     * call is likewise rejected because ScopedValue does not propagate to
     * child threads. Called at the pool-borrow entry points for unbound work;
     * work bound to a transaction already goes through {@link #checkBound}.
     */
    void checkUnboundOutsideTransaction() {
        Thread current = Thread.currentThread();
        if (activeTxThreads.isEmpty()) {
            return;
        }
        if (activeTxThreads.contains(current)) {
            throw new SqlException(
                "This Query/BatchQuery was created outside a transaction and "
                    + "cannot be consumed inside db.transaction(...) — it would "
                    + "borrow an independent pooled connection and run outside "
                    + "the transaction. Create it inside the transaction, or "
                    + "consume it outside."
            );
        }
        throw new SqlException(
            "Another thread holds an active transaction on this Database, "
                + "and DB calls from other threads are rejected while it runs "
                + "(ScopedValue does not propagate; the call would borrow an "
                + "independent pooled connection and run outside the transaction). "
                + "Run DB work on the transaction thread, or use a separate "
                + "Database instance (e.g. via DatabaseCatalog) for concurrent work"
        );
    }

}
