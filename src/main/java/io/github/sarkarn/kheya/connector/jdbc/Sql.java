package io.github.sarkarn.kheya.connector.jdbc;

import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.error.RetryableException;
import io.github.sarkarn.kheya.definition.ConfigMapper;

import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Map;
import java.util.regex.Pattern;

/** SQL helpers shared by the postgres connectors. */
final class Sql {

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");

    private Sql() {
    }

    /** Checks a name from config and quotes it. Lower-cased, as PostgreSQL does with unquoted names. */
    static String identifier(String name) {
        if (name == null || !IDENTIFIER.matcher(name).matches()) {
            throw new IllegalArgumentException("'" + name + "' is not a valid SQL name"
                    + " (letters, digits and '_', starting with a letter or '_')");
        }
        return "\"" + name.toLowerCase() + "\"";
    }

    /** "table" or "schema.table", checked and quoted. */
    static String table(String name) {
        if (name == null) {
            throw new IllegalArgumentException("table is required");
        }
        String[] parts = name.split("\\.", -1);
        if (parts.length > 2) {
            throw new IllegalArgumentException("table must be 'table' or 'schema.table', was '" + name + "'");
        }
        return parts.length == 2 ? identifier(parts[0]) + "." + identifier(parts[1]) : identifier(parts[0]);
    }

    /** Converts a row value into something the PostgreSQL driver accepts. */
    static Object toJdbc(Object value) {
        if (value instanceof Instant instant) {
            return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
        }
        if (value instanceof Map || value instanceof Collection) {
            return ConfigMapper.mapper().writeValueAsString(value);
        }
        return value;
    }

    /**
     * Connection problems, deadlocks, serialization failures, lock timeouts and resource shortages
     * are retryable; anything about the data or the SQL is not.
     */
    static RuntimeException classify(String what, SQLException ex) {
        String message = what + ": " + describe(ex);
        return isRetryable(ex) ? new RetryableException(message, ex) : new NonRetryableException(message, ex);
    }

    /** Whether the error is transient: see {@link #classify}. */
    static boolean isRetryable(SQLException ex) {
        String state = state(ex);
        return ex instanceof SQLTransientException
                || ex instanceof SQLRecoverableException
                || state.startsWith("08")       // connection exception
                || state.startsWith("40")       // transaction rollback: deadlock, serialization failure
                || state.startsWith("53")       // insufficient resources
                || state.startsWith("57P")      // admin shutdown, cannot connect now
                || state.equals("55P03");       // lock not available
    }

    /** The error's message and SQLState. A batch error's message is taken from the statement that failed. */
    static String describe(SQLException ex) {
        return detail(ex).getMessage() + " (SQLState " + state(ex) + ")";
    }

    /**
     * Whether the error is about the rows' own data, so that writing them one by one may succeed
     * for some: SQLState class 22 (data exception), class 23 (integrity constraint violation), or
     * 21000 (cardinality violation: an upsert batch holding the same key twice, which a source
     * can return when records change while it is being paged).
     */
    static boolean isDataError(SQLException ex) {
        String state = state(ex);
        return state.startsWith("22") || state.startsWith("23") || state.equals("21000");
    }

    private static SQLException detail(SQLException ex) {
        return ex.getNextException() != null ? ex.getNextException() : ex;
    }

    static String state(SQLException ex) {
        String state = detail(ex).getSQLState() != null ? detail(ex).getSQLState() : ex.getSQLState();
        return String.valueOf(state);
    }
}
