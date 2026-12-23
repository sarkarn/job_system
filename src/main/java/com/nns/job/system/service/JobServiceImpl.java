package com.nns.job.system.service;

import com.nns.job.system.core.error.JobNotFoundException;
import com.nns.job.system.db.entity.JobEntity;
import com.nns.job.system.db.entity.JobGroupEntity;
import com.nns.job.system.db.repository.JobGroupRepository;
import com.nns.job.system.db.repository.JobRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

@Slf4j
@Service
public class JobServiceImpl implements JobService {

    private final JobRepository jobRepository;
    private final JobGroupRepository jobGroupRepository;

    public JobServiceImpl(JobRepository jobRepository, JobGroupRepository jobGroupRepository) {
        this.jobRepository = jobRepository;
        this.jobGroupRepository = jobGroupRepository;
    }

    @Override
    @Transactional(readOnly = true)
    public JobEntity getByCode(String jobCode) {
        return jobRepository.findByCode(jobCode).orElseThrow(() -> new JobNotFoundException(jobCode));
    }

    @Override
    public JobEntity getById(Long jobId) {
        return jobRepository.findById(jobId).orElseThrow(() -> new IllegalStateException("No job with id " + jobId));
    }

    @Override
    @Transactional
    public JobEntity registerIfMissing(String jobCode, String jobName, String jobType) {
        return jobRepository.findByCode(jobCode).orElseGet(() -> {
            JobGroupEntity group = jobGroupRepository.findByCode(JobGroupEntity.DEFAULT_CODE)
                    .orElseThrow(() -> new IllegalStateException(
                            "Job group '" + JobGroupEntity.DEFAULT_CODE + "' is missing; check the database migrations"));
            JobEntity job = new JobEntity();
            job.setJobGroupId(group.getId());
            job.setCode(jobCode);
            job.setName(jobName);
            job.setType(jobType);
            job.setIsActive("Y");
            job.setLastModifiedBy("system");
            job.setLastModifiedDateTime(Instant.now());
            log.info("Registering job '{}'", jobCode);
            return jobRepository.save(job);
        });
    }
}
