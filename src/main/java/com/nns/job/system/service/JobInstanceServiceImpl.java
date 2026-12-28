package com.nns.job.system.service;

import com.nns.job.system.core.RunStatus;
import com.nns.job.system.core.error.JobAlreadyRunningException;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.db.repository.JobInstanceRepository;
import org.springframework.data.domain.Limit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
    public JobInstance startRun(JobInstance run, String jobName, LongConsumer onCreated) {
        JobInstance saved = jobInstanceRepository.saveAndFlush(run);
        run.setId(saved.getId());
        // Of two runs claiming at once, the second waits for the first and inserts nothing. ON CONFLICT
        // rather than a key violation, which would abort the transaction before we can say who holds it.
        int claimed = jdbc.update("INSERT INTO job_lock (job_name, run_id, claimed_at) VALUES (?, ?, CURRENT_TIMESTAMP)"
                + " ON CONFLICT DO NOTHING", run.getJobName(), saved.getId());
        if (claimed == 0) {
            throw new JobAlreadyRunningException(jobName, runningRunId(run.getJobName()).orElse(null));
        }
        jdbc.update("UPDATE job_instance SET heartbeat_at = CURRENT_TIMESTAMP WHERE id = ?", saved.getId());
        onCreated.accept(saved.getId());
        return run;
    }

    @Override
    @Transactional
    public JobInstance finishRun(JobInstance run) {
        jobInstanceRepository.save(run);
        releaseJob(run.getJobName(), run.getId());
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
    public Optional<JobInstance> findLatestRun(String jobName) {
        return jobInstanceRepository.findFirstByJobNameAndDryRunFalseOrderByIdDesc(jobName);
    }

    @Override
    public List<JobInstance> recentRuns(String jobName, int limit) {
        return jobInstanceRepository.findByJobNameOrderByIdDesc(jobName, Limit.of(limit));
    }

    @Override
    public List<JobInstance> findByStatus(RunStatus status) {
        return jobInstanceRepository.findByStatus(status);
    }

    @Override
    public Optional<String> lastWatermark(String jobName) {
        return jobInstanceRepository.findFirstByJobNameAndDryRunFalseAndNewWatermarkIsNotNullOrderByIdDesc(jobName)
                .map(JobInstance::getNewWatermark);
    }

    @Override
    public Optional<Long> runningRunId(String jobName) {
        return jdbc.queryForList("SELECT run_id FROM job_lock WHERE job_name = ?", Long.class, jobName).stream()
                .filter(java.util.Objects::nonNull).findFirst();
    }

    @Override
    @Transactional
    public boolean failIfAbandoned(Long runId, String reason, String thisNode, Duration heartbeatTimeout) {
        // Database time on both sides, so clocks that differ between nodes do not matter.
        OffsetDateTime dbNow = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP", OffsetDateTime.class);
        int updated = jdbc.update("UPDATE job_instance SET status = 'FAILED' WHERE id = ? AND status = 'RUNNING'"
                        + " AND (node_id IS NULL OR node_id = ? OR heartbeat_at IS NULL OR heartbeat_at < ?)",
                runId, thisNode, dbNow.minus(heartbeatTimeout));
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
        releaseJob(run.getJobName(), runId);
        return true;
    }

    @Override
    public void heartbeat(Collection<Long> runIds) {
        if (!runIds.isEmpty()) {
            jdbc.update("UPDATE job_instance SET heartbeat_at = CURRENT_TIMESTAMP WHERE status = 'RUNNING' AND id IN ("
                    + placeholders(runIds) + ")", runIds.toArray());
        }
    }

    @Override
    public Map<Long, String> cancelRequests(Collection<Long> runIds) {
        Map<Long, String> requests = new HashMap<>();
        if (!runIds.isEmpty()) {
            jdbc.query("SELECT id, cancel_requested FROM job_instance WHERE cancel_requested IS NOT NULL AND id IN ("
                            + placeholders(runIds) + ")",
                    row -> {
                        requests.put(row.getLong(1), row.getString(2));
                    }, runIds.toArray());
        }
        return requests;
    }

    @Override
    public boolean requestCancel(Long runId, String reason) {
        String stored = reason.length() > 500 ? reason.substring(0, 500) : reason;
        return jdbc.update("UPDATE job_instance SET cancel_requested = ? WHERE id = ? AND status = 'RUNNING'",
                stored, runId) == 1;
    }

    private static String placeholders(Collection<?> values) {
        return String.join(",", Collections.nCopies(values.size(), "?"));
    }

    @Override
    public int releaseOrphanClaims() {
        return jdbc.update("DELETE FROM job_lock WHERE NOT EXISTS (SELECT 1 FROM job_instance ji"
                + " WHERE ji.id = job_lock.run_id AND ji.status = 'RUNNING')");
    }

    @Override
    public void releaseJob(String jobName, Long runId) {
        jdbc.update("DELETE FROM job_lock WHERE job_name = ? AND run_id = ?", jobName, runId);
    }
}
