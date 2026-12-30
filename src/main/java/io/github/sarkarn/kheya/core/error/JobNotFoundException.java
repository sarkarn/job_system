package io.github.sarkarn.kheya.core.error;

/** No job is registered under the given code. */
public class JobNotFoundException extends RuntimeException {

    public JobNotFoundException(String jobName) {
        super("Job '" + jobName + "' not found");
    }
}
