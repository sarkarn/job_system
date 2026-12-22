package com.nns.job.system.core;

import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.service.JobInstanceService;
import com.nns.job.system.util.ErrorMessages;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;

/** Records the start and the end of a job instance. Exactly one of onEnd / onError is called. */
@Slf4j
class JobInstanceLifeCycleCallback {

    private final JobInstance jobInstance;
    private final JobInstanceService jobInstanceService;

    JobInstanceLifeCycleCallback(JobInstance jobInstance, JobInstanceService jobInstanceService) {
        this.jobInstance = jobInstance;
        this.jobInstanceService = jobInstanceService;
    }

    JobInstance onStart() {
        LocalDateTime now = LocalDateTime.now();
        jobInstance.setStartTime(now);
        jobInstance.setLastModifiedDateTime(now);
        jobInstance.setStatus(RunStatus.RUNNING);
        jobInstanceService.createJobInstance(jobInstance);
        log.info("Started job instance {} (job id {})", jobInstance.getId(), jobInstance.getJobId());
        return jobInstance;
    }

    void onEnd() {
        finish(RunStatus.SUCCEEDED, null);
        log.info("Job instance {} succeeded", jobInstance.getId());
    }

    void onError(String reason) {
        finish(RunStatus.FAILED, ErrorMessages.truncate(reason));
        log.error("Job instance {} failed: {}", jobInstance.getId(), reason);
    }

    private void finish(RunStatus status, String failureReason) {
        LocalDateTime now = LocalDateTime.now();
        jobInstance.setEndTime(now);
        jobInstance.setLastModifiedDateTime(now);
        jobInstance.setStatus(status);
        jobInstance.setFailureReason(failureReason);
        jobInstanceService.updateJobInstance(jobInstance);
    }
}
