package io.github.sarkarn.kheya.core.error;

/** The job has a run in progress, and a job runs once at a time. The API answers 409. */
public class JobAlreadyRunningException extends RuntimeException {

    private final Long runningRunId;

    public JobAlreadyRunningException(String jobName, Long runningRunId) {
        super("Job '" + jobName + "' is already running" + (runningRunId == null ? "" : " (run " + runningRunId + ")"));
        this.runningRunId = runningRunId;
    }

    /** The job is running and as many runs as its queueLimit are already waiting. */
    public JobAlreadyRunningException(String jobName, Long runningRunId, int queueLimit) {
        super("Job '" + jobName + "' is already running" + (runningRunId == null ? "" : " (run " + runningRunId + ")")
                + " and its queue is full (queueLimit " + queueLimit + ")");
        this.runningRunId = runningRunId;
    }

    public Long getRunningRunId() {
        return runningRunId;
    }
}
