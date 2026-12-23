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

    private final Map<String, JobFactory> factories;
    private final JobService jobService;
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
                     ObjectProvider<RunListener> listeners) {
        Stream<JobFactory> all = Stream.concat(factoryBeans.stream(),
                catalogs.stream().flatMap(catalog -> catalog.jobFactories().stream()));
        this.factories = all.collect(Collectors.toMap(JobFactory::jobCode, Function.identity(),
                (a, b) -> {
                    throw new IllegalStateException("Two job factories use the job code '" + a.jobCode() + "': "
                            + a.getClass().getName() + " and " + b.getClass().getName());
                }));
        this.jobService = jobService;
        this.runExecutor = runExecutor;
        this.abandonedRuns = abandonedRuns;
        this.executorDependencies = new JobExecutor.Dependencies(taskExecutor, defaultRetryPolicy, sleeper,
                properties.environment(), jobInstanceService, jobTaskInstanceService, activeRuns,
                listeners.orderedStream().toList());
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
        boolean abandoned = abandonedRuns.isAbandoned(stopped);
        if (stopped.getStatus() != RunStatus.FAILED && stopped.getStatus() != RunStatus.CANCELLED && !abandoned) {
            throw new RunNotResumableException(runId, "its status is " + stopped.getStatus());
        }
        Long latest = runs.findLatestRun(stopped.getJobId()).map(JobInstance::getId).orElse(runId);
        if (!latest.equals(runId)) {
            throw new RunNotResumableException(runId, "the job has run again since (run " + latest + ")");
        }

        JobEntity job = jobService.getById(stopped.getJobId());
        if (abandoned) {
            abandonedRuns.close(stopped);
        }
        List<JobTaskInstance> tasks = executorDependencies.jobTaskInstanceService().findByJobInstanceId(runId);
        String checkpoint = tasks.size() == 1 ? tasks.getFirst().getCheckpoint() : null;
        return start(job.getCode(), RunTrigger.RESUME, RunOptions.resume(new ResumePoint(runId, checkpoint)));
    }

    /**
     * Asks a run in progress to stop. It ends CANCELLED once its tasks have stopped.
     *
     * @throws RunNotFoundException       if there is no such run
     * @throws RunNotCancellableException if the run is not in progress in this application
     */
    public void cancel(Long runId, String reason) {
        Optional<RunControl> control = executorDependencies.activeRuns().get(runId);
        if (control.isEmpty()) {
            JobInstance run = executorDependencies.jobInstanceService().findById(runId)
                    .orElseThrow(() -> new RunNotFoundException(runId));
            throw new RunNotCancellableException(runId, run.getStatus().finished()
                    ? "it has already ended " + run.getStatus()
                    : "it is not running in this application");
        }
        control.get().cancel(reason);
    }

    /** The runs in progress in this application. */
    ActiveRuns activeRuns() {
        return executorDependencies.activeRuns();
    }
}
