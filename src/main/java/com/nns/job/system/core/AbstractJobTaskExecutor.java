package com.nns.job.system.core;

import com.nns.job.system.core.error.NonRetryableException;
import com.nns.job.system.core.retry.RetryPolicy;
import com.nns.job.system.core.retry.Sleeper;
import com.nns.job.system.db.entity.JobTaskInstance;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Runs one task, retrying it as its {@link RetryPolicy} allows. The task instance is started
 * once and finished once, however many attempts it takes, and records the number of attempts.
 * The post-execute callback runs only after a successful attempt and is not retried: if it
 * fails, the task fails.
 */
@Slf4j
public abstract class AbstractJobTaskExecutor {

    private final Task task;
    private final RetryPolicy retryPolicy;
    private final Sleeper sleeper;

    protected AbstractJobTaskExecutor(Task task, RetryPolicy retryPolicy, Sleeper sleeper) {
        this.task = task;
        this.retryPolicy = retryPolicy;
        this.sleeper = sleeper;
    }

    final JobTaskResult executeWith(JobTaskInstanceLifeCycleCallback lifeCycleCallback) throws Exception {
        lifeCycleCallback.onStart();
        JobTaskResult result;
        try {
            result = executeWithRetries();
            JobTaskInstancePostExecuteCallback postExecuteCallback = task.getJobTaskInstancePostExecuteCallback();
            if (postExecuteCallback != null) {
                postExecuteCallback.postJobTaskExecute(task.getJobTaskInstance());
            }
        } catch (Exception | Error ex) {
            // Errors (StackOverflowError, AssertionError, ...) are recorded too, so no row is left RUNNING.
            lifeCycleCallback.onError(ex);
            throw ex;
        }
        lifeCycleCallback.onEnd(result);
        return result;
    }

    private JobTaskResult executeWithRetries() throws Exception {
        JobTaskInstance instance = task.getJobTaskInstance();
        int maxAttempts = retryPolicy.maxAttempts();
        for (int attempt = 1; ; attempt++) {
            instance.setAttempts(attempt);
            try {
                JobTaskResult result = task.execute();
                if (result == null) {
                    throw new NonRetryableException("Task " + task.getClass().getName() + " returned no result");
                }
                return result;
            } catch (Exception ex) {
                // An interrupted thread means the run was cancelled: stop, even if the task wrapped the
                // InterruptedException in an exception the policy would otherwise retry.
                if (attempt >= maxAttempts || !retryPolicy.shouldRetry(ex) || Thread.currentThread().isInterrupted()) {
                    throw ex;
                }
                Duration delay = retryPolicy.delayBeforeRetry(attempt, ex, ThreadLocalRandom.current().nextDouble());
                log.warn("Task {} failed (attempt {}/{}), retrying in {}: {}",
                        task.getClass().getSimpleName(), attempt, maxAttempts, delay, ex.toString());
                sleeper.sleep(delay);
            }
        }
    }
}
