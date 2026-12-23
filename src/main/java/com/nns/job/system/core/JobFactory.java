package com.nns.job.system.core;

import com.nns.job.system.core.error.InvalidRunRequestException;
import com.nns.job.system.core.retry.RetryPolicy;

import java.util.List;

/**
 * Defines a job in code. Declare an implementation as a Spring bean and the job can be run by
 * its code; a JOB row is created for it at startup if there isn't one.
 */
public interface JobFactory {

    /** Unique code of the job, matching JOB.CODE. */
    String jobCode();

    /** Display name used when the JOB row is first created. */
    default String jobName() {
        return jobCode();
    }

    /** Stored in JOB.TYPE when the JOB row is first created; may be {@code null}. */
    default String jobType() {
        return null;
    }

    /** A disabled job cannot be run (the API answers 409), even if its JOB row is active. */
    default boolean enabled() {
        return true;
    }

    /** Runs once per job instance before any task starts; may be {@code null}. */
    default JobInstancePreExecuteCallback preExecuteCallback() {
        return null;
    }

    /**
     * Retry policy for this job's tasks; {@code null} (the default) uses the {@code job-system.task.*}
     * settings.
     */
    default RetryPolicy retryPolicy() {
        return null;
    }

    /** Creates new task objects for one run. Called once per run; tasks are not reused. */
    List<Task> createTasks();

    /**
     * Creates the tasks for one run, given its options. Override this instead of
     * {@link #createTasks()} if the job supports any {@link RunOptions}.
     */
    default List<Task> createTasks(RunContext run) {
        return createTasks();
    }

    /**
     * Checks the run options before a run is started. By default a job supports none of them.
     *
     * @throws InvalidRunRequestException if the job cannot run with these options
     */
    default void checkOptions(RunOptions options) {
        if (options.dryRun()) {
            throw new InvalidRunRequestException("Job '" + jobCode() + "' does not support dry runs");
        }
        if (options.watermark() != null) {
            throw new InvalidRunRequestException("Job '" + jobCode() + "' is not incremental; it takes no watermark");
        }
        if (options.resumeFrom() != null) {
            throw new InvalidRunRequestException("Job '" + jobCode() + "' cannot resume a run");
        }
    }
}
