package com.nns.job.system.api;

import com.nns.job.system.core.JobFactory;
import com.nns.job.system.core.JobRunner;
import com.nns.job.system.core.JobSchedule;
import com.nns.job.system.core.NotificationSettings;
import com.nns.job.system.core.RunTrigger;
import com.nns.job.system.core.error.JobNotFoundException;
import com.nns.job.system.db.entity.JobInstance;
import com.nns.job.system.definition.JobDefinitionCatalog;
import com.nns.job.system.service.JobInstanceService;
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
    public record JobSummary(String jobName, String jobType, String description, boolean enabled, JobSchedule schedule,
                             Long runningRunId, RunSummary lastRun) {
    }

    /**
     * GET /api/jobs/{code}: the job and its settings. Secret values never appear: secret
     * references are shown as written, other credentials are masked.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record JobDetails(String jobName, String jobType, String description, boolean enabled, JobSchedule schedule,
                             NotificationSettings notification, Long runningRunId, RunSummary lastRun,
                             Map<String, Object> definition) {
    }

    /** GET /api/jobs/{code}/validate. */
    public record ValidationResult(String jobName, boolean valid, List<String> problems) {
    }

    static final int MAX_RUNS = 200;

    private final JobRunner jobRunner;
    private final JobInstanceService runs;
    private final JobDefinitionCatalog catalog;

    public JobController(JobRunner jobRunner, JobInstanceService runs, JobDefinitionCatalog catalog) {
        this.jobRunner = jobRunner;
        this.runs = runs;
        this.catalog = catalog;
    }

    @GetMapping("/api/jobs")
    public List<JobSummary> jobs() {
        return jobRunner.jobFactories().stream()
                .sorted(Comparator.comparing(JobFactory::jobName))
                .map(factory -> new JobSummary(factory.jobName(), factory.jobType(), factory.description(),
                        factory.enabled(), factory.schedule(), runs.runningRunId(factory.jobName()).orElse(null),
                        lastRun(factory.jobName())))
                .toList();
    }

    @GetMapping("/api/jobs/{jobName}")
    public JobDetails job(@PathVariable String jobName) {
        JobFactory factory = factory(jobName);
        return new JobDetails(jobName, factory.jobType(), factory.description(), factory.enabled(), factory.schedule(),
                factory.notification(), runs.runningRunId(jobName).orElse(null), lastRun(jobName), factory.describe());
    }

    /**
     * Reads the job definitions again, as a restart would, and reports what would stop this job
     * from loading. Nothing changes until the application is restarted.
     */
    @GetMapping("/api/jobs/{jobName}/validate")
    public ValidationResult validate(@PathVariable String jobName) {
        factory(jobName);
        List<String> problems = catalog.validate(jobName);
        return new ValidationResult(jobName, problems.isEmpty(), problems);
    }

    /** The job's most recent runs, newest first. */
    @GetMapping("/api/jobs/{jobName}/runs")
    public List<RunSummary> runs(@PathVariable String jobName, @RequestParam(defaultValue = "20") int limit) {
        factory(jobName);
        return runs.recentRuns(jobName, Math.clamp(limit, 1, MAX_RUNS)).stream()
                .map(run -> RunSummary.of(jobName, run))
                .toList();
    }

    /**
     * Starts the job and answers 202 at once, with the run's URL in Location. The optional body
     * can ask for a dry run or a watermark; see {@link RunRequest}. 409 if the job is already running.
     */
    @PostMapping("/api/jobs/{jobName}/runs")
    public ResponseEntity<RunSummary> run(@PathVariable String jobName,
                                          @RequestBody(required = false) RunRequest request) {
        JobRunner.StartedRun started = jobRunner.start(jobName, RunTrigger.API, RunRequest.options(request));
        return RunController.accepted(jobName, started.runId(), runs);
    }

    private JobFactory factory(String jobName) {
        return jobRunner.jobFactory(jobName).orElseThrow(() -> new JobNotFoundException(jobName));
    }

    private RunSummary lastRun(String jobName) {
        List<JobInstance> latest = runs.recentRuns(jobName, 1);
        return latest.isEmpty() ? null : RunSummary.of(jobName, latest.getFirst());
    }
}
