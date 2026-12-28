package com.nns.job.system.service;

import com.nns.job.system.core.RunStatus;
import com.nns.job.system.core.error.JobAlreadyRunningException;
import com.nns.job.system.db.entity.JobInstance;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongConsumer;

public interface JobInstanceService {

    /**
     * Saves a new run and claims its job, in one transaction: at most one run per job is active.
     *
     * @param onCreated called with the run's id before the transaction commits
     * @throws JobAlreadyRunningException if another run holds the job; nothing is saved then
     */
    JobInstance startRun(JobInstance run, String jobName, LongConsumer onCreated);

    /** Saves the run's end and releases its job, in one transaction. */
    JobInstance finishRun(JobInstance run);

    JobInstance updateJobInstance(JobInstance jobInstance);

    Optional<JobInstance> findById(Long id);

    /** The job's most recent run, dry runs left out. */
    Optional<JobInstance> findLatestRun(String jobName);

    /** The job's most recent runs, newest first, dry runs included. */
    List<JobInstance> recentRuns(String jobName, int limit);

    List<JobInstance> findByStatus(RunStatus status);

    /** Where the job's next incremental run starts: the watermark of its latest SUCCEEDED or PARTIAL run. */
    Optional<String> lastWatermark(String jobName);

    /** The run that holds the job (JOB_LOCK), if any. */
    Optional<Long> runningRunId(String jobName);

    /**
     * Marks the run FAILED with this reason and releases its job, but only if it is RUNNING and
     * no live node runs it: it was started by {@code thisNode} (which no longer runs it), or its
     * node has not stamped it for {@code heartbeatTimeout} of database time.
     *
     * @return false if the run had ended, or is still alive on another node
     */
    boolean failIfAbandoned(Long runId, String reason, String thisNode, Duration heartbeatTimeout);

    /** Stamps these runs, those still RUNNING, as alive now (database time). */
    void heartbeat(Collection<Long> runIds);

    /** The cancel requests left for these runs by other nodes: run id to reason. */
    Map<Long, String> cancelRequests(Collection<Long> runIds);

    /**
     * Leaves a cancel request for a run that another node runs; that node picks it up with its
     * next heartbeat.
     *
     * @return false if the run is not RUNNING
     */
    boolean requestCancel(Long runId, String reason);

    /** Releases claims held by runs that are not RUNNING. @return how many were released */
    int releaseOrphanClaims();

    /** Clears the job's claim if {@code runId} holds it. */
    void releaseJob(String jobName, Long runId);
}
