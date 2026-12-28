package com.nns.job.system.core;

import com.nns.job.system.db.entity.JobInstance;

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

    /** A task, page read or batch write of the job is about to be tried again after {@code error}. */
    default void retrying(String jobName, Throwable error) {
    }
}
