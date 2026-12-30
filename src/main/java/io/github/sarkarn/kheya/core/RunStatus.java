package io.github.sarkarn.kheya.core;

/** Status of a job instance or a task instance. */
public enum RunStatus {
    /** Waiting for its job: the job was running and queues starts ("onOverlap": "queue"). Runs only, not tasks. */
    QUEUED,
    RUNNING,
    /** Finished, and every record was processed. */
    SUCCEEDED,
    /** Finished, but some records failed (see records_failed). */
    PARTIAL,
    /** Did not finish. */
    FAILED,
    /** Stopped on request (POST /api/v1/runs/{id}/cancel, a run time limit, or shutdown). */
    CANCELLED;

    /** Whether the run has ended. */
    public boolean finished() {
        return this != RUNNING && this != QUEUED;
    }
}
