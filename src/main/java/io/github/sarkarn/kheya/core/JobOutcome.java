package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.util.ErrorMessages;

/**
 * Adds up the results of a job's tasks into the job's status and counters.
 * FAILED if any task failed (or the job itself failed before its tasks finished);
 * otherwise PARTIAL if any task reported failed records; otherwise SUCCEEDED.
 * A failed task's counters are whatever it had recorded on its task instance when it failed.
 * The watermark is the one a task reported (pipeline jobs have one task); it is dropped if the
 * job fails.
 */
final class JobOutcome {

    private int tasks;
    private int failedTasks;
    private long recordsRead;
    private long recordsLoaded;
    private long recordsFailed;
    private int pages;
    private String firstTaskFailure;
    private String errorClass;
    private String jobFailure;
    private String watermark;
    private String cancelReason;

    void taskSucceeded(JobTaskResult result) {
        tasks++;
        add(result);
        if (result.getWatermark() != null) {
            watermark = result.getWatermark();
        }
    }

    /** @param partial what the task had done before it failed, as recorded on its task instance */
    void taskFailed(Throwable error, JobTaskResult partial) {
        tasks++;
        failedTasks++;
        add(partial);
        if (firstTaskFailure == null) {
            firstTaskFailure = ErrorMessages.describe(error);
            errorClass = error.getClass().getName();
        }
    }

    /** The job failed outside its tasks (pre-execute callback, task creation, interruption). */
    void jobFailed(String reason, Throwable error) {
        if (jobFailure == null) {
            jobFailure = reason;
            if (errorClass == null && error != null) {
                errorClass = error.getClass().getName();
            }
        }
    }

    /** The run was cancelled; it ends CANCELLED whatever its tasks did. */
    void cancelled(String reason) {
        cancelReason = reason;
    }

    private void add(JobTaskResult result) {
        recordsRead += result.getRecordsRead();
        recordsLoaded += result.getRecordsLoaded();
        recordsFailed += result.getRecordsFailed();
        pages += result.getPages();
    }

    /** Where the next incremental run starts, or {@code null}; only set for SUCCEEDED and PARTIAL runs. */
    String watermark() {
        RunStatus status = status();
        return status == RunStatus.SUCCEEDED || status == RunStatus.PARTIAL ? watermark : null;
    }

    RunStatus status() {
        if (cancelReason != null) {
            return RunStatus.CANCELLED;
        }
        if (jobFailure != null || failedTasks > 0) {
            return RunStatus.FAILED;
        }
        return recordsFailed > 0 ? RunStatus.PARTIAL : RunStatus.SUCCEEDED;
    }

    String failureReason() {
        if (cancelReason != null) {
            return "Cancelled: " + cancelReason;
        }
        if (jobFailure != null) {
            return jobFailure;
        }
        if (failedTasks > 0) {
            return failedTasks + " of " + tasks + " tasks failed. First failure: " + firstTaskFailure;
        }
        return recordsFailed > 0 ? ErrorMessages.failedRecords(recordsFailed) : null;
    }

    String errorClass() {
        return status() == RunStatus.FAILED ? errorClass : null;
    }

    long recordsRead() {
        return recordsRead;
    }

    long recordsLoaded() {
        return recordsLoaded;
    }

    long recordsFailed() {
        return recordsFailed;
    }

    int pages() {
        return pages;
    }
}
