package com.jujin.freeway.db.dialect;

import com.jujin.freeway.db.Database;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * MySQL / MariaDB SQL dialect.
 *
 * <p>Uses backtick quoting, {@code AUTO_INCREMENT}, and queries
 * {@code INFORMATION_SCHEMA} for schema introspection.
 *
 * <p>The upsert clause uses {@code ON DUPLICATE KEY UPDATE col = VALUES(col)},
 * which is compatible with MySQL 5.x through 8.0.x and all MariaDB versions.
 * For MySQL 8.0.20+, the {@code VALUES()} function is deprecated but still
 * functional; a deployment targeting a server that removes it should provide
 * a custom {@link Dialect} implementation with the replacement upsert syntax.
 */
public final class MySqlDialect implements Dialect {
    /** MySQL 4.1.1: comments gated up to this version apply without server knowledge. */
    public static final int DEFAULT_SERVER_VERSION = 40101;

    private final int serverVersion;

    public MySqlDialect() {
        this(DEFAULT_SERVER_VERSION);
    }

    /**
     * @param serverVersion target server version in MySQL's numeric form (e.g.
     *                      {@code 80000} for 8.0.0); executable comments above
     *                      this version are treated as ordinary comments.
     */
    public MySqlDialect(int serverVersion) {
        if (serverVersion < 0) {
            throw new IllegalArgumentException("serverVersion must not be negative");
        }
        this.serverVersion = serverVersion;
    }

    private static final Set<String> RESERVED = Dialect.buildReserved(
        "status", "show", "describe", "explain", "use", "repeat", "loop", "leave",
        "iterate", "return", "while", "declare", "handler", "condition", "signal",
        "resignal", "get", "diagnostics", "sqlstate", "call", "do", "if", "for",
        "rank", "partition", "system", "groups", "cube", "rollup"
    );

    @Override
    public String dialectId() {
        return "mysql";
    }

    @Override
    public char quoteChar() {
        return '`';
    }

    @Override
    public String identifierQuoteChars() {
        return "\"`";
    }

    @Override
    public boolean hashLineComments() {
        return true;
    }

    @Override
    public boolean backslashEscapesStrings() {
        // MySQL/MariaDB: '\' escapes the next character in ordinary string
        // literals ('it\'s' = it's). The standard '' doubling also works.
        return true;
    }

    @Override
    public boolean doubleQuotedStrings() {
        // MySQL's default mode treats "..." as a string literal (backslash
        // escapes apply); ANSI_QUOTES, which makes it an identifier quote, is
        // not part of this built-in dialect's declared mode.
        return true;
    }

    @Override
    public boolean mysqlExecutableComments() {
        return true;
    }

    @Override
    public int mysqlServerVersion() {
        return serverVersion;
    }

    @Override
    public boolean supportsIndexIfNotExists() {
        return false;
    }

    @Override
    public boolean supportsReturning() {
        return false;
    }

    @Override
    public boolean supportsOnConflict() {
        return false;
    }

    @Override
    public boolean supportsTransactionalDdl() {
        // MySQL/MariaDB implicitly commit on every DDL statement; a migration
        // containing DDL cannot be applied atomically there.
        return false;
    }

    @Override
    public String upsertClause(List<String> conflictColumns, List<String> updateColumns) {
        List<String> updates = new ArrayList<>(updateColumns.size());
        for (String col : updateColumns) {
            String q = quoteName(col);
            updates.add(q + " = VALUES(" + q + ")");
        }
        return " ON DUPLICATE KEY UPDATE " + String.join(", ", updates);
    }

    @Override
    public String offsetOnlyClause(long offset) {
        // MySQL rejects a bare OFFSET; LIMIT <max BIGINT UNSIGNED> = "no limit".
        return "LIMIT 18446744073709551615 OFFSET " + offset;
    }

    @Override
    public String generatedClause() {
        return "AUTO_INCREMENT";
    }

    @Override
    public String defaultUUIDType() {
        return "VARCHAR(36)";
    }

    @Override
    public String defaultInstantType() {
        return "DATETIME(6)";
    }

    @Override
    public String defaultBinaryType() {
        return "LONGBLOB";
    }

    // ====================== schema introspection ======================

    @Override
    public Set<String> existingTables(Database db) {
        return querySet(db,
            "SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = DATABASE()");
    }

    @Override
    public Set<String> existingColumns(Database db, String tableName) {
        return querySet(db,
            "SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME = ? AND TABLE_SCHEMA = DATABASE()",
            tableName);
    }

    @Override
    public Set<String> existingIndexes(Database db, String tableName) {
        return querySet(db,
            "SELECT INDEX_NAME FROM INFORMATION_SCHEMA.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?",
            tableName);
    }

    @Override
    public Set<String> reservedWords() {
        return RESERVED;
    }
}
