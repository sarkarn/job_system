package io.github.sarkarn.kheya.connector.jdbc;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.sarkarn.kheya.core.JobTaskResult;
import io.github.sarkarn.kheya.core.RunContext;
import io.github.sarkarn.kheya.core.RunOptions;
import io.github.sarkarn.kheya.core.Task;
import io.github.sarkarn.kheya.core.TaskFactory;
import io.github.sarkarn.kheya.core.breaker.CircuitBreakers;
import io.github.sarkarn.kheya.core.error.InvalidRunRequestException;
import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.error.RetryableException;
import io.github.sarkarn.kheya.core.ratelimit.RateLimiter;
import io.github.sarkarn.kheya.core.ratelimit.RateLimiterRegistry;
import io.github.sarkarn.kheya.core.retry.RetryPolicy;
import io.github.sarkarn.kheya.definition.ConfigMapper;
import io.github.sarkarn.kheya.definition.ConnectionDefinition;
import io.github.sarkarn.kheya.definition.Performance;
import io.github.sarkarn.kheya.definition.SqlDefinition;
import io.github.sarkarn.kheya.secret.SecretResolver;
import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

/**
 * The task of a SQL statement job ({@code "sql"} in its definition): one statement against a
 * {@code postgres} connection, in one transaction, with the statement's timeout. Run parameters
 * named {@code :name} are passed as JDBC bind values, never written into the SQL. The run's output
 * is {@code rowsAffected}.
 *
 * <p>An error names its SQLState and error class, never the driver's message, which can quote
 * values. Connection problems, deadlocks and serialization failures are retried as the job's
 * {@code performance} says: the transaction was rolled back, so the statement runs again whole.
 * Cancelling the run cancels the statement on the server.
 */
@Slf4j
public final class SqlTaskFactory implements TaskFactory {

    /** How often a running statement looks whether its run was cancelled. */
    static final Duration CANCEL_CHECK = Duration.ofMillis(200);

    private final String jobName;
    private final ConnectionDefinition connection;
    private final SqlDefinition sql;
    private final SqlDefinition.Parsed parsed;
    private final Performance performance;
    private final SecretResolver secrets;
    private final DataSourceRegistry dataSources;
    private final RateLimiterRegistry rateLimiters;
    private final CircuitBreakers breakers;

    public SqlTaskFactory(String jobName, ConnectionDefinition connection, SqlDefinition sql, Performance performance,
                          SecretResolver secrets, DataSourceRegistry dataSources, RateLimiterRegistry rateLimiters,
                          CircuitBreakers breakers) {
        this.jobName = jobName;
        this.connection = connection;
        this.sql = sql;
        this.parsed = sql.parsed();
        this.performance = performance;
        this.secrets = secrets;
        this.dataSources = dataSources;
        this.rateLimiters = rateLimiters;
        this.breakers = breakers;
    }

    @Override
    public List<Task> createTasks() {
        return createTasks(new RunContext(null, jobName, RunOptions.NONE));
    }

    @Override
    public List<Task> createTasks(RunContext run) {
        return List.of(new StatementTask(run));
    }

    /** Parameters are the only option: no dry run, watermark, resume or replay. */
    @Override
    public void checkOptions(String jobName, RunOptions options) {
        if (!options.isDefault()) {
            throw new InvalidRunRequestException("Job '" + jobName + "' runs a SQL statement: it takes parameters,"
                    + " but no dry run, watermark, resume or replay");
        }
    }

    @Override
    public RetryPolicy retryPolicy() {
        return performance.retryPolicy();
    }

    private final class StatementTask extends Task {

        private final RunContext run;

        StatementTask(RunContext run) {
            super(null);
            this.run = run;
        }

        @Override
        public JobTaskResult execute() throws Exception {
            PostgresConnectionConfig config;
            try {
                config = ConfigMapper.convert(secrets.resolve(connection.config()), PostgresConnectionConfig.class);
            } catch (IllegalArgumentException ex) {
                throw new NonRetryableException("Connection '" + connection.name() + "': " + ex.getMessage(), ex);
            }
            DataSource dataSource = dataSources.get(connection.name(), config);
            RateLimiter limiter = performance.rateLimitPerMinute() == null ? null
                    : rateLimiters.forKey(connection.name(), performance.rateLimitPerMinute());
            CircuitBreaker breaker = breakers.forConnection(connection.name(), connection.circuitBreaker());
            if (limiter != null) {
                limiter.acquire();
            }
            long started = System.nanoTime();
            long rows = CircuitBreakers.call(breaker, () -> runStatement(dataSource));
            long millis = (System.nanoTime() - started) / 1_000_000;
            output("rowsAffected", rows);
            output("durationMs", millis);
            log.info("{}: statement on connection '{}' affected {} row(s) in {} ms", jobName, connection.name(), rows, millis);
            progress(1.0, rows + " row(s) affected");
            return new JobTaskResult();
        }

        private long runStatement(DataSource dataSource) {
            try (Connection db = dataSource.getConnection()) {
                db.setAutoCommit(false);
                try (PreparedStatement statement = db.prepareStatement(parsed.jdbc())) {
                    statement.setQueryTimeout(sql.timeoutSeconds());
                    List<String> names = parsed.names();
                    for (int i = 0; i < names.size(); i++) {
                        statement.setObject(i + 1, Sql.toJdbc(run.parameter(names.get(i))));
                    }
                    long rows = executeCancellably(statement);
                    db.commit();
                    return rows;
                } catch (SQLException | RuntimeException ex) {
                    rollback(db);
                    throw ex;
                }
            } catch (SQLException ex) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new CancellationException("The statement was cancelled with the run");
                }
                throw classify(ex);
            }
        }

        /**
         * Runs the statement and adds up the rows it affected. JDBC does not notice a thread
         * interrupt, so a watcher cancels the statement on the server when the run is cancelled.
         */
        private long executeCancellably(PreparedStatement statement) throws SQLException {
            Thread worker = Thread.currentThread();
            AtomicBoolean done = new AtomicBoolean();
            Thread watcher = Thread.ofVirtual().name("sql-cancel-watch").start(() -> {
                while (!done.get()) {
                    if (worker.isInterrupted()) {
                        try {
                            statement.cancel();
                        } catch (SQLException ignored) {
                            // the statement ended meanwhile
                        }
                        return;
                    }
                    LockSupport.parkNanos(CANCEL_CHECK.toNanos());
                }
            });
            try {
                boolean isQuery = statement.execute();
                long rows = 0;
                while (true) {
                    int count = isQuery ? -1 : statement.getUpdateCount();
                    if (!isQuery && count == -1) {
                        return rows;
                    }
                    rows += Math.max(count, 0);
                    isQuery = statement.getMoreResults();
                }
            } finally {
                done.set(true);
                LockSupport.unpark(watcher);
            }
        }

        private void rollback(Connection db) {
            try {
                db.rollback();
            } catch (SQLException ignored) {
                // the connection is broken; closing it ends the transaction
            }
        }

        /** SQLState and error class only: the driver's message can quote values. */
        private RuntimeException classify(SQLException ex) {
            String state = Sql.state(ex);
            String message = "Connection '" + connection.name() + "': the statement failed with SQLState " + state
                    + " (" + ex.getClass().getSimpleName() + ")"
                    + ("57014".equals(state) ? ": cancelled after sql.timeoutSeconds=" + sql.timeoutSeconds() : "");
            // The cause is left out too: its message would end up in logs and in the run's failure reason.
            return Sql.isRetryable(ex) ? new RetryableException(message) : new NonRetryableException(message);
        }
    }
}
