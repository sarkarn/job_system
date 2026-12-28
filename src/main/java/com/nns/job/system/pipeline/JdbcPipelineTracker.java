package com.nns.job.system.pipeline;

import com.nns.job.system.db.entity.JobTaskInstance;
import com.nns.job.system.service.JobInstanceService;
import com.nns.job.system.service.JobService;
import com.nns.job.system.service.JobTaskInstanceService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Keeps pipeline state in the application's database. */
@Component
public class JdbcPipelineTracker implements PipelineTracker {

    private static final String INSERT_WRITE_LOG = """
            INSERT INTO job_write_log (job_instance_id, job_task_instance_id, page_no, scope, stage, status,
                                       record_key, record_count, error_message, payload, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""";

    private final JdbcTemplate jdbc;
    private final JobService jobs;
    private final JobInstanceService runs;
    private final JobTaskInstanceService tasks;

    public JdbcPipelineTracker(JdbcTemplate jdbc, JobService jobs, JobInstanceService runs, JobTaskInstanceService tasks) {
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.runs = runs;
        this.tasks = tasks;
    }

    @Override
    public Optional<String> lastWatermark(String jobCode) {
        return runs.lastWatermark(jobs.getByCode(jobCode).getId());
    }

    @Override
    public void logWrites(List<WriteLogEntry> entries) {
        if (entries.isEmpty()) {
            return;
        }
        jdbc.batchUpdate(INSERT_WRITE_LOG, entries, 500, (statement, entry) -> {
            statement.setObject(1, entry.jobInstanceId());
            statement.setObject(2, entry.jobTaskInstanceId());
            statement.setInt(3, entry.pageNo());
            statement.setString(4, entry.scope().name());
            statement.setString(5, entry.stage().name());
            statement.setString(6, entry.status().name());
            statement.setString(7, cut(entry.recordKey(), 500));
            statement.setInt(8, entry.recordCount());
            statement.setString(9, cut(entry.errorMessage(), 4000));
            statement.setString(10, entry.payload());
            statement.setTimestamp(11, Timestamp.from(entry.createdAt() != null ? entry.createdAt() : Instant.now()));
        });
    }

    @Override
    public List<ReplayReader.LoggedRecord> failedRecords(Long runId, long afterId, int limit) {
        return jdbc.query("""
                SELECT id, payload FROM job_write_log
                 WHERE job_instance_id = ? AND status = 'FAILED' AND scope = 'RECORD' AND payload IS NOT NULL
                   AND id > ? ORDER BY id LIMIT ?""",
                (rs, row) -> new ReplayReader.LoggedRecord(rs.getLong("id"), rs.getString("payload")),
                runId, afterId, limit);
    }

    @Override
    public void checkpoint(JobTaskInstance task, String checkpoint, long read, long loaded, long failed, int pages) {
        if (task == null) {
            return;
        }
        task.setCheckpoint(checkpoint);
        task.setRecordsRead(read);
        task.setRecordsLoaded(loaded);
        task.setRecordsFailed(failed);
        task.setPages(pages);
        task.setLastModifiedDateTime(Instant.now());
        tasks.updateJobTaskInstance(task);
    }

    private static String cut(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max);
    }
}
