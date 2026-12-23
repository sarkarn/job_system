package com.nns.job.system.api;

import com.nns.job.system.core.ActiveRuns;
import com.nns.job.system.core.JobRunner;
import com.nns.job.system.core.RunControl;
import com.nns.job.system.core.error.RunNotFoundException;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.service.JobInstanceService;
import com.nns.job.system.service.JobService;
import com.nns.job.system.service.JobTaskInstanceService;
import com.nns.job.system.service.WriteLogService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;
import java.util.Optional;

/** Runs: see one, its failed records, resume it, cancel it. */
@RestController
public class RunController {

    /** GET /api/runs/{id}/failures. */
    public record Failures(Long runId, long total, List<WriteLogService.FailedWrite> failures) {
    }

    static final int MAX_FAILURES = 1000;

    private final JobRunner jobRunner;
    private final JobInstanceService runs;
    private final JobTaskInstanceService tasks;
    private final JobService jobService;
    private final ActiveRuns activeRuns;
    private final WriteLogService writeLog;

    public RunController(JobRunner jobRunner, JobInstanceService runs, JobTaskInstanceService tasks,
                         JobService jobService, ActiveRuns activeRuns, WriteLogService writeLog) {
        this.jobRunner = jobRunner;
        this.runs = runs;
        this.tasks = tasks;
        this.jobService = jobService;
        this.activeRuns = activeRuns;
        this.writeLog = writeLog;
    }

    /** The run with its tasks; poll it after a 202 until its status is no longer RUNNING. */
    @GetMapping("/api/runs/{runId}")
    public RunSummary run(@PathVariable Long runId) {
        JobInstance run = find(runId);
        Optional<RunControl> control = activeRuns.get(runId);
        Boolean cancelRequested = control.map(RunControl::isCancelled).filter(Boolean::booleanValue).orElse(null);
        return RunSummary.of(jobService.getById(run.getJobId()).getCode(), run, cancelRequested,
                tasks.findByJobInstanceId(runId));
    }

    /** The run's failed records and batches, oldest first. */
    @GetMapping("/api/runs/{runId}/failures")
    public Failures failures(@PathVariable Long runId, @RequestParam(defaultValue = "100") int limit) {
        find(runId);
        return new Failures(runId, writeLog.failureCount(runId),
                writeLog.failures(runId, Math.clamp(limit, 1, MAX_FAILURES)));
    }

    /** Starts a new run that carries on from where this FAILED or CANCELLED run stopped. Answers 202. */
    @PostMapping("/api/runs/{runId}/resume")
    public ResponseEntity<RunSummary> resume(@PathVariable Long runId) {
        JobRunner.StartedRun started = jobRunner.resume(runId);
        JobInstance run = find(started.runId());
        return accepted(jobService.getById(run.getJobId()).getCode(), started.runId(), runs);
    }

    /** Asks the run to stop; it ends CANCELLED once its tasks have stopped. Answers 202. */
    @PostMapping("/api/runs/{runId}/cancel")
    public ResponseEntity<RunSummary> cancel(@PathVariable Long runId) {
        jobRunner.cancel(runId, "Cancelled through the API");
        return ResponseEntity.accepted()
                .location(URI.create("/api/runs/" + runId))
                .body(run(runId));
    }

    static ResponseEntity<RunSummary> accepted(String jobCode, Long runId, JobInstanceService runs) {
        JobInstance run = runs.findById(runId).orElseThrow(() -> new RunNotFoundException(runId));
        return ResponseEntity.accepted()
                .location(URI.create("/api/runs/" + runId))
                .body(RunSummary.of(jobCode, run));
    }

    private JobInstance find(Long runId) {
        return runs.findById(runId).orElseThrow(() -> new RunNotFoundException(runId));
    }
}
