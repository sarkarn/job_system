package io.github.sarkarn.kheya.core.error;

/**
 * A start was asked for with an Idempotency-Key that already started a run of the job, but with
 * other parameters or options. The API answers 422.
 */
public class IdempotencyKeyReusedException extends RuntimeException {

    public IdempotencyKeyReusedException(String jobName, Long runId) {
        super("Idempotency-Key was already used to start run " + runId + " of job '" + jobName
                + "' with other parameters or options; use a new key for a different request");
    }
}
