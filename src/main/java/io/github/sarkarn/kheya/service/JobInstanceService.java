package io.github.sarkarn.kheya.service;

import io.github.sarkarn.kheya.core.RunStatus;
import io.github.sarkarn.kheya.core.error.JobAlreadyRunningException;
import io.github.sarkarn.kheya.db.entity.JobInstance;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongConsumer;

public interface JobInstanceService {

    /** A QUEUED run that was ended without running, and the queued run its job was handed to, if any. */
    record QueuedEnd(boolean ended, Long nextRunId) {
    }

    /**
     * Saves a new run and claims its job, in one transaction: at most one run per job is active,
     * and at most {@code groupCap} jobs of the run's group ({@link JobInstance#getGroupName()}).
     * If the job is held, or its group full, and {@code queueCapacity} is above zero, the run is
     * saved QUEUED instead, unless that many runs are queued already.
     *
     * @param groupCap  the group's maxConcurrent; 0 for no limit
     * @param onCreated called with the run's id before the transaction commits, if the run started
     * @return true if the run started, false if it was queued
     * @throws JobAlreadyRunningException if another run holds the job and the run cannot queue; nothing is saved then
     * @throws io.github.sarkarn.kheya.core.error.GroupBusyException if the group is full and the run cannot queue
     */
    boolean startRun(JobInstance run, int queueCapacity, int groupCap, LongConsumer onCreated);

    default boolean startRun(JobInstance run, int queueCapacity, LongConsumer onCreated) {
        return startRun(run, queueCapacity, 0, onCreated);
    }

    /**
     * Brings the groups' limits up to date, then gives free places to the oldest runs queued for
     * them (after a crash, or a raised or removed maxConcurrent).
     *
     * @param caps each capped group's maxConcurrent, as the definitions now say; a group not in it has no limit
     * @return the runs that now hold their job, for the caller to start
     */
    List<Long> fillGroupPlaces(Map<String, Integer> caps);

    /**
     * Saves the run's end and releases its job, in one transaction. If runs are queued for the
     * job, the oldest gets the job's claim in the same transaction.
     *
     * @return the queued run that now holds the job, for the caller to start
     */
    Optional<Long> finishRun(JobInstance run);

    /**
     * Starts a QUEUED run that holds its job's claim: marks it RUNNING on this node.
     *
     * @param onClaimed called with the run's id before the transaction commits
     * @return the run, or empty if it is not QUEUED or does not hold the claim (another node started it)
     */
    Optional<JobInstance> claimQueued(Long runId, String nodeId, String definitionHash, LongConsumer onClaimed);

    /**
     * Ends a QUEUED run without running it (cancelled, or its job is gone). If it held its job's
     * claim, the claim goes to the next queued run.
     */
    QueuedEnd endQueued(Long runId, RunStatus status, String reason);

    /** How many jobs of the group are running (hold a claim). */
    int runningInGroup(String group);

    /** QUEUED runs that hold their job's claim, so are due to start, oldest first. */
    List<Long> queuedClaimHolders();

    /** How many runs of the job are QUEUED. */
    int queuedCount(String jobName);

    /** The runs started by this run's end (trigger CHAIN), oldest first. */
    List<Long> triggeredRuns(Long runId);

    /**
     * Whether a run of the job was running at {@code time} or started after it (QUEUED runs count).
     * Dry runs and replays are left out: they do not do the job's work.
     */
    boolean ranSince(String jobName, Instant time);

    JobInstance updateJobInstance(JobInstance jobInstance);

    Optional<JobInstance> findById(Long id);

    /** The job's run started by the API request with this Idempotency-Key. */
    Optional<JobInstance> findByRequestKey(String jobName, String requestKey);

    /**
     * When the job's latest finished run ended, dry runs and replays left out; empty if it has none.
     * Fixed-delay schedules count from it.
     */
    Optional<Instant> lastEndTime(String jobName);

    /** The job's most recent run, dry runs and queued runs that ended without starting left out. */
    Optional<JobInstance> findLatestRun(String jobName);

    /** The job's most recent runs, newest first, dry runs included. */
    List<JobInstance> recentRuns(String jobName, int limit);

    /** The job's most recent finished runs, newest first; replays left out, dry runs too unless asked for. */
    List<JobInstance> finishedRuns(String jobName, int limit, boolean includeDryRuns);

    /** The job's most recent run with this status, dry runs and replays left out. */
    Optional<JobInstance> lastRunWithStatus(String jobName, RunStatus status);

    List<JobInstance> findByStatus(RunStatus status);

    /** Where the job's next incremental run starts: the watermark of its latest SUCCEEDED or PARTIAL run. */
    Optional<String> lastWatermark(String jobName);

    /** The run that holds the job (JOB_LOCK), if any. */
    Optional<Long> runningRunId(String jobName);

    /**
     * Marks the run FAILED with this reason and releases its job, but only if it is RUNNING and
     * no live node runs it: it was started by {@code thisNode} (which no longer runs it), or its
     * node has not stamped it for {@code heartbeatTimeout} of database time. A queued run may get
     * the job; the stale-run sweeper starts it.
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

    /** Releases claims held by runs that are neither RUNNING nor QUEUED. @return how many were released */
    int releaseOrphanClaims();

    /**
     * Clears the job's claim if {@code runId} holds it, and hands it to the job's oldest QUEUED run.
     * Call it inside a transaction.
     *
     * @return the queued run that now holds the job
     */
    Optional<Long> releaseJob(String jobName, Long runId);
}
