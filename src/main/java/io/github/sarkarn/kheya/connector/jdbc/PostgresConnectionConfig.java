package io.github.sarkarn.kheya.connector.jdbc;

/**
 * The {@code config} of a {@code postgres} connection.
 *
 * <pre>
 * jdbcUrl: jdbc:postgresql://host:5432/db?sslmode=require
 * username: etl_app
 * password: {secret: warehouse-pg-password}
 * maxPoolSize: 4
 * </pre>
 *
 * Tip: add {@code stringtype=unspecified} to the URL if JSON text should go into jsonb columns.
 */
record PostgresConnectionConfig(String jdbcUrl, String username, String password, Integer maxPoolSize) {

    PostgresConnectionConfig {
        if (jdbcUrl == null || !jdbcUrl.startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException("jdbcUrl is required and must start with jdbc:postgresql:");
        }
        maxPoolSize = maxPoolSize == null ? 4 : maxPoolSize;
        if (maxPoolSize < 1) {
            throw new IllegalArgumentException("maxPoolSize must be at least 1");
        }
    }

    @Override
    public String toString() {
        return "PostgresConnectionConfig[jdbcUrl=" + jdbcUrl + ", username=" + username + ", password=******]";
    }
}
