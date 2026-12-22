package com.nns.job.system.db.repository;

import com.nns.job.system.db.entity.JobInstance;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface JobInstanceRepository extends JpaRepository<JobInstance, Long> {
}
