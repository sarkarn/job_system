package com.nns.job.system.core.error;

/** No job is registered under the given code. */
public class JobNotFoundException extends RuntimeException {

    public JobNotFoundException(String jobCode) {
        super("Job '" + jobCode + "' not found");
    }
}
