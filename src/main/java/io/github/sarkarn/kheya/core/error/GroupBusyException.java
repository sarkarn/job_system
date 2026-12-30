package io.github.sarkarn.kheya.core.error;

/** The job's group already runs as many jobs as its maxConcurrent allows, and the start cannot wait. */
public class GroupBusyException extends RuntimeException {

    public GroupBusyException(String jobName, String group, int maxConcurrent) {
        super("Job '" + jobName + "' cannot start: its group '" + group + "' already runs " + maxConcurrent
                + " job(s) (maxConcurrent " + maxConcurrent + ")");
    }

    public GroupBusyException(String jobName, String group, int maxConcurrent, int queueLimit) {
        super("Job '" + jobName + "' cannot start: its group '" + group + "' already runs " + maxConcurrent
                + " job(s) (maxConcurrent " + maxConcurrent + ") and the job's queue is full (queueLimit "
                + queueLimit + ")");
    }
}
