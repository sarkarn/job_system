package io.github.sarkarn.kheya.audit;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Table JOB_AUDIT: who changed what through the API. */
@Service
public class AuditLog {

    static final int MAX_DETAILS = 1000;

    private final JdbcTemplate jdbc;

    public AuditLog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void record(String actor, String action, String jobName, Long runId, int outcome, String details) {
        String stored = details == null || details.length() <= MAX_DETAILS ? details : details.substring(0, MAX_DETAILS);
        jdbc.update("INSERT INTO job_audit (audited_at, actor, action, job_name, run_id, outcome, details)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?)",
                Timestamp.from(Instant.now()), actor, action, jobName, runId, outcome, stored);
    }

    /** The latest entries, newest first, optionally for one job and since a time. */
    public List<AuditEntry> find(String jobName, Instant since, int limit) {
        StringBuilder sql = new StringBuilder("SELECT id, audited_at, actor, action, job_name, run_id, outcome, details"
                + " FROM job_audit WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (jobName != null) {
            sql.append(" AND job_name = ?");
            args.add(jobName);
        }
        if (since != null) {
            sql.append(" AND audited_at >= ?");
            args.add(Timestamp.from(since));
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), (rs, row) -> new AuditEntry(rs.getLong("id"),
                rs.getTimestamp("audited_at").toInstant(), rs.getString("actor"), rs.getString("action"),
                rs.getString("job_name"), (Long) rs.getObject("run_id", Long.class), rs.getInt("outcome"),
                rs.getString("details")), args.toArray());
    }

    /** Deletes entries older than {@code before}. @return how many */
    public int deleteBefore(Instant before) {
        return jdbc.update("DELETE FROM job_audit WHERE audited_at < ?", Timestamp.from(before));
    }
}
