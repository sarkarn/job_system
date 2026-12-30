package io.github.sarkarn.kheya.ops;

import io.github.sarkarn.kheya.config.KheyaProperties;
import io.github.sarkarn.kheya.core.AbandonedRuns;
import io.github.sarkarn.kheya.core.ActiveRuns;
import io.github.sarkarn.kheya.core.JobRunner;
import io.github.sarkarn.kheya.core.RunControl;
import io.github.sarkarn.kheya.core.RunStatus;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import io.github.sarkarn.kheya.service.JobInstanceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Watchdog for runs, at startup and then every {@code kheya.runs.sweep-interval}:
 * <ul>
 *   <li>runs marked RUNNING that no node runs any more (see {@link AbandonedRuns}) are marked
 *       FAILED and their jobs released, so the jobs can run again and the runs can be resumed;</li>
 *   <li>this node's runs going for longer than their job's {@code timeoutMinutes}, or
 *       {@code kheya.runs.max-duration}, are cancelled;</li>
 *   <li>job claims left by runs that are neither RUNNING nor QUEUED are released;</li>
 *   <li>QUEUED runs that were handed their job but not started (the node that handed it on
 *       stopped, or the job was released by closing an abandoned run) are started here.</li>
 * </ul>
 * With several nodes, one node at a time does the first and last (a cluster lock); each node
 * watches its own runs' duration.
 */
@Slf4j
@Component
public class StaleRunSweeper {

    private final JobInstanceService runs;
    private final ActiveRuns activeRuns;
    private final AbandonedRuns abandonedRuns;
    private final TaskScheduler scheduler;
    private final KheyaProperties.RunSettings settings;
    private final ClusterLocks locks;
    private final ObjectProvider<JobRunner> runner;

    public StaleRunSweeper(JobInstanceService runs, ActiveRuns activeRuns, AbandonedRuns abandonedRuns,
                           TaskScheduler scheduler, KheyaProperties properties, ClusterLocks locks,
                           ObjectProvider<JobRunner> runner) {
        this.runner = runner;
        this.runs = runs;
        this.activeRuns = activeRuns;
        this.abandonedRuns = abandonedRuns;
        this.scheduler = scheduler;
        this.settings = properties.runs();
        this.locks = locks;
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
        int[] handled = {0};
        locks.runExclusively("stale-run-sweep", Duration.ofMinutes(5), Duration.ZERO, () -> {
            for (JobInstance run : runs.findByStatus(RunStatus.RUNNING)) {
                if (abandonedRuns.mayBeAbandoned(run) && abandonedRuns.close(run)) {
                    handled[0]++;
                }
            }
            int released = runs.releaseOrphanClaims();
            if (released > 0) {
                log.warn("Released {} job claim(s) held by runs that had ended", released);
            }
            JobRunner jobRunner = runner.getIfAvailable();
            if (jobRunner != null) {
                int placed = runs.fillGroupPlaces(jobRunner.groupCaps()).size();
                if (placed > 0) {
                    log.info("Gave {} free group place(s) to queued runs", placed);
                }
                for (Long queued : runs.queuedClaimHolders()) {
                    log.info("Starting queued run {}, which holds its job but had not started", queued);
                    jobRunner.startQueued(queued);
                    handled[0]++;
                }
            }
        });
        // Not under the lock: each node completes the waits for the runs it queued.
        JobRunner jobRunner = runner.getIfAvailable();
        if (jobRunner != null) {
            jobRunner.settleQueuedCompletions();
        }
        return handled[0] + cancelOverdue();
    }

    private int cancelOverdue() {
        int handled = 0;
        Instant now = Instant.now();
        for (RunControl run : activeRuns.all()) {
            Duration max = run.timeout() != null ? run.timeout() : settings.maxDuration();
            String limit = run.timeout() != null ? "its job's timeoutMinutes (" + run.timeout().toMinutes() + ")"
                    : "kheya.runs.max-duration (" + max + ")";
            if (Duration.between(run.startedAt(), now).compareTo(max) > 0
                    && run.cancel("It ran longer than " + limit)) {
                log.warn("Run {} of job '{}' ran longer than {}; cancelled", run.runId(), run.jobName(), max);
                handled++;
            }
        }
        return handled;
    }
}
