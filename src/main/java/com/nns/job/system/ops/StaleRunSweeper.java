package com.nns.job.system.ops;

import com.nns.job.system.config.JobSystemProperties;
import com.nns.job.system.core.AbandonedRuns;
import com.nns.job.system.core.ActiveRuns;
import com.nns.job.system.core.RunControl;
import com.nns.job.system.core.RunStatus;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.service.JobInstanceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Watchdog for runs, at startup and then every {@code job-system.runs.sweep-interval}:
 * <ul>
 *   <li>runs marked RUNNING that nothing here runs (the application stopped or crashed) are marked
 *       FAILED and their jobs released, so the jobs can run again and the runs can be resumed;</li>
 *   <li>runs going for longer than {@code job-system.runs.max-duration} are cancelled;</li>
 *   <li>job claims left by runs that are no longer RUNNING are released.</li>
 * </ul>
 * Assumes one application node: on several nodes, each would see the others' runs as abandoned.
 */
@Slf4j
@Component
public class StaleRunSweeper {

    private final JobInstanceService runs;
    private final ActiveRuns activeRuns;
    private final AbandonedRuns abandonedRuns;
    private final TaskScheduler scheduler;
    private final JobSystemProperties.RunSettings settings;

    public StaleRunSweeper(JobInstanceService runs, ActiveRuns activeRuns, AbandonedRuns abandonedRuns,
                           TaskScheduler scheduler, JobSystemProperties properties) {
        this.runs = runs;
        this.activeRuns = activeRuns;
        this.abandonedRuns = abandonedRuns;
        this.scheduler = scheduler;
        this.settings = properties.runs();
    }

    @EventListener(ApplicationReadyEvent.class)
    void startSweeping() {
        scheduler.scheduleWithFixedDelay(this::sweepSafely, settings.sweepInterval());
    }

    private void sweepSafely() {
        try {
            sweep();
        } catch (RuntimeException ex) {
            log.error("Stale run sweep failed", ex);
        }
    }

    /** One sweep. @return how many runs it closed or cancelled */
    public int sweep() {
        int handled = 0;
        for (JobInstance run : runs.findByStatus(RunStatus.RUNNING)) {
            if (abandonedRuns.isAbandoned(run) && abandonedRuns.close(run)) {
                handled++;
            }
        }
        Instant now = Instant.now();
        Duration max = settings.maxDuration();
        for (RunControl run : activeRuns.all()) {
            if (Duration.between(run.startedAt(), now).compareTo(max) > 0
                    && run.cancel("It ran longer than job-system.runs.max-duration (" + max + ")")) {
                log.warn("Run {} of job '{}' ran longer than {}; cancelled", run.runId(), run.jobCode(), max);
                handled++;
            }
        }
        int released = runs.releaseOrphanClaims();
        if (released > 0) {
            log.warn("Released {} job claim(s) held by runs that had ended", released);
        }
        return handled;
    }
}
