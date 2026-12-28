package com.nns.job.system.core;

import com.nns.job.system.config.JobSystemConfig;
import com.nns.job.system.config.JobSystemProperties;
import com.nns.job.system.core.error.InvalidRunRequestException;
import com.nns.job.system.core.error.JobAlreadyRunningException;
import com.nns.job.system.core.error.JobInactiveException;
import com.nns.job.system.core.error.JobNotFoundException;
import com.nns.job.system.core.error.RunNotCancellableException;
import com.nns.job.system.core.error.RunNotFoundException;
import com.nns.job.system.core.error.RunNotResumableException;
import com.nns.job.system.core.error.RunNotReplayableException;
import com.nns.job.system.service.WriteLogService;
import com.nns.job.system.core.error.RunRejectedException;
import com.nns.job.system.core.retry.RetryPolicy;
import com.nns.job.system.core.retry.Sleeper;
import com.nns.job.system.db.entity.JobEntity;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.db.entity.JobTaskInstance;
import com.nns.job.system.service.JobInstanceService;
import com.nns.job.system.service.JobService;
import com.nns.job.system.service.JobTaskInstanceService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Entry point for starting, resuming and cancelling runs. A run is recorded and its job claimed
 * on the caller's thread, then it runs on the bounded run pool; a job runs once at a time.
 */
@Service
public class JobRunner {

    /** A run that has been recorded and handed to the run pool. */
    public record StartedRun(Long runId, Future<JobInstance> completion) {
    }

    private final List<JobFactory> factoryBeans;
    private final List<JobCatalog> catalogs;
    private volatile Map<String, JobFactory> factories;
    private final JobService jobService;
    private final DefinitionSnapshots snapshots;
    private final ApplicationEventPublisher events;
    private final WriteLogService writeLog;
    private final AsyncTaskExecutor runExecutor;
    private final AbandonedRuns abandonedRuns;
    private final JobExecutor.Dependencies executorDependencies;

    public JobRunner(List<JobFactory> factoryBeans,
                     List<JobCatalog> catalogs,
                     JobService jobService,
                     JobInstanceService jobInstanceService,
                     JobTaskInstanceService jobTaskInstanceService,
                     @Qualifier(JobSystemConfig.TASK_EXECUTOR) AsyncTaskExecutor taskExecutor,
                     @Qualifier(JobSystemConfig.RUN_EXECUTOR) AsyncTaskExecutor runExecutor,
                     RetryPolicy defaultRetryPolicy,
                     Sleeper sleeper,
                     JobSystemProperties properties,
                     ActiveRuns activeRuns,
                     AbandonedRuns abandonedRuns,
                     ObjectProvider<RunListener> listeners,
                     DefinitionSnapshots snapshots,
                     ApplicationEventPublisher events,
                     WriteLogService writeLog) {
        this.writeLog = writeLog;
        this.factoryBeans = List.copyOf(factoryBeans);
        this.catalogs = List.copyOf(catalogs);
        this.factories = index(this.factoryBeans, catalogs.stream().map(JobCatalog::jobFactories).toList());
        this.jobService = jobService;
        this.snapshots = snapshots;
        this.events = events;
        this.runExecutor = runExecutor;
        this.abandonedRuns = abandonedRuns;
        this.executorDependencies = new JobExecutor.Dependencies(taskExecutor, defaultRetryPolicy, sleeper,
                properties.environment(), jobInstanceService, jobTaskInstanceService, activeRuns,
                listeners.orderedStream().toList());
    }

    private static Map<String, JobFactory> index(List<JobFactory> beans, List<? extends Collection<JobFactory>> catalogJobs) {
        Stream<JobFactory> all = Stream.concat(beans.stream(), catalogJobs.stream().flatMap(Collection::stream));
        return Map.copyOf(all.collect(Collectors.toMap(JobFactory::jobCode, Function.identity(),
                (a, b) -> {
                    throw new IllegalStateException("Two job factories use the job code '" + a.jobCode() + "': "
                            + a.getClass().getName() + " and " + b.getClass().getName());
                })));
    }

    /**
     * Reads the job definitions of every catalog again and starts using them, all or nothing.
     * Runs in progress finish with the definition they started with. New jobs get their JOB row.
     *
     * @throws com.nns.job.system.definition.DefinitionException if a definition is invalid
     * @throws IllegalStateException if two jobs would share a code
     */
    public synchronized JobsReloadedEvent reload() {
        List<Collection<JobFactory>> loaded = catalogs.stream().map(JobCatalog::load).toList();
        Map<String, JobFactory> next = index(factoryBeans, loaded);
        Map<String, JobFactory> previous = factories;
        for (int i = 0; i < catalogs.size(); i++) {
            catalogs.get(i).replace(loaded.get(i));
        }
        factories = next;
        next.values().forEach(job -> jobService.registerIfMissing(job.jobCode(), job.jobName(), job.jobType()));

        List<String> added = next.keySet().stream().filter(code -> !previous.containsKey(code)).sorted().toList();
        List<String> removed = previous.keySet().stream().filter(code -> !next.containsKey(code)).sorted().toList();
        List<String> changed = next.keySet().stream()
                .filter(previous::containsKey)
                .filter(code -> !java.util.Objects.equals(DefinitionSnapshots.hash(previous.get(code)),
                        DefinitionSnapshots.hash(next.get(code))))
                .sorted().toList();
        JobsReloadedEvent event = new JobsReloadedEvent(added, removed, changed);
        events.publishEvent(event);
        return event;
    }

    public Collection<JobFactory> jobFactories() {
        return factories.values();
    }

    public Optional<JobFactory> jobFactory(String jobCode) {
        return Optional.ofNullable(factories.get(jobCode));
    }

    /**
     * Records a run of the job and starts it on the run pool.
     *
     * @throws JobNotFoundException       if no job has this code
     * @throws JobInactiveException       if the job is switched off
     * @throws InvalidRunRequestException if the job does not support the options
     * @throws JobAlreadyRunningException if the job has a run in progress
     * @throws RunRejectedException       if too many runs are waiting to start; the run is recorded FAILED
     */
    public StartedRun start(String jobCode, RunTrigger trigger, RunOptions options) {
        JobFactory factory = factories.get(jobCode);
        if (factory == null) {
            throw new JobNotFoundException(jobCode);
        }
        JobEntity job = jobService.getByCode(jobCode);
        if (!factory.enabled() || !job.active()) {
            throw new JobInactiveException(jobCode);
        }
        factory.checkOptions(options);

        JobExecutor executor = new JobExecutor(job, factory, trigger, options, executorDependencies);
        executor.definitionHash(snapshots.record(factory));
        RunControl control = executor.begin();
        try {
            return new StartedRun(control.runId(), runExecutor.submit(executor::proceed));
        } catch (TaskRejectedException ex) {
            String reason = "Too many runs are waiting to start; try again later";
            executor.abandon(reason);
            throw new RunRejectedException(reason);
        }
    }

    /** Runs the job and waits for it: SUCCEEDED, PARTIAL, FAILED or CANCELLED. See {@link #start}. */
    public JobInstance run(String jobCode, RunTrigger trigger) {
        return run(jobCode, trigger, RunOptions.NONE);
    }

    /** Runs the job with these options and waits for it. See {@link #start}. */
    public JobInstance run(String jobCode, RunTrigger trigger, RunOptions options) {
        return await(start(jobCode, trigger, options));
    }

    /** Waits for a started run to end. */
    public static JobInstance await(StartedRun run) {
        try {
            return run.completion().get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for run " + run.runId(), ex);
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (ex.getCause() instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(ex.getCause());
        }
    }

    /**
     * Starts a new run that carries on from where a run stopped. Only the job's latest run can be
     * resumed, and only if it FAILED or was CANCELLED, or if it is still marked RUNNING but is not
     * running in this application (it was stopped or crashed); such a run is marked FAILED first.
     *
     * @throws RunNotFoundException       if there is no such run
     * @throws RunNotResumableException   if the run is not in a state to be resumed
     * @throws InvalidRunRequestException if the job cannot resume runs
     */
    public StartedRun resume(Long runId) {
        JobInstanceService runs = executorDependencies.jobInstanceService();
        JobInstance stopped = runs.findById(runId).orElseThrow(() -> new RunNotFoundException(runId));
        if (stopped.isDryRun()) {
            throw new RunNotResumableException(runId, "it was a dry run");
        }
        if (stopped.getReplayOfId() != null) {
            throw new RunNotResumableException(runId, "it was a replay; replay run " + stopped.getReplayOfId()
                    + " again instead");
        }
        boolean mayBeAbandoned = abandonedRuns.mayBeAbandoned(stopped);
        if (stopped.getStatus() != RunStatus.FAILED && stopped.getStatus() != RunStatus.CANCELLED && !mayBeAbandoned) {
            throw new RunNotResumableException(runId, "its status is " + stopped.getStatus());
        }
        Long latest = runs.findLatestRun(stopped.getJobId()).map(JobInstance::getId).orElse(runId);
        if (!latest.equals(runId)) {
            throw new RunNotResumableException(runId, "the job has run again since (run " + latest + ")");
        }

        JobEntity job = jobService.getById(stopped.getJobId());
        if (mayBeAbandoned && !abandonedRuns.close(stopped)) {
            RunStatus status = runs.findById(runId).map(JobInstance::getStatus).orElse(RunStatus.RUNNING);
            throw new RunNotResumableException(runId, status == RunStatus.RUNNING
                    ? "it is still running on node " + stopped.getNodeId()
                    : "its status is " + status);
        }
        List<JobTaskInstance> tasks = executorDependencies.jobTaskInstanceService().findByJobInstanceId(runId);
        String checkpoint = tasks.size() == 1 ? tasks.getFirst().getCheckpoint() : null;
        return start(job.getCode(), RunTrigger.RESUME, RunOptions.resume(new ResumePoint(runId, checkpoint)));
    }

    /**
     * Starts a run that processes again the failed records of a finished run, through the job's
     * current transform and destination; the source is not read. Only records logged with their
     * source record ({@code tracking.logPayloads: true}) can be replayed. A replay never moves the
     * watermark. Replaying twice writes the records twice, so use an idempotent destination (upsert).
     *
     * @throws RunNotFoundException       if there is no such run
     * @throws RunNotReplayableException  if the run is in progress, a dry run, or logged no replayable records
     * @throws InvalidRunRequestException if the job cannot replay records
     */
    public StartedRun replay(Long runId) {
        JobInstance original = executorDependencies.jobInstanceService().findById(runId)
                .orElseThrow(() -> new RunNotFoundException(runId));
        if (!original.getStatus().finished()) {
            throw new RunNotReplayableException(runId, "it has not finished");
        }
        if (original.isDryRun()) {
            throw new RunNotReplayableException(runId, "it was a dry run, which logs nothing");
        }
        if (writeLog.replayableCount(runId) == 0) {
            throw new RunNotReplayableException(runId, writeLog.failureCount(runId) == 0
                    ? "it logged no failed records"
                    : "its failed records were logged without their data (set tracking.logPayloads: true)");
        }
        JobEntity job = jobService.getById(original.getJobId());
        return start(job.getCode(), RunTrigger.REPLAY, RunOptions.replay(runId));
    }

    /**
     * Asks a run in progress to stop. It ends CANCELLED once its tasks have stopped. A run on
     * another node gets the request with that node's next heartbeat
     * ({@code job-system.runs.heartbeat-interval}).
     *
     * @throws RunNotFoundException       if there is no such run
     * @throws RunNotCancellableException if the run has ended
     */
    public void cancel(Long runId, String reason) {
        Optional<RunControl> control = executorDependencies.activeRuns().get(runId);
        if (control.isPresent()) {
            control.get().cancel(reason);
            return;
        }
        JobInstanceService runs = executorDependencies.jobInstanceService();
        JobInstance run = runs.findById(runId).orElseThrow(() -> new RunNotFoundException(runId));
        if (abandonedRuns.mayBeAbandoned(run) && abandonedRuns.close(run)) {
            // Its node stopped: nothing would pick the request up.
            throw new RunNotCancellableException(runId, "it had stopped without finishing; it is now marked FAILED");
        }
        if (run.getStatus().finished() || !runs.requestCancel(runId, reason)) {
            RunStatus status = runs.findById(runId).map(JobInstance::getStatus).orElse(run.getStatus());
            throw new RunNotCancellableException(runId, "it has already ended " + status);
        }
    }

    /** The runs in progress in this application. */
    ActiveRuns activeRuns() {
        return executorDependencies.activeRuns();
    }
}
