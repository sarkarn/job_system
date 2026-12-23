package com.nns.job.system.core;

/** Status of a job instance or a task instance. */
public enum RunStatus {
    RUNNING,
    /** Finished, and every record was processed. */
    SUCCEEDED,
    /** Finished, but some records failed (see records_failed). */
    PARTIAL,
    /** Did not finish. */
    FAILED,
    /** Stopped on request (POST /api/runs/{id}/cancel, a run time limit, or shutdown). */
    CANCELLED;

    /** Whether the run has ended. */
    public boolean finished() {
        return this != RUNNING;
    }
}
