package com.nns.job.system.service;

import com.nns.job.system.core.RunStatus;
import com.nns.job.system.core.error.JobAlreadyRunningException;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.db.repository.JobInstanceRepository;
import org.springframework.data.domain.Limit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.LongConsumer;

@Service
public class JobInstanceServiceImpl implements JobInstanceService {

    private final JobInstanceRepository jobInstanceRepository;
    private final JdbcTemplate jdbc;

    public JobInstanceServiceImpl(JobInstanceRepository jobInstanceRepository, JdbcTemplate jdbc) {
        this.jobInstanceRepository = jobInstanceRepository;
        this.jdbc = jdbc;
    }

    @Override
    @Transactional
    public JobInstance startRun(JobInstance run, String jobCode, LongConsumer onCreated) {
        JobInstance saved = jobInstanceRepository.saveAndFlush(run);
        run.setId(saved.getId());
        // Atomic on every database: of two runs claiming at once, the second sees the first's id and updates nothing.
        int claimed = jdbc.update("UPDATE job SET running_instance_id = ? WHERE id = ? AND running_instance_id IS NULL",
                saved.getId(), run.getJobId());
        if (claimed == 0) {
            throw new JobAlreadyRunningException(jobCode, runningRunId(run.getJobId()).orElse(null));
        }
        onCreated.accept(saved.getId());
        return run;
    }

    @Override
    @Transactional
    public JobInstance finishRun(JobInstance run) {
        jobInstanceRepository.save(run);
        releaseJob(run.getJobId(), run.getId());
        return run;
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
    public List<JobInstance> recentRuns(Long jobId, int limit) {
        return jobInstanceRepository.findByJobIdOrderByIdDesc(jobId, Limit.of(limit));
    }

    @Override
    public List<JobInstance> findByStatus(RunStatus status) {
        return jobInstanceRepository.findByStatus(status);
    }

    @Override
    public Optional<String> lastWatermark(Long jobId) {
        return jobInstanceRepository.findFirstByJobIdAndDryRunFalseAndNewWatermarkIsNotNullOrderByIdDesc(jobId)
                .map(JobInstance::getNewWatermark);
    }

    @Override
    public Optional<Long> runningRunId(Long jobId) {
        return jdbc.queryForList("SELECT running_instance_id FROM job WHERE id = ?", Long.class, jobId).stream()
                .filter(java.util.Objects::nonNull).findFirst();
    }

    @Override
    @Transactional
    public boolean failIfRunning(Long runId, String reason) {
        int updated = jdbc.update("UPDATE job_instance SET status = 'FAILED' WHERE id = ? AND status = 'RUNNING'", runId);
        if (updated == 0) {
            return false;
        }
        JobInstance run = jobInstanceRepository.findById(runId).orElseThrow();
        Instant now = Instant.now();
        run.setStatus(RunStatus.FAILED);
        run.setFailureReason(reason);
        run.setEndTime(now);
        run.setLastModifiedDateTime(now);
        jobInstanceRepository.save(run);
        releaseJob(run.getJobId(), runId);
        return true;
    }

    @Override
    public int releaseOrphanClaims() {
        return jdbc.update("UPDATE job SET running_instance_id = NULL WHERE running_instance_id IS NOT NULL"
                + " AND NOT EXISTS (SELECT 1 FROM job_instance ji WHERE ji.id = job.running_instance_id"
                + " AND ji.status = 'RUNNING')");
    }

    @Override
    public void releaseJob(Long jobId, Long runId) {
        jdbc.update("UPDATE job SET running_instance_id = NULL WHERE id = ? AND running_instance_id = ?", jobId, runId);
    }
}
