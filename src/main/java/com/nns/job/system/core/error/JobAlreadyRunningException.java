package com.nns.job.system.core.error;

/** The job has a run in progress, and a job runs once at a time. The API answers 409. */
public class JobAlreadyRunningException extends RuntimeException {

    private final Long runningRunId;

    public JobAlreadyRunningException(String jobCode, Long runningRunId) {
        super("Job '" + jobCode + "' is already running" + (runningRunId == null ? "" : " (run " + runningRunId + ")"));
        this.runningRunId = runningRunId;
    }

    public Long getRunningRunId() {
        return runningRunId;
    }
}
