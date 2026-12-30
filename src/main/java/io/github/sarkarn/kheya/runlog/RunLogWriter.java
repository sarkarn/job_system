package io.github.sarkarn.kheya.runlog;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import io.github.sarkarn.kheya.config.KheyaProperties;
import io.github.sarkarn.kheya.core.JobExecutor;
import io.github.sarkarn.kheya.core.JobFactory;
import io.github.sarkarn.kheya.core.RunListener;
import io.github.sarkarn.kheya.core.TaskFactory;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import io.github.sarkarn.kheya.pipeline.GenericHandler;
import io.github.sarkarn.kheya.pipeline.RecordHook;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

/**
 * Keeps each run's log lines in JOB_RUN_LOG (see {@link RunLogAppender}) and reads them back.
 * Lines are written in batches on a thread of its own, which has no run in its MDC, so what it
 * logs itself is never kept.
 */
@Slf4j
@Component
public class RunLogWriter implements RunListener {

    private static final int QUEUE_CAPACITY = 20_000;
    private static final int BATCH = 500;
    private static final Duration FLUSH_WAIT = Duration.ofMillis(200);

    private final JdbcTemplate jdbc;
    private final KheyaProperties.RunLog settings;
    private final ApplicationContext context;
    private volatile RunLogAppender appender;
    private volatile Thread thread;
    private volatile boolean stopping;

    public RunLogWriter(JdbcTemplate jdbc, KheyaProperties properties, ApplicationContext context) {
        this.jdbc = jdbc;
        this.settings = properties.runLog();
        this.context = context;
    }

    @EventListener(ApplicationReadyEvent.class)
    synchronized void start() {
        if (!settings.enabled() || appender != null) {
            return;
        }
        TreeSet<String> loggers = new TreeSet<>(settings.loggers());
        for (Class<?> type : List.of(TaskFactory.class, GenericHandler.class, RecordHook.class)) {
            for (Object bean : context.getBeansOfType(type).values()) {
                loggers.add(org.springframework.util.ClassUtils.getUserClass(bean).getPackageName());
            }
        }
        if (!(LoggerFactory.getILoggerFactory() instanceof LoggerContext logback)) {
            log.warn("Run logs are off: the logging back end is not Logback");
            return;
        }
        RunLogAppender created = new RunLogAppender(JobExecutor.MDC_RUN, List.copyOf(loggers), settings.maxLines(),
                QUEUE_CAPACITY);
        created.setContext(logback);
        created.start();
        logback.getLogger(Logger.ROOT_LOGGER_NAME).addAppender(created);
        appender = created;
        thread = Thread.ofPlatform().daemon().name("run-log-writer").start(this::drain);
        log.info("Keeping run logs from loggers {} (at most {} lines a run)", loggers, settings.maxLines());
    }

    @PreDestroy
    synchronized void stop() throws InterruptedException {
        RunLogAppender current = appender;
        if (current == null) {
            return;
        }
        ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger(Logger.ROOT_LOGGER_NAME).detachAppender(current);
        current.stop();
        stopping = true;
        thread.join(TimeUnit.SECONDS.toMillis(10));
        appender = null;
    }

    /** Lines taken off the queue (written, failed or lost); compared with what was offered by {@link #flush}. */
    private long processed;

    @Override
    public void runStarted(JobFactory job, JobInstance run) {
        RunLogAppender current = appender;
        if (current != null && run.getId() != null) {
            current.begin(run.getId());
        }
    }

    @Override
    public void runFinished(JobFactory job, JobInstance run) {
        RunLogAppender current = appender;
        if (current != null && run.getId() != null) {
            current.finish(run.getId());
        }
    }

    /** Writes queued lines until stopped and the queue is empty. */
    private void drain() {
        List<RunLogAppender.Entry> batch = new ArrayList<>(BATCH);
        while (true) {
            RunLogAppender current = appender;
            if (current == null) {
                return;
            }
            try {
                RunLogAppender.Entry first = current.queue().poll(FLUSH_WAIT.toMillis(), TimeUnit.MILLISECONDS);
                if (first == null) {
                    if (stopping) {
                        return;
                    }
                    continue;
                }
                batch.add(first);
                current.queue().drainTo(batch, BATCH - 1);
                write(batch);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException ex) {
                log.warn("Could not write {} run log line(s): {}", batch.size(), ex.toString());
            } finally {
                synchronized (this) {
                    processed += batch.size();
                }
                batch.clear();
            }
            int lost = current.takeLost();
            synchronized (this) {
                processed += lost;
                notifyAll();
            }
            if (lost > 0) {
                log.warn("{} run log line(s) were dropped: they came faster than they could be written", lost);
            }
        }
    }

    private void write(List<RunLogAppender.Entry> batch) {
        // A line whose run is gone (retention) or never committed is dropped with its batch's failure.
        jdbc.batchUpdate("INSERT INTO job_run_log (job_instance_id, seq, logged_at, level, logger, message)"
                        + " VALUES (?, ?, ?, ?, ?, ?)", batch, batch.size(), (statement, entry) -> {
            statement.setLong(1, entry.runId());
            statement.setInt(2, entry.line().seq());
            statement.setTimestamp(3, Timestamp.from(entry.line().loggedAt()));
            statement.setString(4, entry.line().level());
            statement.setString(5, entry.line().logger().length() > 255
                    ? entry.line().logger().substring(0, 255) : entry.line().logger());
            statement.setString(6, entry.line().message());
        });
    }

    /** The run's lines after {@code after}, in order, at most {@code limit}. */
    public List<RunLogLine> read(long runId, int after, int limit) {
        return jdbc.query("SELECT seq, logged_at, level, logger, message FROM job_run_log"
                        + " WHERE job_instance_id = ? AND seq > ? ORDER BY seq LIMIT ?",
                (rs, row) -> new RunLogLine(rs.getInt(1), rs.getTimestamp(2).toInstant(), rs.getString(3),
                        rs.getString(4), rs.getString(5)), runId, after, limit);
    }

    /** Waits (at most {@code timeout}) until every line logged so far is written. */
    public boolean flush(Duration timeout) throws InterruptedException {
        RunLogAppender current = appender;
        if (current == null) {
            return true;
        }
        long target = current.offered();
        long deadline = System.nanoTime() + timeout.toNanos();
        synchronized (this) {
            while (processed < target) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
        }
        return true;
    }
}
