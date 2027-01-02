package com.jujin.freeway.db;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QuerySemanticsTest {
    @Test
    void oneReturnsFirstRowWhenMultipleRowsMatch() {
        // Documented contract (S3): one() returns the FIRST row; a multi-row
        // result is silently truncated. Callers that must detect ambiguity
        // use list() and check the size.
        String dbName = "freeway_query_one_multi_" + UUID.randomUUID().toString().replace('-', '_');
        Database db = Database.create(PoolConfig.defaults("jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", ""));

        try (db) {
            db.execute("create table multi_row (id int)");
            db.execute("insert into multi_row values (1)");
            db.execute("insert into multi_row values (2)");
            db.execute("insert into multi_row values (3)");

            Integer first = db.query("select id from multi_row order by id")
                .one(Integer.class)
                .orElseThrow();
            assertEquals(1, first, "one() must return the first row, silently truncating the rest");

            List<Integer> all = db.query("select id from multi_row order by id")
                .list(Integer.class);
            assertEquals(3, all.size(), "list() must reveal the multi-row result that one() truncates");
        }
    }

    @Test
    void emptyCollectionExpansionFailsWithGuidance() {
        String dbName = "freeway_query_empty_coll_" + UUID.randomUUID().toString().replace('-', '_');
        Database db = Database.create(PoolConfig.defaults("jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", ""));

        try (db) {
            SqlException ex = assertThrows(
                SqlException.class,
                () -> db.query("select 1 where 1 in (:ids)")
                    .bind("ids", List.of())
                    .one(Integer.class)
            );
            assertTrue(ex.getMessage().contains("empty collection"),
                "message must name the empty collection, got: " + ex.getMessage());
            assertTrue(ex.getMessage().contains("conditional branch"),
                "message must point at the conditional-branch workaround, got: " + ex.getMessage());
        }
    }

    @Test
    void emptyArrayExpansionFailsWithGuidance() {
        String dbName = "freeway_query_empty_arr_" + UUID.randomUUID().toString().replace('-', '_');
        Database db = Database.create(PoolConfig.defaults("jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", ""));

        try (db) {
            SqlException ex = assertThrows(
                SqlException.class,
                () -> db.query("select 1 where 1 in (:ids)")
                    .bind("ids", new Object[0])
                    .one(Integer.class)
            );
            assertTrue(ex.getMessage().contains("empty collection"),
                "message must name the empty collection, got: " + ex.getMessage());
            assertTrue(ex.getMessage().contains("conditional branch"),
                "message must point at the conditional-branch workaround, got: " + ex.getMessage());
        }
    }

    @Test
    void collectionExpansionWorksForPositionalParameters() {
        String dbName = "freeway_query_" + UUID.randomUUID().toString().replace('-', '_');
        Database db = Database.create(PoolConfig.defaults("jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", ""));

        try (db) {
            Integer value = db.query("select 1 where 1 in (?)", List.of(1, 2))
                .one(Integer.class)
                .orElseThrow();
            assertEquals(1, value);
        }
    }

    @Test
    void rebindingNamedCollectionInvalidatesExpandedSql() {
        String dbName = "freeway_query_rebind_" + UUID.randomUUID().toString().replace('-', '_');
        Database db = Database.create(PoolConfig.defaults("jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", ""));
        try (db) {
            db.execute("create table q_rebind (id int)");
            db.execute("insert into q_rebind values (1), (2), (3)");
            Query query = db.query(
                "select id from q_rebind where id in (:ids) order by id")
                .bind("ids", List.of(1));
            assertEquals(List.of(1), query.list(Integer.class));
            query.bind("ids", List.of(2, 3));
            assertEquals(List.of(2, 3), query.list(Integer.class),
                "re-binding a reused Query must re-expand the collection, not reuse cached SQL/params");
        }
    }

    @Test
    void queryExecuteReturnsGeneratedKeyLikeDatabaseExecute() {
        String dbName = "freeway_query_gk_" + UUID.randomUUID().toString().replace('-', '_');
        Database db = Database.create(PoolConfig.defaults("jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", ""));
        try (db) {
            db.execute("create table q_gk (id bigint generated by default as identity primary key, name varchar(32))");
            ExecuteResult result = db.query(
                "insert into q_gk(name) values (?)", "a").execute();
            assertEquals(1, result.rows());
            assertTrue(result.generatedKey() != null,
                "Query.execute() on INSERT must expose the generated key like Database.execute()");
        }
    }

    @Test
    void collectionExpansionRejectsTrailingPositionalParameters() {
        String dbName = "freeway_query_tail_" + UUID.randomUUID().toString().replace('-', '_');
        Database db = Database.create(PoolConfig.defaults("jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", ""));

        try (db) {
            assertThrows(
                SqlException.class,
                () -> db.query("select 1 where 1 in (?)", List.of(1, 2), 3)
                    .one(Integer.class)
            );
        }
    }

    @Test
    void collectionExpansionRejectsUnknownNamedParameters() {
        String dbName = "freeway_query_named_" + UUID.randomUUID().toString().replace('-', '_');
        Database db = Database.create(PoolConfig.defaults("jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", ""));

        try (db) {
            assertThrows(
                SqlException.class,
                () -> db.query("select 1 where 1 in ($ids)")
                    .bind("ids", List.of(1, 2))
                    .bind("extra", 3)
                    .one(Integer.class)
            );
        }
    }

    @Test
    void positionalQuestionMarksInsideStringsAndCommentsAreIgnored() {
        String dbName = "freeway_query_literal_q_" + UUID.randomUUID().toString().replace('-', '_');
        Database db = Database.create(PoolConfig.defaults("jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", ""));

        try (db) {
            String value = db.query(
                    "select '?' where 1 = ? -- ? ignored\n/* ? ignored */",
                    1
                )
                .one(String.class)
                .orElseThrow();
            assertEquals("?", value);
        }
    }

    @Test
    void failureMessageCarriesSqlFragmentAndParamCount() {
        // The SQLException wrapper must carry the SQL like the composition-
        // time errors do — a caught exception alone should point at it.
        String dbName = "freeway_query_jdbc_fail_" + UUID.randomUUID().toString().replace('-', '_');
        Database db = Database.create(PoolConfig.defaults("jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", ""));

        try (db) {
            SqlException ex = assertThrows(
                SqlException.class,
                () -> db.query("select id from no_such_table where id = ?", 42)
                    .list(Integer.class)
            );
            assertTrue(ex.getMessage().contains("Query failed"),
                "driver-facing prefix must survive, got: " + ex.getMessage());
            assertTrue(ex.getMessage().contains("SQL: select id from no_such_table"),
                "message must carry the SQL start fragment, got: " + ex.getMessage());
            assertTrue(ex.getMessage().contains("Params: 1 value(s)"),
                "message must carry the bound parameter count, got: " + ex.getMessage());
        }
    }
}
