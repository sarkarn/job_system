package io.github.sarkarn.kheya.core.error;

/** The run is not in progress in this application, so it cannot be cancelled. The API answers 409. */
public class RunNotCancellableException extends RuntimeException {

    public RunNotCancellableException(Long runId, String reason) {
        super("Run " + runId + " cannot be cancelled: " + reason);
    }
}
