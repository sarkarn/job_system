package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.core.retry.RetryPolicy;

import java.util.List;

/**
 * The code of a job written in Java: the tasks it runs. Declare an implementation as a Spring
 * bean, and name the bean in the job's definition file:
 *
 * <pre>
 * {"jobName": "HelloJob", "factory": "helloJobFactory", "enabled": true, "schedule": {...}}
 * </pre>
 *
 * The file decides the job's name, whether it is enabled, its schedule and its notifications; a
 * bean that no definition names never runs.
 */
public interface TaskFactory {

    /** Creates new task objects for one run. Called once per run; tasks are not reused. They run in parallel. */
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
     * @throws io.github.sarkarn.kheya.core.error.InvalidRunRequestException if the job cannot run with these options
     */
    default void checkOptions(String jobName, RunOptions options) {
        JobFactory.rejectOptions(jobName, options);
    }

    /** Runs once per run before any task starts; may be {@code null}. */
    default JobInstancePreExecuteCallback preExecuteCallback() {
        return null;
    }

    /** Retry policy for the tasks; {@code null} (the default) uses the {@code kheya.task.*} settings. */
    default RetryPolicy retryPolicy() {
        return null;
    }
}
