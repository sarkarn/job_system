package com.nns.job.system.service;

import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.db.repository.JobInstanceRepository;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
public class JobInstanceServiceImpl implements JobInstanceService {

    private final JobInstanceRepository jobInstanceRepository;

    public JobInstanceServiceImpl(JobInstanceRepository jobInstanceRepository) {
        this.jobInstanceRepository = jobInstanceRepository;
    }

    @Override
    public JobInstance createJobInstance(JobInstance jobInstance) {
        return jobInstanceRepository.save(jobInstance);
    }

    @Override
    public JobInstance updateJobInstance(JobInstance jobInstance) {
        return jobInstanceRepository.save(jobInstance);
    }

    @Override
    public Optional<JobInstance> findById(Long id) {
        return jobInstanceRepository.findById(id);
    }

    @Override
    public Optional<JobInstance> findLatestRun(Long jobId) {
        return jobInstanceRepository.findFirstByJobIdAndDryRunFalseOrderByIdDesc(jobId);
    }

    @Override
    public Optional<String> lastWatermark(Long jobId) {
        return jobInstanceRepository.findFirstByJobIdAndDryRunFalseAndNewWatermarkIsNotNullOrderByIdDesc(jobId)
                .map(JobInstance::getNewWatermark);
    }

    @Override
    public void deleteJobInstanceOlderThanNinetyDays() {
        // Implemented as a scheduled clean-up in Phase 4 (plan item 4.6).
    }
}
