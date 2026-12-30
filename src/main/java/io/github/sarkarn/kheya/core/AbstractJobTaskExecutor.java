package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.core.error.NonRetryableException;
import io.github.sarkarn.kheya.core.retry.Retrier;
import io.github.sarkarn.kheya.core.retry.RetryPolicy;
import io.github.sarkarn.kheya.core.retry.Sleeper;

import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Runs one task, retrying it as its {@link RetryPolicy} allows. The task instance is started
 * once and finished once, however many attempts it takes, and records the number of attempts.
 * The post-execute callback runs only after a successful attempt and is not retried: if it
 * fails, the task fails.
 */
public abstract class AbstractJobTaskExecutor {

    private final Task task;
    private final Retrier retrier;

    protected AbstractJobTaskExecutor(Task task, RetryPolicy retryPolicy, Sleeper sleeper, Consumer<Exception> onRetry) {
        this.task = task;
        this.retrier = new Retrier(retryPolicy, sleeper, onRetry);
    }

    /** @param cancelled whether the run has been cancelled; a cancelled run's task ends CANCELLED */
    final JobTaskResult executeWith(JobTaskInstanceLifeCycleCallback lifeCycleCallback, BooleanSupplier cancelled)
            throws Exception {
        lifeCycleCallback.onStart();
        JobTaskResult result;
        try {
            if (cancelled.getAsBoolean()) {
                throw new CancellationException("The run was cancelled before this task started");
            }
            result = retrier.call("Task " + task.getClass().getSimpleName(), this::executeOnce,
                    attempt -> task.getJobTaskInstance().setAttempts(attempt));
            JobTaskInstancePostExecuteCallback postExecuteCallback = task.getJobTaskInstancePostExecuteCallback();
            if (postExecuteCallback != null) {
                postExecuteCallback.postJobTaskExecute(task.getJobTaskInstance());
            }
        } catch (Exception | Error ex) {
            // Errors (StackOverflowError, AssertionError, ...) are recorded too, so no row is left RUNNING.
            boolean wasCancelled = cancelled.getAsBoolean();
            if (wasCancelled) {
                Thread.interrupted(); // the cancel's interrupt must not break saving the task's end
            }
            lifeCycleCallback.onError(ex, wasCancelled);
            throw ex;
        }
        if (cancelled.getAsBoolean()) {
            Thread.interrupted(); // a cancel that came as the task finished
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
