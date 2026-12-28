package com.nns.job.system.core.error;

/** The job exists but is switched off ("enabled": false in its definition). */
public class JobInactiveException extends RuntimeException {

    public JobInactiveException(String jobName) {
        super("Job '" + jobName + "' is not active");
    }
}
