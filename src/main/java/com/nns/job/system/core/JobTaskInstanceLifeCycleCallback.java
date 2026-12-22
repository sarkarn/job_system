package com.nns.job.system.core;

import com.nns.job.system.db.entity.JobTaskInstance;
import com.nns.job.system.service.JobTaskInstanceService;
import com.nns.job.system.util.ErrorMessages;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;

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
        LocalDateTime now = LocalDateTime.now();
        jobTaskInstance.setStartTime(now);
        jobTaskInstance.setLastModifiedDateTime(now);
        jobTaskInstance.setStatus(RunStatus.RUNNING);
        jobTaskInstanceService.createJobTaskInstance(jobTaskInstance);
        log.debug("Started task instance {}", jobTaskInstance.getId());
    }

    void onEnd() {
        finish(RunStatus.SUCCEEDED, null);
        log.debug("Task instance {} succeeded", jobTaskInstance.getId());
    }

    void onError(Throwable error) {
        finish(RunStatus.FAILED, ErrorMessages.describe(error));
        log.error("Task instance {} failed", jobTaskInstance.getId(), error);
    }

    private void finish(RunStatus status, String failureReason) {
        LocalDateTime now = LocalDateTime.now();
        jobTaskInstance.setEndTime(now);
        jobTaskInstance.setLastModifiedDateTime(now);
        jobTaskInstance.setStatus(status);
        jobTaskInstance.setFailureReason(failureReason);
        jobTaskInstanceService.updateJobTaskInstance(jobTaskInstance);
    }
}
