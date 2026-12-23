package com.nns.job.system.core;

import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.db.entity.JobTaskInstance;
import com.nns.job.system.service.JobInstanceService;
import com.nns.job.system.service.JobTaskInstanceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Closes runs that are marked RUNNING but are not running in this application: the application
 * was stopped or crashed while they ran. This deployment runs on one node, so such a run will
 * never finish by itself.
 */
@Slf4j
@Component
public class AbandonedRuns {

    public static final String REASON = "The run stopped without finishing (the application was stopped or crashed)";

    private final ActiveRuns activeRuns;
    private final JobInstanceService runs;
    private final JobTaskInstanceService tasks;

    public AbandonedRuns(ActiveRuns activeRuns, JobInstanceService runs, JobTaskInstanceService tasks) {
        this.activeRuns = activeRuns;
        this.runs = runs;
        this.tasks = tasks;
    }

    /**
     * Whether the run is marked RUNNING but nothing in this application is running it. A run is
     * in {@link ActiveRuns} before its row commits and until its end commits, so a RUNNING row read
     * before this check is either active or abandoned.
     */
    public boolean isAbandoned(JobInstance run) {
        return run.getStatus() == RunStatus.RUNNING && !activeRuns.contains(run.getId());
    }

    /**
     * Marks an abandoned run, and its running tasks, FAILED and releases its job. Changes nothing
     * if the run ended in the meantime.
     *
     * @return whether the run was closed
     */
    public boolean close(JobInstance run) {
        if (!runs.failIfRunning(run.getId(), REASON)) {
            return false;
        }
        Instant now = Instant.now();
        for (JobTaskInstance task : tasks.findByJobInstanceId(run.getId())) {
            if (task.getStatus() == RunStatus.RUNNING) {
                task.setStatus(RunStatus.FAILED);
                task.setFailureReason(REASON);
                task.setEndTime(now);
                task.setLastModifiedDateTime(now);
                tasks.updateJobTaskInstance(task);
            }
        }
        run.setStatus(RunStatus.FAILED);
        run.setFailureReason(REASON);
        log.warn("Run {} (job id {}) was abandoned; marked FAILED", run.getId(), run.getJobId());
        return true;
    }
}
