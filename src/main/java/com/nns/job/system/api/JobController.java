package com.nns.job.system.api;

import com.nns.job.system.core.JobFactory;
import com.nns.job.system.core.JobRunner;
import com.nns.job.system.core.JobSchedule;
import com.nns.job.system.core.NotificationSettings;
import com.nns.job.system.core.RunTrigger;
import com.nns.job.system.core.error.JobNotFoundException;
import com.nns.job.system.db.entity.JobEntity;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.pipeline.PipelineJobCatalog;
import com.nns.job.system.service.JobInstanceService;
import com.nns.job.system.service.JobService;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Jobs: list them, look at one, check its definition, start it, see its runs. */
@RestController
public class JobController {

    /** A job in GET /api/jobs. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record JobSummary(String jobCode, String jobType, boolean enabled, boolean active, JobSchedule schedule,
                             Long runningRunId, RunSummary lastRun) {
    }

    /**
     * GET /api/jobs/{code}: the job and its settings. Secret values never appear: secret
     * references are shown as written, other credentials are masked.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record JobDetails(String jobCode, String jobType, boolean enabled, boolean active, JobSchedule schedule,
                             NotificationSettings notification, Long runningRunId, RunSummary lastRun,
                             Map<String, Object> definition) {
    }

    /** GET /api/jobs/{code}/validate. */
    public record ValidationResult(String jobCode, boolean valid, List<String> problems) {
    }

    static final int MAX_RUNS = 200;

    private final JobRunner jobRunner;
    private final JobService jobService;
    private final JobInstanceService runs;
    private final PipelineJobCatalog pipelineJobs;

    public JobController(JobRunner jobRunner, JobService jobService, JobInstanceService runs,
                         PipelineJobCatalog pipelineJobs) {
        this.jobRunner = jobRunner;
        this.jobService = jobService;
        this.runs = runs;
        this.pipelineJobs = pipelineJobs;
    }

    @GetMapping("/api/jobs")
    public List<JobSummary> jobs() {
        return jobRunner.jobFactories().stream()
                .sorted(Comparator.comparing(JobFactory::jobCode))
                .map(factory -> {
                    JobEntity job = jobService.getByCode(factory.jobCode());
                    return new JobSummary(factory.jobCode(), factory.jobType(), factory.enabled(), job.active(),
                            factory.schedule(), runs.runningRunId(job.getId()).orElse(null), lastRun(job));
                })
                .toList();
    }

    @GetMapping("/api/jobs/{jobCode}")
    public JobDetails job(@PathVariable String jobCode) {
        JobFactory factory = factory(jobCode);
        JobEntity job = jobService.getByCode(jobCode);
        return new JobDetails(jobCode, factory.jobType(), factory.enabled(), job.active(), factory.schedule(),
                factory.notification(), runs.runningRunId(job.getId()).orElse(null), lastRun(job), factory.describe());
    }

    /**
     * Reads the job definitions again, as a restart would, and reports what would stop this job
     * from loading. Nothing changes until the application is restarted.
     */
    @GetMapping("/api/jobs/{jobCode}/validate")
    public ValidationResult validate(@PathVariable String jobCode) {
        factory(jobCode);
        List<String> problems = pipelineJobs.jobFactories().stream().anyMatch(f -> f.jobCode().equals(jobCode))
                ? pipelineJobs.validate(jobCode)
                : List.of();
        return new ValidationResult(jobCode, problems.isEmpty(), problems);
    }

    /** The job's most recent runs, newest first. */
    @GetMapping("/api/jobs/{jobCode}/runs")
    public List<RunSummary> runs(@PathVariable String jobCode, @RequestParam(defaultValue = "20") int limit) {
        factory(jobCode);
        JobEntity job = jobService.getByCode(jobCode);
        return runs.recentRuns(job.getId(), Math.clamp(limit, 1, MAX_RUNS)).stream()
                .map(run -> RunSummary.of(jobCode, run))
                .toList();
    }

    /**
     * Starts the job and answers 202 at once, with the run's URL in Location. The optional body
     * can ask for a dry run or a watermark; see {@link RunRequest}. 409 if the job is already running.
     */
    @PostMapping("/api/jobs/{jobCode}/runs")
    public ResponseEntity<RunSummary> run(@PathVariable String jobCode,
                                          @RequestBody(required = false) RunRequest request) {
        JobRunner.StartedRun started = jobRunner.start(jobCode, RunTrigger.API, RunRequest.options(request));
        return RunController.accepted(jobCode, started.runId(), runs);
    }

    private JobFactory factory(String jobCode) {
        return jobRunner.jobFactory(jobCode).orElseThrow(() -> new JobNotFoundException(jobCode));
    }

    private RunSummary lastRun(JobEntity job) {
        List<JobInstance> latest = runs.recentRuns(job.getId(), 1);
        return latest.isEmpty() ? null : RunSummary.of(job.getCode(), latest.getFirst());
    }
}
