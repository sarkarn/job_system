package io.github.sarkarn.kheya.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

/** Reads the write log (JOB_WRITE_LOG) of a run. */
@Service
public class WriteLogService {

    /**
     * A record or batch that failed.
     *
     * @param payload the source record as JSON; only when the job logs payloads
     */
    public record FailedWrite(long id, int pageNo, String scope, String stage, String recordKey, int recordCount,
                              String errorMessage, String payload, Instant createdAt) {
    }

    private final JdbcTemplate jdbc;

    public WriteLogService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The run's failed records and batches, oldest first. */
    public List<FailedWrite> failures(Long runId, int limit) {
        return jdbc.query("""
                SELECT id, page_no, scope, stage, record_key, record_count, error_message, payload, created_at
                  FROM job_write_log WHERE job_instance_id = ? AND status = 'FAILED' ORDER BY id LIMIT ?""",
                (rs, row) -> new FailedWrite(rs.getLong("id"), rs.getInt("page_no"), rs.getString("scope"),
                        rs.getString("stage"), rs.getString("record_key"), rs.getInt("record_count"),
                        rs.getString("error_message"), rs.getString("payload"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()),
                runId, limit);
    }

    /** How many of the run's failed records were logged with their source record, so they can be replayed. */
    public long replayableCount(Long runId) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM job_write_log WHERE job_instance_id = ?"
                + " AND status = 'FAILED' AND scope = 'RECORD' AND payload IS NOT NULL", Long.class, runId);
        return count == null ? 0 : count;
    }

    public long failureCount(Long runId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM job_write_log WHERE job_instance_id = ? AND status = 'FAILED'", Long.class, runId);
        return count == null ? 0 : count;
    }
}
