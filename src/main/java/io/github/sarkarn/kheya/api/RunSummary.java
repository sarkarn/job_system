package io.github.sarkarn.kheya.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.sarkarn.kheya.core.RunStatus;
import io.github.sarkarn.kheya.core.RunTrigger;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import io.github.sarkarn.kheya.db.entity.JobTaskInstance;

import java.time.Instant;
import io.github.sarkarn.kheya.definition.ConfigMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One job run, as returned by the API. Times are UTC. While a run is in progress its record
 * counts are the totals its tasks have saved so far (pipeline jobs save them after each page).
 *
 * @param newWatermark     where the job's next incremental run starts (SUCCEEDED and PARTIAL runs only)
 * @param resumedFromRunId the run this run carried on from
 * @param replayOfRunId    the run whose failed records this run processed again
 * @param definitionHash   the definition the run used: GET /api/v1/runs/{id}/definition
 * @param triggeredByRunId the run whose end started this one (trigger CHAIN)
 * @param scheduledFor     the schedule slot a SCHEDULE or CATCH_UP run is for
 * @param parameters       the run's parameters, defaults included; only for jobs that declare any
 * @param outputs          what the run output: counts, status codes, dates (see RunOutputs); only if any
 * @param startedBy        who started it: an API key's name, anonymous, scheduler, or run &lt;id&gt; (CHAIN)
 * @param progress         how far the run is, 0 to 1: the mean of its tasks' progress, while any task says
 * @param startTime        when the run started; for a QUEUED run, when it was queued
 * @param cancelRequested  the run is still going, but has been asked to stop
 * @param triggeredRuns    the runs this run's end started; only in GET /api/v1/runs/{id}, and only if any
 * @param tasks            the run's tasks; only in GET /api/v1/runs/{id}
 */
public record RunSummary(Long runId, String jobName, RunStatus status, RunTrigger trigger, String environment,
                         boolean dryRun, long recordsRead, long recordsLoaded, long recordsFailed, int pages,
                         String newWatermark, Long resumedFromRunId, Long replayOfRunId, String definitionHash,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Long triggeredByRunId,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Instant scheduledFor,
                         @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> parameters,
                         @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> outputs,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String startedBy,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Double progress,
                         Instant startTime, Instant endTime,
                         String failureReason, String errorClass,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Boolean cancelRequested,
                         @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Long> triggeredRuns,
                         @JsonInclude(JsonInclude.Include.NON_NULL) List<TaskSummary> tasks) {

    /** One task of a run. */
    public record TaskSummary(Long taskId, RunStatus status, int attempts, long recordsRead, long recordsLoaded,
                              long recordsFailed, int pages,
                              @JsonInclude(JsonInclude.Include.NON_NULL) Double progress,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String progressMessage,
                              Instant startTime, Instant endTime,
                              String failureReason, String errorClass) {

        static TaskSummary of(JobTaskInstance task) {
            return new TaskSummary(task.getId(), task.getStatus(), task.getAttempts(), task.getRecordsRead(),
                    task.getRecordsLoaded(), task.getRecordsFailed(), task.getPages(), task.getProgress(),
                    task.getProgressMessage(), task.getStartTime(),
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
                instance.getTriggeredByRunId(), instance.getScheduledFor(), parameters(instance),
                io.github.sarkarn.kheya.core.RunOutputs.read(instance.getOutputs()),
                instance.getStartedBy(), progress(instance, tasks),
                instance.getStartTime(), instance.getEndTime(),
                instance.getFailureReason(), instance.getErrorClass(), cancelRequested, triggeredRuns,
                tasks == null ? null : tasks.stream().map(TaskSummary::of).toList());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parameters(JobInstance instance) {
        if (instance.getParameters() == null) {
            return null;
        }
        return ConfigMapper.mapper().readValue(instance.getParameters(), LinkedHashMap.class);
    }

    /**
     * The mean of the tasks' progress: a task that succeeded counts as 1, one that says nothing as
     * 0. Null when no task has said anything, so jobs that do not report progress show none.
     */
    private static Double progress(JobInstance instance, List<JobTaskInstance> tasks) {
        if (tasks == null || tasks.isEmpty() || tasks.stream().allMatch(task -> task.getProgress() == null)) {
            return null;
        }
        double sum = 0;
        for (JobTaskInstance task : tasks) {
            boolean done = task.getStatus() == RunStatus.SUCCEEDED || task.getStatus() == RunStatus.PARTIAL;
            sum += done ? 1.0 : task.getProgress() == null ? 0.0 : task.getProgress();
        }
        return Math.round(sum / tasks.size() * 1000) / 1000.0;
    }
}
