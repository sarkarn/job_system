package com.nns.job.system.core.error;

/** The run's failed records cannot be replayed. The API answers 409. */
public class RunNotReplayableException extends RuntimeException {

    public RunNotReplayableException(Long runId, String reason) {
        super("Run " + runId + " cannot be replayed: " + reason);
    }
}
