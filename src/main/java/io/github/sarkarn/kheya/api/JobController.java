package io.github.sarkarn.kheya.api;

import io.github.sarkarn.kheya.core.JobFactory;
import io.github.sarkarn.kheya.core.JobRunner;
import io.github.sarkarn.kheya.core.JobSchedule;
import io.github.sarkarn.kheya.core.RunStatus;
import io.github.sarkarn.kheya.definition.DefinitionMasker;
import io.github.sarkarn.kheya.core.RunTrigger;
import io.github.sarkarn.kheya.core.RunOptions;
import io.github.sarkarn.kheya.core.RunOrigin;
import io.github.sarkarn.kheya.core.RunParameters;
import io.github.sarkarn.kheya.core.error.IdempotencyKeyReusedException;
import io.github.sarkarn.kheya.core.error.InvalidRunRequestException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.web.bind.annotation.RequestHeader;
import java.net.URI;
import java.util.Optional;
import io.github.sarkarn.kheya.core.error.JobNotFoundException;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import io.github.sarkarn.kheya.definition.JobDefinitionCatalog;
import io.github.sarkarn.kheya.service.JobInstanceService;
import io.github.sarkarn.kheya.service.PauseService;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Jobs: list them, look at one, check its definition, start it, see its runs. */
@RestController
public class JobController {

    /**
     * A job in GET /api/v1/jobs. {@code queuedRuns} is left out when none are queued, {@code paused}
     * when neither the job nor the scheduler is paused.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record JobSummary(String jobName, String jobType, String description, String group, boolean enabled,
                             JobSchedule schedule, PauseService.Pause paused, Long runningRunId, Integer queuedRuns, RunSummary lastRun) {
    }

    /**
     * GET /api/v1/jobs/{jobName}: the job and its settings. Secret values never appear: secret
     * references are shown as written, other credentials (webhook headers among them) are masked.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record JobDetails(String jobName, String jobType, String description, String group, boolean enabled,
                             JobSchedule schedule, PauseService.Pause paused, Map<String, Object> notification, Long runningRunId, Integer queuedRuns,
                             RunSummary lastRun, Map<String, Object> definition) {
    }

    /**
     * GET /api/v1/jobs/{jobName}/stats: figures over the job's last finished runs (replays left out,
     * dry runs too unless asked for). Durations are in milliseconds; rates and averages are
     * {@code null} when there are no runs.
     */
    public record JobStats(String jobName, int runs, Map<RunStatus, Integer> byStatus, Double successRate,
                           Long averageDurationMs, Long p95DurationMs, Double averageRecordsRead,
                           Double averageRecordsLoaded, Double averageRecordsFailed, Instant lastSucceededAt) {
    }

    /** GET /api/v1/jobs/{code}/validate. */
    public record ValidationResult(String jobName, boolean valid, List<String> problems) {
    }

    static final int MAX_RUNS = 200;
    static final int MAX_STATS_RUNS = 1000;

    private final JobRunner jobRunner;
    private final JobInstanceService runs;
    private final JobDefinitionCatalog catalog;
    private final PauseService pauses;

    public JobController(JobRunner jobRunner, JobInstanceService runs, JobDefinitionCatalog catalog,
                         PauseService pauses) {
        this.jobRunner = jobRunner;
        this.runs = runs;
        this.catalog = catalog;
        this.pauses = pauses;
    }

    /** Every job, or with {@code group} the jobs of one group. */
    @GetMapping("/api/v1/jobs")
    public List<JobSummary> jobs(@RequestParam(required = false) String group) {
        PauseService.Pause scheduler = pauses.schedulerPause().orElse(null);
        Map<String, PauseService.Pause> jobPauses = pauses.jobPauses();
        return jobRunner.jobFactories().stream()
                .filter(factory -> group == null || factory.group() != null && group.equals(factory.group().name()))
                .sorted(Comparator.comparing(JobFactory::jobName))
                .map(factory -> new JobSummary(factory.jobName(), factory.jobType(), factory.description(),
                        groupName(factory), factory.enabled(), factory.schedule(),
                        scheduler != null ? scheduler : jobPauses.get(factory.jobName()), runs.runningRunId(factory.jobName()).orElse(null),
                        queued(factory.jobName()), lastRun(factory.jobName())))
                .toList();
    }

    @GetMapping("/api/v1/jobs/{jobName}")
    public JobDetails job(@PathVariable String jobName) {
        JobFactory factory = factory(jobName);
        return new JobDetails(jobName, factory.jobType(), factory.description(), groupName(factory), factory.enabled(),
                factory.schedule(),
                pauses.pauseOf(jobName).orElse(null), DefinitionMasker.maskObject(factory.notification()), runs.runningRunId(jobName).orElse(null),
                queued(jobName), lastRun(jobName), factory.describe());
    }

    /** Figures over the job's last {@code last} finished runs. */
    @GetMapping("/api/v1/jobs/{jobName}/stats")
    public JobStats stats(@PathVariable String jobName, @RequestParam(defaultValue = "50") int last,
                          @RequestParam(defaultValue = "false") boolean includeDryRuns) {
        factory(jobName);
        List<JobInstance> finished = runs.finishedRuns(jobName, Math.clamp(last, 1, MAX_STATS_RUNS), includeDryRuns);
        Instant lastSucceeded = runs.lastRunWithStatus(jobName, RunStatus.SUCCEEDED)
                .map(JobInstance::getEndTime).orElse(null);
        return JobStatistics.of(jobName, finished, lastSucceeded);
    }

    private static String groupName(JobFactory factory) {
        return factory.group() == null ? null : factory.group().name();
    }

    private Integer queued(String jobName) {
        int count = runs.queuedCount(jobName);
        return count == 0 ? null : count;
    }

    /**
     * Reads the job definitions again, as a restart would, and reports what would stop this job
     * from loading. Nothing changes until the application is restarted.
     */
    @GetMapping("/api/v1/jobs/{jobName}/validate")
    public ValidationResult validate(@PathVariable String jobName) {
        factory(jobName);
        List<String> problems = catalog.validate(jobName);
        return new ValidationResult(jobName, problems.isEmpty(), problems);
    }

    /** The job's most recent runs, newest first. */
    @GetMapping("/api/v1/jobs/{jobName}/runs")
    public List<RunSummary> runs(@PathVariable String jobName, @RequestParam(defaultValue = "20") int limit) {
        factory(jobName);
        return runs.recentRuns(jobName, Math.clamp(limit, 1, MAX_RUNS)).stream()
                .map(run -> RunSummary.of(jobName, run))
                .toList();
    }

    /** Longest Idempotency-Key kept (JOB_INSTANCE.request_key). */
    static final int MAX_REQUEST_KEY = 200;

    /**
     * Starts the job and answers 202 at once, with the run's URL in Location. The optional body
     * can ask for a dry run or a watermark; see {@link RunRequest}. 409 if the job is already running.
     *
     * <p>With an {@code Idempotency-Key} header, a repeat of the request with the same key answers
     * 200 with the run the first one started, instead of starting another: an orchestrator can
     * retry after a timeout without starting the job twice. The same key with other parameters or
     * options is 422.
     */
    @PostMapping("/api/v1/jobs/{jobName}/runs")
    public ResponseEntity<RunSummary> run(@PathVariable String jobName,
                                          @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                          @RequestBody(required = false) RunRequest request) {
        RunOptions options = RunRequest.options(request);
        if (key == null) {
            JobRunner.StartedRun started = jobRunner.start(jobName, RunTrigger.API, options);
            return RunController.accepted(jobName, started.runId(), runs);
        }
        if (key.isBlank() || key.length() > MAX_REQUEST_KEY || !key.chars().allMatch(c -> c >= 0x21 && c <= 0x7e)) {
            throw new InvalidRunRequestException("Idempotency-Key must be 1 to " + MAX_REQUEST_KEY
                    + " printable ASCII characters without spaces");
        }
        Optional<JobInstance> earlier = runs.findByRequestKey(jobName, key);
        if (earlier.isPresent()) {
            return repeated(jobName, earlier.get(), options);
        }
        try {
            JobRunner.StartedRun started = jobRunner.start(jobName, RunTrigger.API, options, RunOrigin.request(key));
            return RunController.accepted(jobName, started.runId(), runs);
        } catch (DataIntegrityViolationException ex) {
            // Another request with the key started the run meanwhile.
            JobInstance other = runs.findByRequestKey(jobName, key).orElseThrow(() -> ex);
            return repeated(jobName, other, options);
        }
    }

    /** A repeat of the request that started {@code run}: 200 with the run, or 422 if it asks for something else. */
    private ResponseEntity<RunSummary> repeated(String jobName, JobInstance run, RunOptions options) {
        Map<String, Object> asked = factory(jobName).parameters().resolve(options.parameters());
        boolean same = run.isDryRun() == options.dryRun()
                && java.util.Objects.equals(RunParameters.read(RunParameters.write(asked)),
                RunParameters.read(run.getParameters()));
        if (!same) {
            throw new IdempotencyKeyReusedException(jobName, run.getId());
        }
        return ResponseEntity.ok()
                .location(URI.create("/api/v1/runs/" + run.getId()))
                .body(RunSummary.of(jobName, run));
    }

    private JobFactory factory(String jobName) {
        return jobRunner.jobFactory(jobName).orElseThrow(() -> new JobNotFoundException(jobName));
    }

    private RunSummary lastRun(String jobName) {
        List<JobInstance> latest = runs.recentRuns(jobName, 1);
        return latest.isEmpty() ? null : RunSummary.of(jobName, latest.getFirst());
    }
}
