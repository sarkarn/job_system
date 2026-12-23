package com.nns.job.system.service;

import com.nns.job.system.db.entity.JobTaskInstance;
import com.nns.job.system.db.repository.JobTaskInstanceRepository;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class JobTaskInstanceServiceImpl implements JobTaskInstanceService {

    private final JobTaskInstanceRepository jobTaskInstanceRepository;

    public JobTaskInstanceServiceImpl(JobTaskInstanceRepository jobTaskInstanceRepository) {
        this.jobTaskInstanceRepository = jobTaskInstanceRepository;
    }

    @Override
    public JobTaskInstance createJobTaskInstance(JobTaskInstance jobTaskInstance) {
        return jobTaskInstanceRepository.save(jobTaskInstance);
    }

    @Override
    public JobTaskInstance updateJobTaskInstance(JobTaskInstance jobTaskInstance) {
        return jobTaskInstanceRepository.save(jobTaskInstance);
    }

    @Override
    public List<JobTaskInstance> findByJobInstanceId(Long jobInstanceId) {
        return jobTaskInstanceRepository.findByJobInstanceId(jobInstanceId);
    }

    @Override
    public void deleteTaskInstanceOlderThanNinetyDays() {
        // Implemented as a scheduled clean-up in Phase 4 (plan item 4.6).
    }
}
