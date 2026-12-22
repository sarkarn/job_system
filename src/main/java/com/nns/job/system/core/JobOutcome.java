package com.nns.job.system.core;

import com.nns.job.system.util.ErrorMessages;

/**
 * Adds up the results of a job's tasks into the job's status and counters.
 * FAILED if any task failed (or the job itself failed before its tasks finished);
 * otherwise PARTIAL if any task reported failed records; otherwise SUCCEEDED.
 * Counters only include tasks that finished; a failed task's partial work is not known.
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

    void taskSucceeded(JobTaskResult result) {
        tasks++;
        recordsRead += result.getRecordsRead();
        recordsLoaded += result.getRecordsLoaded();
        recordsFailed += result.getRecordsFailed();
        pages += result.getPages();
    }

    void taskFailed(Throwable error) {
        tasks++;
        failedTasks++;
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

    RunStatus status() {
        if (jobFailure != null || failedTasks > 0) {
            return RunStatus.FAILED;
        }
        return recordsFailed > 0 ? RunStatus.PARTIAL : RunStatus.SUCCEEDED;
    }

    String failureReason() {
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
