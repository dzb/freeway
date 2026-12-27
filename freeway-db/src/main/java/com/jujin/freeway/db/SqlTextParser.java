package com.jujin.freeway.db;

import com.jujin.freeway.db.dialect.Dialect;
import java.util.ArrayList;
import java.util.List;

/**
 * SQL text scanning: named/positional parameter detection and statement
 * splitting.
 *
 * <p>The scanner never decides by itself which quoting style or comment marker
 * a database uses — those syntax features are declared by {@link Dialect}
 * (see {@link Dialect#identifierQuoteChars()}, {@link Dialect#hashLineComments()},
 * {@link Dialect#dollarQuoting()}, {@link Dialect#escapeStringPrefix()},
 * {@link Dialect#bracketQuoting()}) and consumed via {@link LexerConfig}.
 * Where no dialect is bound (e.g. {@code Sql} builder fragments normalized
 * before a database is known), {@link LexerConfig#SUPERSET} recognizes every
 * built-in dialect's syntax leniently.
 */
public final class SqlTextParser {

    private SqlTextParser() {}

    public record Result(
        List<String> names,
        String sql,
        List<Integer> parameterIndexes
    ) {}

    // ====================== lexer profile ======================

    /**
     * Dialect-declared lexing capabilities. Built from a {@link Dialect} via
     * {@link #of(Dialect)}, or the lenient {@link #SUPERSET} when no dialect
     * is known.
     */
    public static final class LexerConfig {

        private final String identifierQuoteChars;
        private final boolean hashLineComments;
        private final boolean bracketQuoting;
        private final boolean dollarQuoting;
        private final boolean escapeStringPrefix;
        private final boolean backslashEscapesStrings;
        private final boolean doubleQuotedStrings;
        private final boolean nestedBlockComments;
        private final boolean mysqlExecutableComments;
        private final int mysqlServerVersion;

        private LexerConfig(
            String identifierQuoteChars,
            boolean hashLineComments,
            boolean bracketQuoting,
            boolean dollarQuoting,
            boolean escapeStringPrefix,
            boolean backslashEscapesStrings,
            boolean doubleQuotedStrings,
            boolean nestedBlockComments,
            boolean mysqlExecutableComments,
            int mysqlServerVersion
        ) {
            this.identifierQuoteChars = identifierQuoteChars;
            this.hashLineComments = hashLineComments;
            this.bracketQuoting = bracketQuoting;
            this.dollarQuoting = dollarQuoting;
            this.escapeStringPrefix = escapeStringPrefix;
            this.backslashEscapesStrings = backslashEscapesStrings;
            this.doubleQuotedStrings = doubleQuotedStrings;
            this.nestedBlockComments = nestedBlockComments;
            this.mysqlExecutableComments = mysqlExecutableComments;
            this.mysqlServerVersion = mysqlServerVersion;
        }

        /**
         * Union of every built-in dialect's syntax — the lenient default.
         * {@code backslashEscapesStrings} is enabled because MySQL (a
         * supported dialect) treats {@code \} as an escape inside ordinary
         * string literals; in the no-dialect case the union errs on the side
         * of skipping more text, so a {@code :name} after {@code 'it\'s'} is
         * still recognized. Nested block comments and MySQL executable
         * comments follow the same lenient union. Double quotes are treated as
         * ANSI identifier quoting (backslash literal); MySQL's default
         * double-quoted string mode is declared by the dialect capability
         * {@link Dialect#doubleQuotedStrings()} instead of being inferred from
         * the single-quote backslash rule.
         */
        public static final LexerConfig SUPERSET = new LexerConfig(
            "\"`",
            true,
            true,
            true,
            true,
            true,
            false,
            true,
            true,
            40101
        );

        /** MySQL's default double-quoted string form, used only by the
         *  dialect-free fragment normalizer when ANSI double quotes do not
         *  balance. */
        private static final LexerConfig MYSQL_DOUBLE_QUOTES = new LexerConfig(
            "\"`",
            true,
            true,
            true,
            true,
            true,
            true,
            true,
            true,
            40101
        );

        /**
         * The dialect-free profile for a SQL builder fragment. ANSI identifier
         * quoting is the default; when a fragment's double quotes balance only
         * under MySQL's backslash-escaped string form, that form is used so a
         * valid MySQL string like {@code "a\":b"} keeps its embedded
         * colon/question mark instead of being split as SQL.
         */
        static LexerConfig forFragment(String sql) {
            boolean ansiBalanced = doubleQuotesBalanced(sql, false);
            boolean mysqlBalanced = doubleQuotesBalanced(sql, true);
            return mysqlBalanced && !ansiBalanced ? MYSQL_DOUBLE_QUOTES : SUPERSET;
        }

        /**
         * The character that closes the identifier quote {@code open} opened, or
         * {@code 0} when {@code open} opens none. The dialect-free answer
         * ({@link #SUPERSET}), exposed so a caller validating a name before a
         * dialect is known asks the same question here instead of restating the
         * quote set — {@code Sql}'s column-name check used to carry its own copy
         * of exactly this list.
         */
        public static char closingIdentifierQuote(char open) {
            if (open == '[' && SUPERSET.bracketQuoting()) {
                return ']';
            }
            return SUPERSET.isQuoteChar(open) ? open : 0;
        }

        /** Capabilities declared by the given dialect. */
        public static LexerConfig of(Dialect dialect) {
            return new LexerConfig(
                dialect.identifierQuoteChars(),
                dialect.hashLineComments(),
                dialect.bracketQuoting(),
                dialect.dollarQuoting(),
                dialect.escapeStringPrefix(),
                dialect.backslashEscapesStrings(),
                dialect.doubleQuotedStrings(),
                dialect.nestedBlockComments(),
                dialect.mysqlExecutableComments(),
                dialect.mysqlServerVersion()
            );
        }

        boolean isQuoteChar(char c) {
            return identifierQuoteChars.indexOf(c) >= 0;
        }

        boolean hashLineComments() {
            return hashLineComments;
        }

        boolean bracketQuoting() {
            return bracketQuoting;
        }

        boolean dollarQuoting() {
            return dollarQuoting;
        }

        boolean escapeStringPrefix() {
            return escapeStringPrefix;
        }

        boolean backslashEscapesStrings() {
            return backslashEscapesStrings;
        }

        boolean doubleQuotedStrings() {
            return doubleQuotedStrings;
        }

        boolean nestedBlockComments() {
            return nestedBlockComments;
        }

        boolean mysqlExecutableComments() {
            return mysqlExecutableComments;
        }

        int mysqlServerVersion() {
            return mysqlServerVersion;
        }
    }

    /**
     * Consumes one scan pass over SQL text. All methods are no-ops by
     * default — implement only what is needed.
     */
    public interface TokenSink {

        /** Raw text slice {@code [from, to)} of {@code sql} — append verbatim. */
        default void text(String sql, int from, int to) {}

        /**
         * A named parameter ({@code :name} / {@code $name}); {@code sourceIndex}
         * points at the {@code :} / {@code $} marker.
         */
        default void named(String name, int sourceIndex) {}

        /** A positional placeholder {@code ?} at {@code sourceIndex}. */
        default void positional(int sourceIndex) {}
    }

    /**
     * Single scan pass over {@code sql}, classifying tokens per
     * {@code config}: string literals, dialect-declared quoted identifiers,
     * {@code --} / {@code #} / {@code /* *&#47;} comments, {@code E'...'}
     * escape strings, {@code $tag$} dollar quotes, {@code ::} casts, named
     * parameters and positional {@code ?}.
     */
    public static void scan(String sql, LexerConfig config, TokenSink sink) {
        int len = sql.length();
        int textStart = 0;
        int i = 0;
        while (i < len) {
            char c = sql.charAt(i);
            int after = skipCommentish(sql, i, config);
            if (after > i) {
                sink.text(sql, textStart, after);
                i = after;
                textStart = i;
                continue;
            }
            after = skipQuotedish(sql, i, config);
            if (after > i) {
                sink.text(sql, textStart, after);
                i = after;
                textStart = i;
                continue;
            }
            if (c == ':' && i + 1 < len && sql.charAt(i + 1) == ':') {
                // PostgreSQL :: cast — never a parameter marker. This branch
                // is required: at the second ':' the following char looks
                // like a parameter start, so without skipping both colons
                // the param branch below would misparse a::b as :b.
                i += 2;
                continue;
            }
            if (
                (c == ':' || c == '$') &&
                i + 1 < len &&
                isValidParamStart(sql.charAt(i + 1))
            ) {
                int start = i + 1;
                int end = start;
                while (end < len && isValidParamChar(sql.charAt(end))) {
                    end++;
                }
                sink.text(sql, textStart, i);
                sink.named(sql.substring(start, end), i);
                i = end;
                textStart = i;
                continue;
            }
            if (c == '?') {
                sink.text(sql, textStart, i);
                sink.positional(i);
                i++;
                textStart = i;
                continue;
            }
            i++;
        }
        if (len > textStart) {
            sink.text(sql, textStart, len);
        }
    }

    // ====================== named parameter parsing ======================

    /**
     * Note on {@code $} handling: with dollar quoting enabled (PostgreSQL),
     * {@code $$...$$} / {@code $tag$...$tag$} literals are skipped before
     * named parameters are recognized, so a named parameter written directly
     * before a literal {@code $} (e.g. {@code WHERE x = $name$}) is ambiguous
     * and resolves to the parameter plus a literal {@code $} — write
     * {@code WHERE x = $name || '$'} or use {@code :name} in that case.
     */
    public static Result parseNamed(String sql) {
        return parseNamed(sql, LexerConfig.SUPERSET);
    }

    /** Dialect-aware variant: parses per the target database's declared syntax. */
    public static Result parseNamed(String sql, Dialect dialect) {
        return parseNamed(sql, LexerConfig.of(dialect));
    }

    static Result parseNamed(String sql, LexerConfig config) {
        class Builder implements TokenSink {
            final StringBuilder sb = new StringBuilder(sql.length());
            final List<String> names = new ArrayList<>();
            final List<Integer> parameterIndexes = new ArrayList<>();

            @Override
            public void text(String s, int from, int to) {
                sb.append(s, from, to);
            }

            @Override
            public void named(String name, int sourceIndex) {
                names.add(name);
                parameterIndexes.add(sb.length());
                sb.append('?');
            }

            @Override
            public void positional(int sourceIndex) {
                // Preserve the original ? placeholder in the output text.
                sb.append('?');
            }
        }
        Builder builder = new Builder();
        scan(sql, config, builder);
        return new Result(
            List.copyOf(builder.names),
            builder.sb.toString(),
            List.copyOf(builder.parameterIndexes)
        );
    }

    // ====================== positional placeholder counting ======================

    public static List<Integer> paramIndexes(String sql) {
        return paramIndexes(sql, LexerConfig.SUPERSET);
    }

    /** Dialect-aware variant. */
    public static List<Integer> paramIndexes(String sql, Dialect dialect) {
        return paramIndexes(sql, LexerConfig.of(dialect));
    }

    static List<Integer> paramIndexes(String sql, LexerConfig config) {
        class Collector implements TokenSink {
            final List<Integer> indexes = new ArrayList<>();

            @Override
            public void positional(int sourceIndex) {
                indexes.add(sourceIndex);
            }
        }
        Collector collector = new Collector();
        scan(sql, config, collector);
        return List.copyOf(collector.indexes);
    }

    // ====================== presence checks ======================

    public static boolean hasNamedPlaceholders(String sql) {
        return hasNamedPlaceholders(sql, LexerConfig.SUPERSET);
    }

    /** Dialect-aware variant. */
    public static boolean hasNamedPlaceholders(String sql, Dialect dialect) {
        return hasNamedPlaceholders(sql, LexerConfig.of(dialect));
    }

    static boolean hasNamedPlaceholders(String sql, LexerConfig config) {
        class Flag implements TokenSink {
            boolean found;

            @Override
            public void named(String name, int sourceIndex) {
                found = true;
            }
        }
        Flag flag = new Flag();
        scan(sql, config, flag);
        return flag.found;
    }

    /**
     * Validates that the SQL does not mix named ({@code :name / $name}) and
     * positional ({@code ?}) placeholders. Throws {@link com.jujin.freeway.db.SqlException}
     * if both styles are present.
     */
    public static void requireNoMixedPlaceholders(String sql) {
        requireNoMixedPlaceholders(sql, LexerConfig.SUPERSET);
    }

    /** Dialect-aware variant. */
    public static void requireNoMixedPlaceholders(String sql, Dialect dialect) {
        requireNoMixedPlaceholders(sql, LexerConfig.of(dialect));
    }

    static void requireNoMixedPlaceholders(String sql, LexerConfig config) {
        if (
            hasNamedPlaceholders(sql, config) &&
            !paramIndexes(sql, config).isEmpty()
        ) {
            throw new SqlException(
                "Cannot mix named and positional placeholders in SQL: " + sql);
        }
    }

    // ====================== INSERT detection ======================

    /**
     * Returns true when the statement is an INSERT — the first keyword is
     * {@code INSERT}, or the statement opens with {@code WITH} and a top-level
     * {@code INSERT} follows the CTE block. A depth-0 {@code insert} token in
     * the middle of a SELECT (e.g. {@code select * from insert into}) no
     * longer matches.
     */
    public static boolean hasTopLevelInsert(String sql) {
        return hasTopLevelInsert(sql, LexerConfig.SUPERSET);
    }

    /** Dialect-aware variant. */
    public static boolean hasTopLevelInsert(String sql, Dialect dialect) {
        return hasTopLevelInsert(sql, LexerConfig.of(dialect));
    }

    static boolean hasTopLevelInsert(String sql, LexerConfig config) {
        if (sql == null) {
            return false;
        }
        int len = sql.length();
        int i = 0;
        int depth = 0;
        boolean firstWord = true;
        boolean sawWith = false;
        while (i < len) {
            char c = sql.charAt(i);
            int after = skipCommentish(sql, i, config);
            if (after > i) {
                i = after;
                continue;
            }
            after = skipQuotedish(sql, i, config);
            if (after > i) {
                i = after;
                continue;
            }
            if (c == '(') {
                depth++;
                i++;
                continue;
            }
            if (c == ')' && depth > 0) {
                depth--;
                i++;
                continue;
            }
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (depth == 0 && Character.isLetter(c)) {
                int start = i;
                i++;
                while (i < len && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) {
                    i++;
                }
                String word = sql.substring(start, i);
                if (firstWord) {
                    firstWord = false;
                    if (word.equalsIgnoreCase("insert")) {
                        return true;
                    }
                    if (word.equalsIgnoreCase("with")) {
                        sawWith = true;
                        continue;
                    }
                    return false;
                }
                if (sawWith && word.equalsIgnoreCase("insert")) {
                    return true;
                }
                continue;
            }
            i++;
        }
        return false;
    }

    // ====================== statement splitting ======================

    public static List<String> splitStatements(String sql) {
        return splitStatements(sql, LexerConfig.SUPERSET);
    }

    /** Dialect-aware variant: {@code #} comments only split as comments where the dialect declares them. */
    public static List<String> splitStatements(String sql, Dialect dialect) {
        return splitStatements(sql, LexerConfig.of(dialect));
    }

    static List<String> splitStatements(String sql, LexerConfig config) {
        if (sql.isEmpty()) {
            return List.of();
        }
        String effective = config.mysqlExecutableComments()
            ? expandExecutableComments(sql, config) : sql;
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder(effective.length());
        int len = effective.length();
        int i = 0;
        while (i < len) {
            char c = effective.charAt(i);
            int after = skipCommentish(effective, i, config);
            if (after > i) {
                // A comment is a token separator: deleting it outright turned
                // SELECT/*c*/1 into SELECT1. One space keeps the tokens apart.
                if (!current.isEmpty() && current.charAt(current.length() - 1) != ' ') {
                    current.append(' ');
                }
                i = after;
                continue;
            }
            after = skipQuotedish(effective, i, config);
            if (after > i) {
                current.append(effective, i, after);
                i = after;
                continue;
            }
            if (c == ';') {
                addStatement(statements, current);
                i++;
                continue;
            }
            current.append(c);
            i++;
        }
        addStatement(statements, current);
        return List.copyOf(statements);
    }

    /**
     * Replaces each MySQL executable comment {@code /*! ... *&#47;} with its
     * content (dropping the marker and optional version digits) for statement
     * splitting, so a semicolon inside it separates statements as the server
     * would see it. Quoted regions are copied verbatim.
     */
    private static String expandExecutableComments(String sql, LexerConfig config) {
        int len = sql.length();
        StringBuilder out = new StringBuilder(len);
        int i = 0;
        while (i < len) {
            int after = skipCommentish(sql, i, config);
            if (after > i) {
                out.append(sql, i, after);
                i = after;
                continue;
            }
            after = skipQuotedish(sql, i, config);
            if (after > i) {
                out.append(sql, i, after);
                i = after;
                continue;
            }
            char c = sql.charAt(i);
            if (c == '/' && i + 2 < len && sql.charAt(i + 1) == '*'
                    && sql.charAt(i + 2) == '!'
                    && executableCommentApplies(sql, i, config)) {
                int close = sql.indexOf("*/", i + 3);
                if (close < 0) {
                    close = len;
                }
                int contentStart = i + 3;
                while (contentStart < close && Character.isDigit(sql.charAt(contentStart))) {
                    contentStart++;
                }
                if (contentStart < close && Character.isWhitespace(sql.charAt(contentStart))) {
                    contentStart++;
                }
                // The executable text is spliced as SQL, so keep a token
                // boundary on both sides: SELECT/*!40101 1*/FROM must not
                // become SELECT1FROM. Do not duplicate whitespace already
                // present beside the comment.
                boolean contentStartsNonSpace = contentStart < close
                    && !Character.isWhitespace(sql.charAt(contentStart));
                if (contentStartsNonSpace && !out.isEmpty()
                        && !Character.isWhitespace(out.charAt(out.length() - 1))) {
                    out.append(' ');
                }
                out.append(sql, contentStart, close);
                boolean nextStartsNonSpace = close + 2 < len
                    && !Character.isWhitespace(sql.charAt(close + 2));
                if (nextStartsNonSpace && !out.isEmpty()
                        && !Character.isWhitespace(out.charAt(out.length() - 1))) {
                    out.append(' ');
                }
                i = close < len ? close + 2 : len;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    // ====================== skip primitives ======================

    /**
     * Whether a MySQL executable comment at {@code start} is visible to the
     * configured server version. A comment without version digits is
     * unconditional; a versioned comment above the target server is an
     * ordinary comment.
     */
    private static boolean executableCommentApplies(
            String sql, int start, LexerConfig config
    ) {
        int len = sql.length();
        int i = start + 3; // after /*!
        long version = 0;
        boolean digits = false;
        while (i < len && Character.isDigit(sql.charAt(i))) {
            digits = true;
            int digit = sql.charAt(i) - '0';
            version = version > (Long.MAX_VALUE - digit) / 10
                ? Long.MAX_VALUE
                : version * 10 + digit;
            i++;
        }
        return !digits || version <= config.mysqlServerVersion();
    }

    /**
     * When {@code i} starts a comment region — {@code --} line comment,
     * {@code #} line comment (only where the config declares them and the
     * {@code #>} / {@code #>>} jsonb path operators are not starting), or
     * {@code /*} block comment — returns the index just past it; otherwise
     * returns {@code i} unchanged.
     */
    private static int skipCommentish(String sql, int i, LexerConfig config) {
        int len = sql.length();
        char c = sql.charAt(i);
        if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
            return skipLineComment(sql, i);
        }
        if (
            config.hashLineComments() &&
            c == '#' &&
            !(i + 1 < len && sql.charAt(i + 1) == '>')
        ) {
            // # starts a line comment (MySQL) — except the #> / #>> jsonb
            // path operators.
            return skipHashComment(sql, i);
        }
        if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
            if (config.mysqlExecutableComments()
                    && i + 2 < len && sql.charAt(i + 2) == '!'
                    && executableCommentApplies(sql, i, config)) {
                // MySQL executes the enclosed text; scan through it as SQL
                // instead of skipping it as a comment.
                return i;
            }
            return skipBlockComment(sql, i, config.nestedBlockComments());
        }
        return i;
    }

    /**
     * When {@code i} starts a quoted region — {@code '...'} string literal
     * (with the config's backslash-escape semantics), a quoted identifier, a
     * {@code [...]} bracket quote, a {@code E'...'} escape string, or a
     * {@code $tag$...$tag$} dollar quote (only where the config declares
     * them) — returns the index just past it; otherwise returns {@code i}
     * unchanged, so non-dollar-quote {@code $} falls through to the
     * parameter branches.
     */
    private static int skipQuotedish(String sql, int i, LexerConfig config) {
        int len = sql.length();
        char c = sql.charAt(i);
        if (c == '\'') {
            return skipQuoted(sql, i, '\'', config.backslashEscapesStrings());
        }
        if (config.isQuoteChar(c)) {
            // MySQL's default mode treats "..." as a string, where backslash
            // escapes apply. Every other dialect's "..." is an ANSI identifier
            // quote whose backslash is ordinary text; conflating the two made a
            // trailing backslash swallow the closing quote and the SQL after it.
            boolean backslash = c == '"' && config.doubleQuotedStrings()
                && config.backslashEscapesStrings();
            return skipQuoted(sql, i, c, backslash);
        }
        if (config.bracketQuoting() && c == '[') {
            return skipBracketQuote(sql, i);
        }
        if (
            config.escapeStringPrefix() &&
            (c == 'E' || c == 'e') &&
            i + 1 < len &&
            sql.charAt(i + 1) == '\''
        ) {
            return skipEscapeString(sql, i);
        }
        if (config.dollarQuoting() && c == '$') {
            int after = skipDollarQuote(sql, i);
            if (after > i) {
                return after;
            }
        }
        return i;
    }

    private static int skipQuoted(String sql, int start, char quote) {
        return skipQuoted(sql, start, quote, false);
    }

    /**
     * Skips a quoted region {@code start} ({@code '} for string literals,
     * an identifier quote for quoted identifiers). Doubled quotes
     * ({@code ''}) are the standard escape; when {@code backslashEscapes} is
     * true (MySQL/MariaDB string literals) a {@code \} escapes the next
     * character. The scan ends at the first unescaped, non-doubled quote.
     */
    private static int skipQuoted(
        String sql,
        int start,
        char quote,
        boolean backslashEscapes
    ) {
        int end = quotedEnd(sql, start, quote, backslashEscapes);
        return end < 0 ? sql.length() : end;
    }

    /**
     * End index just past the closing quote, or {@code -1} when the run is
     * unterminated. Used by the fragment profile to choose between ANSI and
     * MySQL double-quote semantics.
     */
    private static int quotedEnd(
        String sql,
        int start,
        char quote,
        boolean backslashEscapes
    ) {
        int i = start + 1;
        int len = sql.length();
        while (i < len) {
            char c = sql.charAt(i);
            i++;
            if (backslashEscapes && c == '\\' && i < len) {
                i++;
                continue;
            }
            if (c == quote) {
                if (i < len && sql.charAt(i) == quote) {
                    i++;
                } else {
                    return i;
                }
            }
        }
        return -1;
    }

    /**
     * Whether every double-quoted run in the text closes under the chosen
     * escape rule. Other quote forms and comments are skipped with SUPERSET so
     * a double quote inside them is not counted.
     */
    private static boolean doubleQuotesBalanced(String sql, boolean backslashEscapes) {
        int len = sql.length();
        int i = 0;
        while (i < len) {
            char c = sql.charAt(i);
            int after = skipCommentish(sql, i, LexerConfig.SUPERSET);
            if (after > i) {
                i = after;
                continue;
            }
            if (c == '\'') {
                i = skipQuoted(sql, i, '\'', true);
                continue;
            }
            if (c == '`') {
                i = skipQuoted(sql, i, '`', false);
                continue;
            }
            if (c == '[') {
                i = skipBracketQuote(sql, i);
                continue;
            }
            if ((c == 'E' || c == 'e') && i + 1 < len
                    && sql.charAt(i + 1) == '\'' && LexerConfig.SUPERSET.escapeStringPrefix()) {
                i = skipEscapeString(sql, i);
                continue;
            }
            if (c == '$' && LexerConfig.SUPERSET.dollarQuoting()) {
                int afterDollar = skipDollarQuote(sql, i);
                if (afterDollar > i) {
                    i = afterDollar;
                    continue;
                }
            }
            if (c == '"') {
                int end = quotedEnd(sql, i, '"', backslashEscapes);
                if (end < 0) {
                    return false;
                }
                i = end;
                continue;
            }
            i++;
        }
        return true;
    }

    private static int skipLineComment(String sql, int start) {
        int i = start;
        int len = sql.length();
        if (i + 1 < len && sql.charAt(i) == '-' && sql.charAt(i + 1) == '-') {
            i += 2;
            while (i < len && sql.charAt(i) != '\n') {
                i++;
            }
            return i;
        }
        return start;
    }

    private static int skipBlockComment(String sql, int start, boolean nested) {
        int i = start;
        int len = sql.length();
        if (i + 1 < len && sql.charAt(i) == '/' && sql.charAt(i + 1) == '*') {
            i += 2;
            if (nested) {
                int depth = 1;
                while (i < len && depth > 0) {
                    if (i + 1 < len && sql.charAt(i) == '/' && sql.charAt(i + 1) == '*') {
                        depth++;
                        i += 2;
                    } else if (i + 1 < len && sql.charAt(i) == '*' && sql.charAt(i + 1) == '/') {
                        depth--;
                        i += 2;
                    } else {
                        i++;
                    }
                }
                return i;
            }
            while (i < len) {
                char c = sql.charAt(i);
                i++;
                if (c == '*' && i < len && sql.charAt(i) == '/') {
                    i++;
                    break;
                }
            }
            return i;
        }
        return start;
    }

    private static int skipHashComment(String sql, int start) {
        int i = start;
        int len = sql.length();
        while (i < len && sql.charAt(i) != '\n') {
            i++;
        }
        return i;
    }

    private static int skipBracketQuote(String sql, int start) {
        int i = start + 1;
        int len = sql.length();
        while (i < len) {
            char c = sql.charAt(i);
            i++;
            if (c == ']') {
                if (i < len && sql.charAt(i) == ']') {
                    i++;
                } else {
                    break;
                }
            }
        }
        return i;
    }

    /**
     * Skips a PostgreSQL escape string {@code E'...'} starting at {@code start}
     * (the {@code E}). Backslash escapes and doubled quotes ({@code ''}) are
     * handled; the scan ends at the first unescaped quote.
     */
    private static int skipEscapeString(String sql, int start) {
        int i = start + 2;
        int len = sql.length();
        while (i < len) {
            char c = sql.charAt(i);
            i++;
            if (c == '\\' && i < len) {
                i++;
                continue;
            }
            if (c == '\'') {
                if (i < len && sql.charAt(i) == '\'') {
                    i++;
                    continue;
                }
                break;
            }
        }
        return i;
    }

    private static int skipDollarQuote(String sql, int start) {
        int len = sql.length();
        int tagEnd = start + 1;
        if (tagEnd >= len) {
            return start;
        }
        char next = sql.charAt(tagEnd);
        if (next != '$' && !Character.isLetterOrDigit(next) && next != '_') {
            return start;
        }
        if (next == '$') {
            int end = sql.indexOf("$$", start + 2);
            if (end < 0) {
                // Unterminated $$... — consume the opener as literal text so
                // the body is neither appended twice nor re-scanned as
                // parameters.
                return start + 2;
            }
            return end + 2;
        }
        int tagEndIdx = tagEnd;
        while (tagEndIdx < len && (Character.isLetterOrDigit(sql.charAt(tagEndIdx)) || sql.charAt(tagEndIdx) == '_')) {
            tagEndIdx++;
        }
        if (tagEndIdx >= len || sql.charAt(tagEndIdx) != '$') {
            return start;
        }
        String tag = sql.substring(start, tagEndIdx + 1);
        int bodyStart = tagEndIdx + 1;
        int end = sql.indexOf(tag, bodyStart);
        if (end < 0) {
            return start;
        }
        return end + tag.length();
    }

    private static void addStatement(List<String> statements, StringBuilder current) {
        String statement = current.toString().trim();
        if (!statement.isEmpty()) {
            statements.add(statement);
        }
        current.setLength(0);
    }

    // ====================== named-parameter identifiers ======================

    /** First character of a {@code :name}/{@code $name} parameter identifier. */
    private static boolean isValidParamStart(char c) {
        return Character.isLetter(c) || c == '_';
    }

    /** A character legal inside a named-parameter identifier. */
    private static boolean isValidParamChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }
}
