package io.github.sarkarn.kheya.core;

import java.time.Instant;

/**
 * Where a run came from, beyond its trigger.
 *
 * @param triggeredByRunId the run whose end started this one (a chain), or {@code null}
 * @param scheduledFor     the schedule slot it is for (a scheduled or catch-up run), or {@code null}
 * @param requestKey       the Idempotency-Key of the API request that started it, or {@code null}
 */
public record RunOrigin(Long triggeredByRunId, Instant scheduledFor, String requestKey) {

    public static final RunOrigin NONE = new RunOrigin(null, null, null);

    public RunOrigin(Long triggeredByRunId, Instant scheduledFor) {
        this(triggeredByRunId, scheduledFor, null);
    }

    public static RunOrigin chainedFrom(Long runId) {
        return new RunOrigin(runId, null);
    }

    public static RunOrigin slot(Instant scheduledFor) {
        return new RunOrigin(null, scheduledFor);
    }

    /** A run started by an API request with this Idempotency-Key. */
    public static RunOrigin request(String requestKey) {
        return new RunOrigin(null, null, requestKey);
    }
}
