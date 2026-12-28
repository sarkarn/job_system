package com.nns.job.system.core;

/** What started a job run. */
public enum RunTrigger {
    /** The REST API. */
    API,
    /** The job's cron schedule. */
    SCHEDULE,
    /** Code calling JobRunner directly, e.g. a test or a command-line runner. */
    MANUAL,
    /** POST /api/runs/{id}/resume: carries on from a failed or cancelled run. */
    RESUME,
    /** POST /api/runs/{id}/replay: processes again the failed records of a run. */
    REPLAY
}
