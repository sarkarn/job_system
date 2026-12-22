package com.nns.job.system.db.repository;

import com.nns.job.system.db.entity.JobEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface JobRepository extends JpaRepository<JobEntity, Long> {

    Optional<JobEntity> findByCode(String code);
}
