package io.github.sarkarn.kheya.definition;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A SQL statement job: one statement against a {@code postgres} connection, in one transaction.
 *
 * <pre>
 * "sql": {
 *   "connection": "warehouse",
 *   "statement": "CALL refresh_marts(:asOf)",
 *   "timeoutSeconds": 600                       default 300
 * }
 * </pre>
 *
 * {@code :name} is a run parameter, passed to the driver as a bind value: it is never written into
 * the SQL text, so a value cannot change the statement. {@code ::} casts, quoted text and comments
 * are left alone. {@code {{param.x}}} is not allowed here.
 */
public record SqlDefinition(String connection, String statement, Integer timeoutSeconds) {

    public SqlDefinition {
        if (connection == null || connection.isBlank()) {
            throw new IllegalArgumentException("sql.connection is required");
        }
        if (statement == null || statement.isBlank()) {
            throw new IllegalArgumentException("sql.statement is required");
        }
        if (statement.contains("{{")) {
            throw new IllegalArgumentException("sql.statement: {{...}} is not allowed in SQL; use :name for a run"
                    + " parameter, which is passed as a bind value");
        }
        timeoutSeconds = timeoutSeconds == null ? 300 : timeoutSeconds;
        if (timeoutSeconds < 1) {
            throw new IllegalArgumentException("sql.timeoutSeconds must be at least 1, was " + timeoutSeconds);
        }
        parse(statement); // fails on an unclosed quote or comment
    }

    /** The statement with each {@code :name} replaced by {@code ?}, and the names in order. */
    public record Parsed(String jdbc, List<String> names) {

        public Set<String> distinctNames() {
            return new LinkedHashSet<>(names);
        }
    }

    public Parsed parsed() {
        return parse(statement);
    }

    /**
     * Finds {@code :name} outside quoted text ('...', E'...', "...", $tag$...$tag$) and comments
     * (-- and /* *&#47;), skipping {@code ::} casts.
     */
    static Parsed parse(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        List<String> names = new ArrayList<>();
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '\'' && i > 0 && (sql.charAt(i - 1) == 'E' || sql.charAt(i - 1) == 'e')
                    && (i == 1 || !(Character.isLetterOrDigit(sql.charAt(i - 2)) || sql.charAt(i - 2) == '_'))) {
                // E'...': a backslash escapes the next character, a quote included.
                int end = i + 1;
                while (end < n && sql.charAt(end) != '\'') {
                    end += sql.charAt(end) == '\\' ? 2 : 1;
                    if (end < n && sql.charAt(end) == '\'' && end + 1 < n && sql.charAt(end + 1) == '\'') {
                        end += 2; // doubled quote
                    }
                }
                if (end >= n) {
                    throw new IllegalArgumentException("sql.statement has an unclosed ' quote");
                }
                out.append(sql, i, end + 1);
                i = end + 1;
            } else if (c == '\'' || c == '"') {
                int end = sql.indexOf(c, i + 1);
                while (end >= 0 && end + 1 < n && sql.charAt(end + 1) == c) {
                    end = sql.indexOf(c, end + 2); // doubled quote inside
                }
                if (end < 0) {
                    throw new IllegalArgumentException("sql.statement has an unclosed " + c + " quote");
                }
                out.append(sql, i, end + 1);
                i = end + 1;
            } else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int end = sql.indexOf('\n', i);
                end = end < 0 ? n : end;
                out.append(sql, i, end);
                i = end;
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                if (end < 0) {
                    throw new IllegalArgumentException("sql.statement has an unclosed /* comment");
                }
                out.append(sql, i, end + 2);
                i = end + 2;
            } else if (c == '$' && dollarTag(sql, i) != null) {
                String tag = dollarTag(sql, i);
                int end = sql.indexOf(tag, i + tag.length());
                if (end < 0) {
                    throw new IllegalArgumentException("sql.statement has an unclosed " + tag + " quote");
                }
                out.append(sql, i, end + tag.length());
                i = end + tag.length();
            } else if (c == ':' && i + 1 < n && sql.charAt(i + 1) == ':') {
                out.append("::");
                i += 2;
            } else if (c == ':' && i + 1 < n && Character.isLetter(sql.charAt(i + 1))) {
                int end = i + 1;
                while (end < n && (Character.isLetterOrDigit(sql.charAt(end)) || sql.charAt(end) == '_')) {
                    end++;
                }
                names.add(sql.substring(i + 1, end));
                out.append('?');
                i = end;
            } else if (c == '?') {
                throw new IllegalArgumentException("sql.statement: use :name for parameters, not ?");
            } else {
                out.append(c);
                i++;
            }
        }
        return new Parsed(out.toString(), List.copyOf(names));
    }

    /** The $tag$ starting at {@code at}, or null if there is none there. */
    private static String dollarTag(String sql, int at) {
        int end = at + 1;
        while (end < sql.length() && (Character.isLetterOrDigit(sql.charAt(end)) || sql.charAt(end) == '_')) {
            end++;
        }
        if (end < sql.length() && sql.charAt(end) == '$'
                && (end == at + 1 || !Character.isDigit(sql.charAt(at + 1)))) {
            return sql.substring(at, end + 1);
        }
        return null;
    }
}
