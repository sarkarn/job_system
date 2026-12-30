package io.github.sarkarn.kheya.connector.jdbc;

import io.github.sarkarn.kheya.connector.DestinationConnector;
import io.github.sarkarn.kheya.connector.DestinationWriter;
import io.github.sarkarn.kheya.connector.LoadResult;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.definition.ConfigMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Writes rows into a PostgreSQL table. Connection type {@code postgres}.
 *
 * <pre>
 * destination:
 *   connectionRef: warehouse_pg
 *   table: public.customers
 *   mode: upsert              # upsert (default) | insert
 *   keyColumns: [customer_id] # upsert: the conflict key (a primary key or unique index)
 * </pre>
 *
 * Each batch is one transaction. Upserts make a repeated batch harmless. If a batch fails because
 * of the data in some of its rows (SQLState class 22 or 23, or a key repeated within the batch),
 * it is written again row by row, each row in its own savepoint: the good rows are committed and
 * the bad ones reported as failures. A repeated key is then simply written twice; the last wins.
 */
@Slf4j
@Component
public class PostgresDestinationConnector implements DestinationConnector<PostgresDestinationConnector.Options> {

    public static final String TYPE = "postgres";

    public record Options(String table, String mode, List<String> keyColumns) {

        public Options {
            Sql.table(table);
            mode = mode == null ? "upsert" : mode;
            if (!Set.of("upsert", "insert").contains(mode)) {
                throw new IllegalArgumentException("mode must be upsert or insert; was '" + mode + "'");
            }
            keyColumns = keyColumns == null ? List.of() : List.copyOf(keyColumns);
            if (mode.equals("upsert") && keyColumns.isEmpty()) {
                throw new IllegalArgumentException("keyColumns is required for mode upsert");
            }
            keyColumns.forEach(Sql::identifier);
        }
    }

    private final DataSourceRegistry dataSources;

    public PostgresDestinationConnector(DataSourceRegistry dataSources) {
        this.dataSources = dataSources;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Options parseOptions(Map<String, Object> options) {
        return ConfigMapper.convert(options, Options.class);
    }

    @Override
    public DestinationWriter open(String connectionName, Map<String, Object> config, Options options) {
        PostgresConnectionConfig connection;
        try {
            connection = ConfigMapper.convert(config, PostgresConnectionConfig.class);
        } catch (IllegalArgumentException ex) {
            throw new NonRetryableException("Connection '" + connectionName + "': " + ex.getMessage(), ex);
        }
        DataSource dataSource = dataSources.get(connectionName, connection);
        return rows -> write(connectionName, dataSource, options, rows);
    }

    private static LoadResult write(String connectionName, DataSource dataSource, Options options,
                                    List<Map<String, Object>> rows) {
        if (rows.isEmpty()) {
            return new LoadResult(0);
        }
        List<String> columns = new ArrayList<>(rows.get(0).keySet());
        Set<String> columnSet = new LinkedHashSet<>(columns);
        for (Map<String, Object> row : rows) {
            if (!row.keySet().equals(columnSet)) {
                throw new NonRetryableException("All rows in a batch must have the same columns: " + columnSet
                        + " vs " + row.keySet());
            }
        }
        String sql;
        try {
            sql = statement(options, columns);
        } catch (IllegalArgumentException ex) {
            throw new NonRetryableException("Cannot write to " + options.table() + ": " + ex.getMessage(), ex);
        }

        String what = "Connection '" + connectionName + "': writing " + rows.size() + " rows to " + options.table();
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                try {
                    for (Map<String, Object> row : rows) {
                        bind(statement, columns, row);
                        statement.addBatch();
                    }
                    statement.executeBatch();
                    connection.commit();
                    return new LoadResult(rows.size());
                } catch (SQLException ex) {
                    connection.rollback();
                    if (!Sql.isDataError(ex)) {
                        throw ex;
                    }
                    log.info("{}: batch refused ({}); writing its rows one by one", what, Sql.describe(ex));
                }
                statement.clearBatch();
                return writeRowByRow(connection, statement, columns, rows);
            } catch (SQLException | RuntimeException ex) {
                connection.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            throw Sql.classify(what, ex);
        }
    }

    private static LoadResult writeRowByRow(Connection connection, PreparedStatement statement, List<String> columns,
                                            List<Map<String, Object>> rows) throws SQLException {
        Map<Integer, String> failures = new LinkedHashMap<>();
        for (int index = 0; index < rows.size(); index++) {
            Savepoint savepoint = connection.setSavepoint();
            try {
                bind(statement, columns, rows.get(index));
                statement.executeUpdate();
                connection.releaseSavepoint(savepoint);
            } catch (SQLException ex) {
                if (!Sql.isDataError(ex)) {
                    throw ex;
                }
                connection.rollback(savepoint);
                failures.put(index, Sql.describe(ex));
            }
        }
        connection.commit();
        return new LoadResult(rows.size() - failures.size(), failures);
    }

    private static void bind(PreparedStatement statement, List<String> columns, Map<String, Object> row)
            throws SQLException {
        for (int i = 0; i < columns.size(); i++) {
            statement.setObject(i + 1, Sql.toJdbc(row.get(columns.get(i))));
        }
    }

    static String statement(Options options, List<String> columns) {
        String quotedColumns = columns.stream().map(Sql::identifier).collect(Collectors.joining(", "));
        String placeholders = columns.stream().map(c -> "?").collect(Collectors.joining(", "));
        String insert = "INSERT INTO " + Sql.table(options.table()) + " (" + quotedColumns + ") VALUES (" + placeholders + ")";
        if (options.mode().equals("insert")) {
            return insert;
        }
        for (String key : options.keyColumns()) {
            if (!columns.contains(key)) {
                throw new IllegalArgumentException("key column '" + key + "' is not among the row's columns " + columns);
            }
        }
        String conflict = options.keyColumns().stream().map(Sql::identifier).collect(Collectors.joining(", "));
        List<String> updates = columns.stream()
                .filter(c -> !options.keyColumns().contains(c))
                .map(c -> Sql.identifier(c) + " = EXCLUDED." + Sql.identifier(c))
                .toList();
        return insert + " ON CONFLICT (" + conflict + ") DO "
                + (updates.isEmpty() ? "NOTHING" : "UPDATE SET " + String.join(", ", updates));
    }
}
