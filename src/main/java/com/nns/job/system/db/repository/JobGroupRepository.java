package com.nns.job.system.db.repository;

import com.nns.job.system.db.entity.JobGroupEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface JobGroupRepository extends JpaRepository<JobGroupEntity, Long> {

    Optional<JobGroupEntity> findByCode(String code);
}
