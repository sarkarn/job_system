package io.github.sarkarn.kheya.core;

import io.github.sarkarn.kheya.db.entity.JobInstance;
import io.github.sarkarn.kheya.service.JobInstanceService;
import io.github.sarkarn.kheya.util.ErrorMessages;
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
     * Saves the run and claims its job, or queues the run if the job is running and takes a queue.
     *
     * @param queueCapacity how many runs may wait for the job; 0 if none
     * @param groupCap      how many runs of the job's group may run at once; 0 for no limit
     * @param onCreated     called with the run's id before it is committed, if it starts
     * @return true if the run started, false if it was queued
     * @throws io.github.sarkarn.kheya.core.error.JobAlreadyRunningException if the job has a run in progress
     *         and the run cannot queue
     */
    boolean onStart(int queueCapacity, int groupCap, java.util.function.LongConsumer onCreated) {
        Instant now = Instant.now();
        jobInstance.setStartTime(now);
        jobInstance.setLastModifiedDateTime(now);
        jobInstance.setStatus(RunStatus.RUNNING);
        boolean started = jobInstanceService.startRun(jobInstance, queueCapacity, groupCap, onCreated);
        if (started) {
            log.info("Started job instance {} (job '{}', trigger {}, environment {})", jobInstance.getId(),
                    jobInstance.getJobName(), jobInstance.getTriggerSource(), jobInstance.getEnvironment());
        } else {
            log.info("Queued job instance {} (job '{}', trigger {}): the job, or its group, is busy",
                    jobInstance.getId(), jobInstance.getJobName(), jobInstance.getTriggerSource());
        }
        return started;
    }

    /**
     * Saves the run's end and releases its job.
     *
     * @return the queued run the job was handed to, which the caller starts
     */
    java.util.Optional<Long> onFinish(JobOutcome outcome) {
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
        java.util.Optional<Long> next = jobInstanceService.finishRun(jobInstance);

        if (outcome.status() == RunStatus.FAILED) {
            log.error("Job instance {} FAILED: {}", jobInstance.getId(), outcome.failureReason());
        } else if (outcome.status() == RunStatus.CANCELLED) {
            log.warn("Job instance {} CANCELLED: {}", jobInstance.getId(), outcome.failureReason());
        } else {
            log.info("Job instance {} {}: read {}, loaded {}, failed {}", jobInstance.getId(), outcome.status(),
                    outcome.recordsRead(), outcome.recordsLoaded(), outcome.recordsFailed());
        }
        return next;
    }
}
