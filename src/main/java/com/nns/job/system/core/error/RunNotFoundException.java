package com.nns.job.system.core.error;

/** No run has this id. The API answers 404. */
public class RunNotFoundException extends RuntimeException {

    public RunNotFoundException(Long runId) {
        super("Run " + runId + " does not exist");
    }
}
