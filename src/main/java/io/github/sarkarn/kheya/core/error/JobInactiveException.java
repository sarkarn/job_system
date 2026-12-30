package io.github.sarkarn.kheya.core.error;

/** The job exists but is switched off ("enabled": false in its definition). */
public class JobInactiveException extends RuntimeException {

    public JobInactiveException(String jobName) {
        super("Job '" + jobName + "' is not active");
    }

    /** The job is switched off because its group is. */
    public JobInactiveException(String jobName, String group) {
        super("Job '" + jobName + "' is not active: its group '" + group + "' is switched off");
    }

    /** Why a job that is not enabled is not: switched off itself, or through its group. */
    public static JobInactiveException of(io.github.sarkarn.kheya.core.JobFactory job) {
        io.github.sarkarn.kheya.core.JobGroup group = job.group();
        return group != null && !group.enabled() ? new JobInactiveException(job.jobName(), group.name())
                : new JobInactiveException(job.jobName());
    }
}
