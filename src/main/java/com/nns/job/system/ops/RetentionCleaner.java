package com.nns.job.system.ops;

import com.nns.job.system.config.JobSystemProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * Deletes finished runs older than {@code job-system.retention.keep}, with their task instances
 * and write log, on the {@code job-system.retention.cron} schedule (UTC). Always kept, however old:
 * <ul>
 *   <li>runs still RUNNING or QUEUED;</li>
 *   <li>each job's latest run, and its latest run that is not a dry run (what resume and the API look at);</li>
 *   <li>each job's latest run that set a watermark (where its next incremental run starts).</li>
 * </ul>
 * A newer run that was resumed from a deleted run keeps its row; its link is cleared. Stored
 * definitions that no run uses any more are deleted too.
 */
@Slf4j
@Component
public class RetentionCleaner {

    private static final int CHUNK = 500;

    private static final String CANDIDATES = """
            SELECT ji.id FROM job_instance ji
             WHERE ji.status NOT IN ('RUNNING', 'QUEUED')
               AND COALESCE(ji.end_time, ji.start_time) < :cutoff
               AND ji.id NOT IN (SELECT MAX(id) FROM job_instance GROUP BY job_name)
               AND ji.id NOT IN (SELECT MAX(id) FROM job_instance WHERE dry_run = FALSE GROUP BY job_name)
               AND ji.id NOT IN (SELECT MAX(id) FROM job_instance
                                  WHERE dry_run = FALSE AND new_watermark IS NOT NULL GROUP BY job_name)
               AND NOT EXISTS (SELECT 1 FROM job_lock l WHERE l.run_id = ji.id)
             ORDER BY ji.id
             LIMIT :limit
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final TaskScheduler scheduler;
    private final JobSystemProperties.Retention settings;
    private final ClusterLocks locks;

    public RetentionCleaner(NamedParameterJdbcTemplate jdbc, TransactionTemplate transactions,
                            TaskScheduler scheduler, JobSystemProperties properties, ClusterLocks locks) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.scheduler = scheduler;
        this.settings = properties.retention();
        this.locks = locks;
    }

    @EventListener(ApplicationReadyEvent.class)
    void schedule() {
        if ("-".equals(settings.cron())) {
            log.info("Retention clean-up is off (job-system.retention.cron=-)");
            return;
        }
        scheduler.schedule(() -> {
            try {
                // One node cleans up; the lock outlives the work a little, so a node a few seconds behind skips it.
                locks.runExclusively("retention", java.time.Duration.ofHours(1), java.time.Duration.ofMinutes(1),
                        () -> {
                            deleteOlderThan(Instant.now().minus(settings.keep()));
                            deleteAuditOlderThan(Instant.now().minus(settings.auditKeep()));
                        });
            } catch (RuntimeException ex) {
                log.error("Retention clean-up failed", ex);
            }
        }, new CronTrigger(settings.cron(), ZoneOffset.UTC));
    }

    /** Deletes the finished runs that ended before {@code cutoff}, except those always kept. @return how many */
    public int deleteOlderThan(Instant cutoff) {
        int deleted = 0;
        while (true) {
            List<Long> ids = jdbc.queryForList(CANDIDATES,
                    Map.of("cutoff", Timestamp.from(cutoff), "limit", CHUNK), Long.class);
            if (ids.isEmpty()) {
                break;
            }
            transactions.executeWithoutResult(status -> delete(ids));
            deleted += ids.size();
            if (ids.size() < CHUNK) {
                break;
            }
        }
        if (deleted > 0) {
            jdbc.update("DELETE FROM job_definition d WHERE NOT EXISTS"
                    + " (SELECT 1 FROM job_instance ji WHERE ji.definition_hash = d.hash)", Map.of());
            log.info("Retention: deleted {} run(s) that ended before {}", deleted, cutoff);
        }
        return deleted;
    }

    /** Deletes the audit entries made before {@code cutoff}. @return how many */
    public int deleteAuditOlderThan(Instant cutoff) {
        int deleted = jdbc.update("DELETE FROM job_audit WHERE audited_at < :cutoff",
                new MapSqlParameterSource("cutoff", java.sql.Timestamp.from(cutoff)));
        if (deleted > 0) {
            log.info("Retention: deleted {} audit entr{} made before {}", deleted, deleted == 1 ? "y" : "ies", cutoff);
        }
        return deleted;
    }

    private void delete(List<Long> ids) {
        MapSqlParameterSource params = new MapSqlParameterSource("ids", ids);
        jdbc.update("DELETE FROM job_write_log WHERE job_instance_id IN (:ids)", params);
        jdbc.update("DELETE FROM job_run_log WHERE job_instance_id IN (:ids)", params);
        jdbc.update("DELETE FROM job_task_instance WHERE job_instance_id IN (:ids)", params);
        jdbc.update("UPDATE job_instance SET resumed_from_id = NULL WHERE resumed_from_id IN (:ids)", params);
        jdbc.update("UPDATE job_instance SET replay_of_id = NULL WHERE replay_of_id IN (:ids)", params);
        jdbc.update("DELETE FROM job_instance WHERE id IN (:ids)", params);
    }
}
