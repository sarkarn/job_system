package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.config.KheyaProperties;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import io.github.sarkarn.kheya.db.entity.JobTaskInstance;
import io.github.sarkarn.kheya.service.JobInstanceService;
import io.github.sarkarn.kheya.service.JobTaskInstanceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Closes runs that are marked RUNNING but that no application node runs any more: the node was
 * stopped or crashed while they ran, so they will never finish by themselves. A run is abandoned
 * if this node started it but no longer runs it, or if its node has not stamped its heartbeat for
 * {@code kheya.runs.heartbeat-timeout}.
 */
@Slf4j
@Component
public class AbandonedRuns {

    public static final String REASON = "The run stopped without finishing (the application was stopped or crashed)";

    private final ActiveRuns activeRuns;
    private final JobInstanceService runs;
    private final JobTaskInstanceService tasks;
    private final Duration heartbeatTimeout;

    public AbandonedRuns(ActiveRuns activeRuns, JobInstanceService runs, JobTaskInstanceService tasks,
                         KheyaProperties properties) {
        this.activeRuns = activeRuns;
        this.runs = runs;
        this.tasks = tasks;
        this.heartbeatTimeout = properties.runs().heartbeatTimeout();
    }

    /**
     * Whether the run is marked RUNNING and this node is not running it: it may be abandoned, or
     * may be running on another node; {@link #close} tells which. A run is in {@link ActiveRuns}
     * before its row commits and until its end commits, so a RUNNING row of this node read before
     * this check is either active or abandoned.
     */
    public boolean mayBeAbandoned(JobInstance run) {
        return run.getStatus() == RunStatus.RUNNING && !activeRuns.contains(run.getId());
    }

    /**
     * Marks the run, and its running tasks, FAILED and releases its job if it is abandoned.
     * Changes nothing if the run ended in the meantime or is alive on another node.
     *
     * @return whether the run was closed
     */
    public boolean close(JobInstance run) {
        if (activeRuns.contains(run.getId())
                || !runs.failIfAbandoned(run.getId(), REASON, activeRuns.nodeId(), heartbeatTimeout)) {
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
        log.warn("Run {} of job '{}' (node {}) was abandoned; marked FAILED", run.getId(), run.getJobName(), run.getNodeId());
        return true;
    }
}
