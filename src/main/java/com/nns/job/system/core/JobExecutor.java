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
                        JobTaskInstanceService jobTaskInstanceService) {
    }

    private final JobEntity job;
    private final JobFactory jobFactory;
    private final RunTrigger trigger;
    private final Dependencies deps;

    JobExecutor(JobEntity job, JobFactory jobFactory, RunTrigger trigger, Dependencies deps) {
        this.job = job;
        this.jobFactory = jobFactory;
        this.trigger = trigger;
        this.deps = deps;
    }

    /** Runs the job to completion and returns the finished job instance. */
    public JobInstance execute() {
        JobInstance jobInstance = new JobInstance();
        jobInstance.setJobId(job.getId());
        jobInstance.setTriggerSource(trigger);
        jobInstance.setEnvironment(deps.environment());
        JobInstanceLifeCycleCallback lifeCycle = new JobInstanceLifeCycleCallback(jobInstance, deps.jobInstanceService());
        lifeCycle.onStart();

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
        return jobInstance;
    }

    private void runTasks(Long jobInstanceId, JobOutcome outcome) throws Exception {
        JobInstancePreExecuteCallback preExecuteCallback = jobFactory.preExecuteCallback();
        if (preExecuteCallback != null) {
            preExecuteCallback.beforeStart();
        }

        RetryPolicy jobPolicy = jobFactory.retryPolicy();
        RetryPolicy retryPolicy = jobPolicy != null ? jobPolicy : deps.defaultRetryPolicy();
        List<Task> tasks = jobFactory.createTasks();
        List<Future<JobTaskResult>> futures = new ArrayList<>(tasks.size());
        try {
            for (Task task : tasks) {
                JobTaskExecutor taskRunner = new JobTaskExecutor(task, job.getId(), jobInstanceId, retryPolicy,
                        deps.sleeper(), deps.jobTaskInstanceService());
                futures.add(deps.taskExecutor().submit(taskRunner));
            }
            for (Future<JobTaskResult> future : futures) {
                try {
                    outcome.taskSucceeded(future.get());
                } catch (ExecutionException ex) {
                    outcome.taskFailed(ex.getCause());
                }
            }
        } finally {
            // Only has an effect when we stop early (interrupted, or a task could not be submitted).
            futures.forEach(future -> future.cancel(true));
        }
    }
}
