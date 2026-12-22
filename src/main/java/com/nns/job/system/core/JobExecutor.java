package com.nns.job.system.core;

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
 * tasks in parallel on the given executor, waits for every one of them, and records the result.
 * The job succeeds only if every task succeeds.
 */
@Slf4j
public class JobExecutor {

    private final JobEntity job;
    private final JobFactory jobFactory;
    private final AsyncTaskExecutor taskExecutor;
    private final RetrySettings retrySettings;
    private final JobInstanceService jobInstanceService;
    private final JobTaskInstanceService jobTaskInstanceService;

    JobExecutor(JobEntity job, JobFactory jobFactory, AsyncTaskExecutor taskExecutor, RetrySettings retrySettings,
                JobInstanceService jobInstanceService, JobTaskInstanceService jobTaskInstanceService) {
        this.job = job;
        this.jobFactory = jobFactory;
        this.taskExecutor = taskExecutor;
        this.retrySettings = retrySettings;
        this.jobInstanceService = jobInstanceService;
        this.jobTaskInstanceService = jobTaskInstanceService;
    }

    /** Runs the job to completion and returns the finished job instance. */
    public JobInstance execute() {
        JobInstance jobInstance = new JobInstance();
        jobInstance.setJobId(job.getId());
        JobInstanceLifeCycleCallback lifeCycle = new JobInstanceLifeCycleCallback(jobInstance, jobInstanceService);
        lifeCycle.onStart();

        String failure;
        try {
            failure = runTasks(jobInstance.getId());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            failure = "Interrupted while waiting for tasks to finish";
        } catch (Exception ex) {
            failure = ErrorMessages.describe(ex);
        } catch (Error err) {
            lifeCycle.onError(ErrorMessages.describe(err));
            throw err;
        }

        if (failure == null) {
            lifeCycle.onEnd();
        } else {
            lifeCycle.onError(failure);
        }
        return jobInstance;
    }

    /** Returns null if every task succeeded, otherwise a description of the failure. */
    private String runTasks(Long jobInstanceId) throws Exception {
        JobInstancePreExecuteCallback preExecuteCallback = jobFactory.preExecuteCallback();
        if (preExecuteCallback != null) {
            preExecuteCallback.beforeStart();
        }

        List<Task> tasks = jobFactory.createTasks();
        List<Future<JobTaskResult>> futures = new ArrayList<>(tasks.size());
        try {
            for (Task task : tasks) {
                JobTaskExecutor taskRunner =
                        new JobTaskExecutor(task, job.getId(), jobInstanceId, retrySettings, jobTaskInstanceService);
                futures.add(taskExecutor.submit(taskRunner));
            }

            int failed = 0;
            String firstFailure = null;
            for (Future<JobTaskResult> future : futures) {
                try {
                    future.get();
                } catch (ExecutionException ex) {
                    failed++;
                    if (firstFailure == null) {
                        firstFailure = ErrorMessages.describe(ex.getCause());
                    }
                }
            }
            if (failed == 0) {
                return null;
            }
            return failed + " of " + tasks.size() + " tasks failed. First failure: " + firstFailure;
        } finally {
            // Only has an effect when we stop early (interrupted, or a task could not be submitted).
            futures.forEach(future -> future.cancel(true));
        }
    }
}
