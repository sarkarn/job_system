package com.nns.job.system.service;

import com.nns.job.system.db.entity.JobTaskInstance;

import java.util.List;

public interface JobTaskInstanceService {

    JobTaskInstance createJobTaskInstance(JobTaskInstance jobTaskInstance);

    JobTaskInstance updateJobTaskInstance(JobTaskInstance jobTaskInstance);

    void deleteTaskInstanceOlderThanNinetyDays();

    List<JobTaskInstance> findByJobInstanceId(Long jobInstanceId);
}
