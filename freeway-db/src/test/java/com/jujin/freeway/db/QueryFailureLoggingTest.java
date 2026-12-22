package com.jujin.freeway.db;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A failed query is propagated to the caller as {@link SqlException}; the
 * caller owns deciding whether it is expected (for example a schema probe that
 * catches "no such table") or worth logging. The query layer must not emit a
 * WARN + stack for every propagated failure.
 */
class QueryFailureLoggingTest {

    @Test
    void propagatedSqlFailuresDoNotLogWarnings() {
        String dbName = "freeway_query_logging_" + UUID.randomUUID().toString().replace('-', '_');
        Logger queryLogger = Logger.getLogger("com.jujin.freeway.db.internal.QueryImpl");
        Logger batchLogger = Logger.getLogger("com.jujin.freeway.db.internal.BatchQueryImpl");
        Level previousQueryLevel = queryLogger.getLevel();
        Level previousBatchLevel = batchLogger.getLevel();
        List<LogRecord> warnings = new ArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    warnings.add(record);
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        capture.setLevel(Level.ALL);
        queryLogger.setLevel(Level.INFO);
        batchLogger.setLevel(Level.INFO);
        queryLogger.addHandler(capture);
        batchLogger.addHandler(capture);
        try (Database db = Database.create(PoolConfig.defaults(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", ""))) {
            assertThrows(SqlException.class, () ->
                db.query("select id from missing_probe_table").list(Integer.class));
            assertThrows(SqlException.class, () ->
                db.query("select id from missing_probe_table").one(Integer.class));
            assertThrows(SqlException.class, () -> {
                try (var stream = db.query("select id from missing_probe_table").stream(Integer.class)) {
                    stream.count();
                }
            });
            assertThrows(SqlException.class, () ->
                db.execute("insert into missing_probe_table values (1)"));
            assertThrows(SqlException.class, () ->
                db.batch("insert into missing_probe_table values (?)")
                    .rowsRaw(new Object[] {1})
                    .execute());

            assertTrue(warnings.isEmpty(),
                "propagated SQL failures must not log WARN/ERROR: " + warnings);
        } finally {
            queryLogger.removeHandler(capture);
            batchLogger.removeHandler(capture);
            queryLogger.setLevel(previousQueryLevel);
            batchLogger.setLevel(previousBatchLevel);
        }
    }
}
