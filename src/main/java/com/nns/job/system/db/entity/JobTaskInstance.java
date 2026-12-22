package com.nns.job.system.db.entity;

import com.nns.job.system.core.RunStatus;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;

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

    @Column(name = "JOB_ID", nullable = false)
    private Long jobId;

    @Column(name = "JOB_INSTANCE_ID", nullable = false)
    private Long jobInstanceId;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "STATUS", nullable = false)
    private RunStatus status;

    @Column(name = "FAILURE_REASON", length = 4000)
    private String failureReason;

    @Column(name = "start_time")
    private LocalDateTime startTime;

    @Column(name = "end_time")
    private LocalDateTime endTime;

    @Column(name = "last_updated_date")
    private LocalDateTime lastModifiedDateTime;
}
