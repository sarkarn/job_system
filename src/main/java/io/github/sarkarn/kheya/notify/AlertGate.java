package io.github.sarkarn.kheya.notify;

import io.github.sarkarn.kheya.core.NotificationSettings;
import io.github.sarkarn.kheya.core.RunStatus;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Decides, once per finished run, whether a FAILED or PARTIAL run sends its alert
 * ({@code notification.alertAfter}, {@code quietFor}) and whether a SUCCEEDED run sends RECOVERED.
 * The time of each job's last alert, and whether it is still open, are kept in JOB_ALERT, so every
 * node agrees. A job runs once at a time, so its runs' ends are decided one after the other.
 */
@Slf4j
@Component
public class AlertGate {

    /**
     * What a finished run sends.
     *
     * @param alert     a FAILED or PARTIAL run's message is sent
     * @param recovered the run succeeded after an alert: RECOVERED is sent
     */
    public record Decision(boolean alert, boolean recovered) {

        static final Decision NONE = new Decision(false, false);
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;

    @Autowired
    public AlertGate(JdbcTemplate jdbc) {
        this(jdbc, Clock.systemUTC());
    }

    AlertGate(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Decides for a run that has ended and been saved. Dry runs send nothing; a replay's failure is
     * sent as without thresholds and changes nothing here, since replays are not the job's runs.
     */
    public Decision decide(String jobName, NotificationSettings settings, JobInstance run) {
        if (settings == null || run.isDryRun()) {
            return Decision.NONE;
        }
        RunStatus status = run.getStatus();
        boolean failure = status == RunStatus.FAILED || status == RunStatus.PARTIAL;
        if (run.getReplayOfId() != null) {
            return new Decision(failure, false);
        }
        try {
            if (failure) {
                // A status no channel takes sends nothing, so it must not start the quiet time either.
                return settings.sendsSomewhere(status.name()) ? new Decision(alert(jobName, settings), false)
                        : Decision.NONE;
            }
            if (status == RunStatus.SUCCEEDED) {
                return new Decision(false, recover(jobName));
            }
            return Decision.NONE;
        } catch (RuntimeException ex) {
            // Better a message too many than a failure nobody hears about.
            log.warn("Could not check the alert state of job '{}': {}", jobName, ex.toString());
            return new Decision(failure, false);
        }
    }

    private boolean alert(String jobName, NotificationSettings settings) {
        int streak = failureStreak(jobName, settings.alertAfter());
        if (streak < settings.alertAfter()) {
            log.info("Job '{}' failed {} time(s) in a row; it alerts after {}", jobName, streak, settings.alertAfter());
            return false;
        }
        Instant now = clock.instant();
        Duration quiet = settings.quiet();
        Instant lastSent = lastSent(jobName);
        if (quiet != null && lastSent != null && lastSent.plus(quiet).isAfter(now)) {
            log.info("Job '{}' failed again; no alert until {} (quietFor {})", jobName, lastSent.plus(quiet),
                    settings.quietFor());
            return false;
        }
        Timestamp at = Timestamp.from(now);
        if (jdbc.update("UPDATE job_alert SET last_sent_at = ?, alert_open = TRUE WHERE job_name = ?", at, jobName) == 0) {
            jdbc.update("INSERT INTO job_alert (job_name, last_sent_at, alert_open) VALUES (?, ?, TRUE)"
                    + " ON CONFLICT DO NOTHING", jobName, at);
        }
        return true;
    }

    private boolean recover(String jobName) {
        return jdbc.update("UPDATE job_alert SET alert_open = FALSE WHERE job_name = ? AND alert_open = TRUE", jobName) > 0;
    }

    /** How many of the job's latest finished runs, up to {@code limit}, ended FAILED or PARTIAL in a row. */
    private int failureStreak(String jobName, int limit) {
        List<String> statuses = jdbc.queryForList("SELECT status FROM job_instance WHERE job_name = ?"
                        + " AND dry_run = FALSE AND replay_of_id IS NULL AND status IN ('SUCCEEDED', 'PARTIAL', 'FAILED')"
                        + " ORDER BY id DESC LIMIT ?", String.class, jobName, limit);
        int streak = 0;
        for (String status : statuses) {
            if ("SUCCEEDED".equals(status)) {
                break;
            }
            streak++;
        }
        return streak;
    }

    private Instant lastSent(String jobName) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT last_sent_at FROM job_alert WHERE job_name = ?", jobName);
        if (rows.isEmpty()) {
            return null;
        }
        Object value = rows.getFirst().get("last_sent_at");
        return switch (value) {
            case Timestamp timestamp -> timestamp.toInstant();
            case java.time.OffsetDateTime offset -> offset.toInstant();
            case Instant instant -> instant;
            case null, default -> null;
        };
    }
}
