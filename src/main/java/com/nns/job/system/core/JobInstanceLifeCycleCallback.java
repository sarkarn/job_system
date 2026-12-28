package com.nns.job.system.core;

import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.service.JobInstanceService;
import com.nns.job.system.util.ErrorMessages;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;

/** Records the start and the end of a job instance. {@link #onFinish} is called exactly once. */
@Slf4j
class JobInstanceLifeCycleCallback {

    private final JobInstance jobInstance;
    private final JobInstanceService jobInstanceService;

    JobInstanceLifeCycleCallback(JobInstance jobInstance, JobInstanceService jobInstanceService) {
        this.jobInstance = jobInstance;
        this.jobInstanceService = jobInstanceService;
    }

    /**
     * Saves the run and claims its job.
     *
     * @param onCreated called with the run's id before it is committed
     * @throws com.nns.job.system.core.error.JobAlreadyRunningException if the job has a run in progress
     */
    JobInstance onStart(String jobName, java.util.function.LongConsumer onCreated) {
        Instant now = Instant.now();
        jobInstance.setStartTime(now);
        jobInstance.setLastModifiedDateTime(now);
        jobInstance.setStatus(RunStatus.RUNNING);
        jobInstanceService.startRun(jobInstance, jobName, onCreated);
        log.info("Started job instance {} (job '{}', trigger {}, environment {})", jobInstance.getId(),
                jobInstance.getJobName(), jobInstance.getTriggerSource(), jobInstance.getEnvironment());
        return jobInstance;
    }

    void onFinish(JobOutcome outcome) {
        Instant now = Instant.now();
        jobInstance.setEndTime(now);
        jobInstance.setLastModifiedDateTime(now);
        jobInstance.setStatus(outcome.status());
        jobInstance.setRecordsRead(outcome.recordsRead());
        jobInstance.setRecordsLoaded(outcome.recordsLoaded());
        jobInstance.setRecordsFailed(outcome.recordsFailed());
        jobInstance.setPages(outcome.pages());
        jobInstance.setFailureReason(ErrorMessages.truncate(outcome.failureReason()));
        jobInstance.setErrorClass(outcome.errorClass());
        jobInstance.setNewWatermark(jobInstance.isDryRun() ? null : outcome.watermark());
        jobInstanceService.finishRun(jobInstance);

        if (outcome.status() == RunStatus.FAILED) {
            log.error("Job instance {} FAILED: {}", jobInstance.getId(), outcome.failureReason());
        } else if (outcome.status() == RunStatus.CANCELLED) {
            log.warn("Job instance {} CANCELLED: {}", jobInstance.getId(), outcome.failureReason());
        } else {
            log.info("Job instance {} {}: read {}, loaded {}, failed {}", jobInstance.getId(), outcome.status(),
                    outcome.recordsRead(), outcome.recordsLoaded(), outcome.recordsFailed());
        }
    }
}
