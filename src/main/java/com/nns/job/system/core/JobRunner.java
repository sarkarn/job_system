package com.nns.job.system.core;

import com.nns.job.system.config.JobSystemConfig;
import com.nns.job.system.config.JobSystemProperties;
import com.nns.job.system.core.error.InvalidRunRequestException;
import com.nns.job.system.core.error.JobInactiveException;
import com.nns.job.system.core.error.JobNotFoundException;
import com.nns.job.system.core.error.RunNotFoundException;
import com.nns.job.system.core.error.RunNotResumableException;
import com.nns.job.system.core.retry.RetryPolicy;
import com.nns.job.system.core.retry.Sleeper;
import com.nns.job.system.db.entity.JobEntity;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.db.entity.JobTaskInstance;
import com.nns.job.system.service.JobInstanceService;
import com.nns.job.system.service.JobService;
import com.nns.job.system.service.JobTaskInstanceService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Entry point for running a job by its code, and for resuming a failed run. */
@Service
public class JobRunner {

    private final Map<String, JobFactory> factories;
    private final JobService jobService;
    private final JobExecutor.Dependencies executorDependencies;

    public JobRunner(List<JobFactory> factoryBeans,
                     List<JobCatalog> catalogs,
                     JobService jobService,
                     JobInstanceService jobInstanceService,
                     JobTaskInstanceService jobTaskInstanceService,
                     @Qualifier(JobSystemConfig.TASK_EXECUTOR) AsyncTaskExecutor taskExecutor,
                     RetryPolicy defaultRetryPolicy,
                     Sleeper sleeper,
                     JobSystemProperties properties) {
        Stream<JobFactory> all = Stream.concat(factoryBeans.stream(),
                catalogs.stream().flatMap(catalog -> catalog.jobFactories().stream()));
        this.factories = all.collect(Collectors.toMap(JobFactory::jobCode, Function.identity(),
                (a, b) -> {
                    throw new IllegalStateException("Two job factories use the job code '" + a.jobCode() + "': "
                            + a.getClass().getName() + " and " + b.getClass().getName());
                }));
        this.jobService = jobService;
        this.executorDependencies = new JobExecutor.Dependencies(taskExecutor, defaultRetryPolicy, sleeper,
                properties.environment(), jobInstanceService, jobTaskInstanceService, ConcurrentHashMap.newKeySet());
    }

    public Collection<JobFactory> jobFactories() {
        return factories.values();
    }

    /**
     * Runs the job and waits until all its tasks have finished.
     *
     * @return the finished job instance: SUCCEEDED, PARTIAL or FAILED
     * @throws JobNotFoundException if no job has this code
     * @throws JobInactiveException if the job is switched off
     */
    public JobInstance run(String jobCode, RunTrigger trigger) {
        return run(jobCode, trigger, RunOptions.NONE);
    }

    /**
     * Runs the job with these options and waits until all its tasks have finished.
     *
     * @throws InvalidRunRequestException if the job does not support the options
     */
    public JobInstance run(String jobCode, RunTrigger trigger, RunOptions options) {
        JobFactory factory = factories.get(jobCode);
        if (factory == null) {
            throw new JobNotFoundException(jobCode);
        }
        JobEntity job = jobService.getByCode(jobCode);
        if (!factory.enabled() || !job.active()) {
            throw new JobInactiveException(jobCode);
        }
        factory.checkOptions(options);

        // No-ops until Phase 4 turns them into a scheduled clean-up.
        executorDependencies.jobTaskInstanceService().deleteTaskInstanceOlderThanNinetyDays();
        executorDependencies.jobInstanceService().deleteJobInstanceOlderThanNinetyDays();

        return new JobExecutor(job, factory, trigger, options, executorDependencies).execute();
    }

    /**
     * Starts a new run that carries on from where a failed run stopped, and waits for it.
     * Only the job's latest run can be resumed, and only if it FAILED, or if it is still marked
     * RUNNING but is not running in this application (it was stopped or crashed); such a run is
     * marked FAILED first.
     *
     * @throws RunNotFoundException      if there is no such run
     * @throws RunNotResumableException  if the run is not in a state to be resumed
     * @throws InvalidRunRequestException if the job cannot resume runs
     */
    public JobInstance resume(Long runId) {
        JobInstanceService runs = executorDependencies.jobInstanceService();
        JobInstance failed = runs.findById(runId).orElseThrow(() -> new RunNotFoundException(runId));
        if (failed.isDryRun()) {
            throw new RunNotResumableException(runId, "it was a dry run");
        }
        boolean abandoned = failed.getStatus() == RunStatus.RUNNING
                && !executorDependencies.activeRuns().contains(runId);
        if (failed.getStatus() != RunStatus.FAILED && !abandoned) {
            throw new RunNotResumableException(runId, "its status is " + failed.getStatus());
        }
        Long latest = runs.findLatestRun(failed.getJobId()).map(JobInstance::getId).orElse(runId);
        if (!latest.equals(runId)) {
            throw new RunNotResumableException(runId, "the job has run again since (run " + latest + ")");
        }

        JobEntity job = jobService.getById(failed.getJobId());
        List<JobTaskInstance> tasks = executorDependencies.jobTaskInstanceService().findByJobInstanceId(runId);
        if (abandoned) {
            markAbandoned(failed, tasks);
        }
        String checkpoint = tasks.size() == 1 ? tasks.getFirst().getCheckpoint() : null;
        return run(job.getCode(), RunTrigger.RESUME, RunOptions.resume(new ResumePoint(runId, checkpoint)));
    }

    private void markAbandoned(JobInstance run, List<JobTaskInstance> tasks) {
        String reason = "The run stopped without finishing (the application was stopped or crashed)";
        Instant now = Instant.now();
        for (JobTaskInstance task : tasks) {
            if (task.getStatus() == RunStatus.RUNNING) {
                task.setStatus(RunStatus.FAILED);
                task.setFailureReason(reason);
                task.setEndTime(now);
                task.setLastModifiedDateTime(now);
                executorDependencies.jobTaskInstanceService().updateJobTaskInstance(task);
            }
        }
        run.setStatus(RunStatus.FAILED);
        run.setFailureReason(reason);
        run.setEndTime(now);
        run.setLastModifiedDateTime(now);
        executorDependencies.jobInstanceService().updateJobInstance(run);
    }

    /** Ids of the runs in progress in this application. */
    Set<Long> activeRuns() {
        return executorDependencies.activeRuns();
    }
}
