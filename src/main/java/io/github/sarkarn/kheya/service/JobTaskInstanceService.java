package io.github.sarkarn.kheya.service;

import io.github.sarkarn.kheya.db.entity.JobTaskInstance;

import java.util.List;

public interface JobTaskInstanceService {

    JobTaskInstance createJobTaskInstance(JobTaskInstance jobTaskInstance);

    JobTaskInstance updateJobTaskInstance(JobTaskInstance jobTaskInstance);

    List<JobTaskInstance> findByJobInstanceId(Long jobInstanceId);

    /** Saves only the task's progress and progress message. */
    default void saveProgress(JobTaskInstance task) {
    }
}
