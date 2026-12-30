package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.core.error.InvalidRunRequestException;
import io.github.sarkarn.kheya.core.retry.RetryPolicy;

import java.util.List;

/**
 * A job the runner can run, built from its definition file (see
 * {@link io.github.sarkarn.kheya.definition.JobDefinitionCatalog}): a pipeline job, or a Java job whose
 * tasks come from a {@link TaskFactory} bean.
 */
public interface JobFactory {

    /** The job's jobName from its definition: unique, used in the API path and stored on its runs. */
    String jobName();

    /** The job's kind, such as REST_API_TO_POSTGRES, or JAVA; may be {@code null}. */
    default String jobType() {
        return null;
    }

    /** What the job does, from its definition; may be {@code null}. */
    default String description() {
        return null;
    }

    /** A disabled job cannot be run (the API answers 409). */
    default boolean enabled() {
        return true;
    }

    /**
     * The job's settings for display (GET /api/v1/jobs/{code}), with every secret value masked;
     * {@code null} if there is nothing to show.
     */
    default java.util.Map<String, Object> describe() {
        return null;
    }

    /** When the job runs by itself; {@code null} (the default) for no schedule. */
    default JobSchedule schedule() {
        return null;
    }

    /** Who to tell about the job's runs; {@code null} (the default) for nobody. */
    default NotificationSettings notification() {
        return null;
    }

    /** The group the job belongs to; {@code null} (the default) for none. */
    default JobGroup group() {
        return null;
    }

    /** The parameters a run of the job can be given; none by default. */
    default JobParameters parameters() {
        return JobParameters.NONE;
    }

    /** Timeout, what happens to a start while the job runs, and the jobs started after a run. */
    default RunPolicy runPolicy() {
        return RunPolicy.DEFAULT;
    }

    /** Runs once per job instance before any task starts; may be {@code null}. */
    default JobInstancePreExecuteCallback preExecuteCallback() {
        return null;
    }

    /**
     * Retry policy for this job's tasks; {@code null} (the default) uses the {@code kheya.task.*}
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
        rejectOptions(jobName(), options);
    }

    /** @throws InvalidRunRequestException if any option is set */
    static void rejectOptions(String jobName, RunOptions options) {
        if (options.dryRun()) {
            throw new InvalidRunRequestException("Job '" + jobName + "' does not support dry runs");
        }
        if (options.watermark() != null) {
            throw new InvalidRunRequestException("Job '" + jobName + "' is not incremental; it takes no watermark");
        }
        if (options.replayOf() != null) {
            throw new InvalidRunRequestException("Job '" + jobName + "' does not support replaying failed records");
        }
        if (options.resumeFrom() != null) {
            throw new InvalidRunRequestException("Job '" + jobName + "' cannot resume a run");
        }
    }
}
