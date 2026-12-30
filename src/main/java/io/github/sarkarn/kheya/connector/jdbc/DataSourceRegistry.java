package io.github.sarkarn.kheya.connector.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * One connection pool per database connection name, shared by all runs. If a connection's
 * settings change (a rotated password, say), new runs get a new pool; the old one is kept until
 * shutdown, because a run that started earlier may still be using it. Pools keep no idle
 * connections for long (minimumIdle 0), so a retired pool soon holds none.
 */
@Slf4j
@Component
public class DataSourceRegistry implements DisposableBean {

    private record Entry(PostgresConnectionConfig config, HikariDataSource dataSource) {
    }

    private final Map<String, Entry> pools = new HashMap<>();
    private final List<HikariDataSource> retired = new ArrayList<>();

    synchronized DataSource get(String connectionName, PostgresConnectionConfig config) {
        Entry entry = pools.get(connectionName);
        if (entry != null && entry.config().equals(config)) {
            return entry.dataSource();
        }
        if (entry != null) {
            log.info("Settings of connection '{}' changed; new runs get a new connection pool", connectionName);
            retired.add(entry.dataSource());
        }
        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("job-" + connectionName);
        hikari.setJdbcUrl(config.jdbcUrl());
        hikari.setUsername(config.username());
        hikari.setPassword(config.password());
        hikari.setMaximumPoolSize(config.maxPoolSize());
        hikari.setMinimumIdle(0);
        hikari.setConnectionTimeout(30_000);
        // Don't fail here if the database is down: the first query fails instead, as a retryable error.
        hikari.setInitializationFailTimeout(-1);
        // Send strings untyped so the server casts them to the column's type: JSON text into jsonb,
        // ISO strings into timestamptz or uuid. Otherwise they arrive as varchar and are refused.
        hikari.addDataSourceProperty("stringtype", "unspecified");
        // Keep row values out of error messages ("Detail: Failing row contains (...)"): the messages go to
        // logs and to JOB_WRITE_LOG, which only hold record data when a job opts in (tracking.logPayloads).
        hikari.addDataSourceProperty("logServerErrorDetail", "false");
        HikariDataSource dataSource = new HikariDataSource(hikari);
        pools.put(connectionName, new Entry(config, dataSource));
        return dataSource;
    }

    @Override
    public synchronized void destroy() {
        pools.values().forEach(entry -> entry.dataSource().close());
        pools.clear();
        retired.forEach(HikariDataSource::close);
        retired.clear();
    }
}
