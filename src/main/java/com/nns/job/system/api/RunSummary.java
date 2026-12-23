package com.nns.job.system.api;

import com.nns.job.system.core.RunStatus;
import com.nns.job.system.core.RunTrigger;
import com.nns.job.system.db.entity.JobInstance;

import java.time.Instant;

/**
 * Result of one job run, as returned by the API. Times are UTC.
 *
 * @param newWatermark     where the job's next incremental run starts (SUCCEEDED and PARTIAL runs only)
 * @param resumedFromRunId the failed run this run carried on from
 */
public record RunSummary(Long runId, String jobCode, RunStatus status, RunTrigger trigger, String environment,
                         boolean dryRun, long recordsRead, long recordsLoaded, long recordsFailed, int pages,
                         String newWatermark, Long resumedFromRunId, Instant startTime, Instant endTime,
                         String failureReason, String errorClass) {

    static RunSummary of(String jobCode, JobInstance instance) {
        return new RunSummary(instance.getId(), jobCode, instance.getStatus(), instance.getTriggerSource(),
                instance.getEnvironment(), instance.isDryRun(), instance.getRecordsRead(), instance.getRecordsLoaded(),
                instance.getRecordsFailed(), instance.getPages(), instance.getNewWatermark(), instance.getResumedFromId(),
                instance.getStartTime(), instance.getEndTime(), instance.getFailureReason(), instance.getErrorClass());
    }
}
