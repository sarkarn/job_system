package com.nns.job.system.service;

import com.nns.job.system.db.entity.JobInstance;

import java.util.Optional;

public interface JobInstanceService {

    public JobInstance createJobInstance(JobInstance jobInstance);

    public JobInstance updateJobInstance(JobInstance jobInstance);

    public void deleteJobInstanceOlderThanNinetyDays();

    Optional<JobInstance> findById(Long id);

    /** The job's most recent run, dry runs left out. */
    Optional<JobInstance> findLatestRun(Long jobId);

    /** Where the job's next incremental run starts: the watermark of its latest SUCCEEDED or PARTIAL run. */
    Optional<String> lastWatermark(Long jobId);

}
