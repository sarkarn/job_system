package io.github.sarkarn.kheya.core.error;

/** No run has this id. The API answers 404. */
public class RunNotFoundException extends RuntimeException {

    public RunNotFoundException(Long runId) {
        super("Run " + runId + " does not exist");
    }

    /** The run exists, but what was asked about it does not. */
    public RunNotFoundException(Long runId, String reason) {
        super("Run " + runId + ": " + reason);
    }
}
