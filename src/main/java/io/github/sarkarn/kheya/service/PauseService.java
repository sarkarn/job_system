package io.github.sarkarn.kheya.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Paused schedules, in table JOB_PAUSE so every node sees them at once. A paused job starts only
 * through the API: no schedule slot, catch-up or chain starts it. Pausing the scheduler pauses
 * every job. Pauses are run-time state: reloading definitions keeps them.
 */
@Service
public class PauseService {

    /** The pause key of the whole scheduler; a jobName cannot hold '*'. */
    public static final String ALL = "*";

    /**
     * One pause.
     *
     * @param jobName the paused job; null when the whole scheduler is paused
     */
    public record Pause(String jobName, String pausedBy, Instant pausedAt, String reason) {
    }

    private final JdbcTemplate jdbc;

    public PauseService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Pauses a job, or every job with {@code jobName} null.
     *
     * @return false if it was already paused; the first pause, and its reason, are kept
     */
    public boolean pause(String jobName, String pausedBy, String reason) {
        String stored = reason == null || reason.isBlank() ? null
                : reason.length() > 500 ? reason.substring(0, 500) : reason;
        return jdbc.update("INSERT INTO job_pause (pause_key, paused_by, paused_at, reason) VALUES (?, ?, ?, ?)"
                + " ON CONFLICT DO NOTHING", key(jobName), pausedBy, Timestamp.from(Instant.now()), stored) == 1;
    }

    /** @return false if it was not paused */
    public boolean resume(String jobName) {
        return jdbc.update("DELETE FROM job_pause WHERE pause_key = ?", key(jobName)) == 1;
    }

    /** Why the job may not start by itself: the scheduler's pause first, then the job's own. */
    public Optional<Pause> pauseOf(String jobName) {
        List<Pause> pauses = jdbc.query("SELECT pause_key, paused_by, paused_at, reason FROM job_pause"
                + " WHERE pause_key IN (?, ?) ORDER BY CASE WHEN pause_key = ? THEN 0 ELSE 1 END", (rs, row) ->
                pause(rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant(), rs.getString(4)),
                ALL, jobName, ALL);
        return pauses.stream().findFirst();
    }

    /** The scheduler's pause, if it is paused. */
    public Optional<Pause> schedulerPause() {
        return all().stream().filter(pause -> pause.jobName() == null).findFirst();
    }

    /** Every job's own pause, by jobName. */
    public Map<String, Pause> jobPauses() {
        return all().stream().filter(pause -> pause.jobName() != null)
                .collect(Collectors.toMap(Pause::jobName, Function.identity()));
    }

    private List<Pause> all() {
        return jdbc.query("SELECT pause_key, paused_by, paused_at, reason FROM job_pause", (rs, row) ->
                pause(rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant(), rs.getString(4)));
    }

    private static Pause pause(String key, String by, Instant at, String reason) {
        return new Pause(ALL.equals(key) ? null : key, by, at, reason);
    }

    private static String key(String jobName) {
        return jobName == null ? ALL : jobName;
    }
}
