package io.github.sarkarn.kheya.db.repository;

import io.github.sarkarn.kheya.db.entity.JobTaskInstance;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface JobTaskInstanceRepository extends JpaRepository<JobTaskInstance, Long> {

    List<JobTaskInstance> findByJobInstanceId(Long jobInstanceId);
}
