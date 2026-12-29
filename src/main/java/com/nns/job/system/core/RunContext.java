package com.nns.job.system.core;

/**
 * What a job's tasks are created for: one run of the job.
 *
 * @param scheduledFor the schedule slot the run is for (scheduled and catch-up runs); {@code null}
 *                     otherwise. A late run can use it to process the period it was meant for.
 */
public record RunContext(Long jobInstanceId, String jobName, RunOptions options, java.time.Instant scheduledFor) {

    public RunContext(Long jobInstanceId, String jobName, RunOptions options) {
        this(jobInstanceId, jobName, options, null);
    }
}
