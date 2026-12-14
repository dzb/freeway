package com.jujin.freeway.db.dialect;

import com.jujin.freeway.db.BatchQuery;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.ExecuteResult;
import com.jujin.freeway.db.IsolationLevel;
import com.jujin.freeway.db.PoolStats;
import com.jujin.freeway.db.Query;
import com.jujin.freeway.db.Transactional;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqliteDialectTest {

    @Test
    void existingIndexesReadsSqliteMasterAndExcludesImplicitAutoindexes() {
        RecordingDatabase db = new RecordingDatabase(List.of("IDX_EMAIL", "idx_lower"));

        Set<String> indexes = new SqliteDialect().existingIndexes(db, "Users");

        assertEquals(Set.of("idx_email", "idx_lower"), indexes,
            "index names are lowercased like every dialect introspection set");
        assertEquals(1, db.queries.size());
        assertEquals("Users", db.params.get(0));
        String sql = db.queries.get(0);
        assertTrue(sql.contains("sqlite_master"), sql);
        assertTrue(sql.contains("tbl_name"), sql);
        assertTrue(sql.contains("sqlite_autoindex_%"), sql);
    }

    private static final class RecordingDatabase implements Database {
        final List<String> queries = new ArrayList<>();
        final List<Object> params = new ArrayList<>();
        private final List<String> rows;

        RecordingDatabase(List<String> rows) {
            this.rows = rows;
        }

        @Override
        public Dialect dialect() {
            return new SqliteDialect();
        }

        @Override
        public Query query(String sql, Object... params) {
            queries.add(sql);
            this.params.addAll(List.of(params));
            return new StubQuery(rows);
        }

        @Override
        public ExecuteResult execute(String sql, Object... params) {
            throw new UnsupportedOperationException("execute");
        }

        @Override
        public BatchQuery batch(String sql) {
            throw new UnsupportedOperationException("batch");
        }

        @Override
        public void transaction(Transactional work) {
            throw new UnsupportedOperationException("transaction");
        }

        @Override
        public void transaction(IsolationLevel isolation, Transactional work) {
            throw new UnsupportedOperationException("transaction");
        }

        @Override
        public boolean ping() {
            return true;
        }

        @Override
        public PoolStats stats() {
            return null;
        }

        @Override
        public void close() {
        }
    }

    private static final class StubQuery implements Query {
        private final List<String> rows;

        StubQuery(List<String> rows) {
            this.rows = rows;
        }

        @Override
        public Query bind(String name, Object value) {
            throw new UnsupportedOperationException("bind");
        }

        @Override
        public <T> List<T> list(Class<T> targetType) {
            List<T> result = new ArrayList<>(rows.size());
            for (String row : rows) {
                result.add(targetType.cast(row));
            }
            return result;
        }

        @Override
        public <T> Optional<T> one(Class<T> targetType) {
            throw new UnsupportedOperationException("one");
        }

        @Override
        public <T> Stream<T> stream(Class<T> targetType) {
            throw new UnsupportedOperationException("stream");
        }

        @Override
        public ExecuteResult execute() {
            throw new UnsupportedOperationException("execute");
        }
    }
}
