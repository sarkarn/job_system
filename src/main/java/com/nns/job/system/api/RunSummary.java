package com.nns.job.system.api;

import com.nns.job.system.core.RunStatus;
import com.nns.job.system.db.entity.JobInstance;

import java.time.LocalDateTime;

/** Result of one job run, as returned by the API. */
public record RunSummary(Long runId, String jobCode, RunStatus status,
                         LocalDateTime startTime, LocalDateTime endTime, String failureReason) {

    static RunSummary of(String jobCode, JobInstance instance) {
        return new RunSummary(instance.getId(), jobCode, instance.getStatus(),
                instance.getStartTime(), instance.getEndTime(), instance.getFailureReason());
    }
}
