package io.github.sarkarn.kheya.core.error;

/** The run exists but cannot be resumed in its current state. The API answers 409. */
public class RunNotResumableException extends RuntimeException {

    public RunNotResumableException(Long runId, String reason) {
        super("Run " + runId + " cannot be resumed: " + reason);
    }
}
