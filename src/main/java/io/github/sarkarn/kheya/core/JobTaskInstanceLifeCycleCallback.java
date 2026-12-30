package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.db.entity.JobTaskInstance;
import io.github.sarkarn.kheya.service.JobTaskInstanceService;
import io.github.sarkarn.kheya.util.ErrorMessages;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;

/** Records the start and the end of a task instance. Exactly one of onEnd / onError is called. */
@Slf4j
class JobTaskInstanceLifeCycleCallback {

    private final JobTaskInstance jobTaskInstance;
    private final JobTaskInstanceService jobTaskInstanceService;

    JobTaskInstanceLifeCycleCallback(JobTaskInstance jobTaskInstance, JobTaskInstanceService jobTaskInstanceService) {
        this.jobTaskInstance = jobTaskInstance;
        this.jobTaskInstanceService = jobTaskInstanceService;
    }

    void onStart() {
        Instant now = Instant.now();
        jobTaskInstance.setStartTime(now);
        jobTaskInstance.setLastModifiedDateTime(now);
        jobTaskInstance.setStatus(RunStatus.RUNNING);
        jobTaskInstanceService.createJobTaskInstance(jobTaskInstance);
        log.debug("Started task instance {}", jobTaskInstance.getId());
    }

    /** The task finished: SUCCEEDED, or PARTIAL if it reported failed records. */
    void onEnd(JobTaskResult result) {
        jobTaskInstance.setRecordsRead(result.getRecordsRead());
        jobTaskInstance.setRecordsLoaded(result.getRecordsLoaded());
        jobTaskInstance.setRecordsFailed(result.getRecordsFailed());
        jobTaskInstance.setPages(result.getPages());
        RunStatus status = result.status();
        String reason = status == RunStatus.PARTIAL ? ErrorMessages.failedRecords(result.getRecordsFailed()) : null;
        finish(status, reason, null);
        log.debug("Task instance {} {}", jobTaskInstance.getId(), status);
    }

    /** @param cancelled the run was cancelled, so the task ends CANCELLED rather than FAILED */
    void onError(Throwable error, boolean cancelled) {
        if (cancelled) {
            finish(RunStatus.CANCELLED, ErrorMessages.describe(error), error.getClass().getName());
            log.info("Task instance {} cancelled", jobTaskInstance.getId());
            return;
        }
        finish(RunStatus.FAILED, ErrorMessages.describe(error), error.getClass().getName());
        log.error("Task instance {} failed after {} attempt(s)", jobTaskInstance.getId(),
                jobTaskInstance.getAttempts(), error);
    }

    private void finish(RunStatus status, String failureReason, String errorClass) {
        Instant now = Instant.now();
        jobTaskInstance.setEndTime(now);
        jobTaskInstance.setLastModifiedDateTime(now);
        jobTaskInstance.setStatus(status);
        jobTaskInstance.setFailureReason(failureReason);
        jobTaskInstance.setErrorClass(errorClass);
        jobTaskInstanceService.updateJobTaskInstance(jobTaskInstance);
    }
}
