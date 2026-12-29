package com.nns.job.system.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nns.job.system.core.RunStatus;
import com.nns.job.system.core.RunTrigger;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.db.entity.JobTaskInstance;

import java.time.Instant;
import java.util.List;

/**
 * One job run, as returned by the API. Times are UTC. While a run is in progress its record
 * counts are the totals its tasks have saved so far (pipeline jobs save them after each page).
 *
 * @param newWatermark     where the job's next incremental run starts (SUCCEEDED and PARTIAL runs only)
 * @param resumedFromRunId the run this run carried on from
 * @param replayOfRunId    the run whose failed records this run processed again
 * @param definitionHash   the definition the run used: GET /api/runs/{id}/definition
 * @param triggeredByRunId the run whose end started this one (trigger CHAIN)
 * @param scheduledFor     the schedule slot a SCHEDULE or CATCH_UP run is for
 * @param startTime        when the run started; for a QUEUED run, when it was queued
 * @param cancelRequested  the run is still going, but has been asked to stop
 * @param triggeredRuns    the runs this run's end started; only in GET /api/runs/{id}, and only if any
 * @param tasks            the run's tasks; only in GET /api/runs/{id}
 */
public record RunSummary(Long runId, String jobName, RunStatus status, RunTrigger trigger, String environment,
                         boolean dryRun, long recordsRead, long recordsLoaded, long recordsFailed, int pages,
                         String newWatermark, Long resumedFromRunId, Long replayOfRunId, String definitionHash,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Long triggeredByRunId,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Instant scheduledFor,
                         Instant startTime, Instant endTime,
                         String failureReason, String errorClass,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Boolean cancelRequested,
                         @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Long> triggeredRuns,
                         @JsonInclude(JsonInclude.Include.NON_NULL) List<TaskSummary> tasks) {

    /** One task of a run. */
    public record TaskSummary(Long taskId, RunStatus status, int attempts, long recordsRead, long recordsLoaded,
                              long recordsFailed, int pages, Instant startTime, Instant endTime,
                              String failureReason, String errorClass) {

        static TaskSummary of(JobTaskInstance task) {
            return new TaskSummary(task.getId(), task.getStatus(), task.getAttempts(), task.getRecordsRead(),
                    task.getRecordsLoaded(), task.getRecordsFailed(), task.getPages(), task.getStartTime(),
                    task.getEndTime(), task.getFailureReason(), task.getErrorClass());
        }
    }

    static RunSummary of(String jobName, JobInstance instance) {
        return of(jobName, instance, null, null, null);
    }

    static RunSummary of(String jobName, JobInstance instance, Boolean cancelRequested, List<JobTaskInstance> tasks,
                         List<Long> triggeredRuns) {
        long read = instance.getRecordsRead();
        long loaded = instance.getRecordsLoaded();
        long failed = instance.getRecordsFailed();
        int pages = instance.getPages();
        if (instance.getStatus() == RunStatus.RUNNING && tasks != null) {
            read = tasks.stream().mapToLong(JobTaskInstance::getRecordsRead).sum();
            loaded = tasks.stream().mapToLong(JobTaskInstance::getRecordsLoaded).sum();
            failed = tasks.stream().mapToLong(JobTaskInstance::getRecordsFailed).sum();
            pages = tasks.stream().mapToInt(JobTaskInstance::getPages).sum();
        }
        return new RunSummary(instance.getId(), jobName, instance.getStatus(), instance.getTriggerSource(),
                instance.getEnvironment(), instance.isDryRun(), read, loaded, failed, pages,
                instance.getNewWatermark(), instance.getResumedFromId(), instance.getReplayOfId(), instance.getDefinitionHash(),
                instance.getTriggeredByRunId(), instance.getScheduledFor(),
                instance.getStartTime(), instance.getEndTime(),
                instance.getFailureReason(), instance.getErrorClass(), cancelRequested, triggeredRuns,
                tasks == null ? null : tasks.stream().map(TaskSummary::of).toList());
    }
}
