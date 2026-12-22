package com.nns.job.system.api;

import com.nns.job.system.core.JobRunner;
import com.nns.job.system.core.RunTrigger;
import com.nns.job.system.core.error.JobInactiveException;
import com.nns.job.system.core.error.JobNotFoundException;
import com.nns.job.system.db.entity.JobInstance;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.*;

/**
 * Runs jobs by code. For now a run is synchronous: the request returns when the job has
 * finished. Phase 4 changes this to 202 Accepted plus a status URL.
 */
@RestController
@RequestMapping("/api/jobs")
public class JobController {

    private final JobRunner jobRunner;

    public JobController(JobRunner jobRunner) {
        this.jobRunner = jobRunner;
    }

    @PostMapping("/{jobCode}/runs")
    public RunSummary run(@PathVariable String jobCode) {
        JobInstance instance = jobRunner.run(jobCode, RunTrigger.API);
        return RunSummary.of(jobCode, instance);
    }

    @ExceptionHandler(JobNotFoundException.class)
    ProblemDetail notFound(JobNotFoundException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
    }

    @ExceptionHandler(JobInactiveException.class)
    ProblemDetail inactive(JobInactiveException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
    }
}
