package com.nns.job.system.core;

/** What started a job run. */
public enum RunTrigger {
    /** The REST API. */
    API,
    /** The scheduler (Phase 4). */
    SCHEDULE,
    /** Code calling JobRunner directly, e.g. a test or a command-line runner. */
    MANUAL,
    /** POST /api/runs/{id}/resume: carries on from a failed run. */
    RESUME
}
