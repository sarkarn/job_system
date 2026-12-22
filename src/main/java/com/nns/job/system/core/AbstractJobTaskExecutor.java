package com.nns.job.system.core;

import lombok.extern.slf4j.Slf4j;

/**
 * Runs one task with retries. The task instance is started once and finished once,
 * however many attempts it takes. The post-execute callback runs only after a
 * successful attempt and is not retried: if it fails, the task fails.
 */
@Slf4j
public abstract class AbstractJobTaskExecutor {

    private final Task task;
    private final RetrySettings retrySettings;

    protected AbstractJobTaskExecutor(Task task, RetrySettings retrySettings) {
        this.task = task;
        this.retrySettings = retrySettings;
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
        lifeCycleCallback.onEnd();
        return result;
    }

    private JobTaskResult executeWithRetries() throws Exception {
        int maxAttempts = retrySettings.maxAttempts();
        for (int attempt = 1; ; attempt++) {
            try {
                JobTaskResult result = task.execute();
                if (result == null) {
                    throw new IllegalStateException("Task " + task.getClass().getName() + " returned no result");
                }
                return result;
            } catch (Exception ex) {
                if (attempt >= maxAttempts) {
                    throw ex;
                }
                log.warn("Task {} failed (attempt {}/{}), retrying in {}: {}",
                        task.getClass().getSimpleName(), attempt, maxAttempts, retrySettings.delay(), ex.toString());
                pause();
            }
        }
    }

    private void pause() throws InterruptedException {
        long millis = retrySettings.delay().toMillis();
        if (millis > 0) {
            Thread.sleep(millis);
        }
    }
}
