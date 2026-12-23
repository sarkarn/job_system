package com.nns.job.system.core;

import com.nns.job.system.core.retry.RetryPolicy;
import com.nns.job.system.core.retry.Sleeper;
import com.nns.job.system.db.entity.JobEntity;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.service.JobInstanceService;
import com.nns.job.system.service.JobTaskInstanceService;
import com.nns.job.system.util.ErrorMessages;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.task.AsyncTaskExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

/**
 * Runs one instance of a job: records the instance, runs the pre-execute callback, runs all
 * tasks in parallel on the task pool, waits for every one of them, and records the outcome
 * (see {@link JobOutcome} for how the status is decided).
 */
@Slf4j
public class JobExecutor {

    /** What every job execution needs, shared across runs. */
    record Dependencies(AsyncTaskExecutor taskExecutor,
                        RetryPolicy defaultRetryPolicy,
                        Sleeper sleeper,
                        String environment,
                        JobInstanceService jobInstanceService,
                        JobTaskInstanceService jobTaskInstanceService,
                        Set<Long> activeRuns) {
    }

    private final JobEntity job;
    private final JobFactory jobFactory;
    private final RunTrigger trigger;
    private final RunOptions options;
    private final Dependencies deps;

    JobExecutor(JobEntity job, JobFactory jobFactory, RunTrigger trigger, RunOptions options, Dependencies deps) {
        this.job = job;
        this.jobFactory = jobFactory;
        this.trigger = trigger;
        this.options = options;
        this.deps = deps;
    }

    /** Runs the job to completion and returns the finished job instance. */
    public JobInstance execute() {
        JobInstance jobInstance = new JobInstance();
        jobInstance.setJobId(job.getId());
        jobInstance.setTriggerSource(trigger);
        jobInstance.setEnvironment(deps.environment());
        jobInstance.setDryRun(options.dryRun());
        jobInstance.setResumedFromId(options.resumeFrom() == null ? null : options.resumeFrom().runId());
        JobInstanceLifeCycleCallback lifeCycle = new JobInstanceLifeCycleCallback(jobInstance, deps.jobInstanceService());
        lifeCycle.onStart();
        deps.activeRuns().add(jobInstance.getId());
        try {
            run(jobInstance, lifeCycle);
        } finally {
            deps.activeRuns().remove(jobInstance.getId());
        }
        return jobInstance;
    }

    private void run(JobInstance jobInstance, JobInstanceLifeCycleCallback lifeCycle) {
        JobOutcome outcome = new JobOutcome();
        try {
            runTasks(jobInstance.getId(), outcome);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            outcome.jobFailed("Interrupted while waiting for tasks to finish", ex);
        } catch (Exception ex) {
            outcome.jobFailed(ErrorMessages.describe(ex), ex);
        } catch (Error err) {
            outcome.jobFailed(ErrorMessages.describe(err), err);
            lifeCycle.onFinish(outcome);
            throw err;
        }
        lifeCycle.onFinish(outcome);
    }

    private void runTasks(Long jobInstanceId, JobOutcome outcome) throws Exception {
        JobInstancePreExecuteCallback preExecuteCallback = jobFactory.preExecuteCallback();
        if (preExecuteCallback != null) {
            preExecuteCallback.beforeStart();
        }

        RetryPolicy jobPolicy = jobFactory.retryPolicy();
        RetryPolicy retryPolicy = jobPolicy != null ? jobPolicy : deps.defaultRetryPolicy();
        List<Task> tasks = jobFactory.createTasks(new RunContext(jobInstanceId, job.getCode(), options));
        List<JobTaskExecutor> runners = new ArrayList<>(tasks.size());
        List<Future<JobTaskResult>> futures = new ArrayList<>(tasks.size());
        try {
            for (Task task : tasks) {
                JobTaskExecutor taskRunner = new JobTaskExecutor(task, job.getId(), jobInstanceId, retryPolicy,
                        deps.sleeper(), deps.jobTaskInstanceService());
                runners.add(taskRunner);
                futures.add(deps.taskExecutor().submit(taskRunner));
            }
            for (int i = 0; i < futures.size(); i++) {
                try {
                    outcome.taskSucceeded(futures.get(i).get());
                } catch (ExecutionException ex) {
                    outcome.taskFailed(ex.getCause(), runners.get(i).recorded());
                }
            }
        } finally {
            // Only has an effect when we stop early (interrupted, or a task could not be submitted).
            futures.forEach(future -> future.cancel(true));
        }
    }
}
