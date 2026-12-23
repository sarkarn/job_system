package com.nns.job.system.api;

import com.nns.job.system.core.JobRunner;
import com.nns.job.system.core.RunTrigger;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.service.JobService;
import org.springframework.web.bind.annotation.*;

/**
 * Runs jobs by code. For now a run is synchronous: the request returns when the job has
 * finished. Phase 4 changes this to 202 Accepted plus a status URL.
 */
@RestController
public class JobController {

    private final JobRunner jobRunner;
    private final JobService jobService;

    public JobController(JobRunner jobRunner, JobService jobService) {
        this.jobRunner = jobRunner;
        this.jobService = jobService;
    }

    /** Runs the job. The optional body can ask for a dry run or a watermark; see {@link RunRequest}. */
    @PostMapping("/api/jobs/{jobCode}/runs")
    public RunSummary run(@PathVariable String jobCode, @RequestBody(required = false) RunRequest request) {
        JobInstance instance = jobRunner.run(jobCode, RunTrigger.API, RunRequest.options(request));
        return RunSummary.of(jobCode, instance);
    }

    /** Starts a new run that carries on from where this failed run stopped, and returns it. */
    @PostMapping("/api/runs/{runId}/resume")
    public RunSummary resume(@PathVariable Long runId) {
        JobInstance instance = jobRunner.resume(runId);
        return RunSummary.of(jobService.getById(instance.getJobId()).getCode(), instance);
    }
}
