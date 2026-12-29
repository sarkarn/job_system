package com.nns.job.system.service;

import com.nns.job.system.core.RunStatus;
import com.nns.job.system.core.error.JobAlreadyRunningException;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.db.repository.JobInstanceRepository;
import org.springframework.data.domain.Limit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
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

    private static final List<RunStatus> FINISHED = List.of(RunStatus.SUCCEEDED, RunStatus.PARTIAL, RunStatus.FAILED,
            RunStatus.CANCELLED);

    /** Tries to claim a job whose holder ends while we look; more tries than that means something is wrong. */
    private static final int CLAIM_TRIES = 5;

    private final JobInstanceRepository jobInstanceRepository;
    private final JdbcTemplate jdbc;

    public JobInstanceServiceImpl(JobInstanceRepository jobInstanceRepository, JdbcTemplate jdbc) {
        this.jobInstanceRepository = jobInstanceRepository;
        this.jdbc = jdbc;
    }

    @Override
    @Transactional
    public boolean startRun(JobInstance run, int queueCapacity, LongConsumer onCreated) {
        JobInstance saved = jobInstanceRepository.saveAndFlush(run);
        run.setId(saved.getId());
        String jobName = run.getJobName();
        for (int tries = 0; tries < CLAIM_TRIES; tries++) {
            // Of two runs claiming at once, the second waits for the first and inserts nothing. ON CONFLICT
            // rather than a key violation, which would abort the transaction before we can say who holds it.
            if (claim(jobName, saved.getId())) {
                jdbc.update("UPDATE job_instance SET heartbeat_at = CURRENT_TIMESTAMP WHERE id = ?", saved.getId());
                onCreated.accept(saved.getId());
                return true;
            }
            if (queueCapacity <= 0) {
                throw new JobAlreadyRunningException(jobName, runningRunId(jobName).orElse(null));
            }
            // Lock the claim, so the run holding it cannot end (and hand the job on) while we queue.
            List<Long> holder = jdbc.queryForList("SELECT run_id FROM job_lock WHERE job_name = ? FOR UPDATE",
                    Long.class, jobName);
            if (holder.isEmpty()) {
                continue; // it ended meanwhile: try to claim again
            }
            Integer queued = jdbc.queryForObject("SELECT COUNT(*) FROM job_instance WHERE job_name = ?"
                    + " AND status = 'QUEUED' AND id <> ?", Integer.class, jobName, saved.getId());
            if (queued != null && queued >= queueCapacity) {
                throw new JobAlreadyRunningException(jobName, holder.getFirst(), queueCapacity);
            }
            run.setStatus(RunStatus.QUEUED);
            run.setNodeId(null);
            jobInstanceRepository.save(run);
            return false;
        }
        throw new IllegalStateException("Could not claim or queue job '" + jobName + "' after " + CLAIM_TRIES + " tries");
    }

    private boolean claim(String jobName, Long runId) {
        return jdbc.update("INSERT INTO job_lock (job_name, run_id, claimed_at) VALUES (?, ?, CURRENT_TIMESTAMP)"
                + " ON CONFLICT DO NOTHING", jobName, runId) == 1;
    }

    @Override
    @Transactional
    public Optional<Long> finishRun(JobInstance run) {
        jobInstanceRepository.save(run);
        return releaseJob(run.getJobName(), run.getId());
    }

    @Override
    @Transactional
    public Optional<JobInstance> claimQueued(Long runId, String nodeId, String definitionHash, LongConsumer onClaimed) {
        Instant now = Instant.now();
        int updated = jdbc.update("UPDATE job_instance SET status = 'RUNNING', node_id = ?, definition_hash = ?,"
                        + " start_time = ?, last_updated_date = ?, heartbeat_at = CURRENT_TIMESTAMP"
                        + " WHERE id = ? AND status = 'QUEUED'"
                        + " AND EXISTS (SELECT 1 FROM job_lock l WHERE l.run_id = job_instance.id)",
                nodeId, definitionHash, Timestamp.from(now), Timestamp.from(now), runId);
        if (updated == 0) {
            return Optional.empty();
        }
        onClaimed.accept(runId);
        return jobInstanceRepository.findById(runId);
    }

    @Override
    @Transactional
    public QueuedEnd endQueued(Long runId, RunStatus status, String reason) {
        Instant now = Instant.now();
        String stored = reason.length() > 4000 ? reason.substring(0, 4000) : reason;
        int updated = jdbc.update("UPDATE job_instance SET status = ?, failure_reason = ?, end_time = ?,"
                        + " last_updated_date = ? WHERE id = ? AND status = 'QUEUED'",
                status.name(), stored, Timestamp.from(now), Timestamp.from(now), runId);
        if (updated == 0) {
            return new QueuedEnd(false, null);
        }
        String jobName = jdbc.queryForObject("SELECT job_name FROM job_instance WHERE id = ?", String.class, runId);
        return new QueuedEnd(true, releaseJob(jobName, runId).orElse(null));
    }

    @Override
    public List<Long> queuedClaimHolders() {
        return jdbc.queryForList("SELECT ji.id FROM job_instance ji JOIN job_lock l ON l.run_id = ji.id"
                + " WHERE ji.status = 'QUEUED' ORDER BY ji.id", Long.class);
    }

    @Override
    public int queuedCount(String jobName) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM job_instance WHERE job_name = ? AND status = 'QUEUED'",
                Integer.class, jobName);
        return count == null ? 0 : count;
    }

    @Override
    public List<Long> triggeredRuns(Long runId) {
        return jdbc.queryForList("SELECT id FROM job_instance WHERE triggered_by_run_id = ? ORDER BY id", Long.class, runId);
    }

    @Override
    public boolean ranSince(String jobName, Instant time) {
        // A run that ended before `time` was over by then; any other run was running at `time` or started later.
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM job_instance WHERE job_name = ?"
                + " AND dry_run = FALSE AND replay_of_id IS NULL AND (end_time IS NULL OR end_time >= ?)", Integer.class, jobName, Timestamp.from(time));
        return count != null && count > 0;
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
        // A run is given a node when it starts: a finished run without one was queued and never started.
        return jdbc.queryForList("SELECT id FROM job_instance WHERE job_name = ? AND dry_run = FALSE"
                        + " AND (node_id IS NOT NULL OR status IN ('RUNNING', 'QUEUED')) ORDER BY id DESC LIMIT 1",
                        Long.class, jobName).stream().findFirst().flatMap(jobInstanceRepository::findById);
    }

    @Override
    public List<JobInstance> recentRuns(String jobName, int limit) {
        return jobInstanceRepository.findByJobNameOrderByIdDesc(jobName, Limit.of(limit));
    }

    @Override
    public List<JobInstance> finishedRuns(String jobName, int limit, boolean includeDryRuns) {
        return includeDryRuns
                ? jobInstanceRepository.findByJobNameAndStatusInAndReplayOfIdIsNullOrderByIdDesc(jobName, FINISHED,
                Limit.of(limit))
                : jobInstanceRepository.findByJobNameAndStatusInAndReplayOfIdIsNullAndDryRunFalseOrderByIdDesc(jobName,
                FINISHED, Limit.of(limit));
    }

    @Override
    public Optional<JobInstance> lastRunWithStatus(String jobName, RunStatus status) {
        return jobInstanceRepository.findFirstByJobNameAndStatusAndReplayOfIdIsNullAndDryRunFalseOrderByIdDesc(jobName,
                status);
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
                + " WHERE ji.id = job_lock.run_id AND ji.status IN ('RUNNING', 'QUEUED'))");
    }

    @Override
    public Optional<Long> releaseJob(String jobName, Long runId) {
        if (jdbc.update("DELETE FROM job_lock WHERE job_name = ? AND run_id = ?", jobName, runId) == 0) {
            return Optional.empty();
        }
        // Starts that queued did so holding the claim's row lock, so none is missed between the delete and this.
        List<Long> next = jdbc.queryForList("SELECT id FROM job_instance WHERE job_name = ? AND status = 'QUEUED'"
                + " ORDER BY id LIMIT 1", Long.class, jobName);
        if (next.isEmpty()) {
            return Optional.empty();
        }
        claim(jobName, next.getFirst());
        return Optional.of(next.getFirst());
    }
}
