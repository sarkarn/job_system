package io.github.sarkarn.kheya.pipeline;

import java.time.Instant;

/**
 * One row of JOB_WRITE_LOG: what happened to a record, or to a batch of records.
 *
 * @param recordCount 1 for a record; the number of rows written for a batch
 * @param payload     the source record as JSON, only when tracking.logPayloads is on
 */
public record WriteLogEntry(Long jobInstanceId, Long jobTaskInstanceId, int pageNo, Scope scope, Stage stage,
                            Status status, String recordKey, int recordCount, String errorMessage, String payload,
                            Instant createdAt) {

    public enum Scope { BATCH, RECORD }

    public enum Stage { TRANSFORM, LOAD }

    public enum Status { SUCCEEDED, FAILED }
}
