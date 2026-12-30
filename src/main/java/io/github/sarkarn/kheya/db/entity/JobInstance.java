package io.github.sarkarn.kheya.db.entity;

import io.github.sarkarn.kheya.core.RunStatus;
import io.github.sarkarn.kheya.core.RunTrigger;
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
@Table(name = "JOB_INSTANCE")
@NoArgsConstructor
public class JobInstance {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    /** The job's jobName, from its definition file. */
    @Column(name = "JOB_NAME", nullable = false, length = 100)
    private String jobName;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "STATUS", nullable = false)
    private RunStatus status;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "TRIGGER_SOURCE")
    private RunTrigger triggerSource;

    @Column(name = "ENVIRONMENT")
    private String environment;

    @Column(name = "RECORDS_READ", nullable = false)
    private long recordsRead;

    @Column(name = "RECORDS_LOADED", nullable = false)
    private long recordsLoaded;

    @Column(name = "RECORDS_FAILED", nullable = false)
    private long recordsFailed;

    @Column(name = "PAGES", nullable = false)
    private int pages;

    @Column(name = "FAILURE_REASON", length = 4000)
    private String failureReason;

    /** Class of the error that failed the run (the first failed task's, if several failed). */
    @Column(name = "ERROR_CLASS")
    private String errorClass;

    /** A dry run reads and transforms but writes nothing to the destination. */
    @Column(name = "DRY_RUN", nullable = false)
    private boolean dryRun;

    /** Where the next incremental run starts; set only on SUCCEEDED or PARTIAL runs that are not dry runs. */
    @Column(name = "NEW_WATERMARK", length = 100)
    private String newWatermark;

    /** The run this one resumed, if it was started by POST /api/v1/runs/{id}/resume. */
    @Column(name = "RESUMED_FROM_ID")
    private Long resumedFromId;

    /** The run whose failed records this run processed again (POST /api/v1/runs/{id}/replay). */
    @Column(name = "REPLAY_OF_ID")
    private Long replayOfId;

    /** SHA-256 of the definition the run used (JOB_DEFINITION); jobs written in code have none. */
    @Column(name = "DEFINITION_HASH", length = 64)
    private String definitionHash;

    /**
     * The application node running the run (kheya.runs.node-id). The node also stamps
     * HEARTBEAT_AT and reads CANCEL_REQUESTED; those two are written with SQL only, so saving
     * this entity never overwrites them.
     */
    @Column(name = "NODE_ID", length = 100)
    private String nodeId;

    /** The schedule slot a SCHEDULE or CATCH_UP run was started for. */
    @Column(name = "SCHEDULED_FOR")
    private Instant scheduledFor;

    /** The run whose end started this one (trigger CHAIN). */
    @Column(name = "TRIGGERED_BY_RUN_ID")
    private Long triggeredByRunId;

    /** The run's parameters as JSON, defaults included. */
    @Column(name = "PARAMETERS")
    private String parameters;

    /** The job's group when the run was recorded. */
    @Column(name = "GROUP_NAME", length = 100)
    private String groupName;

    /** Who started the run: an API key's name, {@code anonymous}, {@code scheduler} or {@code run <id>}. */
    @Column(name = "STARTED_BY", length = 100)
    private String startedBy;

    /** The Idempotency-Key of the API request that started the run; unique per job. */
    @Column(name = "REQUEST_KEY", length = 200)
    private String requestKey;

    /** The run's outputs as a JSON object (see RunOutputs); null for none. */
    @Column(name = "OUTPUTS")
    private String outputs;

    @Column(name = "start_time")
    private Instant startTime;

    @Column(name = "end_time")
    private Instant endTime;

    @Column(name = "last_updated_date")
    private Instant lastModifiedDateTime;
}
