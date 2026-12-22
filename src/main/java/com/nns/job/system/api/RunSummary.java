package com.nns.job.system.api;

import com.nns.job.system.core.RunStatus;
import com.nns.job.system.core.RunTrigger;
import com.nns.job.system.db.entity.JobInstance;

import java.time.Instant;

/** Result of one job run, as returned by the API. Times are UTC. */
public record RunSummary(Long runId, String jobCode, RunStatus status, RunTrigger trigger, String environment,
                         long recordsRead, long recordsLoaded, long recordsFailed, int pages,
                         Instant startTime, Instant endTime, String failureReason, String errorClass) {

    static RunSummary of(String jobCode, JobInstance instance) {
        return new RunSummary(instance.getId(), jobCode, instance.getStatus(), instance.getTriggerSource(),
                instance.getEnvironment(), instance.getRecordsRead(), instance.getRecordsLoaded(),
                instance.getRecordsFailed(), instance.getPages(), instance.getStartTime(), instance.getEndTime(),
                instance.getFailureReason(), instance.getErrorClass());
    }
}
