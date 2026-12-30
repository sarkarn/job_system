package io.github.sarkarn.kheya.api;

import io.github.sarkarn.kheya.core.ActiveRuns;
import io.github.sarkarn.kheya.core.DefinitionSnapshots;
import io.github.sarkarn.kheya.core.JobRunner;
import io.github.sarkarn.kheya.core.RunStatus;
import io.github.sarkarn.kheya.core.RunControl;
import io.github.sarkarn.kheya.core.error.RunNotFoundException;
import io.github.sarkarn.kheya.db.entity.JobInstance;
import io.github.sarkarn.kheya.runlog.RunLogLine;
import io.github.sarkarn.kheya.runlog.RunLogWriter;
import io.github.sarkarn.kheya.service.JobInstanceService;
import io.github.sarkarn.kheya.service.JobTaskInstanceService;
import io.github.sarkarn.kheya.service.WriteLogService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.github.sarkarn.kheya.core.error.InvalidRunRequestException;
import jakarta.annotation.PreDestroy;
import org.springframework.web.context.request.async.DeferredResult;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Runs: see one, its failed records and definition, resume it, replay its failures, cancel it. */
@RestController
public class RunController {

    /** GET /api/v1/runs/{id}/failures. */
    public record Failures(Long runId, long total, List<WriteLogService.FailedWrite> failures) {
    }

    /** GET /api/v1/runs/{id}/definition. */
    public record RunDefinition(Long runId, String jobName, String definitionHash, Map<String, Object> definition) {
    }

    static final int MAX_FAILURES = 1000;

    private final JobRunner jobRunner;
    private final JobInstanceService runs;
    private final JobTaskInstanceService tasks;
    private final ActiveRuns activeRuns;
    private final WriteLogService writeLog;
    private final DefinitionSnapshots snapshots;
    private final RunLogWriter runLog;

    /**
     * GET /api/v1/runs/{id}/log: the run's lines after {@code after}, and the {@code seq} to ask after
     * next. Follow a run by asking again with {@code after=next} until {@code finished} is true and
     * no lines come back.
     */
    public record RunLog(Long runId, RunStatus status, boolean finished, List<RunLogLine> lines, int next) {
    }

    static final int MAX_LOG_LINES = 1000;

    public RunController(JobRunner jobRunner, JobInstanceService runs, JobTaskInstanceService tasks,
                         ActiveRuns activeRuns, WriteLogService writeLog,
                         DefinitionSnapshots snapshots, RunLogWriter runLog) {
        this.runLog = runLog;
        this.snapshots = snapshots;
        this.jobRunner = jobRunner;
        this.runs = runs;
        this.tasks = tasks;
        this.activeRuns = activeRuns;
        this.writeLog = writeLog;
    }

    /** The run's log lines at INFO and above, in order, from {@code after} on. */
    @GetMapping("/api/v1/runs/{runId}/log")
    public RunLog log(@PathVariable Long runId, @RequestParam(defaultValue = "0") int after,
                      @RequestParam(defaultValue = "500") int limit) {
        JobInstance run = find(runId);
        List<RunLogLine> lines = runLog.read(runId, Math.max(after, 0), Math.clamp(limit, 1, MAX_LOG_LINES));
        int next = lines.isEmpty() ? Math.max(after, 0) : lines.getLast().seq();
        return new RunLog(runId, run.getStatus(), run.getStatus().finished(), lines, next);
    }

    /** Longest {@code waitFor}. */
    static final Duration MAX_WAIT = Duration.ofSeconds(60);
    /** How often a waiting request looks at the run again. */
    static final Duration WAIT_POLL = Duration.ofSeconds(1);
    /** Most requests waiting at once; past this, a request answers at once, without waiting. */
    static final int MAX_WAITING = 200;

    /** Looks at waited-for runs: their own threads, so waits never hold up job schedules. */
    private final ScheduledExecutorService waits = Executors.newScheduledThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "run-wait");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicInteger waiting = new AtomicInteger();

    @PreDestroy
    void stopWaiting() {
        waits.shutdownNow();
    }

    /**
     * The run with its tasks, once it has ended or {@code waitFor} (an ISO-8601 duration, at most
     * PT60S) has passed, whichever comes first. Answered asynchronously, so a waiting request holds
     * no servlet thread. The run is looked up in the database each second, so the wait works
     * whichever node runs the job. Check {@code status} in the answer: the wait may end first.
     * At most {@value #MAX_WAITING} requests wait at once; beyond that, a request answers at once.
     */
    @GetMapping(value = "/api/v1/runs/{runId}", params = "waitFor")
    public DeferredResult<RunSummary> waitForRun(@PathVariable Long runId, @RequestParam String waitFor) {
        Duration wait;
        try {
            wait = Duration.parse(waitFor);
        } catch (DateTimeParseException ex) {
            throw new InvalidRunRequestException("waitFor '" + waitFor + "' is not an ISO-8601 duration such as PT30S");
        }
        if (wait.isNegative() || wait.compareTo(MAX_WAIT) > 0) {
            throw new InvalidRunRequestException("waitFor must be between PT0S and " + MAX_WAIT + ", was " + waitFor);
        }
        JobInstance first = find(runId);
        DeferredResult<RunSummary> result = new DeferredResult<>(wait.plus(Duration.ofSeconds(5)).toMillis());
        if (first.getStatus().finished() || wait.isZero() || waiting.incrementAndGet() > MAX_WAITING) {
            if (!first.getStatus().finished() && !wait.isZero()) {
                waiting.decrementAndGet();
            }
            result.setResult(run(runId));
            return result;
        }
        Instant until = Instant.now().plus(wait);
        AtomicReference<ScheduledFuture<?>> poll = new AtomicReference<>();
        Runnable check = () -> {
            if (result.isSetOrExpired()) {
                return;
            }
            try {
                JobInstance now = find(runId);
                if (now.getStatus().finished() || !Instant.now().isBefore(until)) {
                    result.setResult(run(runId));
                }
            } catch (RuntimeException ex) {
                result.setErrorResult(ex);
            }
        };
        AtomicBoolean released = new AtomicBoolean();
        Runnable release = () -> {
            if (released.compareAndSet(false, true)) {
                waiting.decrementAndGet();
            }
            ScheduledFuture<?> future = poll.get();
            if (future != null) {
                future.cancel(false);
            }
        };
        result.onCompletion(release);
        result.onError(error -> release.run());
        result.onTimeout(() -> result.setResult(run(runId)));
        try {
            poll.set(waits.scheduleAtFixedRate(check, WAIT_POLL.toMillis(), WAIT_POLL.toMillis(), TimeUnit.MILLISECONDS));
        } catch (RuntimeException ex) {
            release.run();
            throw ex;
        }
        if (result.isSetOrExpired()) {
            release.run();
        }
        return result;
    }

    /** The run with its tasks; poll it after a 202 until its status is no longer RUNNING. */
    @GetMapping("/api/v1/runs/{runId}")
    public RunSummary run(@PathVariable Long runId) {
        JobInstance run = find(runId);
        Optional<RunControl> control = activeRuns.get(runId);
        Boolean cancelRequested = control.map(RunControl::isCancelled).filter(Boolean::booleanValue).orElse(null);
        return RunSummary.of(run.getJobName(), run, cancelRequested,
                tasks.findByJobInstanceId(runId), runs.triggeredRuns(runId));
    }

    /** The job definition the run used (credentials masked). 404 for jobs written in code. */
    @GetMapping("/api/v1/runs/{runId}/definition")
    public RunDefinition definition(@PathVariable Long runId) {
        JobInstance run = find(runId);
        String jobName = run.getJobName();
        if (run.getDefinitionHash() == null) {
            throw new RunNotFoundException(runId, "it has no stored definition (jobs written in code have none)");
        }
        Map<String, Object> definition = snapshots.find(run.getDefinitionHash())
                .orElseThrow(() -> new RunNotFoundException(runId, "its definition is no longer stored"));
        return new RunDefinition(runId, jobName, run.getDefinitionHash(), definition);
    }

    /** The run's failed records and batches, oldest first. */
    @GetMapping("/api/v1/runs/{runId}/failures")
    public Failures failures(@PathVariable Long runId, @RequestParam(defaultValue = "100") int limit) {
        find(runId);
        return new Failures(runId, writeLog.failureCount(runId),
                writeLog.failures(runId, Math.clamp(limit, 1, MAX_FAILURES)));
    }

    /** Starts a new run that carries on from where this FAILED or CANCELLED run stopped. Answers 202. */
    @PostMapping("/api/v1/runs/{runId}/resume")
    public ResponseEntity<RunSummary> resume(@PathVariable Long runId) {
        JobRunner.StartedRun started = jobRunner.resume(runId);
        JobInstance run = find(started.runId());
        return accepted(run.getJobName(), started.runId(), runs);
    }

    /**
     * Starts a run that processes again this run's failed records (logged with their data) through
     * the job's current transform and destination. Answers 202.
     */
    @PostMapping("/api/v1/runs/{runId}/replay")
    public ResponseEntity<RunSummary> replay(@PathVariable Long runId) {
        JobRunner.StartedRun started = jobRunner.replay(runId);
        JobInstance run = find(started.runId());
        return accepted(run.getJobName(), started.runId(), runs);
    }

    /**
     * Asks the run to stop; it ends CANCELLED once its tasks have stopped. A QUEUED run is
     * cancelled at once, without running. Answers 202.
     */
    @PostMapping("/api/v1/runs/{runId}/cancel")
    public ResponseEntity<RunSummary> cancel(@PathVariable Long runId) {
        jobRunner.cancel(runId, "Cancelled through the API");
        return ResponseEntity.accepted()
                .location(URI.create("/api/v1/runs/" + runId))
                .body(run(runId));
    }

    static ResponseEntity<RunSummary> accepted(String jobName, Long runId, JobInstanceService runs) {
        JobInstance run = runs.findById(runId).orElseThrow(() -> new RunNotFoundException(runId));
        return ResponseEntity.accepted()
                .location(URI.create("/api/v1/runs/" + runId))
                .body(RunSummary.of(jobName, run));
    }

    private JobInstance find(Long runId) {
        return runs.findById(runId).orElseThrow(() -> new RunNotFoundException(runId));
    }
}
