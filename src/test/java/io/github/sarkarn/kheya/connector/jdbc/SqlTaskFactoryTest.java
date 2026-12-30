package io.github.sarkarn.kheya.connector.jdbc;

import io.github.sarkarn.kheya.core.RunContext;
import io.github.sarkarn.kheya.core.RunOptions;
import io.github.sarkarn.kheya.core.RunOutputs;
import io.github.sarkarn.kheya.core.Task;
import io.github.sarkarn.kheya.core.breaker.CircuitBreakers;
import io.github.sarkarn.kheya.core.error.InvalidRunRequestException;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.ratelimit.RateLimiterRegistry;
import io.github.sarkarn.kheya.definition.ConnectionDefinition;
import io.github.sarkarn.kheya.definition.Performance;
import io.github.sarkarn.kheya.definition.SqlDefinition;
import io.github.sarkarn.kheya.secret.SecretResolver;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** SQL statement jobs (9.2) against a real PostgreSQL. */
@Testcontainers(disabledWithoutDocker = true)
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SqlTaskFactoryTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    private static final DataSourceRegistry DATA_SOURCES = new DataSourceRegistry();

    @BeforeAll
    static void schema() throws Exception {
        sql("CREATE TABLE sales (day date, amount int)",
                "CREATE TABLE marts (day date PRIMARY KEY, total int)",
                "CREATE TABLE notes (note text PRIMARY KEY)",
                "INSERT INTO sales VALUES ('2026-01-30', 5), ('2026-01-31', 7), ('2026-02-01', 9)",
                "CREATE PROCEDURE refresh_marts(as_of date) LANGUAGE sql AS $$"
                        + " DELETE FROM marts WHERE day <= as_of;"
                        + " INSERT INTO marts SELECT day, sum(amount) FROM sales WHERE day <= as_of GROUP BY day $$");
    }

    @AfterAll
    static void closePools() {
        DATA_SOURCES.destroy();
    }

    private static void sql(String... statements) throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            for (String s : statements) {
                statement.execute(s);
            }
        }
    }

    private static Connection connect() throws Exception {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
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

    private static SqlTaskFactory factory(String statement) {
        ConnectionDefinition warehouse = new ConnectionDefinition("warehouse", "postgres", null,
                Map.of("jdbcUrl", POSTGRES.getJdbcUrl(), "username", POSTGRES.getUsername(),
                        "password", Map.of("secret", "warehouse-password")));
        MockEnvironment environment = new MockEnvironment().withProperty("secret.warehouse-password", POSTGRES.getPassword());
        return new SqlTaskFactory("refresh", warehouse, new SqlDefinition("warehouse", statement, 30),
                Performance.defaults(), new SecretResolver(environment), DATA_SOURCES, new RateLimiterRegistry(),
                CircuitBreakers.disabled());
    }

    /** Runs the job's task as a run would, and returns its outputs. */
    private static Map<String, Object> run(String statement, Map<String, Object> parameters) throws Exception {
        RunOutputs outputs = new RunOutputs();
        RunContext run = new RunContext(1L, "refresh", RunOptions.parameters(parameters), null, outputs);
        Task task = factory(statement).createTasks(run).getFirst();
        task.setRunOutputs(outputs);
        task.execute();
        return outputs.values();
    }

    @Test
    void aProcedure_isCalledWithItsParameterAsABindValue() throws Exception {
        Map<String, Object> outputs = run("CALL refresh_marts(:asOf::date)", Map.of("asOf", "2026-01-31"));

        assertThat(query("SELECT day || '=' || total FROM marts ORDER BY day"))
                .containsExactly("2026-01-30=5", "2026-01-31=7");
        assertThat(outputs).containsKeys("rowsAffected", "durationMs");
    }

    @Test
    void aStatement_recordsTheRowsAffected_andAValueNeverBecomesSql() throws Exception {
        assertThat(run("UPDATE sales SET amount = amount + 1 WHERE day >= :from", Map.of("from", "2026-01-31")))
                .containsEntry("rowsAffected", 2L);

        String hostile = "x'); DROP TABLE sales; --";
        assertThat(run("INSERT INTO notes VALUES (:note)", Map.of("note", hostile))).containsEntry("rowsAffected", 1L);
        assertThat(query("SELECT note FROM notes WHERE note LIKE 'x%'")).containsExactly(hostile);
        assertThat(query("SELECT count(*) FROM sales")).containsExactly("3");
    }

    @Test
    void anError_namesItsSqlStateAndClass_notTheDriverMessage_andRollsBack() throws Exception {
        sql("INSERT INTO notes VALUES ('taken-s3cret')");

        assertThatThrownBy(() -> run("INSERT INTO notes VALUES ('fresh'), (:note)", Map.of("note", "taken-s3cret")))
                .isInstanceOf(NonRetryableException.class)
                .hasMessageContaining("SQLState 23505").hasMessageContaining("PSQLException")
                .hasMessageNotContaining("s3cret").hasMessageNotContaining("duplicate key")
                .hasNoCause();
        assertThat(query("SELECT count(*) FROM notes WHERE note = 'fresh'")).as("rolled back").containsExactly("0");
    }

    @Test
    void onlyParameters_areAccepted_noDryRunOrResume() {
        assertThatThrownBy(() -> factory("SELECT 1").checkOptions("refresh", new RunOptions(true, null, null)))
                .isInstanceOf(InvalidRunRequestException.class).hasMessageContaining("runs a SQL statement");
    }

    @Test
    void cancellingTheRun_cancelsTheStatementInTheDatabase() throws Exception {
        java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                run("SELECT pg_sleep(60)", Map.of());
            } catch (Throwable ex) {
                failure.set(ex);
            }
        });
        long started = System.nanoTime();
        worker.start();
        // Wait until the statement is running in the database, then cancel the run's thread.
        while (query("SELECT count(*) FROM pg_stat_activity WHERE query = 'SELECT pg_sleep(60)' AND state = 'active'")
                .equals(List.of("0"))) {
            Thread.onSpinWait();
        }
        worker.interrupt();
        worker.join(java.time.Duration.ofSeconds(15));

        assertThat(worker.isAlive()).isFalse();
        assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofSeconds(30));
        assertThat(failure.get()).isInstanceOf(java.util.concurrent.CancellationException.class);
        assertThat(query("SELECT count(*) FROM pg_stat_activity WHERE query = 'SELECT pg_sleep(60)' AND state = 'active'"))
                .containsExactly("0");
    }
}
