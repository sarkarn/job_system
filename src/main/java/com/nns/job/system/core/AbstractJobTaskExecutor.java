package com.nns.job.system.core;

import com.nns.job.system.core.error.NonRetryableException;
import com.nns.job.system.core.retry.Retrier;
import com.nns.job.system.core.retry.RetryPolicy;
import com.nns.job.system.core.retry.Sleeper;

/**
 * Runs one task, retrying it as its {@link RetryPolicy} allows. The task instance is started
 * once and finished once, however many attempts it takes, and records the number of attempts.
 * The post-execute callback runs only after a successful attempt and is not retried: if it
 * fails, the task fails.
 */
public abstract class AbstractJobTaskExecutor {

    private final Task task;
    private final Retrier retrier;

    protected AbstractJobTaskExecutor(Task task, RetryPolicy retryPolicy, Sleeper sleeper) {
        this.task = task;
        this.retrier = new Retrier(retryPolicy, sleeper);
    }

    final JobTaskResult executeWith(JobTaskInstanceLifeCycleCallback lifeCycleCallback) throws Exception {
        lifeCycleCallback.onStart();
        JobTaskResult result;
        try {
            result = retrier.call("Task " + task.getClass().getSimpleName(), this::executeOnce,
                    attempt -> task.getJobTaskInstance().setAttempts(attempt));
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

    private JobTaskResult executeOnce() throws Exception {
        JobTaskResult result = task.execute();
        if (result == null) {
            throw new NonRetryableException("Task " + task.getClass().getName() + " returned no result");
        }
        return result;
    }
}
