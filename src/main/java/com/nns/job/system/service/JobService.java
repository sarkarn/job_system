package com.nns.job.system.service;

import com.nns.job.system.core.error.JobNotFoundException;
import com.nns.job.system.db.entity.JobEntity;

public interface JobService {

    /** @throws JobNotFoundException if no JOB row has this code */
    JobEntity getByCode(String jobCode);

    /** @throws IllegalStateException if no JOB row has this id */
    JobEntity getById(Long jobId);

    /**
     * Adds a JOB row for this code, active and in the default group, if there isn't one.
     * An existing row is left as it is, so a job switched off in the database stays off.
     */
    JobEntity registerIfMissing(String jobCode, String jobName, String jobType);
}
