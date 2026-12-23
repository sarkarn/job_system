package com.nns.job.system.core;

/** What a job's tasks are created for: one run of the job. */
public record RunContext(Long jobInstanceId, String jobCode, RunOptions options) {
}
