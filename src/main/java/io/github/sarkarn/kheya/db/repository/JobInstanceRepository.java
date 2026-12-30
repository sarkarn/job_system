package io.github.sarkarn.kheya.db.repository;

import io.github.sarkarn.kheya.core.RunStatus;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface JobInstanceRepository extends JpaRepository<JobInstance, Long> {

    /** The job's most recent run that was not a dry run. */

    List<JobInstance> findByJobNameOrderByIdDesc(String jobName, Limit limit);

    List<JobInstance> findByStatus(RunStatus status);

    List<JobInstance> findByJobNameAndStatusInAndReplayOfIdIsNullOrderByIdDesc(String jobName,
                                                                              Collection<RunStatus> statuses,
                                                                              Limit limit);

    List<JobInstance> findByJobNameAndStatusInAndReplayOfIdIsNullAndDryRunFalseOrderByIdDesc(String jobName,
                                                                                            Collection<RunStatus> statuses,
                                                                                            Limit limit);

    Optional<JobInstance> findFirstByJobNameAndStatusAndReplayOfIdIsNullAndDryRunFalseOrderByIdDesc(String jobName,
                                                                                                   RunStatus status);

    /** The job's most recent run that set a watermark (only SUCCEEDED and PARTIAL runs do). */
    Optional<JobInstance> findFirstByJobNameAndDryRunFalseAndNewWatermarkIsNotNullOrderByIdDesc(String jobName);

    /** The job's run started by the API request with this Idempotency-Key. */
    Optional<JobInstance> findByJobNameAndRequestKey(String jobName, String requestKey);
}
