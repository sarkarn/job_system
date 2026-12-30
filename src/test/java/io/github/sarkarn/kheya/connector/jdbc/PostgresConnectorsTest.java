package io.github.sarkarn.kheya.connector.jdbc;

import io.github.sarkarn.kheya.connector.DestinationWriter;
import io.github.sarkarn.kheya.connector.LoadResult;
import io.github.sarkarn.kheya.connector.Page;
import io.github.sarkarn.kheya.connector.SourceReader;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.error.RetryableException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers(disabledWithoutDocker = true)
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PostgresConnectorsTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    private static final DataSourceRegistry DATA_SOURCES = new DataSourceRegistry();

    private final PostgresDestinationConnector destination = new PostgresDestinationConnector(DATA_SOURCES);
    private final PostgresSourceConnector source = new PostgresSourceConnector(DATA_SOURCES);

    @AfterAll
    static void closePools() {
        DATA_SOURCES.destroy();
    }

    private static Map<String, Object> config(String urlSuffix) {
        String url = POSTGRES.getJdbcUrl();
        if (!urlSuffix.isEmpty()) {
            url += (url.contains("?") ? "&" : "?") + urlSuffix;
        }
        return Map.of("jdbcUrl", url,
                "username", POSTGRES.getUsername(), "password", POSTGRES.getPassword());
    }

    private static Connection connect() throws Exception {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static void sql(String... statements) throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            for (String s : statements) {
                statement.execute(s);
            }
        }
    }

    private static List<String> query(String sql) throws Exception {
        List<String> rows = new ArrayList<>();
        try (Connection connection = connect(); Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                rows.add(rs.getString(1));
            }
        }
        return rows;
    }

    private static Map<String, Object> row(Object... keyValues) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            row.put((String) keyValues[i], keyValues[i + 1]);
        }
        return row;
    }

    @BeforeEach
    void schema() throws Exception {
        sql("DROP SCHEMA IF EXISTS sales CASCADE",
                "CREATE SCHEMA sales",
                "CREATE TABLE sales.customers (id BIGINT PRIMARY KEY, name TEXT NOT NULL, tags TEXT[],"
                        + " attrs JSONB, updated_at TIMESTAMPTZ, born DATE)");
    }

    private DestinationWriter writer(String mode, List<String> keys, String urlSuffix) {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("table", "sales.customers");
        options.put("mode", mode);
        if (keys != null) {
            options.put("keyColumns", keys);
        }
        return destination.open("warehouse", config(urlSuffix), destination.parseOptions(options));
    }

    @Test
    void upsert_isIdempotent_andUpdatesNonKeyColumns() throws Exception {
        DestinationWriter writer = writer("upsert", List.of("id"), "");
        OffsetDateTime at = OffsetDateTime.of(2026, 1, 2, 3, 4, 5, 0, ZoneOffset.UTC);

        writer.write(List.of(
                row("id", 1L, "name", "Ann", "attrs", Map.of("tier", "gold"), "updated_at", at),
                row("id", 2L, "name", "Bob", "attrs", null, "updated_at", "2026-01-02T03:04:05Z")));
        writer.write(List.of(
                row("id", 1L, "name", "Ann B", "attrs", Map.of("tier", "gold"), "updated_at", at),
                row("id", 2L, "name", "Bob", "attrs", null, "updated_at", at)));

        assertThat(query("SELECT id || ':' || name || ':' || coalesce(attrs->>'tier', '-') FROM sales.customers ORDER BY id"))
                .containsExactly("1:Ann B:gold", "2:Bob:-");
    }

    @Test
    void aBatchWithBadRows_isWrittenRowByRow_keepingTheGoodRows() throws Exception {
        DestinationWriter writer = writer("insert", null, "");
        writer.write(List.of(row("id", 1L, "name", "Ann")));

        LoadResult result = writer.write(List.of(
                row("id", 2L, "name", "Bob"),
                row("id", 1L, "name", "Dup"),
                row("id", 3L, "name", null),
                row("id", 4L, "name", "Di")));

        assertThat(result.loaded()).isEqualTo(2);
        assertThat(result.failures()).containsOnlyKeys(1, 2);
        assertThat(result.failures().get(1)).contains("SQLState 23505");
        assertThat(result.failures().get(2)).contains("SQLState 23502");
        assertThat(query("SELECT name FROM sales.customers ORDER BY id")).containsExactly("Ann", "Bob", "Di");
    }

    @Test
    void theSameKeyTwiceInOneUpsertBatch_isWrittenRowByRow_andTheLastValueWins() throws Exception {
        LoadResult result = writer("upsert", List.of("id"), "").write(List.of(
                row("id", 1L, "name", "Ann"),
                row("id", 2L, "name", "Bob"),
                row("id", 1L, "name", "Ann (changed)")));

        assertThat(result.loaded()).isEqualTo(3);
        assertThat(result.failures()).isEmpty();
        assertThat(query("SELECT name FROM sales.customers ORDER BY id")).containsExactly("Ann (changed)", "Bob");
    }

    @Test
    void badValues_areRowFailures_butALockTimeoutIsRetryable() throws Exception {
        LoadResult result = writer("upsert", List.of("id"), "").write(List.of(
                row("id", 1L, "name", "Ann", "updated_at", "not a time"),
                row("id", 2L, "name", "Bob", "updated_at", "2026-01-02T03:04:05Z")));
        assertThat(result.loaded()).isEqualTo(1);
        assertThat(result.failures().get(0)).contains("SQLState 22007");

        try (Connection holder = connect(); Statement statement = holder.createStatement()) {
            holder.setAutoCommit(false);
            statement.execute("SELECT * FROM sales.customers WHERE id = 2 FOR UPDATE");

            DestinationWriter impatient = writer("upsert", List.of("id"), "options=-c%20lock_timeout=200");
            assertThatThrownBy(() -> impatient.write(List.of(row("id", 2L, "name", "Bob B"))))
                    .isInstanceOf(RetryableException.class).hasMessageContaining("SQLState 55P03");
            holder.rollback();
        }
    }

    @Test
    void aMissingTable_isNotRetryable() {
        DestinationWriter writer = destination.open("warehouse", config(""),
                destination.parseOptions(Map.of("table", "sales.nope", "keyColumns", List.of("id"))));

        assertThatThrownBy(() -> writer.write(List.of(row("id", 1L))))
                .isInstanceOf(NonRetryableException.class).hasMessageContaining("SQLState 42P01");
    }

    @Test
    void source_pagesByKey_andConvertsColumnTypes() throws Exception {
        sql("INSERT INTO sales.customers (id, name, tags, attrs, updated_at, born) VALUES"
                + " (3, 'Cy', ARRAY['a', NULL], '{\"x\": 1}', '2026-01-02T03:04:05Z', '1990-05-06'),"
                + " (1, 'Ann', NULL, NULL, NULL, NULL),"
                + " (5, 'Ed', NULL, NULL, NULL, NULL),"
                + " (2, 'Bob', NULL, NULL, NULL, NULL),"
                + " (4, 'Di', NULL, NULL, NULL, NULL)");
        SourceReader reader = source.open("warehouse", config(""),
                source.parseOptions(Map.of("table", "sales.customers", "keyColumn", "id")));

        List<Object> ids = new ArrayList<>();
        List<Page> pages = new ArrayList<>();
        Object cursor = null;
        do {
            Page page = reader.read(cursor, 2);
            pages.add(page);
            page.records().forEach(r -> ids.add(r.get("id")));
            cursor = page.nextCursor();
        } while (cursor != null);

        assertThat(ids).containsExactly(1L, 2L, 3L, 4L, 5L);
        assertThat(pages).hasSize(3);
        Map<String, Object> cy = pages.get(1).records().get(0);
        assertThat(cy.get("name")).isEqualTo("Cy");
        assertThat(cy.get("tags")).isEqualTo(java.util.Arrays.asList("a", null));
        assertThat(cy.get("attrs")).isEqualTo("{\"x\": 1}");
        assertThat(cy.get("updated_at")).isEqualTo(Instant.parse("2026-01-02T03:04:05Z"));
        assertThat(cy.get("born")).isEqualTo(java.time.LocalDate.of(1990, 5, 6));
    }

    @Test
    void source_readsOnlyRowsPastTheWatermark_andPagesOnATimestampKey() throws Exception {
        sql("CREATE TABLE sales.events (at TIMESTAMPTZ PRIMARY KEY, kind TEXT)",
                "INSERT INTO sales.events VALUES ('2026-01-01T00:00:00Z', 'old'), ('2026-01-02T00:00:00Z', 'a'),"
                        + " ('2026-01-03T00:00:00Z', 'b'), ('2026-01-04T00:00:00Z', 'c')");
        Map<String, Object> options = Map.of("table", "sales.events", "keyColumn", "at");
        SourceReader reader = source.open("warehouse", config(""), source.parseOptions(options),
                new io.github.sarkarn.kheya.connector.Watermark("at", io.github.sarkarn.kheya.connector.WatermarkType.TIMESTAMP,
                        "2026-01-01T00:00:00Z"));

        Page first = reader.read(null, 2);
        Page second = reader.read(first.nextCursor(), 2);
        Page last = reader.read("2026-01-03T00:00:00Z", 2); // a cursor restored from a checkpoint is text

        assertThat(first.records()).extracting(r -> r.get("kind")).containsExactly("a", "b");
        assertThat(first.nextCursor()).isEqualTo(Instant.parse("2026-01-03T00:00:00Z"));
        assertThat(second.records()).extracting(r -> r.get("kind")).containsExactly("c");
        assertThat(second.nextCursor()).isNull();
        assertThat(last.records()).extracting(r -> r.get("kind")).containsExactly("c");
    }

    @Test
    void source_readsOnlyTheListedColumns() throws Exception {
        sql("INSERT INTO sales.customers (id, name) VALUES (1, 'Ann')");
        SourceReader reader = source.open("warehouse", config(""), source.parseOptions(
                Map.of("table", "sales.customers", "keyColumn", "id", "columns", List.of("id", "name"))));

        assertThat(reader.read(null, 10).records()).containsExactly(Map.of("id", 1L, "name", "Ann"));
    }

    @Test
    void badOptions_failWhenParsed() {
        assertThatThrownBy(() -> destination.parseOptions(Map.of("table", "t", "mode", "merge")))
                .hasMessageContaining("mode must be upsert or insert");
        assertThatThrownBy(() -> destination.parseOptions(Map.of("table", "t")))
                .hasMessageContaining("keyColumns is required");
        assertThatThrownBy(() -> source.parseOptions(Map.of("table", "t", "keyColumn", "id", "columns", List.of("name"))))
                .hasMessageContaining("columns must include keyColumn");
        assertThatThrownBy(() -> source.open("warehouse", Map.of("jdbcUrl", "jdbc:mysql://x", "username", "u", "password", "p"),
                source.parseOptions(Map.of("table", "t", "keyColumn", "id"))))
                .isInstanceOf(NonRetryableException.class).hasMessageContaining("jdbc:postgresql:");
    }
}
