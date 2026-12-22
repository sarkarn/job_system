package com.nns.job.system.service;

import com.nns.job.system.db.entity.JobTaskInstance;

public interface JobTaskInstanceService {

    JobTaskInstance createJobTaskInstance(JobTaskInstance jobTaskInstance);

    JobTaskInstance updateJobTaskInstance(JobTaskInstance jobTaskInstance);

    void deleteTaskInstanceOlderThanNinetyDays();
}
