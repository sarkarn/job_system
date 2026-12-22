package com.nns.job.system.core.error;

/** The job exists but is switched off (JOB.IS_ACTIVE is not 'Y'). */
public class JobInactiveException extends RuntimeException {

    public JobInactiveException(String jobCode) {
        super("Job '" + jobCode + "' is not active");
    }
}
