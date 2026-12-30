package io.github.sarkarn.kheya.db.entity;

import io.github.sarkarn.kheya.core.RunStatus;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

@Setter
@Getter
@Entity
@Table(name = "JOB_TASK_INSTANCE")
@NoArgsConstructor
public class JobTaskInstance {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    @Column(name = "JOB_INSTANCE_ID", nullable = false)
    private Long jobInstanceId;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "STATUS", nullable = false)
    private RunStatus status;

    /** Attempts made, including the first. */
    @Column(name = "ATTEMPTS", nullable = false)
    private int attempts;

    @Column(name = "RECORDS_READ", nullable = false)
    private long recordsRead;

    @Column(name = "RECORDS_LOADED", nullable = false)
    private long recordsLoaded;

    @Column(name = "RECORDS_FAILED", nullable = false)
    private long recordsFailed;

    @Column(name = "PAGES", nullable = false)
    private int pages;

    /** How far the task is, 0 to 1; null if it does not say. */
    @Column(name = "PROGRESS")
    private Double progress;

    @Column(name = "PROGRESS_MESSAGE", length = 500)
    private String progressMessage;

    @Column(name = "FAILURE_REASON", length = 4000)
    private String failureReason;

    @Column(name = "ERROR_CLASS")
    private String errorClass;

    /** Progress saved by the task (JSON, the task's own format), so a failed run can be resumed. */
    @Column(name = "CHECKPOINT", length = 4000)
    private String checkpoint;

    @Column(name = "start_time")
    private Instant startTime;

    @Column(name = "end_time")
    private Instant endTime;

    @Column(name = "last_updated_date")
    private Instant lastModifiedDateTime;
}
