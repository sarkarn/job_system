package io.github.sarkarn.kheya.core;

/** What started a job run. */
public enum RunTrigger {
    /** The REST API. */
    API,
    /** The job's cron schedule. */
    SCHEDULE,
    /** Code calling JobRunner directly, e.g. a test or a command-line runner. */
    MANUAL,
    /** POST /api/v1/runs/{id}/resume: carries on from a failed or cancelled run. */
    RESUME,
    /** POST /api/v1/runs/{id}/replay: processes again the failed records of a run. */
    REPLAY,
    /** Another job's run ended, and that job's onSuccess, onPartial or onFailure names this one. */
    CHAIN,
    /** A schedule slot missed while no node was running, run at startup ("catchUp": true). */
    CATCH_UP
}
