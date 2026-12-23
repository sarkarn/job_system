package com.nns.job.system.db.repository;

import com.nns.job.system.db.entity.JobInstance;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface JobInstanceRepository extends JpaRepository<JobInstance, Long> {

    /** The job's most recent run that was not a dry run. */
    Optional<JobInstance> findFirstByJobIdAndDryRunFalseOrderByIdDesc(Long jobId);

    /** The job's most recent run that set a watermark (only SUCCEEDED and PARTIAL runs do). */
    Optional<JobInstance> findFirstByJobIdAndDryRunFalseAndNewWatermarkIsNotNullOrderByIdDesc(Long jobId);
}
