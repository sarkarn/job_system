package io.github.sarkarn.kheya.connector.jdbc;

import io.github.sarkarn.kheya.connector.Page;
import io.github.sarkarn.kheya.connector.SourceConnector;
import io.github.sarkarn.kheya.connector.SourceReader;
import io.github.sarkarn.kheya.connector.Watermark;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.definition.ConfigMapper;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Reads rows from a PostgreSQL table in key order (keyset paging: fast on large tables, unlike
 * OFFSET). Connection type {@code postgres}.
 *
 * <pre>
 * source:
 *   connectionRef: crm_pg
 *   table: public.customers
 *   keyColumn: customer_id     # unique and sortable; pages continue after the last key read
 *   columns: [customer_id, name, email]   # optional; all columns if left out
 * </pre>
 *
 * <p>For an incremental job, {@code incremental.field} must be a column: only rows where it is
 * greater than the watermark are read.
 */
@Component
public class PostgresSourceConnector implements SourceConnector<PostgresSourceConnector.Options> {

    public record Options(String table, String keyColumn, List<String> columns) {

        public Options {
            Sql.table(table);
            if (keyColumn == null) {
                throw new IllegalArgumentException("keyColumn is required");
            }
            Sql.identifier(keyColumn);
            columns = columns == null ? List.of() : List.copyOf(columns);
            columns.forEach(Sql::identifier);
            if (!columns.isEmpty() && !columns.contains(keyColumn)) {
                throw new IllegalArgumentException("columns must include keyColumn '" + keyColumn + "'");
            }
        }
    }

    private final DataSourceRegistry dataSources;

    public PostgresSourceConnector(DataSourceRegistry dataSources) {
        this.dataSources = dataSources;
    }

    @Override
    public String type() {
        return PostgresDestinationConnector.TYPE;
    }

    @Override
    public Options parseOptions(Map<String, Object> options) {
        return ConfigMapper.convert(options, Options.class);
    }

    @Override
    public void checkIncremental(Options options, String field) {
        Sql.identifier(field);
        if (!options.columns().isEmpty() && !options.columns().contains(field)) {
            throw new IllegalArgumentException("columns must include incremental.field '" + field + "'");
        }
    }

    @Override
    public SourceReader open(String connectionName, Map<String, Object> config, Options options,
                             Watermark watermark) {
        PostgresConnectionConfig connection;
        try {
            connection = ConfigMapper.convert(config, PostgresConnectionConfig.class);
        } catch (IllegalArgumentException ex) {
            throw new NonRetryableException("Connection '" + connectionName + "': " + ex.getMessage(), ex);
        }
        DataSource dataSource = dataSources.get(connectionName, connection);
        if (watermark != null) {
            checkIncremental(options, watermark.field());
        }
        return (cursor, pageSize) -> read(connectionName, dataSource, options, watermark, cursor, pageSize);
    }

    private static Page read(String connectionName, DataSource dataSource, Options options, Watermark watermark,
                             Object cursor, int pageSize) {
        String columns = options.columns().isEmpty() ? "*"
                : options.columns().stream().map(Sql::identifier).collect(Collectors.joining(", "));
        String key = Sql.identifier(options.keyColumn());
        List<String> conditions = new ArrayList<>();
        List<Object> parameters = new ArrayList<>();
        if (watermark != null) {
            // Sent as untyped text (stringtype=unspecified), so the server casts it to the column's type.
            conditions.add(Sql.identifier(watermark.field()) + " > ?");
            parameters.add(watermark.value());
        }
        if (cursor != null) {
            conditions.add(key + " > ?");
            parameters.add(Sql.toJdbc(cursor));
        }
        String sql = "SELECT " + columns + " FROM " + Sql.table(options.table())
                + (conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions))
                + " ORDER BY " + key + " LIMIT ?";

        List<Map<String, Object>> records = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            int index = 1;
            for (Object parameter : parameters) {
                statement.setObject(index++, parameter);
            }
            statement.setInt(index, pageSize);
            try (ResultSet rs = statement.executeQuery()) {
                ResultSetMetaData meta = rs.getMetaData();
                while (rs.next()) {
                    Map<String, Object> record = new LinkedHashMap<>();
                    for (int i = 1; i <= meta.getColumnCount(); i++) {
                        record.put(meta.getColumnLabel(i), fromJdbc(rs.getObject(i)));
                    }
                    records.add(record);
                }
            }
        } catch (SQLException ex) {
            throw Sql.classify("Connection '" + connectionName + "': reading " + options.table(), ex);
        }
        Object next = records.size() < pageSize ? null : records.get(records.size() - 1).get(options.keyColumn().toLowerCase());
        return new Page(records, next);
    }

    private static Object fromJdbc(Object value) throws SQLException {
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof java.sql.Date date) {
            return date.toLocalDate();
        }
        if (value instanceof org.postgresql.util.PGobject object) {
            return object.getValue(); // json, jsonb, and other types without a Java class
        }
        if (value instanceof java.sql.Array array) {
            return java.util.Arrays.asList((Object[]) array.getArray()); // may hold nulls, so not List.of
        }
        return value;
    }
}
