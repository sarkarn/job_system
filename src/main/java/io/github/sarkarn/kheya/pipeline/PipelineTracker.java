package io.github.sarkarn.kheya.pipeline;

import io.github.sarkarn.kheya.db.entity.JobTaskInstance;

import java.util.List;
import java.util.Optional;

/** Where a pipeline run keeps its state: watermarks, the write log and checkpoints. */
public interface PipelineTracker {

    /** Where the job's next incremental run starts, if an earlier run set it. */
    Optional<String> lastWatermark(String jobName);

    void logWrites(List<WriteLogEntry> entries);

    /**
     * The run's failed records that were logged with their data, after write-log row {@code afterId},
     * oldest first: what a replay processes again.
     */
    default List<ReplayReader.LoggedRecord> failedRecords(Long runId, long afterId, int limit) {
        throw new UnsupportedOperationException("This tracker cannot replay records");
    }

    /**
     * Saves the run's progress on its task instance: the checkpoint and the counters so far.
     *
     * @param task the task instance; {@code null} when the task runs outside the job executor (tests)
     */
    void checkpoint(JobTaskInstance task, String checkpoint, long read, long loaded, long failed, int pages);

    /** A tracker that reads from {@code inner} but writes nothing, for dry runs. */
    static PipelineTracker readOnly(PipelineTracker inner) {
        return new PipelineTracker() {
            @Override
            public Optional<String> lastWatermark(String jobName) {
                return inner.lastWatermark(jobName);
            }

            @Override
            public void logWrites(List<WriteLogEntry> entries) {
            }

            @Override
            public List<ReplayReader.LoggedRecord> failedRecords(Long runId, long afterId, int limit) {
                return inner.failedRecords(runId, afterId, limit);
            }

            @Override
            public void checkpoint(JobTaskInstance task, String checkpoint, long read, long loaded, long failed,
                                   int pages) {
            }
        };
    }
}
