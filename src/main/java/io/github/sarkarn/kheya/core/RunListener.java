package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.db.entity.JobInstance;

/**
 * Hears about runs (metrics, notifications). Called on the run's own thread; an exception from a
 * listener is logged and never changes the run.
 */
public interface RunListener {

    default void runStarted(JobFactory job, JobInstance run) {
    }

    /** The run has ended and its end is saved. */
    default void runFinished(JobFactory job, JobInstance run) {
    }

    /**
     * An automatic start of the job (schedule, catch-up or chain) could not happen.
     *
     * @param job    the job, or {@code null} if no job has that name any more
     * @param reason why, for people; holds no record data
     */
    default void launchFailed(String jobName, JobFactory job, RunTrigger trigger, String reason) {
    }

    /** A task, page read or batch write of the job is about to be tried again after {@code error}. */
    default void retrying(String jobName, Throwable error) {
    }
}
